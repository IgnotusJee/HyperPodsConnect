package org.hyperpods.connect.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.ui.NavDisplay
import org.hyperpods.connect.HyperPodsConnectApp
import org.hyperpods.connect.R
import org.hyperpods.connect.config.ConfigManager
import org.hyperpods.connect.config.DeviceArtworkSelector
import org.hyperpods.connect.config.DeviceArtworkSource
import org.hyperpods.connect.config.PodImagePrefs
import org.hyperpods.connect.config.PodImageResource
import org.hyperpods.connect.ipc.HeadphoneSnapshotReceiver
import org.hyperpods.connect.ipc.HeadphoneCommandClient
import org.hyperpods.connect.ipc.sendIdentitySharedBroadcast
import moe.chenxy.headphones.core.feature.EqualizerPreset
import moe.chenxy.headphones.core.feature.EqualizerCurve
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.feature.SpatialAudioMode
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.core.feature.NoiseControlMode
import org.hyperpods.connect.ui.pages.AboutPage
import org.hyperpods.connect.ui.pages.DeviceCapabilitiesPage
import org.hyperpods.connect.ui.pages.EqualizerPage
import org.hyperpods.connect.runtime.bluetoothprocess.driver.DefaultDriverCatalog
import org.hyperpods.connect.integration.HyperOsOfficialIslandConfig
import org.hyperpods.connect.ui.pages.RfcommDebugPage
import org.hyperpods.connect.ui.pages.ThemeSettingsPage
import org.hyperpods.connect.ui.state.HeadphoneUiStore
import org.hyperpods.connect.utils.RootManager
import org.hyperpods.connect.ipc.ModuleConfigContract
import org.hyperpods.connect.ipc.RfcommDiagnosticsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.basic.rememberTopAppBarState
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Back
import top.yukonga.miuix.kmp.icon.extended.Delete
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical

sealed interface Screen : NavKey {
    data object Main : Screen
    data object About : Screen
    data object Theme : Screen
    data object DeviceCapabilities : Screen
    data object Equalizer : Screen
    data object RfcommDebug : Screen
}

