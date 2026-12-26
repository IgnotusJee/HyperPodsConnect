package org.hyperpods.connect.hook.milink

import org.hyperpods.connect.ui.state.acceptFixture
import android.app.Activity
import android.app.Application
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Resources
import android.graphics.Color
import android.graphics.LightingColorFilter
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.ImageView
import com.miui.circulateplus.world.headset.HeadSetsDetail
import com.miui.circulate.api.protocol.headset.HeadsetDeviceInfo
import com.miui.circulate.world.headset.ui.HeadsetSelectCardView
import com.miui.circulate.world.headset.ui.HeadsetSelectItemView
import org.hyperpods.connect.hook.HookContext
import org.hyperpods.connect.hook.getObjectField
import org.hyperpods.connect.integration.HyperOsHeadphoneAdapter
import org.hyperpods.connect.ipc.CapabilityPayload
import org.hyperpods.connect.ipc.HeadphoneIpcContract
import org.hyperpods.connect.ipc.HeadphoneSnapshotPayload
import org.hyperpods.connect.ipc.FeatureValuePayload
import org.hyperpods.connect.ipc.IpcConnectionState
import org.hyperpods.connect.ipc.IpcCommandEnvelope
import org.hyperpods.connect.ui.state.HeadphoneUiStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class MiLinkCardLifecycleTest {
    private val mac = "11:22:33:44:55:66"
    private lateinit var card: MiLinkCardHook
    private lateinit var detail: HeadSetsDetail
    private lateinit var anc: View
    private lateinit var ring: View
    private lateinit var spatial: View
    private lateinit var spatialCard: View
    private lateinit var twsTitle: View
    private lateinit var twsSelector: HeadsetSelectCardView
    private lateinit var twsItems: List<View>
    private var romWritable = false
    private lateinit var icon: ImageView
    private val originalFilter = LightingColorFilter(Color.WHITE, 0)
    private val commands = mutableListOf<IpcCommandEnvelope>()

    @Before
    fun setup() {
        HeadphoneUiStore.clear()
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val resources = activity.resources
        val ids = mapOf("anc_off" to View.generateViewId(), "ring_card" to View.generateViewId(),
            "audio_effect_view" to View.generateViewId(), "audio_effect_card" to View.generateViewId(),
            "mi_audio_effect_card_text" to View.generateViewId(), "mi_audio_effect_select_card" to View.generateViewId(),
            "device_item" to View.generateViewId())
        val fixtureResources = object : Resources(resources.assets, resources.displayMetrics, resources.configuration) {
            override fun getIdentifier(name: String?, defType: String?, defPackage: String?): Int = ids[name] ?: 0
        }
        val fixtureContext = object : ContextWrapper(activity) {
            override fun getResources(): Resources = fixtureResources
            override fun sendBroadcast(intent: Intent, receiverPermission: String?, options: Bundle?) {
                commands += checkNotNull(HeadphoneIpcContract.decodeCommand(intent))
            }
        }
        detail = HeadSetsDetail(fixtureContext)
        anc = View(fixtureContext).apply { id = ids.getValue("anc_off"); isSelected = false }
        ring = View(fixtureContext).apply { id = ids.getValue("ring_card") }
        spatial = View(fixtureContext).apply {
            id = ids.getValue("audio_effect_view")
            visibility = View.INVISIBLE
            isClickable = true
        }
        spatialCard = View(fixtureContext).apply {
            id = ids.getValue("audio_effect_card")
            visibility = View.INVISIBLE
        }
        twsTitle = View(fixtureContext).apply {
            id = ids.getValue("mi_audio_effect_card_text")
            visibility = View.INVISIBLE
        }
        twsSelector = HeadsetSelectCardView(fixtureContext).apply {
            id = ids.getValue("mi_audio_effect_select_card")
            visibility = View.INVISIBLE
        }
        twsItems = List(3) { index ->
            HeadsetSelectItemView(fixtureContext).apply {
                isClickable = true
                isSelected = index == 1
                visibility = if (index == 2) View.INVISIBLE else View.VISIBLE
                twsSelector.addView(this)
            }
        }
        detail.addView(spatialCard)
        detail.addView(twsTitle)
        detail.addView(twsSelector)
        detail.addView(anc)
        detail.addView(ring)
        detail.addView(spatial)
        icon = ImageView(fixtureContext).apply {
            id = ids.getValue("device_item")
            setImageDrawable(ColorDrawable(Color.RED))
            colorFilter = originalFilter
        }
        detail.addView(icon)
        activity.setContentView(detail)

        val hook = object : HookContext() { override fun onHook() = Unit }
        hook.appClassLoader = javaClass.classLoader!!
        card = MiLinkCardHook(hook) { romWritable }
    }

    @After
    fun clear() = HeadphoneUiStore.clear()

    @Test
    fun `missing ring setter preserves later spatial projection and capability updates`() {
        publish(emittedAt = 1, canWriteAnc = false)
        detail.headsetDeviceInfo = HeadsetDeviceInfo(mac)
        card.bind(detail)
        drain()

        assertTrue(detail.modeVisible)
        assertTrue(detail.audioEffectVisible)
        assertFalse(anc.isEnabled)
        assertTrue(anc.isSelected)
        assertEquals(View.GONE, ring.visibility)
        assertEquals(View.VISIBLE, spatial.visibility)
        assertFalse(spatial.isEnabled)

        publish(emittedAt = 2, canWriteAnc = true)
        card.refresh()
        drain()
        assertTrue(anc.isEnabled)
        assertFalse(spatial.isEnabled)

        publish(emittedAt = 3, ready = false)
        card.refresh()
        drain()
        assertBaseline()
    }

    @Test
    fun `detach and rebind restore baseline and discard posts from the old binding`() {
        publish(emittedAt = 1)
        detail.headsetDeviceInfo = HeadsetDeviceInfo(mac)
        card.bind(detail)
        drain()
        assertTrue(anc.isSelected)

        card.refresh()
        icon.setImageDrawable(ColorDrawable(Color.BLUE))
        icon.clearColorFilter()
        card.unbind(detail)
        assertBaseline()
        detail.headsetDeviceInfo = HeadsetDeviceInfo("AA:BB:CC:DD:EE:FF")
        card.bind(detail)
        drain()
        assertBaseline()

        detail.headsetDeviceInfo = HeadsetDeviceInfo(mac)
        card.bind(detail)
        card.unbind(detail)
        drain()
        assertBaseline()
    }

    @Test
    fun `queued card update rejects host restart reusing device and generation`() {
        publish(1)
        detail.headsetDeviceInfo = HeadsetDeviceInfo(mac)
        card.bind(detail)
        publish(emittedAt = 1, host = "restart")
        drain()
        assertBaseline()
        card.refresh()
        drain()
        assertTrue(anc.isSelected)
    }

    @Test
    fun `both ROM spatial paths gate actions and restore their independent baselines`() {
        var clock = 1L
        for (tws in listOf(true, false)) {
            for (access in listOf("writable", "getter", "read-only", "absent")) {
                // A writable feature with no verified ROM setter is read-only in the card.
                romWritable = access != "getter"
                for (exit in listOf("detach", "rebind", "ownership-loss")) {
                    publish(
                        clock++, tws = tws, spatialAvailable = access != "absent",
                        canWriteSpatial = access != "read-only", spatialValue = if (tws) "FIXED" else "OFF",
                    )
                    detail.headsetDeviceInfo = HeadsetDeviceInfo(mac)
                    card.bind(detail)
                    drain()
                    val shown = access != "absent"
                    val canWrite = shown && access == "writable"
                    assertEquals(shown && !tws, detail.audioEffectVisible)
                    assertEquals(shown && tws, detail.miAudioEffectVisible)
                    assertEquals(if (shown && tws) View.VISIBLE else View.GONE, twsTitle.visibility)
                    assertEquals(if (shown && tws) View.VISIBLE else View.GONE, twsSelector.visibility)
                    assertEquals(if (shown && !tws) View.VISIBLE else View.GONE, spatialCard.visibility)
                    assertEquals(if (shown && !tws) View.VISIBLE else View.GONE, spatial.visibility)
                    assertEquals(canWrite && !tws, spatial.isEnabled)
                    assertEquals(listOf(canWrite && tws, false, canWrite && tws), twsItems.map { it.isEnabled })
                    assertEquals(listOf(shown && tws, false, false), twsItems.map { it.isSelected })
                    assertEquals(View.GONE, twsItems[1].visibility)
                    assertFalse(twsItems[1].isClickable)

                    when (exit) {
                        "detach" -> card.unbind(detail)
                        "rebind" -> {
                            detail.headsetDeviceInfo = HeadsetDeviceInfo("AA:BB:CC:DD:EE:FF")
                            card.bind(detail)
                        }
                        else -> {
                            publish(clock++, ready = false, tws = tws)
                            card.refresh()
                        }
                    }
                    drain()
                    assertBaseline()
                    card.unbind(detail)
                }
            }
        }
    }

    @Test
    fun `TWS clicks use the snapshot when the ROM cached fixed mode would swallow the click`() {
        romWritable = true
        var nativeClicks = 0
        val nativeWrites = mutableListOf<Int>()
        val nativeCachedMode = 1
        val originals = listOf(1, 2, 0).map { mode ->
            View.OnClickListener {
                nativeClicks++
                if (nativeCachedMode != mode) nativeWrites += mode
            }
        }
        twsItems.zip(originals).forEach { (view, listener) -> view.setOnClickListener(listener) }
        publish(1, tws = true, spatialValue = "HEAD_TRACKING")
        bindOwned()

        assertTrue(twsItems[1].isSelected)
        assertFalse(twsItems[1].isEnabled)
        twsItems[1].performClick()
        twsItems[0].performClick()
        assertCommands("FIXED")

        publish(2, tws = true, spatialValue = "FIXED")
        card.refresh()
        drain()
        twsItems[0].performClick()
        twsItems[2].performClick()
        assertCommands("FIXED", "OFF")
        assertEquals(0, nativeClicks)

        card.unbind(detail)
        twsItems.zip(originals).forEach { (view, listener) -> assertSame(listener, clickListener(view)) }
        detail.headsetDeviceInfo = HeadsetDeviceInfo("AA:BB:CC:DD:EE:FF")
        card.bind(detail)
        drain()
        twsItems[2].performClick()
        assertEquals(1, nativeClicks)
        assertEquals(listOf(0), nativeWrites)
        assertCommands("FIXED", "OFF")
    }

    @Test
    fun `headband toggles from the snapshot and restores the native listener on ownership loss`() {
        romWritable = true
        val nativeWrites = mutableListOf<Int>()
        var nativeThinksOff = true
        val original = View.OnClickListener { nativeWrites += if (nativeThinksOff) 1 else 0 }
        spatial.setOnClickListener(original)
        publish(1, spatialValue = "FIXED")
        bindOwned()

        spatial.performClick()
        assertCommands("OFF")
        nativeThinksOff = false
        publish(2, spatialValue = "OFF")
        card.refresh()
        drain()
        spatial.performClick()
        assertCommands("OFF", "FIXED")
        assertTrue(nativeWrites.isEmpty())

        // Ownership can change before the queued repaint or detach runs.
        val oldListener = clickListener(spatial)
        publish(1, host = "restarted", spatialValue = "OFF")
        spatial.performClick()
        assertEquals(listOf("OFF", "FIXED"), commands.map { it.payload.value })
        publish(2, host = "restarted", ready = false)
        card.refresh()
        drain()
        assertSame(original, clickListener(spatial))
        oldListener?.onClick(spatial)
        assertTrue(nativeWrites.isEmpty())
        spatial.performClick()
        assertEquals(listOf(0), nativeWrites)
        assertEquals(2, commands.size)
    }

    @Test
    fun `getter-only read-only and absent spatial views intercept even programmatic clicks`() {
        val views = listOf(spatial) + twsItems
        var nativeClicks = 0
        val original = View.OnClickListener { nativeClicks++ }
        views.forEach { it.setOnClickListener(original) }
        var clock = 1L
        for (tws in listOf(true, false)) {
            for (access in listOf("getter-only", "read-only", "absent")) {
                romWritable = access != "getter-only"
                publish(clock++, tws = tws, spatialValue = "OFF", canWriteSpatial = access != "read-only",
                    spatialAvailable = access != "absent")
                bindOwned()
                assertTrue(views.none { it.isEnabled })
                views.forEach { it.performClick() }
                assertTrue(commands.isEmpty())
                assertEquals(0, nativeClicks)
                card.unbind(detail)
                views.forEach { assertSame(original, clickListener(it)) }
            }
        }
    }

    private fun bindOwned() {
        detail.headsetDeviceInfo = HeadsetDeviceInfo(mac)
        card.bind(detail)
        drain()
    }

    private fun clickListener(view: View): View.OnClickListener? =
        getObjectField(getObjectField(view, "mListenerInfo"), "mOnClickListener") as? View.OnClickListener

    private fun assertCommands(vararg values: String) {
        assertEquals(values.toList(), commands.map { it.payload.value })
        val target = HyperOsHeadphoneAdapter.ownedState(mac)?.commandTarget()
        assertTrue(commands.all {
            it.payload.type == HeadphoneIpcContract.TYPE_SET_SPATIAL_AUDIO && it.target == target
        })
    }

    private fun assertBaseline() {
        assertFalse(detail.modeVisible)
        assertFalse(detail.audioEffectVisible)
        assertFalse(anc.isSelected)
        assertTrue(anc.isEnabled)
        assertEquals(View.VISIBLE, ring.visibility)
        assertEquals(View.INVISIBLE, spatial.visibility)
        assertTrue(spatial.isEnabled)
        assertTrue(spatial.isClickable)
        assertFalse(spatial.isSelected)
        assertFalse(detail.miAudioEffectVisible)
        assertEquals(View.INVISIBLE, spatialCard.visibility)
        assertEquals(View.INVISIBLE, twsTitle.visibility)
        assertEquals(View.INVISIBLE, twsSelector.visibility)
        assertTrue(twsSelector.isEnabled)
        assertEquals(listOf(View.VISIBLE, View.VISIBLE, View.INVISIBLE), twsItems.map { it.visibility })
        assertEquals(listOf(false, true, false), twsItems.map { it.isSelected })
        assertTrue(twsItems.all { it.isEnabled && it.isClickable })
        assertEquals(Color.RED, (icon.drawable as ColorDrawable).color)
        assertSame(originalFilter, icon.colorFilter)
    }

    private fun drain() = shadowOf(Looper.getMainLooper()).idle()

    private fun publish(
        emittedAt: Long,
        canWriteAnc: Boolean = false,
        ready: Boolean = true,
        host: String = "host",
        tws: Boolean = false,
        spatialAvailable: Boolean = true,
        canWriteSpatial: Boolean = true,
        spatialValue: String? = null,
    ) {
        assertTrue(HeadphoneUiStore.acceptFixture(HeadphoneSnapshotPayload(
            hostInstanceId = host,
            deviceId = "device",
            generationId = 1,
            vendorId = "SONY",
            primaryAddress = mac,
            deviceName = "Device",
            connection = if (ready) IpcConnectionState.READY else IpcConnectionState.IDLE,
            protocolReady = ready,
            transport = "CLASSIC_SPP",
            topology = if (tws) "EARBUDS_WITH_CASE" else "HEADBAND",
            firmware = null,
            compatibility = null,
            batteries = emptyList(),
            wearing = emptyMap(),
            features = spatialValue?.let {
                mapOf("SPATIAL_AUDIO" to FeatureValuePayload(it, null, false, null))
            }.orEmpty(),
            capabilities = buildList {
                add(CapabilityPayload("NOISE_CONTROL", true, canWriteAnc, "VERIFIED", true, listOf("OFF")))
                if (spatialAvailable) {
                    add(CapabilityPayload("SPATIAL_AUDIO", true, canWriteSpatial, "VERIFIED", true, listOf("OFF", "FIXED")))
                }
            },
            operation = null,
            emittedAtMillis = emittedAt, snapshotRevision = emittedAt,
        )))
    }
}
