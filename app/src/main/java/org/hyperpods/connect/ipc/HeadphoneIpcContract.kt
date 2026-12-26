package org.hyperpods.connect.ipc

import android.content.Intent
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.Json
import moe.chenxy.headphones.core.feature.BatteryComponent
import moe.chenxy.headphones.core.feature.CompatibilityLevel
import moe.chenxy.headphones.core.feature.canExposeState
import moe.chenxy.headphones.core.feature.EqualizerPreset
import moe.chenxy.headphones.core.feature.EqualizerBandKind
import moe.chenxy.headphones.core.feature.EqualizerBandSpec
import moe.chenxy.headphones.core.feature.EqualizerCurve
import moe.chenxy.headphones.core.feature.EqualizerCurveSpec
import moe.chenxy.headphones.core.feature.EvidenceLevel
import moe.chenxy.headphones.core.feature.ExtensionFeatureCapability
import moe.chenxy.headphones.core.feature.ExtensionFeatureId
import moe.chenxy.headphones.core.feature.ExtensionPayloadLimits
import moe.chenxy.headphones.core.feature.FeatureValue
import moe.chenxy.headphones.core.feature.ValueSource
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.feature.NoiseControlMode
import moe.chenxy.headphones.core.feature.normalizedAllowedValues
import moe.chenxy.headphones.core.feature.SpatialAudioMode
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.core.session.SessionState
import moe.chenxy.headphones.engine.HeadphoneSnapshot

object HeadphoneIpcContract {
    const val VERSION = 3
    const val BLUETOOTH_HOST_PACKAGE = "com.android.bluetooth"
    const val MODULE_PACKAGE = "org.hyperpods.connect"
    const val MILINK_PACKAGE = "com.milink.service"
    const val XIAOMI_BLUETOOTH_PACKAGE = "com.xiaomi.bluetooth"
    const val SETTINGS_PACKAGE = "com.android.settings"
    const val ACTION_HEADPHONE_COMMAND = "org.hyperpods.connect.action.HEADPHONE_COMMAND_V3"
    const val ACTION_HEADPHONE_EVENT = "org.hyperpods.connect.action.HEADPHONE_EVENT_V3"

    const val EXTRA_CONTRACT_VERSION = "contract_version"
    const val EXTRA_REQUEST_ID = "request_id"
    const val EXTRA_HOST_INSTANCE_ID = "host_instance_id"
    const val EXTRA_GENERATION_ID = "generation_id"
    const val EXTRA_DEVICE_ID = "device_id"
    const val EXTRA_VENDOR_ID = "vendor_id"
    const val EXTRA_TYPE = "type"
    const val EXTRA_PAYLOAD_JSON = "payload_json"
    const val EXTRA_TIMESTAMP = "timestamp"

    const val TYPE_CONNECT_DEVICE = "connect_device"
    const val TYPE_DISCONNECT_DEVICE = "disconnect_device"
    const val TYPE_REQUEST_COMMAND_RESULT = "request_command_result"
    private const val TYPE_COMMAND_RESULT = "command_result"
    const val TYPE_REQUEST_SNAPSHOT = "request_snapshot"
    const val TYPE_REFRESH_ALL = "refresh_all"
    const val TYPE_REFRESH_FEATURE = "refresh_feature"
    const val TYPE_SET_NOISE_CONTROL = "set_noise_control"
    const val TYPE_SET_AMBIENT_SOUND_LEVEL = "set_ambient_sound_level"
    const val TYPE_SET_TRANSPARENCY_VOCAL_ENHANCEMENT =
        "set_transparency_vocal_enhancement"
    const val TYPE_SET_EQUALIZER = "set_equalizer"
    const val TYPE_SET_EQUALIZER_CURVE = "set_equalizer_curve"
    const val TYPE_RENAME_EQUALIZER_PRESET = "rename_equalizer_preset"
    const val TYPE_DELETE_EQUALIZER_PRESET = "delete_equalizer_preset"
    const val TYPE_SET_LOW_LATENCY = "set_low_latency"
    const val TYPE_SET_SPATIAL_AUDIO = "set_spatial_audio"
    const val TYPE_SET_SPATIAL_SOUND_SWITCH = "set_spatial_sound_switch"
    const val TYPE_SET_DUAL_DEVICE = "set_dual_device"
    const val TYPE_SET_EXTENSION = "set_extension"
    const val TYPE_SNAPSHOT = "snapshot"

