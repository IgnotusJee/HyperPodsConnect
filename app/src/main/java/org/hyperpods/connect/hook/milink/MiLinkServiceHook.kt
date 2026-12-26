package org.hyperpods.connect.hook.milink

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.hyperpods.connect.BuildConfig
import org.hyperpods.connect.ipc.HeadphoneSnapshotReceiver
import org.hyperpods.connect.ipc.IpcSenderPolicy
import org.hyperpods.connect.ipc.isSentFrom
import org.hyperpods.connect.ipc.sendIdentitySharedBroadcast
import org.hyperpods.connect.integration.HyperOsHeadphoneAdapter
import org.hyperpods.connect.integration.integrationAncFromMiLinkRuntime
import org.hyperpods.connect.integration.isTwsForHyperOs
import org.hyperpods.connect.integration.miLinkDevicePresentation
import org.hyperpods.connect.integration.miLinkIntegrationAncForCommand
import org.hyperpods.connect.integration.miLinkRuntimeAncState
import org.hyperpods.connect.integration.toIntegrationState
import org.hyperpods.connect.ui.state.HeadphoneUiStore
import org.hyperpods.connect.hook.HookContext
import org.hyperpods.connect.hook.HyperOsHookContractResolver
import org.hyperpods.connect.hook.HyperOsHookGroup
import org.hyperpods.connect.hook.HyperOsMethodContract
import org.hyperpods.connect.hook.Log
import org.hyperpods.connect.hook.callMethod
import org.hyperpods.connect.hook.getObjectField
import org.hyperpods.connect.hook.setObjectField
import moe.chenxy.headphones.core.feature.FeatureId
import org.hyperpods.connect.ipc.HeadphoneActionContract
import org.hyperpods.connect.ipc.HeadphoneCommandTarget
import org.hyperpods.connect.ui.state.HeadphoneUiState
import org.hyperpods.connect.hook.optionalRomMember
import org.hyperpods.connect.hook.resolveMethod

@SuppressLint("MissingPermission")
object MiLinkServiceHook : HookContext() {
    internal const val TAG = "HyperPodsConnect-MiLink"
    private const val ANC_CONTROLLER = "com.miui.headset.runtime.AncBatteryController"
    private const val PROFILE_CONTEXT = "com.miui.headset.runtime.ProfileContext"
    private const val HEADSET_INFO = "com.miui.headset.api.HeadsetInfo"
    private val intType = Int::class.javaPrimitiveType!!
    internal var context: Context? = null
    private var receiverRegistered = false
    private val stateScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private data class RuntimeOwner(val target: HeadphoneCommandTarget, val instance: Any)

    @Volatile private var lastAncBatteryController: RuntimeOwner? = null
    @Volatile private var lastProfileContext: RuntimeOwner? = null
    private val spatialAudioHook = MiLinkSpatialAudioHook(this)
    private val cardHook = MiLinkCardHook(this, ::spatialAudioWritable)

    override fun onHook() {
        hookContextEntry()
        val resolver = HyperOsHookContractResolver(this)
        when (processName) {
            "com.milink.service:core" -> {
                resolver.install(
                    HyperOsHookGroup.MILINK_CORE,
                    listOf(
                        HyperOsMethodContract(
                            "com.miui.headset.runtime.ProfileContext",
                            "getDeviceId",
                            listOf(BluetoothDevice::class.java),
                            String::class.java,
                        ),
                        HyperOsMethodContract(
                            "com.miui.headset.runtime.ProfileContext",
                            "switchToHeadsetActivity",
                            listOf(BluetoothDevice::class.java),
                            Void.TYPE,
                        ),
                        HyperOsMethodContract(
                            ANC_CONTROLLER, "getHeadsetPropertyBlock", listOf(BluetoothDevice::class.java), intType,
                        ),
                    ),
                ) {
                    hookMxBluetoothRuntime()
                    hookHeadsetRuntimeDisplay()
                    hookSwitchToHeadsetActivity()
                }
                resolver.install(
                    HyperOsHookGroup.MILINK_SPATIAL,
                    listOf(MiLinkSpatialAudioHook.getter),
                ) {
                    spatialAudioHook.hookProfileSpatialAudio()
                }
            }
            "com.milink.service:ui" -> resolver.install(
                HyperOsHookGroup.MILINK_UI,
                MiLinkCardHook.required,
            ) {
                spatialAudioHook.resolveUiAvailability()
                cardHook.install()
                spatialAudioHook.hookCirculateHeadsetServiceInfo()
            }
        }
    }

