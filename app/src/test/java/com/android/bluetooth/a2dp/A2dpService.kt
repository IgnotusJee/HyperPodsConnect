package com.android.bluetooth.a2dp

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.ContextWrapper

@Suppress("UNUSED_PARAMETER")
class A2dpService(context: Context) : ContextWrapper(context) {
    fun handleConnectionStateChanged(device: BluetoothDevice, previousState: Int, currentState: Int) = Unit
}
