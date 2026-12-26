package org.hyperpods.connect.runtime.bluetoothprocess

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.util.Log
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import moe.chenxy.headphones.core.device.DeviceCandidate
import moe.chenxy.headphones.core.device.DeviceId
import moe.chenxy.headphones.core.device.DeviceIdentity
import moe.chenxy.headphones.core.device.TransportKind
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.operation.FailureReason
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.core.operation.OperationEvent
import moe.chenxy.headphones.core.operation.OperationResult
import moe.chenxy.headphones.core.operation.RequestId
import moe.chenxy.headphones.core.session.DisconnectCause
import moe.chenxy.headphones.core.session.SessionState
import moe.chenxy.headphones.engine.ConnectionRequest
import moe.chenxy.headphones.engine.DriverRegistry
import moe.chenxy.headphones.engine.HeadphoneSessionManager
import moe.chenxy.headphones.engine.HeadphoneSnapshot
import moe.chenxy.headphones.engine.SessionTarget
import moe.chenxy.headphones.engine.SessionRuntimeHost
import moe.chenxy.headphones.transport.android.AndroidAudioProfileConnections
import moe.chenxy.headphones.transport.android.AndroidBluetoothTransportFactory
import org.hyperpods.connect.ipc.CommandResultReply
import org.hyperpods.connect.ipc.CommandResultStatus
import org.hyperpods.connect.ipc.OperationPayload
import org.hyperpods.connect.ipc.toPayload
import org.hyperpods.connect.ipc.HeadphoneCommandTarget
import org.hyperpods.connect.ipc.HeadphoneIpcContract
import org.hyperpods.connect.ipc.HeadphoneSnapshotPayload
import org.hyperpods.connect.ipc.IpcReplayGuard
import org.hyperpods.connect.ipc.IpcCommandPayload
import org.hyperpods.connect.ipc.IpcSenderPolicy
import org.hyperpods.connect.ipc.IpcCommandValidator
import org.hyperpods.connect.ipc.isSentFrom
import org.hyperpods.connect.ipc.sendIdentitySharedBroadcast
import org.hyperpods.connect.pods.HeadphoneSessionCoordinator
import org.hyperpods.connect.runtime.bluetoothprocess.driver.DefaultDriverCatalog
import org.hyperpods.connect.runtime.bluetoothprocess.driver.DriverSessionDiagnostics
import org.hyperpods.connect.BuildConfig
import org.hyperpods.connect.hook.HeadsetStateDispatcher

/**
 * The sole control-session authority in com.android.bluetooth.
 *
 * The app, MiLink and Xiaomi integrations only exchange versioned IPC with this
 * host. Re-entering an Activity merely requests the current StateFlow snapshot;
 * it never constructs another Bluetooth session.
 */
@SuppressLint("MissingPermission", "StaticFieldLeak")
object BluetoothProcessRuntimeHost : SessionRuntimeHost {
    private val initialized = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val registry = DriverRegistry()
    private val manager = HeadphoneSessionManager(registry, scope)
    internal val hostInstanceId = UUID.randomUUID().toString()
    private val controlReplayGuard = IpcReplayGuard()
    private val queryReplayGuard = IpcReplayGuard()
    private val commandResults = CommandResultLedger(SystemClock::elapsedRealtime)
    private lateinit var context: Context
    private lateinit var audioProfiles: AndroidAudioProfileConnections
    private var vendorEventJob: Job? = null
    private var vendorEventGeneration = -1L

    override val snapshot: StateFlow<HeadphoneSnapshot?> get() = manager.snapshot
    override val operations: Flow<OperationEvent> get() = manager.operations

    fun initialize(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        this.context = context.applicationContext ?: context
        audioProfiles = AndroidAudioProfileConnections(this.context)
        this.context.registerReceiver(commandReceiver, IntentFilter().apply {
            addAction(HeadphoneIpcContract.ACTION_HEADPHONE_COMMAND)
        }, Context.RECEIVER_EXPORTED)
        collectHostSnapshots(scope, manager.snapshot, publish = { publishSnapshot(it) }) { value ->
            Log.d("HyperPodsConnect-Engine", snapshotLogMessage(value))
            if (!isCurrentSnapshot(value)) return@collectHostSnapshots
            attachVendorEvents(value)
            // Notification and island effects consume the brand-neutral snapshot.
            withContext(Dispatchers.Main.immediate) {
                if (isCurrentSnapshot(value)) HeadphoneSessionCoordinator.onEngineSnapshot(value)
            }
        }
        scope.launch {
            manager.operations.collect { event ->
                HeadphoneSessionCoordinator.onEngineOperation(event)
            }
        }
    }

