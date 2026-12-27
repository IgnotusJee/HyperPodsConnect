package org.hyperpods.connect.profile

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import java.io.ByteArrayInputStream
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import moe.chenxy.headphones.core.device.DeviceId
import moe.chenxy.headphones.core.device.DeviceIdentity
import moe.chenxy.headphones.core.device.TransportKind
import moe.chenxy.headphones.core.device.VendorId
import moe.chenxy.headphones.core.feature.CompatibilityLevel
import moe.chenxy.headphones.core.feature.DeviceProfile
import moe.chenxy.headphones.core.feature.DeviceTopology
import moe.chenxy.headphones.core.feature.ProtocolDescriptor
import moe.chenxy.headphones.core.profile.ArchivedDeviceProfile
import moe.chenxy.headphones.core.profile.DeviceProfileArchive
import moe.chenxy.headphones.core.profile.DeviceProfileArchiveCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class DeviceProfileRepositoryTest {
    private val prefs = RuntimeEnvironment.getApplication()
        .getSharedPreferences("device-profile-repository-test", Context.MODE_PRIVATE)
    private val repository = DeviceProfileRepository(prefs)

    @Test
    fun `invalid archives leave every stored preference intact`() {
        repository.upsert(profile(1))
        prefs.edit().putBoolean("other-preference", true).commit()
        val before = prefs.all
        val candidate = profile(2)
        val valid = archive(candidate)
        val invalid = listOf(
            valid.replace("\"schemaVersion\": 1", "\"schemaVersion\": null"),
            valid.replace("\"schemaVersion\": 1", "\"schemaVersion\": -1"),
            valid.replace("\"schemaVersion\": 1", "\"schemaVersion\": 99"),
            archive(candidate, candidate.copy(primaryAddress = "11:22:33:44:55:FF")),
            archive(candidate.copy(transport = "INVALID")),
            archive(candidate.copy(compatibilityFingerprint = "0".repeat(64))),
        )

        invalid.forEach { input ->
            assertThrows(IllegalArgumentException::class.java) { repository.importArchive(input) }
            assertEquals(before, prefs.all)
        }
    }

    @Test
    fun `document imports read at most one byte past the limit`() {
        repository.upsert(profile(1))
        val before = prefs.all
        val limit = DeviceProfileRepository.MAX_IMPORT_BYTES
        val valid = archive(profile(2))
        val input = ByteArrayInputStream(valid.padEnd(limit + 10, ' ').toByteArray())

        assertThrows(IllegalArgumentException::class.java) { repository.importArchive(input) }

        assertEquals(9, input.available())
        assertEquals(before, prefs.all)
        repository.importArchive(ByteArrayInputStream(valid.padEnd(limit, ' ').toByteArray()))
        assertEquals(setOf("device:1", "device:2"), repository.profiles().map { it.deviceId }.toSet())
    }

    @Test
    fun `string import limit counts UTF-8 bytes`() {
        val limit = DeviceProfileRepository.MAX_IMPORT_BYTES
        val candidate = profile(2).copy(userOverrides = mapOf("label" to "界".repeat(limit / 2)))
        val input = archive(candidate)
        val before = prefs.all

        assertThrows(IllegalArgumentException::class.java) { repository.importArchive(input) }

        assertEquals(before, prefs.all)
    }

    @Test
    fun `a failed disk commit restores the previous preference value`() {
        repository.upsert(profile(1))
        val before = prefs.all
        var failNextCommit = true
        val failingPrefs = object : SharedPreferences by prefs {
            override fun edit(): SharedPreferences.Editor {
                val editor = prefs.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String, value: String?): SharedPreferences.Editor {
                        editor.putString(key, value)
                        return this
                    }

                    override fun commit(): Boolean {
                        val persisted = editor.commit()
                        if (!failNextCommit) return persisted
                        failNextCommit = false
                        return false
                    }
                }
            }
        }

        assertThrows(IllegalStateException::class.java) {
            DeviceProfileRepository(failingPrefs).importArchive(archive(profile(2)))
        }

        assertEquals(before, prefs.all)
    }

    @Test
    fun `upsert and import through separate repository instances preserve both devices`() {
        val second = DeviceProfileRepository(prefs)
        val executor = Executors.newFixedThreadPool(2)
        val barrier = CyclicBarrier(2)
        try {
            val upserts = executor.submit {
                repeat(10) { round ->
                    barrier.await(5, TimeUnit.SECONDS)
                    repository.upsert(profile(1).copy(lastConnectedAtEpochMillis = round.toLong()))
                }
            }
            val imports = executor.submit {
                repeat(10) { round ->
                    val input = archive(profile(2).copy(lastConnectedAtEpochMillis = round.toLong()))
                    barrier.await(5, TimeUnit.SECONDS)
                    second.importArchive(input)
                }
            }

            upserts.get(15, TimeUnit.SECONDS)
            imports.get(15, TimeUnit.SECONDS)
            assertEquals(mapOf("device:1" to 9L, "device:2" to 9L), repository.profiles().associate {
                it.deviceId to it.lastConnectedAtEpochMillis
            })
        } finally {
            executor.shutdownNow()
        }
    }

    private fun archive(vararg profiles: ArchivedDeviceProfile): String = DeviceProfileArchiveCodec.encode(
        DeviceProfileArchive(exportedAtEpochMillis = 0, profiles = profiles.toList()),
    )

    private fun profile(id: Int): ArchivedDeviceProfile {
        val vendor = VendorId("test")
        return ArchivedDeviceProfile.from(
            DeviceProfile(
                identity = DeviceIdentity(DeviceId("device:$id"), vendor, "11:22:33:44:55:0$id"),
                vendorId = vendor,
                model = "Test device",
                firmware = null,
                topology = DeviceTopology.EARBUDS_WITH_CASE,
                transport = TransportKind.CLASSIC_SPP,
                protocol = ProtocolDescriptor("test"),
                features = emptyMap(),
                compatibilityLevel = CompatibilityLevel.STABLE,
            ),
            lastConnectedAtEpochMillis = 0,
        )
    }
}
