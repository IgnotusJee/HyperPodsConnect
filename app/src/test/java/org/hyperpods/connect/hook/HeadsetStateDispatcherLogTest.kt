package org.hyperpods.connect.hook

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothLeAudio
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile.EXTRA_STATE
import android.bluetooth.BluetoothProfile.STATE_CONNECTED
import android.bluetooth.BluetoothProfile.STATE_CONNECTING
import android.bluetooth.BluetoothProfile.STATE_DISCONNECTED
import android.bluetooth.BluetoothProfile.STATE_DISCONNECTING
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Looper
import com.android.bluetooth.a2dp.A2dpService
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Executable
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import org.hyperpods.connect.config.ConfigManager
import org.hyperpods.connect.pods.HeadphoneSessionCoordinator
import org.hyperpods.connect.runtime.bluetoothprocess.BluetoothProcessRuntimeHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class HeadsetStateDispatcherLogTest {
    @Test
    fun `A2DP transitions and LE Audio connection paths omit the device address from logs`() {
        val app = RuntimeEnvironment.getApplication()
        val service = A2dpService(app)
        val address = "AA:BB:CC:DD:EE:FF"
        val device = app.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(address)
        assertEquals(address, device.address)

        val prefs = app.getSharedPreferences("dispatcher-log-test", Context.MODE_PRIVATE)
        prefs.edit().putInt(ConfigManager.PREF_KEY_LOG_LEVEL, ConfigManager.LOG_LEVEL_DEBUG).apply()
        val oldConfig = ConfigManager.current()
        val oldLogModule = Log.module
        val callbacks = mutableMapOf<String, XposedInterface.Hooker>()
        val module = captureHooksAndLogs(callbacks)
        val runtime = BluetoothProcessRuntimeHost
        val initialized = ReflectionHelpers.getField<AtomicBoolean>(runtime, "initialized")
        val wasInitialized = initialized.get()
        val oldHostContext = ReflectionHelpers.getField<Context?>(runtime, "context")
        val coordinator = HeadphoneSessionCoordinator
        val oldReceiverContext = ReflectionHelpers.getField<Context?>(coordinator, "receiverContext")
        val oldCoordinatorContext = ReflectionHelpers.getField<Context?>(coordinator, "mContext")
        val oldCoordinatorPrefs = ReflectionHelpers.getField<SharedPreferences?>(coordinator, "mPrefs")
        val dispatcher = HeadsetStateDispatcher
        val looper = shadowOf(Looper.getMainLooper())
        try {
            ConfigManager.refreshFromPrefs(prefs)
            Log.module = module
            dispatcher.module = module
            dispatcher.appClassLoader = service.javaClass.classLoader!!
            dispatcher.prefs = prefs
            dispatcher.onHook()
            ShadowLog.clear()

            val a2dp = callbacks.getValue("handleConnectionStateChanged")
            val a2dpStates = listOf(STATE_DISCONNECTED, STATE_CONNECTING, STATE_CONNECTED,
                STATE_DISCONNECTING, STATE_DISCONNECTED)
            a2dpStates.zipWithNext().forEach { (previous, current) ->
                a2dp.intercept(proxy<XposedInterface.Chain> { method, _ ->
                    when (method) {
                        "getArgs" -> listOf(device, previous, current)
                        "getThisObject" -> service
                        "proceed" -> null
                        else -> error("Unexpected hook chain call $method")
                    }
                })
                looper.idle()
                assertTrue(ShadowLog.getLogs().any { it.msg == "A2DP Connection State: $current" })
            }

            val leAction = BluetoothLeAudio.ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED
            val leReceiver = shadowOf(app).registeredReceivers.single { it.intentFilter.hasAction(leAction) }
            for (state in listOf(STATE_CONNECTED, STATE_DISCONNECTING, STATE_DISCONNECTED)) {
                leReceiver.broadcastReceiver.onReceive(service, Intent(leAction)
                    .putExtra(BluetoothDevice.EXTRA_DEVICE, device)
                    .putExtra(EXTRA_STATE, state))
                looper.idleFor(Duration.ofMillis(250))
            }

            val logs = ShadowLog.getLogs()
            assertTrue(logs.any { it.msg.startsWith("LE Audio group settled; starting session group=") })
            assertEquals(2, logs.count { it.msg == "LE Audio profile disconnected" })
            assertTrue(logs.any { it.msg.startsWith("LE Audio group lookup unavailable") })
            for (entry in logs) {
                val line = "${entry.tag}: ${entry.msg}\n${entry.throwable?.stackTraceToString().orEmpty()}"
                assertFalse("Device address leaked in $line", line.contains(address, ignoreCase = true))
            }
        } finally {
            Log.module = oldLogModule
            ReflectionHelpers.setStaticField(ConfigManager::class.java, "cachedConfig", oldConfig)
            ReflectionHelpers.setStaticField(HeadsetStateDispatcher::class.java, "profileReceiverRegistered", false)
            ReflectionHelpers.setField(coordinator, "receiverContext", oldReceiverContext)
            ReflectionHelpers.setField(coordinator, "mContext", oldCoordinatorContext)
            ReflectionHelpers.setField(coordinator, "mPrefs", oldCoordinatorPrefs)
            if (!wasInitialized) {
                ReflectionHelpers.getField<CoroutineScope>(runtime, "scope").coroutineContext.cancelChildren()
                ReflectionHelpers.setField(runtime, "context", oldHostContext)
                initialized.set(false)
            }
        }
    }

    private fun captureHooksAndLogs(callbacks: MutableMap<String, XposedInterface.Hooker>): XposedModule =
        (object : XposedModule() {}).apply {
            attachFramework(proxy<XposedInterface> { method, args ->
                when (method) {
                    "log" -> {
                        val throwable = args.getOrNull(3) as? Throwable
                        val message = args[2] as String
                        android.util.Log.println(args[0] as Int, args[1] as String,
                            if (throwable == null) message else "$message\n${throwable.stackTraceToString()}")
                        null
                    }
                    "hook" -> {
                        val executable = args[0] as Executable
                        proxy<XposedInterface.HookBuilder> { builderMethod, hookArgs ->
                            check(builderMethod == "intercept")
                            callbacks[executable.name] = hookArgs[0] as XposedInterface.Hooker
                            proxy<XposedInterface.HookHandle> { name, _ -> error("Unexpected hook handle call $name") }
                        }
                    }
                    else -> error("Unexpected Xposed call $method")
                }
            })
        }

    private inline fun <reified T : Any> proxy(crossinline call: (String, Array<out Any?>) -> Any?): T =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, method, args ->
            call(method.name, args ?: emptyArray())
        } as T
}