    private fun hookContextEntry() {
        runCatching {
            hookAfter(findMethod("com.milink.ui.MiLinkApplication", "onCreate")) {
                registerStatusReceiver(instance as? Context)
            }
        }.onFailure { Log.w(TAG, "hook MiLinkApplication.onCreate skipped", it) }
        listOf(
            "com.xiaomi.mxbluetoothsdk.service.MxBluetoothService",
            "com.xiaomi.mxbluetoothsdk.manager.MxBluetoothManager"
        ).takeIf { processName == "com.milink.service:core" }.orEmpty().forEach { className ->
            runCatching {
                hookBefore(findMethod(className, "getInstanceForIsMiTWS", Context::class.java)) {
                    registerStatusReceiver(args[0] as? Context)
                }
            }.onFailure { Log.w(TAG, "hook $className.getInstanceForIsMiTWS skipped", it) }
        }
    }

    private fun hookMxBluetoothRuntime() {
        val classes = listOf(
            "com.xiaomi.mxbluetoothsdk.manager.MxBluetoothManager",
            "com.xiaomi.mxbluetoothsdk.service.MxBluetoothService"
        )
        classes.forEach { className ->
            hookBluetoothDeviceResult(className, "checkIsMiTWS") { if (it.isTwsForHyperOs()) 1 else 0 }
            hookBluetoothDeviceResult(className, "getDeviceId") { miLinkDeviceId(it) }
            hookBluetoothDeviceResult(className, "getBatteryLevel") { 1 }
            hookBluetoothDeviceResult(className, "getAncState") { miLinkRuntimeAncState(it.toIntegrationState().anc ?: 1) }
            hookBluetoothDeviceResult(className, "getWearStatus") { "0,0" }
            hookBluetoothDeviceResult(className, "isLeAudio") { false }
            hookAncCommand(className, "openAnc", 2, 1)
            hookAncCommand(className, "closeAnc", 1, 0)
            hookAncCommand(className, "openTransparent", 3, 2)
        }
        classes.forEach { className ->
            hookStringAddressResult(className, "isMiTWS") { it.isTwsForHyperOs() }
            hookStringAddressResult(className, "isSupportAudioSwitch") { miLinkSwitchState(it) }
            hookStringAddressResult(className, "getRingFindState") { false }
        }
    }

    private fun hookHeadsetRuntimeDisplay() {
        hookHeadsetInfoConstruction()
        hookBluetoothDeviceResult(PROFILE_CONTEXT, "getDeviceId", required = true, result = ::miLinkDeviceId)
        hookBluetoothDeviceResult("com.miui.headset.runtime.ProfileContext", "getDeviceType") { miLinkDeviceType(it) }
        hookBluetoothDeviceResult("com.miui.headset.runtime.ProfileContext", "getBatteryLevel") { miLinkBatteryLevels(it) }
        hookBluetoothDeviceResult("com.miui.headset.runtime.AncBatteryController", "getDeviceId") { miLinkDeviceId(it) }
        hookBluetoothDeviceResult("com.miui.headset.runtime.AncBatteryController", "getAncState") {
            miLinkRuntimeAncState(it.toIntegrationState().anc ?: 1)
        }
        hookBluetoothDeviceResult("com.miui.headset.runtime.AncBatteryController", "getBatteryLevelCache") { miLinkBatteryLevels(it) }
        hookHeadsetPropertyBlock()
        hookStringAddressResult("com.miui.headset.runtime.AncBatteryController", "getSwitchState") { miLinkSwitchState(it) }
        hookAncStateBlock()
        hookHeadsetInfoNoArg("getDeviceId") { miLinkDeviceId(it) }
        hookHeadsetInfoNoArg("component3") { miLinkDeviceId(it) }
        hookHeadsetInfoNoArg("getPowers") { miLinkBatteryLevels(it) }
        hookHeadsetInfoNoArg("component4") { miLinkBatteryLevels(it) }
        hookHeadsetInfoNoArg("getMode") { miLinkRuntimeAncState(it.toIntegrationState().anc ?: 1) }
        hookHeadsetInfoNoArg("component5") { miLinkRuntimeAncState(it.toIntegrationState().anc ?: 1) }
        hookHeadsetInfoNoArg("getType") { miLinkDeviceType(it) }
        hookHeadsetInfoNoArg("component7") { miLinkDeviceType(it) }
        hookHeadsetInfoNoArg("getSwitchState") { miLinkSwitchState(it) }
        hookHeadsetInfoNoArg("component8") { miLinkSwitchState(it) }
    }

