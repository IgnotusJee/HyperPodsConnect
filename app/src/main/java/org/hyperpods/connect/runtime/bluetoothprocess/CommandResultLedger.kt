package org.hyperpods.connect.runtime.bluetoothprocess

import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.core.operation.OperationResult
import org.hyperpods.connect.ipc.HeadphoneCommandTarget
import org.hyperpods.connect.ipc.CommandResultReply
import org.hyperpods.connect.ipc.CommandResultStatus
import org.hyperpods.connect.ipc.IpcCommandPayload
import org.hyperpods.connect.ipc.toPayload
import org.hyperpods.connect.ipc.IpcReplayGuard

internal class CommandResultLedger(
    private val elapsedMillis: () -> Long,
    private val terminalCapacity: Int = 256,
    private val terminalTtlMillis: Long = 60_000,
    private val inFlightCapacity: Int = 64,
    private val replay: IpcReplayGuard = IpcReplayGuard(capacity = 1_024),
) {
    data class Key(val caller: String, val requestId: String)
    data class Identity(val target: HeadphoneCommandTarget, val command: FeatureCommand)
    data class Completed(val identity: Identity, val result: OperationResult, val expiresAt: Long)
    enum class Admission { RESERVED, DUPLICATE, CONFLICT, REJECTED }

    private val inFlight = mutableMapOf<Key, Identity>()
    private val terminal = LinkedHashMap<Key, Completed>()

    @Synchronized
    fun reserve(key: Key, identity: Identity, timestamp: Long): Admission {
        expire()
        val previous = inFlight[key] ?: terminal[key]?.identity
        if (previous != null) return if (previous == identity) Admission.DUPLICATE else Admission.CONFLICT
        if (inFlight.size >= inFlightCapacity || !replay.accept("${key.caller}:${key.requestId}", timestamp)) {
            return Admission.REJECTED
        }
        inFlight[key] = identity
        return Admission.RESERVED
    }

    @Synchronized
    fun complete(key: Key, result: OperationResult) {
        val identity = inFlight.remove(key) ?: return
        expire()
        terminal[key] = Completed(identity, result, elapsedMillis() + terminalTtlMillis)
        if (terminal.size > terminalCapacity) terminal.remove(terminal.keys.first())
    }

    @Synchronized
    fun reply(key: Key, queryId: String, target: HeadphoneCommandTarget, responderHostInstanceId: String): CommandResultReply {
        expire()
        val completed = terminal[key]?.takeIf { it.identity.target == target }
        val identity = completed?.identity ?: inFlight[key]?.takeIf { it.target == target }
        val status = when {
            completed != null -> CommandResultStatus.TERMINAL
            identity != null -> CommandResultStatus.IN_FLIGHT
            else -> CommandResultStatus.UNKNOWN
        }
        return CommandResultReply(
            queryId, key.requestId, responderHostInstanceId, target, status,
            completed?.let { it.result.toPayload(it.identity.command) },
            identity?.let { IpcCommandPayload.from(it.command) },
        )
    }

    private fun expire() {
        val now = elapsedMillis()
        terminal.values.removeAll { it.expiresAt <= now }
    }
}
