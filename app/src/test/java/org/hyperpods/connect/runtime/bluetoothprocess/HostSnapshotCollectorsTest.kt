package org.hyperpods.connect.runtime.bluetoothprocess

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import moe.chenxy.headphones.core.device.DeviceId
import moe.chenxy.headphones.core.session.SessionState
import moe.chenxy.headphones.engine.HeadphoneSnapshot
import org.junit.Assert.assertEquals
import org.junit.Test

class HostSnapshotCollectorsTest {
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
