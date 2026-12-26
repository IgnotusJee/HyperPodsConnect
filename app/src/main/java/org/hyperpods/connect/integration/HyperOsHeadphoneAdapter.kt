package org.hyperpods.connect.integration

import android.content.Context
import moe.chenxy.headphones.core.feature.NoiseControlMode
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.feature.SpatialAudioMode
import moe.chenxy.headphones.core.operation.FeatureCommand
import org.hyperpods.connect.ipc.HeadphoneCommandTarget
import org.hyperpods.connect.ipc.HeadphoneCommandClient
import org.hyperpods.connect.ui.state.HeadphoneUiState
import org.hyperpods.connect.ui.state.HeadphoneUiStore

/**
 * Brand-neutral boundary between HyperOS' integer APIs and the domain model.
 *
 * A Ready snapshot with an exact DeviceId/address match is required. Before
 * that point HyperOS keeps ownership of the request and follows its ROM path.
 */
object HyperOsHeadphoneAdapter {
    val state: HeadphoneUiState get() = HeadphoneUiStore.state.value

    fun supports(address: String?): Boolean = ownedState(address) != null

    fun ownedState(address: String?): HeadphoneUiState? =
        state.takeIf { it.connected && it.supportsAddress(address) && it.commandTarget()?.isValid == true }

    fun execute(context: Context, target: HeadphoneCommandTarget, command: FeatureCommand): String =
        HeadphoneCommandClient.execute(context, target, command)

    fun setNoiseControl(context: Context, target: HeadphoneCommandTarget, platformMode: Int): String =
        execute(context, target, FeatureCommand.SetNoiseControl(noiseControlFromPlatform(platformMode)))

    fun setSpatialAudio(context: Context, target: HeadphoneCommandTarget, platformMode: Int): String =
        execute(context, target, FeatureCommand.SetSpatialAudio(spatialAudioFromPlatform(platformMode)))

    /** HyperOS uses this bit to choose between its three-part TWS and single-device UI. */
    fun isTwsDevice(): Boolean = state.isTwsForHyperOs()

    fun noiseControlFromPlatform(mode: Int): NoiseControlMode = when (mode) {
        2 -> NoiseControlMode.NOISE_CANCELLATION
        3 -> NoiseControlMode.TRANSPARENCY
        4 -> NoiseControlMode.ADAPTIVE
        5 -> NoiseControlMode.NOISE_CANCELLATION_SMART
        6 -> NoiseControlMode.NOISE_CANCELLATION_LIGHT
        7 -> NoiseControlMode.NOISE_CANCELLATION_MEDIUM
        8 -> NoiseControlMode.NOISE_CANCELLATION_DEEP
        else -> NoiseControlMode.OFF
    }

    fun spatialAudioFromPlatform(mode: Int): SpatialAudioMode = when (mode) {
        1 -> SpatialAudioMode.FIXED
        2, 9, 11 -> SpatialAudioMode.HEAD_TRACKING
        else -> SpatialAudioMode.OFF
    }

    fun miuiRefreshPayload(state: HeadphoneUiState, fromBluetooth: Boolean = true): String {
        val values = MutableList(16) { "" }
        values[0] = state.miuiBatteryValue("LEFT", "SINGLE")
        values[1] = state.miuiBatteryValue("RIGHT")
        values[2] = state.miuiBatteryValue("CASE")
        values[7] = state.miuiAncLevel()
        values[8] = fromBluetooth.toString()
        values[11] = "00"
        values[13] = "00"
        values[14] = "00"
        return values.joinToString(",")
    }

    private fun HeadphoneUiState.miuiBatteryValue(primary: String, fallback: String? = null): String {
        val battery = batteries[primary] ?: fallback?.let(batteries::get)
            ?: return "255"
        val level = battery.level.coerceIn(0, 100)
        return (if (battery.charging) level or 128 else level).toString()
    }
}

internal fun HeadphoneUiState.miuiAncLevel(): String = miuiAncLevel(
    feature(FeatureId.NOISE_CONTROL.name)?.displayed,
    feature(FeatureId.TRANSPARENCY_VOCAL_ENHANCEMENT.name)?.displayed?.toBooleanStrictOrNull() == true,
)

internal fun HeadphoneUiState.isTwsForHyperOs(): Boolean {
    if ("SINGLE" in batteries) return false
    return when (topology) {
        "EARBUDS_WITH_CASE", "EARBUDS_NO_CASE" -> true
        "HEADBAND", "NECKBAND" -> false
        else -> batteries.keys.any { it == "LEFT" || it == "RIGHT" || it == "CASE" } || deviceId == null
    }
}

internal fun miuiAncLevel(noise: String?, vocalEnhancement: Boolean): String = when (noise) {
    // Basic ANC is a real enabled state too. MIUI has no level-less code, so use its neutral
    // 0100 level selects the ANC button without inventing a stronger intensity.
    "NOISE_CANCELLATION", "NOISE_CANCELLATION_MEDIUM" -> "0100"
    "NOISE_CANCELLATION_SMART" -> "0103"
    "NOISE_CANCELLATION_LIGHT" -> "0101"
    "NOISE_CANCELLATION_DEEP" -> "0102"
    "TRANSPARENCY" -> if (vocalEnhancement) "0201" else "0200"
    else -> "0000"
}
