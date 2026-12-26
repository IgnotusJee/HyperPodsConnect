package org.hyperpods.connect.ipc

import android.content.Context
import android.bluetooth.BluetoothDevice
import moe.chenxy.headphones.core.device.DeviceId
import android.os.Handler
import android.os.Looper
import java.util.UUID
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.core.operation.FailureReason
import moe.chenxy.headphones.core.operation.OperationPhase
import moe.chenxy.headphones.core.operation.OperationResult
import moe.chenxy.headphones.core.operation.RequestId
import org.hyperpods.connect.ui.state.HeadphoneUiStore

/** Brand-neutral command entry point shared by App UI and HyperOS adapters. */
object HeadphoneCommandClient {
    private val main = Handler(Looper.getMainLooper())
    private data class Pending(
        val target: HeadphoneCommandTarget,
        val command: FeatureCommand,
        var queryId: String? = null,
        var queries: Int = 0,
    )
    private val pending = mutableMapOf<String, Pending>()

    fun execute(
        context: Context,
        target: HeadphoneCommandTarget,
        command: FeatureCommand,
        requestId: String = UUID.randomUUID().toString(),
    ): String {
        val appContext = context.applicationContext ?: context
        HeadphoneSnapshotReceiver.register(appContext)
        val dispatch = Runnable {
            if (pending.containsKey(requestId) || pending.size >= 64 ||
                HeadphoneUiStore.state.value.commandTarget() != target
            ) return@Runnable
            val entry = Pending(target, command)
            pending[requestId] = entry
            if (entry.command.isMutation()) {
                val queued = OperationResult(RequestId(requestId), OperationPhase.QUEUED)
                HeadphoneUiStore.store.acceptResult(target, queued.toPayload(command))
            }
            send(context, target, IpcCommandPayload.from(command), requestId)
            main.postDelayed({
                if (pending[requestId] === entry) query(appContext, requestId, entry)
            }, RESULT_TIMEOUT_MILLIS)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) dispatch.run() else main.post(dispatch)
        return requestId
    }

    internal data class Selection(val requestId: String, val target: HeadphoneCommandTarget, val address: String)
    internal val selection get() = HeadphoneUiStore.store.selection

    internal fun selectDevice(context: Context, device: BluetoothDevice) {
        val appContext = context.applicationContext ?: context
        HeadphoneSnapshotReceiver.register(appContext)
        val selection = Selection(
            UUID.randomUUID().toString(),
            HeadphoneCommandTarget(HeadphoneUiStore.state.value.hostInstanceId.orEmpty(),
                DeviceId.fromAddress(device.address).value, 0, null),
            device.address,
        )
        HeadphoneUiStore.store.beginSelection(selection)
        send(appContext, selection.target, IpcCommandPayload(HeadphoneIpcContract.TYPE_CONNECT_DEVICE), selection.requestId)
        main.postDelayed({
            if (HeadphoneUiStore.store.finishSelection(selection.requestId, selection.target, rejected = true)) {
                HeadphoneSnapshotReceiver.requestSnapshot(appContext)
            }
        }, SELECTION_TIMEOUT_MILLIS)
    }

    internal fun disconnectDevice(context: Context, device: BluetoothDevice) {
        val deviceId = DeviceId.fromAddress(device.address).value
        val target = HeadphoneUiStore.state.value.commandTarget()?.takeIf { it.deviceId == deviceId }
        val selection = selection.value?.takeIf { it.target.deviceId == deviceId }
        if (selection != null && !HeadphoneUiStore.store.finishSelection(selection.requestId, selection.target)) return
        val binding = target ?: selection?.target ?: return
        send(context, binding, IpcCommandPayload(HeadphoneIpcContract.TYPE_DISCONNECT_DEVICE,
            originalRequestId = selection?.requestId?.takeIf { target == null }), UUID.randomUUID().toString())
    }

    internal fun onResult(context: Context, reply: CommandResultReply) {
        val original = reply.originalRequestId
        if (reply.isSelection) {
            val failure = reply.operation?.failure
            if (HeadphoneUiStore.store.finishSelection(original, reply.target,
                    rejected = failure != null && failure != FailureReason.GENERATION_INVALIDATED.name
                )
            ) {
                if (reply.target.hostInstanceId.isNotEmpty()) {
                    HeadphoneUiStore.store.invalidateFromResult(reply.target, reply.responderHostInstanceId, invalidated = false)
                }
                HeadphoneSnapshotReceiver.requestSnapshot(context)
            }
            return
        }
        val entry = pending[original] ?: return
        if (entry.target != reply.target ||
            (reply.status != CommandResultStatus.UNKNOWN && reply.command?.toFeatureCommand() != entry.command)
        ) return
        val queried = entry.queryId == reply.requestId
        if (!queried && (reply.requestId != original || reply.status != CommandResultStatus.TERMINAL)) return
        val invalidated = reply.operation?.failure == FailureReason.GENERATION_INVALIDATED.name
        if (reply.responderHostInstanceId != entry.target.hostInstanceId || invalidated) {
            clearUnknown(original, entry, reply.operation)
            if (HeadphoneUiStore.store.invalidateFromResult(entry.target, reply.responderHostInstanceId, invalidated)) {
                HeadphoneSnapshotReceiver.requestSnapshot(context)
            }
            return
        }
        when (reply.status) {
            CommandResultStatus.TERMINAL -> {
                pending.remove(original)
                reply.operation?.let { HeadphoneUiStore.store.acceptResult(entry.target, it) }
            }
            CommandResultStatus.UNKNOWN -> {
                clearUnknown(original, entry)
                val feature = entry.command.featureId
                if (feature != null && entry.command.isMutation() &&
                    HeadphoneUiStore.state.value.commandTarget() == entry.target
                ) {
                    execute(context, entry.target, FeatureCommand.Refresh(feature))
                }
            }
            CommandResultStatus.IN_FLIGHT -> {
                entry.queryId = null
                main.postDelayed({
                    if (pending[original] === entry) query(context, original, entry)
                }, RESULT_TIMEOUT_MILLIS)
            }
        }
    }

    private fun query(context: Context, original: String, entry: Pending) {
        if (entry.queries >= 3) {
            clearUnknown(original, entry)
            HeadphoneSnapshotReceiver.requestSnapshot(context)
            return
        }
        entry.queries++
        val id = UUID.randomUUID().toString()
        entry.queryId = id
        send(context, entry.target,
            IpcCommandPayload(HeadphoneIpcContract.TYPE_REQUEST_COMMAND_RESULT, originalRequestId = original), id)
        main.postDelayed({
            if (pending[original] === entry && entry.queryId == id) query(context, original, entry)
        }, RESULT_TIMEOUT_MILLIS)
    }

    private fun clearUnknown(original: String, entry: Pending, operation: OperationPayload? = null) {
        pending.remove(original)
        if (!entry.command.isMutation()) return
        val timeout = OperationResult(RequestId(original), OperationPhase.TIMED_OUT, FailureReason.TIMEOUT)
        HeadphoneUiStore.store.acceptResult(entry.target, operation ?: timeout.toPayload(entry.command))
    }

    private fun send(context: Context, target: HeadphoneCommandTarget, payload: IpcCommandPayload, id: String) {
        context.sendIdentitySharedBroadcast(
            HeadphoneIpcContract.commandIntent(command = payload, requestId = id, target = target),
        )
    }

    private fun FeatureCommand.isMutation() = this != FeatureCommand.RefreshAll && this !is FeatureCommand.Refresh

    private const val RESULT_TIMEOUT_MILLIS = 4_000L
    private const val SELECTION_TIMEOUT_MILLIS = 15_000L
}