    val eventTargets = listOf(
        MODULE_PACKAGE,
        MILINK_PACKAGE,
        XIAOMI_BLUETOOTH_PACKAGE,
        SETTINGS_PACKAGE,
    )

    val trustedClientPackages: Set<String> = eventTargets.toSet()

    fun commandIntent(
        command: IpcCommandPayload,
        requestId: String = UUID.randomUUID().toString(),
        target: HeadphoneCommandTarget? = null,
        targetPackage: String = BLUETOOTH_HOST_PACKAGE,
        timestamp: Long = System.currentTimeMillis(),
    ): Intent = Intent(ACTION_HEADPHONE_COMMAND).apply {
        setPackage(targetPackage)
        putExtra(EXTRA_CONTRACT_VERSION, VERSION)
        putExtra(EXTRA_REQUEST_ID, requestId)
        require(IpcCommandValidator.validEnvelope(command, requestId, target))
        if (target != null) {
            target.writeTo(this)
        }
        putExtra(EXTRA_TYPE, command.type)
        putExtra(EXTRA_PAYLOAD_JSON, HeadphoneIpcCodec.encodeCommand(command))
        putExtra(EXTRA_TIMESTAMP, timestamp)
        addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
    }

    fun eventIntent(
        snapshot: HeadphoneSnapshotPayload,
        requestId: String?,
        targetPackage: String,
        timestamp: Long = System.currentTimeMillis(),
    ): Intent = Intent(ACTION_HEADPHONE_EVENT).apply {
        setPackage(targetPackage)
        putExtra(EXTRA_CONTRACT_VERSION, VERSION)
        putExtra(EXTRA_REQUEST_ID, requestId)
        putExtra(EXTRA_DEVICE_ID, snapshot.deviceId)
        putExtra(EXTRA_VENDOR_ID, snapshot.vendorId)
        putExtra(EXTRA_TYPE, TYPE_SNAPSHOT)
        putExtra(EXTRA_PAYLOAD_JSON, HeadphoneIpcCodec.encodeSnapshot(snapshot))
        putExtra(EXTRA_TIMESTAMP, timestamp)
        addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
    }

    fun decodeCommand(intent: Intent): IpcCommandEnvelope? {
        if (
            intent.action != ACTION_HEADPHONE_COMMAND ||
            intent.getIntExtra(EXTRA_CONTRACT_VERSION, -1) != VERSION
        ) return null
        val requestId = intent.getStringExtra(EXTRA_REQUEST_ID)?.takeIf(IpcCommandValidator::validRequestId)
            ?: return null
        val payload = intent.getStringExtra(EXTRA_PAYLOAD_JSON)
            ?.let(HeadphoneIpcCodec::decodeCommand)
            ?: return null
        if (intent.getStringExtra(EXTRA_TYPE) != payload.type) return null
        val target = if (payload.type == TYPE_REQUEST_SNAPSHOT) {
            if (intent.hasExtra(EXTRA_HOST_INSTANCE_ID) || intent.hasExtra(EXTRA_DEVICE_ID) ||
                intent.hasExtra(EXTRA_GENERATION_ID) || intent.hasExtra(EXTRA_VENDOR_ID)
            ) return null
            null
        }
            else HeadphoneCommandTarget.readFrom(intent) ?: return null
        if (!IpcCommandValidator.validEnvelope(payload, requestId, target)) return null
        return IpcCommandEnvelope(
            requestId = requestId,
            target = target,
            timestamp = intent.getLongExtra(EXTRA_TIMESTAMP, 0),
            payload = payload,
        )
    }

    internal fun commandResultIntent(result: CommandResultReply, targetPackage: String): Intent =
        Intent(ACTION_HEADPHONE_EVENT).apply {
            setPackage(targetPackage)
            putExtra(EXTRA_CONTRACT_VERSION, VERSION)
            putExtra(EXTRA_TYPE, TYPE_COMMAND_RESULT)
            putExtra(EXTRA_PAYLOAD_JSON, HeadphoneIpcCodec.encodeResult(result))
        }