    suspend fun connectDevice(
        context: Context,
        device: BluetoothDevice,
        prefs: SharedPreferences,
        request: ConnectionRequest,
        onAdmission: () -> Unit,
    ): Long? {
        initialize(context)
        DefaultDriverCatalog.register(prefs, registry)
        return manager.connect(candidate(device, request), request) { vendorId ->
            AndroidBluetoothTransportFactory(
                this.context,
                device,
                DefaultDriverCatalog.gattDeviceResolver(this.context, vendorId),
            ).also {
                // The manager calls the factory only for a new owner, before publishing its snapshot.
                onAdmission()
            }
        }
    }

    fun canConnectFromProfile(prefs: SharedPreferences, device: BluetoothDevice): Boolean {
        DefaultDriverCatalog.register(prefs, registry)
        val candidate = candidate(device, ConnectionRequest.PROFILE_CONNECTED)
        val match = registry.resolve(candidate) ?: return false
        return DriverRegistry.canConnectFromProfile(match, candidate)
    }

    override suspend fun connect(
        candidate: DeviceCandidate,
        transportFactory: moe.chenxy.headphones.core.transport.TransportFactory,
    ): Long? = manager.connect(candidate, transportFactory)

    override suspend fun refresh(target: SessionTarget, featureIds: Set<FeatureId>) =
        manager.refresh(target, featureIds)

    override suspend fun execute(
        target: SessionTarget,
        command: FeatureCommand,
        requestId: RequestId?,
    ): OperationResult = manager.execute(target, command, requestId)

    internal suspend fun enableLowLatency(target: SessionTarget, expectedRevision: Long): OperationResult =
        manager.execute(target, FeatureCommand.SetLowLatency(true), null, expectedRevision)

    internal fun commandTarget(value: HeadphoneSnapshot): HeadphoneCommandTarget =
        HeadphoneCommandTarget(hostInstanceId, value.deviceId.value, value.generationId, value.profile?.vendorId?.value)

    private fun isCurrentSnapshot(value: HeadphoneSnapshot): Boolean =
        snapshot.value?.let {
            it.generationId == value.generationId && it.snapshotRevision == value.snapshotRevision
        } == true

    private fun executeAsync(
        key: CommandResultLedger.Key,
        identity: CommandResultLedger.Identity,
    ) {
        scope.launch {
            val target = identity.target
            val requestId = RequestId(key.requestId)
            val current = snapshot.value
            val result = try {
                when {
                    current == null || commandTarget(current) != target || current.connection is SessionState.Idle ->
                        OperationResult.failed(requestId, FailureReason.GENERATION_INVALIDATED)
                    else -> manager.execute(SessionTarget(DeviceId(target.deviceId), target.generationId),
                        identity.command, requestId)
                }
            } catch (_: CancellationException) {
                OperationResult.failed(requestId, FailureReason.CANCELLED)
            } catch (error: Exception) {
                Log.w("HyperPodsConnect-Engine", "Command failed", error)
                OperationResult.failed(requestId, FailureReason.TRANSPORT_ERROR)
            }
            commandResults.complete(key, result)
            val operation = result.toPayload(identity.command)
            sendResult(key.caller, CommandResultReply(
                key.requestId, key.requestId, hostInstanceId, target, CommandResultStatus.TERMINAL, operation,
                IpcCommandPayload.from(identity.command),
            ))
            snapshot.value?.takeIf { commandTarget(it) == target && it.connection is SessionState.Ready }
                ?.let { publishSnapshot(it, key.requestId, key.caller, operation.takeUnless {
                    identity.command == FeatureCommand.RefreshAll || identity.command is FeatureCommand.Refresh
                }) }
        }
    }

    private fun sendResult(caller: String, reply: CommandResultReply) {
        context.sendIdentitySharedBroadcast(HeadphoneIpcContract.commandResultIntent(reply, caller))
    }

    override suspend fun disconnect(cause: DisconnectCause) = manager.disconnect(cause)

