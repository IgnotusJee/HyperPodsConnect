package moe.chenxy.headphones.protocol.oppo.session

import moe.chenxy.headphones.core.feature.DeviceProfile
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.feature.SpatialAudioMode
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.protocol.oppo.compatibility.OppoCompatibilityProfile
import moe.chenxy.headphones.protocol.oppo.feature.OppoBatchStatusParser
import moe.chenxy.headphones.protocol.oppo.feature.battery.OppoBatteryFeature
import moe.chenxy.headphones.protocol.oppo.feature.dualdevice.OppoDualDeviceFeature
import moe.chenxy.headphones.protocol.oppo.feature.equalizer.OppoCustomEqualizerFeature
import moe.chenxy.headphones.protocol.oppo.feature.equalizer.OppoCustomEqualizerSlot
import moe.chenxy.headphones.protocol.oppo.feature.equalizer.OppoEqualizerFeature
import moe.chenxy.headphones.protocol.oppo.feature.latency.OppoLatencyFeature
import moe.chenxy.headphones.protocol.oppo.feature.noisecontrol.OppoNoiseControlFeature
import moe.chenxy.headphones.protocol.oppo.feature.spatial.OppoSpatialFeature
import moe.chenxy.headphones.protocol.oppo.message.OppoCommand
import moe.chenxy.headphones.protocol.oppo.message.OppoMessage
import moe.chenxy.headphones.protocol.oppo.message.OppoMessageCodec

