package org.hyperpods.connect.runtime.bluetoothprocess.driver

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothLeAudio
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.ContextWrapper
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import moe.chenxy.headphones.core.device.DeviceId
import moe.chenxy.headphones.core.device.DeviceIdentity
import moe.chenxy.headphones.core.device.VendorId
import moe.chenxy.headphones.core.transport.TransportSpec
import moe.chenxy.headphones.core.transport.TransportState
import moe.chenxy.headphones.transport.android.AndroidBluetoothTransportFactory
import moe.chenxy.headphones.transport.android.AndroidGattClient
import moe.chenxy.headphones.transport.android.AndroidGattDeviceResolver
import moe.chenxy.headphones.transport.android.GattStartResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBluetoothGatt

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [GattDeviceRouteTest.LeAudioGroup::class, GattDeviceRouteTest.CountedGatt::class],
)
class GattDeviceRouteTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val adapter get() = app.getSystemService(BluetoothManager::class.java).adapter
    private val unrelated = TransportSpec.Gatt(
        serviceUuid = "0000180f-0000-1000-8000-00805f9b34fb",
        txCharacteristicUuid = "00002a19-0000-1000-8000-00805f9b34fb",
        rxCharacteristicUuid = "00002a19-0000-1000-8000-00805f9b34fb",
        cccdUuid = "00002902-0000-1000-8000-00805f9b34fb",
    )

    @Test
    fun `unrelated routes keep selected platform device for empty and reordered LE groups`() = runBlocking {
        val selected = adapter.getRemoteDevice("11:22:33:44:55:66")
        val member = adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF")
        val noScanner = object : ContextWrapper(app) {
            override fun getApplicationContext(): Application = error("unrelated route must not access BLE scanning")
        }
        val sony = SonyAutoPlayGattDeviceResolver(noScanner)
        for (group in listOf(emptyList(), listOf(member, selected), listOf(selected, member))) {
            assertNull(AndroidGattDeviceResolver.DIRECT.resolve(group, unrelated))
            assertNull(sony.resolve(group, unrelated))
        }
    }

    @Test
    fun `factory opens unrelated GATT on selected device across empty and reordered LE members`() = runBlocking {
        val selected = adapter.getRemoteDevice("11:22:33:44:55:66")
        val lead = adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF")
        val proxy = Shadow.newInstanceOf(BluetoothLeAudio::class.java)
        val group = Shadow.extract<LeAudioGroup>(proxy)
        val device = DeviceIdentity(DeviceId.fromAddress(selected.address), VendorId.SONY, selected.address)
        val openedAt = mutableListOf<String>()
        val resolvedGroups = mutableListOf<List<BluetoothDevice>>()
        val sonyResolver = SonyAutoPlayGattDeviceResolver(app)
        val resolver = AndroidGattDeviceResolver { members, spec ->
            resolvedGroups += members.toList()
            sonyResolver.resolve(members, spec)
        }
        shadowOf(selected).setGattConnectionInterceptor { handle ->
            openedAt += handle.device.address
            val gatt = shadowOf(handle)
            val characteristic = BluetoothGattCharacteristic(
                UUID.fromString(unrelated.rxCharacteristicUuid),
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ,
            )
            characteristic.addDescriptor(BluetoothGattDescriptor(
                UUID.fromString(unrelated.cccdUuid), BluetoothGattDescriptor.PERMISSION_WRITE,
            ))
            val service = BluetoothGattService(
                UUID.fromString(unrelated.serviceUuid), BluetoothGattService.SERVICE_TYPE_PRIMARY,
            )
            service.addCharacteristic(characteristic)
            gatt.addDiscoverableService(service)
            gatt.allowCharacteristicNotification(characteristic)
            gatt.gattCallback.onConnectionStateChange(handle, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        }
        for (members in listOf(emptyList(), listOf(lead, selected), listOf(selected, lead))) {
            group.members = members
            shadowOf(adapter).setProfileProxy(BluetoothProfile.LE_AUDIO, proxy)
            val factory = AndroidBluetoothTransportFactory(app, selected, resolver)
            val transport = factory.create(device, unrelated)
            try {
                transport.open()
                assertEquals(TransportState.Open, transport.state.value)
            } finally {
                transport.close()
            }
        }
        assertEquals(List(3) { selected.address }, openedAt)
        assertEquals(listOf(listOf(selected), listOf(lead, selected), listOf(selected, lead)), resolvedGroups)
        assertTrue(shadowOf(lead).bluetoothGatts.isEmpty())
    }

    @Test
    fun `close retires AndroidGattClient while platform handle is still in flight`() {
        val device = adapter.getRemoteDevice("11:22:33:44:55:66")
        val started = CountDownLatch(1)
        val allowReturn = CountDownLatch(1)
        val deviceShadow = shadowOf(device)
        deviceShadow.setGattConnectionInterceptor {
            started.countDown()
            check(allowReturn.await(5, TimeUnit.SECONDS))
        }
        val old = AndroidGattClient(app, device)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val opening = executor.submit<GattStartResult> { old.connect(1) }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val oldGatt = Shadow.extract<CountedGatt>(deviceShadow.bluetoothGatts.single())
            old.close()
            assertEquals(0, oldGatt.closeCount)
            deviceShadow.setGattConnectionInterceptor {}
            val replacement = AndroidGattClient(app, device)
            try {
                assertEquals(GattStartResult.Started, replacement.connect(2))
                val replacementGatt = Shadow.extract<CountedGatt>(deviceShadow.bluetoothGatts.last())
                allowReturn.countDown()
                assertTrue(opening.get(5, TimeUnit.SECONDS) is GattStartResult.Rejected)
                old.close()
                assertEquals(1, oldGatt.closeCount)
                assertTrue(oldGatt.isClosed)
                assertThrows(IllegalStateException::class.java) { old.hasService(unrelated.serviceUuid) }
                assertFalse(replacementGatt.isClosed)
                assertFalse(replacement.hasService(unrelated.serviceUuid))
            } finally {
                replacement.close()
            }
        } finally {
            allowReturn.countDown()
            executor.shutdownNow()
        }
    }

    @Implements(BluetoothLeAudio::class)
    class LeAudioGroup {
        var members: List<BluetoothDevice> = emptyList()

        @Implementation
        protected fun getGroupId(@Suppress("UNUSED_PARAMETER") device: BluetoothDevice): Int = 1

        @Implementation
        protected fun getConnectedGroupLeadDevice(@Suppress("UNUSED_PARAMETER") groupId: Int): BluetoothDevice? =
            members.firstOrNull()

        @Implementation
        protected fun getConnectedDevices(): List<BluetoothDevice> = members
    }

    @Implements(BluetoothGatt::class)
    class CountedGatt : ShadowBluetoothGatt() {
        var closeCount = 0
            private set

        @Implementation
        override fun close() {
            closeCount++
            super.close()
        }
    }
}
