package org.hyperpods.connect.ipc

internal object IpcCommandValidator {
    fun isSnapshotRequest(envelope: IpcCommandEnvelope): Boolean =
        envelope.payload.type == HeadphoneIpcContract.TYPE_REQUEST_SNAPSHOT && envelope.target == null


    fun targetsCurrentSession(envelope: IpcCommandEnvelope, current: HeadphoneCommandTarget?): Boolean =
        envelope.payload.type != HeadphoneIpcContract.TYPE_REQUEST_SNAPSHOT &&
            envelope.target?.let { it.isValid && it == current } == true
}
