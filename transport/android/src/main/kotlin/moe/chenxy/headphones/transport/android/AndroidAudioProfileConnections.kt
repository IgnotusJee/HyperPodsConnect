package moe.chenxy.headphones.transport.android

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import java.util.concurrent.ConcurrentHashMap

/** Keeps profile proxies for the lifetime of the Bluetooth process runtime. */
@SuppressLint("MissingPermission")
class AndroidAudioProfileConnections(context: Context) : BluetoothProfile.ServiceListener {
    private val profiles = ConcurrentHashMap<Int, BluetoothProfile>()

    init {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        for (profile in listOf(BluetoothProfile.LE_AUDIO, BluetoothProfile.A2DP, BluetoothProfile.HEADSET)) {
            runCatching { adapter?.getProfileProxy(context, this, profile) }
        }
    }

    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
        profiles[profile] = proxy
    }

    override fun onServiceDisconnected(profile: Int) {
        profiles.remove(profile)
    }

    fun isConnected(device: BluetoothDevice, profile: Int): Boolean =
        runCatching { profiles[profile]?.getConnectionState(device) }.getOrNull() == BluetoothProfile.STATE_CONNECTED
}