    /**
     * Patch the value object itself in addition to its getters. MiLink sends HeadsetInfo through
     * Parcelable/JSON paths that read the backing fields directly, so getter-only hooks leave
     * remote hosts with stale Xiaomi SDK values. A constructor hook keeps the original address,
     * name, volume and wired state while projecting the snapshot-owned identity and controls.
     */
    private fun hookHeadsetInfoConstruction() {
        val prefix = listOf(String::class.java, String::class.java, String::class.java, List::class.java)
        val constructors = listOf(7, 6).mapNotNull { count ->
            optionalRomMember { findConstructor(HEADSET_INFO, *(prefix + List(count) { intType }).toTypedArray()) }
        }
        check(constructors.isNotEmpty()) { "No supported HeadsetInfo constructor" }
        constructors.forEach { constructor ->
            hookConstructorAfter(constructor) {
                val state = HyperOsHeadphoneAdapter.ownedState(args[0] as? String) ?: return@hookConstructorAfter
                val integration = state.toIntegrationState()
                runCatching {
                    projectMiLinkHeadsetInfo(
                        instance,
                        miLinkDeviceId(state),
                        miLinkBatteryLevels(state),
                        miLinkRuntimeAncState(integration.anc ?: 1),
                        miLinkDeviceType(state),
                        miLinkSwitchState(state),
                        miLinkAudioEffectState(state),
                    )
                }.onFailure { Log.w(TAG, "project HeadsetInfo backing fields failed", it) }
            }
        }
    }

    private fun hookHeadsetPropertyBlock() {
        val notify = resolveMethod(HyperOsMethodContract(
            ANC_CONTROLLER, "notifyPropertyChanged",
            listOf(BluetoothDevice::class.java, intType, Long::class.javaPrimitiveType!!), Void.TYPE,
        ))
        val get = checkNotNull(resolveMethod(HyperOsMethodContract(
            ANC_CONTROLLER, "getHeadsetPropertyBlock", listOf(BluetoothDevice::class.java), intType,
        )))
        hookBefore(get) {
            val device = args[0] as? BluetoothDevice ?: return@hookBefore
            val state = HyperOsHeadphoneAdapter.state
            val address = device.address
            val status = headsetBatteryOperationStatus(state, address) { property ->
                cacheRuntimeOwner(ANC_CONTROLLER, instance, state)
                captureRuntimeContext(instance)
                val controller = instance
                if (notify == null) stateScope.launch {
                    delay(25)
                    if (HyperOsHeadphoneAdapter.ownedState(address)?.commandTarget() == state.commandTarget()) {
                        notifyHeadsetPropertyChanged(controller, device, property)
                    }
                }
                else runCatching { notify.invoke(controller, device, property, 25L) }
                    .onFailure { error -> Log.w(TAG, "notify headset battery property failed", error) }
            }
            if (status != null) result = status
        }
    }

    /**
     * MiLink ultimately delegates its headset-card click to the MxBluetooth SDK. Third-party
     * devices do not have the Xiaomi support record required by that SDK, so route only the
     * exact active snapshot device to the module detail popup. If the module activity cannot be
     * started, leave the Hook result untouched and let the ROM implementation provide its normal
     * fallback. Native Xiaomi devices and every non-target address always keep the original path.
     */
    private fun hookSwitchToHeadsetActivity() {
        hookBefore(findMethod(PROFILE_CONTEXT, "switchToHeadsetActivity", BluetoothDevice::class.java)) {
            val device = args[0] as? BluetoothDevice ?: return@hookBefore
            if (!HyperOsHeadphoneAdapter.supports(device.address)) return@hookBefore
            captureRuntimeContext(instance)
            if (openModuleHeadsetActivity(device)) result = null
        }
    }

