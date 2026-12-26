package moe.chenxy.headphones.protocol.sony.session

import moe.chenxy.headphones.core.device.DetectionConfidence
import moe.chenxy.headphones.core.device.DetectionEvidence
import moe.chenxy.headphones.core.device.DeviceCandidate
import moe.chenxy.headphones.core.device.VendorId
import moe.chenxy.headphones.core.driver.DriverSessionContext
import moe.chenxy.headphones.core.driver.HeadphoneDriverProvider
import moe.chenxy.headphones.core.driver.HeadphoneSession

class SonyDriverProvider : HeadphoneDriverProvider {
    override val vendorId: VendorId = VENDOR_ID

    override fun inspect(candidate: DeviceCandidate): DetectionEvidence? {
        val route = SonySession.resolveTransport(candidate)
        val nameHint = SonySession.isSonyNameHint(candidate.displayName)
        if (route == null && !nameHint) return null
        val advertisedRoute = route?.detectionBasis == DetectionBasis.ADVERTISED_SERVICE
        val advertisedSpp = route != null && SonySession.resolveServiceUuid(candidate) != null
        return DetectionEvidence(
            vendorId = vendorId,
            confidence = if (advertisedRoute || advertisedSpp) {
                DetectionConfidence.TRANSPORT_EVIDENCE
            } else {
                DetectionConfidence.HINT
            },
            reasons = buildList {
                route?.takeIf {
                    it.detectionBasis == DetectionBasis.ADVERTISED_SERVICE
                }?.let { add("advertised Sony ${it.kind} service") }
                if (advertisedSpp && !advertisedRoute) add("advertised Sony Classic SPP service")
                route?.takeIf {
                    it.detectionBasis == DetectionBasis.BONDED_SERVICE_VALIDATION
                }?.let { add("bonded Sony candidate; GATT service validation required") }
                if (nameHint) add("Sony-family model-name hint")
            },
            preferredTransports = route?.let { listOf(it.kind) }.orEmpty(),
        )
    }

    override suspend fun createSession(context: DriverSessionContext): HeadphoneSession =
        SonySession(context)

    companion object {
        val VENDOR_ID = VendorId("sony")
    }
}
