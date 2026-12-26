package org.hyperpods.connect.ui

import android.bluetooth.BluetoothDevice
import android.content.res.Configuration
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import org.hyperpods.connect.ui.state.HeadphoneUiState
import org.hyperpods.connect.ui.state.HeadphoneUiStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import io.github.libxposed.service.XposedService
import org.hyperpods.connect.R
import org.hyperpods.connect.config.EarphonePref
import org.hyperpods.connect.config.PodImageResource
import moe.chenxy.headphones.core.feature.NoiseControlMode
import moe.chenxy.headphones.core.feature.SpatialAudioMode
import org.hyperpods.connect.ui.dialogs.RestartScope
import org.hyperpods.connect.ui.dialogs.RestartScopeDialog
import org.hyperpods.connect.ui.dialogs.PodImageConfigDialog
import org.hyperpods.connect.ui.pages.EarphonesTabPage
import org.hyperpods.connect.ui.pages.HomePage
import org.hyperpods.connect.ui.pages.SettingsPage
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.basic.rememberTopAppBarState
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Back
import top.yukonga.miuix.kmp.icon.extended.Edit
import top.yukonga.miuix.kmp.icon.extended.Months
import top.yukonga.miuix.kmp.icon.extended.Refresh
import top.yukonga.miuix.kmp.icon.extended.Settings
import top.yukonga.miuix.kmp.utils.overScrollVertical

internal data class MainTabsState(
    val tabs: List<MainTab>,
    val selectedTab: MainTab,
    val floatingBottomBar: Boolean,
    val blurBottomBar: Boolean,
    val backdrop: LayerBackdrop?,
    val backgroundColor: Color,
    val overlayBottomBar: Boolean,
    val pageBottomContentPadding: Dp,
    val xposedService: XposedService?,
    val bluetoothEnabled: Boolean,
    val bondedDeviceCount: Int,
    val showEarphoneDetail: Boolean,
    val earphonePrefs: List<EarphonePref>,
    val connectingDeviceAddress: String?,
    val showConnectErrorDialog: Boolean,
    val desktopIconHidden: Boolean,
    val logLevel: Int,
    val islandMode: Int,
    val islandShowTimings: Set<Int>,
    val connectionPopupEnabled: Boolean,
    val appLanguage: Int,
    val autoGameMode: Boolean,
    val notificationClickAction: Int,
    val moreClickAction: Int,
    val adaptiveCapabilityOverride: Int,
    val spatialAudioCapabilityOverride: Int,
    val spatialSoundSwitchCapabilityOverride: Int,
    val hyperOsPresentationTypeId: String,
    val showRestartScopeDialog: Boolean,
    val restartingScopes: Boolean,
    val headphone: HeadphoneUiState,
) {
    val connectedDeviceAddress: String get() = headphone.address.orEmpty().takeIf { headphone.connected }.orEmpty()
}

internal data class MainTabsActions(
    val onTabSelected: (MainTab) -> Unit,
    val onBluetoothStatusClick: () -> Unit,
    val onPairedBluetoothClick: () -> Unit,
    val onAncModeChange: (NoiseControlMode) -> Unit,
    val onAmbientSoundLevelChange: (Int) -> Unit,
    val onTransparencyVocalEnhancementChange: (Boolean) -> Unit,
    val onGameModeChange: (Boolean) -> Unit,
    val onSpatialAudioModeChange: (SpatialAudioMode) -> Unit,
    val onSpatialSoundSwitchChange: (Boolean) -> Unit,
    val onOpenEqualizer: () -> Unit,
    val onDualDeviceConnectionChange: (Boolean) -> Unit,
    val onDeviceSelected: (BluetoothDevice) -> Unit,
    val onConnectedDeviceClick: () -> Unit,
    val onDeviceDisconnect: (BluetoothDevice) -> Unit,
    val onDismissConnectError: () -> Unit,
    val onDesktopIconHiddenChange: (Boolean) -> Unit,
    val onLogLevelChange: (Int) -> Unit,
    val onIslandModeChange: (Int) -> Unit,
    val onIslandShowTimingsChange: (Set<Int>) -> Unit,
    val onConnectionPopupEnabledChange: (Boolean) -> Unit,
    val onAppLanguageChange: (Int) -> Unit,
    val onAutoGameModeChange: (Boolean) -> Unit,
    val onNotificationClickActionChange: (Int) -> Unit,
    val onMoreClickActionChange: (Int) -> Unit,
    val onOpenDeviceCapabilities: () -> Unit,
    val onOpenRfcommDebug: () -> Unit,
    val onHyperOsPresentationTypeIdChange: (String) -> Unit,
    val onOpenTheme: () -> Unit,
    val onOpenAbout: () -> Unit,
    val onShowRestartScopeDialog: () -> Unit,
    val onDismissRestartScopeDialog: () -> Unit,
    val onRestartScopes: (List<String>) -> Unit,
    val onBackToDevicePicker: () -> Unit,
    val onOpenSystemHeadsetSettings: () -> Unit,
    val onSavePodImages: (String, String, Map<PodImageResource, Uri?>, Set<PodImageResource>) -> Unit,
)

