package org.hyperpods.connect.hook

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Bundle
import android.os.SystemClock
import java.lang.reflect.Method
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.hyperpods.connect.BuildConfig
import org.hyperpods.connect.config.ConfigManager
import org.hyperpods.connect.ipc.HeadphoneSnapshotReceiver
import org.hyperpods.connect.ipc.IpcSenderPolicy
import org.hyperpods.connect.ipc.isSentFrom
import org.hyperpods.connect.integration.HyperOsHeadphoneAdapter
import org.hyperpods.connect.integration.HyperOsOfficialIslandConfig
import org.hyperpods.connect.integration.OfficialHeadsetIslandPayload
import org.hyperpods.connect.integration.ConnectionPresentationGate
import org.hyperpods.connect.integration.connectionPresentationKey
import org.hyperpods.connect.integration.isOfficialHeadsetReadyEdge
import org.hyperpods.connect.integration.officialIslandEmissionToken
import org.hyperpods.connect.integration.matchesOfficialIslandSnapshot
import org.hyperpods.connect.integration.shouldTriggerOfficialHeadsetIsland
import org.hyperpods.connect.integration.toOfficialHeadsetIslandPayload
import org.hyperpods.connect.ui.state.HeadphoneUiState
import org.hyperpods.connect.ui.state.HeadphoneUiStore
import moe.chenxy.headphones.core.operation.FeatureCommand
import org.hyperpods.connect.ipc.ModuleConfigContract
import org.hyperpods.connect.ipc.HeadphoneCommandTarget
import org.json.JSONObject

private const val OFFICIAL_ISLAND_PENDING_LIMIT = 8
private const val OFFICIAL_ISLAND_PENDING_TTL_MS = 10_000L
private const val ROM_BUILD_ISLAND_MESSAGE = 114
private const val ROM_DELIVER_ISLAND_MESSAGE = 104

@SuppressLint("MissingPermission")
class BluetoothUpstreamHeadsetHook : HookContext() {
    private val TAG = "HyperPodsConnect-Upstream"
    private data class OwnedDevice(val device: BluetoothDevice, val target: HeadphoneCommandTarget)
    private data class RegisteredCallback(val callback: Any, val owner: OwnedDevice)
    private data class PendingOfficialIsland(
        val deviceAddress: String,
        val target: HeadphoneCommandTarget,
        val snapshotRevision: Long,
        val payload: OfficialHeadsetIslandPayload,
        val createdAtMs: Long,
    ) {
        fun isExpired(nowMs: Long): Boolean = nowMs - createdAtMs >= OFFICIAL_ISLAND_PENDING_TTL_MS
    }
    private data class IslandDispatch(val handler: Any, val messageType: Int, val pending: PendingOfficialIsland?)

    private val callbacks = ConcurrentHashMap<IBinder, RegisteredCallback>()
    private val handler = Handler(Looper.getMainLooper())
    private val stateScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val hookedBinderClasses = linkedSetOf<String>()
    private val currentHeadsetDevice = AtomicReference<OwnedDevice?>()
    private var context: Context? = null
    private var receiverRegistered = false
    @Volatile private var officialIslandActive = false
    private var previousOfficialIslandState = HeadphoneUiState()
    private val pendingOfficialIslands = LinkedHashMap<String, PendingOfficialIsland>()
    private val queuedOfficialIslands = WeakHashMap<Any, PendingOfficialIsland>()
    private val triggeredOfficialIsland = ThreadLocal<PendingOfficialIsland>()
    private val islandDispatch = ThreadLocal<IslandDispatch>()
    private var lastOfficialEmissionToken: String? = null
    private val officialIslandPresentationGate = ConnectionPresentationGate()

    override fun onHook() {
        officialIslandActive = false
        val resolver = HyperOsHookContractResolver(this)
        resolver.install(
            HyperOsHookGroup.BLUETOOTH_BINDER,
            listOf(
                HyperOsMethodContract(
                    "com.android.bluetooth.ble.app.headset.BluetoothHeadsetService",
                    "onBind",
                    listOf(Intent::class.java),
                ),
            ),
        ) { hookHeadsetServiceBinder() }
        officialIslandActive = resolver.install(
            HyperOsHookGroup.OFFICIAL_ISLAND,
            listOf(
                HyperOsMethodContract(
                    "com.android.bluetooth.ble.app.MiuiBluetoothNotification",
                    "handleShowConnectedToast",
                    listOf(
                        Int::class.javaPrimitiveType!!,
                        Int::class.javaPrimitiveType!!,
                        Int::class.javaPrimitiveType!!,
                        Int::class.javaPrimitiveType!!,
                        BluetoothDevice::class.java,
                        String::class.java,
                    ),
                ),
                HyperOsMethodContract(
                    "com.android.bluetooth.ble.app.MiuiBluetoothNotificationApi",
                    "addConnectManager",
                    listOf(
                        BluetoothDevice::class.java,
                        Int::class.javaPrimitiveType!!,
                        Int::class.javaPrimitiveType!!,
                    ),
                ),
                HyperOsMethodContract(
                    "com.android.bluetooth.ble.app.MiuiBluetoothNotificationApi",
                    "showNewConnectedToast",
                    listOf(
                        Int::class.javaPrimitiveType!!,
                        Int::class.javaPrimitiveType!!,
                        Int::class.javaPrimitiveType!!,
                        Int::class.javaPrimitiveType!!,
                        BluetoothDevice::class.java,
                        String::class.java,
                    ),
                ),
            ),
        ) { hookNotificationBatteryUpstream() }
    }

