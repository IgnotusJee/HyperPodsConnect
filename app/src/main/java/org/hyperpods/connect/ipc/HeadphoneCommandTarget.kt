package org.hyperpods.connect.ipc

import android.content.Intent
import kotlinx.serialization.Serializable

@Serializable
data class HeadphoneCommandTarget(
    val hostInstanceId: String,
    val deviceId: String,
    val generationId: Long,
    val vendorId: String?,
) {
    internal val isValid: Boolean
        get() = hostInstanceId.isNotBlank() && deviceId.isNotBlank() &&
            generationId > 0 && !vendorId.isNullOrBlank()

    internal fun writeTo(intent: Intent) {
        intent.putExtra(HeadphoneIpcContract.EXTRA_HOST_INSTANCE_ID, hostInstanceId)
        intent.putExtra(HeadphoneIpcContract.EXTRA_DEVICE_ID, deviceId)
        intent.putExtra(HeadphoneIpcContract.EXTRA_GENERATION_ID, generationId)
        intent.putExtra(HeadphoneIpcContract.EXTRA_VENDOR_ID, vendorId)
    }

    internal fun intentIdentifier(): String =
        listOf(hostInstanceId, deviceId, generationId.toString(), vendorId.orEmpty())
            .joinToString("") { "${it.length}:$it" }

    companion object {
        internal fun readFrom(intent: Intent): HeadphoneCommandTarget? = runCatching {
            HeadphoneCommandTarget(
                intent.getStringExtra(HeadphoneIpcContract.EXTRA_HOST_INSTANCE_ID) ?: return null,
                intent.getStringExtra(HeadphoneIpcContract.EXTRA_DEVICE_ID) ?: return null,
                intent.getLongExtra(HeadphoneIpcContract.EXTRA_GENERATION_ID, -1L),
                intent.getStringExtra(HeadphoneIpcContract.EXTRA_VENDOR_ID),
            )
        }.getOrNull()
    }
}

fun HeadphoneSnapshotPayload.commandTarget() =
    HeadphoneCommandTarget(hostInstanceId, deviceId, generationId, vendorId)