@SuppressLint("UnusedMaterial3ScaffoldPaddingParameter")
@Composable
fun MainUI(
    backStack: SnapshotStateList<Screen>,
    themeMode: MutableState<Int> = mutableStateOf(0),
    onThemeModeChange: (Int) -> Unit = {},
    accentMode: MutableState<Int> = mutableStateOf(0),
    onAccentModeChange: (Int) -> Unit = {},
    floatingBottomBar: MutableState<Boolean> = mutableStateOf(false),
    onFloatingBottomBarChange: (Boolean) -> Unit = {},
    blurBottomBar: MutableState<Boolean> = mutableStateOf(false),
    onBlurBottomBarChange: (Boolean) -> Unit = {},
    appLanguage: MutableState<Int> = mutableStateOf(AppLocale.SYSTEM),
    onAppLanguageChange: (Int) -> Unit = {},
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val headphoneUiState = HeadphoneUiStore.state.collectAsState().value
    val commandTarget = headphoneUiState.commandTarget()

    val tabs = remember { MainTab.entries.toList() }
    var selectedTab by remember { mutableStateOf(MainTab.Module) }
    var hasAppliedDefaultTab by remember { mutableStateOf(false) }
    var bluetoothState by remember { mutableStateOf(readBluetoothState(context)) }
    var xposedService by remember { mutableStateOf(HyperPodsConnectApp.xposedService) }
    var showDevicePicker by remember { mutableStateOf(false) }
    var showRestartScopeDialog by remember { mutableStateOf(false) }
    var restartingScopes by remember { mutableStateOf(false) }
    val connectingDeviceAddress = HeadphoneCommandClient.selection.collectAsState().value?.address
    val showConnectErrorDialog = HeadphoneUiStore.store.selectionRejected.collectAsState().value
    val backgroundColor = appBackground()
    val overlayBottomBar = floatingBottomBar.value || blurBottomBar.value
    val pageBottomContentPadding = if (overlayBottomBar) 104.dp else 28.dp
    val backdrop = if (blurBottomBar.value) {
        rememberLayerBackdrop {
            drawRect(backgroundColor)
            drawContent()
        }
    } else {
        null
    }

    // Auto game mode preference (persisted)
    val prefs = remember { context.getSharedPreferences(ConfigManager.PREFS_NAME, Context.MODE_PRIVATE) }
    val appConfig = remember { ConfigManager.refreshFromPrefs(prefs) }
    val autoGameMode = remember { mutableStateOf(appConfig.autoLowLatencyEnabled) }
    val notificationClickAction = remember { mutableStateOf(appConfig.notificationClickAction) }
    val moreClickAction = remember { mutableStateOf(appConfig.moreClickAction) }
    val desktopIconHidden = remember { mutableStateOf(isLauncherIconHidden(context)) }
    val logLevel = remember { mutableStateOf(appConfig.logLevel) }
    val hyperOsPresentationTypeId = remember { mutableStateOf(appConfig.hyperOsPresentationTypeId) }
    val islandMode = remember { mutableStateOf(appConfig.islandMode) }
    val islandShowTimings = remember { mutableStateOf(appConfig.islandShowTimings) }
    val connectionPopupEnabled = remember { mutableStateOf(appConfig.connectionPopupEnabled) }
    val earphonePrefs = remember { mutableStateOf(PodImagePrefs.load(prefs)) }
    val adaptiveCapabilityOverride = remember { mutableStateOf(appConfig.adaptiveCapabilityOverride) }
    val spatialAudioCapabilityOverride = remember { mutableStateOf(appConfig.spatialAudioCapabilityOverride) }
    val spatialSoundSwitchCapabilityOverride = remember { mutableStateOf(appConfig.spatialSoundSwitchCapabilityOverride) }

    val connectedDeviceAddress = headphoneUiState.address.orEmpty().takeIf { headphoneUiState.connected }.orEmpty()
    val showEarphoneDetail = headphoneUiState.connected && !showDevicePicker

    LaunchedEffect(commandTarget, connectedDeviceAddress, connectingDeviceAddress) {
        if (commandTarget != null && !showConnectErrorDialog &&
            (connectingDeviceAddress == null || connectingDeviceAddress.equals(connectedDeviceAddress, ignoreCase = true))
        ) {
            showDevicePicker = false
        }
    }

    LaunchedEffect(commandTarget, connectedDeviceAddress, headphoneUiState.title) {
        if (commandTarget != null) {
            earphonePrefs.value = PodImagePrefs.upsertConnected(prefs, xposedService,
                connectedDeviceAddress, headphoneUiState.title)
        }
    }

    LaunchedEffect(headphoneUiState.connected) {
        if (!hasAppliedDefaultTab) {
            selectedTab = if (headphoneUiState.connected) MainTab.Earphones else MainTab.Module
            hasAppliedDefaultTab = true
        }
    }

    val bluetoothStateReceiver = remember {
        object : BroadcastReceiver() {
            override fun onReceive(p0: Context?, p1: Intent?) {
                if (
                    p1?.action == BluetoothAdapter.ACTION_STATE_CHANGED ||
                    p1?.action == BluetoothDevice.ACTION_BOND_STATE_CHANGED
                ) bluetoothState = readBluetoothState(context)
            }
        }
    }

    DisposableEffect(Unit) {
        val serviceListener: (io.github.libxposed.service.XposedService?) -> Unit = { service ->
            xposedService = service
        }
        HyperPodsConnectApp.addServiceListener(serviceListener)

        context.registerReceiver(bluetoothStateReceiver, IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }, Context.RECEIVER_EXPORTED)

        HeadphoneSnapshotReceiver.requestSnapshot(context)

        onDispose {
            sendBluetoothModuleBroadcast(context, RfcommDiagnosticsContract.ACTION_LOCK_ON_UI_CLOSE)
            try {
                context.unregisterReceiver(bluetoothStateReceiver)
            } catch (_: Exception) {}
            HyperPodsConnectApp.removeServiceListener(serviceListener)
        }
    }

    fun setAncMode(mode: NoiseControlMode) {
        HeadphoneCommandClient.execute(context, commandTarget ?: return, FeatureCommand.SetNoiseControl(mode))
    }

    fun setAmbientSoundLevel(level: Int) {
        HeadphoneCommandClient.execute(context, commandTarget ?: return, FeatureCommand.SetAmbientSoundLevel(level))
    }

    fun setGameMode(enabled: Boolean) {
        HeadphoneCommandClient.execute(context, commandTarget ?: return, FeatureCommand.SetLowLatency(enabled))
    }

    fun setTransparencyVocalEnhancement(enabled: Boolean) {
        HeadphoneCommandClient.execute(
            context,
            commandTarget ?: return,
            FeatureCommand.SetTransparencyVocalEnhancement(enabled),
        )
    }

    fun requestControlSession(context: Context, device: BluetoothDevice) {
        HeadphoneCommandClient.selectDevice(context, device)
    }

    fun onDeviceSelected(device: BluetoothDevice) {
        showDevicePicker = true
        selectedTab = MainTab.Earphones
        requestControlSession(context, device)
    }

    fun setSpatialAudioMode(mode: SpatialAudioMode) {
        HeadphoneCommandClient.execute(context, commandTarget ?: return, FeatureCommand.SetSpatialAudio(mode))
    }

    fun setSpatialSoundSwitch(enabled: Boolean) {
        HeadphoneCommandClient.execute(
            context,
            commandTarget ?: return,
            FeatureCommand.SetSpatialSoundSwitch(enabled),
        )
    }

    fun setEqPreset(presetId: String) {
        HeadphoneCommandClient.execute(
            context,
            commandTarget ?: return,
            FeatureCommand.SetEqualizerPreset(EqualizerPreset(presetId)),
        )
    }

    fun setEqCurve(curve: EqualizerCurve) {
        HeadphoneCommandClient.execute(
            context,
            commandTarget ?: return,
            FeatureCommand.SetEqualizerCurve(curve),
        )
    }

    fun renameEqPreset(presetId: String, name: String) {
        HeadphoneCommandClient.execute(
            context,
            commandTarget ?: return,
            FeatureCommand.RenameEqualizerPreset(EqualizerPreset(presetId, name)),
        )
    }

    fun deleteEqPreset(presetId: String) {
        HeadphoneCommandClient.execute(
            context,
            commandTarget ?: return,
            FeatureCommand.DeleteEqualizerPreset(presetId),
        )
    }

    fun setDualDeviceConnection(enabled: Boolean) {
        HeadphoneCommandClient.execute(
            context,
            commandTarget ?: return,
            FeatureCommand.SetDualDeviceConnection(enabled),
        )
    }

    fun onDeviceDisconnect(device: BluetoothDevice) {
        HeadphoneCommandClient.disconnectDevice(context, device)
    }

    fun onConnectedDeviceClick() {
        if (connectedDeviceAddress.isBlank()) return
        showDevicePicker = false
        selectedTab = MainTab.Earphones
        runCatching {
            BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(connectedDeviceAddress)
        }.getOrNull()?.let { requestControlSession(context, it) }
    }

    fun backToDevicePicker() {
        showDevicePicker = true
    }

    fun openBluetoothSettings() {
        val action = if (bluetoothState.enabled) Settings.ACTION_BLUETOOTH_SETTINGS else BluetoothAdapter.ACTION_REQUEST_ENABLE
        Intent(action).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(this) }
                .onFailure { Toast.makeText(context, R.string.connect_failed, Toast.LENGTH_SHORT).show() }
        }
    }

    fun openDevicePicker() {
        showDevicePicker = true
        selectedTab = MainTab.Earphones
    }

    @SuppressLint("MissingPermission")
    fun openSystemHeadsetSettings() {
        val address = connectedDeviceAddress
        if (address.isBlank()) {
            Toast.makeText(context, R.string.connect_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val device = runCatching {
            BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(address)
        }.getOrNull()
        if (device == null) {
            Toast.makeText(context, R.string.connect_failed, Toast.LENGTH_SHORT).show()
            return
        }
        Intent().apply {
            setClassName("com.android.settings", "com.android.settings.bluetooth.MiuiHeadsetActivity")
            putExtra("android.bluetooth.device.extra.DEVICE", device)
            putExtra("bluetoothaddress", device.address)
            putExtra("MIUI_HEADSET_SUPPORT", HyperOsOfficialIslandConfig.supportDescriptor)
            putExtra("COME_FROM", "MIUI_BLUETOOTH_SETTINGS")
            putExtra("DEVICE_ID", HyperOsOfficialIslandConfig.presentationTypeId)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(this) }
                .onFailure { Toast.makeText(context, R.string.connect_failed, Toast.LENGTH_SHORT).show() }
        }
    }

    fun savePodImages(
        address: String,
        name: String,
        images: Map<PodImageResource, Uri?>,
        clearedImages: Set<PodImageResource>,
    ) {
        earphonePrefs.value = PodImagePrefs.saveImages(context, prefs, xposedService, address, name, images, clearedImages)
    }

    fun saveOfficialPodImages(
        address: String,
        name: String,
        selector: DeviceArtworkSelector,
        images: Map<PodImageResource, ByteArray>,
        source: DeviceArtworkSource = DeviceArtworkSource.OFFICIAL_CDN,
    ) {
        earphonePrefs.value = PodImagePrefs.saveOfficialImages(
            context = context,
            prefs = prefs,
            service = xposedService,
            address = address,
            name = name,
            selector = selector.copy(firmware = headphoneUiState.firmware),
            images = images,
            source = source,
        )
    }

    LaunchedEffect(
        commandTarget,
        headphoneUiState.vendorId,
        headphoneUiState.address,
        headphoneUiState.title,
        headphoneUiState.firmware,
        headphoneUiState.deviceColorId,
    ) {
        val state = headphoneUiState
        val address = state.address.orEmpty()
        if (commandTarget == null || address.isBlank()) {
            return@LaunchedEffect
        }
        val resolved = withContext(Dispatchers.IO) {
            val network = DefaultDriverCatalog.resolveOfficialArtwork(
                state.vendorId,
                state.title,
                state.deviceColorId,
            ) ?: return@withContext null
            val images = RootManager.readOfficialNetworkImages(network)
                ?: return@withContext null
            network.selector to images
        } ?: return@LaunchedEffect
        saveOfficialPodImages(
            address,
            state.title,
            resolved.first,
            resolved.second,
            DeviceArtworkSource.OFFICIAL_CDN,
        )
    }

    fun restartScopes(packages: List<String>) {
        if (packages.isEmpty() || restartingScopes) return
        restartingScopes = true
        coroutineScope.launch {
            val success = withContext(Dispatchers.IO) {
                RootManager.restartPackages(packages)
            }
            restartingScopes = false
            showRestartScopeDialog = false
            if (success && "com.android.bluetooth" in packages) {
                showDevicePicker = true
                selectedTab = MainTab.Earphones
                HeadphoneSnapshotReceiver.requestSnapshot(context)
            }
            Toast.makeText(
                context,
                if (success) R.string.restart_scope_success else R.string.restart_scope_failed,
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    val entryProvider = entryProvider<Screen> {
        entry<Screen.Main> {
            MainTabsScaffold(
                state = MainTabsState(
                    tabs = tabs,
                    selectedTab = selectedTab,
                    floatingBottomBar = floatingBottomBar.value,
                    blurBottomBar = blurBottomBar.value,
                    backdrop = backdrop,
                    backgroundColor = backgroundColor,
                    overlayBottomBar = overlayBottomBar,
                    pageBottomContentPadding = pageBottomContentPadding,
                    xposedService = xposedService,
                    bluetoothEnabled = bluetoothState.enabled,
                    bondedDeviceCount = bluetoothState.bondedCount,
                    showEarphoneDetail = showEarphoneDetail,
                    earphonePrefs = earphonePrefs.value,
                    connectingDeviceAddress = connectingDeviceAddress,
                    showConnectErrorDialog = showConnectErrorDialog,
                    desktopIconHidden = desktopIconHidden.value,
                    logLevel = logLevel.value,
                    islandMode = islandMode.value,
                    islandShowTimings = islandShowTimings.value,
                    connectionPopupEnabled = connectionPopupEnabled.value,
                    appLanguage = appLanguage.value,
                    autoGameMode = autoGameMode.value,
                    notificationClickAction = notificationClickAction.value,
                    moreClickAction = moreClickAction.value,
                    adaptiveCapabilityOverride = adaptiveCapabilityOverride.value,
                    spatialAudioCapabilityOverride = spatialAudioCapabilityOverride.value,
                    spatialSoundSwitchCapabilityOverride = spatialSoundSwitchCapabilityOverride.value,
                    hyperOsPresentationTypeId = hyperOsPresentationTypeId.value,
                    showRestartScopeDialog = showRestartScopeDialog,
                    restartingScopes = restartingScopes,
                    headphone = headphoneUiState,
                ),
                actions = MainTabsActions(
                    onTabSelected = { selectedTab = it },
                    onBluetoothStatusClick = { openBluetoothSettings() },
                    onPairedBluetoothClick = { openDevicePicker() },
                    onAncModeChange = { setAncMode(it) },
                    onAmbientSoundLevelChange = { setAmbientSoundLevel(it) },
                    onTransparencyVocalEnhancementChange = { setTransparencyVocalEnhancement(it) },
                    onGameModeChange = { setGameMode(it) },
                    onSpatialAudioModeChange = { setSpatialAudioMode(it) },
                    onSpatialSoundSwitchChange = { setSpatialSoundSwitch(it) },
                    onOpenEqualizer = { backStack.add(Screen.Equalizer) },
                    onDualDeviceConnectionChange = { setDualDeviceConnection(it) },
                    onDeviceSelected = { onDeviceSelected(it) },
                    onConnectedDeviceClick = { onConnectedDeviceClick() },
                    onDeviceDisconnect = { onDeviceDisconnect(it) },
                    onDismissConnectError = HeadphoneUiStore.store::dismissSelectionError,
                    onDesktopIconHiddenChange = {
                        desktopIconHidden.value = it
                        setLauncherIconHidden(context, it)
                    },
                    onLogLevelChange = {
                        logLevel.value = it
                        ConfigManager.updateLogLevel(prefs, xposedService, it)
                        ModuleConfigContract.invalidate(context, "com.android.bluetooth")
                        ModuleConfigContract.invalidate(context, "com.milink.service")
                        ModuleConfigContract.invalidate(context, "com.xiaomi.bluetooth")
                    },
                    onIslandModeChange = {
                        islandMode.value = it
                        ConfigManager.updateIslandMode(prefs, xposedService, it)
                        ModuleConfigContract.invalidate(context, "com.android.bluetooth")
                        ModuleConfigContract.invalidate(context, "com.xiaomi.bluetooth")
                    },
                    onIslandShowTimingsChange = {
                        islandShowTimings.value = it
                        ConfigManager.updateIslandShowTimings(prefs, xposedService, it)
                        ModuleConfigContract.invalidate(context, "com.android.bluetooth")
                    },
                    onConnectionPopupEnabledChange = {
                        connectionPopupEnabled.value = it
                        ConfigManager.updateConnectionPopupEnabled(prefs, xposedService, it)
                        ModuleConfigContract.invalidate(context, "com.android.bluetooth")
                    },
                    onAppLanguageChange = {
                        appLanguage.value = it
                        onAppLanguageChange(it)
                    },
                    onAutoGameModeChange = {
                        autoGameMode.value = it
                        ConfigManager.updateAutoLowLatency(prefs, xposedService, it)
                        ModuleConfigContract.invalidate(context, "com.android.bluetooth")
                    },
                    onNotificationClickActionChange = {
                        notificationClickAction.value = it
                        ConfigManager.updateNotificationClickAction(prefs, xposedService, it)
                        ModuleConfigContract.invalidate(context, "com.xiaomi.bluetooth")
                    },
                    onMoreClickActionChange = {
                        moreClickAction.value = it
                        ConfigManager.updateMoreClickAction(prefs, xposedService, it)
                    },
                    onOpenDeviceCapabilities = { backStack.add(Screen.DeviceCapabilities) },
                    onOpenRfcommDebug = { backStack.add(Screen.RfcommDebug) },
                    onHyperOsPresentationTypeIdChange = {
                        hyperOsPresentationTypeId.value = it
                        ConfigManager.updateHyperOsPresentationTypeId(prefs, xposedService, it)
                        ModuleConfigContract.invalidate(context, "com.android.bluetooth")
                        ModuleConfigContract.invalidate(context, "com.android.settings")
                        ModuleConfigContract.invalidate(context, "com.milink.service")
                        ModuleConfigContract.invalidate(context, "com.xiaomi.bluetooth")
                    },
                    onOpenTheme = { backStack.add(Screen.Theme) },
                    onOpenAbout = { backStack.add(Screen.About) },
                    onShowRestartScopeDialog = { showRestartScopeDialog = true },
                    onDismissRestartScopeDialog = { showRestartScopeDialog = false },
                    onRestartScopes = { restartScopes(it) },
                    onBackToDevicePicker = { backToDevicePicker() },
                    onOpenSystemHeadsetSettings = { openSystemHeadsetSettings() },
                    onSavePodImages = { address, name, images, clearedImages ->
                        savePodImages(address, name, images, clearedImages)
                    },
                ),
            )
        }
        entry<Screen.Equalizer> {
            val equalizerScrollBehavior = MiuixScrollBehavior(rememberTopAppBarState())
            val equalizer = headphoneUiState.feature(FeatureId.EQUALIZER.name)
                ?.let { it.copy(writable = it.writable && commandTarget != null) }

            Scaffold(
                topBar = {
                    TopAppBar(
                        title = stringResource(R.string.eq_page_title),
                        largeTitle = stringResource(R.string.eq_page_title),
                        scrollBehavior = equalizerScrollBehavior,
                        navigationIcon = {
                            IconButton(onClick = { backStack.removeLast() }) {
                                Icon(imageVector = MiuixIcons.Back, contentDescription = "Back")
                            }
                        },
                    )
                },
            ) { padding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(backgroundColor)
                        .padding(padding),
                ) {
                    if (equalizer != null) {
                        key(commandTarget) {
                            EqualizerPage(
                                feature = equalizer,
                                curveState = headphoneUiState.equalizerCurve.takeIf { commandTarget != null },
                                onPresetChange = { setEqPreset(it) },
                                onCurveChange = { setEqCurve(it) },
                                onPresetRename = { presetId, name -> renameEqPreset(presetId, name) },
                                onPresetDelete = { deleteEqPreset(it) },
                                modifier = Modifier
                                    .overScrollVertical()
                                    .nestedScroll(equalizerScrollBehavior.nestedScrollConnection),
                            )
                        }
                    }
                }
            }
        }
        entry<Screen.About> {
            val aboutScrollBehavior = MiuixScrollBehavior(rememberTopAppBarState())

            Scaffold(
                topBar = {
                    TopAppBar(
                        title = stringResource(R.string.about),
                        largeTitle = stringResource(R.string.about),
                        scrollBehavior = aboutScrollBehavior,
                        navigationIcon = {
                            IconButton(onClick = { backStack.removeLast() }) {
                                Icon(imageVector = MiuixIcons.Back, contentDescription = "Back")
                            }
                        }
                    )
                }
            ) { padding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(backgroundColor)
                        .padding(padding),
                ) {
                    AboutPage(
                        modifier = Modifier
                            .overScrollVertical()
                            .nestedScroll(aboutScrollBehavior.nestedScrollConnection),
                        contentPadding = PaddingValues(bottom = pageBottomContentPadding),
                    )
                }
            }
        }
        entry<Screen.Theme> {
            val themeScrollBehavior = MiuixScrollBehavior(rememberTopAppBarState())

            Scaffold(
                topBar = {
                    TopAppBar(
                        title = stringResource(R.string.theme_title),
                        largeTitle = stringResource(R.string.theme_title),
                        scrollBehavior = themeScrollBehavior,
                        navigationIcon = {
                            IconButton(onClick = { backStack.removeLast() }) {
                                Icon(imageVector = MiuixIcons.Back, contentDescription = "Back")
                            }
                        }
                    )
                }
            ) { padding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(backgroundColor)
                        .padding(padding),
                ) {
                    ThemeSettingsPage(
                        modifier = Modifier
                            .overScrollVertical()
                            .nestedScroll(themeScrollBehavior.nestedScrollConnection),
                        contentPadding = PaddingValues(bottom = pageBottomContentPadding),
                        themeMode = themeMode,
                        onThemeModeChange = onThemeModeChange,
                        accentMode = accentMode,
                        onAccentModeChange = onAccentModeChange,
                        floatingBottomBar = floatingBottomBar,
                        onFloatingBottomBarChange = onFloatingBottomBarChange,
                        blurBottomBar = blurBottomBar,
                        onBlurBottomBarChange = onBlurBottomBarChange,
                    )
                }
            }
        }
        entry<Screen.DeviceCapabilities> {
            val capabilitiesScrollBehavior = MiuixScrollBehavior(rememberTopAppBarState())

            Scaffold(
                topBar = {
                    TopAppBar(
                        title = stringResource(R.string.device_capabilities),
                        largeTitle = stringResource(R.string.device_capabilities),
                        scrollBehavior = capabilitiesScrollBehavior,
                        navigationIcon = {
                            IconButton(onClick = { backStack.removeLast() }) {
                                Icon(imageVector = MiuixIcons.Back, contentDescription = "Back")
                            }
                        }
                    )
                }
            ) { padding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(backgroundColor)
                        .padding(padding),
                ) {
                    DeviceCapabilitiesPage(
                        modifier = Modifier
                            .overScrollVertical()
                            .nestedScroll(capabilitiesScrollBehavior.nestedScrollConnection),
                        contentPadding = PaddingValues(bottom = pageBottomContentPadding),
                        adaptiveCapabilityOverride = adaptiveCapabilityOverride,
                        onAdaptiveCapabilityOverrideChange = {
                            adaptiveCapabilityOverride.value = it
                            ConfigManager.updateAdaptiveCapabilityOverride(prefs, xposedService, it)
                            ModuleConfigContract.invalidate(context, "com.android.bluetooth")
                            if (it == ConfigManager.CAPABILITY_OVERRIDE_FORCE_DISABLED &&
                                headphoneUiState.feature(FeatureId.NOISE_CONTROL.name)?.confirmed == NoiseControlMode.ADAPTIVE.name
                            ) {
                                setAncMode(NoiseControlMode.NOISE_CANCELLATION)
                            }
                        },
                        spatialAudioCapabilityOverride = spatialAudioCapabilityOverride,
                        onSpatialAudioCapabilityOverrideChange = {
                            spatialAudioCapabilityOverride.value = it
                            ConfigManager.updateSpatialAudioCapabilityOverride(prefs, xposedService, it)
                            ModuleConfigContract.invalidate(context, "com.android.bluetooth")
                        },
                        spatialSoundSwitchCapabilityOverride = spatialSoundSwitchCapabilityOverride,
                        onSpatialSoundSwitchCapabilityOverrideChange = {
                            spatialSoundSwitchCapabilityOverride.value = it
                            ConfigManager.updateSpatialSoundSwitchCapabilityOverride(prefs, xposedService, it)
                            ModuleConfigContract.invalidate(context, "com.android.bluetooth")
                        },
                    )
                }
            }
        }
        entry<Screen.RfcommDebug> {
            val rfcommScrollBehavior = MiuixScrollBehavior(rememberTopAppBarState())
            var clearRfcommLogsRequest by remember { mutableIntStateOf(0) }

            Scaffold(
                topBar = {
                    TopAppBar(
                        title = "RFCOMM 璋冭瘯",
                        largeTitle = "RFCOMM 璋冭瘯",
                        scrollBehavior = rfcommScrollBehavior,
                        navigationIcon = {
                            IconButton(onClick = { backStack.removeLast() }) {
                                Icon(imageVector = MiuixIcons.Back, contentDescription = "Back")
                            }
                        },
                        actions = {
                            IconButton(onClick = { clearRfcommLogsRequest++ }) {
                                Icon(imageVector = MiuixIcons.Delete, contentDescription = "Clear logs")
                            }
                        }
                    )
                }
            ) { padding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(backgroundColor)
                        .padding(padding),
                ) {
                    RfcommDebugPage(
                        modifier = Modifier.nestedScroll(rfcommScrollBehavior.nestedScrollConnection),
                        contentPadding = PaddingValues(0.dp),
                        clearRequest = clearRfcommLogsRequest,
                    )
                }
            }
        }
    }

    val entries = rememberDecoratedNavEntries(
        backStack = backStack,
        entryProvider = entryProvider
    )

    NavDisplay(
        entries = entries,
        onBack = {
            if (backStack.size > 1) {
                backStack.removeLast()
            } else {
                (context as? Activity)?.finish()
            }
        }
    )
}

