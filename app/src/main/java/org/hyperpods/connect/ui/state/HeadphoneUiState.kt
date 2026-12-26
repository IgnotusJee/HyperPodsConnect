package org.hyperpods.connect.ui.state

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.hyperpods.connect.ipc.BatteryPayload
import org.hyperpods.connect.ipc.CapabilityPayload
import org.hyperpods.connect.ipc.FeatureValuePayload
import org.hyperpods.connect.ipc.ExtensionCapabilityPayload
import org.hyperpods.connect.ipc.HeadphoneCommandTarget
import org.hyperpods.connect.ipc.HeadphoneCommandClient
import org.hyperpods.connect.ipc.HeadphoneSnapshotPayload
import org.hyperpods.connect.ipc.IpcConnectionState
import org.hyperpods.connect.ipc.OperationPayload
import org.hyperpods.connect.ipc.commandTarget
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
    val snapshotRevision: Long = -1,
    val ownershipVerified: Boolean = false,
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
        return if (ownershipVerified) readyTarget() else null
    }

    internal fun readyTarget(): HeadphoneCommandTarget? {
        if (!connected) return null
        val host = hostInstanceId?.takeIf(String::isNotBlank) ?: return null
        val device = deviceId?.takeIf(String::isNotBlank) ?: return null
        if (generationId <= 0) return null
        return HeadphoneCommandTarget(host, device, generationId, vendorId).takeIf { it.isValid }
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

    private data class Resync(val requestId: String, val deadline: Long)
    private var pending: Resync? = null
    private var foreignResync = false
    private val retiredHosts = mutableSetOf<String>()
    private val observedRevisions = mutableMapOf<String, Long>()
    private var deferredResult: OperationPayload? = null
    private val mutableSelection = MutableStateFlow<HeadphoneCommandClient.Selection?>(null)
    internal val selection = mutableSelection.asStateFlow()
    private val mutableSelectionRejected = MutableStateFlow(false)
    internal val selectionRejected = mutableSelectionRejected.asStateFlow()

    @Synchronized
    internal fun beginSelection(selection: HeadphoneCommandClient.Selection) {
        mutableSelectionRejected.value = false
        mutableSelection.value = selection
    }

    @Synchronized
    internal fun finishSelection(requestId: String, target: HeadphoneCommandTarget, rejected: Boolean = false): Boolean {
        val selection = mutableSelection.value ?: return false
        if (selection.requestId != requestId || selection.target != target) return false
        mutableSelection.value = null
        mutableSelectionRejected.value = rejected
        return true
    }

    internal fun dismissSelectionError() {
        mutableSelectionRejected.value = false
    }

    @Synchronized
    fun requestResync(requestId: String, deadline: Long, now: Long): Boolean {
        pending?.let {
            if (now < it.deadline) return false
            invalidateOwnership()
        }
        pending = Resync(requestId, deadline)
        return true
    }

    @Synchronized
    fun expireResync(requestId: String, now: Long): Boolean {
        val request = pending ?: return false
        if (requestId != request.requestId || now < request.deadline) return false
        pending = null
        invalidateOwnership()
        return true
    }

    @Synchronized
    fun receive(snapshot: HeadphoneSnapshotPayload, requestId: String?, now: Long): SnapshotReceipt {
        val current = mutableState.value
        val host = snapshot.hostInstanceId
        if (host in retiredHosts) return SnapshotReceipt.IGNORED
        val matched = pending?.let { it.requestId == requestId && now < it.deadline } == true
        if (requestId != null && !matched) return SnapshotReceipt.IGNORED
        if (host != current.hostInstanceId) {
            if (!matched) {
                if (current.hostInstanceId != null && !foreignResync) {
                    pending = null
                    foreignResync = true
                }
                observedRevisions[host] = maxOf(observedRevisions[host] ?: -1, snapshot.snapshotRevision)
                invalidateOwnership()
                return SnapshotReceipt.RESYNC
            }
            current.hostInstanceId?.let(retiredHosts::add)
            deferredResult = null
        } else {
            if (snapshot.snapshotRevision < current.snapshotRevision) {
                if (!matched) return SnapshotReceipt.IGNORED
                pending = null
                if (!current.ownershipVerified) return SnapshotReceipt.RESYNC
                foreignResync = false
                observedRevisions.remove(host)
                return SnapshotReceipt.ACKNOWLEDGED
            }
            if (snapshot.generationId < current.generationId ||
                (snapshot.generationId == current.generationId && snapshot.deviceId != current.deviceId.orEmpty()) ||
                (snapshot.snapshotRevision == current.snapshotRevision && snapshot.generationId != current.generationId)
            ) return SnapshotReceipt.IGNORED
            if (snapshot.snapshotRevision == current.snapshotRevision) {
                if (!matched) return SnapshotReceipt.IGNORED
                pending = null
                foreignResync = false
                val needsFollowUp = needsFollowUp(snapshot)
                mutableState.value = restoreResult(current.copy(ownershipVerified = true))
                return if (needsFollowUp) SnapshotReceipt.RESYNC else SnapshotReceipt.ACKNOWLEDGED
            }
        }
        // A startup reply may have been sent before the other observed host took over.
        val observedForeignAtStartup = matched && current.hostInstanceId == null &&
            observedRevisions.keys.any { it != host }
        if (matched) {
            pending = null
            foreignResync = observedForeignAtStartup
        }
        val followUp = matched && (observedForeignAtStartup || needsFollowUp(snapshot))
        project(snapshot, (matched || current.ownershipVerified) && !observedForeignAtStartup)
        return if (followUp) SnapshotReceipt.APPLIED_RESYNC else SnapshotReceipt.APPLIED
    }

    private fun needsFollowUp(snapshot: HeadphoneSnapshotPayload): Boolean {
        val observed = observedRevisions[snapshot.hostInstanceId] ?: -1
        observedRevisions.clear()
        if (observed <= snapshot.snapshotRevision) return false
        observedRevisions[snapshot.hostInstanceId] = observed
        return true
    }

    @Synchronized
    internal fun invalidateFromResult(target: HeadphoneCommandTarget, responder: String, invalidated: Boolean): Boolean {
        val current = mutableState.value
        if (responder in retiredHosts || current.hostInstanceId != target.hostInstanceId ||
            (responder == current.hostInstanceId && (!invalidated || current.readyTarget() != target))
        ) return false
        if (current.ownershipVerified || responder != current.hostInstanceId && !foreignResync) pending = null
        if (responder != current.hostInstanceId) foreignResync = true
        invalidateOwnership()
        return true
    }

    @Synchronized
    fun acceptResult(target: HeadphoneCommandTarget, operation: OperationPayload) {
        val current = mutableState.value
        if (current.readyTarget() != target || operation.phase == "REFRESH_COMPLETED") return
        if (operation.phase != "QUEUED" && current.lastOperation?.requestId != operation.requestId) return
        if (!current.ownershipVerified) {
            if (operation.phase != "QUEUED") deferredResult = operation
            return
        }
        mutableState.value = current.withResult(operation)
    }

    private fun restoreResult(state: HeadphoneUiState): HeadphoneUiState {
        if (!state.ownershipVerified) return state
        val operation = deferredResult.also { deferredResult = null } ?: return state
        return if (state.lastOperation?.requestId == operation.requestId) state.withResult(operation) else state
    }

    private fun HeadphoneUiState.withResult(operation: OperationPayload): HeadphoneUiState {
        val result = operation.toUiOperation()
        return copy(lastOperation = result, features = features.mapValues { (id, feature) ->
            feature.copy(operation = result.takeIf { it.featureId == id })
        })
    }

    private fun invalidateOwnership() {
        if (mutableState.value.hostInstanceId != null) mutableSelection.value = null
        mutableState.value = mutableState.value.copy(ownershipVerified = false)
    }

    private fun project(snapshot: HeadphoneSnapshotPayload, ownershipVerified: Boolean) {
        val current = mutableState.value
        val changed = snapshot.deviceId != current.deviceId.orEmpty() || snapshot.generationId != current.generationId
        val replaced = current.hostInstanceId != null && snapshot.hostInstanceId != current.hostInstanceId
        if (changed || replaced) mutableSelectionRejected.value = false
        val selection = mutableSelection.value
        if (selection != null) {
            val selected = snapshot.deviceId == selection.target.deviceId
            val otherDevice = changed && !selected && (current.hostInstanceId != null || snapshot.deviceId.isNotEmpty())
            val lostPreviousTarget = !selected && current.commandTarget() != null && !snapshot.protocolReady
            if (replaced || otherDevice || lostPreviousTarget ||
                selected && snapshot.connection in terminalSelections
            ) {
                finishSelection(selection.requestId, selection.target, selected && snapshot.connection == IpcConnectionState.FAILED)
            }
        }
        if (current.readyTarget() != snapshot.takeIf { it.protocolReady }?.commandTarget()) deferredResult = null
        val operation = snapshot.operation
            ?.takeUnless { it.phase == "REFRESH_COMPLETED" }
            ?.toUiOperation()
            ?: current.lastOperation?.takeIf {
                current.hostInstanceId == snapshot.hostInstanceId &&
                    current.deviceId == snapshot.deviceId && current.generationId == snapshot.generationId &&
                    snapshot.connection == IpcConnectionState.READY
            }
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
        mutableState.value = restoreResult(HeadphoneUiState(
            hostInstanceId = snapshot.hostInstanceId,
            deviceId = snapshot.deviceId.ifEmpty { null },
            generationId = snapshot.generationId,
            emittedAtMillis = snapshot.emittedAtMillis,
            snapshotRevision = snapshot.snapshotRevision,
            ownershipVerified = ownershipVerified,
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
        ))
    }

    @Synchronized
    fun clear() {
        pending = null
        foreignResync = false
        retiredHosts.clear()
        observedRevisions.clear()
        deferredResult = null
        mutableSelection.value = null
        mutableSelectionRejected.value = false
        mutableState.value = HeadphoneUiState()
    }

    private companion object {
        val terminalSelections = setOf(IpcConnectionState.READY, IpcConnectionState.FAILED, IpcConnectionState.IDLE)
    }
}

enum class SnapshotReceipt { APPLIED, APPLIED_RESYNC, ACKNOWLEDGED, RESYNC, IGNORED }

object HeadphoneUiStore {
    internal val store = HeadphoneUiStateStore()
    val state: StateFlow<HeadphoneUiState> get() = store.state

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
