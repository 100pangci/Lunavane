package nova.lunavane.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import nova.lunavane.ui.components.ScreenContentPadding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import nova.lunavane.BootStartupNotice
import nova.lunavane.BootStartupSettings
import nova.lunavane.ConfigurationApplyMode
import nova.lunavane.ConfigurationImportSession
import nova.lunavane.InfrastructureSnapshot
import nova.lunavane.InstalledApplicationList
import nova.lunavane.MoonFileEntry
import nova.lunavane.R
import nova.lunavane.TunnelUiState
import nova.lunavane.WorldInfo
import nova.lunavane.WorldType
import nova.lunavane.SavedNetwork
import nova.lunavane.automation.AutomationState
import nova.lunavane.automation.ConnectionAutomationSnapshot
import nova.lunavane.automation.TrustedWifiProfile
import nova.lunavane.automation.WifiIdentityReader
import nova.lunavane.vpn.TrafficRoutingConfig
import nova.lunavane.ui.components.BrandMark
import nova.lunavane.ui.components.ClickableRow
import nova.lunavane.ui.components.DataRow
import nova.lunavane.ui.components.EmptyMessage
import nova.lunavane.ui.components.SectionCard
import nova.lunavane.ui.components.StatusPill
import nova.lunavane.ui.components.StatusTone

internal enum class SettingsPage {
    ROOT,
    APPEARANCE,
    BOOT,
    AUTOMATION,
    ABOUT,
    LICENSES,
    ROUTE_RULES,
    TRAFFIC_ROUTING,
    CONFIGURATION,
    TRUSTED_WIFI,
}

internal fun SettingsPage.parent(): SettingsPage = when (this) {
    SettingsPage.TRUSTED_WIFI -> SettingsPage.AUTOMATION
    SettingsPage.ROUTE_RULES -> SettingsPage.TRAFFIC_ROUTING
    SettingsPage.LICENSES -> SettingsPage.ABOUT
    else -> SettingsPage.ROOT
}

