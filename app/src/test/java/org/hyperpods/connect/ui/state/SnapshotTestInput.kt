package org.hyperpods.connect.ui.state

import org.hyperpods.connect.ipc.HeadphoneSnapshotPayload

internal fun HeadphoneUiStateStore.acceptFixture(snapshot: HeadphoneSnapshotPayload): Boolean {
    val now = Long.MAX_VALUE - 2
    val currentHost = state.value.hostInstanceId
    val requestId = if (currentHost != snapshot.hostInstanceId) {
        receive(snapshot, null, now)
        "fixture-resync".also { check(requestResync(it, Long.MAX_VALUE, now)) }
    } else null
    return receive(snapshot, requestId, now + 1) == SnapshotReceipt.APPLIED
}

internal fun HeadphoneUiStore.acceptFixture(snapshot: HeadphoneSnapshotPayload): Boolean =
    store.acceptFixture(snapshot)
