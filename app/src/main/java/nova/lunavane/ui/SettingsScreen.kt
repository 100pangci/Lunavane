package nova.lunavane.ui

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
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
    ABOUT,
    LICENSES,
    INFRASTRUCTURE,
    TRAFFIC_ROUTING,
    CONFIGURATION,
    TRUSTED_WIFI,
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
    infrastructure: InfrastructureSnapshot,
    infrastructureMessage: String,
    tunnelState: TunnelUiState,
    profiles: List<SavedNetwork>,
    trafficRouting: TrafficRoutingConfig,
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
    onImportPlanet: () -> Unit,
    onExportPlanet: () -> Unit,
    onUseOfficialPlanet: () -> Unit,
    onUseCustomPlanet: () -> Unit,
    onDeleteCustomPlanet: () -> Unit,
    onImportMoon: () -> Unit,
    onExportMoon: (String) -> Unit,
    onDeleteMoonFile: (String) -> Unit,
    onDeorbitMoon: (String) -> Unit,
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
            dynamicColor = dynamicColor,
            dynamicColorSupported = dynamicColorSupported,
            appVersion = appVersion,
            bootSettings = bootSettings,
            bootNotice = bootNotice,
            automationSettings = automationSettings,
            automationState = automationState,
            onThemeModeChange = onThemeModeChange,
            onDynamicColorChange = onDynamicColorChange,
            onSetStartOnBoot = onSetStartOnBoot,
            onSetAutoConnectOnBoot = onSetAutoConnectOnBoot,
            onSetMobileDataAutoConnect = onSetMobileDataAutoConnect,
            onSetTrustedWifiEnabled = onSetTrustedWifiEnabled,
            onPauseAutomation = onPauseAutomation,
            onResumeAutomation = onResumeAutomation,
            onDismissBootNotice = onDismissBootNotice,
            onOpenPage = onOpenPage,
        )
        SettingsPage.ABOUT -> AboutPage(appVersion = appVersion)
        SettingsPage.LICENSES -> LicensesPage()
        SettingsPage.INFRASTRUCTURE -> InfrastructurePage(
            infrastructure = infrastructure,
            message = infrastructureMessage,
            tunnelState = tunnelState,
            onImportPlanet = onImportPlanet,
            onExportPlanet = onExportPlanet,
            onUseOfficialPlanet = onUseOfficialPlanet,
            onUseCustomPlanet = onUseCustomPlanet,
            onDeleteCustomPlanet = onDeleteCustomPlanet,
            onImportMoon = onImportMoon,
            onExportMoon = onExportMoon,
            onDeleteMoonFile = onDeleteMoonFile,
            onDeorbitMoon = onDeorbitMoon,
        )
        SettingsPage.TRAFFIC_ROUTING -> TrafficRoutingSettingsScreen(
            config = trafficRouting,
            profiles = profiles,
            tunnelState = tunnelState,
            installedApplications = installedApplications,
            applying = trafficRoutingApplying,
            applyFailed = trafficRoutingApplyFailed,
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
    dynamicColorSupported: Boolean,
    appVersion: String,
    bootSettings: BootStartupSettings,
    bootNotice: BootStartupNotice?,
    automationSettings: ConnectionAutomationSnapshot,
    automationState: AutomationState,
    onThemeModeChange: (ThemeMode) -> Unit,
    onDynamicColorChange: (Boolean) -> Unit,
    onSetStartOnBoot: (Boolean) -> Unit,
    onSetAutoConnectOnBoot: (Boolean) -> Unit,
    onSetMobileDataAutoConnect: (Boolean) -> Unit,
    onSetTrustedWifiEnabled: (Boolean) -> Unit,
    onPauseAutomation: () -> Unit,
    onResumeAutomation: () -> Unit,
    onDismissBootNotice: () -> Unit,
    onOpenPage: (SettingsPage) -> Unit,
) {
    val uriHandler = LocalUriHandler.current
    val githubUrl = stringResource(R.string.project_github_url)
    val openUrl: (String) -> Unit = { url -> runCatching { uriHandler.openUri(url) } }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        item {
            SectionCard(title = stringResource(R.string.settings_appearance)) {
                ThemeModeRow(
                    label = stringResource(R.string.settings_theme_system),
                    selected = themeMode == ThemeMode.SYSTEM,
                    onClick = { onThemeModeChange(ThemeMode.SYSTEM) },
                )
                ThemeModeRow(
                    label = stringResource(R.string.settings_theme_light),
                    selected = themeMode == ThemeMode.LIGHT,
                    onClick = { onThemeModeChange(ThemeMode.LIGHT) },
                )
                ThemeModeRow(
                    label = stringResource(R.string.settings_theme_dark),
                    selected = themeMode == ThemeMode.DARK,
                    onClick = { onThemeModeChange(ThemeMode.DARK) },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .toggleable(
                            value = dynamicColor && dynamicColorSupported,
                            enabled = dynamicColorSupported,
                            role = Role.Switch,
                            onValueChange = onDynamicColorChange,
                        )
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.settings_dynamic_color),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = if (dynamicColorSupported) {
                                stringResource(R.string.settings_dynamic_color_desc)
                            } else {
                                stringResource(R.string.settings_dynamic_color_unsupported)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = dynamicColor && dynamicColorSupported,
                        onCheckedChange = null,
                        enabled = dynamicColorSupported,
                    )
                }
            }
        }

        item {
            SectionCard(title = stringResource(R.string.boot_settings_title)) {
                SettingsSwitchRow(
                    title = stringResource(R.string.boot_start_enabled_title),
                    summary = stringResource(R.string.boot_start_enabled_summary),
                    checked = bootSettings.startOnBoot,
                    onCheckedChange = onSetStartOnBoot,
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingsSwitchRow(
                    title = stringResource(R.string.boot_autoconnect_enabled_title),
                    summary = stringResource(R.string.boot_autoconnect_enabled_summary),
                    checked = bootSettings.autoConnectOnBoot,
                    enabled = bootSettings.startOnBoot,
                    onCheckedChange = onSetAutoConnectOnBoot,
                )
                if (bootNotice != null) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    val text = when (bootNotice) {
                        BootStartupNotice.READY -> R.string.boot_notice_ready_body
                        BootStartupNotice.AUTHORIZATION_REQUIRED -> R.string.boot_notice_authorization_body
                        BootStartupNotice.NO_ENABLED_NETWORKS -> R.string.boot_notice_no_networks_body
                        BootStartupNotice.START_FAILED -> R.string.boot_notice_start_failed_body
                    }
                    Text(
                        text = stringResource(text),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = onDismissBootNotice) {
                        Text(stringResource(R.string.action_dismiss))
                    }
                }
            }
        }

        item {
            SectionCard(title = stringResource(R.string.automation_settings_title)) {
                SettingsSwitchRow(
                    title = stringResource(R.string.automation_mobile_data_title),
                    summary = stringResource(R.string.automation_mobile_data_summary),
                    checked = automationSettings.settings.mobileDataAutoConnect,
                    onCheckedChange = onSetMobileDataAutoConnect,
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingsSwitchRow(
                    title = stringResource(R.string.automation_trusted_wifi_title),
                    summary = stringResource(R.string.automation_trusted_wifi_summary),
                    checked = automationSettings.settings.trustedWifiEnabled,
                    onCheckedChange = onSetTrustedWifiEnabled,
                )
                ClickableRow(
                    title = stringResource(R.string.automation_trusted_wifi_manage),
                    onClick = { onOpenPage(SettingsPage.TRUSTED_WIFI) },
                    trailing = { Chevron() },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (automationState.pausedByUser) {
                    Text(
                        text = stringResource(R.string.automation_pause_active),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = onResumeAutomation) {
                        Text(stringResource(R.string.automation_resume))
                    }
                } else {
                    SettingsSwitchRow(
                        title = stringResource(R.string.automation_pause_title),
                        summary = stringResource(R.string.automation_pause_summary),
                        checked = false,
                        onCheckedChange = { paused -> if (paused) onPauseAutomation() },
                    )
                }
            }
        }

        item {
            SectionCard(title = stringResource(R.string.traffic_routing_title)) {
                Text(
                    text = stringResource(R.string.traffic_routing_summary),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ClickableRow(
                    title = stringResource(R.string.traffic_routing_manage),
                    onClick = { onOpenPage(SettingsPage.TRAFFIC_ROUTING) },
                    trailing = { Chevron() },
                )
            }
        }

        item {
            SectionCard(title = stringResource(R.string.configuration_transfer_title)) {
                Text(
                    text = stringResource(R.string.configuration_transfer_summary),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ClickableRow(
                    title = stringResource(R.string.configuration_transfer_manage),
                    onClick = { onOpenPage(SettingsPage.CONFIGURATION) },
                    trailing = { Chevron() },
                )
            }
        }

        item {
            SectionCard(title = stringResource(R.string.infrastructure_settings_title)) {
                Text(
                    text = stringResource(R.string.infrastructure_settings_summary),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ClickableRow(
                    title = stringResource(R.string.infrastructure_manage_button),
                    onClick = { onOpenPage(SettingsPage.INFRASTRUCTURE) },
                    trailing = { Chevron() },
                )
            }
        }

        item {
            SectionCard(title = stringResource(R.string.settings_about)) {
                DataRow(
                    label = stringResource(R.string.settings_version),
                    value = appVersion,
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ClickableRow(
                    title = stringResource(R.string.settings_about_project),
                    onClick = { onOpenPage(SettingsPage.ABOUT) },
                    trailing = { Chevron() },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ClickableRow(
                    title = stringResource(R.string.settings_github),
                    onClick = { openUrl(githubUrl) },
                    trailing = { Chevron() },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ClickableRow(
                    title = stringResource(R.string.settings_licenses),
                    onClick = { onOpenPage(SettingsPage.LICENSES) },
                    trailing = { Chevron() },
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
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    summary: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun InfrastructurePage(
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
    var pendingConfirmation by rememberSaveable { mutableStateOf("") }
    val actionParts = pendingConfirmation.split(':', limit = 2)
    val confirmationAction = actionParts.firstOrNull().orEmpty()
    val confirmationWorldId = actionParts.getOrNull(1).orEmpty()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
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
                infrastructure.planet?.let { WorldInfoDetails(it) } ?: Text(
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
            WorldInfoDetails(moon.info)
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
        TextButton(onClick = onDeorbit, enabled = canDeorbit, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.infrastructure_deorbit_moon))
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
            .padding(vertical = 6.dp),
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
private fun AboutPage(appVersion: String) {
    val uriHandler = LocalUriHandler.current
    val githubUrl = stringResource(R.string.project_github_url)
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        item {
            SectionCard {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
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
            Button(
                onClick = {
                    runCatching { uriHandler.openUri(githubUrl) }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.settings_github))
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
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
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
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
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
