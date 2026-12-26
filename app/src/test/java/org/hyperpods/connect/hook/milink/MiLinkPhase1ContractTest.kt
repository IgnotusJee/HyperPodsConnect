package org.hyperpods.connect.hook.milink

import android.bluetooth.BluetoothDevice
import org.hyperpods.connect.ipc.BatteryPayload
import org.hyperpods.connect.ui.state.HeadphoneUiState
import org.hyperpods.connect.ui.state.UiConnectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MiLinkPhase1ContractTest {
    @Test
    fun `spatial getter and OS3 and OS4 setters have exact independent contracts`() {
        val getter = MiLinkSpatialAudioHook.getter
        val (os4, os3) = MiLinkSpatialAudioHook.setters
        assertNotNull(getter.resolveIn(Os4::class.java))
        assertNotNull(os4.resolveIn(Os4::class.java))
        assertNull(os3.resolveIn(Os4::class.java))
        assertNotNull(getter.resolveIn(Os3::class.java))
        assertNotNull(os3.resolveIn(Os3::class.java))
        assertNull(os4.resolveIn(Os3::class.java))
        assertNull(getter.resolveIn(WrongReturnTypes::class.java))
        assertNull(os4.resolveIn(WrongReturnTypes::class.java))
        assertNull(os3.resolveIn(WrongReturnTypes::class.java))

        val getterOnly = GetterOnly()
        val method = getter.resolveIn(getterOnly.javaClass)!!
        assertEquals(1, method.invoke(getterOnly, null))
        assertFalse(MiLinkSpatialAudioHook.setters.any { it.resolveIn(getterOnly.javaClass) != null })
    }

    @Test
    fun `37 percent battery returns operation success and signals property four only for exact owner`() {
        val state = HeadphoneUiState(
            hostInstanceId = "host", deviceId = "device", generationId = 1, vendorId = "SONY",
            ownershipVerified = true,
            address = "AA:BB:CC:DD:EE:FF", connection = UiConnectionState.CONNECTED,
            batteries = mapOf("SINGLE" to BatteryPayload("SINGLE", 37, false)),
        )
        val properties = mutableListOf<Int>()
        assertEquals(100, headsetBatteryOperationStatus(state, state.address, properties::add))
        assertNull(headsetBatteryOperationStatus(state, "AA:BB:CC:DD:EE:00", properties::add))
        assertNull(headsetBatteryOperationStatus(state.copy(batteries = emptyMap()), state.address, properties::add))
        assertNull(headsetBatteryOperationStatus(
            state.copy(connection = UiConnectionState.DISCONNECTED), state.address, properties::add,
        ))
        assertEquals(listOf(4), properties)
    }

    @Test
    fun `both ROM constructor layouts preserve native fields`() {
        val normal = RomHeadsetInfo("address", "name", "rom", listOf(-1), 0, 41, 1, 1, 9, -1)
        val withRing = RomHeadsetInfo("address", "name", "rom", listOf(-1), 0, 41, 1, 1, 9, -1, 77)
        listOf(normal, withRing).forEach { info ->
            projectMiLinkHeadsetInfo(info, "owned", listOf(37), 2, 6, 0, 1)
            assertEquals("address", info.address)
            assertEquals("name", info.name)
            assertEquals(41, info.volume)
            assertEquals(9, info.wiredState)
            assertEquals("owned", info.deviceId)
            assertEquals(listOf(37), info.powers)
            assertEquals(1, info.audioEffectState)
        }
        assertEquals(77, withRing.findRingState)
    }

    @Suppress("UNUSED_PARAMETER")
    private class Os4 {
        fun getAudioSpatialEffectState(device: BluetoothDevice?): Int = 0
        fun setAudioEffectState(device: BluetoothDevice?, productId: String, state: Int) = Unit
    }

    @Suppress("UNUSED_PARAMETER")
    private class Os3 {
        fun getAudioSpatialEffectState(device: BluetoothDevice?): Int = 0
        fun setAudioEffectState(mac: String, state: Int) = Unit
    }

    @Suppress("UNUSED_PARAMETER")
    private class WrongReturnTypes {
        fun getAudioSpatialEffectState(device: BluetoothDevice?): Long = 0
        fun setAudioEffectState(device: BluetoothDevice?, productId: String, state: Int): Int = 0
        fun setAudioEffectState(mac: String, state: Int): Boolean = false
    }

    @Suppress("UNUSED_PARAMETER")
    private class GetterOnly {
        fun getAudioSpatialEffectState(device: BluetoothDevice?): Int = 1
    }

    private class RomHeadsetInfo @JvmOverloads constructor(
        val address: String,
        val name: String,
        var deviceId: String,
        var powers: List<Int>,
        var mode: Int,
        val volume: Int,
        var type: Int,
        var switchState: Int,
        val wiredState: Int,
        var audioEffectState: Int,
        val findRingState: Int = -1,
    )
}