    private fun openModuleHeadsetActivity(device: BluetoothDevice): Boolean {
        val launchContext = context ?: return false
        val deviceName = runCatching { device.alias ?: device.name }.getOrNull()
        return runCatching {
            launchContext.startActivity(Intent(ACTION_SHOW_PODS_UI).apply {
                setClassName(BuildConfig.APPLICATION_ID, POPUP_ACTIVITY_CLASS)
                putExtra(EXTRA_FORCE_MODULE_POPUP, true)
                putExtra(BluetoothDevice.EXTRA_DEVICE, device)
                putExtra("bluetoothaddress", device.address)
                putExtra("device_name", deviceName)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
            })
            Log.d(TAG, "MiLink headset detail routed to module popup")
            true
        }.onFailure {
            Log.w(TAG, "module headset detail unavailable; keeping ROM path", it)
        }.getOrDefault(false)
    }

    private fun hookBluetoothDeviceResult(
        className: String,
        methodName: String,
        required: Boolean = false,
        result: (HeadphoneUiState) -> Any,
    ) {
        val install = {
            hookAfter(findMethod(className, methodName, BluetoothDevice::class.java)) {
                val device = args[0] as? BluetoothDevice ?: return@hookAfter
                val state = HyperOsHeadphoneAdapter.ownedState(device.address) ?: return@hookAfter
                cacheRuntimeOwner(className, instance, state)
                captureRuntimeContext(instance)
                this.result = result(state)
            }
        }
        if (required) install() else runCatching(install)
            .onFailure { Log.w(TAG, "hook $className.$methodName(BluetoothDevice) skipped", it) }
    }

    private fun hookStringAddressResult(className: String, methodName: String, result: (HeadphoneUiState) -> Any) {
        runCatching {
            hookAfter(findMethod(className, methodName, String::class.java)) {
                val state = HyperOsHeadphoneAdapter.ownedState(args[0] as? String) ?: return@hookAfter
                this.result = result(state)
            }
        }.onFailure { Log.w(TAG, "hook $className.$methodName(String) skipped", it) }
    }

    private fun hookAncCommand(className: String, methodName: String, integrationAnc: Int, result: Int) {
        runCatching {
            hookBefore(findMethod(className, methodName, BluetoothDevice::class.java)) {
                val device = args[0] as? BluetoothDevice ?: return@hookBefore
                val state = HyperOsHeadphoneAdapter.ownedState(device.address) ?: return@hookBefore
                val target = state.commandTarget() ?: return@hookBefore
                cacheRuntimeOwner(className, instance, state)
                captureRuntimeContext(instance)
                val resolvedAnc = miLinkIntegrationAncForCommand(
                    integrationAnc,
                    state.feature(FeatureId.NOISE_CONTROL.name),
                ) ?: return@hookBefore
                val ctx = context ?: return@hookBefore
                HyperOsHeadphoneAdapter.setNoiseControl(ctx, target, resolvedAnc)
                this.result = result
            }
        }.onFailure { Log.w(TAG, "hook $className.$methodName command skipped", it) }
    }

    private fun hookAncStateBlock() {
        runCatching {
            hookBefore(findMethod("com.miui.headset.runtime.AncBatteryController", "setAncStateBlock", BluetoothDevice::class.java, Int::class.javaPrimitiveType!!)) {
                val device = args[0] as? BluetoothDevice ?: return@hookBefore
                val state = HyperOsHeadphoneAdapter.ownedState(device.address) ?: return@hookBefore
                val target = state.commandTarget() ?: return@hookBefore
                cacheRuntimeOwner(ANC_CONTROLLER, instance, state)
                captureRuntimeContext(instance)
                val miLinkMode = args[1] as? Int ?: return@hookBefore
                val integrationAnc = miLinkIntegrationAncForCommand(
                    integrationAncFromMiLinkRuntime(miLinkMode),
                    state.feature(FeatureId.NOISE_CONTROL.name),
                ) ?: return@hookBefore
                val instanceContext = runCatching { getObjectField(instance, "context") as? Context }.getOrNull()
                if (instanceContext != null) {
                    context = instanceContext.applicationContext ?: instanceContext
                }
                val ctx = instanceContext ?: context ?: return@hookBefore
                HyperOsHeadphoneAdapter.setNoiseControl(ctx, target, integrationAnc)
                notifyHeadsetPropertyChanged(instance, device, 8)
                notifyHeadsetPropertyChanged(instance, device, 4)
                this.result = HEADSET_OPERATION_SUCCESS
            }
        }.onFailure { Log.w(TAG, "hook AncBatteryController.setAncStateBlock skipped", it) }
    }