    private fun hookNotificationBatteryUpstream() {
        val notificationClass = findClass("com.android.bluetooth.ble.app.MiuiBluetoothNotification")
        val showToast = notificationClass.method(
            "handleShowConnectedToast",
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            BluetoothDevice::class.java,
            String::class.java,
        )
        hookBefore(showToast) {
            val device = args[4] as? BluetoothDevice ?: return@hookBefore
            val state = HyperOsHeadphoneAdapter.ownedState(device.address) ?: return@hookBefore
            val payload = state.toOfficialHeadsetIslandPayload()
                ?: return@hookBefore
            setArg(1, payload.leftBattery)
            setArg(2, payload.rightBattery)
            setArg(3, payload.wearState)
            setArg(5, HyperOsOfficialIslandConfig.presentationTypeId)
            Log.d(
                TAG,
                "handleShowConnectedToast patched device=${device.describe()} " +
                    "left=${payload.leftBattery} right=${payload.rightBattery} " +
                    "wear=${payload.wearState}",
            )
        }
        runCatching {
            hookOfficialIslandDelivery(notificationClass, showToast.parameterTypes)
        }.onFailure { Log.w(TAG, "official island bundle attribution unavailable", it) }
        runCatching {
            hookAfter(
                notificationClass.method(
                    "checkIfSetStopShowDialog",
                    BluetoothDevice::class.java,
                ),
            ) {
                val device = args[0] as? BluetoothDevice ?: return@hookAfter
                val state = HyperOsHeadphoneAdapter.ownedState(device.address) ?: return@hookAfter
                if (ConfigManager.islandMode() != ConfigManager.ISLAND_MODE_OFFICIAL) return@hookAfter
                val pending = pendingOfficialIsland(device.address) ?: return@hookAfter
                if (pending.target != state.commandTarget()) return@hookAfter

                // The module already owns this exact Ready-session request, so there is no
                // separate Fast Connect dialog that the native island must wait for.
                result = -1
                Log.d(
                    TAG,
                    "official island Fast Connect wait bypassed device=${device.describe()}",
                )
            }
            Log.d(TAG, "MiuiBluetoothNotification.checkIfSetStopShowDialog hook installed")
        }.onFailure {
            Log.w(TAG, "hook MiuiBluetoothNotification.checkIfSetStopShowDialog skipped", it)
        }
        runCatching {
            hookBefore(notificationClass.method("invokeStatusBar", Context::class.java, String::class.java, Bundle::class.java)) {
                val bundle = args[2] as? Bundle
                if (shouldInterceptHeadsetWearIsland(bundle)) {
                    when (ConfigManager.islandMode()) {
                        ConfigManager.ISLAND_MODE_NONE, ConfigManager.ISLAND_MODE_MODULE -> {
                            result = null
                            Log.d(TAG, "invokeStatusBar swallowed headset_wear_notification island mode=${ConfigManager.islandMode()}")
                            return@hookBefore
                        }
                    }
                }
                patchHeadsetWearIslandBundle(instance, bundle)
                Log.d(TAG, "invokeStatusBar upstream action=${args[1]} bundle=$bundle focus=${bundle?.getString("miui.focus.param")}")
            }
            Log.d(TAG, "MiuiBluetoothNotification.invokeStatusBar debug hook installed")
        }.onFailure { Log.w(TAG, "hook MiuiBluetoothNotification.invokeStatusBar skipped", it) }
    }

