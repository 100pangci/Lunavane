package nova.lunavane.ui

import androidx.compose.ui.text.style.TextAlign
import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import nova.lunavane.ui.components.TabContentWidth
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import nova.lunavane.ui.components.ScreenTabs
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import nova.lunavane.BootStartupNotice
import nova.lunavane.BootStartupSettings
import nova.lunavane.automation.AutomationState
import nova.lunavane.automation.ConnectionAutomationSnapshot
import nova.lunavane.automation.TrustedWifiProfile
import nova.lunavane.ConfigurationApplyMode
import nova.lunavane.ConfigurationImportSession
import nova.lunavane.DiagnosticEntry
import nova.lunavane.InfrastructureSnapshot
import nova.lunavane.InstalledApplicationList
import nova.lunavane.R
import nova.lunavane.SavedNetwork
import nova.lunavane.TunnelUiState
import nova.lunavane.ui.components.BrandMark
import nova.lunavane.vpn.TrafficRoutingConfig

internal enum class AppTab {
    HOME,
    NETWORKS,
    MOON,
    DIAGNOSTICS,
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LunavaneApp(
    state: TunnelUiState,
    diagnostics: List<DiagnosticEntry>,
    profiles: List<SavedNetwork>,
    enabledNetworkIds: Set<String>,
    routeRules: Map<String, String>,
    trafficRouting: TrafficRoutingConfig,
    installedApplications: InstalledApplicationList,
    configurationPreview: ConfigurationImportSession?,
    configurationImportError: String?,
    configurationMessageIsError: Boolean,
    trafficRoutingApplying: Boolean,
    trafficRoutingApplyFailed: Boolean,
    actionPending: Boolean,
    connectPending: Boolean,
    pendingNetworkId: String,
    permissionDenied: Boolean,
    themeMode: ThemeMode,
    dynamicColor: Boolean,
    dynamicColorSupported: Boolean,
    appVersion: String,
    bootSettings: BootStartupSettings,
    bootNotice: BootStartupNotice?,
    automationSettings: ConnectionAutomationSnapshot,
    automationState: AutomationState,
    automationBlocked: String?,
    wifiPermissionDenied: Boolean,
    wifiLocationOff: Boolean,
    wifiBackgroundLocationMissing: Boolean,
    infrastructure: InfrastructureSnapshot,
    infrastructureMessage: String,
    onThemeModeChange: (ThemeMode) -> Unit,
    onSetMobileDataAutoConnect: (Boolean) -> Unit,
    onSetTrustedWifiEnabled: (Boolean) -> Unit,
    onSaveTrustedProfile: (TrustedWifiProfile) -> Unit,
    onDeleteTrustedProfile: (String) -> Unit,
    onSetTrustedProfileEnabled: (String, Boolean) -> Unit,
    onPauseAutomation: () -> Unit,
    onResumeAutomation: () -> Unit,
    onRequestWifiPermission: () -> Unit,
    onRequestBackgroundLocation: () -> Unit,
    onOpenLocationSettings: () -> Unit,
    onRefreshWifiIdentity: () -> Unit,
    onDynamicColorChange: (Boolean) -> Unit,
    onSetStartOnBoot: (Boolean) -> Unit,
    onSetAutoConnectOnBoot: (Boolean) -> Unit,
    onDismissBootNotice: () -> Unit,
    onImportPlanet: () -> Unit,
    onExportPlanet: () -> Unit,
    onUseOfficialPlanet: () -> Unit,
    onUseCustomPlanet: () -> Unit,
    onDeleteCustomPlanet: () -> Unit,
    onImportMoon: () -> Unit,
    onExportMoon: (String) -> Unit,
    onDeleteMoonFile: (String) -> Unit,
    onDeorbitManagedMoon: (String) -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onCancelConnect: () -> Unit,
    onSetNetworkEnabled: (String, Boolean) -> Unit,
    onRetryNetwork: (String) -> Unit,
    onSetRouteRule: (String, String?) -> Boolean,
    onSaveTrafficRouting: (TrafficRoutingConfig) -> Boolean,
    onReloadApplications: () -> Unit,
    onImportConfiguration: () -> Unit,
    onExportConfiguration: (Boolean) -> Unit,
    onDismissConfigurationPreview: () -> Unit,
    onApplyConfiguration: (ConfigurationApplyMode, Boolean, Boolean, Boolean, Boolean) -> Boolean,
    onAddNetwork: (String, String) -> Boolean,
    onRenameNetwork: (String, String) -> Boolean,
    onDeleteNetwork: (String) -> Unit,
    onMoveNetwork: (String, Int) -> Unit,
    onOrbit: (String, String) -> Unit,
    onDeorbit: (String) -> Unit,
    onRemoveMoonLocally: (String) -> Unit,
    onClearDiagnostics: () -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf(AppTab.HOME) }
    var addNetworkRequested by rememberSaveable { mutableStateOf(false) }
    var showWorldFiles by rememberSaveable { mutableStateOf(false) }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var settingsPage by rememberSaveable { mutableStateOf(SettingsPage.ROOT) }
    val motionEnabled = rememberMotionEnabled()
    val saveableStateHolder = rememberSaveableStateHolder()

