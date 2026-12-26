package org.hyperpods.connect.ipc

import android.app.Application
import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Looper
import java.time.Duration
import org.hyperpods.connect.runtime.bluetoothprocess.BluetoothProcessRuntimeHost
import org.hyperpods.connect.ui.state.HeadphoneUiStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class SnapshotReceiverContractTest {
    @Before
    fun resetReceiverRegistration() {
        ReflectionHelpers.setStaticField(HeadphoneSnapshotReceiver::class.java, "registered", false)
    }

    @After
    fun clear() = HeadphoneUiStore.clear()

    @Test
    fun `snapshot request shares identity and makes only one cached snapshot retry`() {
        val context = BroadcastEndpoint("org.hyperpods.connect", HeadphoneIpcContract.ACTION_HEADPHONE_EVENT)
        val requests = context.sent

        HeadphoneSnapshotReceiver.requestSnapshot(context)
        assertEquals(1, requests.size)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1))
        assertEquals(2, requests.size)
        for (intent in requests) {
            assertEquals("org.hyperpods.connect.action.HEADPHONE_COMMAND_V3", intent.action)
            assertEquals("com.android.bluetooth", intent.`package`)
            val command = HeadphoneIpcContract.decodeCommand(intent)
            assertNotNull(command)
            assertEquals(HeadphoneIpcContract.TYPE_REQUEST_SNAPSHOT, command?.payload?.type)
            assertNull(command?.target)
        }
    }

    @Test
    fun `snapshot round trip requires a trusted sender at both receivers`() {
        val client = BroadcastEndpoint("org.hyperpods.connect", HeadphoneIpcContract.ACTION_HEADPHONE_EVENT)
        val host = BroadcastEndpoint("com.android.bluetooth", HeadphoneIpcContract.ACTION_HEADPHONE_COMMAND)
        val runtime = BluetoothProcessRuntimeHost
        val commandReceiver = ReflectionHelpers.getField<BroadcastReceiver>(runtime, "commandReceiver")
        val oldHostContext = ReflectionHelpers.getField<Context?>(runtime, "context")
        try {
            ReflectionHelpers.setField(runtime, "context", host)
            HeadphoneSnapshotReceiver.register(client)
            val request = client.sent.single()
            val requestId = checkNotNull(HeadphoneIpcContract.decodeCommand(request)).requestId
            val rejectedSenders = listOf(null, "com.evil.untrusted")

            for (sender in rejectedSenders) {
                deliver(commandReceiver, host, request, sender)
                assertTrue("Snapshot command replied to sender $sender", host.sent.isEmpty())
            }

            deliver(commandReceiver, host, request, client.packageName)
            val reply = host.sent.single()
            assertEquals(client.packageName, reply.`package`)
            assertEquals(requestId, reply.getStringExtra(HeadphoneIpcContract.EXTRA_REQUEST_ID))
            val snapshot = checkNotNull(HeadphoneIpcContract.decodeSnapshot(reply))
            assertEquals(runtime.hostInstanceId, snapshot.hostInstanceId)

            val initialState = HeadphoneUiStore.state.value
            assertNull(initialState.hostInstanceId)
            for (sender in rejectedSenders) {
                deliver(client.receiver, client, reply, sender)
                assertEquals("Snapshot accepted from sender $sender", initialState, HeadphoneUiStore.state.value)
                assertEquals(listOf(request), client.sent)
            }

            deliver(client.receiver, client, reply, host.packageName)
            val accepted = HeadphoneUiStore.state.value
            assertEquals(snapshot.hostInstanceId, accepted.hostInstanceId)
            assertEquals(snapshot.snapshotRevision, accepted.snapshotRevision)
            assertTrue(accepted.ownershipVerified)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1))
            assertEquals(listOf(request), client.sent)
        } finally {
            ReflectionHelpers.setField(runtime, "context", oldHostContext)
        }
    }

    private fun deliver(receiver: BroadcastReceiver, context: Context, intent: Intent, sender: String?) {
        // Robolectric doesn't populate framework sender identity on broadcasts.
        val pending = ReflectionHelpers.newInstance(BroadcastReceiver.PendingResult::class.java)
        ReflectionHelpers.setField(pending, "mSentFromPackage", sender)
        ReflectionHelpers.setField(receiver, "mPendingResult", pending)
        try {
            assertEquals(sender, receiver.sentFromPackage)
            receiver.onReceive(context, intent)
        } finally {
            ReflectionHelpers.setField(receiver, "mPendingResult", null)
        }
    }

    private class BroadcastEndpoint(
        private val identity: String,
        private val action: String,
    ) : ContextWrapper(RuntimeEnvironment.getApplication()) {
        val sent = mutableListOf<Intent>()
        lateinit var receiver: BroadcastReceiver
            private set

        override fun getApplicationContext() = this

        override fun getPackageName() = identity

        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, flags: Int): Intent? {
            assertTrue(filter.hasAction(action))
            this.receiver = checkNotNull(receiver)
            return null
        }

        override fun sendBroadcast(intent: Intent, receiverPermission: String?, options: Bundle?) {
            assertTrue(BroadcastOptions.fromBundle(checkNotNull(options)).isShareIdentityEnabled)
            sent += intent
        }
    }
}
