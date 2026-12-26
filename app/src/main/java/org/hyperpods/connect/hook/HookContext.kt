package org.hyperpods.connect.hook

import android.content.SharedPreferences
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import org.hyperpods.connect.config.ConfigManager
import org.hyperpods.connect.integration.HyperOsOfficialIslandConfig

abstract class HookContext {
    private class HookInstallation {
        val active = AtomicBoolean(false)
        val handles = mutableListOf<XposedInterface.HookHandle>()
    }

    private val currentInstallation = ThreadLocal<HookInstallation>()

    lateinit var module: XposedModule
    lateinit var appClassLoader: ClassLoader
    lateinit var prefs: SharedPreferences
    lateinit var packageName: String
    lateinit var processName: String

    abstract fun onHook()

    fun hyperOsPresentationTypeId(): String = HyperOsOfficialIslandConfig.presentationTypeId

    fun hyperOsSupportDescriptor(): String = HyperOsOfficialIslandConfig.supportDescriptor

    fun refreshConfig() {
        ConfigManager.refreshFromPrefs(prefs)
    }

    fun findClass(name: String): Class<*> = Class.forName(name, false, appClassLoader)

    fun findMethod(className: String, methodName: String, vararg parameterTypes: Class<*>): Method =
        findClass(className).getDeclaredMethod(methodName, *parameterTypes).apply { isAccessible = true }

    fun findConstructor(className: String, vararg parameterTypes: Class<*>): Constructor<*> =
        findClass(className).getDeclaredConstructor(*parameterTypes).apply { isAccessible = true }

    fun findMethodByParamCount(className: String, methodName: String, paramCount: Int): Method =
        findClass(className).declaredMethods.first { it.name == methodName && it.parameterTypes.size == paramCount }
            .apply { isAccessible = true }

    fun findConstructorByParamCount(className: String, paramCount: Int): Constructor<*> =
        findClass(className).declaredConstructors.first { it.parameterTypes.size == paramCount }
            .apply { isAccessible = true }

    fun hookAfter(method: Method, block: HookParam.() -> Unit) {
        hookAround(method) { chain ->
            val result = chain.proceed()
            HookParam(chain, result).apply(block).result
        }
    }

    fun hookBefore(method: Method, block: HookParam.() -> Unit) {
        hookAround(method) { chain ->
            val param = HookParam(chain, null).apply(block)
            when {
                param.hasResult -> param.result
                param.changedArgs != null -> chain.proceed(param.changedArgs!!.toTypedArray())
                else -> chain.proceed()
            }
        }
    }

    fun hookConstructorAfter(constructor: Constructor<*>, block: HookParam.() -> Unit) {
        hookAround(constructor) { chain ->
            chain.proceed().also { HookParam(chain, it).apply(block) }
        }
    }

    internal fun installHookGroup(block: () -> Unit) {
        val previous = currentInstallation.get()
        val installation = HookInstallation()
        currentInstallation.set(installation)
        try {
            block()
            installation.active.set(true)
        } catch (failure: Throwable) {
            // A callback already handed to the framework still sees a closed gate.
            installation.handles.asReversed().forEach { handle -> runCatching { handle.unhook() } }
            throw failure
        } finally {
            if (previous == null) currentInstallation.remove() else currentInstallation.set(previous)
        }
    }

    internal fun hookAround(method: Executable, block: (XposedInterface.Chain) -> Any?) {
        val installation = currentInstallation.get()
        val gate = installation?.active
        val handle = module.hook(method).intercept { chain ->
            if (gate?.get() == false) chain.proceed() else block(chain)
        }
        installation?.handles?.add(handle)
    }
}

object Log {
    @Volatile
    var module: XposedModule? = null

    fun v(tag: String, message: String) {
        if (ConfigManager.logLevel() < ConfigManager.LOG_LEVEL_DEBUG) return
        module?.log(android.util.Log.INFO, tag, message)
    }

    fun i(tag: String, message: String) {
        if (ConfigManager.logLevel() < ConfigManager.LOG_LEVEL_BASIC) return
        module?.log(android.util.Log.INFO, tag, message)
    }

    fun d(tag: String, message: String) {
        if (ConfigManager.logLevel() < ConfigManager.LOG_LEVEL_DEBUG) return
        module?.log(android.util.Log.INFO, tag, message)
    }

    fun d(tag: String, message: String, throwable: Throwable) {
        if (ConfigManager.logLevel() < ConfigManager.LOG_LEVEL_DEBUG) return
        module?.log(android.util.Log.ERROR, tag, message, throwable)
    }

    fun w(tag: String, message: String) {
        if (ConfigManager.logLevel() < ConfigManager.LOG_LEVEL_BASIC) return
        module?.log(android.util.Log.INFO, tag, message)
    }

    fun w(tag: String, message: String, throwable: Throwable) {
        if (ConfigManager.logLevel() < ConfigManager.LOG_LEVEL_BASIC) return
        module?.log(android.util.Log.ERROR, tag, message, throwable)
    }

    fun e(tag: String, message: String) {
        if (ConfigManager.logLevel() < ConfigManager.LOG_LEVEL_BASIC) return
        module?.log(android.util.Log.ERROR, tag, message)
    }

    fun e(tag: String, message: String, throwable: Throwable) {
        if (ConfigManager.logLevel() < ConfigManager.LOG_LEVEL_BASIC) return
        module?.log(android.util.Log.ERROR, tag, message, throwable)
    }
}

class HookParam(private val chain: XposedInterface.Chain, initialResult: Any?) {
    val args: List<Any?> = chain.args
    val instance: Any? = chain.thisObject
    var hasResult = false
        private set
    var result: Any? = initialResult
        set(value) {
            hasResult = true
            field = value
        }

    internal var changedArgs: MutableList<Any?>? = null
        private set

    fun setArg(index: Int, value: Any?) {
        val mutable = changedArgs ?: chain.args.toMutableList().also { changedArgs = it }
        mutable[index] = value
    }
}

fun getObjectField(instance: Any?, fieldName: String): Any? {
    if (instance == null) return null
    var cls: Class<*>? = instance.javaClass
    while (cls != null) {
        runCatching {
            return cls.getDeclaredField(fieldName).apply { isAccessible = true }.get(instance)
        }
        cls = cls.superclass
    }
    throw NoSuchFieldException(fieldName)
}

fun setObjectField(instance: Any?, fieldName: String, value: Any?) {
    if (instance == null) return
    var cls: Class<*>? = instance.javaClass
    while (cls != null) {
        runCatching {
            cls.getDeclaredField(fieldName).apply { isAccessible = true }.set(instance, value)
            return
        }
        cls = cls.superclass
    }
    throw NoSuchFieldException(fieldName)
}

fun callMethod(instance: Any?, methodName: String, vararg args: Any?): Any? {
    if (instance == null) return null
    var cls: Class<*>? = instance.javaClass
    while (cls != null) {
        cls.declaredMethods.firstOrNull { it.name == methodName && it.parameterTypes.size == args.size }?.let {
            it.isAccessible = true
            return it.invoke(instance, *args)
        }
        cls = cls.superclass
    }
    throw NoSuchMethodException(methodName)
}
