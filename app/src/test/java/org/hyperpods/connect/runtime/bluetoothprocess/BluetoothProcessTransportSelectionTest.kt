package org.hyperpods.connect.runtime.bluetoothprocess

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.os.ParcelUuid
import moe.chenxy.headphones.core.device.DetectionConfidence
import moe.chenxy.headphones.core.device.DeviceCandidate
import moe.chenxy.headphones.core.device.TransportKind
import moe.chenxy.headphones.core.device.VendorId
import moe.chenxy.headphones.core.transport.TransportSpec
import moe.chenxy.headphones.engine.ConnectionRequest
import moe.chenxy.headphones.engine.DriverRegistry
import moe.chenxy.headphones.protocol.oppo.session.OppoDriverProvider
import moe.chenxy.headphones.protocol.oppo.session.OppoSession
import moe.chenxy.headphones.protocol.sony.profile.SonyProfile
import moe.chenxy.headphones.protocol.sony.session.DetectionBasis
import moe.chenxy.headphones.protocol.sony.session.SonyDriverProvider
import moe.chenxy.headphones.protocol.sony.session.SonySession
import moe.chenxy.headphones.transport.android.AndroidAudioProfileConnections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class BluetoothProcessTransportSelectionTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val adapter get() = app.getSystemService(BluetoothManager::class.java).adapter
    private val registry = DriverRegistry(listOf(SonyDriverProvider(), OppoDriverProvider()))

    @Test
    fun `LinkBuds S A2DP trigger and explicit A2DP or HFP selection use advertised Classic service`() {
        val linkBuds = device("LinkBuds S", SonyProfile.SONY_SPP_V2_UUID)
        val candidates = listOf(
            triggeredCandidate(linkBuds, ConnectionRequest.AUTOMATIC),
            explicitCandidate(linkBuds, BluetoothProfile.A2DP),
            explicitCandidate(linkBuds, BluetoothProfile.HEADSET),
        )

        for (candidate in candidates) {
            assertEquals(setOf(TransportKind.CLASSIC_SPP), candidate.availableTransports)
            val route = checkNotNull(SonySession.resolveTransport(candidate))
            assertEquals(DetectionBasis.ADVERTISED_SERVICE, route.detectionBasis)
            assertEquals(TransportSpec.Spp(SonyProfile.SONY_SPP_V2_UUID, secure = true), route.spec)
            val match = checkNotNull(registry.resolve(candidate))
            assertEquals(DetectionConfidence.TRANSPORT_EVIDENCE, match.evidence.confidence)
            assertTrue(DriverRegistry.canAutoConnect(match))
            assertTrue(DriverRegistry.hasValidationRoute(match, candidate))
        }
    }

    @Test
    fun `LinkBuds S LE profile and explicit LE selection use only GATT even with Classic evidence`() {
        val linkBuds = device("LinkBuds S", SonyProfile.SONY_SPP_V2_UUID)
        val candidates = listOf(
            triggeredCandidate(linkBuds, ConnectionRequest.PROFILE_CONNECTED),
            explicitCandidate(linkBuds, BluetoothProfile.LE_AUDIO, BluetoothProfile.A2DP),
        )

        for (candidate in candidates) {
            assertEquals(setOf(TransportKind.BLE_GATT), candidate.availableTransports)
            val route = checkNotNull(SonySession.resolveTransport(candidate))
            assertEquals(SonyProfile.gattSpec(), route.spec)
            assertEquals(DetectionBasis.BONDED_SERVICE_VALIDATION, route.detectionBasis)
            val match = checkNotNull(registry.resolve(candidate))
            assertEquals(DetectionConfidence.TRANSPORT_EVIDENCE, match.evidence.confidence)
            assertTrue(DriverRegistry.canConnectFromProfile(match, candidate))
        }
    }

    @Test
    fun `name hint alone admits only LE service validation`() {
        val linkBuds = device("LinkBuds S")
        val classic = triggeredCandidate(linkBuds, ConnectionRequest.AUTOMATIC)
        val classicMatch = checkNotNull(registry.resolve(classic))
        assertEquals(DetectionConfidence.HINT, classicMatch.evidence.confidence)
        assertFalse(DriverRegistry.canAutoConnect(classicMatch))
        assertFalse(DriverRegistry.hasValidationRoute(classicMatch, classic))

        val le = triggeredCandidate(linkBuds, ConnectionRequest.PROFILE_CONNECTED)
        val leMatch = checkNotNull(registry.resolve(le))
        assertEquals(DetectionConfidence.HINT, leMatch.evidence.confidence)
        assertEquals(listOf(TransportKind.BLE_GATT), leMatch.evidence.preferredTransports)
        assertTrue(DriverRegistry.canConnectFromProfile(leMatch, le))
    }

    @Test
    fun `WH-1000XM4 and Enco Air5s retain Classic evidence and automatic admission`() {
        val sony = device("WH-1000XM4", SonyProfile.SONY_SPP_V1_UUID)
        listOf(triggeredCandidate(sony, ConnectionRequest.AUTOMATIC), explicitCandidate(sony, BluetoothProfile.A2DP))
            .forEach { assertClassicMatch(it, SonyDriverProvider.VENDOR_ID) }
        val sonyRoute = SonySession.resolveTransport(triggeredCandidate(sony, ConnectionRequest.AUTOMATIC))
        assertEquals(TransportSpec.Spp(SonyProfile.SONY_SPP_V1_UUID, secure = true), sonyRoute?.spec)

        val oppo = device("OPPO Enco Air5s", OppoSession.OPPO_SPP_UUID)
        listOf(triggeredCandidate(oppo, ConnectionRequest.AUTOMATIC), explicitCandidate(oppo, BluetoothProfile.A2DP))
            .forEach { assertClassicMatch(it, OppoDriverProvider.VENDOR_ID) }
    }

    @Test
    fun `a profile connection on another device leaves selection fallback available`() {
        val selected = device("LinkBuds S", SonyProfile.SONY_SPP_V2_UUID)
        val other = adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF")
        setProfileConnections(other, BluetoothProfile.LE_AUDIO, BluetoothProfile.A2DP)
        val profiles = AndroidAudioProfileConnections(app)
        val candidate = BluetoothProcessRuntimeHost.candidate(selected, ConnectionRequest.EXPLICIT) {
            profiles.isConnected(selected, it)
        }
        assertEquals(setOf(TransportKind.CLASSIC_SPP, TransportKind.BLE_GATT), candidate.availableTransports)
    }

    @Test
    fun `transport availability respects bond state and LE-only devices`() {
        val le = BluetoothDevice.DEVICE_TYPE_LE
        val dual = BluetoothDevice.DEVICE_TYPE_DUAL
        assertEquals(emptySet<TransportKind>(), explicitTransports(false, dual, true, true))
        assertEquals(setOf(TransportKind.CLASSIC_SPP), explicitTransports(false, dual, false, false))
        assertEquals(setOf(TransportKind.BLE_GATT), explicitTransports(true, le, false, true))
        assertEquals(emptySet<TransportKind>(), explicitTransports(false, le, false, false))
        val leOnly = device("LinkBuds S", SonyProfile.SONY_SPP_V2_UUID)
        shadowOf(leOnly).setType(le)
        assertTrue(triggeredCandidate(leOnly, ConnectionRequest.AUTOMATIC).availableTransports.isEmpty())
        shadowOf(leOnly).setBondState(BluetoothDevice.BOND_NONE)
        val profile = triggeredCandidate(leOnly, ConnectionRequest.PROFILE_CONNECTED)
        assertEquals(setOf(TransportKind.BLE_GATT), profile.availableTransports)
        assertFalse(DriverRegistry.canConnectFromProfile(checkNotNull(registry.resolve(profile)), profile))
    }

    private fun assertClassicMatch(
        candidate: DeviceCandidate,
        vendorId: VendorId,
    ) {
        val match = checkNotNull(registry.resolve(candidate))
        assertEquals(vendorId, match.provider.vendorId)
        assertEquals(DetectionConfidence.TRANSPORT_EVIDENCE, match.evidence.confidence)
        assertEquals(listOf(TransportKind.CLASSIC_SPP), match.evidence.preferredTransports)
        assertTrue(DriverRegistry.canAutoConnect(match))
        assertTrue(DriverRegistry.hasValidationRoute(match, candidate))
    }

    private fun device(name: String, vararg uuids: String): BluetoothDevice =
        adapter.getRemoteDevice("11:22:33:44:55:66").also {
            shadowOf(it).apply {
                setName(name)
                setUuids(uuids.map(ParcelUuid::fromString).toTypedArray())
                setBondState(BluetoothDevice.BOND_BONDED)
                setType(BluetoothDevice.DEVICE_TYPE_DUAL)
            }
        }

    private fun triggeredCandidate(device: BluetoothDevice, request: ConnectionRequest) =
        BluetoothProcessRuntimeHost.candidate(device, request) { error("trigger already identifies the profile") }

    private fun explicitCandidate(device: BluetoothDevice, vararg connected: Int): DeviceCandidate {
        setProfileConnections(device, *connected)
        val profiles = AndroidAudioProfileConnections(app)
        return BluetoothProcessRuntimeHost.candidate(device, ConnectionRequest.EXPLICIT) { profiles.isConnected(device, it) }
    }

    private fun setProfileConnections(device: BluetoothDevice, vararg connected: Int) {
        for (profile in listOf(BluetoothProfile.LE_AUDIO, BluetoothProfile.A2DP, BluetoothProfile.HEADSET)) {
            val devices = if (profile in connected) listOf(device) else emptyList()
            shadowOf(adapter).setProfileProxy(profile, object : BluetoothProfile {
                override fun getConnectedDevices(): List<BluetoothDevice> = devices
                override fun getDevicesMatchingConnectionStates(states: IntArray): List<BluetoothDevice> =
                    if (BluetoothProfile.STATE_CONNECTED in states) devices else emptyList()

                override fun getConnectionState(device: BluetoothDevice): Int =
                    if (device in devices) BluetoothProfile.STATE_CONNECTED else BluetoothProfile.STATE_DISCONNECTED
            })
        }
    }
}
