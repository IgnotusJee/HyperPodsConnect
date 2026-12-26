package org.hyperpods.connect.ipc

import org.hyperpods.connect.ipc.HeadphoneActionContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IpcSecurityTest {
    @Test
    fun `sender policy fails closed and uses action-specific allowlists`() {
        assertFalse(IpcSenderPolicy.isAllowed(null, IpcSenderPolicy.commandSenders))
        assertFalse(IpcSenderPolicy.isAllowed("com.example.attacker", IpcSenderPolicy.commandSenders))
        assertTrue(
            IpcSenderPolicy.isAllowed(
                HeadphoneIpcContract.SETTINGS_PACKAGE,
                IpcSenderPolicy.commandSenders,
            ),
        )
        assertTrue(
            IpcSenderPolicy.isAllowed(
                HeadphoneIpcContract.MODULE_PACKAGE,
                IpcSenderPolicy.allowedControlSenders(
                    HeadphoneActionContract.ACTION_RFCOMM_DEBUG_SEND,
                ),
            ),
        )
        assertFalse(
            IpcSenderPolicy.isAllowed(
                HeadphoneIpcContract.XIAOMI_BLUETOOTH_PACKAGE,
                IpcSenderPolicy.allowedControlSenders(
                    HeadphoneActionContract.ACTION_RFCOMM_DEBUG_SEND,
                ),
            ),
        )
        assertTrue(
            IpcSenderPolicy.isAllowed(
                HeadphoneIpcContract.XIAOMI_BLUETOOTH_PACKAGE,
                IpcSenderPolicy.allowedControlSenders(HeadphoneActionContract.ACTION_CYCLE_ANC),
            ),
        )
    }

    @Test
    fun `every bluetooth legacy control action has the minimum sender set`() {
        assertEquals(
            IpcSenderPolicy.uiInitSenders,
            IpcSenderPolicy.allowedControlSenders(HeadphoneActionContract.ACTION_HEADPHONE_UI_INIT),
        )
        val moduleActions = listOf(
            HeadphoneActionContract.ACTION_CONNECT_POD_REQUEST,
            HeadphoneActionContract.ACTION_DISCONNECT_POD_REQUEST,
            HeadphoneActionContract.ACTION_HEADPHONE_UI_CLOSED,
            HeadphoneActionContract.ACTION_AUTO_GAME_MODE_CHANGED,
            HeadphoneActionContract.ACTION_GAME_MODE_IMPLEMENTATION_CHANGED,
            HeadphoneActionContract.ACTION_CONFIG_CHANGED,
            HeadphoneActionContract.ACTION_RFCOMM_LOG_CONNECT,
            HeadphoneActionContract.ACTION_RFCOMM_LOG_DISCONNECT,
            HeadphoneActionContract.ACTION_RFCOMM_LOG_CLEAR,
            HeadphoneActionContract.ACTION_RFCOMM_DEBUG_UNLOCK,
            HeadphoneActionContract.ACTION_RFCOMM_DEBUG_LOCK,
            HeadphoneActionContract.ACTION_RFCOMM_DEBUG_SEND,
        )
        moduleActions.forEach { action ->
            assertEquals(IpcSenderPolicy.moduleOnly, IpcSenderPolicy.allowedControlSenders(action))
        }
        assertEquals(
            IpcSenderPolicy.xiaomiBluetoothOnly,
            IpcSenderPolicy.allowedControlSenders(HeadphoneActionContract.ACTION_CYCLE_ANC),
        )
        assertTrue(IpcSenderPolicy.allowedControlSenders("unknown").isEmpty())
        assertEquals(HeadphoneIpcContract.eventTargets.toSet(), IpcSenderPolicy.commandSenders)
    }

    @Test
    fun `replay guard rejects stale future duplicate and evicted requests`() {
        var now = 100_000L
        val guard = IpcReplayGuard(clock = { now }, capacity = 2)

        assertFalse(guard.accept("stale", 69_999L))
        assertFalse(guard.accept("future", 105_001L))
        assertTrue(guard.accept("one", now))
        assertFalse(guard.accept("one", now))
        assertTrue(guard.accept("two", now))
        assertTrue(guard.accept("three", now))
        assertTrue(guard.accept("one", now))
        now += 30_001L
        assertFalse(guard.accept("too-old", 100_000L))
    }

    @Test
    fun `commands reject missing and superseded targets`() {
        val target = HeadphoneCommandTarget("host-1", "device-1", 7L, "OPPO")
        val valid = IpcCommandEnvelope(
            requestId = "request",
            target = target,
            timestamp = 1,
            payload = IpcCommandPayload(HeadphoneIpcContract.TYPE_REFRESH_ALL),
        )

        assertTrue(IpcCommandValidator.targetsCurrentSession(valid, target))
        assertFalse(IpcCommandValidator.targetsCurrentSession(valid.copy(target = null), target))
        listOf(
            target.copy(hostInstanceId = ""),
            target.copy(hostInstanceId = "host-restarted"),
            target.copy(deviceId = " "),
            target.copy(deviceId = "device-2"),
            target.copy(generationId = -1),
            target.copy(generationId = 8),
            target.copy(vendorId = null),
            target.copy(vendorId = " "),
            target.copy(vendorId = "SONY"),
        ).forEach { wrong ->
            assertFalse(IpcCommandValidator.targetsCurrentSession(valid.copy(target = wrong), target))
        }
    }

    @Test
    fun `targetless snapshot request remains allowed`() {
        val request = IpcCommandEnvelope(
            "snapshot", null, 1L, IpcCommandPayload(HeadphoneIpcContract.TYPE_REQUEST_SNAPSHOT),
        )
        assertTrue(IpcCommandValidator.isSnapshotRequest(request))
        assertFalse(IpcCommandValidator.targetsCurrentSession(request, null))
    }

    @Test
    fun `notification token identity changes on device selection reconnect and host restart`() {
        val a = HeadphoneCommandTarget("host-1", "device-1", 7L, "OPPO")
        val targets = listOf(a, a.copy(generationId = 8), a.copy(deviceId = "device-2"), a.copy(hostInstanceId = "host-2"))
        assertEquals(targets.size, targets.map { it.intentIdentifier() }.toSet().size)
    }
}
