package org.hyperpods.connect.ui.state

import org.hyperpods.connect.ipc.HeadphoneSnapshotPayload
import org.hyperpods.connect.ipc.IpcConnectionState
import org.hyperpods.connect.ipc.OperationPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapshotRecoveryTest {
    private val store = HeadphoneUiStateStore()

    @Test
    fun `first correlated cold idle establishes responsiveness without a command target`() {
        val idle = HeadphoneSnapshotPayload.coldIdle("A", 100)
        assertEquals(SnapshotReceipt.RESYNC, store.receive(idle, null, 0))
        assertNull(store.state.value.hostInstanceId)
        assertTrue(store.requestResync("startup", 10, 0))
        assertEquals(SnapshotReceipt.APPLIED, store.receive(idle, "startup", 1))
        assertEquals("A", store.state.value.hostInstanceId)
        assertEquals(0L, store.state.value.snapshotRevision)
        assertEquals(0L, store.state.value.generationId)
        assertTrue(store.state.value.ownershipVerified)
        assertNull(store.state.value.commandTarget())
    }

    @Test
    fun `equal revision restores liveness without applying conflicting presentation data`() {
        val ready = ready("A", 2, 5)
        assertTrue(store.acceptFixture(ready))
        val previous = store.state.value
        assertTrue(store.requestResync("liveness", 10, 2))
        assertFalse(store.requestResync("simultaneous", 10, 2))
        assertEquals(SnapshotReceipt.IGNORED, store.receive(ready, "simultaneous", 3))
        assertEquals(SnapshotReceipt.ACKNOWLEDGED, store.receive(ready.copy(deviceName = "Wrong"), "liveness", 4))
        assertSame(previous, store.state.value)
        assertFalse(store.expireResync("liveness", 10))
    }

    @Test
    fun `foreign event invalidates controls and supersedes an old resync without pinning itself`() {
        val a = ready("A", 8, 20)
        val b = ready("B", 1, 1)
        assertTrue(store.acceptFixture(a))
        val draftKey = store.state.value.commandTarget()
        assertTrue(store.requestResync("old", 10, 2))
        assertEquals(SnapshotReceipt.RESYNC, store.receive(b, null, 3))
        assertNull(store.state.value.commandTarget())
        assertEquals("A", store.state.value.hostInstanceId)
        assertTrue(store.requestResync("new", 10, 3))
        assertEquals(SnapshotReceipt.RESYNC, store.receive(b, null, 4))
        assertFalse(store.requestResync("another", 10, 4))
        assertEquals(SnapshotReceipt.IGNORED, store.receive(a, "old", 4))
        assertEquals(SnapshotReceipt.APPLIED, store.receive(b, "new", 5))
        assertEquals("B", store.state.value.hostInstanceId)
        assertFalse(draftKey == store.state.value.commandTarget())
        assertEquals(SnapshotReceipt.IGNORED, store.receive(a.copy(snapshotRevision = 25), null, 6))
        assertEquals(SnapshotReceipt.IGNORED, store.receive(a, "old", 6))
        store.acceptResult(checkNotNull(draftKey), OperationPayload("old-write", "LOW_LATENCY", "FAILED", null, null, 6))
        assertNull(store.state.value.lastOperation)
    }

    @Test
    fun `revision generation and device ordering are independent of wall time`() {
        val first = ready("A", 4, 5)
        assertTrue(store.acceptFixture(first))
        listOf(first.copy(snapshotRevision = 4), first.copy(snapshotRevision = 6, generationId = 3),
            first.copy(snapshotRevision = 6, deviceId = "wrong")).forEach {
            assertEquals(SnapshotReceipt.IGNORED, store.receive(it, null, 2))
        }
        assertEquals(SnapshotReceipt.APPLIED,
            store.receive(first.copy(snapshotRevision = 6, emittedAtMillis = 1), null, 2))
    }

    @Test
    fun `a timeout disables controls and only a fresh matching response can restore them`() {
        val ready = ready("A", 1, 5)
        assertTrue(store.acceptFixture(ready))
        assertTrue(store.requestResync("expired", 10, 2))
        assertTrue(store.expireResync("expired", 10))
        assertNull(store.state.value.commandTarget())
        assertTrue(store.requestResync("fresh", 20, 10))
        assertEquals(SnapshotReceipt.IGNORED, store.receive(ready, "expired", 12))
        assertEquals(SnapshotReceipt.ACKNOWLEDGED, store.receive(ready, "fresh", 12))
        assertTrue(store.state.value.ownershipVerified)
    }

    private fun ready(host: String, generation: Long, revision: Long) =
        HeadphoneSnapshotPayload.coldIdle(host, 100).copy(deviceId = "device", vendorId = "SONY",
            generationId = generation, snapshotRevision = revision, connection = IpcConnectionState.READY,
            protocolReady = true, deviceName = "Headset")
}
