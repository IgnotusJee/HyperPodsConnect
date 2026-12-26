package org.hyperpods.connect.hook

import org.hyperpods.connect.ui.state.acceptFixture
import android.app.Application
import com.miui.circulate.api.protocol.headset.HeadsetServiceController
import com.miui.circulate.api.service.CirculateServiceInfo
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Executable
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import org.hyperpods.connect.hook.milink.MiLinkServiceHook
import org.hyperpods.connect.ipc.CapabilityPayload
import org.hyperpods.connect.ipc.HeadphoneSnapshotPayload
import org.hyperpods.connect.ipc.IpcConnectionState
import org.hyperpods.connect.ui.state.HeadphoneUiStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class HyperOsRequiredHookInstallTest {
    @Test
    fun `partial group callbacks preserve native results even after rollback fails`() {
        val context = object : HookContext() { override fun onHook() = Unit }
        context.packageName = "fixture"
        context.processName = "fixture"
        val callbacks = mutableListOf<XposedInterface.Hooker>()
        val diagnostics = mutableListOf<String>()
        var rollbackAttempts = 0
        context.module = recordingModule(diagnostics, failOn = "setAudioEffect", unhook = {
            rollbackAttempts++
            error("injected unhook failure")
        }) { _, interceptor -> callbacks += interceptor }
        val lateMethod = HeadsetServiceController::class.java.getDeclaredMethod(
            "setAudioEffect", CirculateServiceInfo::class.java, Int::class.javaPrimitiveType!!,
        )
        val constructor = CirculateServiceInfo::class.java.getDeclaredConstructor(String::class.java)
        val earlierMethod = Any::class.java.getDeclaredMethod("toString")
        var mutations = 0
        var nativeCalls = 0
        val chain = proxy<XposedInterface.Chain> { name, _ ->
            check(name == "proceed") { "disabled callback touched $name" }
            nativeCalls++
            "native"
        }
        val previousLog = Log.module
        try {
            Log.module = context.module
            assertFalse(HyperOsHookContractResolver(context).install(HyperOsHookGroup.MILINK_UI, emptyList()) {
                context.hookBefore(earlierMethod) { mutations++; result = "overridden" }
                context.hookAfter(earlierMethod) { mutations++; result = "overridden" }
                context.hookConstructorAfter(constructor) { mutations++ }
                assertEquals("native", callbacks.first().intercept(chain))
                context.hookBefore(lateMethod) { mutations++ }
            })
        } finally {
            Log.module = previousLog
        }
        assertTrue(diagnostics.single().contains("status=DISABLED"))
        assertEquals(3, rollbackAttempts)
        assertEquals(3, callbacks.size)
        callbacks.forEach { assertEquals("native", it.intercept(chain)) }
        assertEquals(4, nativeCalls)
        assertEquals(0, mutations)
    }

    @Test
    fun `each nested required installer reports DISABLED when framework registration fails`() {
        checkFailures(
            BluetoothUpstreamHeadsetHook(), "com.android.bluetooth", "com.android.bluetooth",
            HyperOsHookGroup.BLUETOOTH_BINDER, "onBind",
        )
        checkFailures(
            BluetoothUpstreamHeadsetHook(), "com.android.bluetooth", "com.android.bluetooth",
            HyperOsHookGroup.OFFICIAL_ISLAND, "handleShowConnectedToast",
        )
        checkFailures(
            SettingsHeadsetHook, "com.android.settings", "com.android.settings",
            HyperOsHookGroup.SETTINGS_HEADSET, "getDeviceInfo", "isSupportAudioSwitch",
        )
        checkFailures(
            MiLinkServiceHook, "com.milink.service", "com.milink.service:core",
            HyperOsHookGroup.MILINK_CORE, "HeadsetInfo", "getDeviceId", "getHeadsetPropertyBlock",
            "switchToHeadsetActivity",
        )
        checkFailures(
            MiLinkServiceHook, "com.milink.service", "com.milink.service:core",
            HyperOsHookGroup.MILINK_SPATIAL, "getAudioSpatialEffectState", "setAudioEffectState",
        )
        checkFailures(
            MiLinkServiceHook, "com.milink.service", "com.milink.service:ui",
            HyperOsHookGroup.MILINK_UI, "onAttachedToWindow", "onDetachedFromWindow",
            "setHeadsetDeviceInfo", "x", "setAudioEffect", "setHeadsetId",
        )
    }

    @Test
    fun `spatial controller intercepts unsupported requests before the native writer`() {
        val context = MiLinkServiceHook
        val methods = mutableMapOf<Executable, XposedInterface.Hooker>()
        context.packageName = "com.milink.service"
        context.processName = "com.milink.service:ui"
        context.appClassLoader = javaClass.classLoader!!
        context.module = recordingModule { executable, interceptor -> methods[executable] = interceptor }
        context.onHook()

        val controller = HeadsetServiceController()
        val method = controller.javaClass.getDeclaredMethod(
            "setAudioEffect", CirculateServiceInfo::class.java, Int::class.javaPrimitiveType!!,
        )
        val interceptor = methods.getValue(method)
        var nativeWrites = 0
        val target = "11:22:33:44:55:66"
        fun click(address: String, mode: Int): Any? {
            val info = CirculateServiceInfo(address)
            return interceptor.intercept(proxy<XposedInterface.Chain> { name, _ ->
                when (name) {
                    "getArgs" -> listOf(info, mode)
                    "getThisObject" -> controller
                    "proceed" -> {
                        nativeWrites++
                        controller.setAudioEffect(info, mode)
                    }
                    else -> error("unexpected chain call $name")
                }
            })
        }

        try {
            for ((index, access) in listOf("absent", "getter-only", "writable").withIndex()) {
                assertTrue(HeadphoneUiStore.acceptFixture(HeadphoneSnapshotPayload(
                    hostInstanceId = "host", deviceId = "device", generationId = index + 1L,
                    vendorId = "SONY", primaryAddress = target, deviceName = "Device",
                    connection = IpcConnectionState.READY, protocolReady = true, transport = "CLASSIC_SPP",
                    firmware = null, compatibility = null, batteries = emptyList(), wearing = emptyMap(),
                    features = emptyMap(), capabilities = if (access == "absent") emptyList() else listOf(
                        CapabilityPayload("SPATIAL_AUDIO", true, access == "writable", "VERIFIED", true,
                            listOf("OFF", "FIXED", "HEAD_TRACKING")),
                    ),
                    operation = null, emittedAtMillis = 1, snapshotRevision = index + 1L,
                )))
                for (mode in 0..2) {
                    val allowed = access == "writable" && mode != 2
                    assertEquals(if (allowed) 100 else 208, (click(target, mode) as CompletableFuture<*>).join())
                }
            }
            assertEquals(2, nativeWrites)
            assertEquals(100, (click("AA:BB:CC:DD:EE:FF", 2) as CompletableFuture<*>).join())
            assertEquals(3, nativeWrites)
        } finally {
            HeadphoneUiStore.clear()
        }
    }

    private fun checkFailures(
        context: HookContext,
        packageName: String,
        processName: String,
        group: HyperOsHookGroup,
        vararg requiredMethods: String,
    ) {
        fun run(failOn: String?): Pair<List<String>, List<String>> {
            val attempted = mutableListOf<String>()
            val diagnostics = mutableListOf<String>()
            val module = recordingModule(diagnostics, failOn, attempted)
            context.packageName = packageName
            context.processName = processName
            context.appClassLoader = javaClass.classLoader!!
            context.module = module
            val previousLog = Log.module
            try {
                Log.module = module
                context.onHook()
            } finally {
                Log.module = previousLog
            }
            return attempted to diagnostics.filter { "group=${group.wireName} " in it }
        }

        assertTrue(run(null).second.single().contains("status=ACTIVE"))
        for (name in requiredMethods) {
            val (attempted, reports) = run(name)
            assertTrue("framework reached $name", name in attempted)
            assertEquals(1, reports.size)
            assertTrue(reports.single(), "status=DISABLED" in reports.single())
            assertTrue(reports.single(), "injected registration failure for $name" in reports.single())
        }
    }

    private fun recordingModule(
        diagnostics: MutableList<String> = mutableListOf(),
        failOn: String? = null,
        attempted: MutableList<String> = mutableListOf(),
        unhook: () -> Unit = {},
        installed: (Executable, XposedInterface.Hooker) -> Unit = { _, _ -> },
    ): XposedModule = (object : XposedModule() {}).apply {
        attachFramework(proxy<XposedInterface> { method, args ->
            when (method) {
                "hook" -> {
                    val executable = args[0] as Executable
                    val name = if (executable is java.lang.reflect.Constructor<*>) {
                        executable.declaringClass.simpleName
                    } else {
                        executable.name
                    }
                    attempted += name
                    check(name != failOn) { "injected registration failure for $name" }
                    proxy<XposedInterface.HookBuilder> { builderMethod, hookArgs ->
                        check(builderMethod == "intercept")
                        installed(executable, hookArgs[0] as XposedInterface.Hooker)
                        proxy<XposedInterface.HookHandle> { name, _ ->
                            check(name == "unhook")
                            unhook()
                        }
                    }
                }
                "log" -> {
                    if (args[1] == "HyperPodsConnect-Contract") diagnostics += args[2] as String
                    null
                }
                else -> error("unexpected framework call $method")
            }
        })
    }

    private inline fun <reified T : Any> proxy(crossinline call: (String, Array<out Any?>) -> Any?): T =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, method, args ->
            call(method.name, args ?: emptyArray())
        } as T
}