@Composable
internal fun SettingsScreen(
    page: SettingsPage,
    themeMode: ThemeMode,
    dynamicColor: Boolean,
    dynamicColorSupported: Boolean,
    appVersion: String,
    bootSettings: BootStartupSettings,
    bootNotice: BootStartupNotice?,
    automationSettings: ConnectionAutomationSnapshot,
    automationState: AutomationState,
    wifiPermissionDenied: Boolean,
    wifiLocationOff: Boolean,
    wifiBackgroundLocationMissing: Boolean,
    tunnelState: TunnelUiState,
    profiles: List<SavedNetwork>,
    trafficRouting: TrafficRoutingConfig,
    routeRules: Map<String, String>,
    actionPending: Boolean,
    onSetRouteRule: (String, String?) -> Boolean,
    trafficRoutingApplying: Boolean,
    trafficRoutingApplyFailed: Boolean,
    installedApplications: InstalledApplicationList,
    configurationPreview: ConfigurationImportSession?,
    configurationImportError: String?,
    configurationMessageIsError: Boolean,
    onThemeModeChange: (ThemeMode) -> Unit,
    onDynamicColorChange: (Boolean) -> Unit,
    onSetStartOnBoot: (Boolean) -> Unit,
    onSetAutoConnectOnBoot: (Boolean) -> Unit,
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
    onDismissBootNotice: () -> Unit,
    onSaveTrafficRouting: (TrafficRoutingConfig) -> Boolean,
    onReloadApplications: () -> Unit,
    onImportConfiguration: () -> Unit,
    onExportConfiguration: (Boolean) -> Unit,
    onDismissConfigurationPreview: () -> Unit,
    onApplyConfiguration: (ConfigurationApplyMode, Boolean, Boolean, Boolean, Boolean) -> Boolean,
    onOpenPage: (SettingsPage) -> Unit,
) {
    when (page) {
        SettingsPage.ROOT -> SettingsRoot(
            themeMode = themeMode,
            dynamicColor = dynamicColor && dynamicColorSupported,
            bootSettings = bootSettings,
            automationSettings = automationSettings,
            automationState = automationState,
            onOpenPage = onOpenPage,
        )
        SettingsPage.APPEARANCE -> AppearanceSettingsPage(
            themeMode = themeMode,
            dynamicColor = dynamicColor,
            dynamicColorSupported = dynamicColorSupported,
            onThemeModeChange = onThemeModeChange,
            onDynamicColorChange = onDynamicColorChange,
        )
        SettingsPage.BOOT -> BootSettingsPage(
            bootSettings = bootSettings,
            bootNotice = bootNotice,
            onSetStartOnBoot = onSetStartOnBoot,
            onSetAutoConnectOnBoot = onSetAutoConnectOnBoot,
            onDismissBootNotice = onDismissBootNotice,
        )
        SettingsPage.AUTOMATION -> AutomationSettingsPage(
            automationSettings = automationSettings,
            automationState = automationState,
            onSetMobileDataAutoConnect = onSetMobileDataAutoConnect,
            onPauseAutomation = onPauseAutomation,
            onResumeAutomation = onResumeAutomation,
            onOpenTrustedWifi = { onOpenPage(SettingsPage.TRUSTED_WIFI) },
        )
        SettingsPage.ABOUT -> AboutPage(appVersion = appVersion, onOpenLicenses = { onOpenPage(SettingsPage.LICENSES) })
        SettingsPage.LICENSES -> LicensesPage()
        SettingsPage.ROUTE_RULES -> LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = SettingsEditorPadding,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            item {
                RouteRulesCard(
                    profiles = profiles,
                    routeRules = routeRules,
                    conflictCount = tunnelState.routeConflicts.size,
                    actionPending = actionPending,
                    onSetRouteRule = onSetRouteRule,
                )
            }
        }
        SettingsPage.TRAFFIC_ROUTING -> TrafficRoutingSettingsScreen(
            config = trafficRouting,
            profiles = profiles,
            tunnelState = tunnelState,
            installedApplications = installedApplications,
            applying = trafficRoutingApplying,
            applyFailed = trafficRoutingApplyFailed,
            onOpenRouteRules = { onOpenPage(SettingsPage.ROUTE_RULES) },
            onReloadApplications = onReloadApplications,
            onSave = onSaveTrafficRouting,
        )
        SettingsPage.CONFIGURATION -> ConfigurationSettingsScreen(
            preview = configurationPreview,
            importError = configurationImportError,
            importErrorIsFailure = configurationMessageIsError,
            onImport = onImportConfiguration,
            onExport = onExportConfiguration,
            onDismissPreview = onDismissConfigurationPreview,
            onApply = onApplyConfiguration,
        )
        SettingsPage.TRUSTED_WIFI -> TrustedWifiSettingsScreen(
            automationState = automationState,
            profiles = automationSettings.trustedProfiles,
            trustedWifiEnabled = automationSettings.settings.trustedWifiEnabled,
            wifiPermissionDenied = wifiPermissionDenied,
            wifiLocationOff = wifiLocationOff,
            wifiBackgroundLocationMissing = wifiBackgroundLocationMissing,
            permissionRequirement = WifiIdentityReader.requiredRequirement(),
            onSetTrustedWifiEnabled = onSetTrustedWifiEnabled,
            onSaveProfile = onSaveTrustedProfile,
            onDeleteProfile = onDeleteTrustedProfile,
            onSetProfileEnabled = onSetTrustedProfileEnabled,
            onRequestWifiPermission = onRequestWifiPermission,
            onRequestBackgroundLocation = onRequestBackgroundLocation,
            onOpenLocationSettings = onOpenLocationSettings,
            onRefreshWifiIdentity = onRefreshWifiIdentity,
        )
    }
}