    internal fun decodeCommandResult(intent: Intent): CommandResultReply? {
        if (intent.action != ACTION_HEADPHONE_EVENT ||
            intent.getIntExtra(EXTRA_CONTRACT_VERSION, -1) != VERSION ||
            intent.getStringExtra(EXTRA_TYPE) != TYPE_COMMAND_RESULT
        ) return null
        return intent.getStringExtra(EXTRA_PAYLOAD_JSON)?.let(HeadphoneIpcCodec::decodeResult)
    }

    fun decodeSnapshot(intent: Intent): HeadphoneSnapshotPayload? {
        if (
            intent.action != ACTION_HEADPHONE_EVENT ||
            intent.getIntExtra(EXTRA_CONTRACT_VERSION, -1) != VERSION ||
            intent.getStringExtra(EXTRA_TYPE) != TYPE_SNAPSHOT
        ) return null
        return intent.getStringExtra(EXTRA_PAYLOAD_JSON)
            ?.let(HeadphoneIpcCodec::decodeSnapshot)
            ?.takeIf {
                it.contractVersion == VERSION &&
                    it.hostInstanceId.isNotBlank() &&
                    (if (it.generationId == 0L) {
                        it == HeadphoneSnapshotPayload.coldIdle(it.hostInstanceId, it.emittedAtMillis)
                    } else it.generationId > 0 && it.deviceId.isNotBlank() && it.snapshotRevision > 0)
            }
    }
}

@Serializable
enum class IpcConnectionState {
    @SerialName("IDLE")
    IDLE,
    @SerialName("DETECTING")
    DETECTING,
    @SerialName("TRANSPORT_CONNECTING")
    TRANSPORT_CONNECTING,
    @SerialName("PROTOCOL_HANDSHAKING")
    PROTOCOL_HANDSHAKING,
    @SerialName("LOADING_CAPABILITIES")
    LOADING_CAPABILITIES,
    @SerialName("SYNCHRONIZING_STATE")
    SYNCHRONIZING_STATE,
    @SerialName("READY")
    READY,
    @SerialName("RECONNECTING")
    RECONNECTING,
    @SerialName("DISCONNECTING")
    DISCONNECTING,
    @SerialName("FAILED")
    FAILED,
}

