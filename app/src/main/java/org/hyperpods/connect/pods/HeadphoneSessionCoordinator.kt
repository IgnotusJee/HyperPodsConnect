package org.hyperpods.connect.pods

import android.annotation.SuppressLint
import android.app.StatusBarManager
import android.bluetooth.BluetoothDevice
import android.media.AudioManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.SystemClock
import android.os.PowerManager
import android.os.UserManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.launch
import moe.chenxy.headphones.core.device.DeviceId
import moe.chenxy.headphones.core.device.TransportKind
import moe.chenxy.headphones.core.feature.BatteryComponent
import moe.chenxy.headphones.core.feature.BatteryState
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.feature.HeadphoneState
import moe.chenxy.headphones.core.feature.WearComponent
import moe.chenxy.headphones.core.feature.NoiseControlMode as CoreNoiseControlMode
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.core.operation.FailureReason
import moe.chenxy.headphones.core.operation.OperationEvent
import moe.chenxy.headphones.core.operation.OperationPhase
import moe.chenxy.headphones.core.session.DisconnectCause
import moe.chenxy.headphones.core.session.SessionState
import moe.chenxy.headphones.engine.ConnectionRequest
import moe.chenxy.headphones.engine.HeadphoneSnapshot
import moe.chenxy.headphones.engine.SessionTarget
import org.hyperpods.connect.BuildConfig
import org.hyperpods.connect.config.ConfigManager
import org.hyperpods.connect.hook.Log
import org.hyperpods.connect.integration.HeadphonePresentationController
import org.hyperpods.connect.integration.HeadphonePresentationEffects
import org.hyperpods.connect.integration.HyperOsBluetoothBatteryBridge
import org.hyperpods.connect.ipc.IpcSenderPolicy
import org.hyperpods.connect.ipc.isSentFrom
import org.hyperpods.connect.runtime.bluetoothprocess.BluetoothProcessRuntimeHost
import org.hyperpods.connect.utils.SystemApisUtils
import org.hyperpods.connect.utils.SystemApisUtils.setIconVisibility
import org.hyperpods.connect.utils.miuiStrongToast.MiuiStrongToastUtil
import org.hyperpods.connect.utils.miuiStrongToast.MiuiStrongToastUtil.cancelPodsNotificationByMiuiBt
import org.hyperpods.connect.integration.HeadphoneBatteryPresentation
import org.hyperpods.connect.ipc.ModuleConfigContract
import org.hyperpods.connect.ipc.NotificationActionContract
import org.hyperpods.connect.ipc.RfcommDiagnosticsContract
import org.hyperpods.connect.ipc.HeadphoneCommandTarget
import org.hyperpods.connect.integration.BatterySlotPresentation

/**
 * Brand-neutral owner of the active Android headset session.
 *
 * Session authority and protocol work live in [BluetoothProcessRuntimeHost]. This coordinator
 * translates Android events and renders the effects selected by [HeadphonePresentationController].
 */
@SuppressLint("MissingPermission", "StaticFieldLeak")
object HeadphoneSessionCoordinator : HeadphonePresentationEffects {
    private const val TAG = "HyperPods-Session"

    private var mContext: Context? = null
    lateinit var mDevice: BluetoothDevice
    private lateinit var mPrefs: SharedPreferences

    private var mShowedConnectedToast = false
    private var lastKnownCaseBattery = 0
    private var lastKnownCaseCharging = false
    private var currentProfileGroupId: Int? = null
    private var receiverContext: Context? = null
    private val rawHexSessionGate = RawHexSessionGate(BuildConfig.ALLOW_RAW_PROTOCOL_CONSOLE)

    private val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val pendingSelection = PendingHeadphoneSelection()
    private var readyGeneration = -1L
    private val connectedPopupCoordinator = ConnectedPopupCoordinator()
    private val presentationController = HeadphonePresentationController(this)
    private val notificationAncReceiver = notificationAncReceiver(
        scope = lifecycleScope,
        currentTarget = {
            BluetoothProcessRuntimeHost.snapshot.value?.takeIf { it.connection is SessionState.Ready }
                ?.let(BluetoothProcessRuntimeHost::commandTarget)
        },
        writableModes = { target ->
            readySnapshot(target)?.profile?.takeIf { it.canWrite(FeatureId.NOISE_CONTROL) }
                ?.capability(FeatureId.NOISE_CONTROL)?.allowedValues
        },
        confirmedMode = BluetoothProcessRuntimeHost::confirmedNoiseControl,
        execute = { target, command -> BluetoothProcessRuntimeHost.execute(target.sessionTarget(), command) },
    )

