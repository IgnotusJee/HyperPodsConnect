package org.hyperpods.connect.pods

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import moe.chenxy.headphones.core.device.DeviceId
import moe.chenxy.headphones.core.device.TransportKind
import moe.chenxy.headphones.core.operation.FailureReason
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
    fun `replacement during retry delay prevents further writes and refreshes`() = runBlocking {
        val a = HeadphoneCommandTarget("host", "A", 1, "SONY")
        var active = a
        val snapshots = HeadphoneSnapshot(
            DeviceId("A"), 1, SessionState.Ready(DeviceId("A"), 1, TransportKind.CLASSIC_SPP),
            emittedAtMillis = 1,
        )
        val delay = CompletableDeferred<Unit>()
        val writes = mutableListOf<SessionTarget>()
        val refreshes = mutableListOf<SessionTarget>()
        val result = OperationResult.failed(RequestId("retry"), FailureReason.DEVICE_REJECTED)
        val work = launch(start = CoroutineStart.UNDISPATCHED) {
            enableGameModeOnConnect(
                target = a,
                readReady = { if (it == active) snapshots else null },
                execute = { writes.add(it); result },
                refresh = { refreshes.add(it) },
                wait = { if (it != 500L) delay.await() },
            )
        }
        active = a.copy(deviceId = "B", generationId = 2)
        delay.complete(Unit)
        work.join()
        assertEquals(listOf(SessionTarget(DeviceId("A"), 1)), writes)
        assertEquals(writes, refreshes)
    }
}
