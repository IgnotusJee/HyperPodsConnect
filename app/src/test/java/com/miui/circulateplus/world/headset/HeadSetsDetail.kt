package com.miui.circulateplus.world.headset

import android.content.Context
import android.widget.LinearLayout
import com.miui.circulate.api.protocol.headset.HeadsetDeviceInfo
import com.miui.circulate.api.service.CirculateDeviceInfo
import com.miui.circulate.api.service.CirculateServiceInfo
import com.miui.circulate.world.base.h

/** HyperOS-shaped fixture with independently optional visibility accessors. */
class HeadSetsDetail(context: Context) : LinearLayout(context) {
    var headsetDeviceInfo = HeadsetDeviceInfo(null)
    var modeVisible = false
    var audioEffectVisible = false

    var miAudioEffectVisible = false

    override fun onAttachedToWindow() = super.onAttachedToWindow()
    override fun onDetachedFromWindow() = super.onDetachedFromWindow()

    @Suppress("UNUSED_PARAMETER")
    fun x(info: CirculateServiceInfo, manager: h, headset: HeadsetDeviceInfo, attached: CirculateDeviceInfo) {
        headsetDeviceInfo = headset
    }
}
