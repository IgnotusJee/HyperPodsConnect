package org.hyperpods.connect.ipc

import kotlinx.serialization.Serializable
import moe.chenxy.headphones.core.operation.OperationPhase
import moe.chenxy.headphones.core.operation.OperationResult
import moe.chenxy.headphones.core.operation.FeatureCommand

@Serializable
internal enum class CommandResultStatus { IN_FLIGHT, TERMINAL, UNKNOWN }

@Serializable
internal data class CommandResultReply(
    val requestId: String,
    val originalRequestId: String,
    val responderHostInstanceId: String,
    val target: HeadphoneCommandTarget,
    val status: CommandResultStatus,
    val operation: OperationPayload? = null,
    val command: IpcCommandPayload? = null,
) {
    val isValid: Boolean
        get() = IpcCommandValidator.validRequestId(requestId) &&
            IpcCommandValidator.validRequestId(originalRequestId) &&
            IpcCommandValidator.validRequestId(responderHostInstanceId) &&
            (if (isSelection) {
                status == CommandResultStatus.TERMINAL && requestId == originalRequestId &&
                    IpcCommandValidator.validEnvelope(requireNotNull(command), requestId, target)
            } else {
                target.isValid && if (status == CommandResultStatus.UNKNOWN) command == null
                else command?.toFeatureCommand() != null
            }) &&
            if (status == CommandResultStatus.TERMINAL) {
                operation?.requestId == originalRequestId &&
                    OperationPhase.entries.any { it.name == operation.phase && it.isTerminal }
            } else operation == null

    val isSelection: Boolean get() = command?.type == HeadphoneIpcContract.TYPE_CONNECT_DEVICE
}


internal fun OperationResult.toPayload(command: FeatureCommand) = OperationPayload(
    requestId = requestId.value,
    featureId = command.featureId?.name,
    phase = phase.name,
    failure = failure?.name,
    detail = detail,
    atMillis = System.currentTimeMillis(),
    operationKind = IpcCommandPayload.from(command).type,
    extensionId = (command as? FeatureCommand.SetExtension)?.id?.value,
)
