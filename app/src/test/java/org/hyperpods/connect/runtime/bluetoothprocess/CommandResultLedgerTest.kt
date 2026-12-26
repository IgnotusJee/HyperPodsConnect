package org.hyperpods.connect.runtime.bluetoothprocess

import moe.chenxy.headphones.core.operation.FailureReason
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.core.operation.OperationResult
import moe.chenxy.headphones.core.operation.RequestId
import org.hyperpods.connect.ipc.CommandResultStatus
import org.hyperpods.connect.ipc.HeadphoneCommandTarget
import org.hyperpods.connect.ipc.HeadphoneIpcCodec
import org.hyperpods.connect.ipc.IpcReplayGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CommandResultLedgerTest {
    private var now = 100_000L
    private val ledger = CommandResultLedger({ now }, terminalCapacity = 2, inFlightCapacity = 2,
        replay = IpcReplayGuard(clock = { now }, capacity = 32))
    private val target = HeadphoneCommandTarget("host", "device-a", 1, "SONY")
    private val identity = CommandResultLedger.Identity(target, FeatureCommand.SetLowLatency(true))
    private val key = CommandResultLedger.Key("caller-a", "command")

    private fun reply(key: CommandResultLedger.Key, id: String, binding: HeadphoneCommandTarget) =
        ledger.reply(key, id, binding, "host")

    @Test
    fun `a lost terminal result is recoverable only by its caller and original target`() {
        assertEquals(CommandResultLedger.Admission.RESERVED, reserve())
        assertEquals(CommandResultStatus.IN_FLIGHT, reply(key, "query-1", target).status)
        assertEquals(CommandResultStatus.UNKNOWN, reply(key.copy(caller = "caller-b"), "query", target).status)

        finish()
        val reply = reply(key, "query-2", target)
        assertEquals(CommandResultStatus.TERMINAL, reply.status)
        assertEquals("query-2", reply.requestId)
        assertEquals(key.requestId, reply.originalRequestId)
        assertEquals(FailureReason.GENERATION_INVALIDATED.name, reply.operation?.failure)
        assertEquals(identity.command, reply.command?.toFeatureCommand())
        assertEquals(reply, HeadphoneIpcCodec.decodeResult(HeadphoneIpcCodec.encodeResult(reply)))

        val replacement = target.copy(deviceId = "device-b", generationId = 2)
        listOf(reply(key.copy(caller = "caller-b"), "query-2", target),
            reply(key, "query-2", replacement)).forEach {
            assertEquals(CommandResultStatus.UNKNOWN, it.status)
            assertNull(it.operation)
            assertNull(it.command)
        }
        now += 60_000
        assertEquals(CommandResultStatus.UNKNOWN, reply(key, "query-3", target).status)
    }

    @Test
    fun `a reservation executes once and conflicting reuse leaves it intact`() {
        var executions = 0
        repeat(3) {
            if (reserve() == CommandResultLedger.Admission.RESERVED) executions++
        }
        assertEquals(CommandResultLedger.Admission.CONFLICT,
            ledger.reserve(key, identity.copy(command = FeatureCommand.SetLowLatency(false)), now))
        assertEquals(CommandResultLedger.Admission.CONFLICT,
            ledger.reserve(key, identity.copy(target = target.copy(generationId = 2)), now))
        finish()
        if (reserve() == CommandResultLedger.Admission.RESERVED) executions++
        assertEquals(1, executions)
        assertEquals(CommandResultLedger.Admission.RESERVED, ledger.reserve(key.copy(caller = "caller-b"), identity, now))
    }

    @Test
    fun `terminal eviction keeps reservations and prevents replay within the delivery window`() {
        assertEquals(CommandResultLedger.Admission.RESERVED, reserve())
        val held = key.copy(requestId = "held")
        assertEquals(CommandResultLedger.Admission.RESERVED, ledger.reserve(held, identity, now))
        assertEquals(CommandResultLedger.Admission.REJECTED, ledger.reserve(key.copy(requestId = "blocked"), identity, now))
        finish()
        repeat(2) {
            val next = key.copy(requestId = "command-$it")
            assertEquals(CommandResultLedger.Admission.RESERVED, ledger.reserve(next, identity, now))
            finish(next)
        }
        assertEquals(CommandResultStatus.UNKNOWN, reply(key, "query", target).status)
        assertEquals(CommandResultLedger.Admission.REJECTED, reserve())
        now += 60_000
        assertEquals(CommandResultStatus.IN_FLIGHT, reply(held, "query", target).status)
    }

    private fun reserve() = ledger.reserve(key, identity, now)

    private fun finish(command: CommandResultLedger.Key = key) {
        ledger.complete(command, OperationResult.failed(RequestId(command.requestId), FailureReason.GENERATION_INVALIDATED))
    }
}
