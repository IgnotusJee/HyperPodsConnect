package org.hyperpods.connect.runtime.bluetoothprocess

import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.core.operation.OperationEvent
import moe.chenxy.headphones.core.operation.OperationResult
import moe.chenxy.headphones.engine.HeadphoneSnapshot
import moe.chenxy.headphones.engine.SessionTarget
import moe.chenxy.headphones.core.session.SessionState

internal fun HeadphoneSnapshot.matchesTerminalOperation(
    target: SessionTarget,
    result: OperationResult,
): Boolean {
    val operation = lastOperation ?: return false
    return matchesReadyTarget(target) &&
        operation.generationId == target.generationId &&
        operation.requestId == result.requestId &&
        operation.phase == result.phase &&
        operation.phase.isTerminal
}

internal fun HeadphoneSnapshot.matchesSessionTarget(target: SessionTarget): Boolean =
    deviceId == target.deviceId && generationId == target.generationId && connection !is SessionState.Idle

internal fun HeadphoneSnapshot.matchesReadyTarget(target: SessionTarget): Boolean =
    matchesSessionTarget(target) && connection is SessionState.Ready

internal fun HeadphoneSnapshot.withTerminalOperation(
    target: SessionTarget,
    command: FeatureCommand,
    result: OperationResult,
    clockMillis: Long,
): HeadphoneSnapshot? {
    if (!matchesReadyTarget(target)) return null
    require(result.phase.isTerminal) { "operation result must be terminal" }
    val terminalAtMillis = maxOf(clockMillis, emittedAtMillis + 1)
    return copy(
        lastOperation = OperationEvent(
            requestId = result.requestId,
            command = command,
            phase = result.phase,
            atMillis = terminalAtMillis,
            generationId = generationId,
            failure = result.failure,
            detail = result.detail,
        ),
        emittedAtMillis = terminalAtMillis,
    )
}
