package org.hyperpods.connect.hook

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.os.Bundle
import com.xzakota.hyper.notification.focus.FocusNotification
import org.hyperpods.connect.utils.FocusIslandUtil
import org.hyperpods.connect.utils.PodImageLoader
import org.hyperpods.connect.utils.SystemApisUtils
import org.hyperpods.connect.utils.SystemApisUtils.cancelAsUser
import org.hyperpods.connect.utils.SystemApisUtils.notifyAsUser
import org.hyperpods.connect.config.ConfigManager
import org.hyperpods.connect.integration.HeadphoneBatteryPresentation
import org.hyperpods.connect.ipc.NotificationActionContract
import org.hyperpods.connect.ipc.HeadphoneCommandTarget
import org.hyperpods.connect.R
import org.hyperpods.connect.integration.NotificationBatteryComponent
import org.hyperpods.connect.integration.toNotificationProjection
import org.hyperpods.connect.ipc.IpcSenderPolicy
import org.hyperpods.connect.ipc.isSentFrom
import org.hyperpods.connect.ipc.sendIdentitySharedBroadcast

@SuppressLint("MissingPermission")
object MiBluetoothToastHook : HookContext() {

    override fun onHook() {
        var ancTapRegistered = false
        fun deleteIntent(context: Context, bluetoothDevice: BluetoothDevice): PendingIntent? {
            val intent = Intent("com.android.bluetooth.headset.notification.cancle")
            intent.putExtra("android.bluetooth.device.extra.DEVICE", bluetoothDevice)
            return PendingIntent.getBroadcast(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        @SuppressLint("WrongConstant")
        fun createPodsNotification(bluetoothDevice: BluetoothDevice?, context: Context, batteryParams: HeadphoneBatteryPresentation, target: HeadphoneCommandTarget) {
            val miheadset_notification_Disconnect = context.resources.getIdentifier("miheadset_notification_Disconnect", "string", "com.xiaomi.bluetooth")
            val system_notification_accent_color = context.resources.getIdentifier("system_notification_accent_color", "color", "android")
            if (bluetoothDevice == null) {
                Log.e("HyperPodsConnect", "createPodsNotification: btDevice null")
                return
            }
            try {
                val address: String = bluetoothDevice.address
                var alias: String? = bluetoothDevice.alias
                if (alias?.isEmpty() == true) {
                    alias = bluetoothDevice.name
                }
                val moduleContext = context.createPackageContext(
                    "org.hyperpods.connect", Context.CONTEXT_IGNORE_SECURITY
                )
                val projection = batteryParams.toNotificationProjection(alias ?: "Headphones")
                if (projection.slots.isEmpty()) return
                val notificationTitle = projection.title
                val contentText = projection.slots.joinToString("  ") { slot ->
                    val label = when (slot.component) {
                        NotificationBatteryComponent.SINGLE -> R.string.notification_battery_single
                        NotificationBatteryComponent.LEFT -> R.string.notification_battery_left
                        NotificationBatteryComponent.RIGHT -> R.string.notification_battery_right
                        NotificationBatteryComponent.CASE -> R.string.notification_battery_case
                    }
                    moduleContext.getString(label, slot.level) + if (slot.charging) " ⚡" else ""
                }
                val notificationManager = context.getSystemService("notification") as NotificationManager
                notificationManager.createNotificationChannel(
                    NotificationChannel(
                        "BTHeadset$address",
                        notificationTitle,
                        NotificationManager.IMPORTANCE_DEFAULT
                    ).apply {
                        setSound(null, null)
                        setAllowBubbles(true)
                    }
                )
                val bundle = Bundle()
                bundle.putParcelable("Device", bluetoothDevice)
                val intent = Intent("com.android.bluetooth.headset.notification")
                intent.putExtra("btData", bundle)
                intent.putExtra("disconnect", "1")
                intent.setIdentifier("BTHeadset$address")
                val disconnectAction = Notification.Action(
                    285737079,
                    context.resources.getString(miheadset_notification_Disconnect),
                    PendingIntent.getBroadcast(context, 0, intent, 201326592)
                )
                // 循环切换降噪模式，指定 package 确保广播路由到 com.android.bluetooth 进程
                val ancCycleIntent = NotificationActionContract.notificationTapIntent(target)
                val headsetBitmap = PodImageLoader.loadNotificationBitmap(context, prefs, address)
                    ?: BitmapFactory.decodeResource(moduleContext.resources, R.drawable.img_box)
                if (headsetBitmap == null) {
                    Log.e("HyperPodsConnect", "createPodsNotification: headset bitmap null")
                    return
                }
                val headsetIcon = Icon.createWithBitmap(headsetBitmap)
                val pendingIntent = PendingIntent.getActivity(
                    context,
                    0,
                    Intent("org.hyperpods.connect.action.show_pods_ui").apply {
                        setClassName("org.hyperpods.connect", "org.hyperpods.connect.PopupActivity")
                        putExtra("android.bluetooth.device.extra.DEVICE", bluetoothDevice)
                        putExtra("bluetoothaddress", bluetoothDevice.address)
                        putExtra("device_name", notificationTitle)
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                val focusExtras = FocusNotification.buildV3 {
                    val logo = createPicture("key_headset", headsetIcon)
                    enableFloat = true
                    ticker = notificationTitle
                    updatable = true
//                    tickerPic = logo

                    iconTextInfo {
                        animIconInfo{
                            type = 0
                            src = logo
                        }
                        title = notificationTitle
                        content = contentText
                    }

                    island {
                        islandProperty = 1
                        bigIslandArea {
                            imageTextInfoLeft {
                                type = 1
                                picInfo {
                                    type = 1
                                    pic = logo
                                }
                            }
                            imageTextInfoRight {
                                type = 2
                                textInfo {
                                    title = notificationTitle
                                    content = contentText
                                }
                            }
                        }
                    }


                    textButton {
                        if (projection.canCycleNoiseControl) {
                            addActionInfo {
                                val ancLabel = moduleContext.getString(R.string.cycle_anc)
                                val ancAction = Notification.Action.Builder(
                                    Icon.createWithResource(context, android.R.drawable.ic_lock_silent_mode),
                                    ancLabel,
                                    PendingIntent.getBroadcast(context, 1, ancCycleIntent, PendingIntent.FLAG_IMMUTABLE)
                                ).build()
                                action = createAction("key_anc_cycle", ancAction)
                                actionTitle = ancLabel
                            }
                        }
                        addActionInfo {
                            val disconnectLabel = moduleContext.getString(R.string.notification_btn_disconnect)
                            val disconnectIntent = Intent("com.android.bluetooth.headset.notification").apply {
                                putExtra("btData", bundle)
                                putExtra("disconnect", "1")
                                setIdentifier("BTHeadset$address")
                            }
                            val disconnectAction = Notification.Action.Builder(
                                Icon.createWithResource(context, android.R.drawable.ic_delete),
                                disconnectLabel,
                                PendingIntent.getBroadcast(context, 2, disconnectIntent, 201326592)
                            ).build()
                            action = createAction("key_disconnect", disconnectAction)
                            actionTitle = disconnectLabel
                        }
                    }
                }
                // AOD uses the same topology-aware battery projection as the notification.
                try {
                    val json = org.json.JSONObject(focusExtras.getString("miui.focus.param") ?: "{}")
                    val pv2 = json.optJSONObject("param_v2") ?: org.json.JSONObject()
                    pv2.put("aodTitle", projection.aodTitle)
                    pv2.put("aodPic", "key_headset")
                    json.put("param_v2", pv2)
                    focusExtras.putString("miui.focus.param", json.toString())
                } catch (_: Exception) {}
                notificationManager.notifyAsUser(
                    "BTHeadset$address",
                    10003,
                    Notification.Builder(context, "BTHeadset$address")
                        .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                        .setWhen(0L)
                        .setTicker(notificationTitle)
                        .setDefaults(-1)
                        .setContentTitle(notificationTitle)
                        .setContentText(contentText)
                        .setContentIntent(pendingIntent)
                        .setDeleteIntent(deleteIntent(context, bluetoothDevice))
                        .setColor(context.getColor(system_notification_accent_color))
                        .addAction(disconnectAction)
                        .addExtras(focusExtras)
                        .setVisibility(Notification.VISIBILITY_PUBLIC)
                        .build(),
                    SystemApisUtils.getUserAllUserHandle()
                )
            } catch (e: Exception) {
                Log.e("HyperPodsConnect", "Failed to create Pod Notification", e)
            }
        }

        fun cancelNotification(bluetoothDevice: BluetoothDevice, context: Context) {
            try {
                val address = bluetoothDevice.address
                if (address.isNotEmpty()) {
                    val notificationManager = context.getSystemService("notification") as NotificationManager
                    notificationManager.cancelAsUser("BTHeadset$address", 10003, SystemApisUtils.getUserAllUserHandle())
                }
            } catch (e: Exception) {
                Log.e("HyperPodsConnect", "Failed to cancel Pod Notification!", e)
            }
        }


        hookConstructorAfter(findConstructorByParamCount("com.android.bluetooth.ble.app.MiuiBluetoothNotification", 2)) {
            val context = getObjectField(instance, "mContext") as Context
            synchronized(this@MiBluetoothToastHook) {
                if (!ancTapRegistered) {
                    registerNotificationAncTapReceiver(context.applicationContext ?: context)
                    ancTapRegistered = true
                }
            }

                    val broadcastReceiver = object : BroadcastReceiver() {
                        override fun onReceive(p0: Context?, p1: Intent?) {
                            if (!isSentFrom(IpcSenderPolicy.bluetoothOnly)) return
                            if (p1?.action == "org.hyperpods.connect.action.sendstrongtoast") {
                                if (ConfigManager.islandMode() != ConfigManager.ISLAND_MODE_MODULE) {
                                    Log.d("HyperPodsConnect", "skip module island mode=${ConfigManager.islandMode()}")
                                    return
                                }
                                val batteryParams = p1.getParcelableExtra(
                                    "batteryParams",
                                    HeadphoneBatteryPresentation::class.java,
                                ) ?: return
                                // Use Focus Island (HyperOS 3+) for battery display
                                val address = p1.getStringExtra("address").orEmpty()
                                FocusIslandUtil.showBatteryIsland(context, prefs, batteryParams, address)
                            } else if (p1?.action == "org.hyperpods.connect.action.updatepodsnotification") {
                                val batteryParams = p1.getParcelableExtra(
                                    "batteryParams",
                                    HeadphoneBatteryPresentation::class.java,
                                ) ?: return
                                val device = p1.getParcelableExtra("device", BluetoothDevice::class.java)
                                val target = HeadphoneCommandTarget.readFrom(p1)?.takeIf { it.isValid } ?: return
                                createPodsNotification(device, context, batteryParams, target)
                            } else if (p1?.action == "org.hyperpods.connect.action.cancelpodsnotification") {
                                val device = p1.getParcelableExtra("device", BluetoothDevice::class.java) as BluetoothDevice
                                FocusIslandUtil.cancelBatteryIsland(context)
                                cancelNotification(device, context)
                            }
                        }
                    }

                    val intentFilter = IntentFilter("org.hyperpods.connect.action.sendstrongtoast")
                    intentFilter.addAction("org.hyperpods.connect.action.updatepodsnotification")
                    intentFilter.addAction("org.hyperpods.connect.action.cancelpodsnotification")
                    context.registerReceiver(broadcastReceiver, intentFilter,
                        Context.RECEIVER_EXPORTED)
        }
    }

}

internal fun registerNotificationAncTapReceiver(context: Context) {
    context.registerReceiver(object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            NotificationActionContract.forwardTap(intent)?.let(context::sendIdentitySharedBroadcast)
        }
    }, IntentFilter(NotificationActionContract.ACTION_NOTIFICATION_TAP), Context.RECEIVER_NOT_EXPORTED)
}
