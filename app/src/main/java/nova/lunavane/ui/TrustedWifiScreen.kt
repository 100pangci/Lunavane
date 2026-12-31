package nova.lunavane.ui

import nova.lunavane.ui.components.SectionHeader
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import nova.lunavane.R
import nova.lunavane.automation.AutomationPhase
import nova.lunavane.automation.AutomationState
import nova.lunavane.automation.TrustedWifiMatchMode
import nova.lunavane.automation.TrustedWifiProfile
import nova.lunavane.automation.generateTrustedProfileId
import nova.lunavane.automation.normalizeObservedBssid
import nova.lunavane.automation.normalizeObservedSsid
import nova.lunavane.ui.components.ClickableRow
import nova.lunavane.ui.components.DataRow
import nova.lunavane.ui.components.EmptyMessage
import nova.lunavane.ui.components.SectionCard
import nova.lunavane.ui.components.StatusPill
import nova.lunavane.ui.components.StatusTone

/** Tri-state identity used by the editor and the "add current Wi-Fi" action. */
private data class WifiEditorState(
    val profileId: String,
    val ssid: String,
    val name: String,
    val bssidInputs: List<String>,
    val matchMode: TrustedWifiMatchMode,
    val enabled: Boolean,
    val creating: Boolean,
)

/**
 * The editor survives an Activity recreation as typed state instead of being
 * dropped with the composition. JSON is used because SSID/BSSID may contain any
 * character, so a delimiter-joined string would not be reversible.
 */
private val wifiEditorSaver: Saver<WifiEditorState?, String> = Saver(
    save = { editor ->
        editor?.let {
            JSONArray().apply {
                put(it.profileId)
                put(it.ssid)
                put(it.name)
                put(JSONArray(it.bssidInputs))
                put(it.matchMode.name)
                put(it.enabled)
                put(it.creating)
            }.toString()
        } ?: ""
    },
    restore = { raw ->
        if (raw.isBlank()) {
            null
        } else {
            runCatching {
                val array = JSONArray(raw)
                WifiEditorState(
                    profileId = array.getString(0),
                    ssid = array.getString(1),
                    name = array.getString(2),
                    bssidInputs = array.getJSONArray(3).let { values ->
                        (0 until values.length()).map { values.getString(it) }
                    },
                    matchMode = TrustedWifiMatchMode.valueOf(array.getString(4)),
                    enabled = array.getBoolean(5),
                    creating = array.getBoolean(6),
                )
            }.getOrNull()
        }
    },
)