@Serializable
data class IpcCommandPayload(
    val type: String,
    val value: String? = null,
    val curve: EqualizerCurvePayload? = null,
    val name: String? = null,
    val extensionId: String? = null,
    val extensionVersion: Int? = null,
    val originalRequestId: String? = null,
) {
    fun toFeatureCommand(): FeatureCommand? = when (type) {
        HeadphoneIpcContract.TYPE_SET_EXTENSION -> runCatching {
            FeatureCommand.SetExtension(
                ExtensionFeatureId(requireNotNull(extensionId)),
                requireNotNull(extensionVersion),
                requireNotNull(value),
            )
        }.getOrNull()
        HeadphoneIpcContract.TYPE_REFRESH_ALL -> FeatureCommand.RefreshAll
        HeadphoneIpcContract.TYPE_REFRESH_FEATURE ->
            value?.let { runCatching { FeatureId.valueOf(it) }.getOrNull() }
                ?.let(FeatureCommand::Refresh)
        HeadphoneIpcContract.TYPE_SET_NOISE_CONTROL ->
            value?.let { runCatching { NoiseControlMode.valueOf(it) }.getOrNull() }
                ?.let(FeatureCommand::SetNoiseControl)
        HeadphoneIpcContract.TYPE_SET_AMBIENT_SOUND_LEVEL ->
            value?.toIntOrNull()?.let(FeatureCommand::SetAmbientSoundLevel)
        HeadphoneIpcContract.TYPE_SET_TRANSPARENCY_VOCAL_ENHANCEMENT ->
            value?.toBooleanStrictOrNull()
                ?.let(FeatureCommand::SetTransparencyVocalEnhancement)
        HeadphoneIpcContract.TYPE_SET_EQUALIZER ->
            value?.takeIf(String::isNotBlank)
                ?.let(::EqualizerPreset)
                ?.let(FeatureCommand::SetEqualizerPreset)
        HeadphoneIpcContract.TYPE_SET_EQUALIZER_CURVE ->
            curve?.toDomain()?.let(FeatureCommand::SetEqualizerCurve)
        HeadphoneIpcContract.TYPE_RENAME_EQUALIZER_PRESET ->
            value?.takeIf(String::isNotBlank)?.let { presetId ->
                name?.trim()?.takeIf(String::isNotBlank)
                    ?.let { displayName -> EqualizerPreset(presetId, displayName) }
                    ?.let(FeatureCommand::RenameEqualizerPreset)
            }
        HeadphoneIpcContract.TYPE_DELETE_EQUALIZER_PRESET ->
            value?.takeIf(String::isNotBlank)?.let(FeatureCommand::DeleteEqualizerPreset)
        HeadphoneIpcContract.TYPE_SET_LOW_LATENCY ->
            value?.toBooleanStrictOrNull()?.let(FeatureCommand::SetLowLatency)
        HeadphoneIpcContract.TYPE_SET_SPATIAL_AUDIO ->
            value?.let { runCatching { SpatialAudioMode.valueOf(it) }.getOrNull() }
                ?.let(FeatureCommand::SetSpatialAudio)
        HeadphoneIpcContract.TYPE_SET_SPATIAL_SOUND_SWITCH ->
            value?.toBooleanStrictOrNull()?.let(FeatureCommand::SetSpatialSoundSwitch)
        HeadphoneIpcContract.TYPE_SET_DUAL_DEVICE ->
            value?.toBooleanStrictOrNull()?.let(FeatureCommand::SetDualDeviceConnection)
        else -> null
    }

    companion object {
        fun from(command: FeatureCommand): IpcCommandPayload = when (command) {
            is FeatureCommand.SetExtension -> IpcCommandPayload(
                type = HeadphoneIpcContract.TYPE_SET_EXTENSION,
                value = command.value,
                extensionId = command.id.value,
                extensionVersion = command.version,
            )
            FeatureCommand.RefreshAll ->
                IpcCommandPayload(HeadphoneIpcContract.TYPE_REFRESH_ALL)
            is FeatureCommand.Refresh ->
                IpcCommandPayload(HeadphoneIpcContract.TYPE_REFRESH_FEATURE, command.featureId.name)
            is FeatureCommand.SetNoiseControl ->
                IpcCommandPayload(HeadphoneIpcContract.TYPE_SET_NOISE_CONTROL, command.mode.name)
            is FeatureCommand.SetAmbientSoundLevel ->
                IpcCommandPayload(
                    HeadphoneIpcContract.TYPE_SET_AMBIENT_SOUND_LEVEL,
                    command.level.toString(),
                )
            is FeatureCommand.SetTransparencyVocalEnhancement ->
                IpcCommandPayload(
                    HeadphoneIpcContract.TYPE_SET_TRANSPARENCY_VOCAL_ENHANCEMENT,
                    command.enabled.toString(),
                )
            is FeatureCommand.SetEqualizerPreset ->
                IpcCommandPayload(HeadphoneIpcContract.TYPE_SET_EQUALIZER, command.preset.id)
            is FeatureCommand.SetEqualizerCurve ->
                IpcCommandPayload(
                    type = HeadphoneIpcContract.TYPE_SET_EQUALIZER_CURVE,
                    curve = EqualizerCurvePayload.from(command.curve),
                )
            is FeatureCommand.RenameEqualizerPreset ->
                IpcCommandPayload(
                    type = HeadphoneIpcContract.TYPE_RENAME_EQUALIZER_PRESET,
                    value = command.preset.id,
                    name = command.preset.displayName,
                )
            is FeatureCommand.DeleteEqualizerPreset ->
                IpcCommandPayload(
                    type = HeadphoneIpcContract.TYPE_DELETE_EQUALIZER_PRESET,
                    value = command.presetId,
                )
            is FeatureCommand.SetLowLatency ->
                IpcCommandPayload(HeadphoneIpcContract.TYPE_SET_LOW_LATENCY, command.enabled.toString())
            is FeatureCommand.SetSpatialAudio ->
                IpcCommandPayload(HeadphoneIpcContract.TYPE_SET_SPATIAL_AUDIO, command.mode.name)
            is FeatureCommand.SetSpatialSoundSwitch ->
                IpcCommandPayload(
                    HeadphoneIpcContract.TYPE_SET_SPATIAL_SOUND_SWITCH,
                    command.enabled.toString(),
                )
            is FeatureCommand.SetDualDeviceConnection ->
                IpcCommandPayload(HeadphoneIpcContract.TYPE_SET_DUAL_DEVICE, command.enabled.toString())
        }
    }
}

