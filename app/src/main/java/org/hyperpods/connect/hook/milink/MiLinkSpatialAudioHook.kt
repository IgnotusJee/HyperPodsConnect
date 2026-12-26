package org.hyperpods.connect.hook.milink

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.os.Bundle
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.feature.SpatialAudioMode
import moe.chenxy.headphones.core.operation.FeatureCommand
import org.hyperpods.connect.hook.HyperOsMethodContract
import org.hyperpods.connect.hook.callMethod
import org.hyperpods.connect.hook.getObjectField
import org.hyperpods.connect.hook.resolveMethod
import org.hyperpods.connect.integration.HyperOsHeadphoneAdapter
import org.hyperpods.connect.integration.miLinkSpatialModeForBinary

/** MiLink exposes spatial audio as a binary audio-effect switch. */
internal class MiLinkSpatialAudioHook(private val hook: MiLinkServiceHook) {
    companion object {
        const val PROFILE_CONTEXT = "com.miui.headset.runtime.ProfileContext"
        val setters = listOf(
            HyperOsMethodContract(
                PROFILE_CONTEXT, "setAudioEffectState",
                listOf(BluetoothDevice::class.java, String::class.java, Int::class.javaPrimitiveType!!),
                Void.TYPE,
            ),
            HyperOsMethodContract(
                PROFILE_CONTEXT, "setAudioEffectState",
                listOf(String::class.java, Int::class.javaPrimitiveType!!),
                Void.TYPE,
            ),
        )
        val getter = HyperOsMethodContract(
            PROFILE_CONTEXT, "getAudioSpatialEffectState",
            listOf(BluetoothDevice::class.java), Int::class.javaPrimitiveType!!,
        )
    }

    @Volatile
    var writable = false
        private set

    fun resolveUiAvailability() {
        writable = hook.resolveMethod(getter) != null && setters.any { hook.resolveMethod(it) != null }
    }

    fun hookProfileSpatialAudio() {
        writable = false
        val method = checkNotNull(hook.resolveMethod(getter))
        hook.hookAfter(method) {
            val device = args[0] as? BluetoothDevice ?: return@hookAfter
            val state = HyperOsHeadphoneAdapter.ownedState(device.address) ?: return@hookAfter
            hook.cacheRuntimeOwner(PROFILE_CONTEXT, instance, state)
            hook.captureRuntimeContext(instance)
            result = hook.miLinkAudioEffectState(state)
        }

        val setter = setters.firstNotNullOfOrNull(hook::resolveMethod)
        if (setter != null) {
            hook.hookBefore(setter) {
                val os4 = setter.parameterCount == 3
                val deviceArg = if (os4) args[0] as? BluetoothDevice ?: return@hookBefore else null
                val address = deviceArg?.address ?: args[0] as? String ?: return@hookBefore
                val state = HyperOsHeadphoneAdapter.ownedState(address) ?: return@hookBefore
                val target = state.commandTarget() ?: return@hookBefore
                val value = args[if (os4) 2 else 1] as? Int ?: return@hookBefore
                result = null
                val mode = miLinkSpatialModeForBinary(value, state.feature(FeatureId.SPATIAL_AUDIO.name))
                    ?: return@hookBefore
                hook.cacheRuntimeOwner(PROFILE_CONTEXT, instance, state)
                hook.captureRuntimeContext(instance)
                val context = hook.context ?: return@hookBefore
                HyperOsHeadphoneAdapter.execute(context, target, FeatureCommand.SetSpatialAudio(mode))
                val device = deviceArg ?: runCatching {
                    BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(address)
                }.getOrNull()
                if (device != null) hook.notifySpatialUiChanged(instance, device, if (mode == SpatialAudioMode.OFF) 0 else 1)
            }
            writable = true
        }
        hook.hookHeadsetInfoNoArg("getAudioEffectState", hook::miLinkAudioEffectState)
        hook.hookHeadsetInfoNoArg("component10", hook::miLinkAudioEffectState)
    }

    fun hookCirculateHeadsetServiceInfo() {
        val method = hook.resolveMethod(HyperOsMethodContract(
            "com.miui.circulate.api.service.CirculateServiceInfo", "setHeadsetId",
            listOf(String::class.java, Int::class.javaPrimitiveType!!), Void.TYPE,
        )) ?: return
        hook.hookAfter(method) {
            val address = getObjectField(instance, "deviceId") as? String ?: return@hookAfter
            val state = HyperOsHeadphoneAdapter.ownedState(address) ?: return@hookAfter
            if (hook.spatialAudioWritable(state)) return@hookAfter
            val serviceProperties = getObjectField(instance, "serviceProperties")
            val bundle = callMethod(serviceProperties, "getAll") as? Bundle ?: return@hookAfter
            bundle.putInt("headset_switch_state", 0)
        }
    }

}
