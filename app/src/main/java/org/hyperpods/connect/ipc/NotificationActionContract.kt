package org.hyperpods.connect.ipc

import android.content.Intent

object NotificationActionContract {
    const val ACTION_CYCLE_ANC = "org.hyperpods.connect.action.notification_cycle_anc"
    internal const val ACTION_NOTIFICATION_TAP = "org.hyperpods.connect.action.notification_anc_tap"

    internal fun cycleTarget(intent: Intent, current: HeadphoneCommandTarget?): HeadphoneCommandTarget? {
        if (intent.action != ACTION_CYCLE_ANC || intent.`package` != HeadphoneIpcContract.BLUETOOTH_HOST_PACKAGE) return null
        return HeadphoneCommandTarget.readFrom(intent)?.takeIf {
            it.isValid && it == current && intent.identifier == it.intentIdentifier()
        }
    }

    internal fun cycleAncIntent(target: HeadphoneCommandTarget): Intent {
        require(target.isValid)
        return Intent(ACTION_CYCLE_ANC).apply {
            setPackage(HeadphoneIpcContract.BLUETOOTH_HOST_PACKAGE)
            identifier = target.intentIdentifier()
            target.writeTo(this)
        }
    }

    internal fun notificationTapIntent(target: HeadphoneCommandTarget): Intent =
        cycleAncIntent(target).setAction(ACTION_NOTIFICATION_TAP)
            .setPackage(HeadphoneIpcContract.XIAOMI_BLUETOOTH_PACKAGE)

    internal fun forwardTap(intent: Intent): Intent? {
        if (intent.action != ACTION_NOTIFICATION_TAP ||
            intent.`package` != HeadphoneIpcContract.XIAOMI_BLUETOOTH_PACKAGE
        ) return null
        val target = HeadphoneCommandTarget.readFrom(intent)?.takeIf {
            it.isValid && it.intentIdentifier() == intent.identifier
        } ?: return null
        return cycleAncIntent(target)
    }
}
