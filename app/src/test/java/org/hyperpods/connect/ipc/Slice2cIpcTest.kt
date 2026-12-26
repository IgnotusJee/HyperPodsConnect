package org.hyperpods.connect.ipc

import android.app.Application
import android.app.BroadcastOptions
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Looper
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import moe.chenxy.headphones.core.device.DetectionConfidence
import moe.chenxy.headphones.core.device.DetectionEvidence
import moe.chenxy.headphones.core.device.DeviceCandidate
import moe.chenxy.headphones.core.device.DeviceId
import moe.chenxy.headphones.core.device.TransportKind
import moe.chenxy.headphones.core.device.VendorId
import moe.chenxy.headphones.core.driver.DriverSessionContext
import moe.chenxy.headphones.core.driver.HeadphoneDriverProvider
import moe.chenxy.headphones.core.driver.HeadphoneSession
import moe.chenxy.headphones.core.feature.CompatibilityLevel
import moe.chenxy.headphones.core.feature.DeviceProfile
import moe.chenxy.headphones.core.feature.DeviceTopology
import moe.chenxy.headphones.core.feature.EvidenceLevel
import moe.chenxy.headphones.core.feature.FeatureCapability
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.feature.FeatureValue
import moe.chenxy.headphones.core.feature.HeadphoneState
import moe.chenxy.headphones.core.feature.NoiseControlMode
import moe.chenxy.headphones.core.feature.ProtocolDescriptor
import moe.chenxy.headphones.core.operation.FailureReason
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.core.operation.OperationEvent
import moe.chenxy.headphones.core.operation.OperationPhase
import moe.chenxy.headphones.core.operation.OperationResult
import moe.chenxy.headphones.core.operation.RequestId
import moe.chenxy.headphones.core.session.DisconnectCause
import moe.chenxy.headphones.core.session.SessionState
import moe.chenxy.headphones.engine.DriverRegistry
import moe.chenxy.headphones.transport.android.AndroidAudioProfileConnections
import org.hyperpods.connect.config.ConfigManager
import org.hyperpods.connect.hook.registerNotificationAncTapReceiver
import org.hyperpods.connect.pods.HeadphoneSessionCoordinator
import org.hyperpods.connect.pods.notificationAncReceiver
import org.hyperpods.connect.runtime.bluetoothprocess.BluetoothProcessRuntimeHost
import org.hyperpods.connect.ui.state.HeadphoneUiStore
import org.hyperpods.connect.ui.state.acceptFixture
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class Slice2cIpcTest {
    private val app = RuntimeEnvironment.getApplication()

    @Before
    fun resetReceiverRegistration() {
        ReflectionHelpers.setStaticField(HeadphoneSnapshotReceiver::class.java, "registered", false)
    }

    @After
    fun clear() = HeadphoneUiStore.clear()

    @Test
    fun `cold idle is valid on the wire with no target and malformed idle is rejected`() {
        val idle = HeadphoneSnapshotPayload.coldIdle("cold-host", 123)
        fun decode(snapshot: HeadphoneSnapshotPayload) = HeadphoneIpcContract.decodeSnapshot(
            HeadphoneIpcContract.eventIntent(snapshot, "request", HeadphoneIpcContract.MODULE_PACKAGE),
        )
        assertEquals(idle, decode(idle))
        assertFalse(idle.commandTarget().isValid)
        assertNull(decode(idle.copy(snapshotRevision = 1)))
        assertNull(decode(idle.copy(deviceId = "unexpected-device")))
    }

    @Test
    fun `session and result requests have distinct explicit bindings`() {
        val selection = HeadphoneCommandTarget("", "bt:112233445566", 0, null)
        val target = selection.copy(hostInstanceId = "host", generationId = 1, vendorId = "SONY")
        val select = IpcCommandPayload(HeadphoneIpcContract.TYPE_CONNECT_DEVICE)
        val release = IpcCommandPayload(HeadphoneIpcContract.TYPE_DISCONNECT_DEVICE, originalRequestId = "selection")
        val query = IpcCommandPayload(HeadphoneIpcContract.TYPE_REQUEST_COMMAND_RESULT, originalRequestId = "write")
        val refresh = IpcCommandPayload(HeadphoneIpcContract.TYPE_REFRESH_ALL)
        assertEquals(selection, HeadphoneIpcContract.decodeCommand(
            HeadphoneIpcContract.commandIntent(select, "selection", selection))?.target)
        assertEquals(selection, HeadphoneIpcContract.decodeCommand(
            HeadphoneIpcContract.commandIntent(release, "cancel", selection))?.target)
        assertEquals(query, HeadphoneIpcContract.decodeCommand(
            HeadphoneIpcContract.commandIntent(query, "query", target))?.payload)
        assertFalse(IpcCommandValidator.validEnvelope(query, "write", target))
        assertFalse(IpcCommandValidator.validEnvelope(query, "query", null))
        assertFalse(IpcCommandValidator.validEnvelope(refresh, "write", selection))
        assertFalse(IpcCommandValidator.validEnvelope(refresh, "write", null))
    }

    @Test
    fun `notification relay shares Xiaomi identity on both taps and host rejects untrusted or stale delivery`() {
        val target = HeadphoneCommandTarget("host", "device", 1, "SONY")
        val action = NotificationActionContract.notificationTapIntent(target)
        val xiaomi = BroadcastEndpoint(HeadphoneIpcContract.XIAOMI_BLUETOOTH_PACKAGE)
        registerNotificationAncTapReceiver(xiaomi)
        assertEquals(Context.RECEIVER_NOT_EXPORTED, xiaomi.receiverFlags)
        val token = PendingIntent.getBroadcast(app, 1, action, PendingIntent.FLAG_IMMUTABLE)
        val dispatched = mutableListOf<NoiseControlMode>()
        var confirmed = NoiseControlMode.OFF
        var current = target
        val host = notificationAncReceiver(
            scope = CoroutineScope(Dispatchers.Main.immediate),
            currentTarget = { current },
            writableModes = { listOf("NOISE_CANCELLATION", "OFF") },
            confirmedMode = { confirmed },
            execute = { binding, command ->
                assertEquals(target, binding)
                confirmed = command.mode
                dispatched += confirmed
            },
        )
        repeat(2) {
            token.send()
            val tap = shadowOf(app).broadcastIntents.last { it.action == NotificationActionContract.ACTION_NOTIFICATION_TAP }
            assertEquals(xiaomi.packageName, tap.`package`)
            deliver(xiaomi.receiver, xiaomi, tap, sender = null)
            val forwarded = xiaomi.sent.last()
            assertEquals(target, NotificationActionContract.cycleTarget(forwarded, target))
            deliver(host, app, forwarded, xiaomi.packageName)
            shadowOf(Looper.getMainLooper()).idle()
        }
        val forwarded = xiaomi.sent.last()
        deliver(host, app, forwarded, sender = null)
        deliver(host, app, forwarded, sender = "untrusted")
        current = target.copy(generationId = 2)
        deliver(host, app, forwarded, xiaomi.packageName)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(NoiseControlMode.NOISE_CANCELLATION, NoiseControlMode.OFF), dispatched)
    }

    @Test
    fun `initial host establishes from delayed cold idle then immediately recovers the newer Ready revision`() {
        recoverNewerSnapshot(replacement = false)
    }

    @Test
    fun `disconnect and reconnect through another context dispatches exactly two authorized ANC taps`() {
        val host = BluetoothProcessRuntimeHost
        val coordinator = HeadphoneSessionCoordinator
        val lifecycle = checkNotNull(
            ReflectionHelpers.getField<CoroutineScope>(coordinator, "lifecycleScope").coroutineContext[Job],
        )
        val initialized = ReflectionHelpers.getField<AtomicBoolean>(host, "initialized")
        // Use the real session manager without starting unrelated host broadcast and presentation collectors.
        initialized.set(true)
        ReflectionHelpers.setField(host, "context", app)
        ReflectionHelpers.setField(host, "audioProfiles", AndroidAudioProfileConnections(app))
        val registry = ReflectionHelpers.getField<DriverRegistry>(host, "registry")
        val device = selectionDevice()
        val prefs = app.getSharedPreferences("anc-lifecycle", Context.MODE_PRIVATE)
        val first = ReceiverContext()
        val second = ReceiverContext()
        val dispatches = LinkedBlockingQueue<NoiseControlMode>()
        val provider = AncTestDriver(DeviceId.fromAddress(device.address), dispatches)
        registry.register(provider)

        fun connect(context: ReceiverContext) = runBlocking {
            coordinator.connectPod(context, device, prefs)
            withTimeout(5_000) {
                host.snapshot.filterNotNull().first {
                    it.connection is SessionState.Ready && it.profile?.vendorId == provider.vendorId
                }
            }
        }

        var activeContext = first
        try {
            connect(first)
            assertEquals(2, first.receivers.size)
            coordinator.disconnectedPod(first, device)
            activeContext = second
            val snapshot = connect(second)
            val tap = NotificationActionContract.notificationTapIntent(host.commandTarget(snapshot))
            repeat(2) {
                val forwarded = checkNotNull(NotificationActionContract.forwardTap(tap))
                for (context in listOf(first, second)) {
                    context.receivers.filterValues { it.hasAction(forwarded.action) }.keys.forEach { receiver ->
                        deliver(receiver, context, forwarded, HeadphoneIpcContract.XIAOMI_BLUETOOTH_PACKAGE)
                    }
                }
                shadowOf(Looper.getMainLooper()).idle()
            }
            runBlocking {
                withTimeout(5_000) {
                    while (lifecycle.children.any()) {
                        shadowOf(Looper.getMainLooper()).idle()
                        delay(1)
                    }
                }
            }
            assertEquals(listOf(NoiseControlMode.NOISE_CANCELLATION, NoiseControlMode.OFF), dispatches.toList())
            assertTrue(first.receivers.isEmpty())
            assertEquals(1, second.receivers.values.count { it.hasAction(NotificationActionContract.ACTION_CYCLE_ANC) })
        } finally {
            coordinator.disconnectedPod(activeContext, device)
            registry.unregister(provider.vendorId)
            initialized.set(false)
        }
    }

    @Test
    fun `same device LE Audio profile event replaces Classic and a Classic event can switch back`() {
        val host = BluetoothProcessRuntimeHost
        val coordinator = HeadphoneSessionCoordinator
        val lifecycle = ReflectionHelpers.getField<CoroutineScope>(coordinator, "lifecycleScope").coroutineContext
        val initialized = ReflectionHelpers.getField<AtomicBoolean>(host, "initialized")
        // Drive admission and presentation explicitly using the real manager.
        initialized.set(true)
        ReflectionHelpers.setField(host, "context", app)
        val registry = ReflectionHelpers.getField<DriverRegistry>(host, "registry")
        val device = selectionDevice()
        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        shadowOf(device).setType(BluetoothDevice.DEVICE_TYPE_DUAL)
        val id = DeviceId.fromAddress(device.address)
        val provider = AncTestDriver(id, LinkedBlockingQueue())
        registry.register(provider)
        val context = ReceiverContext()
        val prefs = app.getSharedPreferences("transport-lifecycle", Context.MODE_PRIVATE)

        fun awaitReady(transport: TransportKind) = runBlocking {
            withTimeout(5_000) {
                host.snapshot.filterNotNull().first {
                    it.deviceId == id && it.profile?.vendorId == provider.vendorId &&
                        it.connection is SessionState.Ready && it.connection.transport == transport
                }
            }
        }.also(coordinator::onEngineSnapshot)

        try {
            coordinator.connectPodAutomatically(context, device, prefs)
            val classic = awaitReady(TransportKind.CLASSIC_SPP)
            assertTrue(coordinator.isCurrentDevice(device))

            coordinator.connectPodFromProfile(context, device, prefs, profileGroupId = 7)
            val gatt = awaitReady(TransportKind.BLE_GATT)
            assertEquals(classic.generationId + 1, gatt.generationId)

            coordinator.connectPodFromProfile(context, device, prefs, profileGroupId = 7)
            assertEquals(gatt.generationId, host.snapshot.value?.generationId)

            coordinator.connectPodAutomatically(context, device, prefs)
            assertEquals(gatt.generationId + 1, awaitReady(TransportKind.CLASSIC_SPP).generationId)
        } finally {
            coordinator.disconnectedPod(context, device)
            runBlocking { host.disconnect(DisconnectCause.REQUESTED) }
            lifecycle.cancelChildren()
            shadowOf(Looper.getMainLooper()).idle()
            registry.unregister(provider.vendorId)
            initialized.set(false)
        }
    }

    @Test
    fun `delayed initial reply triggers a fresh resync for a different observed host`() {
        val client = newClient()
        val startup = client.lastCommand()
        val b = ready("B")
        client.snapshot(b)
        assertEquals(startup, client.lastCommand())

        val before = client.sent.size
        client.snapshot(ready("A"), startup.requestId)
        assertEquals("A", HeadphoneUiStore.state.value.hostInstanceId)
        assertFalse(HeadphoneUiStore.state.value.ownershipVerified)
        assertNull(HeadphoneUiStore.state.value.commandTarget())
        assertEquals(before + 1, client.sent.size)
        val followUp = client.lastCommand()
        assertEquals(HeadphoneIpcContract.TYPE_REQUEST_SNAPSHOT, followUp.payload.type)
        assertFalse(startup.requestId == followUp.requestId)

        client.snapshot(b, followUp.requestId)
        assertEquals(b.commandTarget(), HeadphoneUiStore.state.value.commandTarget())
        assertEquals(before + 1, client.sent.size)
    }

    @Test
    fun `replacement host establishes from delayed cold idle then immediately recovers the newer Ready revision`() {
        recoverNewerSnapshot(replacement = true)
    }

    private fun recoverNewerSnapshot(replacement: Boolean) {
        val client = newClient()
        if (replacement) client.snapshot(ready("old"), client.lastCommand().requestId)
        val current = ready("new", revision = 5)
        client.snapshot(current)
        client.snapshot(current.copy(snapshotRevision = 2))
        val request = client.lastCommand().requestId
        val before = client.sent.size
        client.snapshot(HeadphoneSnapshotPayload.coldIdle("new", 100), request)
        assertEquals("new", HeadphoneUiStore.state.value.hostInstanceId)
        assertEquals(0L, HeadphoneUiStore.state.value.snapshotRevision)
        assertEquals(before + 1, client.sent.size)
        val followUp = client.lastCommand()
        assertEquals(HeadphoneIpcContract.TYPE_REQUEST_SNAPSHOT, followUp.payload.type)
        assertFalse(request == followUp.requestId)
        client.snapshot(current, followUp.requestId)
        assertEquals(5L, HeadphoneUiStore.state.value.snapshotRevision)
        assertEquals(current.commandTarget(), HeadphoneUiStore.state.value.commandTarget())
        assertEquals(before + 1, client.sent.size)
    }

    @Test
    fun `terminal during invalidation settles on equal revision ack and never reaches a replacement`() {
        val client = newClient()
        val a = ready("A")
        val b = ready("B")
        client.snapshot(a, client.lastCommand().requestId)
        fun invalidateAndComplete(id: String) {
            HeadphoneCommandClient.execute(client, a.commandTarget(), write, id)
            assertEquals("QUEUED", HeadphoneUiStore.state.value.lastOperation?.phase)
            client.snapshot(b)
            assertNull(HeadphoneUiStore.state.value.commandTarget())
            client.result(terminal(id, a.commandTarget(), "A"))
            assertEquals("QUEUED", HeadphoneUiStore.state.value.lastOperation?.phase)
        }
        invalidateAndComplete("same")
        client.snapshot(a, client.lastCommand().requestId)
        assertEquals("STATE_CONFIRMED", HeadphoneUiStore.state.value.lastOperation?.phase)
        invalidateAndComplete("replacement")
        client.snapshot(b, client.lastCommand().requestId)
        assertEquals(b.commandTarget(), HeadphoneUiStore.state.value.commandTarget())
        assertNull(HeadphoneUiStore.state.value.lastOperation)
        client.result(terminal("replacement", a.commandTarget(), "A"))
        assertNull(HeadphoneUiStore.state.value.lastOperation)
    }

    @Test
    fun `cold host rejects a retired target and immediately becomes authoritative via resync`() {
        recoverAfterRestart(query = false)
    }

    @Test
    fun `cold host answers a lost command query without triggering readback or replay`() {
        recoverAfterRestart(query = true)
    }

    private fun recoverAfterRestart(query: Boolean) {
        val client = newClient()
        val a = ready("retired-host")
        client.snapshot(a, client.lastCommand().requestId)
        val host = BroadcastEndpoint(HeadphoneIpcContract.BLUETOOTH_HOST_PACKAGE)
        ReflectionHelpers.getField<AtomicBoolean>(BluetoothProcessRuntimeHost, "initialized").set(false)
        BluetoothProcessRuntimeHost.initialize(host)
        HeadphoneCommandClient.execute(client, a.commandTarget(), write, if (query) "lost-command" else "rejected-command")
        if (query) shadowOf(Looper.getMainLooper()).idleFor(4, TimeUnit.SECONDS)
        val request = client.sent.last()
        deliver(host.receiver, host, request, client.packageName)
        val result = checkNotNull(host.replies.poll(5, TimeUnit.SECONDS))
        val decoded = checkNotNull(HeadphoneIpcContract.decodeCommandResult(result))
        assertEquals(BluetoothProcessRuntimeHost.hostInstanceId, decoded.responderHostInstanceId)
        assertEquals(a.commandTarget(), decoded.target)
        assertEquals(if (query) CommandResultStatus.UNKNOWN else CommandResultStatus.TERMINAL, decoded.status)
        if (!query) assertEquals(FailureReason.GENERATION_INVALIDATED.name, decoded.operation?.failure)
        deliver(client.receiver, client, result, host.packageName)
        assertNull(HeadphoneUiStore.state.value.commandTarget())
        assertFalse(HeadphoneUiStore.state.value.ownershipVerified)
        assertEquals(HeadphoneIpcContract.TYPE_REQUEST_SNAPSHOT, client.lastCommand().payload.type)
        deliver(host.receiver, host, client.sent.last(), client.packageName)
        deliver(client.receiver, client, checkNotNull(host.replies.poll()), host.packageName)
        assertEquals(BluetoothProcessRuntimeHost.hostInstanceId, HeadphoneUiStore.state.value.hostInstanceId)
        assertEquals(0L, HeadphoneUiStore.state.value.snapshotRevision)
        assertTrue(HeadphoneUiStore.state.value.ownershipVerified)
        assertNull(HeadphoneUiStore.state.value.commandTarget())
        shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.SECONDS)
        assertEquals(listOf(write), client.commands().mapNotNull { it.payload.toFeatureCommand() })
    }

    @Test
    fun `same host generation invalidation requires a fresh correlated ack`() {
        val client = newClient()
        val a = ready("host")
        client.snapshot(a, client.lastCommand().requestId)
        val target = a.commandTarget()
        HeadphoneCommandClient.execute(client, target, write, "invalidated")
        val failure = OperationResult.failed(RequestId("invalidated"), FailureReason.GENERATION_INVALIDATED)
        client.result(terminal("invalidated", target, "host").copy(operation = failure.toPayload(write)))
        assertNull(HeadphoneUiStore.state.value.commandTarget())
        val resync = client.lastCommand()
        assertEquals(HeadphoneIpcContract.TYPE_REQUEST_SNAPSHOT, resync.payload.type)
        client.snapshot(a, resync.requestId)
        assertEquals(target, HeadphoneUiStore.state.value.commandTarget())
        assertEquals("FAILED", HeadphoneUiStore.state.value.lastOperation?.phase)
    }

    @Test
    fun `unsupported selection clears spinner and cancellation while A remains Ready`() {
        val client = newClient()
        val a = ready("host")
        client.snapshot(a, client.lastCommand().requestId)
        val b = select(client)
        val request = client.lastCommand()
        client.rejectSelection(request)
        assertNull(HeadphoneCommandClient.selection.value)
        assertTrue(HeadphoneUiStore.store.selectionRejected.value)
        assertEquals(a.commandTarget(), HeadphoneUiStore.state.value.commandTarget())
        assertNoCancel(client, b)
    }

    @Test
    fun `same device retry from Idle keeps its draft until correlated rejection`() {
        val client = newClient()
        val (device, _) = retrySameDevice(client, IpcConnectionState.IDLE)
        client.rejectSelection(client.lastCommand())
        assertNull(HeadphoneCommandClient.selection.value)
        assertTrue(HeadphoneUiStore.store.selectionRejected.value)
        assertEquals(HeadphoneIpcContract.TYPE_REQUEST_SNAPSHOT, client.lastCommand().payload.type)
        assertNoCancel(client, device)
    }

    @Test
    fun `same device retry from Failed keeps its draft until a Failed snapshot`() {
        val client = newClient()
        val (device, detecting) = retrySameDevice(client, IpcConnectionState.FAILED)
        client.snapshot(detecting.copy(snapshotRevision = 3, connection = IpcConnectionState.FAILED))
        assertNull(HeadphoneCommandClient.selection.value)
        assertTrue(HeadphoneUiStore.store.selectionRejected.value)
        assertNoCancel(client, device)
    }

    @Test
    fun `same device retry from Failed keeps its draft until timeout`() {
        val client = newClient()
        val (device, _) = retrySameDevice(client, IpcConnectionState.FAILED)
        shadowOf(Looper.getMainLooper()).idleFor(15, TimeUnit.SECONDS)
        assertNull(HeadphoneCommandClient.selection.value)
        assertTrue(HeadphoneUiStore.store.selectionRejected.value)
        assertEquals(HeadphoneIpcContract.TYPE_REQUEST_SNAPSHOT, client.lastCommand().payload.type)
        assertEquals(1, client.commands().count { it.payload.type == HeadphoneIpcContract.TYPE_CONNECT_DEVICE })
        assertNoCancel(client, device)
    }

    @Test
    fun `replacement host clears selection and prevents obsolete cancellation`() {
        val client = newClient()
        client.snapshot(ready("A"), client.lastCommand().requestId)
        val b = select(client)
        val replacement = HeadphoneSnapshotPayload.coldIdle("B", 100)
        client.snapshot(replacement)
        client.snapshot(replacement, client.lastCommand().requestId)
        assertNull(HeadphoneCommandClient.selection.value)
        assertEquals("B", HeadphoneUiStore.state.value.hostInstanceId)
        assertNoCancel(client, b)
    }

    @Test
    fun `interrupted selection clears spinner and obsolete cancellation when another device becomes Ready`() {
        val client = newClient()
        client.snapshot(ready("host"), client.lastCommand().requestId)
        val b = select(client)
        val target = checkNotNull(client.lastCommand().target)
        client.snapshot(ready("host", 2, 2).copy(deviceId = target.deviceId,
            connection = IpcConnectionState.DETECTING, protocolReady = false))
        assertEquals(b.address, HeadphoneCommandClient.selection.value?.address)
        val c = ready("host", 3, 3).copy(deviceId = "C")
        client.snapshot(c)
        assertNull(HeadphoneCommandClient.selection.value)
        assertEquals(c.commandTarget(), HeadphoneUiStore.state.value.commandTarget())
        assertNoCancel(client, b)
    }

    @Test
    fun `lost selection completion expires without sending a cancellation or retrying the selection`() {
        val client = newClient()
        client.snapshot(ready("host"), client.lastCommand().requestId)
        val b = select(client)
        shadowOf(Looper.getMainLooper()).idleFor(15, TimeUnit.SECONDS)
        assertNull(HeadphoneCommandClient.selection.value)
        assertNoCancel(client, b)
        assertEquals(1, client.commands().count { it.payload.type == HeadphoneIpcContract.TYPE_CONNECT_DEVICE })
    }

    @Test
    fun `authoritative disconnect in the same generation clears an outstanding selection`() {
        val client = newClient()
        val a = ready("host")
        client.snapshot(a, client.lastCommand().requestId)
        val b = select(client)
        client.snapshot(a.copy(snapshotRevision = 2, connection = IpcConnectionState.IDLE, protocolReady = false))
        assertNull(HeadphoneCommandClient.selection.value)
        assertNoCancel(client, b)
    }

    @Test
    fun `timeout queries before readback and only unknown for the exact ready target refreshes`() {
        HeadphoneSnapshotReceiver.register(app)
        val first = HeadphoneSnapshotPayload.coldIdle("host", 10).copy(deviceId = "A", generationId = 1,
            snapshotRevision = 1, vendorId = "SONY", connection = IpcConnectionState.READY, protocolReady = true)
        assertTrue(HeadphoneUiStore.acceptFixture(first))
        val a = first.commandTarget()
        fun sent() = shadowOf(app).broadcastIntents.mapNotNull(HeadphoneIpcContract::decodeCommand)
        fun unknown(requestId: String) {
            HeadphoneCommandClient.execute(app, a, FeatureCommand.SetLowLatency(true), requestId)
            shadowOf(Looper.getMainLooper()).idleFor(4, TimeUnit.SECONDS)
            val sentQuery = sent().last()
            assertEquals(HeadphoneIpcContract.TYPE_REQUEST_COMMAND_RESULT, sentQuery.payload.type)
            assertEquals(requestId, sentQuery.payload.originalRequestId)
            HeadphoneCommandClient.onResult(app, CommandResultReply(
                sentQuery.requestId, requestId, a.hostInstanceId, a, CommandResultStatus.UNKNOWN,
            ))
        }
        unknown("same")
        assertEquals(FeatureCommand.Refresh(moe.chenxy.headphones.core.feature.FeatureId.LOW_LATENCY),
            sent().last().payload.toFeatureCommand())
        assertEquals(a, sent().last().target)

        HeadphoneCommandClient.execute(app, a, FeatureCommand.SetLowLatency(true), "old")
        assertTrue(HeadphoneUiStore.acceptFixture(first.copy(deviceId = "B", generationId = 2, snapshotRevision = 2)))
        shadowOf(Looper.getMainLooper()).idleFor(4, TimeUnit.SECONDS)
        val oldQuery = sent().last { it.payload.originalRequestId == "old" }
        val sentBefore = sent().size
        HeadphoneCommandClient.onResult(app, CommandResultReply(
            oldQuery.requestId, "old", a.hostInstanceId, a, CommandResultStatus.UNKNOWN,
        ))
        assertEquals(sentBefore, sent().size)
        assertEquals(2, sent().count { it.payload.type == HeadphoneIpcContract.TYPE_SET_LOW_LATENCY })
    }

    @Test
    fun `auto low latency is persisted and config invalidation carries no command`() {
        val local = app.getSharedPreferences("slice-config", Context.MODE_PRIVATE)
        val remote = app.getSharedPreferences("slice-remote-config", Context.MODE_PRIVATE)
        local.edit().putBoolean("auto_game_mode", true).commit()
        assertTrue(ConfigManager.refreshFromPrefs(local).autoLowLatencyEnabled)
        assertTrue(ConfigManager.syncAutoLowLatency(local, remote))
        assertFalse(ConfigManager.syncAutoLowLatency(local, remote))
        assertTrue(ConfigManager.refreshFromPrefs(remote).autoLowLatencyEnabled)
        ConfigManager.updateAutoLowLatency(local, null, false)
        assertTrue(ConfigManager.syncAutoLowLatency(local, remote))
        assertFalse(ConfigManager.refreshFromPrefs(remote).autoLowLatencyEnabled)
        assertFalse(ConfigManager.refreshFromPrefs(local).autoLowLatencyEnabled)
        ModuleConfigContract.invalidate(app, HeadphoneIpcContract.BLUETOOTH_HOST_PACKAGE)
        val event = shadowOf(app).broadcastIntents.last()
        assertEquals(ModuleConfigContract.ACTION_CONFIG_CHANGED, event.action)
        assertEquals(HeadphoneIpcContract.BLUETOOTH_HOST_PACKAGE, event.`package`)
        assertNull(HeadphoneIpcContract.decodeCommand(event))
        assertEquals(IpcSenderPolicy.moduleOnly, IpcSenderPolicy.allowedControlSenders(event.action))
    }

    private val write = FeatureCommand.SetLowLatency(true)

    private fun ready(host: String, generation: Long = 1, revision: Long = 1) =
        HeadphoneSnapshotPayload.coldIdle(host, 100).copy(deviceId = "device", generationId = generation,
            snapshotRevision = revision, vendorId = "SONY", connection = IpcConnectionState.READY, protocolReady = true)

    private fun terminal(id: String, target: HeadphoneCommandTarget, responder: String) =
        CommandResultReply(id, id, responder, target, CommandResultStatus.TERMINAL,
            OperationResult(RequestId(id), OperationPhase.STATE_CONFIRMED).toPayload(write), IpcCommandPayload.from(write))

    private fun newClient() = BroadcastEndpoint(HeadphoneIpcContract.MODULE_PACKAGE).also(HeadphoneSnapshotReceiver::register)

    private fun selectionDevice() = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("11:22:33:44:55:66")

    private fun select(client: BroadcastEndpoint) =
        selectionDevice().also {
            HeadphoneCommandClient.selectDevice(client, it)
            assertEquals(it.address, HeadphoneCommandClient.selection.value?.address)
        }

    private fun retrySameDevice(
        client: BroadcastEndpoint,
        initial: IpcConnectionState,
    ): Pair<BluetoothDevice, HeadphoneSnapshotPayload> {
        val device = selectionDevice()
        val idleOrFailed = ready("host").copy(deviceId = DeviceId.fromAddress(device.address).value,
            connection = initial, protocolReady = false)
        client.snapshot(idleOrFailed, client.lastCommand().requestId)
        assertEquals(idleOrFailed.deviceId, HeadphoneUiStore.state.value.deviceId)
        select(client)
        val draft = checkNotNull(HeadphoneCommandClient.selection.value)
        val detecting = idleOrFailed.copy(generationId = 2, snapshotRevision = 2, connection = IpcConnectionState.DETECTING)
        client.snapshot(detecting)
        assertEquals(2L, HeadphoneUiStore.state.value.generationId)
        assertEquals(draft, HeadphoneCommandClient.selection.value)
        return device to detecting
    }

    private fun assertNoCancel(client: BroadcastEndpoint, device: BluetoothDevice) {
        val before = client.sent.size
        HeadphoneCommandClient.disconnectDevice(client, device)
        assertEquals(before, client.sent.size)
    }

    private inner class ReceiverContext : ContextWrapper(app) {
        val receivers = mutableMapOf<BroadcastReceiver, IntentFilter>()

        override fun getApplicationContext(): Context = this

        override fun getSystemService(name: String): Any? =
            if (name == "statusbar") null else super.getSystemService(name)

        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, flags: Int): Intent? {
            receivers[checkNotNull(receiver)] = filter
            return null
        }

        override fun unregisterReceiver(receiver: BroadcastReceiver) {
            checkNotNull(receivers.remove(receiver))
        }
    }

    private class AncTestDriver(
        private val device: DeviceId,
        private val dispatches: LinkedBlockingQueue<NoiseControlMode>,
    ) : HeadphoneDriverProvider {
        override val vendorId = VendorId("test-anc")

        override fun inspect(candidate: DeviceCandidate): DetectionEvidence? =
            if (candidate.identity.id == device) {
                DetectionEvidence(vendorId, DetectionConfidence.TRANSPORT_EVIDENCE, listOf("test"),
                    candidate.availableTransports.toList())
            } else null

        override suspend fun createSession(context: DriverSessionContext) = object : HeadphoneSession {
            private val transport = context.candidate.availableTransports.first()
            override val connection = MutableStateFlow<SessionState>(SessionState.Idle(device, 1))
            override val profile = MutableStateFlow(DeviceProfile(
                context.candidate.identity, vendorId, null, null, DeviceTopology.HEADBAND, transport,
                ProtocolDescriptor("test"), mapOf(FeatureId.NOISE_CONTROL to FeatureCapability(
                    FeatureId.NOISE_CONTROL, true, true, EvidenceLevel.VERIFIED, setOf(transport),
                    allowedValues = setOf("OFF", "NOISE_CANCELLATION"),
                )), CompatibilityLevel.CONTROLLED,
            ))
            override val state = MutableStateFlow(HeadphoneState(noiseControl = FeatureValue(confirmed = NoiseControlMode.OFF)))
            override val operations = emptyFlow<OperationEvent>()

            override suspend fun connect() {
                connection.value = SessionState.Ready(device, 1, transport)
            }

            override suspend fun refresh(featureIds: Set<FeatureId>) = Unit

            override suspend fun execute(command: FeatureCommand, requestId: RequestId?): OperationResult {
                val mode = (command as FeatureCommand.SetNoiseControl).mode
                state.value = state.value.copy(noiseControl = FeatureValue(confirmed = mode))
                dispatches.add(mode)
                return OperationResult(checkNotNull(requestId), OperationPhase.READ_BACK_CONFIRMED)
            }

            override suspend fun disconnect(cause: DisconnectCause) = Unit
        }
    }

    private inner class BroadcastEndpoint(private val identity: String) : ContextWrapper(app) {
        lateinit var receiver: BroadcastReceiver
        var receiverFlags: Int = 0
        val replies = LinkedBlockingQueue<Intent>()
        val sent = mutableListOf<Intent>()

        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = identity

        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, flags: Int): Intent? {
            this.receiver = checkNotNull(receiver)
            receiverFlags = flags
            return null
        }

        override fun sendBroadcast(intent: Intent, receiverPermission: String?, options: Bundle?) {
            val broadcastOptions = BroadcastOptions.makeBasic()
            val deliveredOptions = ReflectionHelpers.callConstructor(BroadcastOptions::class.java,
                ReflectionHelpers.ClassParameter.from(Bundle::class.java, options))
            assertFalse(ReflectionHelpers.callInstanceMethod<Boolean>(broadcastOptions, "isShareIdentityEnabled"))
            assertTrue(ReflectionHelpers.callInstanceMethod<Boolean>(deliveredOptions, "isShareIdentityEnabled"))
            if (identity == HeadphoneIpcContract.BLUETOOTH_HOST_PACKAGE) replies.add(intent)
            else sent.add(intent)
        }

        fun commands() = sent.mapNotNull(HeadphoneIpcContract::decodeCommand)
        fun lastCommand() = commands().last()

        fun snapshot(snapshot: HeadphoneSnapshotPayload, id: String? = null) {
            deliver(receiver, this, HeadphoneIpcContract.eventIntent(snapshot, id, identity),
                HeadphoneIpcContract.BLUETOOTH_HOST_PACKAGE)
        }

        fun result(reply: CommandResultReply) {
            deliver(receiver, this, HeadphoneIpcContract.commandResultIntent(reply, identity),
                HeadphoneIpcContract.BLUETOOTH_HOST_PACKAGE)
        }

        fun rejectSelection(request: IpcCommandEnvelope) {
            result(CommandResultReply(request.requestId, request.requestId, "host", checkNotNull(request.target),
                CommandResultStatus.TERMINAL, OperationPayload(request.requestId, phase = "FAILED",
                    failure = "NOT_SUPPORTED", detail = null, atMillis = 100, operationKind = request.payload.type),
                request.payload))
        }
    }

    private fun deliver(receiver: BroadcastReceiver, context: Context, intent: Intent, sender: String?) {
        // Robolectric doesn't populate the framework's sharing-identity fields on delivery.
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
}
