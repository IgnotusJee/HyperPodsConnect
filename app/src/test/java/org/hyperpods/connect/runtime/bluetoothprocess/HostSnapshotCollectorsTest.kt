package org.hyperpods.connect.runtime.bluetoothprocess

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import moe.chenxy.headphones.core.device.DeviceId
import moe.chenxy.headphones.core.session.DisconnectCause
import moe.chenxy.headphones.core.session.FailureCategory
import moe.chenxy.headphones.core.session.SessionState
import moe.chenxy.headphones.engine.HeadphoneSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostSnapshotCollectorsTest {
    @Test
    fun `snapshot diagnostics redact failure detail addresses and omit the device id`() {
        val address = "02:AB:cd:01:23:45"
        val device = DeviceId.fromAddress(address)
        val failure = SessionState.Failed(device, 1, FailureCategory.TRANSPORT, DisconnectCause.TRANSPORT_ERROR,
            detail = "I/O with $address failed")
        val message = snapshotLogMessage(HeadphoneSnapshot(device, 1, failure, emittedAtMillis = 10))

        assertTrue(message.contains("connection=Failed"))
        assertTrue(message.contains("I/O with <redacted-address> failed"))
        assertFalse(message.contains(address, ignoreCase = true))
        assertFalse(message.contains(device.value))
    }

    @Test
    fun `blocked presentation does not delay snapshot publication`() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val snapshots = MutableStateFlow<HeadphoneSnapshot?>(null)
        val presentationEntered = CompletableDeferred<Unit>()
        val presentationBlocked = CompletableDeferred<Unit>()
        val secondPublished = CompletableDeferred<Long>()
        try {
            collectHostSnapshots(scope, snapshots, publish = {
                if (it.snapshotRevision > 1) secondPublished.complete(it.snapshotRevision)
            }, present = {
                presentationEntered.complete(Unit)
                presentationBlocked.await()
            })
            val device = DeviceId("device")
            val first = HeadphoneSnapshot(device, 1, SessionState.Detecting(device, 1),
                emittedAtMillis = 50, snapshotRevision = 1)
            snapshots.value = first
            withTimeout(2_000) { presentationEntered.await() }
            snapshots.value = first.copy(snapshotRevision = 2, emittedAtMillis = 10)
            assertEquals(2L, withTimeout(2_000) { secondPublished.await() })
        } finally {
            scope.cancel()
        }
    }
}