@Composable
internal fun MainTabsScaffold(state: MainTabsState, actions: MainTabsActions) {
    val pagerState = rememberPagerState(
        initialPage = state.selectedTab.ordinal,
        pageCount = { state.tabs.size },
    )
    val coroutineScope = rememberCoroutineScope()
    val mainPagerState = remember(pagerState, coroutineScope) {
        MainTabsPagerState(pagerState, coroutineScope)
    }
    val isLandscapeDetail = state.selectedTab == MainTab.Earphones &&
            state.showEarphoneDetail &&
            LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val currentEarphonePref = state.earphonePrefs.firstOrNull {
        it.address.equals(state.connectedDeviceAddress, ignoreCase = true)
    }
    val commandTarget = state.headphone.commandTarget()
    var showPodImageDialog by remember(commandTarget) { mutableStateOf(false) }

    LaunchedEffect(state.selectedTab) {
        val targetPage = state.selectedTab.ordinal
        if (mainPagerState.selectedPage != targetPage) {
            mainPagerState.animateToPage(targetPage)
        }
    }

    LaunchedEffect(pagerState.currentPage) {
        mainPagerState.syncPage()
    }

    LaunchedEffect(mainPagerState.selectedPage, state.tabs) {
        val page = mainPagerState.selectedPage
        if (page in state.tabs.indices && state.selectedTab != state.tabs[page]) {
            actions.onTabSelected(state.tabs[page])
        }
    }

    Scaffold(
        bottomBar = {
            MainBottomNavigation(
                tabs = state.tabs,
                selectedTab = state.tabs.getOrElse(mainPagerState.selectedPage) { state.selectedTab },
                floating = state.floatingBottomBar,
                blur = state.blurBottomBar,
                backdrop = state.backdrop,
                onTabClick = {
                    mainPagerState.animateToPage(it.ordinal)
                    actions.onTabSelected(it)
                },
            )
        }
    ) { padding ->
        val contentPadding = if (state.overlayBottomBar) PaddingValues(0.dp) else PaddingValues(bottom = padding.calculateBottomPadding())
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(state.backgroundColor)
                .then(if (state.backdrop != null) Modifier.layerBackdrop(state.backdrop) else Modifier)
                .padding(contentPadding),
        ) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
                beyondViewportPageCount = 1,
                key = { page -> state.tabs[page] },
            ) { page ->
                when (state.tabs[page]) {
                    MainTab.Module -> ModuleTabPage(state, actions)
                    MainTab.Earphones -> key(commandTarget) {
                        EarphonesTabShell(
                            state, actions, isLandscapeDetail, currentEarphonePref?.heroArtworkPath(),
                            onOpenPodImageConfig = { showPodImageDialog = true },
                        )
                    }
                    MainTab.Settings -> SettingsTabPage(state, actions)
                }
            }

            if (isLandscapeDetail) {
                LandscapeDetailActions(
                    onBackToDevicePicker = actions.onBackToDevicePicker,
                    onOpenPodImageConfig = { showPodImageDialog = true },
                    onOpenSystemHeadsetSettings = actions.onOpenSystemHeadsetSettings,
                )
            }
        }

        RestartScopeDialog(
            show = state.showRestartScopeDialog,
            scopes = restartScopeOptions,
            onDismissRequest = { if (!state.restartingScopes) actions.onDismissRestartScopeDialog() },
            onConfirm = actions.onRestartScopes,
        )

        key(commandTarget) {
            PodImageConfigDialog(
                show = showPodImageDialog,
                earphones = state.earphonePrefs,
                currentAddress = state.connectedDeviceAddress,
                currentName = state.headphone.title,
                onDismissRequest = { showPodImageDialog = false },
                onSave = { address, name, images, clearedImages ->
                    if (HeadphoneUiStore.state.value.commandTarget() == commandTarget) {
                        actions.onSavePodImages(address, name, images, clearedImages)
                    }
                    showPodImageDialog = false
                },
            )
        }

    }
}

