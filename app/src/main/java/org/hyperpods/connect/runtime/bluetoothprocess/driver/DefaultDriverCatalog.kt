package org.hyperpods.connect.runtime.bluetoothprocess.driver

import android.content.Context
import android.content.SharedPreferences
import moe.chenxy.headphones.core.device.VendorId
import moe.chenxy.headphones.engine.DriverRegistry
import moe.chenxy.headphones.protocol.oppo.compatibility.OppoCompatibilityOverrides
import moe.chenxy.headphones.protocol.oppo.compatibility.OppoLowLatencyStrategy
import moe.chenxy.headphones.protocol.oppo.feature.OppoAncEncoding
import moe.chenxy.headphones.protocol.oppo.session.OppoDriverProvider
import moe.chenxy.headphones.protocol.sony.session.SonyDriverProvider
import moe.chenxy.headphones.transport.android.AndroidGattDeviceResolver
import org.hyperpods.connect.config.CapabilityOverride
import org.hyperpods.connect.config.ConfigManager
import org.hyperpods.connect.utils.OfficialNetworkArtworkCandidate

/**
 * The only Android-app composition root that knows which vendor drivers ship in this build.
 * Presentation and session orchestration consume only [DriverRegistry].
 */
object DefaultDriverCatalog {
    private const val LEGACY_OPPO_LATENCY_KEY = "game_mode_implementation"

    /** Older app builds saved this setting only in the module app's local store. */
    internal fun migrateLegacyOverrides(
        modulePrefs: SharedPreferences,
        remotePreferences: () -> SharedPreferences,
    ) {
        val saved = modulePrefs.getString(LEGACY_OPPO_LATENCY_KEY, null)
        if (saved != "standard" && saved != "compatible") return
        val remote = remotePreferences()
        if (remote.contains(LEGACY_OPPO_LATENCY_KEY)) return
        check(remote.edit().putString(LEGACY_OPPO_LATENCY_KEY, saved).commit()) {
            "Unable to migrate OPPO low-latency preference"
        }
    }

    fun register(prefs: SharedPreferences, registry: DriverRegistry) {
        registry.register(OppoDriverProvider(oppoOverrides(prefs)))
        registry.register(SonyDriverProvider())
    }

    fun resolveOfficialArtwork(
        vendorId: String?,
        deviceName: String,
        colorId: String?,
    ): OfficialNetworkArtworkCandidate? = when {
        vendorId.equals(SonyDriverProvider.VENDOR_ID.value, ignoreCase = true) ->
            SonyOfficialArtworkCatalog.resolve(deviceName, colorId)
        else -> null
    }

    fun gattDeviceResolver(context: Context, vendorId: VendorId): AndroidGattDeviceResolver =
        when (vendorId) {
            SonyDriverProvider.VENDOR_ID -> SonyAutoPlayGattDeviceResolver(context)
            else -> AndroidGattDeviceResolver.DIRECT
        }

    internal fun oppoOverrides(prefs: SharedPreferences): OppoCompatibilityOverrides {
        val config = ConfigManager.refreshFromPrefs(prefs)
        val useCompatibleLatency = prefs.getString(LEGACY_OPPO_LATENCY_KEY, null) == "compatible"
        return OppoCompatibilityOverrides(
            adaptiveSupported = config.adaptiveCapabilityOverride.asBooleanOverride(),
            spatialAudioSupported = config.spatialAudioCapabilityOverride.asBooleanOverride(),
            spatialSoundSwitchSupported =
                config.spatialSoundSwitchCapabilityOverride.asBooleanOverride(),
            ancEncoding = when (config.ancImplementationCapabilityOverride) {
                CapabilityOverride.FORCE_ENABLED -> OppoAncEncoding.COMPATIBLE
                CapabilityOverride.FORCE_DISABLED -> OppoAncEncoding.STANDARD
                else -> null
            },
            lowLatencyStrategy = if (useCompatibleLatency) {
                OppoLowLatencyStrategy.MAIN_AND_LOW_LATENCY_SWITCH
            } else {
                OppoLowLatencyStrategy.MAIN_SWITCH
            },
        )
    }

    private fun Int.asBooleanOverride(): Boolean? = when (this) {
        CapabilityOverride.FORCE_ENABLED -> true
        CapabilityOverride.FORCE_DISABLED -> false
        else -> null
    }
}
