package nova.lunavane.ui

import nova.lunavane.ui.components.ScreenContentPadding
import nova.lunavane.ui.components.ScreenTabs
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import nova.lunavane.DiagnosticEntry
import nova.lunavane.NetworkRuntimeUiState
import nova.lunavane.R
import nova.lunavane.TunnelUiState
import nova.lunavane.VirtualNetworkState
import nova.lunavane.automation.AutomationPause
import nova.lunavane.automation.AutomationState
import nova.lunavane.automation.StabilityTarget
import nova.lunavane.vpn.MultiNetworkRouteRules
import nova.lunavane.vpn.NetworkRecoveryPhase
import nova.lunavane.vpn.RoutingConflict
import nova.lunavane.vpn.RoutingConflictKind
import nova.lunavane.ui.components.DataRow
import nova.lunavane.ui.components.EmptyMessage
import nova.lunavane.ui.components.InlineHint
import nova.lunavane.ui.components.SectionCard
import nova.lunavane.ui.components.StatusPill
import nova.lunavane.ui.components.StatusTone
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val LogTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

@Composable
internal fun DiagnosticsScreen(
    state: TunnelUiState,
    diagnostics: List<DiagnosticEntry>,
    automationState: AutomationState,
    automationBlocked: String?,
    onSetRouteRule: (String, String?) -> Boolean,
    onClearDiagnostics: () -> Unit,
) {
    var section by rememberSaveable { mutableStateOf(0) }
    val overviewList = rememberLazyListState()
    val routingList = rememberLazyListState()
    val logList = rememberLazyListState()
    val status = deriveConnectionStatus(state)
    val activePathPeers = state.peers.count { peer -> peer.paths.any { it.active } }
    val multiNetwork = state.usesMultiNetworkRuntime()

    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        ScreenTabs(
            labels = listOf(
                stringResource(R.string.ui_overview),
                stringResource(R.string.traffic_routing_title_short),
                stringResource(R.string.diagnostics_logs),
            ),
            selected = section,
            onSelect = { section = it },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            state = when (section) { 0 -> overviewList; 1 -> routingList; else -> logList },
            contentPadding = ScreenContentPadding,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
        if (section == 0) {
        item {
            SectionCard(title = stringResource(R.string.diagnostics_runtime_title)) {
                DataRow(
                    label = stringResource(R.string.diagnostics_connection),
                    value = connectionStatusLabel(status),
                )
                if (multiNetwork) {
                    DataRow(
                        label = stringResource(R.string.diagnostics_target_networks),
                        value = state.targetNetworkIds.size.toString(),
                    )
                    DataRow(
                        label = stringResource(R.string.diagnostics_connected_networks),
                        value = state.connectedNetworkCount.toString(),
                    )
                    DataRow(
                        label = stringResource(R.string.diagnostics_waiting_networks),
                        value = state.waitingNetworkCount.toString(),
                    )
                    DataRow(
                        label = stringResource(R.string.diagnostics_failed_networks),
                        value = state.failedNetworkCount.toString(),
                    )
                }
                DataRow(
                    label = stringResource(R.string.diagnostics_node),
                    value = nodeStateLabel(state.nodeState),
                )
                if (!multiNetwork) {
                    DataRow(
                        label = stringResource(R.string.diagnostics_network),
                        value = networkStateLabel(state.networkState),
                    )
                }
                DataRow(
                    label = stringResource(R.string.diagnostics_udp),
                    value = udpStatusLabel(state),
                )
                DataRow(
                    label = stringResource(R.string.diagnostics_recovery),
                    value = if (state.tunnelActive) {
                        recoveryPhaseLabel(state.recoveryPhase)
                    } else {
                        stringResource(R.string.value_unavailable)
                    },
                )
                DataRow(
                    label = stringResource(R.string.diagnostics_underlay),
                    value = underlayLabel(state.underlayTransport),
                )
                DataRow(
                    label = stringResource(R.string.diagnostics_rebuilding),
                    value = if (state.rebuildingUnderlay) {
                        stringResource(R.string.diagnostics_rebuilding_value)
                    } else {
                        stringResource(R.string.value_unavailable)
                    },
                )
                DataRow(
                    label = stringResource(R.string.diagnostics_tun_mtu),
                    value = state.tunMtu?.toString() ?: stringResource(R.string.value_unavailable),
                    monospace = true,
                )
                DataRow(
                    label = stringResource(R.string.diagnostics_peers),
                    value = if (state.peersQueried) {
                        stringResource(
                            R.string.diagnostics_peers_value,
                            state.peers.size,
                            activePathPeers,
                        )
                    } else {
                        stringResource(R.string.diagnostics_peers_pending)
                    },
                )
                if (multiNetwork) {
                    DataRow(
                        label = stringResource(R.string.diagnostics_target_network_ids),
                        value = state.targetNetworkIds.sorted().joinToString("\n")
                            .ifBlank { stringResource(R.string.value_unavailable) },
                        monospace = true,
                    )
                } else {
                    DataRow(
                        label = stringResource(R.string.diagnostics_network_id),
                        value = state.networkId.ifBlank { stringResource(R.string.value_unavailable) },
                        monospace = true,
                    )
                }
                DataRow(
                    label = stringResource(R.string.diagnostics_node_id),
                    value = state.nodeAddress.ifBlank { stringResource(R.string.value_unavailable) },
                    monospace = true,
                )
                if (multiNetwork) {
                    DataRow(
                        label = stringResource(R.string.diagnostics_sync_request),
                        value = state.networkSyncRequestId.takeIf { it > 0 }
                            ?.toString()
                            ?: stringResource(R.string.value_unavailable),
                        monospace = true,
                    )
                }
            }
        }

        item {
            AutomationDiagnosticsCard(
                automationState = automationState,
                automationBlocked = automationBlocked,
            )
        }

        item {
            SectionCard(title = stringResource(R.string.diagnostics_service_status)) {
                DataRow(
                    label = stringResource(R.string.diagnostics_service_state),
                    value = serviceStatusLabel(state.status),
                )
                if (state.detail.isNotBlank()) {
                    DataRow(
                        label = stringResource(R.string.diagnostics_service_detail),
                        value = state.detail,
                    )
                }
                val lastError = state.lastError
                if (lastError != null) {
                    DataRow(
                        label = stringResource(R.string.diagnostics_last_error),
                        value = lastError,
                    )
                }
                val tunConfigurationError = state.tunConfigurationError
                if (tunConfigurationError != null) {
                    DataRow(
                        label = stringResource(R.string.diagnostics_tun_configuration_error),
                        value = tunConfigurationError,
                    )
                }
            }
        }

        }
        if (section == 1) {
            item {
                SectionCard(title = stringResource(R.string.traffic_routing_title)) {
                state.applicationRouting?.let { routing ->
                    DataRow(
                        label = stringResource(R.string.diagnostics_application_routing),
                        value = stringResource(when (routing.effectiveMode) {
                            nova.lunavane.vpn.ApplicationRoutingMode.ALL -> R.string.traffic_app_mode_all
                            nova.lunavane.vpn.ApplicationRoutingMode.ALLOWLIST -> R.string.traffic_app_mode_allowlist
                            nova.lunavane.vpn.ApplicationRoutingMode.DENYLIST -> R.string.traffic_app_mode_denylist
                        }),
                    )
                    DataRow(
                        label = stringResource(R.string.diagnostics_application_rules),
                        value = routing.appliedRuleCount.toString(),
                    )
                    if (routing.invalidApplications.isNotEmpty()) {
                        DataRow(
                            label = stringResource(R.string.diagnostics_invalid_applications),
                            value = routing.invalidApplications.joinToString("\n") { it.packageName },
                            monospace = true,
                        )
                    }
                }
                DataRow(
                    label = stringResource(R.string.diagnostics_installed_routes),
                    value = state.installedTunRoutes.joinToString("\n")
                        .ifBlank { stringResource(R.string.value_unavailable) },
                    monospace = true,
                )
                DataRow(
                    label = stringResource(R.string.diagnostics_excluded_routes),
                    value = state.excludedTunRoutes.joinToString("\n")
                        .ifBlank { stringResource(R.string.value_unavailable) },
                    monospace = true,
                )
                DataRow(
                    label = stringResource(R.string.diagnostics_dns_policy),
                    value = stringResource(when (state.dnsPolicyMode) {
                        "NETWORK" -> R.string.traffic_dns_network
                        "DISABLED" -> R.string.traffic_dns_disabled
                        "CUSTOM" -> R.string.traffic_dns_custom
                        else -> R.string.traffic_dns_automatic
                    }),
                )
                state.dnsTransport?.let { transport ->
                    DataRow(
                        label = stringResource(R.string.diagnostics_dns_transport),
                        value = stringResource(if (transport == "SYSTEM_NETWORK") {
                            R.string.traffic_dns_system_transport
                        } else R.string.traffic_dns_vpn_transport),
                    )
                }
                DataRow(
                    label = stringResource(R.string.diagnostics_dns_global),
                    value = state.dnsServers.joinToString(", ")
                        .ifBlank { stringResource(R.string.value_unavailable) },
                    monospace = true,
                )
                if (state.dnsDomain.isNotBlank()) {
                    DataRow(
                        label = stringResource(R.string.diagnostics_dns_domain),
                        value = state.dnsDomain,
                        monospace = true,
                    )
                }
                }
            }
        if (multiNetwork) {
            item {
                NetworkRuntimesCard(state = state)
            }
            item {
                RouteConflictsCard(state = state, onSetRouteRule = onSetRouteRule)
            }
        }

        }
        if (section == 2) {
        item {
            Row(
                modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.diagnostics_logs),
                        modifier = Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (diagnostics.isNotEmpty()) {
                        StatusPill(
                            text = pluralStringResource(
                                R.plurals.log_entry_count,
                                diagnostics.size,
                                diagnostics.size,
                            ),
                        )
                    }
                }
                TextButton(
                    onClick = onClearDiagnostics,
                    enabled = diagnostics.isNotEmpty(),
                ) {
                    Text(stringResource(R.string.action_clear_logs))
                }
            }
        }

        if (diagnostics.isEmpty()) {
            item {
                SectionCard {
                    EmptyMessage(stringResource(R.string.diagnostics_logs_empty))
                }
            }
        } else {
            items(diagnostics.asReversed(), key = DiagnosticEntry::id) { entry ->
                LogEntry(entry)
            }
        }

        }
        item { Spacer(Modifier.height(4.dp)) }
        }
    }
}

