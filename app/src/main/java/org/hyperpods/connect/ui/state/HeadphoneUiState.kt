package org.hyperpods.connect.ui.state

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.hyperpods.connect.ipc.BatteryPayload
import org.hyperpods.connect.ipc.CapabilityPayload
import org.hyperpods.connect.ipc.FeatureValuePayload
import org.hyperpods.connect.ipc.ExtensionCapabilityPayload
import org.hyperpods.connect.ipc.HeadphoneCommandTarget
import org.hyperpods.connect.ipc.HeadphoneSnapshotPayload
import org.hyperpods.connect.ipc.IpcConnectionState
import org.hyperpods.connect.ipc.OperationPayload
import moe.chenxy.headphones.core.feature.EqualizerCurve
import moe.chenxy.headphones.core.feature.EqualizerCurveSpec
import moe.chenxy.headphones.core.feature.FeatureId

enum class UiConnectionState { DISCONNECTED, CONNECTING, CONNECTED, ERROR }

enum class UiOperationStatus { PENDING, CONFIRMED, TIMED_OUT, FAILED, CANCELLED }

data class UiFeatureOption(
    val value: String,
    val label: String,
)

data class UiOperation(
    val requestId: String,
    val featureId: String?,
    val status: UiOperationStatus,
    val phase: String,
    val failure: String?,
    val detail: String?,
    val operationKind: String? = null,
    val extensionId: String? = null,
)

data class UiFeatureState(
    val id: String,
    val readable: Boolean,
    val writable: Boolean,
    val confirmed: String?,
    val pending: String?,
    val stale: Boolean,
    val options: List<UiFeatureOption>,
    val operation: UiOperation?,
) {
    val visible: Boolean get() = readable
    val displayed: String? get() = pending ?: confirmed
    val readOnly: Boolean get() = visible && !writable
}

data class UiEqualizerCurveState(
    val confirmed: EqualizerCurve?,
    val pending: EqualizerCurve?,
    val spec: EqualizerCurveSpec,
    val stale: Boolean,
) {
    val displayed: EqualizerCurve? get() = pending ?: confirmed
    val writable: Boolean get() = spec.writableSlotIds.isNotEmpty()
}

data class HeadphoneUiState(
    val hostInstanceId: String? = null,
    val deviceId: String? = null,
    val generationId: Long = -1,
    val emittedAtMillis: Long = -1,
    val vendorId: String? = null,
    val address: String? = null,
    val memberAddresses: Set<String> = emptySet(),
    val title: String = "",
    val connection: UiConnectionState = UiConnectionState.DISCONNECTED,
    val topology: String? = null,
    val firmware: String? = null,
    val deviceColorId: String? = null,
    val compatibility: String? = null,
    val batteries: Map<String, BatteryPayload> = emptyMap(),
    val wearing: Map<String, String> = emptyMap(),
    val noiseControlActiveMode: String? = null,
    val features: Map<String, UiFeatureState> = emptyMap(),
    val equalizerCurve: UiEqualizerCurveState? = null,
    val lastOperation: UiOperation? = null,
    val extensions: Map<String, FeatureValuePayload> = emptyMap(),
    val extensionCapabilities: Map<String, ExtensionCapabilityPayload> = emptyMap(),
) {
    val connected: Boolean get() = connection == UiConnectionState.CONNECTED
    val batteryDisplayTopology: String?
        get() = if ("SINGLE" in batteries) "SINGLE_BATTERY" else topology

    fun commandTarget(): HeadphoneCommandTarget? {
        val host = hostInstanceId?.takeIf(String::isNotBlank) ?: return null
        val device = deviceId?.takeIf(String::isNotBlank) ?: return null
        if (generationId <= 0) return null
        return HeadphoneCommandTarget(host, device, generationId, vendorId)
    }

    fun feature(id: String): UiFeatureState? = features[id]?.takeIf(UiFeatureState::visible)

    fun supportsAddress(value: String?): Boolean =
        value != null &&
            (address?.equals(value, ignoreCase = true) == true || memberAddresses.any {
                it.equals(value, ignoreCase = true)
            })
}

class HeadphoneUiStateStore {
    private val mutableState = MutableStateFlow(HeadphoneUiState())
    val state: StateFlow<HeadphoneUiState> = mutableState.asStateFlow()

