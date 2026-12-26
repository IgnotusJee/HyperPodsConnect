package moe.chenxy.headphones.protocol.sony.session

import moe.chenxy.headphones.core.feature.EqualizerCurve
import moe.chenxy.headphones.core.feature.EqualizerPreset
import moe.chenxy.headphones.core.feature.NoiseControlMode
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.protocol.sony.feature.SonyProtocolGeneration
import moe.chenxy.headphones.protocol.sony.feature.battery.SonyBatteryType
import moe.chenxy.headphones.protocol.sony.feature.equalizer.SonyEqualizerFeature
import moe.chenxy.headphones.protocol.sony.feature.equalizer.SonyEqualizerState
import moe.chenxy.headphones.protocol.sony.feature.equalizer.SonyV1EqualizerCapability
import moe.chenxy.headphones.protocol.sony.feature.equalizer.SonyV1EqualizerFeature
import moe.chenxy.headphones.protocol.sony.feature.equalizer.SonyV2EqualizerCapability
import moe.chenxy.headphones.protocol.sony.feature.noisecontrol.SonyAmbientSoundMode
import moe.chenxy.headphones.protocol.sony.feature.noisecontrol.SonyNoiseControlCapability
import moe.chenxy.headphones.protocol.sony.feature.noisecontrol.SonyNoiseControlFeature
import moe.chenxy.headphones.protocol.sony.feature.noisecontrol.SonyNoiseControlState
import moe.chenxy.headphones.protocol.sony.feature.noisecontrol.SonyV1NoiseControlCapability
import moe.chenxy.headphones.protocol.sony.feature.noisecontrol.SonyV1NoiseControlFeature
import moe.chenxy.headphones.protocol.sony.frame.TandemCodec
import moe.chenxy.headphones.protocol.sony.frame.TandemFrame
import moe.chenxy.headphones.protocol.sony.message.SonyCommand
import moe.chenxy.headphones.protocol.sony.message.SonyCommandTable
import moe.chenxy.headphones.protocol.sony.message.SonyDataType
import moe.chenxy.headphones.protocol.sony.message.SonyMdrMessage

