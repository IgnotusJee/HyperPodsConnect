package org.hyperpods.connect.ipc

import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.hyperpods.connect.ipc.ModuleConfigContract
import org.hyperpods.connect.ipc.NotificationActionContract
import org.hyperpods.connect.ipc.RfcommDiagnosticsContract

object IpcSenderPolicy {
    val moduleOnly: Set<String> = setOf(HeadphoneIpcContract.MODULE_PACKAGE)
    val bluetoothOnly: Set<String> = setOf(HeadphoneIpcContract.BLUETOOTH_HOST_PACKAGE)
    val commandSenders: Set<String> = HeadphoneIpcContract.trustedClientPackages
    val xiaomiBluetoothOnly: Set<String> = setOf(HeadphoneIpcContract.XIAOMI_BLUETOOTH_PACKAGE)

    fun isAllowed(senderPackage: String?, allowedPackages: Set<String>): Boolean =
        senderPackage != null && senderPackage in allowedPackages

    fun allowedControlSenders(action: String?): Set<String> = when (action) {
        ModuleConfigContract.ACTION_CONFIG_CHANGED, in RfcommDiagnosticsContract.controlActions -> moduleOnly
        NotificationActionContract.ACTION_CYCLE_ANC -> xiaomiBluetoothOnly
        else -> emptySet()
    }
}

fun BroadcastReceiver.isSentFrom(allowedPackages: Set<String>): Boolean {
    val senderPackage = getSentFromPackage()
    val allowed = IpcSenderPolicy.isAllowed(senderPackage, allowedPackages)
    if (!allowed) {
        Log.w(
            "HyperPodsConnect-IpcSecurity",
            "Rejected broadcast sender=${senderPackage ?: "<unknown>"}",
        )
    }
    return allowed
}

fun Context.sendIdentitySharedBroadcast(intent: Intent) {
    val options = BroadcastOptions.makeBasic()
        .setShareIdentityEnabled(true)
        .toBundle()
    sendBroadcast(intent, null, options)
}