data class IpcCommandEnvelope(
    val requestId: String,
    val target: HeadphoneCommandTarget?,
    val timestamp: Long,
    val payload: IpcCommandPayload,
)

@Serializable
data class HeadphoneSnapshotPayload(
    val contractVersion: Int = HeadphoneIpcContract.VERSION,
    val hostInstanceId: String,
    val deviceId: String,
    val generationId: Long,
    val vendorId: String?,
    val primaryAddress: String?,
    val memberAddresses: Set<String> = emptySet(),
    val groupId: String? = null,
    val deviceName: String?,
    val connection: IpcConnectionState,
    val protocolReady: Boolean,
    val transport: String?,
    val topology: String? = null,
    val firmware: String?,
    val compatibility: String?,
    val protocolName: String? = null,
    val protocolVersion: String? = null,
    val commandTable: String? = null,
    val deviceColorId: String? = null,
    val batteries: List<BatteryPayload>,
    val wearing: Map<String, String>,
    val noiseControlActiveMode: String? = null,
    val features: Map<String, FeatureValuePayload>,
    val capabilities: List<CapabilityPayload>,
    val equalizerCurve: EqualizerCurveValuePayload? = null,
    val operation: OperationPayload?,
    val emittedAtMillis: Long,
    val snapshotRevision: Long = 0,
    val extensions: Map<String, FeatureValuePayload> = emptyMap(),
    val extensionCapabilities: Map<String, ExtensionCapabilityPayload> = emptyMap(),
) {
    companion object {
        fun coldIdle(hostInstanceId: String, emittedAtMillis: Long) = HeadphoneSnapshotPayload(
            hostInstanceId = hostInstanceId,
            deviceId = "",
            generationId = 0,
            vendorId = null,
            primaryAddress = null,
            deviceName = null,
            connection = IpcConnectionState.IDLE,
            protocolReady = false,
            transport = null,
            firmware = null,
            compatibility = null,
            batteries = emptyList(),
            wearing = emptyMap(),
            features = emptyMap(),
            capabilities = emptyList(),
            operation = null,
            emittedAtMillis = emittedAtMillis,
        )

        fun from(snapshot: HeadphoneSnapshot, hostInstanceId: String): HeadphoneSnapshotPayload {
            require(hostInstanceId.isNotBlank()) { "hostInstanceId must not be blank" }
            val profile = snapshot.profile
            val state = snapshot.state
            val mayExposeState = profile?.compatibilityLevel?.canExposeState == true
            fun feature(
                confirmed: Any?,
                pending: Any?,
                stale: Boolean,
                source: Any?,
            ) = FeatureValuePayload(
                confirmed = confirmed?.toString(),
                pending = pending?.toString(),
                stale = stale,
                source = source?.toString(),
            )
            return HeadphoneSnapshotPayload(
                hostInstanceId = hostInstanceId,
                deviceId = snapshot.deviceId.value,
                generationId = snapshot.generationId,
                vendorId = profile?.vendorId?.value,
                primaryAddress = profile?.identity?.primaryAddress,
                memberAddresses = profile?.identity?.memberAddresses.orEmpty(),
                groupId = profile?.identity?.groupId,
                deviceName = profile?.model?.takeIf { mayExposeState },
                connection = snapshot.connection.toIpcConnectionState(),
                protocolReady = snapshot.connection is SessionState.Ready,
                transport = profile?.transport?.name,
                topology = profile?.topology?.name?.takeIf { mayExposeState },
                firmware = (state.firmware ?: profile?.firmware).takeIf { mayExposeState },
                compatibility = profile?.compatibilityLevel?.name,
                protocolName = profile?.protocol?.name,
                protocolVersion = profile?.protocol?.version,
                commandTable = profile?.protocol?.commandTable,
                deviceColorId = state.deviceColorId?.takeIf { mayExposeState },
                batteries = state.batteries.takeIf { mayExposeState }.orEmpty().map { (component, value) ->
                    BatteryPayload(component.name, value.level, value.charging)
                },
                wearing = state.wearing.takeIf { mayExposeState }.orEmpty()
                    .mapKeys { it.key.name }.mapValues { it.value.name },
                noiseControlActiveMode = state.noiseControlActiveMode?.name
                    ?.takeIf { mayExposeState },
                features = if (mayExposeState) mapOf(
                    FeatureId.NOISE_CONTROL.name to feature(
                        state.noiseControl.confirmed?.name,
                        state.noiseControl.pending?.name,
                        state.noiseControl.stale,
                        state.noiseControl.source,
                    ),
                    FeatureId.AMBIENT_SOUND_LEVEL.name to feature(
                        state.ambientSoundLevel.confirmed,
                        state.ambientSoundLevel.pending,
                        state.ambientSoundLevel.stale,
                        state.ambientSoundLevel.source,
                    ),
                    FeatureId.TRANSPARENCY_VOCAL_ENHANCEMENT.name to feature(
                        state.transparencyVocalEnhancement.confirmed,
                        state.transparencyVocalEnhancement.pending,
                        state.transparencyVocalEnhancement.stale,
                        state.transparencyVocalEnhancement.source,
                    ),
                    FeatureId.EQUALIZER.name to feature(
                        state.equalizer.confirmed?.id,
                        state.equalizer.pending?.id,
                        state.equalizer.stale,
                        state.equalizer.source,
                    ),
                    FeatureId.LOW_LATENCY.name to feature(
                        state.lowLatency.confirmed,
                        state.lowLatency.pending,
                        state.lowLatency.stale,
                        state.lowLatency.source,
                    ),
                    FeatureId.SPATIAL_AUDIO.name to feature(
                        state.spatialAudio.confirmed?.name,
                        state.spatialAudio.pending?.name,
                        state.spatialAudio.stale,
                        state.spatialAudio.source,
                    ),
                    FeatureId.SPATIAL_SOUND_SWITCH.name to feature(
                        state.spatialSoundSwitch.confirmed,
                        state.spatialSoundSwitch.pending,
                        state.spatialSoundSwitch.stale,
                        state.spatialSoundSwitch.source,
                    ),
                    FeatureId.DUAL_DEVICE_CONNECTION.name to feature(
                        state.dualDeviceConnection.confirmed,
                        state.dualDeviceConnection.pending,
                        state.dualDeviceConnection.stale,
                        state.dualDeviceConnection.source,
                    ),
                ) else emptyMap(),
                equalizerCurve = state.equalizerCurve.takeIf { mayExposeState }?.let {
                    EqualizerCurveValuePayload(
                        confirmed = it.confirmed?.let(EqualizerCurvePayload::from),
                        pending = it.pending?.let(EqualizerCurvePayload::from),
                        stale = it.stale,
                        source = it.source?.name,
                    )
                },
                capabilities = profile?.features?.values?.takeIf { mayExposeState }?.map {
                    CapabilityPayload(
                        featureId = it.featureId.name,
                        canRead = it.canRead,
                        canWrite = it.canWrite,
                        evidence = it.evidence.name,
                        requiresReadback = it.requiresReadback,
                        allowedValues = it.normalizedAllowedValues().toList(),
                        valueLabels = it.valueLabels,
                        availableOnTransports = it.availableOnTransports
                            .map { transport -> transport.name }.toSet(),
                        equalizerCurveSpec = it.equalizerCurveSpec?.let(
                            EqualizerCurveSpecPayload::from,
                        ),
                        source = it.source,
                    )
                }.orEmpty(),
                extensions = state.extensions.takeIf { mayExposeState }.orEmpty().entries.associate { (id, value) ->
                    id.value to FeatureValuePayload(
                        confirmed = value.confirmed,
                        pending = value.pending,
                        stale = value.stale,
                        source = value.source?.name,
                        updatedAtMillis = value.updatedAtMillis,
                    )
                },
                extensionCapabilities = profile?.extensions?.takeIf { mayExposeState }.orEmpty()
                    .entries.associate { (id, capability) -> id.value to ExtensionCapabilityPayload.from(capability) },
                operation = snapshot.lastOperation?.let {
                    val command = IpcCommandPayload.from(it.command)
                    OperationPayload(
                        requestId = it.requestId.value,
                        featureId = it.command.featureId?.name,
                        operationKind = command.type,
                        extensionId = command.extensionId,
                        phase = it.phase.name,
                        failure = it.failure?.name,
                        detail = it.detail,
                        atMillis = it.atMillis,
                    )
                },
                emittedAtMillis = snapshot.emittedAtMillis,
                snapshotRevision = snapshot.snapshotRevision,
            )
        }
    }
}