    fun leaveSettings() {
        if (settingsPage == SettingsPage.ROOT) {
            settingsOpen = false
        } else {
            settingsPage = settingsPage.parent()
        }
    }

    BackHandler(enabled = settingsOpen) {
        leaveSettings()
    }
    BackHandler(enabled = !settingsOpen && tab != AppTab.HOME) {
        tab = AppTab.HOME
    }

    val destination: ShellDestination = if (settingsOpen) {
        ShellDestination.Settings(settingsPage)
    } else {
        ShellDestination.Tab(tab)
    }

    val settingsRootScroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val isSettingsRoot = settingsOpen && settingsPage == SettingsPage.ROOT

    AppScaffold(
        tab = tab,
        onSelect = { tab = it },
        settingsOpen = settingsOpen,
        modifier = Modifier.fillMaxSize().imePadding().then(
            if (isSettingsRoot) Modifier.nestedScroll(settingsRootScroll.nestedScrollConnection) else Modifier,
        ),
        topBar = {
            ShellTopBar(
                destination = destination,
                settingsRootScroll = settingsRootScroll,
                onBack = ::leaveSettings,
                onOpenSettings = {
                    settingsPage = SettingsPage.ROOT
                    settingsOpen = true
                },
            )
        },
    ) { innerPadding ->
        Crossfade(
            targetState = destination,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            animationSpec = if (motionEnabled) tween(180) else snap(),
            label = "app-destination",
        ) { shown ->
            saveableStateHolder.SaveableStateProvider(shown.saveKey) {
                when (shown) {
                    is ShellDestination.Tab -> when (shown.tab) {
                        AppTab.HOME -> HomeScreen(
                            state = state,
                            bootNotice = bootNotice,
                            automationState = automationState,
                            automationBlocked = automationBlocked,
                            onDismissBootNotice = onDismissBootNotice,
                            onResumeAutomation = onResumeAutomation,
                            profiles = profiles,
                            enabledNetworkIds = enabledNetworkIds,
                            actionPending = actionPending,
                            connectPending = connectPending,
                            permissionDenied = permissionDenied,
                            onConnect = onConnect,
                            onDisconnect = onDisconnect,
                            onCancelConnect = onCancelConnect,
                            onOpenNetworks = { tab = AppTab.NETWORKS },
                            onOpenAddNetwork = { addNetworkRequested = true; tab = AppTab.NETWORKS },
                            onOpenDiagnostics = { tab = AppTab.DIAGNOSTICS },
                            onOpenTrustedWifi = {
                                settingsPage = SettingsPage.TRUSTED_WIFI
                                settingsOpen = true
                            },
                        )
                        AppTab.NETWORKS -> NetworksScreen(
                            state = state,
                            profiles = profiles,
                            enabledNetworkIds = enabledNetworkIds,
                            actionPending = actionPending,
                            pendingNetworkId = pendingNetworkId,
                            permissionDenied = permissionDenied,
                            onSetNetworkEnabled = onSetNetworkEnabled,
                            onRetryNetwork = onRetryNetwork,
                            onAddNetwork = onAddNetwork,
                            addRequested = addNetworkRequested,
                            onAddRequestConsumed = { addNetworkRequested = false },
                            onRenameNetwork = onRenameNetwork,
                            onDeleteNetwork = onDeleteNetwork,
                            onMoveNetwork = onMoveNetwork,
                        )
                        AppTab.MOON -> Column(Modifier.fillMaxSize()) {
                            ScreenTabs(
                                labels = listOf(
                                    stringResource(R.string.infrastructure_orbits_tab),
                                    stringResource(R.string.infrastructure_worlds_tab),
                                ),
                                selected = if (showWorldFiles) 1 else 0,
                                onSelect = { showWorldFiles = it == 1 },
                                modifier = Modifier.align(Alignment.CenterHorizontally).padding(horizontal = 16.dp, vertical = 4.dp),
                            )
                            saveableStateHolder.SaveableStateProvider("infrastructure:" + showWorldFiles) {
                                if (showWorldFiles) {
                                    InfrastructurePage(
                                        infrastructure = infrastructure,
                                        message = infrastructureMessage,
                                        tunnelState = state,
                                        onImportPlanet = onImportPlanet,
                                        onExportPlanet = onExportPlanet,
                                        onUseOfficialPlanet = onUseOfficialPlanet,
                                        onUseCustomPlanet = onUseCustomPlanet,
                                        onDeleteCustomPlanet = onDeleteCustomPlanet,
                                        onImportMoon = onImportMoon,
                                        onExportMoon = onExportMoon,
                                        onDeleteMoonFile = onDeleteMoonFile,
                                        onDeorbitMoon = onDeorbitManagedMoon,
                                    )
                                } else {
                                    MoonScreen(
                                        state = state,
                                        onOrbit = onOrbit,
                                        onDeorbit = onDeorbit,
                                        onRemoveLocally = onRemoveMoonLocally,
                                    )
                                }
                            }
                        }
                        AppTab.DIAGNOSTICS -> DiagnosticsScreen(
                            state = state,
                            diagnostics = diagnostics,
                            automationState = automationState,
                            automationBlocked = automationBlocked,
                            onSetRouteRule = onSetRouteRule,
                            onClearDiagnostics = onClearDiagnostics,
                        )
                    }
                    is ShellDestination.Settings -> SettingsScreen(
                        page = shown.page,
                        themeMode = themeMode,
                        dynamicColor = dynamicColor,
                        dynamicColorSupported = dynamicColorSupported,
                        appVersion = appVersion,
                        bootSettings = bootSettings,
                        bootNotice = bootNotice,
                        automationSettings = automationSettings,
                        automationState = automationState,
                        wifiPermissionDenied = wifiPermissionDenied,
                        wifiLocationOff = wifiLocationOff,
                        wifiBackgroundLocationMissing = wifiBackgroundLocationMissing,
                        onSetMobileDataAutoConnect = onSetMobileDataAutoConnect,
                        onSetTrustedWifiEnabled = onSetTrustedWifiEnabled,
                        onSaveTrustedProfile = onSaveTrustedProfile,
                        onDeleteTrustedProfile = onDeleteTrustedProfile,
                        onSetTrustedProfileEnabled = onSetTrustedProfileEnabled,
                        onPauseAutomation = onPauseAutomation,
                        onResumeAutomation = onResumeAutomation,
                        onRequestWifiPermission = onRequestWifiPermission,
                        onRequestBackgroundLocation = onRequestBackgroundLocation,
                        onOpenLocationSettings = onOpenLocationSettings,
                        onRefreshWifiIdentity = onRefreshWifiIdentity,
                        tunnelState = state,
                        profiles = profiles,
                        trafficRouting = trafficRouting,
                        routeRules = routeRules,
                        actionPending = actionPending,
                        onSetRouteRule = onSetRouteRule,
                        trafficRoutingApplying = trafficRoutingApplying,
                        trafficRoutingApplyFailed = trafficRoutingApplyFailed,
                        installedApplications = installedApplications,
                        configurationPreview = configurationPreview,
                        configurationImportError = configurationImportError,
                        configurationMessageIsError = configurationMessageIsError,
                        onThemeModeChange = onThemeModeChange,
                        onDynamicColorChange = onDynamicColorChange,
                        onSetStartOnBoot = onSetStartOnBoot,
                        onSetAutoConnectOnBoot = onSetAutoConnectOnBoot,
                        onDismissBootNotice = onDismissBootNotice,
                        onSaveTrafficRouting = onSaveTrafficRouting,
                        onReloadApplications = onReloadApplications,
                        onImportConfiguration = onImportConfiguration,
                        onExportConfiguration = onExportConfiguration,
                        onDismissConfigurationPreview = onDismissConfigurationPreview,
                        onApplyConfiguration = onApplyConfiguration,
                        onOpenPage = { settingsPage = it },
                    )
                }
            }
        }
    }
}

