@file:Suppress("UNUSED_PARAMETER")

package com.android.bluetooth.ble.app

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message

class MiuiBluetoothNotification {
    @JvmField var mAddress: String? = null
    @JvmField val mHandler = d()

    fun handleShowConnectedToast(flag: Int, left: Int, right: Int, wear: Int, device: BluetoothDevice, type: String) = Unit
    fun invokeStatusBar(context: Context, action: String, bundle: Bundle) = Unit

    class a
    class c(flag: Int, left: Int, right: Int, wear: Int, device: BluetoothDevice, type: String)
    class d : Handler(Looper.getMainLooper()) {
        override fun handleMessage(message: Message) = Unit
    }
}

object MiuiBluetoothNotificationApi {
    var addConnectManagerCalls = 0
    val queuedToasts = mutableListOf<Pair<String, Int>>()
    var onEnqueue: ((MiuiBluetoothNotification.c) -> Unit)? = null

    @JvmStatic
    fun addConnectManager(device: BluetoothDevice, flag: Int, value: Int): Boolean {
        addConnectManagerCalls++
        return true
    }

    @JvmStatic
    fun showNewConnectedToast(flag: Int, left: Int, right: Int, wear: Int, device: BluetoothDevice, type: String) {
        queuedToasts += device.address to left
        onEnqueue?.invoke(MiuiBluetoothNotification.c(flag, left, right, wear, device, type))
    }
}

interface IMiuiHeadsetService {
    class Stub {
        class Proxy {
            fun getDeviceInfo(address: String) = ""
            fun isSupportAudioSwitch(address: String) = ""
        }
    }
}
