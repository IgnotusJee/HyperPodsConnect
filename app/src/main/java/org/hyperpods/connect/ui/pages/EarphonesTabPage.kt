package org.hyperpods.connect.ui.pages

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import org.hyperpods.connect.R
import moe.chenxy.headphones.core.feature.FeatureId
import org.hyperpods.connect.integration.PresentationBatterySlot
import org.hyperpods.connect.integration.toBatteryPresentation
import org.hyperpods.connect.integration.toPresentationState
import org.hyperpods.connect.pods.WearState
import org.hyperpods.connect.ui.MainTabsActions
import org.hyperpods.connect.ui.MainTabsState
import moe.chenxy.headphones.core.feature.NoiseControlMode
import moe.chenxy.headphones.core.feature.SpatialAudioMode
import org.hyperpods.connect.pods.WearStatus
import top.yukonga.miuix.kmp.utils.overScrollVertical

@Composable
internal fun EarphonesTabPage(
    state: MainTabsState,
    actions: MainTabsActions,
    boxImagePath: String?,
    contentPadding: PaddingValues,
    nestedScrollConnection: NestedScrollConnection,
) {
    val headphone = state.headphone
    val presentation = state.headphone.toPresentationState()
    val canControl = state.headphone.commandTarget() != null
    fun enabled(feature: FeatureId) = presentation.feature(feature).value == "true"
    fun noiseMode(value: String?) = NoiseControlMode.entries.firstOrNull { it.name == value }
    fun wear(slot: PresentationBatterySlot): WearState? =
        WearState.entries.firstOrNull { it.name == presentation.wearing[slot] }

    AnimatedContent(
        targetState = state.showEarphoneDetail,
        modifier = Modifier.fillMaxSize(),
        label = "EarphonesPageAnim",
    ) { detailVisible ->
        if (detailVisible) {
            PodDetailPage(
                modifier = Modifier
                    .overScrollVertical()
                    .nestedScroll(nestedScrollConnection),
                contentPadding = contentPadding,
                bottomContentPadding = state.pageBottomContentPadding,
                podName = presentation.title.ifEmpty { stringResource(R.string.pod_info) },
                batteryParams = presentation.toBatteryPresentation(),
                batteryTopology = headphone.batteryDisplayTopology,
                wearStatus = WearStatus(left = wear(PresentationBatterySlot.LEFT), right = wear(PresentationBatterySlot.RIGHT)),
                ancMode = noiseMode(presentation.feature(FeatureId.NOISE_CONTROL).value) ?: NoiseControlMode.OFF,
                onAncModeChange = actions.onAncModeChange,
                onAmbientSoundLevelChange = actions.onAmbientSoundLevelChange,
                smartAncLevel = noiseMode(headphone.noiseControlActiveMode),
                transparencyVocalEnhancement = enabled(FeatureId.TRANSPARENCY_VOCAL_ENHANCEMENT),
                onTransparencyVocalEnhancementChange = actions.onTransparencyVocalEnhancementChange,
                gameMode = enabled(FeatureId.LOW_LATENCY),
                onGameModeChange = actions.onGameModeChange,
                spatialAudioMode = SpatialAudioMode.entries.firstOrNull { it.name == presentation.feature(FeatureId.SPATIAL_AUDIO).value } ?: SpatialAudioMode.OFF,
                onSpatialAudioModeChange = actions.onSpatialAudioModeChange,
                spatialSoundSwitch = enabled(FeatureId.SPATIAL_SOUND_SWITCH),
                onSpatialSoundSwitchChange = actions.onSpatialSoundSwitchChange,
                eqPresetId = presentation.feature(FeatureId.EQUALIZER).value,
                onOpenEqualizer = actions.onOpenEqualizer,
                dualDeviceConnection = enabled(FeatureId.DUAL_DEVICE_CONNECTION),
                onDualDeviceConnectionChange = actions.onDualDeviceConnectionChange,
                features = if (canControl) headphone.features else headphone.features.mapValues { it.value.copy(writable = false) },
                operation = headphone.lastOperation?.takeIf { it.featureId != null },
                boxImagePath = boxImagePath,
            )
        } else {
            DevicePickerPage(
                connectedDeviceAddress = state.connectedDeviceAddress,
                connectingDeviceAddress = state.connectingDeviceAddress,
                showConnectError = state.showConnectErrorDialog,
                contentPadding = contentPadding,
                bottomContentPadding = state.pageBottomContentPadding,
                onDeviceSelected = actions.onDeviceSelected,
                onConnectedDeviceClick = actions.onConnectedDeviceClick,
                onDeviceDisconnect = actions.onDeviceDisconnect,
                onDismissConnectError = actions.onDismissConnectError,
            )
        }
    }
}
