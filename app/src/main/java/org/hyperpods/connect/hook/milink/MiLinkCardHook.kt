package org.hyperpods.connect.hook.milink

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.ColorFilter
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.View
import org.hyperpods.connect.ipc.HeadphoneSnapshotReceiver
import android.view.ViewGroup
import android.widget.ImageView
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.feature.SpatialAudioMode
import org.hyperpods.connect.BuildConfig
import org.hyperpods.connect.R
import org.hyperpods.connect.hook.HookContext
import org.hyperpods.connect.hook.HyperOsMethodContract
import org.hyperpods.connect.hook.Log
import org.hyperpods.connect.hook.callMethod
import org.hyperpods.connect.hook.getObjectField
import org.hyperpods.connect.hook.optionalRomMember
import org.hyperpods.connect.hook.resolveMethod
import org.hyperpods.connect.integration.HyperOsHeadphoneAdapter
import org.hyperpods.connect.integration.isTwsForHyperOs
import org.hyperpods.connect.integration.miLinkCardCapabilities
import org.hyperpods.connect.integration.miLinkDisplayAncMode
import org.hyperpods.connect.integration.miLinkSpatialModeForBinary
import org.hyperpods.connect.integration.toIntegrationState
import org.hyperpods.connect.ipc.HeadphoneCommandTarget
import org.hyperpods.connect.ui.state.HeadphoneUiState

