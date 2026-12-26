package moe.chenxy.headphones.protocol.sony.session

import moe.chenxy.headphones.core.device.TransportKind
import moe.chenxy.headphones.core.feature.BatteryComponent
import moe.chenxy.headphones.core.feature.DeviceProfile
import moe.chenxy.headphones.core.feature.DeviceReport
import moe.chenxy.headphones.core.feature.HeadphoneState
import moe.chenxy.headphones.core.feature.HeadphoneStateReducer
import moe.chenxy.headphones.core.feature.StateUpdate
import moe.chenxy.headphones.core.feature.ValueSource
import moe.chenxy.headphones.protocol.sony.feature.SonyCapabilityInfo
import moe.chenxy.headphones.protocol.sony.feature.SonyProtocolGeneration
import moe.chenxy.headphones.protocol.sony.feature.SonyProtocolInfo
import moe.chenxy.headphones.protocol.sony.feature.SonySeriesAndColorInfo
import moe.chenxy.headphones.protocol.sony.feature.SonySupportInfo
import moe.chenxy.headphones.protocol.sony.feature.battery.SonyBatteryFeature
import moe.chenxy.headphones.protocol.sony.feature.equalizer.SonyEqualizerFeature
import moe.chenxy.headphones.protocol.sony.feature.equalizer.SonyV1EqualizerFeature
import moe.chenxy.headphones.protocol.sony.feature.noisecontrol.SonyAmbientSoundMode
import moe.chenxy.headphones.protocol.sony.feature.noisecontrol.SonyNoiseControlState
import moe.chenxy.headphones.protocol.sony.feature.noisecontrol.SonyV1AmbientSettingType
import moe.chenxy.headphones.protocol.sony.feature.noisecontrol.SonyV1NoiseControlFeature
import moe.chenxy.headphones.protocol.sony.profile.SonyProfile

internal fun sonyHandshakeDiagnostics(
    transport: TransportKind,
    protocol: SonyProtocolInfo,
    capability: SonyCapabilityInfo,
    support: SonySupportInfo,
    seriesAndColor: SonySeriesAndColorInfo?,
): Map<String, String> =
    buildMap {
        put("sony.transport", transport.name)
        put("sony.protocol.generation", protocol.generation.name)
        put("sony.protocol.fingerprint", protocol.rawFingerprint)
        put("sony.capability.fingerprint", capability.fingerprint)
        put("sony.support.fingerprint", support.fingerprint)
        put("sony.support.count", support.functions.size.toString())
        seriesAndColor?.let {
            put("sony.model.series", "0x%02X".format(it.seriesCode))
            put("sony.model.color", "0x%02X".format(it.colorCode))
        }
    }

internal fun sonyVerifiedProfile(
    initial: DeviceProfile,
    protocol: SonyProtocolInfo,
    model: String,
    firmware: String,
    support: SonySupportInfo,
    controls: SonyControls,
    noiseControlObserved: Boolean,
    equalizerObserved: Boolean,
    wearingReadVerified: Boolean,
    batteryComponents: Set<BatteryComponent>,
): DeviceProfile =
    SonyProfile.verified(
        initial,
        protocol,
        model,
        firmware,
        support,
        noiseControlObserved,
        equalizerObserved,
        wearingReadVerified = wearingReadVerified,
        equalizerPresetIds = controls.v1EqualizerCapability?.presetIds
            ?: controls.v2EqualizerCapability?.presetIds
            ?: emptySet(),
        equalizerCurveSpec = when (protocol.generation) {
            SonyProtocolGeneration.V1 ->
                controls.v1EqualizerCapability?.let(SonyV1EqualizerFeature::curveSpec)
            SonyProtocolGeneration.V2 ->
                controls.v2EqualizerCapability?.let(SonyEqualizerFeature::curveSpec)
        },
        equalizerValueLabels = controls.v2EqualizerCapability?.valueLabels
            ?: SonyEqualizerFeature.valueLabels,
        batteryComponents = batteryComponents,
        ambientLevelRange = when (protocol.generation) {
            SonyProtocolGeneration.V1 -> controls.v1NoiseControlCapability
                ?.takeIf {
                    it.ambientSettingType ==
                        SonyV1AmbientSettingType.LEVEL_ADJUSTMENT
                }
                ?.ambientSteps
                ?.values
                ?.maxOrNull()
                ?.let { SonyV1NoiseControlFeature.AMBIENT_LEVEL_MIN..it }
            SonyProtocolGeneration.V2 ->
                controls.v2NoiseControlCapability?.ambientLevelRange
        }.takeIf { noiseControlObserved },
        transparencyVocalEnhancementSupported = noiseControlObserved && when (protocol.generation) {
            SonyProtocolGeneration.V1 -> controls.v1NoiseControlCapability?.ambientSteps?.keys
                ?.containsAll(SonyAmbientSoundMode.entries) == true
            SonyProtocolGeneration.V2 -> controls.v2NoiseControlCapability?.ambientSoundModes
                ?.containsAll(SonyAmbientSoundMode.entries) == true
        },
    )

internal fun reduceSonyReports(
    state: HeadphoneState,
    reports: List<DeviceReport>,
    source: ValueSource,
    now: Long,
): HeadphoneState = reports.fold(state) { current, report ->
    val merged = if (report is DeviceReport.Batteries) {
        DeviceReport.Batteries(SonyBatteryFeature.merge(current.batteries, report))
    } else report
    HeadphoneStateReducer.reduce(current, StateUpdate.DeviceReported(merged, source, now))
}

internal fun sonyNoiseControlReports(state: SonyNoiseControlState): List<DeviceReport> = listOf(
    DeviceReport.NoiseControl(state.mode),
    DeviceReport.AmbientSoundLevel(state.ambientLevel),
    DeviceReport.TransparencyVocalEnhancement(state.ambientSoundMode == SonyAmbientSoundMode.VOICE),
)