    fun disconnectAsync(cause: DisconnectCause = DisconnectCause.REQUESTED, target: SessionTarget? = null) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { manager.disconnect(cause, target) }
    }

    internal suspend fun confirmedNoiseControl(target: HeadphoneCommandTarget) =
        manager.activeSession(SessionTarget(DeviceId(target.deviceId), target.generationId))
            ?.state?.value?.noiseControl?.confirmed

    suspend fun sendDebugFrame(target: HeadphoneCommandTarget, bytes: ByteArray, unlocked: () -> Boolean): Boolean {
        if (!BuildConfig.ALLOW_RAW_PROTOCOL_CONSOLE) return false
        val session = manager.activeSession(SessionTarget(DeviceId(target.deviceId), target.generationId))
        return DriverSessionDiagnostics.sendDebugFrame(session, bytes) {
            unlocked() && snapshot.value?.let { it.connection is SessionState.Ready && commandTarget(it) == target } == true
        }
    }

    private fun publishCurrentSnapshot(requestId: String, caller: String) {
        val current = snapshot.value
        if (current == null) {
            sendSnapshot(HeadphoneSnapshotPayload.coldIdle(hostInstanceId, System.currentTimeMillis()), requestId, caller)
        } else {
            publishSnapshot(current, requestId, caller)
        }
    }

    private fun publishSnapshot(
        value: HeadphoneSnapshot,
        requestId: String? = null,
        caller: String? = null,
        operation: OperationPayload? = null,
    ) {
        val payload = HeadphoneSnapshotPayload.from(value, hostInstanceId).copy(operation = operation)
        if (caller == null) {
            HeadphoneIpcContract.eventTargets.forEach { sendSnapshot(payload, null, it) }
        } else {
            sendSnapshot(payload, requestId, caller)
        }
    }

    private fun sendSnapshot(payload: HeadphoneSnapshotPayload, requestId: String?, caller: String) {
        context.sendIdentitySharedBroadcast(HeadphoneIpcContract.eventIntent(payload, requestId, caller))
    }

    private suspend fun attachVendorEvents(value: HeadphoneSnapshot) {
        val generation = value.generationId
        if (value.connection is SessionState.Idle || vendorEventGeneration != generation) {
            vendorEventJob?.cancel()
            vendorEventJob = null
            vendorEventGeneration = -1L
        }
        if (vendorEventGeneration == generation || value.connection is SessionState.Idle) return
        val session = manager.activeSession(SessionTarget(value.deviceId, generation)) ?: return
        vendorEventGeneration = generation
        vendorEventJob = DriverSessionDiagnostics.attach(
            context = context,
            session = session,
            scope = scope,
            generationId = generation,
            isCurrentGeneration = {
                snapshot.value?.let { it.generationId == generation && it.connection !is SessionState.Idle } == true
            },
        )
    }

    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!isSentFrom(IpcSenderPolicy.commandSenders)) return
            val caller = getSentFromPackage() ?: return
            val envelope = intent?.let(HeadphoneIpcContract::decodeCommand) ?: return
            val requestId = envelope.requestId
            val replayKey = "$caller:$requestId"
            if (IpcCommandValidator.isSnapshotRequest(envelope)) {
                if (controlReplayGuard.accept(replayKey, envelope.timestamp)) publishCurrentSnapshot(requestId, caller)
                return
            }
            if (IpcCommandValidator.isModuleSessionCommand(envelope.payload)) {
                if (caller in IpcSenderPolicy.moduleOnly && controlReplayGuard.accept(replayKey, envelope.timestamp)) {
                    HeadsetStateDispatcher.handleSessionCommand(this@BluetoothProcessRuntimeHost.context, envelope) { failure ->
                        val target = checkNotNull(envelope.target)
                        sendResult(caller, CommandResultReply(
                            requestId, requestId, hostInstanceId, target, CommandResultStatus.TERMINAL,
                            OperationPayload(requestId, phase = if (failure == null) "STATE_CONFIRMED" else "FAILED",
                                failure = failure?.name, detail = null, atMillis = System.currentTimeMillis(),
                                operationKind = envelope.payload.type),
                            envelope.payload,
                        ))
                    }
                }
                return
            }
            val target = envelope.target ?: return
            if (envelope.payload.type == HeadphoneIpcContract.TYPE_REQUEST_COMMAND_RESULT) {
                if (!queryReplayGuard.accept(replayKey, envelope.timestamp)) return
                val original = envelope.payload.originalRequestId ?: return
                sendResult(caller, commandResults.reply(CommandResultLedger.Key(caller, original), requestId, target, hostInstanceId))
                return
            }
            val command = envelope.payload.toFeatureCommand() ?: return
            val key = CommandResultLedger.Key(caller, requestId)
            val identity = CommandResultLedger.Identity(target, command)
            when (commandResults.reserve(key, identity, envelope.timestamp)) {
                CommandResultLedger.Admission.RESERVED -> executeAsync(key, identity)
                CommandResultLedger.Admission.DUPLICATE -> Unit
                CommandResultLedger.Admission.CONFLICT -> {
                    val rejected = OperationResult.failed(RequestId(requestId), FailureReason.VALUE_OUT_OF_RANGE,
                        "Request ID already belongs to another command")
                    sendResult(caller, CommandResultReply(requestId, requestId, hostInstanceId, target, CommandResultStatus.TERMINAL,
                        rejected.toPayload(command), IpcCommandPayload.from(command)))
                }
                CommandResultLedger.Admission.REJECTED -> Unit
            }
        }
    }

    internal fun candidate(
        device: BluetoothDevice,
        request: ConnectionRequest,
        isProfileConnected: (Int) -> Boolean = { audioProfiles.isConnected(device, it) },
    ): DeviceCandidate {
        val advertisedUuids = device.uuids?.map { it.uuid.toString() }?.toSet().orEmpty()
        val bonded = device.bondState == BluetoothDevice.BOND_BONDED
        val deviceType = device.type
        val identity = DeviceIdentity(
            id = DeviceId.fromAddress(device.address),
            vendorId = null,
            primaryAddress = device.address,
        )
        return DeviceCandidate(
            identity = identity,
            displayName = device.name,
            bonded = bonded,
            advertisedUuids = advertisedUuids,
            availableTransports = when (request) {
                ConnectionRequest.AUTOMATIC -> {
                    if (deviceType == BluetoothDevice.DEVICE_TYPE_LE) emptySet() else setOf(TransportKind.CLASSIC_SPP)
                }
                ConnectionRequest.PROFILE_CONNECTED -> setOf(TransportKind.BLE_GATT)
                ConnectionRequest.EXPLICIT -> {
                    val leAudioConnected = isProfileConnected(BluetoothProfile.LE_AUDIO)
                    explicitTransports(
                        bonded,
                        deviceType,
                        leAudioConnected,
                        classicAudioConnected = !leAudioConnected &&
                            (isProfileConnected(BluetoothProfile.A2DP) || isProfileConnected(BluetoothProfile.HEADSET)),
                    )
                }
            },
        )
    }

}

