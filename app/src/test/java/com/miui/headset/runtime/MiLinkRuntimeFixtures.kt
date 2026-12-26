@file:Suppress("UNUSED_PARAMETER")

package com.miui.headset.runtime

import android.bluetooth.BluetoothDevice

class ProfileContext {
    fun getDeviceId(device: BluetoothDevice) = ""
    fun switchToHeadsetActivity(device: BluetoothDevice) = Unit
    fun getAudioSpatialEffectState(device: BluetoothDevice) = 0
    fun setAudioEffectState(device: BluetoothDevice, productId: String, state: Int) = Unit
}

class AncBatteryController {
    fun getHeadsetPropertyBlock(device: BluetoothDevice) = 0
}