private fun SessionState.toIpcConnectionState(): IpcConnectionState = when (this) {
    is SessionState.Idle -> IpcConnectionState.IDLE
    is SessionState.Detecting -> IpcConnectionState.DETECTING
    is SessionState.TransportConnecting -> IpcConnectionState.TRANSPORT_CONNECTING
    is SessionState.ProtocolHandshaking -> IpcConnectionState.PROTOCOL_HANDSHAKING
    is SessionState.LoadingCapabilities -> IpcConnectionState.LOADING_CAPABILITIES
    is SessionState.SynchronizingState -> IpcConnectionState.SYNCHRONIZING_STATE
    is SessionState.Ready -> IpcConnectionState.READY
    is SessionState.Reconnecting -> IpcConnectionState.RECONNECTING
    is SessionState.Disconnecting -> IpcConnectionState.DISCONNECTING
    is SessionState.Failed -> IpcConnectionState.FAILED
}

@Serializable
data class BatteryPayload(
    val component: String,
    val level: Int,
    val charging: Boolean,
)

@Serializable
data class FeatureValuePayload(
    val confirmed: String?,
    val pending: String?,
    val stale: Boolean,
    val source: String?,
    val updatedAtMillis: Long? = null,
) {
    internal fun toExtensionValue() = FeatureValue(
        confirmed = confirmed,
        pending = pending,
        stale = stale,
        source = source?.let(ValueSource::valueOf),
        updatedAtMillis = updatedAtMillis,
    )
}

