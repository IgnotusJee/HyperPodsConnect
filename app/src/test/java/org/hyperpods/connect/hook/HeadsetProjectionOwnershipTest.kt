package org.hyperpods.connect.hook

import org.hyperpods.connect.ui.state.acceptFixture
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import com.android.bluetooth.ble.app.IMiuiHeadsetService
import com.android.bluetooth.ble.app.MiuiBluetoothNotification
import com.android.bluetooth.ble.app.MiuiBluetoothNotificationApi
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Executable
import java.lang.reflect.Proxy
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.hyperpods.connect.config.ConfigManager
import org.hyperpods.connect.integration.HyperOsOfficialIslandConfig
import org.hyperpods.connect.ipc.BatteryPayload
import org.hyperpods.connect.ipc.CapabilityPayload
import org.hyperpods.connect.ipc.FeatureValuePayload
import org.hyperpods.connect.ipc.ModuleConfigContract
import org.hyperpods.connect.ipc.HeadphoneIpcContract
import org.hyperpods.connect.ipc.HeadphoneSnapshotPayload
import org.hyperpods.connect.ipc.IpcConnectionState
import org.hyperpods.connect.ui.state.HeadphoneUiStore
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class HeadsetProjectionOwnershipTest {
    @After
    fun clear() {
        HeadphoneUiStore.clear()
        MiuiBluetoothNotificationApi.addConnectManagerCalls = 0
        MiuiBluetoothNotificationApi.queuedToasts.clear()
        MiuiBluetoothNotificationApi.onEnqueue = null
    }

    @Test
    fun `ownership switch discards delayed A status and B projects missing battery and ANC`() {
        val adapter = RuntimeEnvironment.getApplication().getSystemService(BluetoothManager::class.java).adapter
        val a = adapter.getRemoteDevice("11:22:33:44:55:66")
        val b = adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF")
        val fragmentA = Fragment(a)
        val fragmentB = Fragment(b)
        val nativeFragment = Fragment(adapter.getRemoteDevice("00:11:22:33:44:55"))
        val delivered = mutableListOf<Triple<String, String, String>>()
        val handler = Handler(Looper.getMainLooper())
        fun schedule(device: BluetoothDevice, delay: Long) {
            enqueueUpstreamStatus(handler, device.address, delay) { target, payload ->
                delivered += Triple(device.address, target.deviceId, payload)
            }
        }

        publish(a, generation = 1, withValues = true)
        SettingsHeadsetHook.injectFragmentStatus(fragmentA)
        assertEquals("79", fragmentA.refreshes.single().split(',')[0])
        assertEquals(listOf("0102"), fragmentA.ancLevels)
        schedule(a, 350)

        publish(b, generation = 2, withValues = false)
        SettingsHeadsetHook.injectFragmentStatus(fragmentA)
        SettingsHeadsetHook.injectFragmentStatus(fragmentB)
        SettingsHeadsetHook.injectFragmentStatus(nativeFragment)
        schedule(b, 0)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))

        val (address, owner, payload) = delivered.single()
        assertEquals(b.address, address)
        assertEquals(b.address, owner)
        assertMissingFields(payload)
        assertEquals(1, fragmentA.refreshes.size)
        assertMissingFields(fragmentB.refreshes.single())
        assertEquals(listOf("0000"), fragmentB.ancLevels)
        assertEquals(listOf("0|0100;0101;0102;0103;0200;0201|255,255,255|00"), fragmentB.uiInfo)
        assertTrue(nativeFragment.refreshes.isEmpty())
        assertTrue(nativeFragment.ancLevels.isEmpty())
        assertTrue(nativeFragment.uiInfo.isEmpty())
    }

    private fun assertMissingFields(payload: String) {
        val fields = payload.split(',')
        assertEquals(listOf("255", "255", "255"), fields.take(3))
        assertEquals("0000", fields[7])
    }

    @Test
    fun `disabled official island ignores Ready and config changes while Binder queries stay active`() {
        val fixture = IslandFixture(failOn = "handleShowConnectedToast")
        assertTrue(fixture.diagnostics.single { "group=official-island " in it }.let {
            "status=DISABLED" in it && "injected registration failure for handleShowConnectedToast" in it
        })
        assertTrue("status=ACTIVE" in fixture.diagnostics.single { "group=bluetooth-binder " in it })

        val app = RuntimeEnvironment.getApplication()
        val binder = IMiuiHeadsetService.Stub.Proxy()
        val device = device("11:22:33:44:55:66")
        val hook = fixture.hook
        hook.prefs = app.getSharedPreferences("island-test", Context.MODE_PRIVATE)
        // Collect synchronously so idling the main looper drains the actual snapshot callback.
        val scope = CoroutineScope(Dispatchers.Unconfined)
        setObjectField(hook, "stateScope", scope)
        fun assertNoIsland() {
            assertEquals(0, MiuiBluetoothNotificationApi.addConnectManagerCalls)
            assertTrue(MiuiBluetoothNotificationApi.queuedToasts.isEmpty())
            assertTrue((getObjectField(hook, "pendingOfficialIslands") as Map<*, *>).isEmpty())
        }
        fun query() = fixture.call("getDeviceInfo", binder, listOf(device.address)) { binder.getDeviceInfo(device.address) }
        try {
            fixture.call("onBind", app, listOf(Intent())) { binder }
            assertEquals(ConfigManager.ISLAND_MODE_OFFICIAL, ConfigManager.islandMode())
            publish(device, generation = 1, withValues = true)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(hook.hyperOsSupportDescriptor(), query())
            assertNoIsland()

            hook.prefs.edit().putString(ConfigManager.PREF_KEY_HYPEROS_PRESENTATION_TYPE_ID, "01010608").apply()
            val intent = Intent(ModuleConfigContract.ACTION_CONFIG_CHANGED)
            val receiver = shadowOf(app).registeredReceivers.single {
                it.intentFilter.hasAction(ModuleConfigContract.ACTION_CONFIG_CHANGED)
            }.broadcastReceiver
            val pending = BroadcastReceiver.PendingResult::class.java.getDeclaredConstructor().newInstance()
            setObjectField(pending, "mSentFromPackage", HeadphoneIpcContract.MODULE_PACKAGE)
            setObjectField(receiver, "mPendingResult", pending)
            receiver.onReceive(app, intent)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("01010608", hook.hyperOsPresentationTypeId())
            assertEquals(hook.hyperOsSupportDescriptor(), query())
            assertNoIsland()
        } finally {
            scope.cancel()
            hook.prefs.edit().clear().apply()
            hook.refreshConfig()
        }
    }

    @Test
    fun `delayed A delivery preserves native text while current B consumes its captured battery once`() {
        val fixture = IslandFixture()
        val a = device("11:22:33:44:55:66")
        val b = device("AA:BB:CC:DD:EE:FF")
        val paramsA = fixture.queue(a, generation = 1, level = 79)
        val paramsB = fixture.queue(b, generation = 2, level = 32)
        assertEquals(2, MiuiBluetoothNotificationApi.addConnectManagerCalls)
        assertEquals(listOf(a.address to 79, b.address to 32), MiuiBluetoothNotificationApi.queuedToasts)
        assertNative(fixture.deliver(a.address, paramsA))
        assertPatched(fixture.deliver(b.address.lowercase(), paramsB), "32%")
        assertNative(fixture.deliver(b.address, paramsB))
    }

    @Test
    fun `newer revision suppresses the posted island and its stale queued ROM delivery in the same generation`() {
        val fixture = IslandFixture()
        val device = device("11:22:33:44:55:66")
        publish(device, generation = 1, withValues = true, level = 79)
        val originating = HeadphoneUiStore.state.value
        Handler(Looper.getMainLooper()).post {
            callMethod(fixture.hook, "showOfficialHeadsetIsland", originating, "snapshot")
        }
        publish(device, generation = 1, withValues = true, level = 65, emittedAtMillis = 2)
        assertEquals(originating.commandTarget(), HeadphoneUiStore.state.value.commandTarget())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(MiuiBluetoothNotificationApi.queuedToasts.isEmpty())
        assertEquals(0, MiuiBluetoothNotificationApi.addConnectManagerCalls)

        val params = fixture.queue(device, generation = 1, level = 65, revision = 3)
        publish(device, generation = 1, withValues = true, level = 57, emittedAtMillis = 4)
        assertNative(fixture.deliver(device.address, params))
    }

    @Test
    fun `shared notification address overwritten by B cannot give B battery to A's queued params`() {
        val fixture = IslandFixture()
        val a = device("11:22:33:44:55:66")
        val b = device("AA:BB:CC:DD:EE:FF")
        val paramsA = fixture.queue(a, generation = 1, level = 79)
        val paramsB = fixture.queue(b, generation = 2, level = 32)

        assertNative(fixture.deliver(b.address, paramsA))
        assertPatched(fixture.deliver(b.address, paramsB), "32%")
    }

    @Test
    fun `unrelated and unattributed native islands leave the owned pending delivery intact`() {
        val fixture = IslandFixture()
        val a = device("11:22:33:44:55:66")
        val paramsA = fixture.queue(a, generation = 1, level = 79)

        assertNative(fixture.deliver("00:11:22:33:44:55"))
        assertNative(fixture.deliver(a.address))
        assertNative(fixture.deliver(null))
        assertNative(fixture.deliver("   "))
        assertPatched(fixture.deliver(a.address, paramsA), "79%")
    }

    @Test
    fun `expired pending island preserves native text even while the device remains owned`() {
        val fixture = IslandFixture()
        val a = device("11:22:33:44:55:66")
        val params = fixture.queue(a, generation = 1, level = 79)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertNative(fixture.deliver(a.address, params))
    }

    private fun device(address: String): BluetoothDevice =
        RuntimeEnvironment.getApplication().getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(address)

    private inner class IslandFixture(failOn: String? = null) {
        val diagnostics = mutableListOf<String>()
        private val callbacks = mutableMapOf<String, XposedInterface.Hooker>()
        private val notification = MiuiBluetoothNotification()
        private val context = RuntimeEnvironment.getApplication()
        private var request: MiuiBluetoothNotification.c? = null
        val hook = BluetoothUpstreamHeadsetHook().apply {
            appClassLoader = javaClass.classLoader!!
            packageName = "com.android.bluetooth"
            processName = packageName
            setObjectField(this, "context", context)
            module = (object : XposedModule() {}).apply {
                attachFramework(proxy<XposedInterface> { method, args ->
                    if (method == "log") {
                        if (args[1] == "HyperPodsConnect-Contract") diagnostics += args[2] as String
                        return@proxy null
                    }
                    check(method == "hook")
                    val executable = args[0] as Executable
                    check(executable.name != failOn) { "injected registration failure for $failOn" }
                    proxy<XposedInterface.HookBuilder> { builderMethod, hookArgs ->
                        check(builderMethod == "intercept")
                        val name = executable.name.substringAfterLast('$')
                        callbacks[name] = hookArgs[0] as XposedInterface.Hooker
                        proxy<XposedInterface.HookHandle> { _, _ -> Unit }
                    }
                })
            }
            val previousLog = Log.module
            try {
                Log.module = module
                onHook()
            } finally {
                Log.module = previousLog
            }
        }

        init {
            MiuiBluetoothNotificationApi.onEnqueue = {
                call("c", it)
                request = it
            }
        }

        fun queue(device: BluetoothDevice, generation: Long, level: Int, revision: Long = generation): MiuiBluetoothNotification.a {
            publish(device, generation, withValues = true, level = level, emittedAtMillis = revision)
            request = null
            callMethod(hook, "showOfficialHeadsetIsland", HeadphoneUiStore.state.value, "test")
            return MiuiBluetoothNotification.a().also { params ->
                dispatch(114, checkNotNull(request)) { call("a", params) }
            }
        }

        fun deliver(address: String?, params: MiuiBluetoothNotification.a = MiuiBluetoothNotification.a()): Bundle {
            notification.mAddress = address
            return Bundle().apply {
                putString("notifyId", "headset_wear_notification")
                putString("param", nativeIslandJson)
                putString("island_param", nativeIslandJson)
                dispatch(104, params) { call("invokeStatusBar", notification, listOf(context, "test", this)) }
            }
        }

        private fun dispatch(type: Int, payload: Any, proceed: () -> Unit) {
            val message = Message.obtain(notification.mHandler, type, payload)
            call("handleMessage", notification.mHandler, listOf(message), proceed)
        }

        fun call(method: String, receiver: Any, args: List<Any> = emptyList(), proceed: () -> Any? = { null }): Any? {
            return callbacks.getValue(method).intercept(proxy<XposedInterface.Chain> { name, _ ->
                when (name) {
                    "getArgs" -> args
                    "getThisObject" -> receiver
                    "proceed" -> proceed()
                    else -> error("unexpected chain call $name")
                }
            })
        }
    }

    private inline fun <reified T : Any> proxy(crossinline call: (String, Array<out Any?>) -> Any?): T =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, method, args ->
            call(method.name, args ?: emptyArray())
        } as T

    private fun assertNative(bundle: Bundle) {
        assertEquals(setOf("notifyId", "param", "island_param"), bundle.keySet())
        assertEquals("headset_wear_notification", bundle.getString("notifyId"))
        assertEquals(nativeIslandJson, bundle.getString("param"))
        assertEquals(nativeIslandJson, bundle.getString("island_param"))
    }

    private fun assertPatched(bundle: Bundle, expected: String) {
        for (key in listOf("param", "island_param")) {
            val json = JSONObject(bundle.getString(key)!!)
            assertEquals(expected, json.getJSONObject("left").getJSONObject("textParams").getString("text"))
            assertEquals("native right", json.getJSONObject("right").getJSONObject("textParams").getString("text"))
        }
    }

    private val nativeIslandJson =
        """{"left":{"textParams":{"text":"native left"}},"right":{"textParams":{"text":"native right"}}}"""

    private fun publish(
        device: BluetoothDevice,
        generation: Long,
        withValues: Boolean,
        level: Int = 79,
        emittedAtMillis: Long = generation,
    ) {
        assertTrue(HeadphoneUiStore.acceptFixture(HeadphoneSnapshotPayload(
            hostInstanceId = "host", deviceId = device.address, generationId = generation,
            vendorId = "SONY", primaryAddress = device.address, deviceName = "Device",
            connection = IpcConnectionState.READY, protocolReady = true, transport = "CLASSIC_SPP",
            topology = "EARBUDS_WITH_CASE", firmware = null, compatibility = null,
            batteries = if (withValues) listOf(BatteryPayload("LEFT", level, false)) else emptyList(),
            wearing = emptyMap(),
            features = if (withValues) {
                mapOf("NOISE_CONTROL" to FeatureValuePayload("NOISE_CANCELLATION_DEEP", null, false, null))
            } else emptyMap(),
            capabilities = if (withValues) {
                listOf(CapabilityPayload("NOISE_CONTROL", true, true, "VERIFIED", true, listOf("NOISE_CANCELLATION_DEEP")))
            } else emptyList(),
            operation = null, emittedAtMillis = emittedAtMillis, snapshotRevision = emittedAtMillis,
        )))
    }

    @Suppress("UNUSED_PARAMETER")
    private class Fragment(@JvmField val mDevice: BluetoothDevice) {
        @JvmField val mDeviceId = HyperOsOfficialIslandConfig.presentationTypeId
        @JvmField val mSupport = "${mDeviceId},1"
        val uiInfo = mutableListOf<String>()
        val ancLevels = mutableListOf<String>()
        val refreshes = mutableListOf<String>()

        fun updateAtUiInfo(payload: String) { uiInfo += payload }
        fun updateAncUi(level: String, updateDevice: Boolean) { ancLevels += level }
        fun refreshStatus(address: String, payload: String) {
            assertEquals(mDevice.address, address)
            refreshes += payload
        }
    }
}