internal data class SonyControls(
    val generation: SonyProtocolGeneration? = null,
    val v1NoiseControlCapability: SonyV1NoiseControlCapability? = null,
    val v2NoiseControlCapability: SonyNoiseControlCapability? = null,
    val v1EqualizerCapability: SonyV1EqualizerCapability? = null,
    val v2EqualizerCapability: SonyV2EqualizerCapability? = null,
) {
    fun prepareWrite(command: FeatureCommand, noise: SonyNoiseControlState?, eq: SonyEqualizerState?): SonyWrite? =
        when (command) {
            is FeatureCommand.SetNoiseControl -> noise?.let { original ->
                encodeNoiseControlSet(command.mode, original)?.let { payload ->
                    SonyWrite(payload) { response ->
                        parseNoiseControl(response)?.let {
                            it.mode == command.mode && it.ambientSoundMode == original.ambientSoundMode
                        } == true
                    }
                }
            }
            is FeatureCommand.SetAmbientSoundLevel -> noise?.let { original ->
                encodeAmbientLevelSet(command.level, original)?.let { payload ->
                    SonyWrite(payload) {
                        parseNoiseControl(it).matchesAmbientLevel(command.level, original.ambientSoundMode)
                    }
                }
            }
            is FeatureCommand.SetTransparencyVocalEnhancement -> noise?.let { original ->
                val mode = if (command.enabled) SonyAmbientSoundMode.VOICE else SonyAmbientSoundMode.NORMAL
                encodeAmbientSoundModeSet(mode, original)?.let { payload ->
                    SonyWrite(payload) { parseNoiseControl(it).matchesAmbientSoundMode(mode, original.ambientLevel) }
                }
            }
            is FeatureCommand.SetEqualizerPreset -> encodeEqualizerSet(command.preset)?.let { payload ->
                SonyWrite(payload) { parseEqualizer(it)?.preset?.id == command.preset.id }
            }
            is FeatureCommand.SetEqualizerCurve -> eq?.let { original ->
                encodeEqualizerCurveSet(command.curve, original.preset)?.let { payload ->
                    SonyWrite(payload) { toDomainCurve(parseEqualizer(it)) == command.curve }
                }
            }
            else -> null
        }

    private fun encodeNoiseControlSet(
        mode: NoiseControlMode,
        current: SonyNoiseControlState,
    ): ByteArray? = when (generation) {
        SonyProtocolGeneration.V1 -> v1NoiseControlCapability?.let {
            SonyV1NoiseControlFeature.set(mode, current, it)
        }
        SonyProtocolGeneration.V2 -> {
            if (mode != NoiseControlMode.TRANSPARENCY ||
                supportsV2Ambient(current.ambientLevel, current.ambientSoundMode)
            ) SonyNoiseControlFeature.set(mode, current) else null
        }
        null -> null
    }

    private fun encodeAmbientLevelSet(
        level: Int,
        current: SonyNoiseControlState,
    ): ByteArray? = when (generation) {
        SonyProtocolGeneration.V1 -> v1NoiseControlCapability?.let {
            SonyV1NoiseControlFeature.setAmbientLevel(level, current, it)
        }
        SonyProtocolGeneration.V2 -> {
            if (supportsV2Ambient(level, current.ambientSoundMode)) {
                SonyNoiseControlFeature.setAmbientLevel(level, current)
            } else null
        }
        null -> null
    }

    private fun encodeAmbientSoundModeSet(
        mode: SonyAmbientSoundMode,
        current: SonyNoiseControlState,
    ): ByteArray? = when (generation) {
        SonyProtocolGeneration.V1 -> v1NoiseControlCapability?.let {
            SonyV1NoiseControlFeature.setAmbientSoundMode(mode, current, it)
        }
        SonyProtocolGeneration.V2 -> {
            if (supportsV2Ambient(current.ambientLevel, mode)) {
                SonyNoiseControlFeature.setAmbientSoundMode(mode, current)
            } else null
        }
        null -> null
    }

    private fun supportsV2Ambient(level: Int, mode: SonyAmbientSoundMode): Boolean =
        v2NoiseControlCapability?.let {
            level in it.ambientLevelRange && mode in it.ambientSoundModes
        } == true

    fun noiseControlQuery(): ByteArray = when (generation) {
        SonyProtocolGeneration.V1 -> SonyV1NoiseControlFeature.query()
        else -> SonyNoiseControlFeature.query()
    }

    fun parseNoiseControl(message: SonyMdrMessage): SonyNoiseControlState? =
        when (generation) {
            SonyProtocolGeneration.V1 -> v1NoiseControlCapability?.let {
                SonyV1NoiseControlFeature.parse(message, it)
            }
            SonyProtocolGeneration.V2 -> SonyNoiseControlFeature.parse(message)
            null -> null
        }

    fun noiseControlMatches(message: SonyMdrMessage): Boolean =
        when (generation) {
            SonyProtocolGeneration.V1 -> SonyV1NoiseControlFeature.matches(message)
            SonyProtocolGeneration.V2 -> SonyNoiseControlFeature.matches(message)
            null -> false
        }

    private fun encodeEqualizerSet(
        preset: EqualizerPreset,
    ): ByteArray? = when (generation) {
        SonyProtocolGeneration.V1 -> v1EqualizerCapability?.let {
            SonyV1EqualizerFeature.set(preset, it)
        }
        SonyProtocolGeneration.V2 -> v2EqualizerCapability?.let {
            SonyEqualizerFeature.set(preset, it)
        }
        null -> null
    }

    private fun encodeEqualizerCurveSet(
        curve: EqualizerCurve,
        activePreset: EqualizerPreset,
    ): ByteArray? = when (generation) {
        SonyProtocolGeneration.V1 -> v1EqualizerCapability?.let {
            SonyV1EqualizerFeature.setCurve(curve, activePreset, it)
        }
        SonyProtocolGeneration.V2 -> v2EqualizerCapability?.let {
            SonyEqualizerFeature.setCurve(curve, activePreset, it)
        }
        null -> null
    }

    fun equalizerQuery(): ByteArray = when (generation) {
        SonyProtocolGeneration.V1 -> SonyV1EqualizerFeature.query()
        else -> SonyEqualizerFeature.query()
    }

    fun parseEqualizer(message: SonyMdrMessage, fallbackPreset: EqualizerPreset? = null): SonyEqualizerState? =
        when (generation) {
            SonyProtocolGeneration.V1 -> v1EqualizerCapability?.let {
                SonyV1EqualizerFeature.parse(message, it, fallbackPreset)
            }
            SonyProtocolGeneration.V2 -> v2EqualizerCapability?.let {
                SonyEqualizerFeature.parse(message, it)
            }
            null -> null
        }

    fun equalizerMatches(message: SonyMdrMessage): Boolean =
        when (generation) {
            SonyProtocolGeneration.V1 -> SonyV1EqualizerFeature.matches(message)
            SonyProtocolGeneration.V2 -> SonyEqualizerFeature.matches(message)
            null -> false
        }

    fun toDomainCurve(value: SonyEqualizerState?): EqualizerCurve? =
        value?.let { state ->
            when (generation) {
                SonyProtocolGeneration.V1 -> v1EqualizerCapability?.let { capability ->
                    SonyV1EqualizerFeature.toDomainCurve(state, capability)
                }
                SonyProtocolGeneration.V2 -> v2EqualizerCapability?.let {
                    SonyEqualizerFeature.toDomainCurve(state, it)
                }
                null -> null
            }
        }

}