    private val broadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!isSentFrom(IpcSenderPolicy.allowedControlSenders(intent?.action))) return
            intent?.let(::handleUIEvent)
        }
    }

    private fun handleUIEvent(intent: Intent) {
        when (intent.action) {
            RfcommDiagnosticsContract.ACTION_LOCK_ON_UI_CLOSE -> {
                rawHexSessionGate.lock()
            }
            ModuleConfigContract.ACTION_CONFIG_CHANGED -> {
                ConfigManager.refreshFromPrefs(mPrefs)
                BluetoothProcessRuntimeHost.snapshot.value?.takeIf { it.connection is SessionState.Ready }
                    ?.let { handleBatteryChanged(it, allowConnectedPresentation = false) }
            }
            RfcommDiagnosticsContract.ACTION_RFCOMM_LOG_CONNECT -> {
                if (!RfcommLog.isEnabled()) RfcommLog.setEnabled(true, mContext)
            }
            RfcommDiagnosticsContract.ACTION_RFCOMM_LOG_DISCONNECT -> RfcommLog.setEnabled(false)
            RfcommDiagnosticsContract.ACTION_RFCOMM_LOG_CLEAR -> RfcommLog.clear()
            RfcommDiagnosticsContract.ACTION_RFCOMM_DEBUG_UNLOCK -> {
                val token = intent.getStringExtra(
                    RfcommDiagnosticsContract.EXTRA_RFCOMM_DEBUG_SESSION_TOKEN,
                ).orEmpty()
                val target = ownedSnapshot(intent)?.let(BluetoothProcessRuntimeHost::commandTarget) ?: return
                if (rawHexSessionGate.unlock(token, target)) {
                    RfcommLog.w(mContext, "RFCOMM/DEBUG", "raw HEX unlocked for this debug-page session")
                } else {
                    RfcommLog.e(mContext, "RFCOMM/DEBUG", "raw HEX is unavailable in release builds")
                }
            }
            RfcommDiagnosticsContract.ACTION_RFCOMM_DEBUG_LOCK -> {
                rawHexSessionGate.lock(
                    intent.getStringExtra(RfcommDiagnosticsContract.EXTRA_RFCOMM_DEBUG_SESSION_TOKEN) ?: return,
                )
                RfcommLog.i(mContext, "RFCOMM/DEBUG", "raw HEX locked")
            }
            RfcommDiagnosticsContract.ACTION_RFCOMM_DEBUG_SEND -> {
                val target = ownedSnapshot(intent)?.let(BluetoothProcessRuntimeHost::commandTarget) ?: return
                sendDebugHex(intent.getStringExtra("hex").orEmpty(),
                    intent.getStringExtra(RfcommDiagnosticsContract.EXTRA_RFCOMM_DEBUG_SESSION_TOKEN), target)
            }
        }
    }

    fun connectPod(
        context: Context,
        device: BluetoothDevice,
        prefs: SharedPreferences,
        onComplete: ((Long?, FailureReason?) -> Unit)? = null,
    ) = connectPod(context, device, prefs, automatic = false, onComplete = onComplete)

    fun connectPodAutomatically(
        context: Context,
        device: BluetoothDevice,
        prefs: SharedPreferences,
    ) = connectPod(context, device, prefs, automatic = true)

    fun connectPodFromProfile(
        context: Context,
        device: BluetoothDevice,
        prefs: SharedPreferences,
        profileGroupId: Int?,
    ) = connectPod(
        context,
        device,
        prefs,
        automatic = false,
        profileConnected = true,
        profileGroupId = profileGroupId,
    )

    private fun connectPod(
        context: Context,
        device: BluetoothDevice,
        prefs: SharedPreferences,
        automatic: Boolean,
        profileConnected: Boolean = false,
        profileGroupId: Int? = null,
        onComplete: ((Long?, FailureReason?) -> Unit)? = null,
    ) {
        mPrefs = prefs
        ConfigManager.refreshFromPrefs(mPrefs)
        if (profileConnected && isCurrentProfileDevice(device, profileGroupId) &&
            (!isCurrentDevice(device) ||
                BluetoothProcessRuntimeHost.snapshot.value?.connection?.transport == TransportKind.BLE_GATT)
        ) {
            if (!BluetoothProcessRuntimeHost.canConnectFromProfile(prefs, device)) return
            if (!isCurrentDevice(device)) {
                // A previous build may have published a focus notification for another
                // member address. The group session owns only the selected member now.
                cancelPodsNotificationByMiuiBt(context, device)
            }
            Log.i(TAG, "ignore duplicate connected profile member group=$profileGroupId")
            return
        }

        mContext = context

        if (receiverContext == null) {
            val registrationContext = context.applicationContext ?: context
            registrationContext.registerReceiver(notificationAncReceiver, IntentFilter(NotificationActionContract.ACTION_CYCLE_ANC),
                Context.RECEIVER_EXPORTED)
            registrationContext.registerReceiver(broadcastReceiver, IntentFilter().apply {
                addAction(ModuleConfigContract.ACTION_CONFIG_CHANGED)
                RfcommDiagnosticsContract.controlActions.forEach(::addAction)
            }, Context.RECEIVER_EXPORTED)
            receiverContext = registrationContext
        }

        val request = when {
            profileConnected -> ConnectionRequest.PROFILE_CONNECTED
            automatic -> ConnectionRequest.AUTOMATIC
            else -> ConnectionRequest.EXPLICIT
        }
        lifecycleScope.launch {
            suspend fun connect() = pendingSelection.connect(device, profileGroupId) { onAdmission ->
                BluetoothProcessRuntimeHost.connectDevice(context, device, prefs, request, onAdmission)
            }
            if (onComplete == null) {
                connect()
            } else {
                val generation = try {
                    withTimeout(12_000L) { connect() }
                } catch (_: TimeoutCancellationException) {
                    onComplete(null, FailureReason.TIMEOUT)
                    return@launch
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(TAG, "Explicit device selection failed", error)
                    onComplete(null, FailureReason.TRANSPORT_ERROR)
                    return@launch
                }
                onComplete(generation, FailureReason.NOT_SUPPORTED.takeIf { generation == null })
            }
        }
    }

    fun onEngineSnapshot(snapshot: HeadphoneSnapshot) {
        val current = BluetoothProcessRuntimeHost.snapshot.value ?: return
        if (current.generationId != snapshot.generationId || current.snapshotRevision != snapshot.snapshotRevision
        ) return
        rawHexSessionGate.retain(snapshot.takeIf { it.connection is SessionState.Ready }
            ?.let(BluetoothProcessRuntimeHost::commandTarget))
        val failure = snapshot.connection as? SessionState.Failed
        if (failure?.category == moe.chenxy.headphones.core.session.FailureCategory.UNSUPPORTED_DEVICE) return
        pendingSelection.take(snapshot.deviceId)?.let { selection ->
            if (!::mDevice.isInitialized || !mDevice.address.equals(selection.device.address, ignoreCase = true)) {
                if (::mDevice.isInitialized) mContext?.let { cancelPodsNotificationByMiuiBt(it, mDevice) }
                presentationController.reset()
                mShowedConnectedToast = false
                lastKnownCaseBattery = 0
                lastKnownCaseCharging = false
            }
            mDevice = selection.device
            currentProfileGroupId = selection.profileGroupId
        }
        if (!::mDevice.isInitialized ||
            snapshot.deviceId != DeviceId.fromAddress(mDevice.address)
        ) return
        val notificationReady = snapshot.connection is SessionState.Ready
        if (notificationReady) {
            (mContext?.getSystemService("statusbar") as? StatusBarManager)
                ?.setIconVisibility("wireless_headset", true)
        }
        (snapshot.connection as? SessionState.Failed)?.let { connection ->
            Log.e(TAG, "engine session failed: ${connection.detail.orEmpty()}")
            RfcommLog.e(mContext, TAG, "session failed: ${connection.detail.orEmpty()}")
        }
        presentationController.onSnapshot(snapshot, currentProfileGroupId, mDevice.address)
    }

    fun onEngineOperation(event: OperationEvent) {
        RfcommLog.d(
            mContext,
            "OPERATION",
            "${event.requestId.value} ${event.command.featureId} ${event.phase}" +
                event.detail?.let { " $it" }.orEmpty(),
        )
    }

    override fun onNotificationInvalidated(connection: SessionState) {
        clearConnectedNotification(connection)
    }

    override fun onBatteryChanged(snapshot: HeadphoneSnapshot, allowConnectedPresentation: Boolean) {
        handleBatteryChanged(snapshot, allowConnectedPresentation)
    }

    override fun onWearingChanged(previous: HeadphoneState, snapshot: HeadphoneSnapshot) {
        fun timing(component: WearComponent) = islandShowTimingForChange(
            previous.wearing[component]?.toPlatformWearState(),
            snapshot.state.wearing[component]?.toPlatformWearState(),
        )
        if (setOfNotNull(timing(WearComponent.LEFT), timing(WearComponent.RIGHT)).any(::shouldShowIsland)) {
            MiuiStrongToastUtil.showPodsBatteryToastByMiuiBt(mContext ?: return, batteryPresentation(snapshot))
        }
    }

    override fun onReady(snapshot: HeadphoneSnapshot, enteringReady: Boolean) {
        if (readyGeneration != snapshot.generationId) {
            readyGeneration = snapshot.generationId
            Log.d(TAG, "engine session ready generation=${snapshot.generationId}")
            RfcommLog.i(mContext, TAG, "session ready generation=${snapshot.generationId}")
            if (ConfigManager.current().autoLowLatencyEnabled) {
                val target = BluetoothProcessRuntimeHost.commandTarget(snapshot)
                lifecycleScope.launch {
                    enableGameModeOnConnect(
                        target = target,
                        snapshotRevision = snapshot.snapshotRevision,
                        readReady = { target ->
                            readySnapshot(target)?.takeIf { ConfigManager.current().autoLowLatencyEnabled }
                        },
                        execute = BluetoothProcessRuntimeHost::enableLowLatency,
                        refresh = { BluetoothProcessRuntimeHost.refresh(it, setOf(FeatureId.LOW_LATENCY)) },
                    )
                }
            }
        }
        maybeShowConnectedPopup(snapshot, enteringReady)
    }

    private fun moe.chenxy.headphones.core.feature.WearState.toPlatformWearState(): WearState =
        when (this) {
            moe.chenxy.headphones.core.feature.WearState.WEARING -> WearState.WEARING
            moe.chenxy.headphones.core.feature.WearState.REMOVED -> WearState.REMOVED
            moe.chenxy.headphones.core.feature.WearState.IN_CASE -> WearState.IN_CASE
            moe.chenxy.headphones.core.feature.WearState.UNKNOWN -> WearState.DISCONNECTED
        }

    fun disconnectedPod(context: Context, device: BluetoothDevice, expectedGeneration: Long? = null) {
        val id = DeviceId.fromAddress(device.address)
        val current = BluetoothProcessRuntimeHost.snapshot.value
        if (expectedGeneration != null && current?.generationId != expectedGeneration) return
        pendingSelection.take(id)
        if (current?.deviceId != id) {
            cancelPodsNotificationByMiuiBt(context, device)
            return
        }
        rawHexSessionGate.lock()
        BluetoothProcessRuntimeHost.disconnectAsync(DisconnectCause.REQUESTED,
            expectedGeneration?.let { SessionTarget(id, it) })
        (context.getSystemService("statusbar") as? StatusBarManager)
            ?.setIconVisibility("wireless_headset", false)

        cancelPodsNotificationByMiuiBt(context, device)
        receiverContext?.let {
            it.unregisterReceiver(notificationAncReceiver)
            it.unregisterReceiver(broadcastReceiver)
            receiverContext = null
        }
        mShowedConnectedToast = false
        lastKnownCaseBattery = 0
        lastKnownCaseCharging = false
        currentProfileGroupId = null
        presentationController.reset()
        mContext = null
    }

    fun onBluetoothProfileDisconnected(
        context: Context,
        device: BluetoothDevice,
        profileGroupId: Int? = null,
    ) {
        if (isCurrentDevice(device) || pendingSelection.matches(DeviceId.fromAddress(device.address))) {
            disconnectedPod(context, device)
        } else if (isCurrentProfileDevice(device, profileGroupId)) {
            // The LE Audio group can report each member separately. Keep the active group
            // session, but clear any per-address notification left by an older session.
            cancelPodsNotificationByMiuiBt(context, device)
            Log.d(TAG, "ignore disconnect of non-session profile member group=$profileGroupId")
        } else {
            // A process restart loses the in-memory session, but its system notification may
            // survive. Cancelling by device address also reconciles that stale state.
            cancelPodsNotificationByMiuiBt(context, device)
        }
    }

    @SuppressLint("MissingPermission")
    private fun isCurrentProfileDevice(device: BluetoothDevice, profileGroupId: Int?): Boolean {
        if (!hasSelectedDevice()) return false
        if (mDevice.address.equals(device.address, ignoreCase = true)) return true
        return profileGroupId != null && currentProfileGroupId == profileGroupId
    }

    private fun clearConnectedNotification(connection: SessionState) {
        val generation = readyGeneration
        mShowedConnectedToast = false
        mContext?.let { cancelPodsNotificationByMiuiBt(it, mDevice) }
        Log.d(TAG, "cancel connected notification: generation=$generation state=$connection")
        RfcommLog.i(
            mContext,
            TAG,
            "cancel connected notification: generation=$generation state=$connection",
        )
    }

    private fun maybeShowConnectedPopup(snapshot: HeadphoneSnapshot, enteringReady: Boolean) {
        val context = mContext ?: return
        val candidate = connectedPopupCoordinator.claim(
            snapshotRevision = snapshot.snapshotRevision,
            hostInstanceId = BluetoothProcessRuntimeHost.hostInstanceId,
            enabled = ConfigManager.connectionPopupEnabled(),
            transportConnected = snapshot.connection is SessionState.Ready,
            protocolReady = snapshot.connection is SessionState.Ready,
            readyEdge = enteringReady,
            generationId = snapshot.generationId,
            address = mDevice.address,
            deviceId = snapshot.deviceId.value,
            batteryLevels = snapshot.state.batteries.values.map(BatteryState::level),
            nowMs = SystemClock.elapsedRealtime(),
        ) ?: return

        if (!isConnectedPopupEnvironmentEligible(context)) {
            Log.d(TAG, "connected popup skipped by foreground environment gate")
            return
        }

        val intent = Intent().apply {
            setClassName(BuildConfig.APPLICATION_ID, "${BuildConfig.APPLICATION_ID}.PopupActivity")
            putExtra("android.bluetooth.device.extra.DEVICE", mDevice)
            putExtra(ConnectedPopupContract.EXTRA_FORCE_MODULE_POPUP, true)
            putExtra(ConnectedPopupContract.EXTRA_CONNECTION_EDGE_POPUP, true)
            putExtra(ConnectedPopupContract.EXTRA_EXPECTED_HOST, candidate.hostInstanceId)
            putExtra(ConnectedPopupContract.EXTRA_EXPECTED_GENERATION, candidate.generationId)
            putExtra(ConnectedPopupContract.EXTRA_EXPECTED_REVISION, candidate.snapshotRevision)
            putExtra(ConnectedPopupContract.EXTRA_EXPECTED_DEVICE_ID, candidate.deviceId)
            putExtra(ConnectedPopupContract.EXTRA_EXPECTED_ADDRESS, candidate.address)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
            .onSuccess {
                Log.d(TAG, "connected popup requested generation=${candidate.generationId}")
                RfcommLog.i(context, TAG, "connected popup requested generation=${candidate.generationId}")
            }
            .onFailure { error ->
                Log.w(TAG, "connected popup launch failed; notification remains available: ${error.message}")
                RfcommLog.w(context, TAG, "connected popup launch failed: ${error.message}")
            }
    }

    private fun isConnectedPopupEnvironmentEligible(context: Context): Boolean {
        val interactive = context.getSystemService(PowerManager::class.java)?.isInteractive == true
        val unlocked = context.getSystemService(UserManager::class.java)?.isUserUnlocked == true
        val audioMode = context.getSystemService(AudioManager::class.java)?.mode ?: AudioManager.MODE_NORMAL
        val inCall = audioMode == AudioManager.MODE_IN_CALL || audioMode == AudioManager.MODE_IN_COMMUNICATION
        return interactive && unlocked && !inCall
    }

    fun isCurrentDevice(device: BluetoothDevice): Boolean =
        hasSelectedDevice() && mDevice.address.equals(device.address, ignoreCase = true)

    private fun hasSelectedDevice(): Boolean = ::mDevice.isInitialized &&
        BluetoothProcessRuntimeHost.snapshot.value?.let {
            it.deviceId == DeviceId.fromAddress(mDevice.address) && it.connection !is SessionState.Idle
        } == true

    private fun ownedSnapshot(intent: Intent): HeadphoneSnapshot? {
        val target = HeadphoneCommandTarget.readFrom(intent)?.takeIf { it.isValid } ?: return null
        return readySnapshot(target)
    }

    private fun readySnapshot(target: HeadphoneCommandTarget): HeadphoneSnapshot? =
        BluetoothProcessRuntimeHost.snapshot.value?.takeIf {
            it.connection is SessionState.Ready && BluetoothProcessRuntimeHost.commandTarget(it) == target
        }

    private fun HeadphoneCommandTarget.sessionTarget() = SessionTarget(DeviceId(deviceId), generationId)

    @OptIn(ExperimentalStdlibApi::class)
    private fun sendDebugHex(hex: String, sessionToken: String?, target: HeadphoneCommandTarget) {
        if (!rawHexSessionGate.canSend(sessionToken, target)) {
            RfcommLog.e(mContext, "RFCOMM/DEBUG", "raw HEX denied: unlock it first")
            return
        }
        val normalized = hex.filterNot { it.isWhitespace() || it == ':' || it == '-' }
        if (normalized.isEmpty() || normalized.length % 2 != 0 ||
            !normalized.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
        ) {
            RfcommLog.e(mContext, "RFCOMM/DEBUG", "invalid HEX: $hex")
            return
        }
        val bytes = normalized.hexToByteArray()
        lifecycleScope.launch {
            RfcommLog.i(mContext, "RFCOMM/DEBUG", "send ${bytes.size} bytes")
            if (!BluetoothProcessRuntimeHost.sendDebugFrame(target, bytes) { rawHexSessionGate.canSend(sessionToken, target) }) {
                RfcommLog.e(mContext, "RFCOMM/DEBUG", "raw HEX denied: no active debug session")
            }
        }
    }

    private fun batteryPresentation(snapshot: HeadphoneSnapshot): HeadphoneBatteryPresentation {
        val batteries = snapshot.state.batteries
        fun slot(component: BatteryComponent) = batteries[component]?.let {
            BatterySlotPresentation(it.level, it.charging, true)
        }
        return HeadphoneBatteryPresentation(
            left = slot(BatteryComponent.LEFT) ?: slot(BatteryComponent.SINGLE),
            right = slot(BatteryComponent.RIGHT),
            case = slot(BatteryComponent.CASE)
                ?: BatterySlotPresentation(lastKnownCaseBattery, lastKnownCaseCharging),
            single = slot(BatteryComponent.SINGLE),
            deviceName = snapshot.profile?.model?.takeIf(String::isNotBlank) ?: mDevice.name.orEmpty(),
            topology = snapshot.profile?.topology?.name,
            canCycleNoiseControl = snapshot.profile?.canWrite(FeatureId.NOISE_CONTROL) == true,
        )
    }

    private fun handleBatteryChanged(snapshot: HeadphoneSnapshot, allowConnectedPresentation: Boolean) {
        val context = mContext ?: return
        if (!hasSelectedDevice() || snapshot.deviceId != DeviceId.fromAddress(mDevice.address)) return
        snapshot.state.batteries[BatteryComponent.CASE]?.let {
            lastKnownCaseBattery = it.level
            lastKnownCaseCharging = it.charging
        }
        val battery = batteryPresentation(snapshot)
        val levels = listOfNotNull(battery.left?.battery, battery.right?.battery)
        if (allowConnectedPresentation && !mShowedConnectedToast) {
            if (levels.none { it > 0 }) return
            if (shouldShowIsland(ConfigManager.ISLAND_SHOW_TIMING_CONNECTED)) {
                MiuiStrongToastUtil.showPodsBatteryToastByMiuiBt(context, battery, mDevice)
            }
            mShowedConnectedToast = true
        }
        MiuiStrongToastUtil.showPodsNotificationByMiuiBt(
            context, battery, mDevice, BluetoothProcessRuntimeHost.commandTarget(snapshot),
        )
        setRegularBatteryLevel(levels.minOrNull() ?: SystemApisUtils.BATTERY_LEVEL_UNKNOWN)
    }

    private fun shouldShowIsland(timing: Int) =
        ConfigManager.islandMode() == ConfigManager.ISLAND_MODE_MODULE &&
            timing in ConfigManager.islandShowTimings()

    private fun islandShowTimingForChange(previous: WearState?, current: WearState?): Int? {
        if (previous == current) return null
        return when (current) {
            WearState.WEARING -> ConfigManager.ISLAND_SHOW_TIMING_WEARING
            WearState.REMOVED -> ConfigManager.ISLAND_SHOW_TIMING_REMOVED
            WearState.IN_CASE -> ConfigManager.ISLAND_SHOW_TIMING_IN_CASE
            else -> null
        }
    }

    fun setRegularBatteryLevel(level: Int) {
        val context = mContext ?: return
        HyperOsBluetoothBatteryBridge.setBatteryLevel(context, mDevice, level)
    }

}

