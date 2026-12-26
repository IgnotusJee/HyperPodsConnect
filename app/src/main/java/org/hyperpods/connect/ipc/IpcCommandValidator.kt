package org.hyperpods.connect.ipc

internal object IpcCommandValidator {
    private val selectedDeviceId = Regex("bt:[0-9A-F]{12}")

    private fun HeadphoneCommandTarget.isSelection(): Boolean =
        generationId == 0L && vendorId == null && selectedDeviceId.matches(deviceId) &&
            (hostInstanceId.isEmpty() || hostInstanceId.isNotBlank() && hostInstanceId.length <= 128)

    fun isModuleSessionCommand(payload: IpcCommandPayload): Boolean =
        payload.type == HeadphoneIpcContract.TYPE_CONNECT_DEVICE ||
            payload.type == HeadphoneIpcContract.TYPE_DISCONNECT_DEVICE

    fun validRequestId(value: String): Boolean = value.isNotBlank() && value.length <= 128

    fun validEnvelope(payload: IpcCommandPayload, requestId: String, target: HeadphoneCommandTarget?): Boolean {
        if (!validRequestId(requestId)) return false
        return when (payload.type) {
            HeadphoneIpcContract.TYPE_REQUEST_SNAPSHOT ->
                target == null && payload == IpcCommandPayload(payload.type)
            HeadphoneIpcContract.TYPE_CONNECT_DEVICE ->
                target?.isSelection() == true && payload == IpcCommandPayload(payload.type)
            HeadphoneIpcContract.TYPE_DISCONNECT_DEVICE -> {
                val selection = payload.originalRequestId
                if (selection == null) {
                    target?.isValid == true && payload == IpcCommandPayload(payload.type)
                } else {
                    target?.isSelection() == true && selection != requestId && validRequestId(selection) &&
                        payload == IpcCommandPayload(payload.type, originalRequestId = selection)
                }
            }
            HeadphoneIpcContract.TYPE_REQUEST_COMMAND_RESULT -> {
                val original = payload.originalRequestId
                target?.isValid == true && original != null && original != requestId &&
                    validRequestId(original) && payload == IpcCommandPayload(payload.type, originalRequestId = original)
            }
            else -> target?.isValid == true && payload.originalRequestId == null
        }
    }

    fun isSnapshotRequest(envelope: IpcCommandEnvelope): Boolean =
        envelope.payload.type == HeadphoneIpcContract.TYPE_REQUEST_SNAPSHOT && envelope.target == null


    fun targetsCurrentSession(envelope: IpcCommandEnvelope, current: HeadphoneCommandTarget?): Boolean =
        envelope.payload.type != HeadphoneIpcContract.TYPE_REQUEST_SNAPSHOT &&
            !isModuleSessionCommand(envelope.payload) &&
            envelope.payload.type != HeadphoneIpcContract.TYPE_REQUEST_COMMAND_RESULT &&
            envelope.target?.let { it.isValid && it == current } == true
}
