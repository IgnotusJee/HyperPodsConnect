package moe.chenxy.headphones.core.profile

import moe.chenxy.headphones.core.device.DeviceId
import moe.chenxy.headphones.core.device.DeviceIdentity
import moe.chenxy.headphones.core.device.TransportKind
import moe.chenxy.headphones.core.device.VendorId
import moe.chenxy.headphones.core.feature.CompatibilityLevel
import moe.chenxy.headphones.core.feature.DeviceProfile
import moe.chenxy.headphones.core.feature.DeviceTopology
import moe.chenxy.headphones.core.feature.EvidenceLevel
import moe.chenxy.headphones.core.feature.EqualizerBandKind
import moe.chenxy.headphones.core.feature.EqualizerBandSpec
import moe.chenxy.headphones.core.feature.EqualizerCurveSpec
import moe.chenxy.headphones.core.feature.FeatureCapability
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.feature.ProtocolDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceProfileArchiveTest {
    @Test
    fun `schema v1 round trip preserves a profile and app extensions`() {
        val profile = profile()
        val archived = ArchivedDeviceProfile.from(
            profile,
            lastConnectedAtEpochMillis = 123,
            historicalAddresses = setOf("11:22:33:44:55:66", "22:33:44:55:66:77"),
            uiResources = mapOf("leftImage" to "images/left.img"),
            userOverrides = mapOf("noiseControl" to "enabled"),
        )
        val encoded = DeviceProfileArchiveCodec.encode(
            DeviceProfileArchive(exportedAtEpochMillis = 456, profiles = listOf(archived)),
        )

        val imported = DeviceProfileArchiveCodec.decode(encoded)
        val decoded = imported.archive.profiles.single()

        assertNull(imported.migratedFromSchemaVersion)
        assertEquals(
            profile.copy(
                identity = profile.identity.copy(
                    memberAddresses = setOf("22:33:44:55:66:77"),
                ),
            ),
            decoded.toDeviceProfile(),
        )
        assertEquals(setOf("11:22:33:44:55:66", "22:33:44:55:66:77"), decoded.historicalAddresses)
        assertEquals("images/left.img", decoded.uiResources["leftImage"])
        assertEquals("enabled", decoded.userOverrides["noiseControl"])
    }

    @Test
    fun `unversioned archive migrates to v1 and receives a fingerprint`() {
        val current = ArchivedDeviceProfile.from(profile(), 123)
        val legacyJson = DeviceProfileArchiveCodec.encode(
            DeviceProfileArchive(exportedAtEpochMillis = 456, profiles = listOf(current)),
        ).replace("  \"schemaVersion\": 1,\n", "")
            .replace("      \"compatibilityFingerprint\": \"${current.compatibilityFingerprint}\",\n", "")

        assertTrue(!legacyJson.contains("compatibilityFingerprint"))

        val imported = DeviceProfileArchiveCodec.decode(legacyJson)

        assertEquals(0, imported.migratedFromSchemaVersion)
        assertNotEquals("", imported.archive.profiles.single().compatibilityFingerprint)
        assertEquals(profile(), imported.archive.profiles.single().toDeviceProfile())
    }

    @Test
    fun `legacy equalizer fingerprint is verified before migration and re-export`() {
        val curveSpec = EqualizerCurveSpec(
            bands = listOf(
                EqualizerBandSpec(
                    id = "sony:eq:band:0",
                    displayName = "Band 1",
                    minGain = -10,
                    maxGain = 10,
                    centerFrequencyHz = 400,
                ),
                EqualizerBandSpec(
                    id = "sony:eq:clear-bass",
                    displayName = "Clear Bass",
                    minGain = -10,
                    maxGain = 10,
                    kind = EqualizerBandKind.DEDICATED_BASS,
                ),
            ),
            writableSlotIds = setOf("sony:eq:custom-1", "sony:eq:custom-2"),
        )
        val source = profile().copy(
            features = profile().features + (
                FeatureId.EQUALIZER to FeatureCapability(
                    featureId = FeatureId.EQUALIZER,
                    canRead = true,
                    canWrite = true,
                    evidence = EvidenceLevel.VERIFIED,
                    availableOnTransports = setOf(TransportKind.CLASSIC_SPP),
                    equalizerCurveSpec = curveSpec,
                )
                ),
        )
        val encoded = DeviceProfileArchiveCodec.encode(
            DeviceProfileArchive(
                exportedAtEpochMillis = 456,
                profiles = listOf(ArchivedDeviceProfile.from(source, 123)),
            ),
        )

        // Fingerprint produced by the pre-migration v1 canonicalization.
        val legacyFingerprint = "4a8177645b5aa235cfeba79e00ad38bd08a9b97c650642a8c1cbd69a64174551"
        val legacyJson = encoded
            .replace("DEDICATED_BASS", "CLEAR_BASS")
            .replace(source.compatibilityFingerprint(), legacyFingerprint)
        val imported = DeviceProfileArchiveCodec.decode(legacyJson).archive
        val normalized = imported.profiles.single()
        assertEquals(curveSpec, normalized.toDeviceProfile().features[FeatureId.EQUALIZER]?.equalizerCurveSpec)
        assertEquals(source.compatibilityFingerprint(), normalized.compatibilityFingerprint)
        assertNotEquals(legacyFingerprint, normalized.compatibilityFingerprint)
        val reexport = DeviceProfileArchiveCodec.encode(imported)
        assertTrue(reexport.contains("DEDICATED_BASS"))
        assertEquals(source, DeviceProfileArchiveCodec.decode(reexport).archive.profiles.single().toDeviceProfile())
        assertThrows(IllegalArgumentException::class.java) {
            DeviceProfileArchiveCodec.decode(legacyJson.replace(legacyFingerprint, "0".repeat(64)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DeviceProfileArchiveCodec.decode(legacyJson.replace(legacyFingerprint, source.compatibilityFingerprint()))
        }
    }

    @Test
    fun `malformed negative and future schemas are rejected`() {
        for (version in listOf("null", "true", "{}", "[]", "\"0\"", "0.0", "1e0", "2147483648", "-1", "99")) {
            assertThrows("schema $version", IllegalArgumentException::class.java) {
                DeviceProfileArchiveCodec.decode("""{"schemaVersion":$version,"profiles":[]}""")
            }
        }
    }

    @Test
    fun `identical duplicates deduplicate but conflicting device records are rejected`() {
        val profile = ArchivedDeviceProfile.from(profile(), 123)
        val archive = DeviceProfileArchive(exportedAtEpochMillis = 456, profiles = listOf(profile, profile))
        assertEquals(listOf(profile), DeviceProfileArchiveCodec.decode(DeviceProfileArchiveCodec.encode(archive)).archive.profiles)

        val conflicting = archive.copy(profiles = listOf(profile, profile.copy(userOverrides = mapOf("mode" to "off"))))
        assertThrows(IllegalArgumentException::class.java) {
            DeviceProfileArchiveCodec.decode(DeviceProfileArchiveCodec.encode(conflicting))
        }
    }

    @Test
    fun `decode rejects invalid enums and invalid or missing fingerprints`() {
        val profile = ArchivedDeviceProfile.from(profile(), 123)
        val invalid = listOf(
            profile.copy(topology = "WRONG"),
            profile.copy(transport = "WRONG"),
            profile.copy(compatibilityLevel = "WRONG"),
            profile.copy(features = profile.features.map { it.copy(evidence = "WRONG") }),
            profile.copy(compatibilityFingerprint = "0".repeat(64)),
            profile.copy(compatibilityFingerprint = ""),
        )
        for (candidate in invalid) {
            assertThrows(IllegalArgumentException::class.java) {
                DeviceProfileArchiveCodec.decode(
                    DeviceProfileArchiveCodec.encode(DeviceProfileArchive(exportedAtEpochMillis = 456, profiles = listOf(candidate))),
                )
            }
        }
    }

    private fun profile() = DeviceProfile(
        identity = DeviceIdentity(
            DeviceId("device:test"),
            VendorId("sony"),
            "11:22:33:44:55:66",
        ),
        vendorId = VendorId("sony"),
        model = "LinkBuds S",
        firmware = "4.2.1",
        topology = DeviceTopology.EARBUDS_WITH_CASE,
        transport = TransportKind.BLE_GATT,
        protocol = ProtocolDescriptor("Sony Tandem/MDR", "2", "table1"),
        features = mapOf(
            FeatureId.BATTERY to FeatureCapability(
                FeatureId.BATTERY,
                canRead = true,
                canWrite = false,
                evidence = EvidenceLevel.VERIFIED,
                availableOnTransports = setOf(TransportKind.BLE_GATT),
                requiresReadback = false,
                source = "device-response",
            ),
        ),
        compatibilityLevel = CompatibilityLevel.STABLE,
    )
}
