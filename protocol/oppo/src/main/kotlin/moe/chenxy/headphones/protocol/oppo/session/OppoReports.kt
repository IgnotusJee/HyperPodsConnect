package moe.chenxy.headphones.protocol.oppo.session

import moe.chenxy.headphones.core.feature.DeviceProfile
import moe.chenxy.headphones.core.feature.DeviceReport
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.feature.HeadphoneState
import moe.chenxy.headphones.core.feature.HeadphoneStateReducer
import moe.chenxy.headphones.core.feature.NoiseControlMode
import moe.chenxy.headphones.core.feature.StateUpdate
import moe.chenxy.headphones.core.feature.ValueSource
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.protocol.oppo.compatibility.OppoCompatibilityProfile
import moe.chenxy.headphones.protocol.oppo.compatibility.OppoCompatibilityRegistry
import moe.chenxy.headphones.protocol.oppo.feature.OppoFirmwareParser
import moe.chenxy.headphones.protocol.oppo.feature.battery.OppoBatteryFeature
import moe.chenxy.headphones.protocol.oppo.feature.dualdevice.OppoDualDeviceFeature
import moe.chenxy.headphones.protocol.oppo.feature.equalizer.OppoCustomEqualizerFeature
import moe.chenxy.headphones.protocol.oppo.feature.equalizer.OppoCustomEqualizerSlot
import moe.chenxy.headphones.protocol.oppo.feature.equalizer.OppoEqualizerFeature
import moe.chenxy.headphones.protocol.oppo.feature.latency.OppoLatencyFeature
import moe.chenxy.headphones.protocol.oppo.feature.noisecontrol.OppoNoiseControlFeature
import moe.chenxy.headphones.protocol.oppo.feature.spatial.OppoSpatialFeature
import moe.chenxy.headphones.protocol.oppo.message.OppoCommand
import moe.chenxy.headphones.protocol.oppo.message.OppoFeature
import moe.chenxy.headphones.protocol.oppo.message.OppoMessage

internal object OppoReports {
    fun decodeReports(message: OppoMessage, compatibility: OppoCompatibilityProfile): List<DeviceReport> =
        buildList {
            OppoBatteryFeature.parse(message)?.let(::add)
            OppoNoiseControlFeature.parseNoiseControl(message, compatibility.ancEncoding)?.let(::add)
            OppoNoiseControlFeature.parseTransparencyVocalEnhancement(message)?.let(::add)
            OppoEqualizerFeature.parse(message)?.let(::add)
            OppoLatencyFeature.parse(message, compatibility.lowLatencyStrategy)?.let(::add)
            OppoDualDeviceFeature.parse(message)?.let(::add)
            addAll(OppoSpatialFeature.parse(message))
            OppoFirmwareParser.parse(message)?.let { add(DeviceReport.Firmware(it)) }
        }

    fun batchFeatures(values: Map<Int, Int>): Map<FeatureId, Boolean> = mapOf(
        FeatureId.LOW_LATENCY to (OppoFeature.GAME_MODE in values || OppoFeature.LOW_LATENCY in values),
        FeatureId.DUAL_DEVICE_CONNECTION to (OppoFeature.DUAL_DEVICE in values),
        FeatureId.SPATIAL_SOUND_SWITCH to (OppoFeature.SPATIAL_SOUND_SWITCH in values),
    )