internal fun explicitTransports(
    bonded: Boolean,
    deviceType: Int,
    leAudioConnected: Boolean,
    classicAudioConnected: Boolean,
): Set<TransportKind> {
    val supportsClassic = deviceType != BluetoothDevice.DEVICE_TYPE_LE
    return when {
        leAudioConnected -> if (bonded) setOf(TransportKind.BLE_GATT) else emptySet()
        classicAudioConnected && supportsClassic -> setOf(TransportKind.CLASSIC_SPP)
        else -> buildSet {
            if (supportsClassic) add(TransportKind.CLASSIC_SPP)
            if (bonded) add(TransportKind.BLE_GATT)
        }
    }
}

private val BLUETOOTH_ADDRESS_PATTERN = Regex("(?i)(?:[0-9a-f]{2}:){5}[0-9a-f]{2}")

internal fun snapshotLogMessage(value: HeadphoneSnapshot): String {
    val failure = value.connection as? SessionState.Failed
    return "snapshot generation=${value.generationId} " +
        "vendor=${value.profile?.vendorId?.value} " +
        "transport=${value.profile?.transport} " +
        "connection=${value.connection::class.simpleName.orEmpty()} compatibility=" +
        "${value.profile?.compatibilityLevel} model=${value.profile?.model} " +
        "firmware=${value.state.firmware ?: value.profile?.firmware} " +
        "batteries=${value.state.batteries}" +
        if (failure == null) {
            ""
        } else {
            " failure=${failure.category}/${failure.cause}" +
                " detail=${failure.detail?.replace(BLUETOOTH_ADDRESS_PATTERN, "<redacted-address>")}"
        }
}

/** The host supplies a supervisor scope so presentation failure cannot cancel publication. */
internal fun collectHostSnapshots(
    scope: CoroutineScope,
    snapshots: StateFlow<HeadphoneSnapshot?>,
    publish: (HeadphoneSnapshot) -> Unit,
    present: suspend (HeadphoneSnapshot) -> Unit,
) {
    scope.launch { snapshots.collect { value -> value?.let(publish) } }
    scope.launch { snapshots.collect { value -> if (value != null) present(value) } }
}