@Composable
private fun ModuleTabPage(state: MainTabsState, actions: MainTabsActions) {
    val scrollBehavior = MiuixScrollBehavior(rememberTopAppBarState())
    Scaffold(
        topBar = {
            TopAppBar(
                title = stringResource(R.string.app_name),
                largeTitle = stringResource(R.string.app_name),
                scrollBehavior = scrollBehavior,
                actions = {
                    IconButton(onClick = actions.onOpenRfcommDebug) {
                        Icon(imageVector = MiuixIcons.Months, contentDescription = "RFCOMM debug")
                    }
                    IconButton(
                        onClick = {
                            if (!state.restartingScopes) actions.onShowRestartScopeDialog()
                        }
                    ) {
                        Icon(imageVector = MiuixIcons.Refresh, contentDescription = "Restart scope")
                    }
                },
            )
        },
    ) { pagePadding ->
        HomePage(
            modifier = Modifier
                .overScrollVertical()
                .nestedScroll(scrollBehavior.nestedScrollConnection),
            xposedService = state.xposedService,
            bluetoothServiceResponsive = state.headphone.ownershipVerified,
            bluetoothEnabled = state.bluetoothEnabled,
            bondedDeviceCount = state.bondedDeviceCount,
            onBluetoothStatusClick = actions.onBluetoothStatusClick,
            onPairedBluetoothClick = actions.onPairedBluetoothClick,
            contentPadding = pagePadding,
            bottomContentPadding = state.pageBottomContentPadding,
        )
    }
}

@Composable
private fun EarphonesTabShell(
    state: MainTabsState,
    actions: MainTabsActions,
    isLandscapeDetail: Boolean,
    boxImagePath: String?,
    onOpenPodImageConfig: () -> Unit,
) {
    val scrollBehavior = MiuixScrollBehavior(rememberTopAppBarState())
    Scaffold(
        topBar = {
            if (!isLandscapeDetail) {
                TopAppBar(
                    title = state.headphone.title.ifEmpty { stringResource(R.string.pod_info) },
                    largeTitle = state.headphone.title.ifEmpty { stringResource(R.string.pod_info) },
                    scrollBehavior = scrollBehavior,
                    navigationIcon = {
                        if (state.showEarphoneDetail) {
                            IconButton(onClick = actions.onBackToDevicePicker) {
                                Icon(imageVector = MiuixIcons.Back, contentDescription = "Back")
                            }
                        }
                    },
                    actions = {
                        if (state.showEarphoneDetail) {
                            EarphoneDetailActions(
                                onOpenPodImageConfig = onOpenPodImageConfig,
                                onOpenSystemHeadsetSettings = actions.onOpenSystemHeadsetSettings,
                            )
                        }
                    },
                )
            }
        },
    ) { pagePadding ->
        EarphonesTabPage(state, actions, boxImagePath, pagePadding, scrollBehavior.nestedScrollConnection)
    }
}

@Composable
private fun SettingsTabPage(state: MainTabsState, actions: MainTabsActions) {
    val scrollBehavior = MiuixScrollBehavior(rememberTopAppBarState())
    Scaffold(
        topBar = {
            TopAppBar(
                title = stringResource(R.string.settings),
                largeTitle = stringResource(R.string.settings),
                scrollBehavior = scrollBehavior,
            )
        },
    ) { pagePadding ->
        SettingsPage(
            modifier = Modifier
                .overScrollVertical()
                .nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(
                top = pagePadding.calculateTopPadding(),
                bottom = state.pageBottomContentPadding,
            ),
            state = state,
            actions = actions,
        )
    }
}

@Composable
private fun LandscapeDetailActions(
    onBackToDevicePicker: () -> Unit,
    onOpenPodImageConfig: () -> Unit,
    onOpenSystemHeadsetSettings: () -> Unit,
) {
    IconButton(
        modifier = Modifier
            .padding(top = 8.dp, start = 8.dp)
            .zIndex(1f),
        onClick = onBackToDevicePicker,
    ) {
        Icon(imageVector = MiuixIcons.Back, contentDescription = "Back")
    }
    Box(Modifier.fillMaxSize()) {
        IconButton(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 8.dp, end = 56.dp)
                .zIndex(1f),
            onClick = onOpenPodImageConfig,
        ) {
            Icon(
                imageVector = MiuixIcons.Edit,
                contentDescription = stringResource(R.string.custom_pod_images),
            )
        }
        IconButton(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 8.dp, end = 8.dp)
                .zIndex(1f),
            onClick = onOpenSystemHeadsetSettings,
        ) {
            Icon(
                imageVector = MiuixIcons.Settings,
                contentDescription = stringResource(R.string.click_action_system_settings),
            )
        }
    }
}

@Composable
private fun EarphoneDetailActions(
    onOpenPodImageConfig: () -> Unit,
    onOpenSystemHeadsetSettings: () -> Unit,
) {
    IconButton(onClick = onOpenPodImageConfig) {
        Icon(
            imageVector = MiuixIcons.Edit,
            modifier = Modifier.size(23.dp),
            contentDescription = stringResource(R.string.custom_pod_images),
        )
    }
    IconButton(onClick = onOpenSystemHeadsetSettings) {
        Icon(
            imageVector = MiuixIcons.Settings,
            contentDescription = stringResource(R.string.click_action_system_settings),
        )
    }
}

private val restartScopeOptions = listOf(
    RestartScope("com.android.bluetooth", "Bluetooth"),
    RestartScope("com.milink.service", "MiLink Service"),
    RestartScope("com.xiaomi.bluetooth", "Mi Bluetooth"),
)