internal fun useNavigationRail(availableWidth: Dp): Boolean = availableWidth - 80.dp >= 600.dp

@Composable
private fun AppScaffold(
    tab: AppTab,
    onSelect: (AppTab) -> Unit,
    settingsOpen: Boolean,
    modifier: Modifier,
    topBar: @Composable () -> Unit,
    content: @Composable (androidx.compose.foundation.layout.PaddingValues) -> Unit,
) {
    BoxWithConstraints(modifier) {
        val rail = useNavigationRail(maxWidth)
        val railGap = if (maxHeight < 400.dp) 4.dp else 20.dp
        val colors = MaterialTheme.colorScheme
        Row(Modifier.fillMaxSize()) {
            if (rail && !settingsOpen) {
                NavigationRail(containerColor = colors.surfaceContainerLow) {
                    Column(
                        Modifier.fillMaxHeight().verticalScroll(rememberScrollState()).padding(vertical = railGap),
                        verticalArrangement = Arrangement.spacedBy(railGap, Alignment.CenterVertically),
                    ) {
                        AppTab.entries.forEach { entry ->
                            NavigationRailItem(
                                selected = tab == entry,
                                onClick = { onSelect(entry) },
                                icon = { Icon(painterResource(entry.icon), contentDescription = null) },
                                label = { TabLabel(entry) },
                                colors = NavigationRailItemDefaults.colors(
                                    indicatorColor = colors.primaryContainer,
                                    selectedIconColor = colors.onPrimaryContainer,
                                    selectedTextColor = colors.primary,
                                ),
                            )
                        }
                    }
                }
            }
            Scaffold(
                modifier = Modifier.weight(1f),
                containerColor = colors.background,
                topBar = {
                    if (rail && !settingsOpen) {
                        val contentWidth = if (tab == AppTab.HOME) HomeSplitWidth else TabContentWidth
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                            Box(Modifier.widthIn(max = contentWidth + 32.dp)) { topBar() }
                        }
                    } else {
                        topBar()
                    }
                },
                bottomBar = {
                    if (!rail && !settingsOpen) {
                        NavigationBar(containerColor = colors.surfaceContainerLow) {
                            AppTab.entries.forEach { entry ->
                                NavigationBarItem(
                                    selected = tab == entry,
                                    onClick = { onSelect(entry) },
                                    icon = { Icon(painterResource(entry.icon), contentDescription = null) },
                                    label = { TabLabel(entry) },
                                    colors = NavigationBarItemDefaults.colors(
                                        indicatorColor = colors.primaryContainer,
                                        selectedIconColor = colors.onPrimaryContainer,
                                        selectedTextColor = colors.primary,
                                    ),
                                )
                            }
                        }
                    }
                },
                content = content,
            )
        }
    }
}

