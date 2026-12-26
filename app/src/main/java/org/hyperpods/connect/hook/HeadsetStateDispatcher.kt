package org.hyperpods.connect.hook

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothLeAudio
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import moe.chenxy.headphones.core.operation.FailureReason
import moe.chenxy.headphones.core.session.SessionState
import org.hyperpods.connect.ipc.HeadphoneCommandTarget
import org.hyperpods.connect.ipc.HeadphoneIpcContract
import org.hyperpods.connect.ipc.IpcCommandEnvelope
import org.hyperpods.connect.pods.HeadphoneSessionCoordinator
import org.hyperpods.connect.runtime.bluetoothprocess.BluetoothProcessRuntimeHost

object HeadsetStateDispatcher : HookContext() {
    private const val LE_AUDIO_GROUP_SETTLE_MS = 250L
    private var profileReceiverRegistered = false
    private val profileHandler by lazy(LazyThreadSafetyMode.NONE) { Handler(Looper.getMainLooper()) }
    private var pendingProfileConnect: Runnable? = null
    private var pendingProfileDevice: BluetoothDevice? = null
    private data class ExplicitSelection(val requestId: String, val target: HeadphoneCommandTarget, val generation: Long)
    private var explicitSelection: ExplicitSelection? = null

    override fun onHook() {
        runCatching {
            hookAfter(findMethod("com.android.bluetooth.btservice.AdapterService", "onCreate")) {
                (instance as? Context)?.let {
                    BluetoothProcessRuntimeHost.initialize(it)
                    registerProfileReceiver(it)
                }
            }
        }.onFailure {
            Log.w("HyperPodsConnect", "AdapterService.onCreate hook skipped", it)
        }

        hookAfter(findMethodByParamCount("com.android.bluetooth.a2dp.A2dpService", "handleConnectionStateChanged", 3)) {
            val currState = args[2] as Int
            val fromState = args[1] as Int
            val device = args[0] as BluetoothDevice?
            if (device == null || currState == fromState) {
                return@hookAfter
            }
            profileHandler.post {
                Log.d("HyperPodsConnect", "A2DP Connection State: $currState")
                val context = instance as ContextWrapper
                registerProfileReceiver(context)
                if (currState == BluetoothHeadset.STATE_CONNECTED) {
                    HeadphoneSessionCoordinator.connectPodAutomatically(context, device, prefs)
                } else if (currState == BluetoothHeadset.STATE_DISCONNECTING || currState == BluetoothHeadset.STATE_DISCONNECTED) {
                    HeadphoneSessionCoordinator.onBluetoothProfileDisconnected(
                        context,
                        device,
                        leAudioGroupId(device),
                    )
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerProfileReceiver(context: Context?) {
        if (context == null || profileReceiverRegistered) return
        context.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (context == null || intent?.action != BluetoothLeAudio.ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED) return
                val state = intent.getIntExtra(
                    BluetoothProfile.EXTRA_STATE,
                    -1,
                )
                val device = intent.getParcelableExtra(
                    BluetoothDevice.EXTRA_DEVICE,
                    BluetoothDevice::class.java,
                ) ?: return
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    scheduleProfileConnect(context, device)
                } else if (
                    state == BluetoothProfile.STATE_DISCONNECTING ||
                    state == BluetoothProfile.STATE_DISCONNECTED
                ) {
                    cancelPendingProfileConnect()
                    Log.d("HyperPodsConnect", "LE Audio profile disconnected")
                    HeadphoneSessionCoordinator.onBluetoothProfileDisconnected(context, device, leAudioGroupId(device))
                }
            }
        }, IntentFilter(BluetoothLeAudio.ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED), Context.RECEIVER_EXPORTED)
        profileReceiverRegistered = true
    }