    private fun hookOfficialIslandDelivery(notificationClass: Class<*>, toastParameters: Array<Class<*>>) {
        // HyperOS 4 uses one notification instance. Case 114 builds an a from the
        // bridge's c request, then case 104 delivers that a after mAddress may change.
        val request = findClass(notificationClass.name + "\$c").getDeclaredConstructor(*toastParameters)
        val params = findClass(notificationClass.name + "\$a").getDeclaredConstructor()
        val dispatch = findClass(notificationClass.name + "\$d").method("handleMessage", Message::class.java)
        check(dispatch.returnType == Void.TYPE)
        hookConstructorAfter(request) {
            val pending = triggeredOfficialIsland.get() ?: return@hookConstructorAfter
            instance?.let { synchronized(queuedOfficialIslands) { queuedOfficialIslands[it] = pending } }
        }
        hookConstructorAfter(params) {
            val build = islandDispatch.get()?.takeIf { it.messageType == ROM_BUILD_ISLAND_MESSAGE }
            val pending = build?.pending ?: return@hookConstructorAfter
            instance?.let { synchronized(queuedOfficialIslands) { queuedOfficialIslands[it] = pending } }
        }
        hookAround(dispatch) { chain ->
            val message = chain.args.firstOrNull() as? Message ?: return@hookAround chain.proceed()
            val type = message.what
            if (type != ROM_BUILD_ISLAND_MESSAGE && type != ROM_DELIVER_ISLAND_MESSAGE) return@hookAround chain.proceed()
            val handler = chain.thisObject ?: return@hookAround chain.proceed()
            val pending = synchronized(queuedOfficialIslands) { queuedOfficialIslands.remove(message.obj) }
            if (pending != null && !HyperOsHeadphoneAdapter.state.matchesOfficialIslandSnapshot(
                    pending.target, pending.snapshotRevision,
                )
            ) return@hookAround null
            val previous = islandDispatch.get()
            islandDispatch.set(IslandDispatch(handler, type, pending))
            try {
                chain.proceed()
            } finally {
                if (previous == null) islandDispatch.remove() else islandDispatch.set(previous)
            }
        }
    }

    private fun hookHeadsetServiceBinder() {
        val serviceClass = findClass("com.android.bluetooth.ble.app.headset.BluetoothHeadsetService")
        hookAfter(serviceClass.method("onBind", Intent::class.java)) {
            registerStatusReceiver(instance as? Context)
            val binder = result ?: return@hookAfter
            installHeadsetBinderHooks(binder.javaClass)
        }
        runCatching {
            hookAfter(serviceClass.method("onCreate")) {
                registerStatusReceiver(instance as? Context)
            }
        }.onFailure { Log.d(TAG, "hook BluetoothHeadsetService.onCreate skipped package=$packageName: ${it.message}") }
    }