internal class OppoPackets(
    private val compatibility: OppoCompatibilityProfile,
    private val profile: DeviceProfile?,
    private val commands: Set<Int>?,
    val customEqualizerSlots: List<OppoCustomEqualizerSlot>,
    private val spatialSoundSwitchSupported: Boolean,
) {
    private val customEqualizerCommandSupported =
        hasCommandEvidence(OppoCommand.QUERY_CUSTOM_EQ) && hasCommandEvidence(OppoCommand.SET_CUSTOM_EQ)

    fun queryPackets(features: Set<FeatureId>): List<ByteArray> {
        val result = mutableListOf<ByteArray>()
        if (FeatureId.BATTERY in features && canProbe(OppoCommand.QUERY_BATTERY)) {
            result += OppoBatteryFeature.query()
        }
        if (
            (
                FeatureId.NOISE_CONTROL in features ||
                    FeatureId.TRANSPARENCY_VOCAL_ENHANCEMENT in features
                ) && canProbe(OppoCommand.QUERY_ANC)
        ) {
            result += OppoNoiseControlFeature.query()
        }
        if (FeatureId.EQUALIZER in features) {
            if (canProbe(OppoCommand.QUERY_EQ)) {
                result += OppoEqualizerFeature.query()
            }
            if (canProbe(OppoCommand.QUERY_CUSTOM_EQ)) {
                result += OppoCustomEqualizerFeature.query()
            }
        }
        if (
            FeatureId.LOW_LATENCY in features ||
            FeatureId.DUAL_DEVICE_CONNECTION in features ||
            FeatureId.SPATIAL_SOUND_SWITCH in features
        ) {
            result += oppoBatchQuery()
        }
        if (FeatureId.FIRMWARE_VERSION in features && canProbe(OppoCommand.QUERY_FIRMWARE)) {
            result += OppoMessageCodec.encode(OppoCommand.QUERY_FIRMWARE)
        }
        return result
    }

    fun packetsFor(command: FeatureCommand): List<ByteArray>? = when (command) {
        is FeatureCommand.SetNoiseControl ->
            OppoNoiseControlFeature.set(command.mode, compatibility.ancEncoding)?.let(::listOf)
        is FeatureCommand.SetAmbientSoundLevel -> null
        is FeatureCommand.SetTransparencyVocalEnhancement ->
            listOf(OppoNoiseControlFeature.setTransparencyVocalEnhancement(command.enabled))
        is FeatureCommand.SetEqualizerPreset -> {
            val customEqId = OppoCustomEqualizerFeature.eqId(command.preset.id)
            if (customEqId == null) {
                OppoEqualizerFeature.set(command.preset)?.let(::listOf)
            } else {
                customEqualizerSlots.singleOrNull { it.eqId == customEqId }
                    ?.let(OppoCustomEqualizerFeature::select)
                    ?.let(::listOf)
            }
        }
        is FeatureCommand.SetEqualizerCurve -> {
            if (command.curve.slotId == OppoCustomEqualizerFeature.CREATION_SLOT_ID) {
                OppoCustomEqualizerFeature.create(command.curve)?.let(::listOf)
            } else {
                val activeSlot = customEqualizerSlots.singleOrNull { it.selected }
                val spec = profile?.capability(FeatureId.EQUALIZER)?.equalizerCurveSpec
                if (activeSlot == null || spec == null) null else {
                    OppoCustomEqualizerFeature.setCurve(command.curve, activeSlot, spec)?.let(::listOf)
                }
            }
        }
        is FeatureCommand.RenameEqualizerPreset -> {
            val customEqId = OppoCustomEqualizerFeature.eqId(command.preset.id)
            val name = command.preset.displayName?.trim()
            if (customEqId == null || name == null) null else {
                customEqualizerSlots.singleOrNull { it.eqId == customEqId }
                    ?.let { OppoCustomEqualizerFeature.rename(it, name) }
                    ?.let(::listOf)
            }
        }
        is FeatureCommand.DeleteEqualizerPreset -> {
            val customEqId = OppoCustomEqualizerFeature.eqId(command.presetId)
            if (customEqId == null) null else {
                customEqualizerSlots.singleOrNull { it.eqId == customEqId }
                    ?.let(OppoCustomEqualizerFeature::delete)
                    ?.let(::listOf)
            }
        }
        is FeatureCommand.SetLowLatency ->
            OppoLatencyFeature.set(command.enabled, compatibility.lowLatencyStrategy)
        is FeatureCommand.SetSpatialAudio ->
            listOf(OppoSpatialFeature.set(command.mode, useSwitch = false))
        is FeatureCommand.SetSpatialSoundSwitch ->
            listOf(
                OppoSpatialFeature.set(
                    if (command.enabled) SpatialAudioMode.FIXED else SpatialAudioMode.OFF,
                    useSwitch = true,
                ),
            )
        is FeatureCommand.SetDualDeviceConnection ->
            listOf(OppoDualDeviceFeature.set(command.enabled))
        is FeatureCommand.SetExtension, is FeatureCommand.Refresh, FeatureCommand.RefreshAll -> null
    }

    fun readbackPackets(command: FeatureCommand): List<ByteArray> = when (command) {
        is FeatureCommand.SetEqualizerPreset -> {
            if (OppoCustomEqualizerFeature.eqId(command.preset.id) != null) {
                listOf(OppoCustomEqualizerFeature.query())
            } else {
                listOf(OppoEqualizerFeature.query())
            }
        }
        is FeatureCommand.SetEqualizerCurve,
        is FeatureCommand.RenameEqualizerPreset,
        -> listOf(OppoCustomEqualizerFeature.query())
        is FeatureCommand.DeleteEqualizerPreset -> listOf(
            OppoCustomEqualizerFeature.query(),
            OppoEqualizerFeature.query(),
        )
        is FeatureCommand.SetNoiseControl,
        is FeatureCommand.SetTransparencyVocalEnhancement,
        -> listOf(OppoNoiseControlFeature.query())
        is FeatureCommand.SetLowLatency,
        is FeatureCommand.SetSpatialSoundSwitch,
        is FeatureCommand.SetDualDeviceConnection,
        -> listOf(oppoBatchQuery())
        else -> emptyList()
    }

    fun isValueSupported(command: FeatureCommand): Boolean = when (command) {
        is FeatureCommand.SetNoiseControl ->
            command.mode.name in
                profile?.capability(FeatureId.NOISE_CONTROL)?.allowedValues.orEmpty()
        is FeatureCommand.SetSpatialSoundSwitch -> spatialSoundSwitchSupported
        is FeatureCommand.SetEqualizerPreset -> {
            val capability = profile?.capability(FeatureId.EQUALIZER)
            command.preset.id in capability?.allowedValues.orEmpty() &&
                (OppoCustomEqualizerFeature.eqId(command.preset.id) == null ||
                    customEqualizerCommandSupported)
        }
        is FeatureCommand.SetEqualizerCurve ->
            customEqualizerCommandSupported &&
                (
                    command.curve.slotId != OppoCustomEqualizerFeature.CREATION_SLOT_ID ||
                        customEqualizerSlots.size < DEFAULT_CUSTOM_EQUALIZER_MAX_SLOTS
                    ) &&
                profile?.capability(FeatureId.EQUALIZER)
                    ?.equalizerCurveSpec?.accepts(command.curve) == true
        is FeatureCommand.RenameEqualizerPreset -> {
            val customEqId = OppoCustomEqualizerFeature.eqId(command.preset.id)
            val name = command.preset.displayName?.trim()
            customEqualizerCommandSupported && customEqId != null && name != null &&
                OppoCustomEqualizerFeature.isValidName(name) &&
                customEqualizerSlots.any { it.eqId == customEqId }
        }
        is FeatureCommand.DeleteEqualizerPreset -> {
            val customEqId = OppoCustomEqualizerFeature.eqId(command.presetId)
            customEqualizerCommandSupported && customEqId != null &&
                customEqualizerSlots.any { it.eqId == customEqId }
        }
        else -> true
    }

    private fun canProbe(command: Int): Boolean = commands?.contains(command) != false

    fun hasCommandEvidence(command: Int): Boolean = commands?.contains(command) == true
}

internal fun matchesOppoResponse(request: OppoMessage, response: OppoMessage): Boolean {
    if (!response.isComplete || response.status == null ||
        response.command != OppoCommand.responseOf(request.command) ||
        response.sequence != request.sequence
    ) return false
    // ANC replies echo the two-byte selector after status. A status-only
    // rejection can still terminate the request.
    return request.command != OppoCommand.QUERY_ANC ||
        (!response.isSuccess && response.payload.size == 1) ||
        response.payload.drop(1).take(2) == request.payload.toList()
}

internal fun oppoBatchQuery(): ByteArray = OppoMessageCodec.encode(
    OppoCommand.QUERY_BATCH_STATUS,
    payload = OppoBatchStatusParser.requestPayload(BATCH_VENDOR_FEATURES),
)

internal const val DEFAULT_CUSTOM_EQUALIZER_MAX_SLOTS = 3

private val BATCH_VENDOR_FEATURES = listOf(
    0x0B, 0x05, 0x04, 0x11, 0x13,
    0x18, 0x06, 0x1B, 0x37, 0x27, 0x28,
)
