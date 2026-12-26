package org.hyperpods.connect

import android.app.Application
import android.content.Context
import android.util.Log
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.CopyOnWriteArraySet
import org.hyperpods.connect.config.ConfigManager
import org.hyperpods.connect.ipc.HeadphoneSnapshotReceiver
import org.hyperpods.connect.ipc.ModuleConfigContract
import org.hyperpods.connect.ipc.HeadphoneIpcContract
import org.hyperpods.connect.runtime.bluetoothprocess.driver.DefaultDriverCatalog

class HyperPodsConnectApp : Application(), XposedServiceHelper.OnServiceListener {
    override fun onCreate() {
        super.onCreate()
        HeadphoneSnapshotReceiver.register(this)
        XposedServiceHelper.registerListener(this)
    }

    override fun onServiceBind(service: XposedService) {
        Log.d(TAG, "LSPosed service bound api=${service.apiVersion} framework=${service.frameworkName}/${service.frameworkVersionCode}")
        runCatching {
            val prefs = getSharedPreferences(ConfigManager.PREFS_NAME, Context.MODE_PRIVATE)
            DefaultDriverCatalog.migrateLegacyOverrides(prefs) {
                service.getRemotePreferences(ConfigManager.PREFS_NAME)
            }
        }.onFailure { Log.w(TAG, "Unable to migrate driver preferences", it) }
        runCatching {
            val prefs = getSharedPreferences(ConfigManager.PREFS_NAME, Context.MODE_PRIVATE)
            if (ConfigManager.syncAutoLowLatency(prefs, service.getRemotePreferences(ConfigManager.PREFS_NAME))) {
                ModuleConfigContract.invalidate(this, HeadphoneIpcContract.BLUETOOTH_HOST_PACKAGE)
            }
        }.onFailure { Log.w(TAG, "Unable to synchronize automatic low latency", it) }
        xposedService = service
        notifyListeners(service)
    }

    override fun onServiceDied(service: XposedService) {
        if (xposedService == service) {
            Log.d(TAG, "LSPosed service died")
            xposedService = null
            notifyListeners(null)
        }
    }

    private fun notifyListeners(service: XposedService?) {
        listeners.forEach { it(service) }
    }

    companion object {
        private const val TAG = "HyperPodsConnect-App"

        @Volatile
        var xposedService: XposedService? = null
            private set

        private val listeners = CopyOnWriteArraySet<(XposedService?) -> Unit>()

        fun addServiceListener(listener: (XposedService?) -> Unit) {
            listeners.add(listener)
            listener(xposedService)
        }

        fun removeServiceListener(listener: (XposedService?) -> Unit) {
            listeners.remove(listener)
        }
    }
}
