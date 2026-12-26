package org.hyperpods.connect.ipc

import android.content.Context
import android.content.Intent

object ModuleConfigContract {
    const val ACTION_CONFIG_CHANGED = "org.hyperpods.connect.action.config_changed"

    fun invalidate(context: Context, targetPackage: String) {
        context.sendIdentitySharedBroadcast(Intent(ACTION_CONFIG_CHANGED).setPackage(targetPackage)
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND))
    }
}
