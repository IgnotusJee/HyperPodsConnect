package org.hyperpods.connect.ipc

import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import org.hyperpods.connect.ui.state.HeadphoneUiState
import org.hyperpods.connect.ui.state.UiConnectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class HeadphoneCommandIntentTest {
    private val state = HeadphoneUiState(
        hostInstanceId = "host-A", deviceId = "device-A", generationId = 1, vendorId = "OPPO",
        connection = UiConnectionState.CONNECTED,
    )
    private val a = state.commandTarget()!!
    private val refresh = IpcCommandPayload(HeadphoneIpcContract.TYPE_REFRESH_ALL)

    @Test
    fun `command wire format requires a valid target and accepts a targetless snapshot request`() {
        val intent = HeadphoneIpcContract.commandIntent(refresh, target = a)
        assertEquals(a, HeadphoneIpcContract.decodeCommand(intent)?.target)
        listOf(
            HeadphoneIpcContract.EXTRA_HOST_INSTANCE_ID,
            HeadphoneIpcContract.EXTRA_DEVICE_ID,
            HeadphoneIpcContract.EXTRA_GENERATION_ID,
            HeadphoneIpcContract.EXTRA_VENDOR_ID,
        ).forEach { field ->
            assertNull(HeadphoneIpcContract.decodeCommand(Intent(intent).apply { removeExtra(field) }))
        }
        assertNull(HeadphoneIpcContract.decodeCommand(Intent(intent).apply {
            putExtra(HeadphoneIpcContract.EXTRA_GENERATION_ID, "1")
        }))
        val snapshot = HeadphoneIpcContract.commandIntent(IpcCommandPayload(HeadphoneIpcContract.TYPE_REQUEST_SNAPSHOT))
        assertTrue(IpcCommandValidator.isSnapshotRequest(HeadphoneIpcContract.decodeCommand(snapshot)!!))
    }

    @Test
    fun `old ANC PendingIntent keeps its target through replacement and host restart`() {
        val oldToken = ancToken(a)
        for (latest in listOf(
            state.copy(deviceId = "device-B", generationId = 2),
            state.copy(generationId = 2),
            state.copy(hostInstanceId = "host-restarted"),
        )) {
            val replacement = latest.commandTarget()!!
            assertNotEquals(oldToken, ancToken(replacement))
            val oldTarget = HeadphoneCommandTarget.readFrom(shadowOf(oldToken).savedIntent)
            assertEquals(a, oldTarget)
            assertFalse(IpcCommandValidator.targetsCurrentSession(
                IpcCommandEnvelope("notification", oldTarget, 1, refresh), replacement,
            ))
        }
    }

    private fun ancToken(target: HeadphoneCommandTarget): PendingIntent {
        val intent = Intent(HeadphoneActionContract.ACTION_CYCLE_ANC)
            .setPackage(HeadphoneIpcContract.BLUETOOTH_HOST_PACKAGE)
            .setIdentifier(target.intentIdentifier())
        target.writeTo(intent)
        return PendingIntent.getBroadcast(
            RuntimeEnvironment.getApplication(), 1, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