    @SuppressLint("MissingPermission")
    internal fun handleSessionCommand(
        context: Context,
        envelope: IpcCommandEnvelope,
        completeSelection: (FailureReason?) -> Unit,
    ) {
        val target = envelope.target ?: return
        val host = BluetoothProcessRuntimeHost.hostInstanceId
        val selecting = envelope.payload.type == HeadphoneIpcContract.TYPE_CONNECT_DEVICE
        if (target.hostInstanceId.isNotEmpty() && target.hostInstanceId != host) {
            if (selecting) completeSelection(FailureReason.GENERATION_INVALIDATED)
            return
        }
        val current = BluetoothProcessRuntimeHost.snapshot.value
        val deviceId = target.deviceId.removePrefix("bt:")
        if (deviceId.length != 12 || "bt:$deviceId" != target.deviceId) return
        val address = deviceId.chunked(2).joinToString(":")
        if (!BluetoothAdapter.checkBluetoothAddress(address)) return
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) {
            if (selecting) completeSelection(FailureReason.NOT_CONNECTED)
            return
        }
        val device = adapter.getRemoteDevice(address)
        if (selecting) {
            cancelPendingProfileConnect()
            explicitSelection = null
            var completed = false
            HeadphoneSessionCoordinator.connectPod(context, device, prefs) { generation, rejected ->
                completed = true
                val latest = BluetoothProcessRuntimeHost.snapshot.value
                val failure = when {
                    rejected != null -> rejected
                    generation == null -> FailureReason.NOT_CONNECTED
                    latest?.generationId != generation || latest.deviceId.value != target.deviceId ->
                        FailureReason.GENERATION_INVALIDATED
                    latest.connection !is SessionState.Ready -> FailureReason.NOT_CONNECTED
                    else -> null
                }
                if (explicitSelection?.requestId == envelope.requestId) explicitSelection = null
                completeSelection(failure)
            }
            val selected = BluetoothProcessRuntimeHost.snapshot.value
            explicitSelection = selected?.takeIf {
                !completed && it.generationId != current?.generationId && it.deviceId.value == target.deviceId &&
                    it.connection !is SessionState.Ready && it.connection !is SessionState.Idle &&
                    it.connection !is SessionState.Failed
            }?.let { ExplicitSelection(envelope.requestId, target, it.generationId) }
            return
        }

        val selectionId = envelope.payload.originalRequestId
        val generation = if (selectionId == null) {
            current?.takeIf {
                it.connection !is SessionState.Idle && BluetoothProcessRuntimeHost.commandTarget(it) == target
            }?.generationId
        } else {
            val selection = explicitSelection?.takeIf { it.requestId == selectionId && it.target == target } ?: return
            current?.takeIf {
                it.deviceId.value == target.deviceId && it.generationId == selection.generation &&
                    it.connection !is SessionState.Ready && it.connection !is SessionState.Idle
            }?.generationId
        } ?: return
        explicitSelection = null
        if (pendingProfileDevice == device) cancelPendingProfileConnect()
        HeadphoneSessionCoordinator.disconnectedPod(context, device, generation)
    }

    private fun scheduleProfileConnect(context: Context, device: BluetoothDevice) {
        cancelPendingProfileConnect()
        val connect = Runnable {
            pendingProfileConnect = null
            pendingProfileDevice = null
            val groupId = leAudioGroupId(device)
            Log.i("HyperPodsConnect", "LE Audio group settled; starting session group=$groupId")
            HeadphoneSessionCoordinator.connectPodFromProfile(context, device, prefs, groupId)
        }
        pendingProfileDevice = device
        pendingProfileConnect = connect
        profileHandler.postDelayed(connect, LE_AUDIO_GROUP_SETTLE_MS)
    }

    private fun cancelPendingProfileConnect() {
        pendingProfileConnect?.let(profileHandler::removeCallbacks)
        pendingProfileConnect = null
        pendingProfileDevice = null
    }

    private fun leAudioGroupId(device: BluetoothDevice): Int? = runCatching {
        val serviceClass = findClass("com.android.bluetooth.le_audio.LeAudioService")
        val service = serviceClass.getDeclaredMethod("getLeAudioService")
            .apply { isAccessible = true }
            .invoke(null)
            ?: return@runCatching null
        val method = serviceClass.declaredMethods.firstOrNull {
            it.name == "getGroupId" &&
                it.parameterTypes.contentEquals(arrayOf(BluetoothDevice::class.java))
        } ?: return@runCatching null
        (method.apply { isAccessible = true }.invoke(service, device) as? Int)
            ?.takeIf { it >= 0 }
    }.onFailure {
        Log.w("HyperPodsConnect", "LE Audio group lookup unavailable", it)
    }.getOrNull()

}