@Composable
private fun TabLabel(entry: AppTab) {
    Text(
        stringResource(entry.labelRes),
        style = MaterialTheme.typography.labelMedium,
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ShellTopBar(
    destination: ShellDestination,
    settingsRootScroll: TopAppBarScrollBehavior,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val title: String
    val navigationIcon: (@Composable () -> Unit)?
    val showSettings: Boolean
    when (destination) {
        is ShellDestination.Tab -> {
            navigationIcon = null
            showSettings = true
            title = when (destination.tab) {
                AppTab.HOME -> ""
                AppTab.NETWORKS -> stringResource(R.string.nav_networks)
                AppTab.MOON -> stringResource(R.string.infrastructure_settings_title)
                AppTab.DIAGNOSTICS -> stringResource(R.string.nav_diagnostics)
            }
        }
        is ShellDestination.Settings -> {
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                    )
                }
            }
            showSettings = false
            title = when (destination.page) {
                SettingsPage.ROOT -> stringResource(R.string.settings_title)
                SettingsPage.APPEARANCE -> stringResource(R.string.settings_appearance)
                SettingsPage.BOOT -> stringResource(R.string.boot_settings_title)
                SettingsPage.AUTOMATION -> stringResource(R.string.automation_settings_title)
                SettingsPage.ABOUT -> stringResource(R.string.about_title)
                SettingsPage.LICENSES -> stringResource(R.string.licenses_title)
                SettingsPage.ROUTE_RULES -> stringResource(R.string.networks_route_rules_title)
                SettingsPage.TRAFFIC_ROUTING -> stringResource(R.string.traffic_routing_title)
                SettingsPage.CONFIGURATION -> stringResource(R.string.configuration_transfer_title)
                SettingsPage.TRUSTED_WIFI -> stringResource(R.string.automation_trusted_wifi_page_title)
            }
        }
    }

    if (destination is ShellDestination.Settings && destination.page == SettingsPage.ROOT) {
        LargeTopAppBar(
            title = { Text(title) },
            navigationIcon = { navigationIcon?.invoke() },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.background,
                scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ),
            scrollBehavior = settingsRootScroll,
        )
        return
    }

    TopAppBar(
        title = {
            if (destination is ShellDestination.Tab && destination.tab == AppTab.HOME) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BrandMark(size = 34.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            } else {
                Text(text = title)
            }
        },
        navigationIcon = { navigationIcon?.invoke() },
        actions = {
            if (showSettings) {
                FilledTonalIconButton(onClick = onOpenSettings, modifier = Modifier.padding(end = 8.dp)) {
                    Icon(
                        imageVector = Icons.Filled.Settings,
                        contentDescription = stringResource(R.string.action_settings),
                    )
                }
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.background,
            scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    )
}

private sealed interface ShellDestination {
    data class Tab(val tab: AppTab) : ShellDestination
    data class Settings(val page: SettingsPage) : ShellDestination
}

// SaveableStateHolder keys must be Bundle-compatible, so use stable strings.
private val ShellDestination.saveKey: String
    get() = when (this) {
        is ShellDestination.Tab -> "tab:${tab.name}"
        is ShellDestination.Settings -> "settings:${page.name}"
    }

private val AppTab.labelRes: Int
    get() = when (this) {
        AppTab.HOME -> R.string.nav_home
        AppTab.NETWORKS -> R.string.nav_networks
        AppTab.MOON -> R.string.nav_moon
        AppTab.DIAGNOSTICS -> R.string.nav_diagnostics
    }

private val AppTab.icon: Int
    get() = when (this) {
        AppTab.HOME -> R.drawable.ic_luna_home
        AppTab.NETWORKS -> R.drawable.ic_luna_mesh
        AppTab.MOON -> R.drawable.ic_luna_orbit
        AppTab.DIAGNOSTICS -> R.drawable.ic_luna_pulse
    }