@Composable
fun appBackground(): Color = MiuixTheme.colorScheme.surface

private data class BluetoothSummary(
    val enabled: Boolean,
    val bondedCount: Int,
)

@android.annotation.SuppressLint("MissingPermission")
private fun readBluetoothState(context: Context): BluetoothSummary {
    val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    return runCatching {
        BluetoothSummary(
            enabled = adapter?.isEnabled == true,
            bondedCount = adapter?.bondedDevices?.size ?: 0,
        )
    }.getOrDefault(BluetoothSummary(enabled = false, bondedCount = 0))
}

private fun sendBluetoothModuleBroadcast(context: Context, action: String) {
    listOf("com.android.bluetooth", "com.xiaomi.bluetooth").forEach { packageName ->
        Intent(action).apply {
            setPackage(packageName)
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            context.sendIdentitySharedBroadcast(this)
        }
    }
}

private fun isLauncherIconHidden(context: Context): Boolean {
    val component = ComponentName(context, "org.hyperpods.connect.LauncherActivity")
    val state = context.packageManager.getComponentEnabledSetting(component)
    return state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
}

private fun setLauncherIconHidden(context: Context, hidden: Boolean) {
    val component = ComponentName(context, "org.hyperpods.connect.LauncherActivity")
    val state = if (hidden) {
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    } else {
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    }
    context.packageManager.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
}
