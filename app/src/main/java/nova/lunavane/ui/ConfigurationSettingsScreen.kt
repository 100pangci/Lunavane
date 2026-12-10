package nova.lunavane.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import nova.lunavane.ConfigurationApplyMode
import nova.lunavane.ConfigurationImportSession
import nova.lunavane.R
import nova.lunavane.ui.components.SectionCard

@Composable
internal fun ConfigurationSettingsScreen(
    preview: ConfigurationImportSession?,
    importError: String?,
    importErrorIsFailure: Boolean,
    onImport: () -> Unit,
    onExport: (Boolean) -> Unit,
    onDismissPreview: () -> Unit,
    onApply: (ConfigurationApplyMode, Boolean, Boolean, Boolean, Boolean) -> Boolean,
) {
    var includeTrustedWifiInExport by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(SettingsEditorPadding),
        verticalArrangement = Arrangement.spacedBy(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        SectionCard {
            Text(
                stringResource(R.string.configuration_transfer_summary),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = onImport, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.configuration_import))
            }
        }
        SectionCard(title = stringResource(R.string.ui_export_options)) {
            ConfigurationToggle(
                title = stringResource(R.string.automation_export_wifi_option),
                checked = includeTrustedWifiInExport,
                onCheckedChange = { includeTrustedWifiInExport = it },
            )
            Text(
                stringResource(R.string.automation_export_includes_wifi),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = { onExport(includeTrustedWifiInExport) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.configuration_export))
            }
            Text(
                stringResource(R.string.configuration_transfer_privacy),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (importError != null) {
            SectionCard {
                Text(
                    importError,
                    color = if (importErrorIsFailure) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                )
            }
        }
    }

    if (preview != null) {
        var mode by rememberSaveable(preview) { mutableStateOf(ConfigurationApplyMode.MERGE) }
        var preferImported by rememberSaveable(preview) { mutableStateOf(false) }
        var includeTraffic by rememberSaveable(preview) { mutableStateOf(false) }
        var includeAppearance by rememberSaveable(preview) { mutableStateOf(false) }
        var includeTrustedWifi by rememberSaveable(preview) { mutableStateOf(false) }
        var applyFailed by rememberSaveable(preview) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = onDismissPreview,
            title = { Text(stringResource(R.string.configuration_preview_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(
                        R.string.configuration_preview_counts,
                        preview.document.networks.profiles.size,
                        preview.document.networks.enabledNetworkIds.size,
                        preview.document.trafficRouting.customRoutes.size,
                        preview.document.moonSeeds.size,
                    ))
                    if (preview.conflictingNetworkIds.isNotEmpty()) {
                        Text(stringResource(R.string.configuration_network_conflicts))
                        preview.conflictingNetworkIds.sorted().forEach { id ->
                            Text(id, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (preview.conflictingRouteRuleKeys.isNotEmpty()) {
                        Text(stringResource(R.string.configuration_route_rule_conflicts))
                        preview.conflictingRouteRuleKeys.sorted().forEach { key ->
                            Text(key, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (preview.trafficRoutingConflict) {
                        Text(stringResource(R.string.configuration_traffic_conflict))
                    }
                    if (preview.conflictingTrustedWifiIds.isNotEmpty()) {
                        Text(stringResource(R.string.configuration_trusted_wifi_conflicts))
                        preview.conflictingTrustedWifiIds.sorted().forEach { id ->
                            Text(id, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Text(stringResource(R.string.configuration_import_boot_notice))
                    Text(
                        stringResource(R.string.automation_import_never_enables),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ConfigurationModeChoice(
                        label = stringResource(R.string.configuration_merge),
                        selected = mode == ConfigurationApplyMode.MERGE,
                        onClick = { mode = ConfigurationApplyMode.MERGE; applyFailed = false },
                    )
                    ConfigurationModeChoice(
                        label = stringResource(R.string.configuration_overwrite),
                        selected = mode == ConfigurationApplyMode.OVERWRITE,
                        onClick = {
                            mode = ConfigurationApplyMode.OVERWRITE
                            includeTraffic = true
                            includeAppearance = true
                            includeTrustedWifi = preview.document.trustedWifi.profiles.isNotEmpty()
                            applyFailed = false
                        },
                    )
                    ConfigurationToggle(
                        title = stringResource(R.string.configuration_use_imported_conflicts),
                        checked = preferImported,
                        onCheckedChange = { preferImported = it },
                    )
                    ConfigurationToggle(
                        title = stringResource(R.string.configuration_import_traffic),
                        checked = includeTraffic,
                        onCheckedChange = { includeTraffic = it },
                    )
                    ConfigurationToggle(
                        title = stringResource(R.string.configuration_import_appearance),
                        checked = includeAppearance,
                        onCheckedChange = { includeAppearance = it },
                    )
                    if (preview.document.trustedWifi.profiles.isNotEmpty()) {
                        ConfigurationToggle(
                            title = stringResource(R.string.automation_import_wifi_option),
                            checked = includeTrustedWifi,
                            onCheckedChange = { includeTrustedWifi = it },
                        )
                    }
                    if (applyFailed) {
                        Text(
                            stringResource(R.string.configuration_apply_failed),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (onApply(
                            mode,
                            preferImported,
                            includeTraffic,
                            includeAppearance,
                            includeTrustedWifi,
                        )
                    ) {
                        onDismissPreview()
                    } else {
                        applyFailed = true
                    }
                }) { Text(stringResource(R.string.configuration_apply)) }
            },
            dismissButton = {
                TextButton(onClick = onDismissPreview) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

@Composable
private fun ConfigurationModeChoice(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().selectable(selected = selected, role = Role.RadioButton, onClick = onClick).heightIn(min = 56.dp).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ConfigurationToggle(title: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().toggleable(value = checked, role = Role.Checkbox, onValueChange = onCheckedChange).heightIn(min = 56.dp).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Text(title, style = MaterialTheme.typography.bodyMedium)
    }
}