internal fun notificationAncReceiver(
    scope: CoroutineScope,
    currentTarget: () -> HeadphoneCommandTarget?,
    writableModes: (HeadphoneCommandTarget) -> Collection<String>?,
    confirmedMode: suspend (HeadphoneCommandTarget) -> CoreNoiseControlMode?,
    execute: suspend (HeadphoneCommandTarget, FeatureCommand.SetNoiseControl) -> Unit,
): BroadcastReceiver {
    val cycleMutex = Mutex()
    return object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!isSentFrom(IpcSenderPolicy.xiaomiBluetoothOnly)) return
            val target = intent?.let { NotificationActionContract.cycleTarget(it, currentTarget()) } ?: return
            scope.launch {
                cycleMutex.withLock {
                    val allowed = writableModes(target) ?: return@withLock
                    val confirmed = confirmedMode(target) ?: return@withLock
                    val next = nextNotificationNoiseMode(confirmed, allowed) ?: return@withLock
                    if (currentTarget() == target) execute(target, FeatureCommand.SetNoiseControl(next))
                }
            }
        }
    }
}


internal suspend fun enableGameModeOnConnect(
    target: HeadphoneCommandTarget,
    snapshotRevision: Long,
    readReady: (HeadphoneCommandTarget) -> HeadphoneSnapshot?,
    execute: suspend (SessionTarget, Long) -> moe.chenxy.headphones.core.operation.OperationResult,
    refresh: suspend (SessionTarget) -> Unit,
    wait: suspend (Long) -> Unit = { delay(it) },
) {
    val session = SessionTarget(DeviceId(target.deviceId), target.generationId)
    wait(500)
    val snapshot = readReady(target) ?: return
    if (snapshot.snapshotRevision != snapshotRevision || snapshot.state.lowLatency.confirmed == true) return
    val result = execute(session, snapshotRevision)
    if (result.phase == OperationPhase.TIMED_OUT && readReady(target) != null) refresh(session)
}


internal fun nextNotificationNoiseMode(
    confirmed: CoreNoiseControlMode,
    allowedModes: Collection<String>,
): CoreNoiseControlMode? {
    val cycle = listOf(
        CoreNoiseControlMode.NOISE_CANCELLATION, CoreNoiseControlMode.ADAPTIVE,
        CoreNoiseControlMode.TRANSPARENCY, CoreNoiseControlMode.OFF,
    ).filter { it.name in allowedModes }
    if (cycle.isEmpty()) return null
    val active = if (confirmed.name.startsWith("NOISE_CANCELLATION_")) CoreNoiseControlMode.NOISE_CANCELLATION
        else confirmed
    return cycle[(cycle.indexOf(active) + 1) % cycle.size]
}