@Composable
private fun SettingsRoot(
    themeMode: ThemeMode,
    dynamicColor: Boolean,
    bootSettings: BootStartupSettings,
    automationSettings: ConnectionAutomationSnapshot,
    automationState: AutomationState,
    onOpenPage: (SettingsPage) -> Unit,
) {
    val bootStatus = when {
        !bootSettings.startOnBoot -> R.string.settings_boot_off_summary
        bootSettings.autoConnectOnBoot -> R.string.settings_boot_connect_summary
        else -> R.string.settings_boot_start_summary
    }
    val automationStatus = when {
        automationState.pausedByUser -> stringResource(R.string.automation_phase_user_paused)
        automationSettings.settings.mobileDataAutoConnect && automationSettings.settings.trustedWifiEnabled ->
            stringResource(R.string.settings_automation_both_summary)
        automationSettings.settings.mobileDataAutoConnect -> stringResource(R.string.automation_mobile_data_title)
        automationSettings.settings.trustedWifiEnabled -> stringResource(R.string.automation_trusted_wifi_title)
        else -> stringResource(R.string.networks_disabled)
    }
    val themeSummary = stringResource(themeMode.labelRes())
    SettingsList {
        item {
            SettingsGroup(title = stringResource(R.string.settings_connection_group)) {
                SettingsPreferenceRow(
                    icon = R.drawable.ic_luna_power,
                    title = stringResource(R.string.boot_settings_title),
                    summary = stringResource(bootStatus),
                    onClick = { onOpenPage(SettingsPage.BOOT) },
                )
                SettingsPreferenceRow(
                    icon = R.drawable.ic_luna_auto,
                    title = stringResource(R.string.automation_settings_title),
                    summary = automationStatus,
                    onClick = { onOpenPage(SettingsPage.AUTOMATION) },
                )
                SettingsPreferenceRow(
                    icon = R.drawable.ic_luna_mesh,
                    title = stringResource(R.string.traffic_routing_title),
                    summary = stringResource(R.string.traffic_routing_summary),
                    onClick = { onOpenPage(SettingsPage.TRAFFIC_ROUTING) },
                )
            }
        }
        item {
            SettingsGroup(title = stringResource(R.string.settings_application_group)) {
                SettingsPreferenceRow(
                    icon = R.drawable.ic_luna_night,
                    title = stringResource(R.string.settings_appearance),
                    summary = if (dynamicColor) stringResource(R.string.settings_appearance_dynamic_summary, themeSummary) else themeSummary,
                    onClick = { onOpenPage(SettingsPage.APPEARANCE) },
                )
                SettingsPreferenceRow(
                    icon = R.drawable.ic_luna_transfer,
                    title = stringResource(R.string.configuration_transfer_title),
                    summary = stringResource(R.string.configuration_transfer_summary),
                    onClick = { onOpenPage(SettingsPage.CONFIGURATION) },
                )
                SettingsPreferenceRow(
                    icon = R.drawable.ic_luna_info,
                    title = stringResource(R.string.about_title),
                    onClick = { onOpenPage(SettingsPage.ABOUT) },
                )
            }
        }
    }
}