@Composable
internal fun TrustedWifiSettingsScreen(
    automationState: AutomationState,
    profiles: List<TrustedWifiProfile>,
    trustedWifiEnabled: Boolean,
    wifiPermissionDenied: Boolean,
    wifiLocationOff: Boolean,
    wifiBackgroundLocationMissing: Boolean,
    permissionRequirement: nova.lunavane.automation.WifiPermissionRequirement?,
    onSetTrustedWifiEnabled: (Boolean) -> Unit,
    onSaveProfile: (TrustedWifiProfile) -> Unit,
    onDeleteProfile: (String) -> Unit,
    onSetProfileEnabled: (String, Boolean) -> Unit,
    onRequestWifiPermission: () -> Unit,
    onRequestBackgroundLocation: () -> Unit,
    onOpenLocationSettings: () -> Unit,
    onRefreshWifiIdentity: () -> Unit,
) {
    var editor by rememberSaveable(stateSaver = wifiEditorSaver) {
        mutableStateOf<WifiEditorState?>(null)
    }
    var pendingDelete by rememberSaveable { mutableStateOf("") }
    var showNotes by rememberSaveable { mutableStateOf(false) }
    val active = automationState.physical.active ==
        nova.lunavane.automation.PhysicalTransport.WIFI
    val identity = automationState.physical.wifi
    val match = automationState.matched

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = SettingsEditorPadding,
        verticalArrangement = Arrangement.spacedBy(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        item {
            SectionCard(title = stringResource(R.string.automation_trusted_wifi_title)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .toggleable(
                            value = trustedWifiEnabled,
                            role = Role.Switch,
                            onValueChange = onSetTrustedWifiEnabled,
                        )
                        .padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            stringResource(R.string.automation_trusted_wifi_summary),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(checked = trustedWifiEnabled, onCheckedChange = null)
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text(
                    text = stringResource(R.string.automation_security_notice),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SettingsDisclosure(
                    title = stringResource(R.string.ui_technical_notes),
                    expanded = showNotes,
                    onToggle = { showNotes = !showNotes },
                )
                if (showNotes) {
                    Text(
                        text = stringResource(R.string.automation_default_route_notice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(R.string.automation_foreground_location_detail),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        item {
            SectionCard(title = stringResource(R.string.automation_current_wifi_title)) {
                when {
                    !active || identity?.hasSsid != true -> {
                        when {
                            wifiPermissionDenied -> {
                                Text(
                                    text = wifiPermissionLabel(
                                        permissionRequirement
                                            ?: nova.lunavane.automation.WifiPermissionRequirement.NONE,
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Button(onClick = onRequestWifiPermission) {
                                    Text(stringResource(R.string.automation_permission_grant))
                                }
                            }
                            wifiLocationOff -> {
                                Text(
                                    text = stringResource(R.string.automation_location_off),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Button(onClick = onOpenLocationSettings) {
                                    Text(stringResource(R.string.automation_open_location_settings))
                                }
                            }
                            else -> {
                                Text(
                                    text = stringResource(
                                        when {
                                            !trustedWifiEnabled -> R.string.automation_wifi_disabled_hint
                                            active -> R.string.automation_current_wifi_unreadable
                                            else -> R.string.automation_current_wifi_unknown
                                        },
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    else -> {
                        DataRow(
                            label = stringResource(R.string.automation_add_dialog_ssid),
                            value = identity.ssid.orEmpty(),
                            monospace = true,
                        )
                        val bssid = identity.bssid
                        DataRow(
                            label = stringResource(R.string.automation_add_dialog_bssid),
                            value = bssid ?: stringResource(R.string.automation_physical_identity_unreadable),
                            monospace = true,
                        )
                        Text(
                            text = when {
                                match != null -> stringResource(
                                    R.string.automation_current_match_trusted,
                                    match.profileName,
                                )
                                automationState.wifiMatchPending ->
                                    stringResource(R.string.automation_current_match_unknown)
                                else -> stringResource(R.string.automation_current_match_none)
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (match != null) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        OutlinedButton(
                            onClick = {
                                editor = currentWifiEditor(identity.ssid.orEmpty(), identity.bssid)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.automation_add_current_wifi))
                        }
                    }
                }
                if (wifiBackgroundLocationMissing && !wifiPermissionDenied && !wifiLocationOff) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text(
                        text = stringResource(R.string.automation_permission_background_missing),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = onRequestBackgroundLocation) {
                        Text(stringResource(R.string.automation_permission_background_grant))
                    }
                }
                if (automationState.overrideActive) {
                    Text(
                        text = stringResource(R.string.automation_current_override),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                } else if (automationState.phase == AutomationPhase.SUSPENDED_BY_TRUSTED_WIFI) {
                    Text(
                        text = stringResource(
                            if (automationState.recoveryPending) R.string.automation_current_suspended
                            else R.string.home_automation_suspended_manual_body,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                OutlinedButton(
                    onClick = onRefreshWifiIdentity,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.action_reload))
                }
            }
        }

        item {
            SectionHeader(
                title = stringResource(R.string.automation_profiles_title),
                trailing = {
                    TextButton(onClick = { editor = emptyEditor() }) {
                        Text(stringResource(R.string.automation_add_manual))
                    }
                },
            )
        }

        if (profiles.isEmpty()) {
            item {
                SectionCard {
                    EmptyMessage(stringResource(R.string.automation_profiles_empty))
                }
            }
        } else {
            profiles.forEach { profile ->
                item(key = "trusted:${profile.id}") {
                    SectionCard {
                        TrustedProfileRow(
                            profile = profile,
                            matched = match?.profileId == profile.id,
                            onToggle = { enabled -> onSetProfileEnabled(profile.id, enabled) },
                            onEdit = { editor = profileEditor(profile) },
                            onDelete = { pendingDelete = profile.id },
                        )
                    }
                }
            }
        }
    }

    editor?.let { current ->
        TrustedProfileEditor(
            state = current,
            onDismiss = { editor = null },
            onSave = { profile ->
                onSaveProfile(profile)
                editor = null
            },
            onChange = { editor = it },
        )
    }

    if (pendingDelete.isNotBlank()) {
        val profile = profiles.firstOrNull { it.id == pendingDelete }
        AlertDialog(
            onDismissRequest = { pendingDelete = "" },
            title = { Text(stringResource(R.string.automation_delete_profile_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    profile?.let {
                        Text(it.name, style = MaterialTheme.typography.bodyLarge)
                        Text(
                            it.ssid,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    Text(stringResource(R.string.automation_delete_profile_body))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteProfile(pendingDelete)
                    pendingDelete = ""
                }) {
                    Text(stringResource(R.string.action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = "" }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun TrustedProfileRow(
    profile: TrustedWifiProfile,
    matched: Boolean,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    var showBssids by rememberSaveable(profile.id) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(profile.name, style = MaterialTheme.typography.bodyLarge)
                Text(
                    profile.ssid,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = profile.enabled,
                onCheckedChange = onToggle,
            )
        }
        if (matched) {
            StatusPill(
                text = stringResource(R.string.automation_current_match_trusted, profile.name),
                tone = StatusTone.SUCCESS,
            )
        }
        Text(
            text = when (profile.matchMode) {
                TrustedWifiMatchMode.SSID -> stringResource(R.string.automation_profile_ssid_only)
                TrustedWifiMatchMode.SSID_AND_BSSID -> stringResource(
                    R.string.automation_profile_exact,
                )
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (profile.matchMode == TrustedWifiMatchMode.SSID_AND_BSSID) {
            SettingsDisclosure(
                title = stringResource(R.string.automation_profile_bssid_count, profile.bssids.size),
                expanded = showBssids,
                onToggle = { showBssids = !showBssids },
            )
            if (showBssids) profile.bssids.sorted().forEach { bssid ->
                Text(
                    bssid,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onEdit) { Text(stringResource(R.string.automation_action_edit)) }
            TextButton(onClick = onDelete) {
                Text(
                    stringResource(R.string.action_delete),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun TrustedProfileEditor(
    state: WifiEditorState,
    onChange: (WifiEditorState) -> Unit,
    onDismiss: () -> Unit,
    onSave: (TrustedWifiProfile) -> Unit,
) {
    var saveAttempts by rememberSaveable { mutableIntStateOf(0) }
    val ssid = normalizeObservedSsid(state.ssid)
    val exact = state.matchMode == TrustedWifiMatchMode.SSID_AND_BSSID
    val inputs = if (exact) state.bssidInputs else emptyList()
    val bssids = inputs.map(::normalizeObservedBssid)
    val invalidIndex = inputs.indices.firstOrNull { inputs[it].isNotBlank() && bssids[it] == null }
    val missingBssid = exact && inputs.all { it.isBlank() }
    val showSsidError = saveAttempts > 0 && ssid == null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (state.creating) R.string.automation_add_dialog_title
                    else R.string.automation_edit_dialog_title,
                ),
            )
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            ) {
                OutlinedTextField(
                    value = state.ssid,
                    onValueChange = { onChange(state.copy(ssid = it)) },
                    label = { Text(stringResource(R.string.automation_add_dialog_ssid)) },
                    isError = showSsidError,
                    supportingText = if (showSsidError) {
                        { WifiFieldError(stringResource(R.string.automation_ssid_required), saveAttempts) }
                    } else null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = state.name,
                    onValueChange = { onChange(state.copy(name = it)) },
                    label = { Text(stringResource(R.string.automation_add_dialog_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    stringResource(R.string.automation_add_dialog_match_mode),
                    style = MaterialTheme.typography.labelLarge,
                )
                MatchModeRow(
                    label = stringResource(R.string.automation_match_mode_ssid),
                    summary = stringResource(R.string.automation_match_mode_ssid_summary),
                    selected = state.matchMode == TrustedWifiMatchMode.SSID,
                    onClick = {
                        onChange(state.copy(matchMode = TrustedWifiMatchMode.SSID))
                    },
                )
                MatchModeRow(
                    label = stringResource(R.string.automation_match_mode_bssid),
                    summary = stringResource(R.string.automation_match_mode_bssid_summary),
                    selected = state.matchMode == TrustedWifiMatchMode.SSID_AND_BSSID,
                    onClick = {
                        val inputs = state.bssidInputs.ifEmpty { listOf("") }
                        onChange(
                            state.copy(
                                matchMode = TrustedWifiMatchMode.SSID_AND_BSSID,
                                bssidInputs = inputs,
                            ),
                        )
                    },
                )
                if (exact) {
                    inputs.forEachIndexed { index, value ->
                        val error = when {
                            saveAttempts == 0 || showSsidError -> null
                            missingBssid && index == 0 -> R.string.automation_bssid_required
                            index == invalidIndex -> R.string.automation_bssid_invalid
                            else -> null
                        }
                        OutlinedTextField(
                            value = value,
                            onValueChange = { updated ->
                                onChange(
                                    state.copy(
                                        bssidInputs = state.bssidInputs.toMutableList().also {
                                            it[index] = updated
                                        },
                                    ),
                                )
                            },
                            label = { Text(stringResource(R.string.automation_add_dialog_bssid)) },
                            isError = error != null,
                            supportingText = if (error != null) {
                                { WifiFieldError(stringResource(error), saveAttempts) }
                            } else null,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    TextButton(
                        onClick = {
                            onChange(state.copy(bssidInputs = state.bssidInputs + ""))
                        },
                    ) {
                        Text(stringResource(R.string.automation_bssid_add))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (ssid == null || missingBssid || invalidIndex != null) {
                    saveAttempts++
                } else {
                    onSave(
                        TrustedWifiProfile(
                            id = state.profileId,
                            name = state.name.ifBlank { ssid },
                            ssid = ssid,
                            bssids = bssids.filterNotNull().toSet(),
                            matchMode = state.matchMode,
                            enabled = state.enabled,
                        ),
                    )
                }
            }) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
private fun WifiFieldError(message: String, attempt: Int) {
    val requester = remember { BringIntoViewRequester() }
    Text(message, modifier = Modifier.bringIntoViewRequester(requester))
    LaunchedEffect(attempt) {
        // Wait for the new supporting text to be measured before scrolling to it.
        withFrameNanos { }
        requester.bringIntoView()
    }
}

@Composable
private fun MatchModeRow(
    label: String,
    summary: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(
                summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun currentWifiEditor(ssid: String, bssid: String?): WifiEditorState = WifiEditorState(
    profileId = generateTrustedProfileId(),
    ssid = ssid,
    name = ssid,
    bssidInputs = listOf(bssid.orEmpty()),
    matchMode = if (bssid.isNullOrBlank()) {
        TrustedWifiMatchMode.SSID
    } else {
        TrustedWifiMatchMode.SSID_AND_BSSID
    },
    enabled = true,
    creating = true,
)

private fun emptyEditor(): WifiEditorState = WifiEditorState(
    profileId = generateTrustedProfileId(),
    ssid = "",
    name = "",
    bssidInputs = emptyList(),
    matchMode = TrustedWifiMatchMode.SSID,
    enabled = true,
    creating = true,
)

private fun profileEditor(profile: TrustedWifiProfile): WifiEditorState = WifiEditorState(
    profileId = profile.id,
    ssid = profile.ssid,
    name = profile.name,
    bssidInputs = profile.bssids.sorted().ifEmpty { listOf("") },
    matchMode = profile.matchMode,
    enabled = profile.enabled,
    creating = false,
)
