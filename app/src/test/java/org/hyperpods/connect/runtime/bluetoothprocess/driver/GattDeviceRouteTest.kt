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
import android.content.Context
import android.content.ContextWrapper
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import moe.chenxy.headphones.core.device.DetectionConfidence
import moe.chenxy.headphones.core.device.DeviceCandidate
import moe.chenxy.headphones.core.device.DeviceId
import moe.chenxy.headphones.core.device.DeviceIdentity
import moe.chenxy.headphones.core.device.TransportKind
import moe.chenxy.headphones.core.device.VendorId
import moe.chenxy.headphones.core.driver.DriverSessionContext
import moe.chenxy.headphones.core.driver.HeadphoneDriverProvider
import moe.chenxy.headphones.core.driver.HeadphoneSession
import moe.chenxy.headphones.core.feature.DeviceProfile
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.feature.HeadphoneState
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.core.operation.OperationEvent
import moe.chenxy.headphones.core.operation.OperationResult
import moe.chenxy.headphones.core.operation.RequestId
import moe.chenxy.headphones.core.session.DisconnectCause
import moe.chenxy.headphones.core.session.SessionState
import moe.chenxy.headphones.core.transport.ByteTransport
import moe.chenxy.headphones.core.transport.TransportFactory
import moe.chenxy.headphones.core.transport.TransportSpec
import moe.chenxy.headphones.core.transport.TransportState
import moe.chenxy.headphones.engine.ConnectionRequest
import moe.chenxy.headphones.engine.DriverRegistry
import moe.chenxy.headphones.engine.HeadphoneSessionManager
import moe.chenxy.headphones.engine.HeadphoneSnapshot
import moe.chenxy.headphones.protocol.oppo.compatibility.OppoLowLatencyStrategy
import moe.chenxy.headphones.protocol.oppo.feature.OppoAncEncoding
import moe.chenxy.headphones.protocol.sony.session.SonyDriverProvider
import moe.chenxy.headphones.transport.android.AndroidBluetoothTransportFactory
import moe.chenxy.headphones.transport.android.AndroidGattClient
import moe.chenxy.headphones.transport.android.AndroidGattDeviceResolver
import moe.chenxy.headphones.transport.android.GattStartResult
import org.hyperpods.connect.config.ConfigManager
import org.hyperpods.connect.integration.HeadphonePresentationController
import org.hyperpods.connect.integration.HeadphonePresentationEffects
import org.hyperpods.connect.pods.PendingHeadphoneSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
    fun `only the Sony driver receives its AutoPlay resolver`() {
        assertTrue(DefaultDriverCatalog.gattDeviceResolver(app, SonyDriverProvider.VENDOR_ID) is SonyAutoPlayGattDeviceResolver)
        for (vendor in listOf(VendorId("oppo"), VendorId("acme"))) {
            assertSame(AndroidGattDeviceResolver.DIRECT, DefaultDriverCatalog.gattDeviceResolver(app, vendor))
        }
    }

    @Test
    fun `bonded Sony name hint qualifies for GATT validation only if the route is available`() {
        val sony = SonyDriverProvider()
        val registry = DriverRegistry(listOf(sony))
        val candidate = DeviceCandidate(
            identity = DeviceIdentity(DeviceId("test"), vendorId = null, primaryAddress = "11:22:33:44:55:66"),
            displayName = "WH-1000XM4",
            bonded = true,
            availableTransports = setOf(TransportKind.CLASSIC_SPP, TransportKind.BLE_GATT),
        )
        val match = checkNotNull(registry.resolve(candidate))
        assertEquals(DetectionConfidence.HINT, match.evidence.confidence)
        assertEquals(listOf(TransportKind.BLE_GATT), match.evidence.preferredTransports)
        assertTrue(DriverRegistry.canConnectFromProfile(match, candidate))
        assertFalse(DriverRegistry.canAutoConnect(match))
        for (unavailable in listOf(
            candidate.copy(bonded = false),
            candidate.copy(availableTransports = setOf(TransportKind.CLASSIC_SPP)),
        )) {
            val hint = checkNotNull(registry.resolve(unavailable))
            assertFalse(DriverRegistry.canConnectFromProfile(hint, unavailable))
            assertFalse(DriverRegistry.hasValidationRoute(hint, unavailable))
        }
    }

    @Test
    fun `rejected A2DP request preserves admitted Sony profile selection and presentation`() = runBlocking {
        val device = adapter.getRemoteDevice("11:22:33:44:55:66")
        val id = DeviceId.fromAddress(device.address)
        val candidate = DeviceCandidate(
            identity = DeviceIdentity(id, vendorId = null, primaryAddress = device.address),
            displayName = "WH-1000XM4",
            bonded = true,
            availableTransports = setOf(TransportKind.CLASSIC_SPP, TransportKind.BLE_GATT),
        )
        val sony = SonyDriverProvider()
        val openGate = CompletableDeferred<Unit>()
        var inspections = 0
        val provider = object : HeadphoneDriverProvider by sony {
            override fun inspect(candidate: DeviceCandidate) = sony.inspect(candidate).also { inspections++ }

            override suspend fun createSession(context: DriverSessionContext) = object : HeadphoneSession {
                override val connection = MutableStateFlow<SessionState>(SessionState.Idle(id, 1))
                override val profile = MutableStateFlow<DeviceProfile?>(null)
                override val state = MutableStateFlow(HeadphoneState())
                override val operations = emptyFlow<OperationEvent>()

                override suspend fun connect() {
                    openGate.await()
                    connection.value = SessionState.Ready(id, 1, TransportKind.BLE_GATT)
                }

                override suspend fun refresh(featureIds: Set<FeatureId>) = Unit
                override suspend fun execute(command: FeatureCommand, requestId: RequestId?): OperationResult =
                    error("unexpected command")
                override suspend fun disconnect(cause: DisconnectCause) = Unit
            }
        }
        val factory = object : TransportFactory {
            override suspend fun create(device: DeviceIdentity, spec: TransportSpec): ByteTransport =
                error("unexpected transport")
        }
        val manager = HeadphoneSessionManager(DriverRegistry(listOf(provider)), this)
        val pending = PendingHeadphoneSelection()
        val readyEdges = mutableListOf<Pair<Long, Boolean>>()
        val presentation = HeadphonePresentationController(object : HeadphonePresentationEffects {
            override fun onNotificationInvalidated(connection: SessionState) = Unit
            override fun onBatteryChanged(snapshot: HeadphoneSnapshot, allowConnectedPresentation: Boolean) = Unit
            override fun onWearingChanged(previous: HeadphoneState, snapshot: HeadphoneSnapshot) = Unit
            override fun onReady(snapshot: HeadphoneSnapshot, enteringReady: Boolean) {
                readyEdges += snapshot.generationId to enteringReady
            }
        }, nowMs = { 1_000L })

        try {
            val profileRequest = async(start = CoroutineStart.UNDISPATCHED) {
                pending.connect(device, 42) { onAdmission ->
                    manager.connect(candidate, ConnectionRequest.PROFILE_CONNECTED) { factory.also { onAdmission() } }
                }
            }
            val reserved = checkNotNull(manager.snapshot.value)
            assertTrue(reserved.connection is SessionState.Detecting)
            val a2dpDevice = adapter.getRemoteDevice(device.address)
            assertNull(pending.connect(a2dpDevice, null) { onAdmission ->
                manager.connect(candidate, ConnectionRequest.AUTOMATIC) { factory.also { onAdmission() } }
            })
            assertSame(reserved, manager.snapshot.value)
            assertEquals(2, inspections)

            openGate.complete(Unit)
            assertEquals(reserved.generationId, profileRequest.await())
            val ready = checkNotNull(manager.snapshot.value)
            assertEquals(reserved.generationId, ready.generationId)
            val selection = checkNotNull(pending.take(ready.deviceId))
            assertSame(device, selection.device)
            assertEquals(42, selection.profileGroupId)
            presentation.onSnapshot(ready, selection.profileGroupId, selection.device.address)
            assertEquals(listOf(reserved.generationId to true), readyEdges)
        } finally {
            openGate.complete(Unit)
            manager.close()
        }
    }

    @Test
    fun `OPPO overrides use remote preferences and preserve legacy local latency settings`() {
        val key = "game_mode_implementation"
        val local = app.getSharedPreferences("module-store", Context.MODE_PRIVATE)
        val remote = app.getSharedPreferences("remote-store", Context.MODE_PRIVATE)
        local.edit().putString(key, "compatible").apply()
        remote.edit().putInt(
            ConfigManager.PREF_KEY_ANC_IMPLEMENTATION_CAPABILITY_OVERRIDE,
            ConfigManager.CAPABILITY_OVERRIDE_FORCE_ENABLED,
        ).apply()

        assertEquals(OppoLowLatencyStrategy.MAIN_SWITCH, DefaultDriverCatalog.oppoOverrides(remote).lowLatencyStrategy)
        DefaultDriverCatalog.migrateLegacyOverrides(local) { remote }
        val overrides = DefaultDriverCatalog.oppoOverrides(remote)
        assertEquals(OppoLowLatencyStrategy.MAIN_AND_LOW_LATENCY_SWITCH, overrides.lowLatencyStrategy)
        assertEquals(OppoAncEncoding.COMPATIBLE, overrides.ancEncoding)

        remote.edit().putString(key, "standard").apply()
        remote.edit().putInt(
            ConfigManager.PREF_KEY_ANC_IMPLEMENTATION_CAPABILITY_OVERRIDE,
            ConfigManager.CAPABILITY_OVERRIDE_FORCE_DISABLED,
        ).apply()
        DefaultDriverCatalog.migrateLegacyOverrides(local) { remote }
        val standard = DefaultDriverCatalog.oppoOverrides(remote)
        assertEquals(OppoLowLatencyStrategy.MAIN_SWITCH, standard.lowLatencyStrategy)
        assertEquals(OppoAncEncoding.STANDARD, standard.ancEncoding)
    }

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
        val device = DeviceIdentity(DeviceId.fromAddress(selected.address), SonyDriverProvider.VENDOR_ID, selected.address)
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