@Serializable
data class ExtensionCapabilityPayload(
    val version: Int,
    val canRead: Boolean,
    val canWrite: Boolean,
    val evidence: String,
    val allowedValues: List<String> = emptyList(),
) {
    internal fun toDomain(id: ExtensionFeatureId): ExtensionFeatureCapability {
        require(allowedValues.size <= 32 && allowedValues.distinct().size == allowedValues.size)
        return ExtensionFeatureCapability(id, version, canRead, canWrite, EvidenceLevel.valueOf(evidence), allowedValues.toSet())
    }

    companion object {
        fun from(capability: ExtensionFeatureCapability) = ExtensionCapabilityPayload(
            version = capability.version,
            canRead = capability.canRead,
            canWrite = capability.canWrite,
            evidence = capability.evidence.name,
            allowedValues = capability.allowedValues.toList(),
        )
    }
}

@Serializable
data class EqualizerCurvePayload(
    val slotId: String,
    val gains: List<Int>,
) {
    fun toDomain(): EqualizerCurve? = runCatching {
        EqualizerCurve(slotId, gains)
    }.getOrNull()

    companion object {
        fun from(curve: EqualizerCurve) = EqualizerCurvePayload(curve.slotId, curve.gains)
    }
}

@Serializable
data class EqualizerCurveValuePayload(
    val confirmed: EqualizerCurvePayload? = null,
    val pending: EqualizerCurvePayload? = null,
    val stale: Boolean = false,
    val source: String? = null,
)

@Serializable
data class EqualizerBandSpecPayload(
    val id: String,
    val displayName: String,
    val minGain: Int,
    val maxGain: Int,
    val step: Int = 1,
    val centerFrequencyHz: Int? = null,
    val kind: String = EqualizerBandKind.STANDARD.name,
) {
    fun toDomain(): EqualizerBandSpec? = runCatching {
        EqualizerBandSpec(
            id = id,
            displayName = displayName,
            minGain = minGain,
            maxGain = maxGain,
            step = step,
            centerFrequencyHz = centerFrequencyHz,
            kind = if (kind == "CLEAR_BASS") EqualizerBandKind.DEDICATED_BASS else EqualizerBandKind.valueOf(kind),
        )
    }.getOrNull()

    companion object {
        fun from(spec: EqualizerBandSpec) = EqualizerBandSpecPayload(
            id = spec.id,
            displayName = spec.displayName,
            minGain = spec.minGain,
            maxGain = spec.maxGain,
            step = spec.step,
            centerFrequencyHz = spec.centerFrequencyHz,
            kind = spec.kind.name,
        )
    }
}