    private fun registerStatusReceiver(ctx: Context?) {
        if (ctx == null || receiverRegistered) return
        context = ctx.applicationContext ?: ctx
        HeadphoneSnapshotReceiver.register(context ?: ctx)
        val filter = IntentFilter().apply {
            addAction(ModuleConfigContract.ACTION_CONFIG_CHANGED)
        }
        context?.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (!isSentFrom(IpcSenderPolicy.moduleOnly)) return
                if (intent?.action != ModuleConfigContract.ACTION_CONFIG_CHANGED) return
                refreshConfig()
                notifyRealStatus("config-changed")
                showOfficialHeadsetIsland(HeadphoneUiStore.state.value, "config-changed")
            }
        }, filter, Context.RECEIVER_EXPORTED)
        stateScope.launch {
            HeadphoneUiStore.state.collect { state ->
                val islandActive = officialIslandActive
                val readyEdge = islandActive && isOfficialHeadsetReadyEdge(previousOfficialIslandState, state)
                val presentationAllowed = !readyEdge || officialIslandPresentationGate.claim(
                    logicalDeviceKey = connectionPresentationKey(
                        vendorId = state.vendorId,
                        deviceName = state.title,
                        address = state.address,
                    ),
                    nowMs = SystemClock.elapsedRealtime(),
                )
                val bridgeOfficialIsland =
                    islandActive && ConfigManager.islandMode() == ConfigManager.ISLAND_MODE_OFFICIAL &&
                        shouldTriggerOfficialHeadsetIsland(previousOfficialIslandState, state) &&
                        presentationAllowed
                if (readyEdge && !presentationAllowed) {
                    Log.i(
                        TAG,
                        "suppress official island reconnect generation=${state.generationId} " +
                            "device=${state.title}",
                    )
                }
                previousOfficialIslandState = state
                currentHeadsetDevice.updateAndGet { selected ->
                    selected?.takeIf { HyperOsHeadphoneAdapter.ownedState(it.device.address)?.commandTarget() == it.target }
                }
                callbacks.forEach { (binder, registered) ->
                    val owner = registered.owner
                    if (HyperOsHeadphoneAdapter.ownedState(owner.device.address)?.commandTarget() != owner.target) {
                        callbacks.remove(binder, registered)
                    }
                }
                handler.post {
                    notifyRealStatus("snapshot", state)
                    if (bridgeOfficialIsland) {
                        showOfficialHeadsetIsland(state, "snapshot")
                    }
                }
            }
        }
        receiverRegistered = true
        context?.let(HeadphoneSnapshotReceiver::requestSnapshot)
        Log.d(TAG, "registered status receiver context=$context")
    }

    private fun installHeadsetBinderHooks(binderClass: Class<*>) {
        val className = binderClass.name
        if (!hookedBinderClasses.add(className)) return
        Log.d(TAG, "BluetoothHeadsetService binder class=$className")

        runCatching {
            hookBefore(binderClass.method("checkSupport", BluetoothDevice::class.java)) {
                val device = args[0] as? BluetoothDevice
                if (!isCurrentSupportedHeadset(device)) return@hookBefore
                rememberDevice(device)
                result = hyperOsSupportDescriptor()
                Log.d(TAG, "runtimeBinder.checkSupport forced device=${device.describe()} support=$result")
            }
            Log.d(TAG, "runtimeBinder.checkSupport hook installed")
        }.onFailure { Log.w(TAG, "hook runtimeBinder.checkSupport skipped", it) }

        hookAddressStringResult(binderClass, listOf("getDeviceInfo"), "getDeviceInfo") { hyperOsSupportDescriptor() }
        hookAddressStringResult(binderClass, listOf("isSupportAudioSwitch", "z1"), "isSupportAudioSwitch") { "1" }
        hookAddressBooleanResult(binderClass, listOf("isMiTWS", "O0"), "isMiTWS") {
            HyperOsHeadphoneAdapter.isTwsDevice()
        }
        hookAddressBooleanResult(binderClass, listOf("checkIsMiTWS", "B"), "checkIsMiTWS") {
            HyperOsHeadphoneAdapter.isTwsDevice()
        }
        hookAddressBooleanResult(binderClass, listOf("getRingFindState", "m0"), "getRingFindState") { false }

        runCatching {
            hookBefore(binderClass.method("setCommonCommand", Int::class.java, String::class.java, BluetoothDevice::class.java)) {
                val command = args[0] as? Int
                val value = args[1] as? String
                val device = args[2] as? BluetoothDevice
                if (!isCurrentSupportedHeadset(device)) return@hookBefore
                rememberDevice(device)
                result = when (command) {
                    102 -> "1"
                    123 -> "4"
                    else -> "1"
                }
                Log.d(TAG, "runtimeBinder.setCommonCommand forced command=$command value=$value device=${device.describe()} result=$result")
                sendRealStatus(device, "setCommonCommand:$command")
            }
            Log.d(TAG, "runtimeBinder.setCommonCommand hook installed")
        }.onFailure { Log.w(TAG, "hook runtimeBinder.setCommonCommand skipped", it) }

        hookBinderVoidDevice(binderClass, "connect") { device, method -> sendRealStatus(device, method) }
        hookBinderVoidDevice(binderClass, "getDeviceConfig") { device, method -> sendRealStatus(device, method) }
        hookBinderVoidDeviceString(binderClass, "getCommonConfig") { device, method -> sendRealStatus(device, method) }
        hookBinderAncMode(binderClass)
        hookBinderAncLevel(binderClass)

        runCatching {
            val callbackClass = findClass("com.android.bluetooth.ble.app.IMiuiHeadsetCallback")
            hookBefore(binderClass.method("register", callbackClass)) {
                val callback = args[0]
                val selected = currentHeadsetDevice.get() ?: return@hookBefore
                val (device, target) = selected
                if (HyperOsHeadphoneAdapter.ownedState(device.address)?.commandTarget() != target) return@hookBefore
                if (callback != null) {
                    rememberCallback(callback, selected)
                    result = null
                    Log.d(TAG, "runtimeBinder.register swallowed callback=$callback device=${device.describe()}")
                    requestBluetoothStatus("register")
                    sendRealStatus(device, "register")
                    sendRealStatusDelayed(device, "register-refresh", 350L)
                }
            }
            hookBefore(binderClass.method("registerCallbackDevice", callbackClass, BluetoothDevice::class.java)) {
                val callback = args[0] ?: return@hookBefore
                val device = args[1] as? BluetoothDevice ?: return@hookBefore
                val target = HyperOsHeadphoneAdapter.ownedState(device.address)?.commandTarget() ?: return@hookBefore
                rememberDevice(device)
                rememberCallback(callback, OwnedDevice(device, target))
                result = null
                Log.d(TAG, "runtimeBinder.registerCallbackDevice swallowed callback=$callback device=${device.describe()}")
                requestBluetoothStatus("registerCallbackDevice")
                sendRealStatus(device, "registerCallbackDevice")
                sendRealStatusDelayed(device, "registerCallbackDevice-refresh", 350L)
            }
            hookBefore(binderClass.method("unregister", callbackClass, BluetoothDevice::class.java)) {
                val callback = args[0]
                val device = args[1] as? BluetoothDevice
                if (!isCurrentSupportedHeadset(device) || callback == null) return@hookBefore
                forgetCallback(callback)
                result = null
                Log.d(TAG, "runtimeBinder.unregister swallowed callback=$callback device=${device.describe()}")
            }
            Log.d(TAG, "runtimeBinder callback hooks installed")
        }.onFailure { Log.w(TAG, "hook runtimeBinder callback methods skipped", it) }
    }

    private fun hookBinderVoidDevice(binderClass: Class<*>, methodName: String, after: (BluetoothDevice?, String) -> Unit) {
        runCatching {
            hookBefore(binderClass.method(methodName, BluetoothDevice::class.java)) {
                val device = args[0] as? BluetoothDevice
                if (HyperOsHeadphoneAdapter.ownedState(device?.address) == null) return@hookBefore
                rememberDevice(device)
                result = null
                Log.d(TAG, "runtimeBinder.$methodName swallowed device=${device.describe()}")
                requestBluetoothStatus(methodName)
                after(device, methodName)
                sendRealStatusDelayed(device, "$methodName-refresh", 350L)
            }
        }.onFailure { Log.w(TAG, "hook runtimeBinder.$methodName skipped", it) }
    }

    private fun hookAddressStringResult(binderClass: Class<*>, methodNames: List<String>, label: String, forced: () -> String) {
        val methodName = methodNames.firstOrNull { name ->
            runCatching { binderClass.method(name, String::class.java) }.isSuccess
        } ?: run {
            Log.w(TAG, "hook runtimeBinder.$label skipped: no method in $methodNames")
            return
        }
        runCatching {
            hookBefore(binderClass.method(methodName, String::class.java)) {
                val address = args[0] as? String
                if (address == null || !isCurrentSupportedAddress(address)) return@hookBefore
                result = forced()
                Log.d(TAG, "runtimeBinder.$label forced address=$address result=$result method=$methodName")
            }
            Log.d(TAG, "runtimeBinder.$label hook installed method=$methodName")
        }.onFailure { Log.w(TAG, "hook runtimeBinder.$label skipped", it) }
    }

    private fun hookAddressBooleanResult(
        binderClass: Class<*>,
        methodNames: List<String>,
        label: String,
        forced: () -> Boolean,
    ) {
        val methodName = methodNames.firstOrNull { name ->
            runCatching { binderClass.method(name, String::class.java) }.isSuccess
        } ?: run {
            Log.w(TAG, "hook runtimeBinder.$label skipped: no method in $methodNames")
            return
        }
        runCatching {
            hookBefore(binderClass.method(methodName, String::class.java)) {
                val address = args[0] as? String
                if (address == null || !isCurrentSupportedAddress(address)) return@hookBefore
                result = forced()
                Log.d(TAG, "runtimeBinder.$label forced address=$address result=$result method=$methodName")
            }
            Log.d(TAG, "runtimeBinder.$label hook installed method=$methodName")
        }.onFailure { Log.w(TAG, "hook runtimeBinder.$label skipped", it) }
    }

    private fun hookBinderVoidDeviceString(binderClass: Class<*>, methodName: String, after: (BluetoothDevice?, String) -> Unit) {
        runCatching {
            hookBefore(binderClass.method(methodName, BluetoothDevice::class.java, String::class.java)) {
                val device = args[0] as? BluetoothDevice
                val value = args[1] as? String
                if (HyperOsHeadphoneAdapter.ownedState(device?.address) == null) return@hookBefore
                rememberDevice(device)
                result = null
                Log.d(TAG, "runtimeBinder.$methodName swallowed value=$value device=${device.describe()}")
                requestBluetoothStatus("$methodName:$value")
                after(device, "$methodName:$value")
                sendRealStatusDelayed(device, "$methodName-refresh:$value", 350L)
            }
        }.onFailure { Log.w(TAG, "hook runtimeBinder.$methodName skipped", it) }
    }

    private fun hookBinderAncMode(binderClass: Class<*>) {
        runCatching {
            hookBefore(binderClass.method("changeAncMode", Int::class.java, BluetoothDevice::class.java)) {
                val mode = args[0] as? Int
                val device = args[1] as? BluetoothDevice
                val target = HyperOsHeadphoneAdapter.ownedState(device?.address)?.commandTarget() ?: return@hookBefore
                rememberDevice(device)
                result = null
                Log.d(TAG, "runtimeBinder.changeAncMode swallowed mode=$mode device=${device.describe()}")
                mode?.let { sendHeadphoneAnc(noiseControlFromMiuiMode(it), target) }
                sendRealStatus(device, "changeAncMode:$mode")
            }
        }.onFailure { Log.w(TAG, "hook runtimeBinder.changeAncMode skipped", it) }
    }

    private fun hookBinderAncLevel(binderClass: Class<*>) {
        runCatching {
            hookBefore(binderClass.method("changeAncLevel", String::class.java, BluetoothDevice::class.java)) {
                val level = args[0] as? String
                val device = args[1] as? BluetoothDevice
                val target = HyperOsHeadphoneAdapter.ownedState(device?.address)?.commandTarget() ?: return@hookBefore
                rememberDevice(device)
                result = null
                Log.d(TAG, "runtimeBinder.changeAncLevel swallowed level=$level device=${device.describe()}")
                level?.let { sendHeadphoneAncLevel(it, target) }
                sendRealStatus(device, "changeAncLevel:$level")
            }
        }.onFailure { Log.w(TAG, "hook runtimeBinder.changeAncLevel skipped", it) }
    }

    private fun rememberDevice(device: BluetoothDevice?) {
        val target = HyperOsHeadphoneAdapter.ownedState(device?.address)?.commandTarget() ?: return
        if (device != null) currentHeadsetDevice.set(OwnedDevice(device, target))
    }

    private fun rememberCallback(callback: Any, owner: OwnedDevice) {
        (callMethod(callback, "asBinder") as? IBinder)?.let { callbacks[it] = RegisteredCallback(callback, owner) }
    }

    private fun forgetCallback(callback: Any) {
        (callMethod(callback, "asBinder") as? IBinder)?.let { callbacks.remove(it) }
    }

    private fun Class<*>.method(name: String, vararg parameterTypes: Class<*>): Method {
        return getDeclaredMethod(name, *parameterTypes).apply { isAccessible = true }
    }

    private fun isCurrentSupportedHeadset(device: BluetoothDevice?): Boolean {
        if (device == null) return false
        val address = runCatching { device.address }.getOrNull()
        return HyperOsHeadphoneAdapter.supports(address)
    }

    private fun notifyRealStatus(reason: String, state: HeadphoneUiState = HyperOsHeadphoneAdapter.state) {
        val target = state.commandTarget() ?: return
        callbacks.values.asSequence().map { it.owner }
            .filter { it.target == target }
            .map { it.device.address }
            .distinct()
            .forEach { sendRealStatus(it, reason, expected = target) }
    }

    private fun sendRealStatus(device: BluetoothDevice?, reason: String) {
        device?.address?.let { sendRealStatus(it, reason) }
    }

    private fun sendRealStatusDelayed(device: BluetoothDevice?, reason: String, delayMs: Long) {
        device?.address?.let { sendRealStatus(it, reason, delayMs) }
    }

    private fun sendRealStatus(
        address: String,
        reason: String,
        delayMs: Long = 0,
        expected: HeadphoneCommandTarget? = null,
    ) {
        enqueueUpstreamStatus(handler, address, delayMs, expected) { target, payload ->
            callbacks.entries.toList().forEach { (binder, registered) ->
                if (registered.owner.target != target ||
                    !registered.owner.device.address.equals(address, ignoreCase = true) ||
                    HyperOsHeadphoneAdapter.ownedState(address)?.commandTarget() != target
                ) {
                    return@forEach
                }
                runCatching {
                    callMethod(registered.callback, "refreshStatus", address, payload)
                    Log.d(TAG, "sent real refreshStatus reason=$reason address=$address payload=$payload")
                }.onFailure {
                    callbacks.remove(binder, registered)
                    Log.w(TAG, "send real refreshStatus failed reason=$reason", it)
                }
            }
        }
    }

    private fun showOfficialHeadsetIsland(
        state: HeadphoneUiState,
        reason: String,
    ) {
        if (!officialIslandActive || ConfigManager.islandMode() != ConfigManager.ISLAND_MODE_OFFICIAL) return
        val payload = state.toOfficialHeadsetIslandPayload() ?: return
        val emissionToken = state.officialIslandEmissionToken() ?: return
        if (lastOfficialEmissionToken == emissionToken) {
            Log.d(TAG, "official island duplicate suppressed token=$emissionToken reason=$reason")
            return
        }
        val current = HyperOsHeadphoneAdapter.state
        val target = state.commandTarget() ?: return
        if (!current.matchesOfficialIslandSnapshot(target, state.snapshotRevision) ||
            !current.supportsAddress(state.address)
        ) return
        val appContext = context ?: return
        val device = runCatching {
            appContext.getSystemService(BluetoothManager::class.java)
                ?.adapter
                ?.getRemoteDevice(state.address)
        }.getOrNull() ?: return
        if (!HyperOsHeadphoneAdapter.supports(device.address)) return

        rememberDevice(device)
        val address = normalizeIslandAddress(device.address) ?: return
        val pending = synchronized(pendingOfficialIslands) {
            val now = SystemClock.elapsedRealtime()
            pendingOfficialIslands.values.removeAll { it.isExpired(now) }
            pendingOfficialIslands.remove(address)
            if (pendingOfficialIslands.size >= OFFICIAL_ISLAND_PENDING_LIMIT) {
                pendingOfficialIslands.remove(pendingOfficialIslands.keys.first())
            }
            PendingOfficialIsland(address, target, state.snapshotRevision, payload, now)
                .also { pendingOfficialIslands[address] = it }
        }
        runCatching {
            val apiClass = findClass("com.android.bluetooth.ble.app.MiuiBluetoothNotificationApi")
            apiClass.getDeclaredMethod(
                "addConnectManager",
                BluetoothDevice::class.java,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
            ).invoke(null, device, payload.requestFlag, 0)
            val showToast = apiClass.getDeclaredMethod(
                "showNewConnectedToast",
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                BluetoothDevice::class.java,
                String::class.java,
            )
            val previous = triggeredOfficialIsland.get()
            triggeredOfficialIsland.set(pending)
            try {
                showToast.invoke(
                    null,
                    payload.requestFlag,
                    payload.leftBattery,
                    payload.rightBattery,
                    payload.wearState,
                    device,
                    HyperOsOfficialIslandConfig.presentationTypeId,
                )
            } finally {
                if (previous == null) triggeredOfficialIsland.remove() else triggeredOfficialIsland.set(previous)
            }
        }.onSuccess {
            lastOfficialEmissionToken = emissionToken
            Log.i(
                TAG,
                "official island bridge reason=$reason device=${device.describe()} " +
                    "left=${payload.leftBattery} right=${payload.rightBattery} wear=${payload.wearState} " +
                    "officialTypeId=${HyperOsOfficialIslandConfig.presentationTypeId}",
            )
        }.onFailure {
            synchronized(pendingOfficialIslands) {
                if (pendingOfficialIslands[address] === pending) pendingOfficialIslands.remove(address)
            }
            Log.w(TAG, "official island bridge failed reason=$reason device=${device.describe()}", it)
        }
    }

    private fun normalizeIslandAddress(address: String?): String? =
        address?.trim()?.takeIf(String::isNotEmpty)?.uppercase()

    private fun pendingOfficialIsland(address: String, delivery: PendingOfficialIsland? = null): PendingOfficialIsland? {
        val key = normalizeIslandAddress(address) ?: return null
        return synchronized(pendingOfficialIslands) {
            val pending = pendingOfficialIslands[key] ?: return@synchronized null
            val expired = pending.isExpired(SystemClock.elapsedRealtime())
            if (expired || pending === delivery) pendingOfficialIslands.remove(key)
            pending.takeUnless { expired || (delivery != null && it !== delivery) }
        }
    }

    private fun patchHeadsetWearIslandBundle(instance: Any?, bundle: Bundle?) {
        if (bundle == null) return
        if (!shouldInterceptHeadsetWearIsland(bundle)) return
        if (ConfigManager.islandMode() != ConfigManager.ISLAND_MODE_OFFICIAL) return
        val address = normalizeIslandAddress(runCatching { getObjectField(instance, "mAddress") as? String }.getOrNull())
            ?: return
        val dispatch = islandDispatch.get()?.takeIf { it.messageType == ROM_DELIVER_ISLAND_MESSAGE } ?: return
        val delivery = dispatch.pending?.takeIf { it.deviceAddress == address } ?: return
        if (runCatching { getObjectField(instance, "mHandler") }.getOrNull() !== dispatch.handler) return
        val pending = pendingOfficialIsland(address, delivery) ?: return
        if (!HyperOsHeadphoneAdapter.state.matchesOfficialIslandSnapshot(pending.target, pending.snapshotRevision)) return
        val payload = pending.payload
        val leftText = payload.leftBattery
            .takeIf { it != OfficialHeadsetIslandPayload.BATTERY_UNAVAILABLE }
            ?.let { "$it%" }
        val rightText = payload.rightBattery
            .takeIf { it != OfficialHeadsetIslandPayload.BATTERY_UNAVAILABLE }
            ?.let { "$it%" }
        if (leftText == null && rightText == null) return
        patchIslandJson(bundle, "param", leftText, rightText)
        patchIslandJson(bundle, "island_param", leftText, rightText)
        Log.d(TAG, "patched headset_wear_notification island text left=$leftText right=$rightText")
    }

    private fun shouldInterceptHeadsetWearIsland(bundle: Bundle?): Boolean {
        return bundle?.getString("notifyId") == "headset_wear_notification"
    }

    private fun patchIslandJson(bundle: Bundle, key: String, leftText: String?, rightText: String?) {
        val raw = bundle.getString(key) ?: return
        runCatching {
            val json = JSONObject(raw)
            leftText?.let { putTextParams(json.optJSONObject("left"), it) }
            rightText?.let { putTextParams(json.optJSONObject("right"), it) }
            bundle.putString(key, json.toString())
        }.onFailure {
            Log.w(TAG, "patch island json failed key=$key raw=$raw", it)
        }
    }

    private fun putTextParams(area: JSONObject?, text: String) {
        if (area == null) return
        area.put(
            "textParams",
            JSONObject().apply {
                put("text", text)
                put("textColor", -1)
                put("turnAnim", true)
            }
        )
    }

    private fun requestBluetoothStatus(reason: String) {
        runCatching {
            val ctx = context ?: return
            HeadphoneSnapshotReceiver.requestSnapshot(ctx)
            Log.d(TAG, "requested bluetooth status reason=$reason package=$packageName")
        }.onFailure {
            Log.w(TAG, "request bluetooth status failed reason=$reason package=$packageName", it)
        }
    }

    private fun noiseControlFromMiuiMode(mode: Int): Int {
        return when (mode) {
            1 -> 2
            2 -> 3
            else -> 1
        }
    }

    private fun noiseControlFromMiuiLevel(level: String): Int {
        // MIUI binder level codes: 0103=Smart, 0101=Light, 0100=Medium, 0102=Deep.
        return when {
            level.startsWith("0103") -> 5
            level.startsWith("0101") -> 6
            level.startsWith("0100") -> 7
            level.startsWith("0102") -> 8
            level.startsWith("01") -> 7
            level.startsWith("02") -> 3
            else -> 1
        }
    }

    private fun sendHeadphoneAncLevel(level: String, target: HeadphoneCommandTarget) {
        when {
            level.startsWith("0201") -> {
                sendHeadphoneTransparencyVocalEnhancement(true, target)
            }
            level.startsWith("0200") -> {
                sendHeadphoneTransparencyVocalEnhancement(false, target)
            }
            else -> sendHeadphoneAnc(noiseControlFromMiuiLevel(level), target)
        }
    }

    private fun sendHeadphoneAnc(mode: Int, target: HeadphoneCommandTarget) {
        val ctx = context ?: run {
            Log.w(TAG, "sendHeadphoneAnc skipped: context is null mode=$mode")
            return
        }
        HyperOsHeadphoneAdapter.setNoiseControl(ctx, target, mode)
        Log.d(TAG, "headphone ANC command sent mode=$mode")
    }

    private fun sendHeadphoneTransparencyVocalEnhancement(enabled: Boolean, target: HeadphoneCommandTarget) {
        val ctx = context ?: run {
            Log.w(TAG, "sendHeadphoneTransparencyVocalEnhancement skipped: context is null enabled=$enabled")
            return
        }
        HyperOsHeadphoneAdapter.execute(
            ctx,
            target,
            FeatureCommand.SetTransparencyVocalEnhancement(enabled),
        )
        Log.d(TAG, "headphone transparency command sent enabled=$enabled")
    }

    private fun isCurrentSupportedAddress(address: String): Boolean {
        return HyperOsHeadphoneAdapter.supports(address)
    }

    private fun BluetoothDevice?.describe(): String {
        if (this == null) return "null"
        val address = runCatching { this.address }.getOrNull()
        val name = runCatching { this.name }.getOrNull()
        val alias = runCatching { this.alias }.getOrNull()
        return "BluetoothDevice(address=$address,name=$name,alias=$alias)"
    }
}

internal fun enqueueUpstreamStatus(
    handler: Handler,
    address: String,
    delayMs: Long,
    expected: HeadphoneCommandTarget? = null,
    deliver: (HeadphoneCommandTarget, String) -> Unit,
) {
    val target = HyperOsHeadphoneAdapter.ownedState(address)?.commandTarget() ?: return
    if (expected != null && expected != target) return
    handler.postDelayed({
        val state = HyperOsHeadphoneAdapter.ownedState(address)
        if (state != null && state.commandTarget() == target) {
            deliver(target, HyperOsHeadphoneAdapter.miuiRefreshPayload(state))
        }
    }, delayMs)
}
