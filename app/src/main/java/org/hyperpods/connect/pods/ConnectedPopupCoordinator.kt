package org.hyperpods.connect.pods

/** Intent contract shared by the Bluetooth-process trigger and [org.hyperpods.connect.PopupActivity]. */
object ConnectedPopupContract {
    const val EXTRA_FORCE_MODULE_POPUP = "org.hyperpods.connect.extra.FORCE_MODULE_POPUP"
    const val EXTRA_CONNECTION_EDGE_POPUP = "org.hyperpods.connect.extra.CONNECTION_EDGE_POPUP"
    const val EXTRA_EXPECTED_HOST = "org.hyperpods.connect.extra.EXPECTED_HOST"
    const val EXTRA_EXPECTED_GENERATION = "org.hyperpods.connect.extra.EXPECTED_GENERATION"
    const val EXTRA_EXPECTED_REVISION = "org.hyperpods.connect.extra.EXPECTED_REVISION"
    const val EXTRA_EXPECTED_DEVICE_ID = "org.hyperpods.connect.extra.EXPECTED_DEVICE_ID"
    const val EXTRA_EXPECTED_ADDRESS = "org.hyperpods.connect.extra.EXPECTED_ADDRESS"
}

data class ConnectedPopupCandidate(
    val hostInstanceId: String,
    val generationId: Long,
    val address: String,
    val deviceId: String,
    val snapshotRevision: Long,
)

/**
 * Claims a single popup attempt for an eligible Ready edge.
 *
 * A claim is consumed before Android is asked to launch the Activity. Background-start rejection
 * therefore degrades to the existing notification instead of creating a retry loop.
 */
class ConnectedPopupCoordinator(
    private val addressCooldownMs: Long = DEFAULT_ADDRESS_COOLDOWN_MS,
) {
    private data class ReadyOwner(val host: String, val generation: Long, val device: String, val address: String)
    private var armedKey: ReadyOwner? = null
    private var handledKey: ReadyOwner? = null
    private val lastAttemptByAddress = mutableMapOf<String, Long>()

    fun claim(
        enabled: Boolean,
        transportConnected: Boolean,
        protocolReady: Boolean,
        readyEdge: Boolean,
        generationId: Long,
        address: String?,
        deviceId: String?,
        batteryLevels: Collection<Int>,
        nowMs: Long,
        snapshotRevision: Long,
        hostInstanceId: String,
    ): ConnectedPopupCandidate? {
        if (readyEdge) armedKey = null
        if (!enabled || !transportConnected || !protocolReady || generationId <= 0L || snapshotRevision <= 0L || hostInstanceId.isBlank()) {
            armedKey = null
            return null
        }
        val normalizedAddress = address?.trim()?.takeIf(String::isNotEmpty)?.uppercase() ?: return null
        val normalizedDeviceId = deviceId?.trim()?.takeIf(String::isNotEmpty) ?: return null

        val key = ReadyOwner(hostInstanceId, generationId, normalizedDeviceId, normalizedAddress)
        if (readyEdge) armedKey = key
        if (armedKey != key) return null
        if (batteryLevels.none { it in 1..100 }) return null
        armedKey = null
        if (handledKey == key) return null
        handledKey = key

        val previousAttempt = lastAttemptByAddress[normalizedAddress]
        if (previousAttempt != null && nowMs - previousAttempt in 0 until addressCooldownMs) {
            return null
        }
        lastAttemptByAddress[normalizedAddress] = nowMs
        return ConnectedPopupCandidate(hostInstanceId, generationId, normalizedAddress, normalizedDeviceId, snapshotRevision)
    }

    companion object {
        const val DEFAULT_ADDRESS_COOLDOWN_MS = 10_000L
    }
}
