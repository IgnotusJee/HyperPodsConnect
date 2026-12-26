package org.hyperpods.connect.pods

import org.hyperpods.connect.ipc.RfcommDiagnosticsContract
import org.hyperpods.connect.ipc.HeadphoneCommandTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RawHexSessionGateTest {
    private val target = HeadphoneCommandTarget("host", "device", 1, "SONY")

    @Test
    fun `raw HEX gate is session scoped and impossible in release`() {
        val debugGate = RawHexSessionGate(debugBuild = true)
        assertFalse(debugGate.canSend("session-a", target))
        assertTrue(debugGate.unlock("session-a", target))
        assertTrue(debugGate.canSend("session-a", target))
        assertFalse(debugGate.canSend("session-b", target))
        debugGate.lock("session-b")
        assertTrue(debugGate.canSend("session-a", target))
        debugGate.lock("session-a")
        assertFalse(debugGate.canSend("session-a", target))

        val releaseGate = RawHexSessionGate(debugBuild = false)
        assertFalse(releaseGate.unlock("session-a", target))
        assertFalse(releaseGate.canSend("session-a", target))
    }

    @Test
    fun `unconditional close and session retirement revoke a target-bound token`() {
        val gate = RawHexSessionGate(debugBuild = true)
        assertTrue(gate.unlock("session-a", target))
        val replacement = target.copy(generationId = 2)
        assertFalse(gate.canSend("session-a", replacement))
        gate.retain(replacement)
        assertFalse(gate.canSend("session-a", target))
        assertTrue(gate.unlock("session-b", replacement))
        gate.lock()
        assertFalse(gate.canSend("session-b", replacement))
    }

    @Test
    fun `raw HEX receiver action group cannot omit unlock or lock`() {
        assertEquals(
            setOf(
                RfcommDiagnosticsContract.ACTION_RFCOMM_DEBUG_UNLOCK,
                RfcommDiagnosticsContract.ACTION_RFCOMM_DEBUG_LOCK,
                RfcommDiagnosticsContract.ACTION_RFCOMM_DEBUG_SEND,
            ),
            RfcommDiagnosticsContract.RFCOMM_DEBUG_CONTROL_ACTIONS.toSet(),
        )
    }
}