internal fun SonyNoiseControlState?.matchesAmbientLevel(
    level: Int,
    expectedAmbientSoundMode: SonyAmbientSoundMode,
): Boolean =
    this?.mode == NoiseControlMode.TRANSPARENCY &&
        ambientLevel == level &&
        ambientSoundMode == expectedAmbientSoundMode

internal fun SonyNoiseControlState?.matchesAmbientSoundMode(
    mode: SonyAmbientSoundMode,
    expectedAmbientLevel: Int,
): Boolean =
        this?.mode == NoiseControlMode.TRANSPARENCY &&
        ambientSoundMode == mode &&
        ambientLevel == expectedAmbientLevel

internal fun encodeTandemRequest(table: SonyCommandTable, sequence: Int, payload: ByteArray): ByteArray {
    val type = when (table) {
        SonyCommandTable.TABLE1 -> SonyDataType.DATA_MDR
        SonyCommandTable.TABLE2 -> SonyDataType.DATA_MDR_NO2
    }
    return TandemCodec.encode(TandemFrame(type.code, sequence, payload))
}

internal fun encodeTandemAck(sequence: Int): ByteArray =
    TandemCodec.encode(TandemFrame(SonyDataType.ACK.code, sonyAckSequence(sequence), byteArrayOf()))

internal fun sonyAckSequence(sequence: Int): Int = 1 - (sequence and 1)

internal fun sonyBatteryResponse(generation: SonyProtocolGeneration): Int =
    if (generation == SonyProtocolGeneration.V2) SonyCommand.POWER_RET_STATUS
    else SonyCommand.COMMON_RET_BATTERY_LEVEL

internal fun sonyBatteryMatches(message: SonyMdrMessage, type: SonyBatteryType): Boolean =
    message.payload.getOrNull(1)?.toInt()?.and(0xFF) == type.code

internal data class SonyWrite(val payload: ByteArray, val confirms: (SonyMdrMessage) -> Boolean)