    internal fun hookHeadsetInfoNoArg(methodName: String, result: (HeadphoneUiState) -> Any) {
        runCatching {
            hookAfter(findMethodByParamCount("com.miui.headset.api.HeadsetInfo", methodName, 0)) {
                val address = getObjectField(instance, "address") as? String ?: return@hookAfter
                val state = HyperOsHeadphoneAdapter.ownedState(address) ?: return@hookAfter
                this.result = result(state)
            }
        }.onFailure { Log.w(TAG, "hook HeadsetInfo.$methodName skipped", it) }
    }

    private fun registerStatusReceiver(ctx: Context?) {
        if (ctx == null || receiverRegistered) return
        context = ctx.applicationContext ?: ctx
        HeadphoneSnapshotReceiver.register(context ?: ctx)
        val filter = IntentFilter().apply {
            addAction(HeadphoneActionContract.ACTION_CONFIG_CHANGED)
        }
        context?.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (!isSentFrom(IpcSenderPolicy.moduleOnly)) return
                if (intent?.action == HeadphoneActionContract.ACTION_CONFIG_CHANGED) refreshConfig()
            }
        }, filter, Context.RECEIVER_EXPORTED)
        stateScope.launch {
            var previous = HeadphoneUiState()
            HeadphoneUiStore.state.collect { state ->
                val owned = state.takeIf { it.connected && it.commandTarget()?.isValid == true } ?: HeadphoneUiState()
                val target = owned.commandTarget()
                if (lastAncBatteryController?.target != target) lastAncBatteryController = null
                if (lastProfileContext?.target != target) lastProfileContext = null
                val before = previous.toIntegrationState()
                val after = owned.toIntegrationState()
                previous = owned
                if (processName == "com.milink.service:ui") cardHook.refresh()
                notifyRuntimeSnapshotChanged(
                    state = owned,
                    batteryChanged = before.battery != after.battery,
                    ancChanged = before.anc != after.anc,
                    spatialChanged = before.spatialAudioMode != after.spatialAudioMode,
                )
            }
        }
        receiverRegistered = true
        context?.let(HeadphoneSnapshotReceiver::requestSnapshot)
        context?.sendIdentitySharedBroadcast(Intent(HeadphoneActionContract.ACTION_HEADPHONE_UI_INIT).apply {
            setPackage("com.android.bluetooth")
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        })
    }

    private fun miLinkDeviceId(state: HeadphoneUiState): String =
        miLinkDevicePresentation(state.isTwsForHyperOs(), hyperOsPresentationTypeId()).deviceId

    private fun miLinkDeviceType(state: HeadphoneUiState): Int =
        miLinkDevicePresentation(state.isTwsForHyperOs(), hyperOsPresentationTypeId()).deviceType

    private fun miLinkBatteryLevels(state: HeadphoneUiState): List<Int> {
        val battery = state.toIntegrationState().battery
        return listOf(
            batteryValue(battery?.case), batteryValue(battery?.left), batteryValue(battery?.right),
            chargingValue(battery?.case), chargingValue(battery?.left), chargingValue(battery?.right),
        )
    }

    private fun batteryValue(params: org.hyperpods.connect.integration.BatterySlotPresentation?): Int {
        if (params?.isConnected != true) return -1
        return params.battery.coerceIn(0, 100)
    }

    private fun chargingValue(params: org.hyperpods.connect.integration.BatterySlotPresentation?): Int {
        return if (params?.isConnected == true && params.isCharging) 1 else 0
    }

    internal fun miLinkAudioEffectState(state: HeadphoneUiState): Int =
        when (state.feature(FeatureId.SPATIAL_AUDIO.name)?.confirmed) {
            "OFF" -> 0
            "FIXED", "HEAD_TRACKING" -> 1
            else -> -1
        }

    internal fun spatialAudioWritable(state: HeadphoneUiState): Boolean =
        spatialAudioHook.writable && state.feature(FeatureId.SPATIAL_AUDIO.name)?.writable == true

    private fun miLinkSwitchState(state: HeadphoneUiState): Int =
        if (spatialAudioWritable(state)) 1 else 0

    internal fun cacheRuntimeOwner(className: String, owner: Any?, state: HeadphoneUiState) {
        val target = state.commandTarget() ?: return
        val cached = RuntimeOwner(target, owner ?: return)
        when (className) {
            ANC_CONTROLLER -> lastAncBatteryController = cached
            PROFILE_CONTEXT -> lastProfileContext = cached
        }
    }

    internal fun captureRuntimeContext(owner: Any?) {
        val ownerContext = runCatching { getObjectField(owner, "context") as? Context }.getOrNull()
            ?: runCatching { getObjectField(owner, "mContext") as? Context }.getOrNull()
            ?: runCatching { getObjectField(lastProfileContext?.instance, "context") as? Context }.getOrNull()
            ?: runCatching { getObjectField(lastAncBatteryController?.instance, "context") as? Context }.getOrNull()
            ?: return
        context = ownerContext.applicationContext ?: ownerContext
    }

    internal fun notifySpatialUiChanged(owner: Any?, device: BluetoothDevice, mode: Int) {
        val audioEffectState = if (mode == 0) 0 else 1
        val target = HyperOsHeadphoneAdapter.ownedState(device.address)?.commandTarget() ?: return
        val owners = listOf(lastAncBatteryController, lastProfileContext)
            .filter { it?.target == target }.map { it?.instance }
        (listOf(owner) + owners).distinctBy { it?.javaClass?.name }.forEach { target ->
            notifyHeadsetPropertyChanged(target, device, 9)
            notifyHeadsetPropertyChanged(target, device, 4)
            notifyProfileAudioEffectListeners(target, audioEffectState)
        }
    }

    private fun notifyProfileAudioEffectListeners(owner: Any?, audioEffectState: Int) {
        runCatching {
            val listener = getObjectField(owner, "audioEffectListener")
            callMethod(listener, "invoke", audioEffectState)
        }.onFailure { }
    }

    private fun notifyHeadsetPropertyChanged(controller: Any?, device: BluetoothDevice, updateType: Int) {
        val listener = runCatching { getObjectField(controller, "headsetPropertyChangeListener") }.getOrNull() ?: return
        runCatching {
            callMethod(listener, "invoke", device, updateType)
        }.onFailure { }
    }

    private fun notifyRuntimeSnapshotChanged(
        state: HeadphoneUiState,
        batteryChanged: Boolean,
        ancChanged: Boolean,
        spatialChanged: Boolean,
    ) {
        if (!batteryChanged && !ancChanged && !spatialChanged) return
        val target = state.commandTarget() ?: return
        val address = state.address ?: return
        val device = runCatching {
            BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(address)
        }.getOrNull() ?: return
        val owners = listOfNotNull(lastAncBatteryController, lastProfileContext)
            .filter { it.target == target }.map { it.instance }.distinctBy { it.javaClass.name }
        owners.forEach { owner ->
            if (batteryChanged) notifyHeadsetPropertyChanged(owner, device, 4)
            if (ancChanged) notifyHeadsetPropertyChanged(owner, device, 8)
            if (spatialChanged) notifyHeadsetPropertyChanged(owner, device, 9)
        }
    }

    private const val ACTION_SHOW_PODS_UI = "org.hyperpods.connect.action.show_pods_ui"
    private const val POPUP_ACTIVITY_CLASS = "org.hyperpods.connect.PopupActivity"
    private const val EXTRA_FORCE_MODULE_POPUP = "org.hyperpods.connect.extra.FORCE_MODULE_POPUP"
}


internal const val HEADSET_OPERATION_SUCCESS = 100

internal fun headsetBatteryOperationStatus(
    state: HeadphoneUiState,
    address: String?,
    notify: (Int) -> Unit,
): Int? {
    if (!state.connected || state.commandTarget()?.isValid != true || !state.supportsAddress(address) ||
        state.batteries.values.none { it.level in 0..100 }
    ) return null
    notify(4)
    return HEADSET_OPERATION_SUCCESS
}


internal fun projectMiLinkHeadsetInfo(
    instance: Any?,
    deviceId: String,
    powers: List<Int>,
    ancMode: Int,
    deviceType: Int,
    switchState: Int,
    audioEffectState: Int,
) {
    setObjectField(instance, "deviceId", deviceId)
    setObjectField(instance, "powers", powers)
    setObjectField(instance, "mode", ancMode)
    setObjectField(instance, "type", deviceType)
    setObjectField(instance, "switchState", switchState)
    setObjectField(instance, "audioEffectState", audioEffectState)
}