@Composable
private fun NetworkRuntimesCard(state: TunnelUiState) {
    val networkIds = (state.targetNetworkIds + state.networks.keys).sorted()
    SectionCard(title = stringResource(R.string.diagnostics_networks_title)) {
        if (networkIds.isEmpty()) {
            EmptyMessage(stringResource(R.string.diagnostics_networks_empty))
            return@SectionCard
        }
        networkIds.forEachIndexed { index, networkId ->
            if (index > 0) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            NetworkRuntimeBlock(
                networkId = networkId,
                runtime = state.networks[networkId],
                state = state,
            )
        }
    }
}

@Composable
private fun NetworkRuntimeBlock(
    networkId: String,
    runtime: NetworkRuntimeUiState?,
    state: TunnelUiState,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = runtime?.name?.takeIf(String::isNotBlank) ?: networkId,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            StatusPill(
                text = networkStateLabel(runtime?.state ?: VirtualNetworkState.IDLE),
                tone = when {
                    runtime?.isFailed == true -> StatusTone.ERROR
                    runtime != null -> networkStateTone(runtime.state)
                    else -> networkStateTone(VirtualNetworkState.IDLE)
                },
            )
        }
        if (runtime == null) {
            EmptyMessage(stringResource(R.string.diagnostics_network_not_reported))
            return@Column
        }
        DataRow(
            label = stringResource(R.string.networks_network_id),
            value = networkId,
            monospace = true,
        )
        DataRow(
            label = stringResource(R.string.diagnostics_installed),
            value = if (runtime.installed) {
                stringResource(R.string.networks_installed_yes)
            } else {
                stringResource(R.string.networks_installed_no)
            },
        )
        DataRow(
            label = stringResource(R.string.diagnostics_assigned_addresses),
            value = runtime.assignedAddresses.joinToString(" · ")
                .ifBlank { stringResource(R.string.value_unavailable) },
            monospace = true,
        )
        if (runtime.installedAddresses.isNotEmpty() &&
            runtime.installedAddresses != runtime.assignedAddresses
        ) {
            DataRow(
                label = stringResource(R.string.diagnostics_installed_addresses),
                value = runtime.installedAddresses.joinToString(" · "),
                monospace = true,
            )
        }
        DataRow(
            label = stringResource(R.string.diagnostics_applied_routes),
            value = when {
                runtime.activeRoutes.isNotEmpty() -> runtime.activeRoutes.joinToString("\n")
                runtime.state == VirtualNetworkState.AUTHORIZED ->
                    stringResource(R.string.networks_no_routes)
                else -> stringResource(R.string.value_unavailable)
            },
            monospace = runtime.activeRoutes.isNotEmpty(),
        )
        if (runtime.offeredRoutes.isNotEmpty() && runtime.offeredRoutes != runtime.activeRoutes) {
            DataRow(
                label = stringResource(R.string.diagnostics_offered_routes),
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
        if (runtime.mtu != null) {
            DataRow(
                label = stringResource(R.string.networks_mtu),
                value = runtime.mtu.toString(),
                monospace = true,
            )
        }
        val runtimeError = runtime.error
        if (runtimeError != null) {
            InlineHint(text = runtimeError)
        }
        if (state.targetNetworkIds.isNotEmpty() && networkId !in state.targetNetworkIds) {
            Text(
                text = stringResource(R.string.diagnostics_network_not_target),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RouteConflictsCard(
    state: TunnelUiState,
    onSetRouteRule: (String, String?) -> Boolean,
) {
    SectionCard(
        title = stringResource(R.string.diagnostics_route_conflicts),
        action = if (state.routeConflicts.isNotEmpty()) {
            {
                StatusPill(
                    text = pluralStringResource(
                        R.plurals.route_conflict_count,
                        state.routeConflicts.size,
                        state.routeConflicts.size,
                    ),
                    tone = StatusTone.WARNING,
                )
            }
        } else {
            null
        },
    ) {
        if (state.routeConflicts.isEmpty()) {
            EmptyMessage(stringResource(R.string.diagnostics_route_conflicts_empty))
            return@SectionCard
        }
        state.routeConflicts.forEachIndexed { index, conflict ->
            if (index > 0) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            RoutingConflictBlock(
                conflict = conflict,
                state = state,
                onSetRouteRule = onSetRouteRule,
            )
        }
    }
}

@Composable
private fun RoutingConflictBlock(
    conflict: RoutingConflict,
    state: TunnelUiState,
    onSetRouteRule: (String, String?) -> Boolean,
) {
    var saveFailed by remember(conflict.key) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusPill(
                text = routingConflictKindLabel(conflict.kind),
                tone = routingConflictTone(conflict),
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = routingConflictDescription(conflict),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyLarge,
                fontFamily = FontFamily.Monospace,
            )
        }
        if (conflict.key.isNotBlank() && conflict.key != conflict.prefixLabel) {
            DataRow(
                label = stringResource(R.string.diagnostics_conflict_key),
                value = conflict.key,
                monospace = true,
            )
        }
        DataRow(
            label = stringResource(R.string.diagnostics_conflict_networks),
            value = conflict.networkIds.joinToString(", ") { id ->
                state.networks[id]?.name?.takeIf(String::isNotBlank) ?: id
            }.ifBlank { stringResource(R.string.value_unavailable) },
        )
        val selectedNetworkId = conflict.selectedNetworkId
        if (selectedNetworkId != null) {
            DataRow(
                label = stringResource(R.string.diagnostics_conflict_selected),
                value = state.networks[selectedNetworkId]?.name
                    ?.takeIf(String::isNotBlank)
                    ?: selectedNetworkId,
            )
        }
        DataRow(
            label = stringResource(R.string.diagnostics_conflict_resolvable),
            value = if (conflict.resolvable) {
                stringResource(R.string.diagnostics_conflict_resolvable_yes)
            } else {
                stringResource(R.string.diagnostics_conflict_resolvable_no)
            },
        )
        DataRow(
            label = stringResource(R.string.diagnostics_conflict_applied),
            value = if (conflict.applied) {
                stringResource(R.string.diagnostics_conflict_applied_yes)
            } else {
                stringResource(R.string.diagnostics_conflict_applied_no)
            },
        )
        val ruleKey = conflictRuleKey(conflict)
        if (ruleKey != null) {
            Text(
                text = stringResource(R.string.diagnostics_conflict_pick_title),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                conflict.networkIds.forEach { networkId ->
                    TextButton(
                        onClick = { saveFailed = !onSetRouteRule(ruleKey, networkId) },
                        enabled = conflict.selectedNetworkId != networkId,
                    ) {
                        Text(
                            state.networks[networkId]?.name
                                ?.takeIf(String::isNotBlank)
                                ?: networkId,
                        )
                    }
                }
            }
            TextButton(onClick = { saveFailed = !onSetRouteRule(ruleKey, "") }) {
                Text(stringResource(R.string.diagnostics_conflict_disable))
            }
            if (saveFailed) {
                InlineHint(text = stringResource(R.string.networks_route_rule_save_failed))
            }
        }
    }
}

/**
 * DNS profile and duplicate-address conflicts have persisted rule keys, unlike unresolvable
 * diagnostics. Route-prefix rules keep their existing editor on the Networks tab.
 */
private fun conflictRuleKey(conflict: RoutingConflict): String? {
    if (!conflict.resolvable) return null
    return when {
        conflict.kind == RoutingConflictKind.DNS_CONFLICT &&
            conflict.key == MultiNetworkRouteRules.DNS_KEY -> conflict.key
        conflict.kind == RoutingConflictKind.DUPLICATE_ADDRESS &&
            conflict.key.startsWith("address:") -> conflict.key
        else -> null
    }
}

private fun routingConflictTone(conflict: RoutingConflict): StatusTone {
    if (!conflict.resolvable) return StatusTone.ERROR
    return when (conflict.kind) {
        RoutingConflictKind.INVALID_ROUTE,
        RoutingConflictKind.INVALID_ADDRESS,
        RoutingConflictKind.INVALID_GATEWAY,
        RoutingConflictKind.INVALID_DNS,
        RoutingConflictKind.GATEWAY_UNRESOLVABLE,
        RoutingConflictKind.ROUTE_RULE_UNRESOLVED,
        RoutingConflictKind.DNS_CONFLICT,
        -> StatusTone.ERROR
        RoutingConflictKind.DUPLICATE_ROUTE,
        RoutingConflictKind.DEFAULT_ROUTE,
        RoutingConflictKind.ROUTE_OVERLAP,
        RoutingConflictKind.AMBIGUOUS_NEXT_HOP,
        RoutingConflictKind.DUPLICATE_ADDRESS,
        -> StatusTone.WARNING
        else -> StatusTone.NEUTRAL
    }
}

@Composable
private fun AutomationDiagnosticsCard(
    automationState: AutomationState,
    automationBlocked: String?,
) {
    SectionCard(title = stringResource(R.string.automation_decision_title)) {
        DataRow(
            label = stringResource(R.string.automation_decision_phase),
            value = automationPhaseLabel(automationState.phase),
        )
        DataRow(
            label = stringResource(R.string.automation_decision_last),
            value = automationDecisionLabel(automationState.lastDecision),
        )
        DataRow(
            label = stringResource(R.string.automation_decision_trigger),
            value = automationTriggerLabel(automationState.lastTrigger),
        )
        DataRow(
            label = stringResource(R.string.automation_decision_reason),
            value = automationReasonLabel(automationState.reason),
        )
        DataRow(
            label = stringResource(R.string.automation_physical_active),
            value = physicalTransportLabel(automationState.physical.active),
        )
        DataRow(
            label = stringResource(R.string.automation_physical_available),
            value = automationState.physical.available
                .map { physicalTransportLabel(it) }
                .distinct()
                .sorted()
                .joinToString(", ")
                .ifBlank { stringResource(R.string.value_unavailable) },
        )
        DataRow(
            label = stringResource(R.string.automation_physical_identity),
            value = when {
                automationState.matched != null ->
                    stringResource(R.string.automation_current_match_trusted, automationState.matched.profileName)
                automationState.physical.wifi?.hasSsid == true ->
                    stringResource(R.string.automation_current_match_none)
                else -> stringResource(R.string.automation_current_match_unknown)
            },
        )
        DataRow(
            label = stringResource(R.string.automation_decision_pause),
            value = when (automationState.pause) {
                AutomationPause.NONE -> stringResource(R.string.automation_pause_none)
                AutomationPause.UNTIL_NEXT_BOOT -> stringResource(R.string.automation_pause_until_boot)
                AutomationPause.EXPLICIT -> stringResource(R.string.automation_pause_explicit)
            },
        )
        DataRow(
            label = stringResource(R.string.automation_decision_override),
            value = if (automationState.overrideActive) {
                stringResource(R.string.automation_decision_override_active)
            } else {
                stringResource(R.string.value_unavailable)
            },
        )
        DataRow(
            label = stringResource(R.string.automation_decision_recovery),
            value = if (automationState.recoveryPending) {
                stringResource(R.string.automation_decision_recovery_pending)
            } else {
                stringResource(R.string.value_unavailable)
            },
        )
        DataRow(
            label = stringResource(R.string.automation_decision_stability),
            value = if (automationState.pendingStability != null &&
                automationState.pendingStability.target == StabilityTarget.SUSPEND
            ) {
                stringResource(R.string.automation_decision_stability_pending)
            } else if (automationState.pendingStability != null) {
                stringResource(R.string.automation_decision_stability_pending)
            } else {
                stringResource(R.string.value_unavailable)
            },
        )
        DataRow(
            label = stringResource(R.string.automation_decision_monitor),
            value = if (automationState.requiresMonitor) {
                stringResource(R.string.automation_decision_monitor_active)
            } else {
                stringResource(R.string.automation_decision_monitor_stopped)
            },
        )
        DataRow(
            label = stringResource(R.string.automation_decision_vpn_authorization),
            value = if (automationState.vpnAuthorized) {
                stringResource(R.string.automation_vpn_authorized)
            } else {
                stringResource(R.string.automation_vpn_not_authorized)
            },
        )
        if (automationBlocked != null) {
            DataRow(
                label = stringResource(R.string.automation_listener_blocked_title),
                value = automationBlocked,
            )
        }
    }
}

@Composable
private fun udpStatusLabel(state: TunnelUiState): String {
    if (!state.tunnelActive) return stringResource(R.string.diagnostics_udp_stopped)
    return when (state.recoveryPhase) {
        NetworkRecoveryPhase.READY -> stringResource(R.string.diagnostics_udp_ready)
        NetworkRecoveryPhase.RECOVERING,
        NetworkRecoveryPhase.RETRY_WAIT,
        NetworkRecoveryPhase.SWITCHING,
        -> stringResource(R.string.diagnostics_udp_recovering)
        NetworkRecoveryPhase.WAITING_FOR_NETWORK ->
            stringResource(R.string.diagnostics_udp_waiting)
        NetworkRecoveryPhase.EXHAUSTED -> stringResource(R.string.diagnostics_udp_failed)
        NetworkRecoveryPhase.STOPPED -> stringResource(R.string.diagnostics_udp_stopped)
    }
}

@Composable
private fun LogEntry(entry: DiagnosticEntry) {
    Column(modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth()) {
        SelectionContainer {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Text(
                    text = Instant.ofEpochMilli(entry.timestampMillis)
                        .atZone(ZoneId.systemDefault())
                        .format(LogTimeFormatter),
                    modifier = Modifier.width(64.dp),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = entry.message,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        )
    }
}
