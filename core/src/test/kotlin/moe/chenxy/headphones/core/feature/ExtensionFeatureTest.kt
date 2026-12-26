package moe.chenxy.headphones.core.feature

import moe.chenxy.headphones.core.device.DeviceId
import moe.chenxy.headphones.core.device.DeviceIdentity
import moe.chenxy.headphones.core.device.TransportKind
import moe.chenxy.headphones.core.device.VendorId
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.core.session.SessionState
import moe.chenxy.headphones.engine.HeadphoneSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionFeatureTest {
    private val id = ExtensionFeatureId("acme:eq")
    private val maxValue = "\u00e9".repeat(128)

    @Test
    fun `identifiers require a bounded ASCII namespace and name`() {
        assertEquals(64, ExtensionFeatureId("acme:" + "x".repeat(59)).value.length)
        assertEquals("acme-1.example_a", ExtensionFeatureId("acme-1.example_a:custom_eq").namespace)
        for (value in listOf("", " ", "acme", ":eq", "acme:", "acme:eq:v1", "Acme:eq", "acme:é", "acme:eq ", "a:" + "x".repeat(63))) {
            assertThrows(IllegalArgumentException::class.java) { ExtensionFeatureId(value) }
        }
    }

    @Test
    fun `commands and capability values enforce versions and UTF-8 limits`() {
        val allowedValues = (1..32).map { it.toString().padEnd(128, 'é') }.toSet() + maxValue
        assertEquals(256, ExtensionPayloadLimits.valueBytes(maxValue))
        assertEquals(maxValue, FeatureCommand.SetExtension(id, 1, maxValue).value)
        assertEquals(32, capability(allowedValues = allowedValues.take(32).toSet()).allowedValues.size)
        assertThrows(IllegalArgumentException::class.java) { capability(allowedValues = allowedValues) }
        assertThrows(IllegalArgumentException::class.java) { capability(version = 0) }
        assertThrows(IllegalArgumentException::class.java) { capability(allowedValues = setOf(maxValue + "x")) }
        assertThrows(IllegalArgumentException::class.java) { FeatureCommand.SetExtension(id, 0, "ok") }
        assertThrows(IllegalArgumentException::class.java) { FeatureCommand.SetExtension(id, 1, maxValue + "x") }
        assertThrows(IllegalArgumentException::class.java) { DeviceReport.Extension(id, maxValue + "x") }
        assertFalse(capability(evidence = EvidenceLevel.ADVERTISED).isWritable)
        assertTrue(capability().isWritable)
    }

    @Test
    fun `profile and state each enforce entry and aggregate byte budgets`() {
        val ids = (1..33).map { ExtensionFeatureId("acme:feature-$it") }
        assertEquals(32, HeadphoneState(extensions = ids.take(32).associateWith { FeatureValue.empty() }).extensions.size)
        assertEquals(32, profile(ids.take(32).associateWith { capability(id = it) }).extensions.size)
        assertThrows(IllegalArgumentException::class.java) {
            HeadphoneState(extensions = ids.associateWith { FeatureValue.empty() })
        }
        assertThrows(IllegalArgumentException::class.java) { profile(ids.associateWith { capability(id = it) }) }
        assertThrows(IllegalArgumentException::class.java) { profile(mapOf(ids.first() to capability())) }
        assertThrows(IllegalArgumentException::class.java) {
            HeadphoneState(extensions = mapOf(id to FeatureValue(pending = maxValue + "x")))
        }
        val full = ids.take(32).associateWith { id ->
            FeatureValue(confirmed = "x".repeat(256), pending = "p".repeat(256 - id.value.length))
        }
        assertEquals(32, HeadphoneState(extensions = full).extensions.size)
        assertThrows(IllegalArgumentException::class.java) {
            HeadphoneState(extensions = full + (ids.first() to full.getValue(ids.first()).let {
                it.copy(pending = it.pending + "x")
            }))
        }
        val allowed = (1..32).map { it.toString().padEnd(256, 'x') }.toSet()
        assertThrows(IllegalArgumentException::class.java) {
            profile(ids.take(2).associateWith { capability(id = it, allowedValues = allowed) })
        }
    }

    @Test
    fun `snapshot applies one budget to capabilities and state together`() {
        val ids = (1..32).map { ExtensionFeatureId("acme:feature-$it") }
        val full = ids.associateWith { id ->
            FeatureValue(confirmed = "x".repeat(256), pending = "p".repeat(256 - id.value.length))
        }
        val profile = profile(mapOf(ids.first() to capability(id = ids.first())))
        assertThrows(IllegalArgumentException::class.java) {
            HeadphoneSnapshot(
                deviceId = profile.identity.id,
                generationId = 1,
                connection = SessionState.Idle(profile.identity.id, 1),
                profile = profile,
                state = HeadphoneState(extensions = full),
                emittedAtMillis = 1,
            )
        }
    }

    @Test
    fun `extension pending requires a report to confirm and rolls back on failure or disconnect`() {
        val command = FeatureCommand.SetExtension(id, 1, "high")
        var state = HeadphoneState()
        fun reduce(update: StateUpdate) {
            state = HeadphoneStateReducer.reduce(state, update)
        }
        reduce(StateUpdate.DeviceReported(DeviceReport.Extension(id, "low"), ValueSource.QUERY_RESPONSE, 1))
        reduce(StateUpdate.LocalPending(command, 2))
        assertEquals(FeatureValue("low", "high", 2, ValueSource.LOCAL_PENDING), state.extensions[id])
        reduce(StateUpdate.DeviceReported(DeviceReport.Extension(id, "low"), ValueSource.READ_BACK, 3))
        assertEquals("high", state.extensions[id]?.pending)
        reduce(StateUpdate.ExtensionPendingAbandoned(id, 4))
        assertEquals("low", state.extensions[id]?.confirmed)
        assertNull(state.extensions[id]?.pending)
        reduce(StateUpdate.LocalPending(command, 5))
        reduce(StateUpdate.DeviceReported(DeviceReport.Extension(id, "high"), ValueSource.READ_BACK, 6))
        assertEquals(FeatureValue("high", updatedAtMillis = 6, source = ValueSource.READ_BACK), state.extensions[id])
        reduce(StateUpdate.LocalPending(command.copy(value = "low"), 7))
        reduce(StateUpdate.Disconnected(8))
        assertEquals("high", state.extensions[id]?.confirmed)
        assertNull(state.extensions[id]?.pending)
        assertTrue(state.extensions.getValue(id).stale)
        assertNull(FeatureCommand.RefreshAll.featureId)
        assertNull(command.featureId)
        assertEquals(FeatureId.NOISE_CONTROL, FeatureCommand.Refresh(FeatureId.NOISE_CONTROL).featureId)
    }

    private fun capability(
        id: ExtensionFeatureId = this.id,
        version: Int = 1,
        evidence: EvidenceLevel = EvidenceLevel.VERIFIED,
        allowedValues: Set<String> = emptySet(),
    ) = ExtensionFeatureCapability(id, version, canRead = true, canWrite = true, evidence, allowedValues)

    private fun profile(extensions: Map<ExtensionFeatureId, ExtensionFeatureCapability>): DeviceProfile {
        val vendor = VendorId("acme")
        return DeviceProfile(
            identity = DeviceIdentity(DeviceId("test"), vendor, "00"),
            vendorId = vendor,
            model = null,
            firmware = null,
            topology = DeviceTopology.HEADBAND,
            transport = TransportKind.BLE_GATT,
            protocol = ProtocolDescriptor("test"),
            features = emptyMap(),
            compatibilityLevel = CompatibilityLevel.READ_ONLY,
            extensions = extensions,
        )
    }
}
