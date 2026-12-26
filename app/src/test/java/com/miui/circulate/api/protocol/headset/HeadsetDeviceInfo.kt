package com.miui.circulate.api.protocol.headset

import com.miui.circulate.api.service.CirculateServiceInfo
import java.util.concurrent.CompletableFuture

class HeadsetDeviceInfo(@JvmField val mac: String?)

class HeadsetServiceController {
    @Suppress("UNUSED_PARAMETER")
    fun setAudioEffect(info: CirculateServiceInfo, mode: Int): CompletableFuture<Int> =
        CompletableFuture.completedFuture(100)
}