@Serializable
data class EqualizerCurveSpecPayload(
    val bands: List<EqualizerBandSpecPayload>,
    val writableSlotIds: Set<String>,
) {
    fun toDomain(): EqualizerCurveSpec? {
        val domainBands = bands.map { it.toDomain() ?: return null }
        return runCatching { EqualizerCurveSpec(domainBands, writableSlotIds) }.getOrNull()
    }

    companion object {
        fun from(spec: EqualizerCurveSpec) = EqualizerCurveSpecPayload(
            bands = spec.bands.map(EqualizerBandSpecPayload::from),
            writableSlotIds = spec.writableSlotIds,
        )
    }
}

@Serializable
data class CapabilityPayload(
    val featureId: String,
    val canRead: Boolean,
    val canWrite: Boolean,
    val evidence: String,
    val requiresReadback: Boolean,
    val allowedValues: List<String>,
    val valueLabels: Map<String, String> = emptyMap(),
    val availableOnTransports: Set<String> = emptySet(),
    val equalizerCurveSpec: EqualizerCurveSpecPayload? = null,
    val source: String? = null,
)

@Serializable
data class OperationPayload(
    val requestId: String,
    val featureId: String? = null,
    val phase: String,
    val failure: String?,
    val detail: String?,
    val atMillis: Long,
    val operationKind: String? = null,
    val extensionId: String? = null,
)

object HeadphoneIpcCodec {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    internal fun encodeResult(reply: CommandResultReply): String = json.encodeToString(reply)

    internal fun decodeResult(value: String): CommandResultReply? = runCatching {
        if (value.length > 16_384) return null
        json.decodeFromString<CommandResultReply>(value).takeIf { it.isValid }
    }.getOrNull()

    fun encodeCommand(payload: IpcCommandPayload): String {
        payload.validateExtension()
        return json.encodeToString(IpcCommandPayload.serializer(), payload)
    }

    fun decodeCommand(value: String): IpcCommandPayload? = runCatching {
        json.decodeFromString(IpcCommandPayload.serializer(), value).also { it.validateExtension() }
    }.getOrNull()

    fun encodeSnapshot(payload: HeadphoneSnapshotPayload): String {
        payload.validateExtensionEntryCounts()
        payload.validateExtensions()
        return json.encodeToString(HeadphoneSnapshotPayload.serializer(), payload)
    }

    fun decodeSnapshot(value: String): HeadphoneSnapshotPayload? = runCatching {
        val payload = json.decodeFromString(HeadphoneSnapshotPayload.serializer(), value)
        payload.validateExtensionEntryCounts()
        payload.copy(
            extensions = payload.extensions.filterValues { entry ->
                entry.source == null || ValueSource.entries.any { it.name == entry.source }
            },
            extensionCapabilities = payload.extensionCapabilities.filterValues { entry ->
                EvidenceLevel.entries.any { it.name == entry.evidence }
            },
        ).also { it.validateExtensions() }
    }.getOrNull()

    private fun IpcCommandPayload.validateExtension() {
        if (type == HeadphoneIpcContract.TYPE_SET_EXTENSION) {
            require(curve == null && name == null && toFeatureCommand() is FeatureCommand.SetExtension)
        } else {
            require(extensionId == null && extensionVersion == null)
        }
    }

    private fun HeadphoneSnapshotPayload.validateExtensionEntryCounts() {
        require(extensions.size <= ExtensionPayloadLimits.MAX_ENTRIES)
        require(extensionCapabilities.size <= ExtensionPayloadLimits.MAX_ENTRIES)
    }

    private fun HeadphoneSnapshotPayload.validateExtensions() {
        ExtensionPayloadLimits.validate(
            capabilities = extensionCapabilities.entries.associate { (key, capability) ->
                val id = ExtensionFeatureId(key)
                id to capability.toDomain(id)
            },
            values = extensions.entries.associate { (key, value) ->
                ExtensionFeatureId(key) to value.toExtensionValue()
            },
        )
        operation?.let { op ->
            if (op.operationKind == HeadphoneIpcContract.TYPE_SET_EXTENSION) {
                require(op.featureId == null)
                ExtensionFeatureId(requireNotNull(op.extensionId))
            } else {
                require(op.extensionId == null)
            }
        }
    }
}