    fun confirms(
        command: FeatureCommand,
        reports: List<DeviceReport>,
        slots: List<OppoCustomEqualizerSlot>?,
        priorSlots: List<OppoCustomEqualizerSlot> = emptyList(),
    ): Boolean = when (command) {
        is FeatureCommand.SetNoiseControl -> DeviceReport.NoiseControl(command.mode) in reports
        is FeatureCommand.SetTransparencyVocalEnhancement ->
            DeviceReport.TransparencyVocalEnhancement(command.enabled) in reports
        is FeatureCommand.SetEqualizerPreset -> if (OppoCustomEqualizerFeature.eqId(command.preset.id) != null) {
            slots?.singleOrNull { it.selected }?.slotId == command.preset.id
        } else {
            reports.filterIsInstance<DeviceReport.Equalizer>().any { it.preset.id == command.preset.id }
        }
        is FeatureCommand.SetEqualizerCurve -> slots?.singleOrNull { it.selected }?.let { slot ->
            val matchesSlot = if (command.curve.slotId == OppoCustomEqualizerFeature.CREATION_SLOT_ID) {
                priorSlots.none { it.eqId == slot.eqId }
            } else slot.slotId == command.curve.slotId
            matchesSlot && slot.gains == command.curve.gains
        } == true
        is FeatureCommand.RenameEqualizerPreset -> slots?.any {
            it.slotId == command.preset.id && it.name == command.preset.displayName?.trim()
        } == true
        is FeatureCommand.DeleteEqualizerPreset -> slots?.none { it.slotId == command.presetId } == true
        is FeatureCommand.SetLowLatency -> DeviceReport.LowLatency(command.enabled) in reports
        is FeatureCommand.SetSpatialAudio -> DeviceReport.SpatialAudio(command.mode) in reports
        is FeatureCommand.SetSpatialSoundSwitch -> DeviceReport.SpatialSoundSwitch(command.enabled) in reports
        is FeatureCommand.SetDualDeviceConnection -> DeviceReport.DualDeviceConnection(command.enabled) in reports
        else -> false
    }

    fun reduceSlots(
        state: HeadphoneState,
        slots: List<OppoCustomEqualizerSlot>,
        source: ValueSource,
        now: Long,
    ): HeadphoneState {
        val selected = slots.singleOrNull { it.selected }
        val report = selected?.let(OppoCustomEqualizerFeature::toReport) ?: DeviceReport.EqualizerCurveUnavailable
        return HeadphoneStateReducer.reduce(state, StateUpdate.DeviceReported(report, source, now))
    }

    fun promoteReportedFeature(
        profile: DeviceProfile,
        featureId: FeatureId,
        report: DeviceReport,
        commands: Set<Int>?,
    ): DeviceProfile {
        fun supportsCommand(command: Int) = commands?.contains(command) == true
        val writable = when (featureId) {
            FeatureId.NOISE_CONTROL,
            FeatureId.TRANSPARENCY_VOCAL_ENHANCEMENT,
            -> supportsCommand(OppoCommand.SET_ANC)
            FeatureId.EQUALIZER ->
                supportsCommand(OppoCommand.SET_EQ) ||
                    (supportsCommand(OppoCommand.SET_CUSTOM_EQ) && supportsCommand(OppoCommand.QUERY_CUSTOM_EQ))
            FeatureId.LOW_LATENCY,
            FeatureId.DUAL_DEVICE_CONNECTION,
            FeatureId.SPATIAL_SOUND_SWITCH,
            -> supportsCommand(OppoCommand.SET_SWITCH_FEATURE)
            FeatureId.SPATIAL_AUDIO -> supportsCommand(OppoCommand.SET_SPATIAL_AUDIO)
            else -> false
        }
        var updated = OppoCompatibilityRegistry.withEvidence(
            profile,
            verified = setOf(featureId),
            writable = if (writable) setOf(featureId) else emptySet(),
            firmware = profile.firmware,
        )
        if (report is DeviceReport.NoiseControl) {
            val capability = updated.capability(FeatureId.NOISE_CONTROL) ?: return updated
            val value = report.mode.name
            updated = updated.copy(
                features = updated.features + (
                    FeatureId.NOISE_CONTROL to capability.copy(
                        allowedValues = capability.allowedValues + value,
                        valueLabels = capability.valueLabels + (value to noiseControlLabel(report.mode)),
                    )
                    ),
            )
        }
        return updated
    }

    private fun noiseControlLabel(mode: NoiseControlMode): String = when (mode) {
        NoiseControlMode.OFF -> "Off"
        NoiseControlMode.NOISE_CANCELLATION -> "Noise cancellation"
        NoiseControlMode.NOISE_CANCELLATION_SMART -> "Smart"
        NoiseControlMode.NOISE_CANCELLATION_LIGHT -> "Light"
        NoiseControlMode.NOISE_CANCELLATION_MEDIUM -> "Medium"
        NoiseControlMode.NOISE_CANCELLATION_DEEP -> "Deep"
        NoiseControlMode.TRANSPARENCY -> "Transparency"
        NoiseControlMode.ADAPTIVE -> "Adaptive"
    }

