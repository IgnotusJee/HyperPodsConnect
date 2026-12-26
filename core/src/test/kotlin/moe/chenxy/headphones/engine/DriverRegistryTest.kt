package moe.chenxy.headphones.engine

import moe.chenxy.headphones.core.device.DetectionConfidence
import moe.chenxy.headphones.core.device.DetectionEvidence
import moe.chenxy.headphones.core.device.DeviceCandidate
import moe.chenxy.headphones.core.device.DeviceId
import moe.chenxy.headphones.core.device.DeviceIdentity
import moe.chenxy.headphones.core.device.TransportKind
import moe.chenxy.headphones.core.device.VendorId
import moe.chenxy.headphones.core.driver.DriverSessionContext
import moe.chenxy.headphones.core.driver.HeadphoneDriverProvider
import moe.chenxy.headphones.core.driver.HeadphoneSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DriverRegistryTest {
    @Test
    fun `strongest inspection evidence wins`() {
        val hint = provider(VendorId("sony"), DetectionConfidence.HINT)
        val transport = provider(VendorId("oppo"), DetectionConfidence.TRANSPORT_EVIDENCE)
        val registry = DriverRegistry(listOf(hint, transport))

        assertEquals(VendorId("oppo"), registry.resolve(candidate())?.provider?.vendorId)
    }

    @Test
    fun `name hint alone cannot auto connect`() {
        val match = DriverRegistry(listOf(provider(VendorId("oppo"), DetectionConfidence.HINT)))
            .resolve(candidate())!!

        assertFalse(DriverRegistry.canAutoConnect(match))
    }

    @Test
    fun `transport evidence may auto connect`() {
        val match = DriverRegistry(
            listOf(provider(VendorId("oppo"), DetectionConfidence.TRANSPORT_EVIDENCE)),
        ).resolve(candidate())!!

        assertTrue(DriverRegistry.canAutoConnect(match))
    }

    @Test
    fun `bonded matching vendor may connect from protected profile event`() {
        val candidate = candidate(bonded = true)
        val match = DriverRegistry(listOf(provider(VendorId("sony"), DetectionConfidence.HINT)))
            .resolve(candidate)!!

        assertTrue(DriverRegistry.canConnectFromProfile(match, candidate))
    }

    @Test
    fun `profile event still rejects unbonded or mismatched vendor hints`() {
        val sony = provider(VendorId("sony"), DetectionConfidence.HINT)
        val unbonded = candidate(vendorId = VendorId("sony"), bonded = false)
        val mismatched = candidate(vendorId = VendorId("oppo"), bonded = true)

        assertFalse(
            DriverRegistry.canConnectFromProfile(DriverRegistry(listOf(sony)).resolve(unbonded)!!, unbonded),
        )
        assertNull(DriverRegistry(listOf(sony)).resolve(mismatched))
        val noRoute = candidate().copy(availableTransports = emptySet())
        val match = DriverRegistry(listOf(sony)).resolve(noRoute)!!
        assertFalse(DriverRegistry.canConnectFromProfile(match, noRoute))
        assertFalse(DriverRegistry.hasValidationRoute(match, noRoute))
    }

    @Test
    fun `tied strongest evidence requires a matching explicit vendor`() {
        val a = provider(VendorId("alpha"), DetectionConfidence.TRANSPORT_EVIDENCE)
        val b = provider(VendorId("beta"), DetectionConfidence.TRANSPORT_EVIDENCE)
        for (providers in listOf(listOf(a, b), listOf(b, a))) {
            val registry = DriverRegistry(providers)
            assertNull(registry.resolve(candidate()))
            assertEquals(a, registry.resolve(candidate(vendorId = a.vendorId))?.provider)
            assertEquals(b, registry.resolve(candidate(vendorId = b.vendorId))?.provider)
            assertNull(registry.resolve(candidate(vendorId = VendorId("other"))))
        }
    }

    @Test
    fun `rejects evidence claiming another vendor and a vendor hint that conflicts with stronger evidence`() {
        val a = provider(VendorId("alpha"), DetectionConfidence.HINT)
        val b = provider(VendorId("beta"), DetectionConfidence.TRANSPORT_EVIDENCE)
        val invalid = provider(VendorId("invalid"), DetectionConfidence.PROTOCOL_EVIDENCE, b.vendorId)
        assertNull(DriverRegistry(listOf(invalid)).resolve(candidate()))
        val registry = DriverRegistry(listOf(a, b, invalid))
        assertEquals(b, registry.resolve(candidate())?.provider)
        assertNull(registry.resolve(candidate(vendorId = a.vendorId)))
    }

    private fun provider(
        vendor: VendorId,
        confidence: DetectionConfidence,
        reportedVendor: VendorId = vendor,
    ) =
        object : HeadphoneDriverProvider {
            override val vendorId = vendor

            override fun inspect(candidate: DeviceCandidate) =
                DetectionEvidence(reportedVendor, confidence, listOf("test"), listOf(TransportKind.BLE_GATT))

            override suspend fun createSession(context: DriverSessionContext): HeadphoneSession =
                error("not used")
        }

    private fun candidate(
        vendorId: VendorId? = null,
        bonded: Boolean = true,
    ) = DeviceCandidate(
        DeviceIdentity(DeviceId("test"), vendorId, "00"),
        "Headphones",
        bonded = bonded,
        availableTransports = setOf(TransportKind.BLE_GATT),
    )
}
