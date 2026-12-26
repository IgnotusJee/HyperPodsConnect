package org.hyperpods.connect.pods

import org.hyperpods.connect.integration.HeadphonePresentationState

enum class ConnectionPopupSnapshotDecision { WAIT, UPDATE, DISMISS }

/** Keeps an automatic popup bound to the exact Ready session that launched it. */
fun connectionPopupSnapshotDecision(
    connectionEdgePopup: Boolean,
    currentlyShown: Boolean,
    expectedHost: String?,
    expectedGeneration: Long,
    expectedRevision: Long,
    expectedDeviceId: String?,
    expectedAddress: String?,
    state: HeadphonePresentationState,
): ConnectionPopupSnapshotDecision {
    if (!connectionEdgePopup) return ConnectionPopupSnapshotDecision.UPDATE
    val matches =
        !expectedHost.isNullOrBlank() && state.hostInstanceId == expectedHost &&
            state.connected && state.ownershipVerified &&
            state.generationId == expectedGeneration &&
            state.snapshotRevision >= expectedRevision &&
            state.deviceId == expectedDeviceId &&
            state.supportsAddress(expectedAddress)
    return when {
        matches -> ConnectionPopupSnapshotDecision.UPDATE
        currentlyShown -> ConnectionPopupSnapshotDecision.DISMISS
        else -> ConnectionPopupSnapshotDecision.WAIT
    }
}
