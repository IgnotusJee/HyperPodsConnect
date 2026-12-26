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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.chenxy.headphones.core.device.DeviceId
import moe.chenxy.headphones.core.feature.BatteryComponent
import moe.chenxy.headphones.core.feature.BatteryState
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.feature.HeadphoneState
import moe.chenxy.headphones.core.feature.WearComponent
import moe.chenxy.headphones.core.feature.NoiseControlMode as CoreNoiseControlMode
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.core.operation.OperationEvent
import moe.chenxy.headphones.core.session.DisconnectCause
import moe.chenxy.headphones.core.session.SessionState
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
import org.hyperpods.connect.ipc.HeadphoneActionContract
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
    private var isConnected = false
    private var lastTempBatt = 0
    private lateinit var currentHeadphoneBatteryPresentation: HeadphoneBatteryPresentation
    private var autoGameModeEnabled = false
    private var lastKnownCaseBattery = 0
    private var lastKnownCaseCharging = false
    private var cachedDeviceName = ""
    private var currentTopology: String? = null
    private var canCycleNoiseControl = false
    private var currentProfileGroupId: Int? = null
    private var receiverRegistered = false
    private var currentWearStatus = WearStatus()
    private val rawHexSessionGate = RawHexSessionGate(BuildConfig.ALLOW_RAW_PROTOCOL_CONSOLE)

    private val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private data class Selection(val device: BluetoothDevice, val profileGroupId: Int?)
    private val pendingSelections = mutableMapOf<DeviceId, Selection>()
    private var readyGeneration = -1L
    private val connectedPopupCoordinator = ConnectedPopupCoordinator()
    private val presentationController = HeadphonePresentationController(this)

    private val broadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!isSentFrom(IpcSenderPolicy.allowedControlSenders(intent?.action))) return
            intent?.let(::handleUIEvent)
        }
    }

    private fun handleUIEvent(intent: Intent) {
        when (intent.action) {
            HeadphoneActionContract.ACTION_HEADPHONE_UI_CLOSED -> {
                rawHexSessionGate.lock()
            }
            HeadphoneActionContract.ACTION_AUTO_GAME_MODE_CHANGED ->
                autoGameModeEnabled = intent.getBooleanExtra("enabled", autoGameModeEnabled)
            HeadphoneActionContract.ACTION_GAME_MODE_IMPLEMENTATION_CHANGED -> Unit
            HeadphoneActionContract.ACTION_CYCLE_ANC -> ownedSnapshot(intent)?.let(::cycleAnc)
            HeadphoneActionContract.ACTION_CONFIG_CHANGED -> {
                ConfigManager.refreshFromPrefs(mPrefs)
                val snapshot = ownedSnapshot(intent) ?: return
                val noise = snapshot.profile?.capability(FeatureId.NOISE_CONTROL)
                if ("ADAPTIVE" !in noise?.allowedValues.orEmpty() &&
                    snapshot.state.noiseControl.confirmed == CoreNoiseControlMode.ADAPTIVE
                ) launchCommand(snapshot, FeatureCommand.SetNoiseControl(CoreNoiseControlMode.NOISE_CANCELLATION), "anc control")
            }
            HeadphoneActionContract.ACTION_RFCOMM_LOG_CONNECT -> {
                if (!RfcommLog.isEnabled()) RfcommLog.setEnabled(true, mContext)
            }
            HeadphoneActionContract.ACTION_RFCOMM_LOG_DISCONNECT -> RfcommLog.setEnabled(false)
            HeadphoneActionContract.ACTION_RFCOMM_LOG_CLEAR -> RfcommLog.clear()
            HeadphoneActionContract.ACTION_RFCOMM_DEBUG_UNLOCK -> {
                val token = intent.getStringExtra(
                    HeadphoneActionContract.EXTRA_RFCOMM_DEBUG_SESSION_TOKEN,
                ).orEmpty()
                if (rawHexSessionGate.unlock(token)) {
                    RfcommLog.w(mContext, "RFCOMM/DEBUG", "raw HEX unlocked for this debug-page session")
                } else {
                    RfcommLog.e(mContext, "RFCOMM/DEBUG", "raw HEX is unavailable in release builds")
                }
            }
            HeadphoneActionContract.ACTION_RFCOMM_DEBUG_LOCK -> {
                rawHexSessionGate.lock(
                    intent.getStringExtra(HeadphoneActionContract.EXTRA_RFCOMM_DEBUG_SESSION_TOKEN),
                )
                RfcommLog.i(mContext, "RFCOMM/DEBUG", "raw HEX locked")
            }
            HeadphoneActionContract.ACTION_RFCOMM_DEBUG_SEND -> sendDebugHex(
                intent.getStringExtra("hex").orEmpty(),
                intent.getStringExtra(HeadphoneActionContract.EXTRA_RFCOMM_DEBUG_SESSION_TOKEN),
            )
        }
    }

    fun connectPod(
        context: Context,
        device: BluetoothDevice,
        prefs: SharedPreferences,
    ) = connectPod(context, device, prefs, automatic = false)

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
    ) {
        mPrefs = prefs
        autoGameModeEnabled = mPrefs.getBoolean("auto_game_mode", false)
        ConfigManager.refreshFromPrefs(mPrefs)
        if (
            automatic &&
            !BluetoothProcessRuntimeHost.canAutoConnect(context, device)
        ) return
        if (
            profileConnected &&
            !BluetoothProcessRuntimeHost.canConnectFromProfile(context, device)
        ) return
        if (profileConnected && isCurrentProfileDevice(device, profileGroupId)) {
            if (!isCurrentDevice(device)) {
                // A previous build may have published a focus notification for another
                // member address. The group session owns only the selected member now.
                cancelPodsNotificationByMiuiBt(context, device)
            }
            Log.i(TAG, "ignore duplicate connected profile member group=$profileGroupId")
            return
        }

        mContext = context

        if (!receiverRegistered) {
            context.registerReceiver(broadcastReceiver, IntentFilter().apply {
                addAction(HeadphoneActionContract.ACTION_HEADPHONE_UI_CLOSED)
                addAction(HeadphoneActionContract.ACTION_AUTO_GAME_MODE_CHANGED)
                addAction(HeadphoneActionContract.ACTION_GAME_MODE_IMPLEMENTATION_CHANGED)
                addAction(HeadphoneActionContract.ACTION_CYCLE_ANC)
                addAction(HeadphoneActionContract.ACTION_CONFIG_CHANGED)
                addAction(HeadphoneActionContract.ACTION_RFCOMM_LOG_CONNECT)
                addAction(HeadphoneActionContract.ACTION_RFCOMM_LOG_DISCONNECT)
                addAction(HeadphoneActionContract.ACTION_RFCOMM_LOG_CLEAR)
                HeadphoneActionContract.RFCOMM_DEBUG_CONTROL_ACTIONS.forEach(::addAction)
            }, Context.RECEIVER_EXPORTED)
            receiverRegistered = true
        }

        val id = DeviceId.fromAddress(device.address)
        val selection = Selection(device, profileGroupId)
        pendingSelections[id] = selection
        lifecycleScope.launch {
            val generation = BluetoothProcessRuntimeHost.connectDevice(context, device, automatic)
            if (pendingSelections[id] === selection &&
                (generation == null || BluetoothProcessRuntimeHost.snapshot.value?.generationId != generation)
            ) {
                pendingSelections.remove(id)
            }
        }
    }

    fun onEngineSnapshot(snapshot: HeadphoneSnapshot) {
        val current = BluetoothProcessRuntimeHost.snapshot.value ?: return
        if (current.generationId != snapshot.generationId ||
            current.connection is SessionState.Idle && snapshot.connection !is SessionState.Idle
        ) return
        val failure = snapshot.connection as? SessionState.Failed
        if (failure?.category == moe.chenxy.headphones.core.session.FailureCategory.UNSUPPORTED_DEVICE) return
        pendingSelections.remove(snapshot.deviceId)?.let { selection ->
            if (!::mDevice.isInitialized || !mDevice.address.equals(selection.device.address, ignoreCase = true)) {
                if (::mDevice.isInitialized) mContext?.let { cancelPodsNotificationByMiuiBt(it, mDevice) }
                presentationController.reset()
                mShowedConnectedToast = false
                lastKnownCaseBattery = 0
                lastKnownCaseCharging = false
            }
            mDevice = selection.device
            currentProfileGroupId = selection.profileGroupId
            cachedDeviceName = selection.device.name.orEmpty()
            isConnected = snapshot.connection !is SessionState.Idle
        }
        if (!isConnected || !::mDevice.isInitialized ||
            snapshot.deviceId != DeviceId.fromAddress(mDevice.address)
        ) return
        val nextTopology = snapshot.profile?.topology?.name
        val nextCanCycleNoiseControl = snapshot.profile?.canWrite(FeatureId.NOISE_CONTROL) == true
        val nextDeviceName = snapshot.profile?.model?.takeIf(String::isNotBlank) ?: cachedDeviceName
        currentTopology = nextTopology
        canCycleNoiseControl = nextCanCycleNoiseControl
        cachedDeviceName = nextDeviceName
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

    override fun onWearingChanged(previous: HeadphoneState, current: HeadphoneState) {
        val oldWear = currentWearStatus
        currentWearStatus = WearStatus(
            left = current.wearing[WearComponent.LEFT]?.toPlatformWearState(),
            right = current.wearing[WearComponent.RIGHT]?.toPlatformWearState(),
            case = oldWear.case,
        )
        showIslandForWearStatusChange(oldWear, currentWearStatus)
    }

    override fun onReady(snapshot: HeadphoneSnapshot, enteringReady: Boolean) {
        if (readyGeneration != snapshot.generationId) {
            readyGeneration = snapshot.generationId
            Log.d(TAG, "engine session ready generation=${snapshot.generationId}")
            RfcommLog.i(mContext, TAG, "session ready generation=${snapshot.generationId}")
            if (autoGameModeEnabled) {
                val target = BluetoothProcessRuntimeHost.commandTarget(snapshot)
                lifecycleScope.launch {
                    enableGameModeOnConnect(
                        target = target,
                        readReady = ::readySnapshot,
                        execute = { BluetoothProcessRuntimeHost.execute(it, FeatureCommand.SetLowLatency(true)) },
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

    fun disconnectedPod(context: Context, device: BluetoothDevice) {
        val id = DeviceId.fromAddress(device.address)
        pendingSelections.remove(id)
        if (BluetoothProcessRuntimeHost.snapshot.value?.deviceId != id) {
            cancelPodsNotificationByMiuiBt(context, device)
            return
        }
        isConnected = false
        BluetoothProcessRuntimeHost.disconnectAsync(DisconnectCause.REQUESTED)
        (context.getSystemService("statusbar") as? StatusBarManager)
            ?.setIconVisibility("wireless_headset", false)

        cancelPodsNotificationByMiuiBt(context, device)
        mContext?.let {
            if (receiverRegistered) {
                it.unregisterReceiver(broadcastReceiver)
                receiverRegistered = false
            }
        }
        mShowedConnectedToast = false
        currentWearStatus = WearStatus()
        lastKnownCaseBattery = 0
        lastKnownCaseCharging = false
        cachedDeviceName = ""
        currentTopology = null
        canCycleNoiseControl = false
        currentProfileGroupId = null
        readyGeneration = -1L
        presentationController.reset()
        mContext = null
    }

    fun onBluetoothProfileDisconnected(
        context: Context,
        device: BluetoothDevice,
        profileGroupId: Int? = null,
    ) {
        if (isCurrentDevice(device) || DeviceId.fromAddress(device.address) in pendingSelections) {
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
        if (!isConnected || !::mDevice.isInitialized) return false
        if (mDevice.address.equals(device.address, ignoreCase = true)) return true
        return profileGroupId != null && currentProfileGroupId == profileGroupId
    }

    private fun clearConnectedNotification(connection: SessionState) {
        val generation = readyGeneration
        readyGeneration = -1L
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
            enabled = ConfigManager.connectionPopupEnabled(),
            transportConnected = isConnected,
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
            putExtra(ConnectedPopupContract.EXTRA_EXPECTED_HOST, BluetoothProcessRuntimeHost.hostInstanceId)
            putExtra(ConnectedPopupContract.EXTRA_EXPECTED_GENERATION, candidate.generationId)
            putExtra(ConnectedPopupContract.EXTRA_EXPECTED_EMITTED_AT, snapshot.emittedAtMillis)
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
        ::mDevice.isInitialized && mDevice.address == device.address && isConnected

    private fun ownedSnapshot(intent: Intent): HeadphoneSnapshot? {
        val target = HeadphoneCommandTarget.readFrom(intent)?.takeIf { it.isValid } ?: return null
        return readySnapshot(target)
    }

    private fun readySnapshot(target: HeadphoneCommandTarget): HeadphoneSnapshot? =
        BluetoothProcessRuntimeHost.snapshot.value?.takeIf {
            it.connection is SessionState.Ready && BluetoothProcessRuntimeHost.commandTarget(it) == target
        }

    private fun HeadphoneCommandTarget.sessionTarget() = SessionTarget(DeviceId(deviceId), generationId)

    private fun launchCommand(snapshot: HeadphoneSnapshot, command: FeatureCommand, reason: String) {
        val target = BluetoothProcessRuntimeHost.commandTarget(snapshot)
        lifecycleScope.launch {
            if (readySnapshot(target) == null) return@launch
            val result = BluetoothProcessRuntimeHost.execute(target.sessionTarget(), command)
            if (!result.succeeded) Log.w(TAG, "$reason failed: ${result.failure} ${result.detail.orEmpty()}")
        }
    }

    private fun cycleAnc(snapshot: HeadphoneSnapshot) {
        val capability = snapshot.profile?.capability(FeatureId.NOISE_CONTROL) ?: return
        if (snapshot.profile?.canWrite(FeatureId.NOISE_CONTROL) != true) return
        val cycle = listOf(
            CoreNoiseControlMode.NOISE_CANCELLATION, CoreNoiseControlMode.ADAPTIVE,
            CoreNoiseControlMode.TRANSPARENCY, CoreNoiseControlMode.OFF,
        ).filter { it.name in capability.allowedValues }
        if (cycle.isEmpty()) return
        val confirmed = snapshot.state.noiseControl.confirmed
        val current = cycle.indexOf(confirmed).takeIf { it >= 0 }
            ?: if (confirmed?.name?.startsWith("NOISE_CANCELLATION_") == true)
                cycle.indexOf(CoreNoiseControlMode.NOISE_CANCELLATION) else -1
        launchCommand(snapshot, FeatureCommand.SetNoiseControl(cycle[(current + 1) % cycle.size]), "anc control")
    }

    @OptIn(ExperimentalStdlibApi::class)
    fun sendDebugHex(hex: String, sessionToken: String? = null) {
        if (!rawHexSessionGate.canSend(sessionToken)) {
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
            if (!BluetoothProcessRuntimeHost.sendDebugFrame(bytes)) {
                RfcommLog.e(mContext, "RFCOMM/DEBUG", "raw HEX denied: no active debug session")
            }
        }
    }

    private fun handleBatteryChanged(snapshot: HeadphoneSnapshot, allowConnectedPresentation: Boolean) {
        val result = snapshot.state.batteries
        val leftState = result[BatteryComponent.LEFT] ?: result[BatteryComponent.SINGLE]
        val singleState = result[BatteryComponent.SINGLE]
        val rightState = result[BatteryComponent.RIGHT]
        val caseState = result[BatteryComponent.CASE]
        val left = BatterySlotPresentation(leftState?.level ?: 0, leftState?.charging == true, leftState != null, 0)
        val right = BatterySlotPresentation(rightState?.level ?: 0, rightState?.charging == true, rightState != null, 0)
        val case = if (caseState != null) {
            lastKnownCaseBattery = caseState.level
            lastKnownCaseCharging = caseState.charging
            BatterySlotPresentation(caseState.level, caseState.charging, true, 0)
        } else {
            BatterySlotPresentation(lastKnownCaseBattery, lastKnownCaseCharging, false, 0)
        }
        val shouldShowToast = allowConnectedPresentation && !mShowedConnectedToast
        if (!allowConnectedPresentation) mShowedConnectedToast = true
        if (shouldShowToast) {
            val valid = (left.isConnected && left.battery > 0) ||
                (right.isConnected && right.battery > 0)
            if (!valid) return
        }
        val battery = HeadphoneBatteryPresentation(
            left = left,
            right = right,
            case = case,
            single = singleState?.let {
                BatterySlotPresentation(it.level, it.charging, true, 0)
            },
            deviceName = cachedDeviceName,
            topology = currentTopology,
            canCycleNoiseControl = canCycleNoiseControl,
        )
        currentHeadphoneBatteryPresentation = battery
        if (shouldShowToast) {
            if (shouldShowIsland(ConfigManager.ISLAND_SHOW_TIMING_CONNECTED)) {
                MiuiStrongToastUtil.showPodsBatteryToastByMiuiBt(mContext!!, battery, mDevice)
            }
            mShowedConnectedToast = true
        }
        MiuiStrongToastUtil.showPodsNotificationByMiuiBt(
            mContext!!, battery, mDevice, BluetoothProcessRuntimeHost.commandTarget(snapshot),
        )
        lastTempBatt = when {
            left.isConnected && right.isConnected -> minOf(left.battery, right.battery)
            left.isConnected -> left.battery
            right.isConnected -> right.battery
            else -> SystemApisUtils.BATTERY_LEVEL_UNKNOWN
        }
        setRegularBatteryLevel(lastTempBatt)
    }

    private fun showIslandForWearStatusChange(previous: WearStatus, current: WearStatus) {
        if (!::currentHeadphoneBatteryPresentation.isInitialized) return
        val changes = setOfNotNull(
            islandShowTimingForChange(previous.left, current.left),
            islandShowTimingForChange(previous.right, current.right),
            islandShowTimingForChange(previous.case, current.case),
        )
        if (changes.any(::shouldShowIsland)) {
            MiuiStrongToastUtil.showPodsBatteryToastByMiuiBt(
                mContext ?: return,
                currentHeadphoneBatteryPresentation,
            )
        }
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


internal suspend fun enableGameModeOnConnect(
    target: HeadphoneCommandTarget,
    readReady: (HeadphoneCommandTarget) -> HeadphoneSnapshot?,
    execute: suspend (SessionTarget) -> moe.chenxy.headphones.core.operation.OperationResult,
    refresh: suspend (SessionTarget) -> Unit,
    wait: suspend (Long) -> Unit = { delay(it) },
) {
    val session = SessionTarget(DeviceId(target.deviceId), target.generationId)
    wait(500)
    repeat(3) { attempt ->
        val snapshot = readReady(target) ?: return
        if (snapshot.state.lowLatency.confirmed == true) return
        if (execute(session).succeeded || readReady(target) == null) return
        refresh(session)
        if (attempt < 2) wait(if (attempt == 0) 700 else 1_500)
    }
}