@Composable
private fun AppearanceSettingsPage(
    themeMode: ThemeMode,
    dynamicColor: Boolean,
    dynamicColorSupported: Boolean,
    onThemeModeChange: (ThemeMode) -> Unit,
    onDynamicColorChange: (Boolean) -> Unit,
) {
    var themeDialog by rememberSaveable { mutableStateOf(false) }
    SettingsList {
        item {
            SettingsGroup {
                SettingsPreferenceRow(
                    title = stringResource(R.string.settings_theme_title),
                    summary = stringResource(themeMode.labelRes()),
                    onClick = { themeDialog = true },
                )
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_dynamic_color),
                    summary = stringResource(if (dynamicColorSupported) R.string.settings_dynamic_color_desc else R.string.settings_dynamic_color_unsupported),
                    checked = dynamicColor && dynamicColorSupported,
                    enabled = dynamicColorSupported,
                    onCheckedChange = onDynamicColorChange,
                )
            }
        }
    }
    if (themeDialog) {
        AlertDialog(
            onDismissRequest = { themeDialog = false },
            title = { Text(stringResource(R.string.settings_theme_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    ThemeMode.entries.forEach { mode ->
                        ThemeModeRow(
                            label = stringResource(mode.labelRes()),
                            selected = themeMode == mode,
                            onClick = { onThemeModeChange(mode); themeDialog = false },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { themeDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun BootSettingsPage(
    bootSettings: BootStartupSettings,
    bootNotice: BootStartupNotice?,
    onSetStartOnBoot: (Boolean) -> Unit,
    onSetAutoConnectOnBoot: (Boolean) -> Unit,
    onDismissBootNotice: () -> Unit,
) {
    SettingsList {
        item {
            SettingsGroup {
                SettingsSwitchRow(
                    title = stringResource(R.string.boot_start_enabled_title),
                    summary = stringResource(R.string.boot_start_enabled_summary),
                    checked = bootSettings.startOnBoot,
                    onCheckedChange = onSetStartOnBoot,
                )
                SettingsSwitchRow(
                    title = stringResource(R.string.boot_autoconnect_enabled_title),
                    summary = stringResource(R.string.boot_autoconnect_enabled_summary),
                    checked = bootSettings.autoConnectOnBoot,
                    enabled = bootSettings.startOnBoot,
                    onCheckedChange = onSetAutoConnectOnBoot,
                )
            }
        }
        if (bootNotice != null) {
            item {
                val text = when (bootNotice) {
                    BootStartupNotice.READY -> R.string.boot_notice_ready_body
                    BootStartupNotice.AUTHORIZATION_REQUIRED -> R.string.boot_notice_authorization_body
                    BootStartupNotice.NO_ENABLED_NETWORKS -> R.string.boot_notice_no_networks_body
                    BootStartupNotice.START_FAILED -> R.string.boot_notice_start_failed_body
                }
                SectionCard(modifier = Modifier.padding(horizontal = 24.dp)) {
                    Text(
                        text = stringResource(text),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = onDismissBootNotice) {
                        Text(stringResource(R.string.action_dismiss))
                    }
                }
            }
        }
    }
}

@Composable
private fun AutomationSettingsPage(
    automationSettings: ConnectionAutomationSnapshot,
    automationState: AutomationState,
    onSetMobileDataAutoConnect: (Boolean) -> Unit,
    onPauseAutomation: () -> Unit,
    onResumeAutomation: () -> Unit,
    onOpenTrustedWifi: () -> Unit,
) {
    SettingsList {
        item {
            SettingsGroup {
                SettingsSwitchRow(
                    title = stringResource(R.string.automation_mobile_data_title),
                    summary = stringResource(R.string.automation_mobile_data_summary),
                    checked = automationSettings.settings.mobileDataAutoConnect,
                    onCheckedChange = onSetMobileDataAutoConnect,
                )
                SettingsPreferenceRow(
                    title = stringResource(R.string.automation_trusted_wifi_title),
                    summary = stringResource(
                        if (automationSettings.settings.trustedWifiEnabled) R.string.networks_enabled
                        else R.string.networks_disabled,
                    ),
                    onClick = onOpenTrustedWifi,
                )
            }
        }
        item {
            SettingsGroup {
                SettingsSwitchRow(
                    title = stringResource(R.string.automation_pause_title),
                    summary = stringResource(R.string.automation_pause_summary),
                    checked = automationState.pausedByUser,
                    onCheckedChange = { paused ->
                        if (paused) onPauseAutomation() else onResumeAutomation()
                    },
                )
            }
        }
    }
}

private fun ThemeMode.labelRes(): Int = when (this) {
    ThemeMode.SYSTEM -> R.string.settings_theme_system
    ThemeMode.LIGHT -> R.string.settings_theme_light
    ThemeMode.DARK -> R.string.settings_theme_dark
}

@Composable
private fun SettingsList(content: LazyListScope.() -> Unit) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 20.dp, bottom = 40.dp),
        verticalArrangement = Arrangement.spacedBy(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        content = content,
    )
}

@Composable
private fun SettingsGroup(
    title: String? = null,
    horizontalInset: Dp = 24.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth(),
    ) {
        if (title != null) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = horizontalInset, end = horizontalInset, bottom = 10.dp)
                    .semantics { heading() },
            )
        }
        content()
    }
}

/** Full-width preference targets, with text and controls sharing one alignment grid. */
@Composable
private fun SettingsPreferenceContent(
    title: String,
    summary: String?,
    modifier: Modifier,
    enabled: Boolean = true,
    icon: Int? = null,
    trailing: @Composable () -> Unit,
) {
    Row(
        modifier = modifier
            .heightIn(min = if (summary == null) 72.dp else 84.dp)
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(40.dp)
                    .background(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.shapes.medium)
                    .padding(9.dp),
            )
        }
        Column(
            modifier = Modifier.weight(1f).alpha(if (enabled) 1f else 0.6f),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (summary != null) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        trailing()
    }
}

@Composable
private fun SettingsPreferenceRow(title: String, summary: String? = null, icon: Int? = null, onClick: () -> Unit) {
    SettingsPreferenceContent(
        title = title,
        summary = summary,
        modifier = Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick),
        icon = icon,
        trailing = { Chevron() },
    )
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    summary: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    SettingsPreferenceContent(
        title = title,
        summary = summary,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().toggleable(
            value = checked,
            enabled = enabled,
            role = Role.Switch,
            onValueChange = onCheckedChange,
        ),
        trailing = { Switch(checked = checked, onCheckedChange = null, enabled = enabled) },
    )
}