/** All view bindings and their ROM baselines are owned by the UI thread. */
internal class MiLinkCardHook(
    private val hook: HookContext,
    private val canWriteSpatialAudio: (HeadphoneUiState) -> Boolean,
) {
    private val bindings = WeakHashMap<View, Binding>()
    private val properties by lazy {
        mapOf(
            "mode" to visibilityProperty("Mode"),
            "ring" to (visibilityProperty("MiRing") ?: visibilityProperty("Ring")),
            "spatial" to visibilityProperty("AudioEffect"),
            "miSpatial" to visibilityProperty("MiAudioEffect"),
        ).mapNotNull { (name, property) -> property?.let { name to it } }.toMap()
    }

    fun install() {
        hook.hookAfter(checkNotNull(hook.resolveMethod(required[0]))) {
            (instance as? View)?.let { view ->
                HeadphoneSnapshotReceiver.requestSnapshot(view.context)
                bind(view)
            }
        }
        hook.hookBefore(checkNotNull(hook.resolveMethod(required[1]))) {
            (instance as? View)?.let(::unbind)
        }
        val info = hook.findClass(DEVICE_INFO)
        val setter = hook.findMethod(DETAIL, "setHeadsetDeviceInfo", info)
        check(setter.returnType == Void.TYPE)
        hookRebind(setter)
        // Match by descriptor on the loaded class. Other ROMs can lack this rebind method.
        val os4Rebind = hook.findClass(DETAIL).declaredMethods.singleOrNull { method ->
            method.name == "x" && method.returnType == Void.TYPE &&
                method.parameterTypes.map { it.name } == OS4_REBIND_PARAMETERS
        }
        if (os4Rebind != null) {
            hookRebind(os4Rebind.apply { isAccessible = true })
            hookOs4SpatialUpdates()
        }
        hookSpatialActionGuard()

        runCatching {
            val overview = hook.findMethod(
                "com.miui.circulate.world.headset.ui.HeadsetInfoView", "setHeadsetInfo",
                Boolean::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
            )
            if (overview.returnType != Void.TYPE) return@runCatching
            hook.hookAfter(overview) {
                val root = instance as? View ?: return@hookAfter
                // The overview method has no address. A containing detail binding is required.
                val detail = generateSequence(root) { it.parent as? View }
                    .drop(1).firstOrNull { bindings.containsKey(it) } ?: return@hookAfter
                val binding = bindings[detail] ?: return@hookAfter
                if (addressOf(detail) != binding.address) return@hookAfter
                val state = HyperOsHeadphoneAdapter.ownedState(binding.address) ?: return@hookAfter
                if (state.commandTarget() != binding.baseline?.target || state.isTwsForHyperOs()) return@hookAfter
                if (root.cardView("headset_icon") === detail.cardView("headset_icon")) {
                    applyIcon(root.cardView("headset_icon"))
                }
            }
        }.onFailure { Log.w(MiLinkServiceHook.TAG, "hook HeadsetInfoView.setHeadsetInfo skipped", it) }
    }

    private fun hookRebind(method: Method) {
        hook.hookBefore(method) { (instance as? View)?.let(::unbind) }
        hook.hookAfter(method) { (instance as? View)?.let(::bind) }
    }

    private fun hookOs4SpatialUpdates() {
        // These methods update the verified type-6 and type-0 controls, including a
        // posted TWS child-visibility update. Reapply after the ROM finishes painting.
        for (name in listOf("U", "X")) {
            optionalRomMember { hook.findMethod(DETAIL, name, Int::class.javaPrimitiveType!!) }
                ?.takeIf { it.returnType == Void.TYPE }
                ?.let { method ->
                    hook.hookAfter(method) {
                        val detail = instance as? View ?: return@hookAfter
                        val binding = bindings[detail] ?: return@hookAfter
                        schedule(detail, binding)
                    }
                }
        }
    }

    private fun hookSpatialActionGuard() {
        val method = optionalRomMember {
            hook.findMethod(
                "com.miui.circulate.api.protocol.headset.HeadsetServiceController",
                "setAudioEffect", hook.findClass(SERVICE_INFO), Int::class.javaPrimitiveType!!,
            ).takeIf { it.returnType == CompletableFuture::class.java }
        } ?: return
        hook.hookBefore(method) {
            val address = getObjectField(args[0], "deviceId") as? String ?: return@hookBefore
            val state = HyperOsHeadphoneAdapter.ownedState(address) ?: return@hookBefore
            val mode = args[1] as? Int ?: return@hookBefore
            val feature = state.feature(FeatureId.SPATIAL_AUDIO.name)
            if (!canWriteSpatialAudio(state) || miLinkSpatialModeForBinary(mode, feature) == null) {
                result = CompletableFuture.completedFuture(208) // ROM invalid operation result.
            }
        }
    }

    fun refresh() {
        Handler(Looper.getMainLooper()).post {
            bindings.entries.toList().forEach { (detail, binding) -> schedule(detail, binding) }
        }
    }

    internal fun bind(detail: View) {
        unbind(detail)
        val binding = Binding(addressOf(detail))
        bindings[detail] = binding
        schedule(detail, binding)
    }

    internal fun unbind(detail: View) {
        bindings.remove(detail)?.baseline?.restore(detail)
    }

    private fun schedule(detail: View, binding: Binding) {
        val expected = HyperOsHeadphoneAdapter.ownedState(binding.address)?.commandTarget()
        detail.post {
            if (!detail.isAttachedToWindow || bindings[detail] !== binding) return@post
            if (addressOf(detail) != binding.address) {
                bind(detail)
                return@post
            }
            val state = HyperOsHeadphoneAdapter.ownedState(binding.address)
            val current = state?.commandTarget()
            if (binding.baseline?.target != current) {
                binding.baseline?.restore(detail)
                binding.baseline = null
            }
            if (state == null || current == null || current != expected) return@post
            val baseline = binding.baseline ?: capture(detail, current).also { binding.baseline = it }
            apply(detail, state, baseline)
        }
    }

    private fun capture(detail: View, target: HeadphoneCommandTarget): Baseline {
        val flags = properties.mapNotNull { (name, property) ->
            runCatching { property.getter.invoke(detail) as Boolean }.getOrNull()?.let { name to it }
        }.toMap()
        val children = detail.childViews().mapValues { (_, child) ->
            val image = child as? ImageView
            val drawable = image?.drawable?.let {
                it.constantState?.newDrawable(child.resources)?.mutate() ?: it
            }
            ChildState(child.visibility, child.isEnabled, child.isSelected, child.isClickable, drawable, image?.colorFilter)
        }
        return Baseline(target, flags, children)
    }

    private fun Baseline.restore(detail: View) {
        flags.forEach { (name, visible) -> properties[name]?.set(detail, visible) }
        spatialClicks.forEach { (view, listener) ->
            listener.get()?.let {
                if (readClickListener(view).getOrNull() === it) view.setOnClickListener(it.original)
            }
        }
        spatialClicks.clear()
        val views = detail.childViews()
        children.forEach { (name, original) ->
            views[name]?.apply {
                visibility = original.visibility
                isEnabled = original.enabled
                isSelected = original.selected
                isClickable = original.clickable
                if (this is ImageView) {
                    setImageDrawable(original.drawable)
                    colorFilter = original.colorFilter
                }
            }
        }
    }

    private fun apply(detail: View, state: HeadphoneUiState, baseline: Baseline) {
        val cards = miLinkCardCapabilities(state)
        val savedFlags = baseline.flags
        if ("mode" in savedFlags) properties["mode"]?.set(detail, cards.showNoiseControl)
        if ("ring" in savedFlags) properties["ring"]?.set(detail, cards.showRingFind)
        detail.cardView("anc_card")?.visibility = visibility(cards.showNoiseControl)
        detail.cardView("anc_select_card")?.visibility = visibility(cards.showNoiseControl)
        val selectedMode = miLinkDisplayAncMode(state.toIntegrationState().anc ?: 1)
        val views = detail.childViews()
        listOf(
            Triple("anc_clear", "TRANSPARENCY", 1),
            Triple("anc_noise_cancel", "NOISE_CANCELLATION", 0),
            Triple("anc_off", "OFF", 2),
        ).forEach { (id, value, mode) ->
            views[id]?.apply {
                val allowed = if (mode == 0) cards.allowedNoiseControlValues.any { it.startsWith(value) }
                    else value in cards.allowedNoiseControlValues
                isEnabled = cards.noiseControlWritable && allowed
                isSelected = mode == selectedMode
            }
        }
        applySpatial(detail, state, views, baseline)
        detail.cardView("ring_card")?.visibility = visibility(cards.showRingFind)
        detail.cardView("mi_audio_ring_card")?.visibility = visibility(cards.showRingFind)
        if (!state.isTwsForHyperOs()) {
            applyIcon(detail.cardView("device_item") ?: detail.cardView("circulate_single_battery_headset_icon"))
        }
    }

    private fun applySpatial(
        detail: View,
        state: HeadphoneUiState,
        views: Map<String, View>,
        baseline: Baseline,
    ) {
        val savedFlags = baseline.flags
        val cards = miLinkCardCapabilities(state)
        val feature = state.feature(FeatureId.SPATIAL_AUDIO.name)
        val writable = cards.spatialAudioWritable && canWriteSpatialAudio(state)
        val allowed = feature?.options.orEmpty().map { it.value }
        val useTwsSelector = state.isTwsForHyperOs() &&
            ("miSpatial" in savedFlags || "mi_audio_effect_select_card" in views)
        val singleVisible = !useTwsSelector && feature != null && "audio_effect_view" in views
        val twsVisible = useTwsSelector && feature != null && TWS_SPATIAL_ITEMS.all { it in views }
        if ("spatial" in savedFlags) properties["spatial"]?.set(detail, singleVisible)
        if ("miSpatial" in savedFlags) properties["miSpatial"]?.set(detail, twsVisible)

        val fixed = feature?.displayed == "FIXED"
        val tracking = feature?.displayed == "HEAD_TRACKING"
        val off = feature?.displayed == "OFF"
        val allowOn = writable && SpatialAudioMode.FIXED.name in allowed
        val allowOff = writable && SpatialAudioMode.OFF.name in allowed
        val allowTracking = writable && SpatialAudioMode.HEAD_TRACKING.name in allowed
        views["audio_effect_card"]?.visibility = visibility(singleVisible)
        views["audio_effect_view"]?.apply {
            val guarded = installSpatialClick(detail, this, baseline, requested = null)
            visibility = visibility(singleVisible)
            isEnabled = guarded && singleVisible && when {
                fixed || tracking -> allowOff
                off -> allowOn
                else -> false
            }
            isClickable = isEnabled
            isSelected = singleVisible && (fixed || tracking)
        }
        for (name in listOf("mi_audio_effect_card_text", "mi_audio_effect_select_card")) {
            views[name]?.apply {
                visibility = visibility(twsVisible)
                isEnabled = twsVisible && (allowOn || allowOff || allowTracking)
            }
        }
        for ((index, name) in TWS_SPATIAL_ITEMS.withIndex()) {
            views[name]?.apply {
                val requested = when (index) {
                    0 -> SpatialAudioMode.FIXED
                    1 -> SpatialAudioMode.HEAD_TRACKING
                    else -> SpatialAudioMode.OFF
                }
                val guarded = installSpatialClick(detail, this, baseline, requested)
                val showItem = twsVisible && (index != 1 || tracking || allowTracking)
                visibility = visibility(showItem)
                isEnabled = guarded && showItem && when (index) {
                    0 -> allowOn
                    2 -> allowOff
                    else -> allowTracking
                }
                isClickable = isEnabled
                isSelected = showItem && when (index) {
                    0 -> fixed
                    1 -> tracking
                    else -> off
                }
            }
        }
    }

    private fun readClickListener(view: View): Result<View.OnClickListener?> = runCatching {
        val info = getObjectField(view, "mListenerInfo")
        getObjectField(info, "mOnClickListener") as View.OnClickListener?
    }

    private fun installSpatialClick(
        detail: View,
        view: View,
        baseline: Baseline,
        requested: SpatialAudioMode?,
    ): Boolean {
        val original = readClickListener(view).getOrElse { return false }
        if (original != null && baseline.spatialClicks[view]?.get() === original) return true

        val detailRef = WeakReference(detail)
        val listener = SpatialClickListener(original) click@{ clicked ->
            if (!clicked.isEnabled) return@click
            val root = detailRef.get() ?: return@click
            val binding = bindings[root] ?: return@click
            if (binding.baseline !== baseline || !root.isAttachedToWindow || addressOf(root) != binding.address) return@click
            val state = HyperOsHeadphoneAdapter.ownedState(binding.address) ?: return@click
            if (state.commandTarget() != baseline.target || !canWriteSpatialAudio(state)) return@click
            if (!miLinkCardCapabilities(state).spatialAudioWritable) return@click
            val feature = state.feature(FeatureId.SPATIAL_AUDIO.name) ?: return@click
            val mode = requested ?: when (feature.displayed) {
                SpatialAudioMode.OFF.name -> SpatialAudioMode.FIXED
                SpatialAudioMode.FIXED.name, SpatialAudioMode.HEAD_TRACKING.name -> SpatialAudioMode.OFF
                else -> return@click
            }
            if (mode.name == feature.displayed || feature.options.none { it.value == mode.name }) return@click
            val platformMode = when (mode) {
                SpatialAudioMode.OFF -> 0
                SpatialAudioMode.FIXED -> 1
                SpatialAudioMode.HEAD_TRACKING -> 2
            }
            HyperOsHeadphoneAdapter.setSpatialAudio(clicked.context, baseline.target, platformMode)
        }
        // The View retains the original through its wrapper. The baseline only retains weak
        // references, since the original ROM listener can itself retain the view hierarchy.
        view.setOnClickListener(listener)
        baseline.spatialClicks[view] = WeakReference(listener)
        return true
    }

    private fun applyIcon(view: View?) {
        val image = view as? ImageView ?: return
        val bitmap = runCatching {
            val context = image.context.createPackageContext(BuildConfig.APPLICATION_ID, Context.CONTEXT_IGNORE_SECURITY)
            BitmapFactory.decodeResource(context.resources, R.drawable.ic_milink_generic_headset)
        }.getOrNull() ?: return
        image.clearColorFilter()
        image.setImageBitmap(bitmap)
    }

    private fun addressOf(detail: View): String? = runCatching {
        val info = callMethod(detail, "getHeadsetDeviceInfo") ?: return null
        (getObjectField(info, "mac") as? String)?.uppercase()
    }.getOrNull()

    private fun View.childViews(): Map<String, View> = buildMap {
        childIds.forEach { name -> cardView(name)?.let { put(name, it) } }
        // HyperOS 4 adds the verified selector items programmatically in these orders.
        for ((selectorId, items) in listOf(
            "anc_select_card" to listOf("anc_clear", "anc_noise_cancel", "anc_off"),
            "mi_audio_effect_select_card" to TWS_SPATIAL_ITEMS,
        )) {
            val selector = cardView(selectorId) as? ViewGroup ?: continue
            if (selector.javaClass.name != SELECTOR || selector.childCount != items.size ||
                items.indices.any { selector.getChildAt(it).javaClass.name != SELECTOR_ITEM }
            ) continue
            items.forEachIndexed { index, name -> put(name, selector.getChildAt(index)) }
        }
    }

    private fun View.cardView(name: String): View? =
        resources.getIdentifier(name, "id", context.packageName).takeIf { it != 0 }?.let(::findViewById)

    private fun visibility(show: Boolean): Int = if (show) View.VISIBLE else View.GONE

    private fun visibilityProperty(name: String): VisibilityProperty? {
        val boolean = Boolean::class.javaPrimitiveType!!
        val setter = hook.resolveMethod(HyperOsMethodContract(DETAIL, "set${name}Visible", listOf(boolean), Void.TYPE))
            ?: return null
        val getter = hook.resolveMethod(HyperOsMethodContract(DETAIL, "get${name}Visible", emptyList(), boolean))
            ?: return null
        return VisibilityProperty(getter, setter)
    }

    private data class VisibilityProperty(val getter: Method, val setter: Method) {
        fun set(detail: View, visible: Boolean) {
            runCatching { setter.invoke(detail, visible) }
                .onFailure { Log.w(MiLinkServiceHook.TAG, "apply ${setter.name} failed", it) }
        }
    }

    private class Binding(val address: String?, var baseline: Baseline? = null)
    private data class Baseline(
        val target: HeadphoneCommandTarget,
        val flags: Map<String, Boolean>,
        val children: Map<String, ChildState>,
    ) {
        val spatialClicks = WeakHashMap<View, WeakReference<SpatialClickListener>>()
    }

    private class SpatialClickListener(
        val original: View.OnClickListener?,
        private val click: (View) -> Unit,
    ) : View.OnClickListener {
        override fun onClick(view: View) = click(view)
    }
    private data class ChildState(
        val visibility: Int,
        val enabled: Boolean,
        val selected: Boolean,
        val clickable: Boolean,
        val drawable: Drawable?,
        val colorFilter: ColorFilter?,
    )

    companion object {
        private const val DETAIL = "com.miui.circulateplus.world.headset.HeadSetsDetail"
        private const val DEVICE_INFO = "com.miui.circulate.api.protocol.headset.HeadsetDeviceInfo"
        private const val SERVICE_INFO = "com.miui.circulate.api.service.CirculateServiceInfo"
        private const val SELECTOR = "com.miui.circulate.world.headset.ui.HeadsetSelectCardView"
        private const val SELECTOR_ITEM = "com.miui.circulate.world.headset.ui.HeadsetSelectItemView"
        private val OS4_REBIND_PARAMETERS = listOf(
            SERVICE_INFO, "com.miui.circulate.world.base.h", DEVICE_INFO,
            "com.miui.circulate.api.service.CirculateDeviceInfo",
        )
        private val TWS_SPATIAL_ITEMS = listOf("spatial_fixed", "spatial_tracking", "spatial_off")
        private val childIds = listOf(
            "anc_card", "anc_select_card", "anc_clear", "anc_noise_cancel", "anc_off",
            "audio_effect_card", "audio_effect_view", "mi_audio_effect_card_text", "mi_audio_effect_select_card",
            "ring_card", "mi_audio_ring_card",
            "device_item", "circulate_single_battery_headset_icon", "headset_icon",
        )
        val required = listOf(
            HyperOsMethodContract(DETAIL, "onAttachedToWindow", emptyList(), Void.TYPE),
            HyperOsMethodContract(DETAIL, "onDetachedFromWindow", emptyList(), Void.TYPE),
        )
    }
}
