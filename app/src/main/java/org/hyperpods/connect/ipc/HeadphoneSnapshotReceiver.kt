package org.hyperpods.connect.ipc

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.UUID
import org.hyperpods.connect.BuildConfig
import org.hyperpods.connect.config.ConfigManager
import org.hyperpods.connect.profile.DeviceProfileRepository
import org.hyperpods.connect.ui.state.HeadphoneUiStore
import org.hyperpods.connect.ui.state.SnapshotReceipt

/** Registers before sending requests so even a cold-host reply can establish ownership. */
object HeadphoneSnapshotReceiver {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var registered = false

    @Synchronized
    fun register(context: Context) {
        if (registered) return
        val appContext = context.applicationContext ?: context
        appContext.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (!isSentFrom(IpcSenderPolicy.bluetoothOnly)) return
                val event = intent?.takeIf { it.`package` == appContext.packageName } ?: return
                HeadphoneIpcContract.decodeCommandResult(event)?.let {
                    HeadphoneCommandClient.onResult(appContext, it)
                    return
                }
                val snapshot = HeadphoneIpcContract.decodeSnapshot(event) ?: return
                val requestId = event.getStringExtra(HeadphoneIpcContract.EXTRA_REQUEST_ID)
                val receipt = HeadphoneUiStore.store.receive(snapshot, requestId, SystemClock.elapsedRealtime())
                if ((receipt == SnapshotReceipt.APPLIED || receipt == SnapshotReceipt.APPLIED_RESYNC) &&
                    appContext.packageName == BuildConfig.APPLICATION_ID
                ) {
                    val prefs = appContext.getSharedPreferences(ConfigManager.PREFS_NAME, Context.MODE_PRIVATE)
                    runCatching { DeviceProfileRepository(prefs).acceptSnapshot(snapshot) }
                }
                if (receipt == SnapshotReceipt.RESYNC || receipt == SnapshotReceipt.APPLIED_RESYNC) {
                    requestSnapshot(appContext)
                }
            }
        }, IntentFilter(HeadphoneIpcContract.ACTION_HEADPHONE_EVENT), Context.RECEIVER_EXPORTED)
        registered = true
        sendRequest(appContext, retry = true)
    }

    fun requestSnapshot(context: Context) {
        register(context)
        sendRequest(context.applicationContext ?: context, retry = true)
    }

    private fun sendRequest(context: Context, retry: Boolean) {
        val requestId = "snapshot-${UUID.randomUUID()}"
        val now = SystemClock.elapsedRealtime()
        val store = HeadphoneUiStore.store
        if (!store.requestResync(requestId, now + RESYNC_TIMEOUT_MILLIS, now)) return
        main.postDelayed({
            if (store.expireResync(requestId, SystemClock.elapsedRealtime()) && retry) {
                sendRequest(context, retry = false)
            }
        }, RESYNC_TIMEOUT_MILLIS)
        context.sendIdentitySharedBroadcast(
            HeadphoneIpcContract.commandIntent(
                IpcCommandPayload(HeadphoneIpcContract.TYPE_REQUEST_SNAPSHOT),
                requestId = requestId,
            ),
        )
    }

    private const val RESYNC_TIMEOUT_MILLIS = 4_000L
}
