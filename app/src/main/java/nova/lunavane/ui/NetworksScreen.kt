package nova.lunavane.ui

import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import nova.lunavane.NetworkRuntimeUiState
import nova.lunavane.R
import nova.lunavane.SavedNetwork
import nova.lunavane.TunnelUiState
import nova.lunavane.VirtualNetworkState
import nova.lunavane.vpn.PeerInfo
import nova.lunavane.vpn.PeerRole
import nova.lunavane.ui.components.DataRow
import nova.lunavane.ui.components.EmptyMessage
import nova.lunavane.ui.components.InlineHint
import nova.lunavane.ui.components.PeerPathCard
import nova.lunavane.ui.components.SectionCard
import nova.lunavane.ui.components.SectionHeader
import nova.lunavane.ui.components.ScreenTabs
import nova.lunavane.ui.components.StatusPill
import nova.lunavane.ui.components.TabContentWidth
import nova.lunavane.ui.components.StatusTone

@Composable
internal fun NetworksScreen(
    state: TunnelUiState,
    profiles: List<SavedNetwork>,
    enabledNetworkIds: Set<String>,
    actionPending: Boolean,
    pendingNetworkId: String,
    permissionDenied: Boolean,
    onSetNetworkEnabled: (String, Boolean) -> Unit,
    onRetryNetwork: (String) -> Unit,
    onAddNetwork: (String, String) -> Boolean,
    onRenameNetwork: (String, String) -> Boolean,
    onDeleteNetwork: (String) -> Unit,
    onMoveNetwork: (String, Int) -> Unit,
    addRequested: Boolean = false,
    onAddRequestConsumed: () -> Unit = {},
) {
    var addNetworkOpen by rememberSaveable { mutableStateOf(false) }
    var sessionExpanded by rememberSaveable { mutableStateOf(false) }
    var selectedPeerAddress by rememberSaveable { mutableStateOf<String?>(null) }
    val selectedPeer = selectedPeerAddress?.let { address ->
        state.peers.firstOrNull { it.address == address }
    }
    val savedListState = rememberLazyListState()
    val sessionListState = rememberLazyListState()

    LaunchedEffect(addRequested) {
        if (addRequested) {
            sessionExpanded = false
            addNetworkOpen = true
            onAddRequestConsumed()
        }
    }

    LaunchedEffect(selectedPeerAddress, state.peers) {
        if (selectedPeerAddress != null && selectedPeer == null) selectedPeerAddress = null
    }

    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        ScreenTabs(
            labels = listOf(stringResource(R.string.networks_saved_title), stringResource(R.string.networks_session_peers_title)),
            selected = if (sessionExpanded) 1 else 0,
            onSelect = { sessionExpanded = it == 1 },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        Box(modifier = Modifier.weight(1f).widthIn(max = TabContentWidth + 32.dp).fillMaxWidth()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = if (sessionExpanded) sessionListState else savedListState,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = if (sessionExpanded) 16.dp else 84.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!sessionExpanded) {
            if (permissionDenied) {
                item {
                    SectionCard {
                        InlineHint(text = stringResource(R.string.home_permission_denied))
                    }
                }
            }
            if (profiles.isNotEmpty()) item {
                Text(
                    text = stringResource(R.string.networks_enabled_count, enabledNetworkIds.count { id -> profiles.any { it.networkId == id } }),
                    modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth(),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (profiles.isEmpty()) {
                item {
                    SectionCard { EmptyMessage(stringResource(R.string.networks_saved_empty)) }
                }
            } else {
                items(profiles, key = SavedNetwork::networkId) { profile ->
                    SavedNetworkCard(
                        profile = profile,
                        enabled = profile.networkId in enabledNetworkIds,
                        tunnelActive = state.tunnelActive,
                        runtime = state.runtimeFor(profile.networkId),
                        actionPending = actionPending,
                        busy = actionPending && pendingNetworkId == profile.networkId,
                        canMoveUp = profiles.firstOrNull()?.networkId != profile.networkId,
                        canMoveDown = profiles.lastOrNull()?.networkId != profile.networkId,
                        onConnect = { onSetNetworkEnabled(profile.networkId, true) },
                        onDisconnect = { onSetNetworkEnabled(profile.networkId, false) },
                        onRetry = { onRetryNetwork(profile.networkId) },
                        onRename = { name -> onRenameNetwork(profile.networkId, name) },
                        onDelete = { onDeleteNetwork(profile.networkId) },
                        onMove = { offset -> onMoveNetwork(profile.networkId, offset) },
                    )
                }
            }
            }
            if (sessionExpanded) {
                if (state.tunnelActive || state.nodeAddress.isNotBlank()) item {
                    SessionDetailsCard(state = state)
                }
                item {
                    SectionHeader(
                        title = stringResource(R.string.networks_peers_shared_title),
                        trailing = {
                            if (state.peersQueried) {
                                StatusPill(
                                    text = pluralStringResource(
                                        R.plurals.peers_count,
                                        state.peers.size,
                                        state.peers.size,
                                    ),
                                )
                            }
                      },
                    )
                }
                item {
                    Text(
                        text = stringResource(R.string.networks_peers_shared_note),
                        modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                when {
                    !state.tunnelActive -> item {
                        SectionCard {
                            EmptyMessage(stringResource(R.string.networks_peers_not_connected))
                        }
                    }
                    !state.peersQueried -> item {
                        SectionCard {
                            EmptyMessage(stringResource(R.string.networks_peers_pending))
                        }
                    }
                    state.peers.isEmpty() -> item {
                        SectionCard {
                            EmptyMessage(stringResource(R.string.networks_peers_empty))
                        }
                    }
                    else -> items(state.peers, key = PeerInfo::address) { peer ->
                        PeerCard(peer = peer, onClick = { selectedPeerAddress = peer.address })
                    }
                }
            }
        }
        if (!sessionExpanded) ExtendedFloatingActionButton(
            text = { Text(stringResource(R.string.action_add_network)) },
            icon = { Icon(Icons.Filled.Add, contentDescription = null) },
            onClick = { addNetworkOpen = true },
            modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
        )
        }
    }
    if (addNetworkOpen) {
        AddNetworkDialog(
            existingIds = profiles.map(SavedNetwork::networkId).toSet(),
            actionPending = actionPending,
            onAddNetwork = onAddNetwork,
            onDismiss = { addNetworkOpen = false },
        )
    }

    if (selectedPeer != null) {
        PeerDetailSheet(peer = selectedPeer, onDismiss = { selectedPeerAddress = null })
    }
}

private fun TunnelUiState.runtimeFor(networkId: String): NetworkRuntimeUiState? {
    networks[networkId]?.let { return it }
    val legacy = networks.isEmpty() &&
        targetNetworkIds.isEmpty() &&
        tunnelActive &&
        this.networkId == networkId
    if (!legacy) return null
    return NetworkRuntimeUiState(
        networkId = networkId,
        state = networkState,
        name = networkName,
        assignedAddresses = assignedAddresses,
        activeRoutes = activeRoutes,
        dnsServers = dnsServers,
        dnsDomain = dnsDomain,
        mtu = tunMtu,
        installed = networkState == VirtualNetworkState.AUTHORIZED,
        error = lastError,
        installedAddresses = assignedAddresses,
        offeredRoutes = activeRoutes,
    )
}

@Composable
private fun AddNetworkDialog(
    existingIds: Set<String>,
    actionPending: Boolean,
    onAddNetwork: (String, String) -> Boolean,
    onDismiss: () -> Unit,
) {
    var networkId by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf("") }
    var error by rememberSaveable { mutableStateOf("") }
    val normalized = networkId.lowercase()
    val valid = isValidNetworkId(normalized)
    val duplicate = normalized in existingIds
    val saveFailedMessage = stringResource(R.string.networks_save_failed)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.networks_add_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = networkId,
                    onValueChange = { networkId = sanitizeHexInput(it, 16); error = "" },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.networks_network_id_label)) },
                    placeholder = {
                        Text(
                            text = stringResource(R.string.networks_network_id_example),
                            fontFamily = FontFamily.Monospace,
                        )
                    },
                    supportingText = { Text(stringResource(R.string.networks_network_id_hint)) },
                    enabled = !actionPending,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    textStyle = TextStyle(fontFamily = FontFamily.Monospace),
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; error = "" },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.networks_custom_name)) },
                    enabled = !actionPending,
                    singleLine = true,
                )
                if (duplicate) InlineHint(text = stringResource(R.string.networks_duplicate))
                if (error.isNotBlank()) InlineHint(text = error)
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (onAddNetwork(normalized, name)) {
                        onDismiss()
                    } else {
                        error = saveFailedMessage
                    }
                },
                enabled = valid && !duplicate && !actionPending,
            ) {
                Text(stringResource(R.string.action_add_network))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun SavedNetworkCard(
    profile: SavedNetwork,
    enabled: Boolean,
    tunnelActive: Boolean,
    runtime: NetworkRuntimeUiState?,
    actionPending: Boolean,
    busy: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onRetry: () -> Unit,
    onRename: (String) -> Boolean,
    onDelete: () -> Unit,
    onMove: (Int) -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    var detailsOpen by rememberSaveable(profile.networkId) { mutableStateOf(false) }
    var editDialogOpen by rememberSaveable(profile.networkId) { mutableStateOf(false) }
    var deleteDialogOpen by rememberSaveable(profile.networkId) { mutableStateOf(false) }
    var editName by rememberSaveable(profile.networkId) { mutableStateOf(profile.name) }
    val active = enabled || runtime != null
    val failed = runtime?.isFailed == true

    SectionCard(compact = true) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f)
                    .clickable(role = Role.Button) { detailsOpen = true }
                    .heightIn(min = 48.dp).padding(vertical = 6.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                if (profile.name.isNotBlank()) {
                    Text(profile.name, style = MaterialTheme.typography.titleMedium)
                }
                Text(
                    profile.networkId,
                    style = if (profile.name.isBlank()) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Box {
            IconButton(onClick = { menuExpanded = true }, enabled = !actionPending) {
                Icon(
                    imageVector = Icons.Filled.MoreVert,
                    contentDescription = stringResource(R.string.networks_more_options),
                )
            }
            DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.networks_edit_name)) },
                    onClick = { menuExpanded = false; editName = profile.name; editDialogOpen = true },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.networks_move_up)) },
                    enabled = canMoveUp,
                    onClick = { menuExpanded = false; onMove(-1) },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.networks_move_down)) },
                    enabled = canMoveDown,
                    onClick = { menuExpanded = false; onMove(1) },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_delete)) },
                    enabled = !actionPending,
                    onClick = { menuExpanded = false; deleteDialogOpen = true },
                )
            }
            }
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            StatusPill(
                text = if (enabled) {
                    stringResource(R.string.networks_enabled)
                } else {
                    stringResource(R.string.networks_disabled)
                },
                tone = if (enabled) StatusTone.PRIMARY else StatusTone.NEUTRAL,
            )
            if (runtime != null) {
                StatusPill(
                    text = networkStateLabel(runtime.state),
                    tone = if (runtime.isFailed) StatusTone.ERROR else networkStateTone(runtime.state),
                )
            }
        }

        runtime?.installedAddresses?.firstOrNull()?.let { address ->
            SelectionContainer {
                Text(address, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
            }
        }
        runtime?.error?.takeIf { it.isNotBlank() }?.let { InlineHint(text = it) }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (busy) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    stringResource(
                        if (enabled) R.string.networks_joining else R.string.networks_leaving,
                    ),
                )
                }
            } else if (runtime?.state == VirtualNetworkState.LEAVE_FAILED && !enabled) {
                TextButton(onClick = onDisconnect, enabled = !actionPending) {
                    Text(stringResource(R.string.action_retry))
                }
            } else if (enabled && tunnelActive) {
                TextButton(onClick = onDisconnect, enabled = !actionPending) {
                    Text(stringResource(R.string.action_disconnect))
                }
                if (failed) {
                    TextButton(onClick = onRetry, enabled = !actionPending) {
                        Text(stringResource(R.string.action_retry))
                    }
                }
            } else {
                Button(onClick = onConnect, enabled = !actionPending) {
                    Text(stringResource(R.string.action_connect))
                }
                if (enabled) {
                    TextButton(onClick = onDisconnect, enabled = !actionPending) {
                        Text(stringResource(R.string.networks_disable_network))
                    }
                }
            }
        }
    }

    if (detailsOpen) {
        ModalBottomSheet(
            onDismissRequest = { detailsOpen = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(R.string.networks_details_title), style = MaterialTheme.typography.titleLarge)
                Text(profile.name.ifBlank { profile.networkId }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                DataRow(stringResource(R.string.networks_network_id), profile.networkId, monospace = true)
                if (runtime != null) {
                    val ipv4 = runtime.assignedAddresses.filterNot { it.contains(':') }
                    val ipv6 = runtime.assignedAddresses.filter { it.contains(':') }
                    DataRow(
                        label = stringResource(R.string.networks_ipv4),
                        value = ipv4.joinToString(" · ")
                            .ifBlank { stringResource(R.string.value_unavailable) },
                        monospace = true,
                    )
                    DataRow(
                        label = stringResource(R.string.networks_ipv6),
                        value = ipv6.joinToString(" · ")
                            .ifBlank { stringResource(R.string.value_unavailable) },
                        monospace = true,
                    )
                    if (runtime.mtu != null) {
                        DataRow(
                            label = stringResource(R.string.networks_mtu),
                            value = runtime.mtu.toString(),
                            monospace = true,
                        )
                    }
                    DataRow(
                        label = stringResource(R.string.networks_installed),
                        value = if (runtime.installed) {
                            stringResource(R.string.networks_installed_yes)
                        } else {
                            stringResource(R.string.networks_installed_no)
                        },
                    )
                    DataRow(
                        label = stringResource(R.string.networks_routes),
                        value = when {
                            runtime.activeRoutes.isNotEmpty() -> runtime.activeRoutes.joinToString("\n")
                            runtime.state == VirtualNetworkState.AUTHORIZED ->
                                stringResource(R.string.networks_no_routes)
                            else -> stringResource(R.string.value_unavailable)
                        },
                        monospace = runtime.activeRoutes.isNotEmpty(),
                    )
                    if (runtime.offeredRoutes.isNotEmpty() &&
                        runtime.offeredRoutes != runtime.activeRoutes
                    ) {
                        DataRow(
                            label = stringResource(R.string.networks_offered_routes),
                            value = runtime.offeredRoutes.joinToString("\n"),
                            monospace = true,
                        )
                    }
                    if (runtime.dnsServers.isNotEmpty()) {
                        DataRow(
                            label = stringResource(R.string.networks_dns),
                            value = runtime.dnsServers.joinToString(", "),
                            monospace = true,
                        )
                    }
                    if (runtime.dnsDomain.isNotBlank()) {
                        DataRow(
                            label = stringResource(R.string.networks_search_domain),
                            value = runtime.dnsDomain,
                            monospace = true,
                        )
                    }
                    val runtimeError = runtime.error
                    if (runtimeError != null) {
                        InlineHint(text = runtimeError)
                    }
                }

                if (runtime == null) {
                    EmptyMessage(stringResource(R.string.networks_details_unavailable))
                }
            }
        }
    }
    if (editDialogOpen) {
        AlertDialog(
            onDismissRequest = { editDialogOpen = false },
            title = { Text(stringResource(R.string.networks_edit_name)) },
            text = {
                OutlinedTextField(
                    value = editName,
                    onValueChange = { editName = it },
                    label = { Text(stringResource(R.string.networks_custom_name)) },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (onRename(editName)) editDialogOpen = false
                }) { Text(stringResource(R.string.action_save)) }
            },
            dismissButton = {
                TextButton(onClick = { editDialogOpen = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
    if (deleteDialogOpen) {
        AlertDialog(
            onDismissRequest = { deleteDialogOpen = false },
            title = { Text(stringResource(R.string.networks_delete_title)) },
            text = {
                Text(
                    stringResource(
                        if (active) R.string.networks_delete_active else R.string.networks_delete_body,
                    ),
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = { deleteDialogOpen = false; onDelete() }) {
                    Text(stringResource(R.string.action_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteDialogOpen = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
internal fun RouteRulesCard(
    profiles: List<SavedNetwork>,
    routeRules: Map<String, String>,
    conflictCount: Int,
    actionPending: Boolean,
    onSetRouteRule: (String, String?) -> Boolean,
) {
    var newKey by rememberSaveable { mutableStateOf("") }
    var selectedTarget by rememberSaveable { mutableStateOf("") }
    var error by rememberSaveable { mutableStateOf("") }
    var targetMenuExpanded by remember { mutableStateOf(false) }
    val normalizedKey = newKey.trim().lowercase()
    val canonicalKey = canonicalRoutePrefixKey(normalizedKey)
    val duplicate = canonicalKey != null &&
        (routeRules.containsKey(canonicalKey) || routeRules.containsKey(normalizedKey))
    val valid = canonicalKey != null
    val effectiveTarget = selectedTarget
        .takeIf { target -> profiles.any { it.networkId == target } }
        ?: profiles.firstOrNull()?.networkId.orEmpty()
    val invalidMessage = stringResource(R.string.networks_route_rule_invalid)
    val saveFailedMessage = stringResource(R.string.networks_route_rule_save_failed)

    SectionCard(
        title = stringResource(R.string.networks_route_rules_title),
        action = if (conflictCount > 0) {
            {
                StatusPill(
                    text = pluralStringResource(
                        R.plurals.route_conflict_count,
                        conflictCount,
                        conflictCount,
                    ),
                    tone = StatusTone.WARNING,
                )
            }
        } else {
            null
        },
    ) {
        Text(
            text = stringResource(R.string.networks_route_rules_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (routeRules.isEmpty()) {
            EmptyMessage(stringResource(R.string.networks_route_rules_empty))
        } else {
            routeRules.toSortedMap().forEach { (key, target) ->
                RouteRuleRow(
                    ruleKey = key,
                    target = target,
                    profiles = profiles,
                    enabled = !actionPending,
                    onSetRouteRule = onSetRouteRule,
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }

        OutlinedTextField(
            value = newKey,
            onValueChange = { newKey = it; error = "" },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.networks_route_rule_key)) },
            supportingText = { Text(stringResource(R.string.networks_route_rule_key_hint)) },
            enabled = !actionPending,
            singleLine = true,
            textStyle = TextStyle(fontFamily = FontFamily.Monospace),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.networks_route_rule_target),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Box {
                TextButton(
                    onClick = { targetMenuExpanded = true },
                    enabled = profiles.isNotEmpty() && !actionPending,
                ) {
                    Text(
                        text = profiles.firstOrNull { it.networkId == effectiveTarget }
                            ?.name
                            ?.takeIf(String::isNotBlank)
                            ?: effectiveTarget.ifBlank { stringResource(R.string.value_unavailable) },
                    )
                }
                DropdownMenu(
                    expanded = targetMenuExpanded,
                    onDismissRequest = { targetMenuExpanded = false },
                ) {
                    profiles.forEach { profile ->
                        DropdownMenuItem(
                            text = { Text(profile.name.ifBlank { profile.networkId }) },
                            onClick = {
                                selectedTarget = profile.networkId
                                targetMenuExpanded = false
                            },
                        )
                    }
                }
            }
        }
        if (duplicate) InlineHint(text = stringResource(R.string.networks_route_rule_duplicate))
        if (newKey.isNotBlank() && !valid) InlineHint(text = invalidMessage)
        if (error.isNotBlank()) InlineHint(text = error)
        Button(
            onClick = {
                val key = canonicalKey
                if (key == null) {
                    error = invalidMessage
                } else if (onSetRouteRule(key, effectiveTarget)) {
                    newKey = ""
                    error = ""
                } else {
                    error = saveFailedMessage
                }
            },
            enabled = valid && !duplicate && effectiveTarget.isNotBlank() && !actionPending,
        ) {
            Text(stringResource(R.string.networks_route_rule_add))
        }
    }
}

private fun routeRuleLabel(key: String): String = when {
    key.startsWith("route:ipv4:") -> key.removePrefix("route:ipv4:")
    key.startsWith("route:ipv6:") -> key.removePrefix("route:ipv6:")
    else -> key
}

@Composable
private fun RouteRuleRow(
    ruleKey: String,
    target: String,
    profiles: List<SavedNetwork>,
    enabled: Boolean,
    onSetRouteRule: (String, String?) -> Boolean,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    val targetLabel = when {
        target.isBlank() -> stringResource(R.string.networks_route_rule_disabled)
        else -> profiles.firstOrNull { it.networkId == target }
            ?.name
            ?.takeIf(String::isNotBlank)
            ?: profiles.firstOrNull { it.networkId == target }?.networkId
            ?: stringResource(R.string.networks_route_rule_unknown_network)
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = routeRuleLabel(ruleKey),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
            )
            Box {
                TextButton(
                    onClick = { menuExpanded = true },
                    enabled = enabled,
                ) {
                    Text(targetLabel)
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.networks_route_rule_disabled)) },
                        onClick = {
                            saveFailed = !onSetRouteRule(ruleKey, "")
                            menuExpanded = false
                        },
                    )
                    profiles.forEach { profile ->
                        DropdownMenuItem(
                            text = { Text(profile.name.ifBlank { profile.networkId }) },
                            onClick = {
                                saveFailed = !onSetRouteRule(ruleKey, profile.networkId)
                                menuExpanded = false
                            },
                        )
                    }
                }
            }
            IconButton(
                onClick = { saveFailed = !onSetRouteRule(ruleKey, null) },
                enabled = enabled,
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(R.string.networks_route_rule_remove),
                )
            }
        }
        if (saveFailed) {
            InlineHint(text = stringResource(R.string.networks_route_rule_save_failed))
        }
    }
}

@Composable
private fun SessionDetailsCard(state: TunnelUiState) {
    SectionCard(title = stringResource(R.string.networks_session_title)) {
        DataRow(
            label = stringResource(R.string.networks_node_id),
            value = state.nodeAddress.ifBlank { stringResource(R.string.value_unavailable) },
            monospace = true,
        )
        DataRow(
            label = stringResource(R.string.networks_tun_mtu),
            value = state.tunMtu?.toString() ?: stringResource(R.string.value_unavailable),
            monospace = true,
        )
        DataRow(
            label = stringResource(R.string.networks_android_dns),
            value = state.dnsServers.joinToString(", ")
                .ifBlank { stringResource(R.string.value_unavailable) },
            monospace = true,
        )
        if (state.dnsDomain.isNotBlank()) {
            DataRow(
                label = stringResource(R.string.networks_search_domain),
                value = state.dnsDomain,
                monospace = true,
            )
        }
        Text(
            text = stringResource(R.string.networks_android_dns_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PeerCard(peer: PeerInfo, onClick: () -> Unit) {
    Card(
        onClick = onClick,
        modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Row(
            modifier = Modifier.padding(18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = peer.address,
                        style = MaterialTheme.typography.titleSmall,
                        fontFamily = FontFamily.Monospace,
                    )
                    StatusPill(text = peerRoleLabel(peer.role), tone = peerRoleTone(peer.role))
                }
                Text(
                    text = peerSummary(peer),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PeerDetailSheet(peer: PeerInfo, onDismiss: () -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.networks_peer_details_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = peer.address,
                    style = MaterialTheme.typography.headlineSmall,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                )
                StatusPill(text = peerRoleLabel(peer.role), tone = peerRoleTone(peer.role))
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            DataRow(
                label = stringResource(R.string.networks_peer_latency),
                value = peer.latencyMillis?.let {
                    stringResource(R.string.unit_milliseconds, it)
                } ?: stringResource(R.string.value_unknown),
            )
            DataRow(
                label = stringResource(R.string.networks_peer_version),
                value = peer.version?.let {
                    stringResource(R.string.networks_peer_version_value, it)
                } ?: stringResource(R.string.value_unknown),
            )
            if (peer.bonded) {
                DataRow(
                    label = stringResource(R.string.networks_peer_bonded),
                    value = if (peer.aliveLinks != null && peer.totalLinks != null) {
                        stringResource(
                            R.string.networks_peer_bonded_value,
                            peer.aliveLinks,
                            peer.totalLinks,
                        )
                    } else {
                        stringResource(R.string.networks_peer_bonded_unknown)
                    },
                )
            }
            DataRow(
                label = stringResource(R.string.networks_peer_paths),
                value = pluralStringResource(
                    R.plurals.paths_count,
                    peer.paths.size,
                    peer.paths.size,
                ),
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Text(
                text = stringResource(R.string.networks_peer_paths_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            if (peer.paths.isEmpty()) {
                EmptyMessage(stringResource(R.string.networks_peer_no_paths))
            } else {
                peer.paths.forEach { path -> PeerPathCard(path) }
            }
        }
    }
}

@Composable
private fun peerSummary(peer: PeerInfo): String {
    val latency = peer.latencyMillis?.let {
        stringResource(R.string.unit_milliseconds, it)
    } ?: stringResource(R.string.value_unknown)
    val paths = pluralStringResource(R.plurals.paths_count, peer.paths.size, peer.paths.size)
    return stringResource(R.string.networks_peer_summary, latency, paths)
}

private fun peerRoleTone(role: PeerRole): StatusTone = when (role) {
    PeerRole.MOON -> StatusTone.WARNING
    PeerRole.PLANET -> StatusTone.PRIMARY
    PeerRole.LEAF,
    PeerRole.UNKNOWN,
    -> StatusTone.NEUTRAL
}