    fun accept(snapshot: HeadphoneSnapshotPayload): Boolean {
        val current = mutableState.value
        if (
            current.hostInstanceId == snapshot.hostInstanceId &&
            (
                snapshot.generationId < current.generationId ||
                    (
                        snapshot.generationId == current.generationId &&
                            snapshot.emittedAtMillis <= current.emittedAtMillis
                        )
                )
        ) return false

        val operation = snapshot.operation
            ?.takeUnless { it.phase == "REFRESH_COMPLETED" }
            ?.toUiOperation()
        val capabilities = snapshot.capabilities
            .filter { capability -> FeatureId.entries.any { it.name == capability.featureId } }
            .associateBy(CapabilityPayload::featureId)
        val equalizerCurveSpec = capabilities["EQUALIZER"]?.equalizerCurveSpec?.toDomain()
        val features = capabilities.mapValues { (id, capability) ->
            val value = snapshot.features[id] ?: FeatureValuePayload(
                confirmed = null,
                pending = null,
                stale = false,
                source = null,
            )
            capability.toUiFeature(
                value,
                operation?.takeIf { it.featureId == id },
            )
        }
        mutableState.value = HeadphoneUiState(
            hostInstanceId = snapshot.hostInstanceId,
            deviceId = snapshot.deviceId,
            generationId = snapshot.generationId,
            emittedAtMillis = snapshot.emittedAtMillis,
            vendorId = snapshot.vendorId,
            address = snapshot.primaryAddress,
            memberAddresses = snapshot.memberAddresses,
            title = snapshot.deviceName.orEmpty(),
            connection = snapshot.toConnectionState(),
            topology = snapshot.topology,
            firmware = snapshot.firmware,
            deviceColorId = snapshot.deviceColorId,
            compatibility = snapshot.compatibility,
            batteries = snapshot.batteries.associateBy(BatteryPayload::component),
            wearing = snapshot.wearing,
            noiseControlActiveMode = snapshot.noiseControlActiveMode,
            features = features,
            equalizerCurve = equalizerCurveSpec?.let { spec ->
                UiEqualizerCurveState(
                    confirmed = snapshot.equalizerCurve?.confirmed?.toDomain(),
                    pending = snapshot.equalizerCurve?.pending?.toDomain(),
                    spec = spec,
                    stale = snapshot.equalizerCurve?.stale ?: false,
                )
            },
            lastOperation = operation,
            extensions = snapshot.extensions,
            extensionCapabilities = snapshot.extensionCapabilities,
        )
        return true
    }

    fun clear() {
        mutableState.value = HeadphoneUiState()
    }
}

object HeadphoneUiStore {
    private val store = HeadphoneUiStateStore()
    val state: StateFlow<HeadphoneUiState> get() = store.state

    fun accept(snapshot: HeadphoneSnapshotPayload): Boolean = store.accept(snapshot)

    fun clear() = store.clear()

    fun supports(address: String?): Boolean = state.value.supportsAddress(address)
}

private fun HeadphoneSnapshotPayload.toConnectionState(): UiConnectionState = when {
    connection == IpcConnectionState.IDLE -> UiConnectionState.DISCONNECTED
    connection == IpcConnectionState.FAILED -> UiConnectionState.ERROR
    connection == IpcConnectionState.READY && protocolReady -> UiConnectionState.CONNECTED
    else -> UiConnectionState.CONNECTING
}

private fun CapabilityPayload.toUiFeature(
    value: FeatureValuePayload,
    operation: UiOperation?,
): UiFeatureState {
    val readable = canRead && evidence != "REFUTED"
    val writable = canWrite && evidence in setOf("ADVERTISED", "VERIFIED")
    return UiFeatureState(
        id = featureId,
        readable = readable,
        writable = writable,
        confirmed = value.confirmed,
        pending = value.pending,
        stale = value.stale,
        options = allowedValues.map { option ->
            UiFeatureOption(option, valueLabels[option] ?: option.humanize())
        },
        operation = operation,
    )
}

private fun OperationPayload.toUiOperation(): UiOperation = UiOperation(
    requestId = requestId,
    featureId = featureId,
    status = when (phase) {
        "STATE_CONFIRMED", "READ_BACK_CONFIRMED" -> UiOperationStatus.CONFIRMED
        "TIMED_OUT" -> UiOperationStatus.TIMED_OUT
        "FAILED" -> UiOperationStatus.FAILED
        "CANCELLED" -> UiOperationStatus.CANCELLED
        else -> UiOperationStatus.PENDING
    },
    phase = phase,
    failure = failure,
    detail = detail,
    operationKind = operationKind,
    extensionId = extensionId,
)

private fun String.humanize(): String =
    substringAfterLast(':').lowercase().replace('_', ' ')
        .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
