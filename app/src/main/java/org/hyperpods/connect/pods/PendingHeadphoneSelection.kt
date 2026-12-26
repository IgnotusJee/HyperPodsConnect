package org.hyperpods.connect.pods

import android.bluetooth.BluetoothDevice
import moe.chenxy.headphones.core.device.DeviceId

/** Main-thread handoff from session admission to the first presentation snapshot. */
internal class PendingHeadphoneSelection {
    data class Selection(val device: BluetoothDevice, val profileGroupId: Int?) {
        val id = DeviceId.fromAddress(device.address)
    }

    private var pending: Selection? = null

    suspend fun connect(
        device: BluetoothDevice,
        profileGroupId: Int?,
        connect: suspend (onAdmission: () -> Unit) -> Long?,
    ): Long? = connect { pending = Selection(device, profileGroupId) }

    fun matches(id: DeviceId): Boolean = pending?.id == id

    fun take(id: DeviceId): Selection? = pending?.takeIf { it.id == id }?.also { pending = null }
}