@Composable
internal fun InfrastructurePage(
    infrastructure: InfrastructureSnapshot,
    message: String,
    tunnelState: TunnelUiState,
    onImportPlanet: () -> Unit,
    onExportPlanet: () -> Unit,
    onUseOfficialPlanet: () -> Unit,
    onUseCustomPlanet: () -> Unit,
    onDeleteCustomPlanet: () -> Unit,
    onImportMoon: () -> Unit,
    onExportMoon: (String) -> Unit,
    onDeleteMoonFile: (String) -> Unit,
    onDeorbitMoon: (String) -> Unit,
) {
    var planetDetails by rememberSaveable { mutableStateOf(false) }
    var pendingConfirmation by rememberSaveable { mutableStateOf("") }
    val actionParts = pendingConfirmation.split(':', limit = 2)
    val confirmationAction = actionParts.firstOrNull().orEmpty()
    val confirmationWorldId = actionParts.getOrNull(1).orEmpty()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = ScreenContentPadding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (message.isNotBlank()) {
            item {
                SectionCard(title = stringResource(R.string.infrastructure_status_title)) {
                    Text(message, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        item {
            SectionCard(title = stringResource(R.string.infrastructure_planet_title)) {
                StatusPill(
                    text = stringResource(
                        if (infrastructure.customPlanetSelected) {
                            R.string.infrastructure_planet_custom_status
                        } else {
                            R.string.infrastructure_planet_official_status
                        },
                    ),
                    tone = if (infrastructure.customPlanetSelected) StatusTone.WARNING else StatusTone.SUCCESS,
                )
                DataRow(
                    label = stringResource(R.string.infrastructure_world_source),
                    value = if (infrastructure.customPlanetSelected) {
                        infrastructure.planetSourceName
                            ?: stringResource(R.string.infrastructure_source_custom_planet)
                    } else {
                        stringResource(R.string.infrastructure_source_official_planet)
                    },
                )
                Text(
                    text = stringResource(R.string.infrastructure_trust_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (infrastructure.planet != null) {
                    ClickableRow(
                        title = stringResource(R.string.infrastructure_world_details),
                        subtitle = stringResource(if (planetDetails) R.string.action_collapse else R.string.action_expand),
                        onClick = { planetDetails = !planetDetails },
                    )
                    if (planetDetails) WorldInfoDetails(infrastructure.planet)
                } else Text(
                    text = stringResource(
                        if (infrastructure.planetError != null) R.string.infrastructure_planet_load_error
                        else R.string.infrastructure_no_planet_info,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = onImportPlanet, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.infrastructure_import_planet))
                }
                OutlinedButton(
                    onClick = onExportPlanet,
                    enabled = infrastructure.planet != null,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.infrastructure_export_planet))
                }
                if (infrastructure.customPlanetSelected) {
                    OutlinedButton(onClick = onUseOfficialPlanet, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.infrastructure_use_official))
                    }
                    TextButton(
                        onClick = { pendingConfirmation = "deletePlanet" },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.infrastructure_delete_custom))
                    }
                } else if (infrastructure.customPlanetAvailable) {
                    OutlinedButton(onClick = onUseCustomPlanet, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.infrastructure_use_custom))
                    }
                }
            }
        }
        item {
            SectionCard(title = stringResource(R.string.infrastructure_moon_title)) {
                Text(
                    text = stringResource(R.string.infrastructure_moon_intro),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(R.string.infrastructure_trust_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = onImportMoon, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.infrastructure_import_moon))
                }
            }
        }
        if (infrastructure.moonFiles.isEmpty()) {
            item {
                SectionCard { EmptyMessage(stringResource(R.string.infrastructure_moon_empty)) }
            }
        } else {
            infrastructure.moonFiles.forEach { moon ->
                item(key = moon.worldId) {
                    MoonInfrastructureCard(
                        moon = moon,
                        canDeorbit = tunnelState.tunnelActive && tunnelState.nodeReady,
                        onExport = { onExportMoon(moon.worldId) },
                        onDelete = { pendingConfirmation = "remove:${moon.worldId}" },
                        onDeorbit = { pendingConfirmation = "deorbit:${moon.worldId}" },
                    )
                }
            }
        }
        item { Spacer(Modifier.height(8.dp)) }
    }

    if (confirmationAction == "deletePlanet" ||
        (confirmationAction.isNotBlank() && confirmationWorldId.isNotBlank())
    ) {
        val deletePlanet = confirmationAction == "deletePlanet"
        val deorbit = confirmationAction == "deorbit"
        AlertDialog(
            onDismissRequest = { pendingConfirmation = "" },
            title = {
                Text(
                    stringResource(
                        when {
                            deletePlanet -> R.string.infrastructure_delete_planet_confirm_title
                            deorbit -> R.string.infrastructure_deorbit_confirm_title
                            else -> R.string.infrastructure_remove_file_confirm_title
                        },
                    ),
                )
            },
            text = {
                Text(
                    stringResource(
                        when {
                            deletePlanet -> R.string.infrastructure_delete_planet_confirm_body
                            deorbit -> R.string.infrastructure_deorbit_confirm_body
                            else -> R.string.infrastructure_remove_file_confirm_body
                        },
                    ),
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingConfirmation = ""
                    when {
                        deletePlanet -> onDeleteCustomPlanet()
                        deorbit -> onDeorbitMoon(confirmationWorldId)
                        else -> onDeleteMoonFile(confirmationWorldId)
                    }
                }) { Text(stringResource(R.string.action_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirmation = "" }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun MoonInfrastructureCard(
    moon: MoonFileEntry,
    canDeorbit: Boolean,
    onExport: () -> Unit,
    onDelete: () -> Unit,
    onDeorbit: () -> Unit,
) {
    var detailsExpanded by rememberSaveable(moon.worldId) { mutableStateOf(false) }
    SectionCard {
        Text(
            text = moon.worldId,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
        )
        StatusPill(
            text = stringResource(
                when {
                    moon.imported -> R.string.infrastructure_moon_imported_status
                    moon.filePresent -> R.string.infrastructure_moon_core_file_status
                    else -> R.string.infrastructure_moon_orbit_status
                },
            ),
            tone = if (moon.imported || moon.filePresent) StatusTone.SUCCESS else StatusTone.NEUTRAL,
        )
        DataRow(
            label = stringResource(R.string.infrastructure_world_source),
            value = moon.sourceName ?: stringResource(
                if (moon.filePresent) R.string.infrastructure_moon_core_source
                else R.string.infrastructure_moon_orbit_source,
            ),
        )
        DataRow(
            label = stringResource(R.string.infrastructure_moon_orbit_count),
            value = moon.orbitRequestCount.toString(),
        )
        if (moon.info != null) {
            ClickableRow(
                title = stringResource(R.string.infrastructure_world_details),
                subtitle = stringResource(if (detailsExpanded) R.string.action_collapse else R.string.action_expand),
                onClick = { detailsExpanded = !detailsExpanded },
            )
            if (detailsExpanded) WorldInfoDetails(moon.info)
        } else if (moon.error != null) {
            Text(
                text = stringResource(R.string.infrastructure_world_invalid_on_disk),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        OutlinedButton(onClick = onExport, enabled = moon.info != null, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.infrastructure_export_moon))
        }
        OutlinedButton(
            onClick = onDelete,
            enabled = moon.filePresent || moon.imported,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.infrastructure_remove_moon_file))
        }
        if (moon.orbitRequestCount == 0) {
            TextButton(onClick = onDeorbit, enabled = canDeorbit, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.infrastructure_deorbit_moon))
            }
        }
    }
}