    fun reconcileSlots(
        profile: DeviceProfile,
        slots: List<OppoCustomEqualizerSlot>,
        customEqualizerCommandSupported: Boolean,
    ): DeviceProfile {
        val capability = profile.capability(FeatureId.EQUALIZER) ?: return profile
        val builtInValues = capability.allowedValues.filterTo(linkedSetOf()) {
            OppoCustomEqualizerFeature.eqId(it) == null
        }
        val builtInLabels = capability.valueLabels.filterKeys {
            OppoCustomEqualizerFeature.eqId(it) == null
        }
        val customValues = slots.mapTo(linkedSetOf()) { it.slotId }
        val customLabels = slots.associate { slot ->
            slot.slotId to slot.name.ifBlank { "Custom ${slot.eqId}" }
        }
        val selected = slots.singleOrNull { it.selected }
        val canCreate = customEqualizerCommandSupported &&
            slots.size < DEFAULT_CUSTOM_EQUALIZER_MAX_SLOTS
        val editingSpec = selected?.let(OppoCustomEqualizerFeature::curveSpec)
            ?: slots.firstOrNull()?.let(OppoCustomEqualizerFeature::curveSpec)
            ?: OppoCustomEqualizerFeature.creationSpec().takeIf { canCreate }
        val curveSpec = editingSpec?.copy(
            writableSlotIds = buildSet {
                if (customEqualizerCommandSupported) selected?.slotId?.let(::add)
                if (canCreate) add(OppoCustomEqualizerFeature.CREATION_SLOT_ID)
            },
        )
        val updatedCapability = capability.copy(
            allowedValues = builtInValues + customValues,
            valueLabels = builtInLabels + customLabels,
            equalizerCurveSpec = curveSpec,
            source = "device-response:custom-eq",
        )
        return profile.copy(
            features = profile.features + (FeatureId.EQUALIZER to updatedCapability),
        )
    }

    fun featureOf(report: DeviceReport): FeatureId? = when (report) {
        is DeviceReport.Extension -> null
        is DeviceReport.Batteries -> FeatureId.BATTERY
        is DeviceReport.Wearing -> FeatureId.WEAR_DETECTION
        is DeviceReport.NoiseControl -> FeatureId.NOISE_CONTROL
        is DeviceReport.AmbientSoundLevel -> FeatureId.AMBIENT_SOUND_LEVEL
        is DeviceReport.TransparencyVocalEnhancement -> FeatureId.TRANSPARENCY_VOCAL_ENHANCEMENT
        is DeviceReport.Equalizer -> FeatureId.EQUALIZER
        DeviceReport.EqualizerCurveUnavailable -> FeatureId.EQUALIZER
        is DeviceReport.LowLatency -> FeatureId.LOW_LATENCY
        is DeviceReport.SpatialAudio -> FeatureId.SPATIAL_AUDIO
        is DeviceReport.SpatialSoundSwitch -> FeatureId.SPATIAL_SOUND_SWITCH
        is DeviceReport.DualDeviceConnection -> FeatureId.DUAL_DEVICE_CONNECTION
        is DeviceReport.Firmware -> FeatureId.FIRMWARE_VERSION
    }

    fun parseSmartAncLevel(message: OppoMessage): NoiseControlMode? {
        if (!message.isComplete || message.command != OppoCommand.NOTIFICATION_EVENT) return null
        val payload = message.payload
        if (payload.size < 4 || payload[0] != 0x03.toByte() ||
            payload[1] != 0x04.toByte() || payload[2] != 0x01.toByte()
        ) return null
        for (index in 3 until payload.size) {
            val bits = payload[index].toInt() and 0xFF
            for (offset in 0..7) {
                if ((bits and (1 shl offset)) == 0) continue
                return when ((index - 3) * 8 + offset) {
                    4 -> NoiseControlMode.NOISE_CANCELLATION_DEEP
                    5 -> NoiseControlMode.NOISE_CANCELLATION_MEDIUM
                    6 -> NoiseControlMode.NOISE_CANCELLATION_LIGHT
                    else -> null
                }
            }
        }
        return null
    }

}
