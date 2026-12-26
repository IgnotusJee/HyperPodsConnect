package org.hyperpods.connect.pods

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import moe.chenxy.headphones.core.device.DeviceId
import moe.chenxy.headphones.core.device.TransportKind
import moe.chenxy.headphones.core.operation.FailureReason
import moe.chenxy.headphones.core.operation.OperationPhase
import moe.chenxy.headphones.core.operation.OperationResult
import moe.chenxy.headphones.core.operation.RequestId
import moe.chenxy.headphones.core.session.SessionState
import moe.chenxy.headphones.engine.HeadphoneSnapshot
import moe.chenxy.headphones.engine.SessionTarget
import org.hyperpods.connect.ipc.HeadphoneCommandTarget
import org.junit.Assert.assertEquals
import org.junit.Test

class AutoGameModeTargetTest {
    @Test
    fun `replacement while write is in flight prevents timeout readback`() = runBlocking {
        val a = HeadphoneCommandTarget("host", "A", 1, "SONY")
        var active = a
        val snapshots = HeadphoneSnapshot(
            DeviceId("A"), 1, SessionState.Ready(DeviceId("A"), 1, TransportKind.CLASSIC_SPP),
            emittedAtMillis = 1,
        )
        val delay = CompletableDeferred<Unit>()
        val writes = mutableListOf<SessionTarget>()
        val refreshes = mutableListOf<SessionTarget>()
        val result = OperationResult(RequestId("write"), OperationPhase.TIMED_OUT, FailureReason.TIMEOUT)
        val work = launch(start = CoroutineStart.UNDISPATCHED) {
            enableGameModeOnConnect(
                target = a,
                snapshotRevision = snapshots.snapshotRevision,
                readReady = { if (it == active) snapshots else null },
                execute = { target, _ -> writes.add(target); delay.await(); result },
                refresh = { refreshes.add(it) },
                wait = {},
            )
        }
        active = a.copy(deviceId = "B", generationId = 2)
        delay.complete(Unit)
        work.join()
        assertEquals(listOf(SessionTarget(DeviceId("A"), 1)), writes)
        assertEquals(emptyList<SessionTarget>(), refreshes)
    }

    @Test
    fun `same generation manual update supersedes the delayed enable`() = runBlocking {
        val id = DeviceId("A")
        val target = HeadphoneCommandTarget("host", id.value, 1, "SONY")
        var snapshot = HeadphoneSnapshot(id, 1, SessionState.Ready(id, 1, TransportKind.CLASSIC_SPP),
            emittedAtMillis = 1, snapshotRevision = 4)
        enableGameModeOnConnect(
            target = target,
            snapshotRevision = snapshot.snapshotRevision,
            readReady = { snapshot },
            execute = { _, _ -> error("Superseded auto enable reached the device") },
            refresh = { error("Superseded auto enable triggered a readback") },
            wait = { snapshot = snapshot.copy(snapshotRevision = 5) },
        )
        assertEquals(target.generationId, snapshot.generationId)
    }
}