@Composable
private fun WorldInfoDetails(info: WorldInfo) {
    DataRow(
        label = stringResource(R.string.moon_world_id_short),
        value = info.worldId,
        monospace = true,
    )
    DataRow(
        label = stringResource(R.string.infrastructure_world_type),
        value = stringResource(if (info.type == WorldType.PLANET) R.string.infrastructure_type_planet
            else R.string.infrastructure_type_moon),
    )
    DataRow(
        label = stringResource(R.string.infrastructure_world_timestamp),
        value = info.timestamp.toString(),
    )
    info.roots.forEachIndexed { index, root ->
        DataRow(
            label = stringResource(R.string.infrastructure_root_node, index + 1),
            value = root.nodeId,
            monospace = true,
        )
        DataRow(
            label = stringResource(R.string.infrastructure_stable_endpoints),
            value = root.stableEndpoints.joinToString().ifBlank {
                stringResource(R.string.value_unavailable)
            },
        )
    }
}

@Composable
private fun ThemeModeRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(
                selected = selected,
                onClick = onClick,
                role = Role.RadioButton,
            )
            .heightIn(min = 60.dp).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(12.dp))
        Text(text = label, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun Chevron() {
    Icon(
        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun AboutPage(appVersion: String, onOpenLicenses: () -> Unit) {
    val uriHandler = LocalUriHandler.current
    val githubUrl = stringResource(R.string.project_github_url)
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = SettingsEditorPadding,
        verticalArrangement = Arrangement.spacedBy(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        item {
                Column(
                    modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(vertical = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BrandMark(size = 72.dp)
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(R.string.about_version, appVersion),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
        }
        item {
            SectionCard(title = stringResource(R.string.about_project_title)) {
                Text(
                    text = stringResource(R.string.about_body),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = stringResource(R.string.about_license_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item {
            SectionCard(title = stringResource(R.string.settings_unofficial_title)) {
                Text(
                    text = stringResource(R.string.settings_unofficial_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item {
            SettingsGroup(title = stringResource(R.string.settings_advanced_title), horizontalInset = 0.dp) {
                ClickableRow(
                    title = stringResource(R.string.settings_github),
                    onClick = { runCatching { uriHandler.openUri(githubUrl) } },
                    trailing = { Chevron() },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ClickableRow(
                    title = stringResource(R.string.settings_licenses),
                    onClick = onOpenLicenses,
                    trailing = { Chevron() },
                )
            }
        }
        item {
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun LicensesPage() {
    val uriHandler = LocalUriHandler.current
    val noticesUrl = stringResource(R.string.third_party_notices_url)
    val components = listOf(
        stringResource(R.string.component_lunavane) to stringResource(R.string.license_mpl),
        stringResource(R.string.component_zerotier) to stringResource(R.string.license_mpl),
        stringResource(R.string.component_nlohmann) to stringResource(R.string.license_mit),
        stringResource(R.string.component_prometheus) to stringResource(R.string.license_mit),
        stringResource(R.string.component_lz4) to stringResource(R.string.license_bsd2),
        stringResource(R.string.component_androidx) to stringResource(R.string.license_apache),
    )
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = SettingsEditorPadding,
        verticalArrangement = Arrangement.spacedBy(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        item {
            SectionCard {
                Text(
                    text = stringResource(R.string.licenses_intro),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Start,
                )
            }
        }
        item {
            SectionCard(title = stringResource(R.string.licenses_components_title)) {
                components.forEachIndexed { index, (component, license) ->
                    if (index > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = component,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        StatusPill(text = license, tone = StatusTone.NEUTRAL)
                    }
                }
            }
        }
        item {
            OutlinedButton(
                onClick = {
                    runCatching {
                        uriHandler.openUri(noticesUrl)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.licenses_full_notices))
            }
        }
        item {
            Spacer(Modifier.height(8.dp))
        }
    }
}
