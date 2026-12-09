package nova.lunavane.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import nova.lunavane.BootStartupNotice
import nova.lunavane.R
import nova.lunavane.SavedNetwork
import nova.lunavane.TunnelUiState
import nova.lunavane.automation.AutomationPause
import nova.lunavane.automation.AutomationPhase
import nova.lunavane.automation.AutomationReason
import nova.lunavane.automation.AutomationState
import nova.lunavane.ui.components.DataRow
import nova.lunavane.ui.components.EmptyMessage
import nova.lunavane.ui.components.PowerButton
import nova.lunavane.ui.components.ScreenContentPadding
import nova.lunavane.ui.components.SectionCard
import nova.lunavane.ui.components.StatusPill
import nova.lunavane.ui.components.StatusTone

@Composable
internal fun HomeScreen(
    state: TunnelUiState,
    bootNotice: BootStartupNotice?,
    automationState: AutomationState,
    automationBlocked: String?,
    onDismissBootNotice: () -> Unit,
    onResumeAutomation: () -> Unit,
    profiles: List<SavedNetwork>,
    enabledNetworkIds: Set<String>,
    actionPending: Boolean,
    connectPending: Boolean,
    permissionDenied: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onCancelConnect: () -> Unit,
    onSetNetworkEnabled: (String, Boolean) -> Unit,
    onRetryNetwork: (String) -> Unit,
    onOpenNetworks: () -> Unit,
    onOpenDiagnostics: () -> Unit,
) {
    var networkPickerOpen by rememberSaveable { mutableStateOf(false) }
    val status = deriveConnectionStatus(state)
    val multiNetwork = state.usesMultiNetworkRuntime()
    val enabledCount = profiles.count { it.networkId in enabledNetworkIds }
    val hasNetworks = profiles.isNotEmpty()
    val waitingCount = when {
        multiNetwork && status == ConnectionStatus.WAITING_FOR_AUTHORIZATION ->
            state.waitingNetworkCount
        !multiNetwork && status == ConnectionStatus.WAITING_FOR_AUTHORIZATION -> 1
        else -> 0
    }
    val failedCount = if (multiNetwork) state.failedNetworkCount else 0
    val powerConnects = !state.tunnelActive || status.isFailure
    val motionEnabled = rememberMotionEnabled()
    val powerEnabled = hasNetworks && !actionPending
    val powerDescription = when {
        !hasNetworks -> stringResource(R.string.home_no_network)
        enabledCount == 0 -> stringResource(R.string.action_manage_networks)
        powerConnects -> stringResource(R.string.action_connect)
        else -> stringResource(R.string.action_disconnect)
    }
    val virtualAddresses = if (multiNetwork) {
        state.networks.values
            .filter { it.installed }
            .flatMap { it.assignedAddresses }
            .distinct()
    } else {
        state.assignedAddresses
    }
    // Automation states are shown by their own words so a trusted-Wi-Fi hold is
    // never mistaken for a plain manual disconnection.
    val automationHeadline: String? = when {
        automationState.phase == AutomationPhase.SUSPENDED_BY_TRUSTED_WIFI ->
            stringResource(R.string.automation_phase_suspended)
        automationState.phase == AutomationPhase.PAUSED_BY_USER ->
            stringResource(R.string.automation_phase_user_paused)
        automationState.phase == AutomationPhase.WAITING_FOR_NETWORK ->
            stringResource(R.string.automation_phase_waiting_network)
        automationState.phase == AutomationPhase.WAITING_FOR_PERMISSION ->
            stringResource(R.string.automation_phase_waiting_permission)
        else -> null
    }
    val automationBody: String? = when {
        automationState.phase == AutomationPhase.SUSPENDED_BY_TRUSTED_WIFI ->
            stringResource(
                if (automationState.recoveryPending) {
                    R.string.home_automation_suspended_body
                } else {
                    // A hold without a recovery intent must not promise an automatic
                    // reconnect that will never happen.
                    R.string.home_automation_suspended_manual_body
                },
            )
        automationState.phase == AutomationPhase.PAUSED_BY_USER ->
            stringResource(
                if (automationState.pause == AutomationPause.EXPLICIT) {
                    R.string.home_automation_explicit_paused_body
                } else {
                    R.string.home_automation_paused_body
                },
            )
        automationState.phase == AutomationPhase.WAITING_FOR_NETWORK ->
            stringResource(R.string.home_automation_waiting_network_body)
        automationState.phase == AutomationPhase.WAITING_FOR_PERMISSION ->
            stringResource(R.string.home_automation_waiting_permission_body)
        else -> null
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val buttonSize = when {
            maxHeight < 560.dp -> 132.dp
            maxWidth < 360.dp -> 148.dp
            else -> 176.dp
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(ScreenContentPadding),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                TextButton(onClick = { networkPickerOpen = true }) {
                    Text(
                        text = when {
                            !hasNetworks -> stringResource(R.string.home_no_network)
                            enabledCount == 0 -> stringResource(R.string.home_no_enabled_network)
                            else -> stringResource(
                                R.string.home_enabled_networks,
                                enabledCount,
                                profiles.size,
                            )
                        },
                        style = MaterialTheme.typography.labelLarge,
                        textAlign = TextAlign.Center,
                    )
                }

                PowerButton(
                    status = status,
                    enabled = powerEnabled,
                    contentDescription = powerDescription,
                    stateDescription = connectionStatusLabel(status),
                    onClick = {
                        when {
                            enabledCount == 0 -> onOpenNetworks()
                            powerConnects -> onConnect()
                            else -> onDisconnect()
                        }
                    },
                    diameter = buttonSize,
                )

                Crossfade(
                    targetState = status,
                    animationSpec = if (motionEnabled) tween(180) else snap(),
                    label = "connection-status",
                ) { shownStatus ->
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = if (!state.tunnelActive && automationHeadline != null) {
                                automationHeadline
                            } else {
                                connectionStatusLabel(shownStatus)
                            },
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = when {
                                shownStatus.isFailure -> MaterialTheme.colorScheme.error
                                shownStatus == ConnectionStatus.CONNECTED -> MaterialTheme.colorScheme.primary
                                automationHeadline != null -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.onSurface
                            },
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = if (!hasNetworks) {
                                stringResource(R.string.home_add_network_body)
                            } else if (!state.tunnelActive && automationBody != null) {
                                automationBody
                            } else {
                                connectionStatusDescription(shownStatus, state)
                            },
                            modifier = Modifier.widthIn(max = 380.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }

                if (connectPending) {
                    // The power button is disabled while a request is pending; this is
                    // the explicit way to stop waiting for a network or the service.
                    TextButton(onClick = onCancelConnect) {
                        Text(stringResource(R.string.action_cancel_connect))
                    }
                }

                if (state.tunnelActive && automationState.reason == AutomationReason.MOBILE_DATA_ACTIVE) {
                    Text(
                        text = stringResource(R.string.home_automation_mobile_notice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }

                if (!hasNetworks) {
                    PromptCard(
                        title = stringResource(R.string.home_add_network_title),
                        body = stringResource(R.string.home_add_network_body),
                        actionLabel = stringResource(R.string.action_add_network),
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        showAddIcon = true,
                        onAction = onOpenNetworks,
                    )
                } else if (enabledCount == 0) {
                    PromptCard(
                        title = stringResource(R.string.home_enable_network_title),
                        body = stringResource(R.string.home_enable_network_body),
                        actionLabel = stringResource(R.string.action_manage_networks),
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        onAction = onOpenNetworks,
                    )
                }

                if (automationState.phase == AutomationPhase.SUSPENDED_BY_TRUSTED_WIFI) {
                    // Deliberately a different colour than a plain disconnected state:
                    // this is an intentional hold, not a failure and not a manual stop.
                    PromptCard(
                        title = stringResource(R.string.home_automation_suspended_title),
                        body = stringResource(
                            if (automationState.recoveryPending) {
                                R.string.home_automation_suspended_body
                            } else {
                                R.string.home_automation_suspended_manual_body
                            },
                        ),
                        actionLabel = stringResource(R.string.action_open_diagnostics),
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        onAction = onOpenDiagnostics,
                    )
                } else if (automationState.phase == AutomationPhase.PAUSED_BY_USER) {
                    PromptCard(
                        title = stringResource(R.string.home_automation_paused_title),
                        body = stringResource(
                            if (automationState.pause == AutomationPause.EXPLICIT) {
                                R.string.home_automation_explicit_paused_body
                            } else {
                                R.string.home_automation_paused_body
                            },
                        ),
                        actionLabel = stringResource(R.string.automation_resume),
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        onAction = onResumeAutomation,
                    )
                } else if (automationState.phase == AutomationPhase.WAITING_FOR_NETWORK && hasNetworks) {
                    HintCard(
                        text = stringResource(R.string.home_automation_waiting_network_body),
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                } else if (automationState.phase == AutomationPhase.WAITING_FOR_PERMISSION && hasNetworks) {
                    HintCard(
                        text = stringResource(R.string.home_automation_waiting_permission_body),
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                }

                if (state.tunnelActive && automationState.overrideActive) {
                    HintCard(
                        text = stringResource(R.string.home_automation_override_body),
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }

                if (automationBlocked != null) {
                    HintCard(
                        text = stringResource(R.string.home_automation_listener_blocked_body),
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        actionLabel = stringResource(R.string.action_open_diagnostics),
                        onAction = onOpenDiagnostics,
                    )
                }

                if (bootNotice != null) {
                    val noticeText = when (bootNotice) {
                        BootStartupNotice.READY -> stringResource(R.string.boot_notice_ready_body)
                        BootStartupNotice.AUTHORIZATION_REQUIRED ->
                            stringResource(R.string.boot_notice_authorization_body)
                        BootStartupNotice.NO_ENABLED_NETWORKS ->
                            stringResource(R.string.boot_notice_no_networks_body)
                        BootStartupNotice.START_FAILED ->
                            stringResource(R.string.boot_notice_start_failed_body)
                    }
                    HintCard(
                        text = noticeText,
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        actionLabel = stringResource(R.string.action_dismiss),
                        onAction = onDismissBootNotice,
                    )
                }

                if (waitingCount > 0) {
                    HintCard(
                        text = if (multiNetwork) {
                            stringResource(
                                R.string.home_waiting_authorization_hint_multi,
                                waitingCount,
                            )
                        } else if (state.nodeAddress.isBlank()) {
                            stringResource(R.string.home_waiting_authorization_hint)
                        } else {
                            stringResource(
                                R.string.home_waiting_authorization_hint_node,
                                state.nodeAddress,
                            )
                        },
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                }

                if (permissionDenied && !status.isFailure) {
                    HintCard(
                        text = stringResource(R.string.home_permission_denied),
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                }

                if (status.isFailure) {
                    Card(
                        modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(),
                        shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = state.lastError ?: stringResource(R.string.home_error_hint),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(
                                    onClick = onConnect,
                                    enabled = !actionPending,
                                ) {
                                    Text(stringResource(R.string.action_retry))
                                }
                                TextButton(onClick = onOpenDiagnostics) {
                                    Text(stringResource(R.string.action_open_diagnostics))
                                }
                            }
                        }
                    }
                } else if (failedCount > 0) {
                    HintCard(
                        text = stringResource(R.string.home_failed_networks_hint, failedCount),
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        actionLabel = stringResource(R.string.action_open_diagnostics),
                        onAction = onOpenDiagnostics,
                    )
                }

                SectionCard(title = stringResource(R.string.home_connection_details)) {
                    if (multiNetwork) {
                        DataRow(
                            label = stringResource(R.string.home_metric_networks),
                            value = stringResource(
                                R.string.home_metric_networks_value,
                                state.connectedNetworkCount,
                                state.targetNetworkIds.size,
                            ),
                        )
                    } else {
                        DataRow(
                            label = stringResource(R.string.home_metric_network),
                            value = state.networkName.ifBlank { state.networkId }
                                .ifBlank { stringResource(R.string.value_unavailable) },
                        )
                    }
                    DataRow(
                        label = stringResource(R.string.home_metric_ip),
                        value = virtualAddresses.joinToString(" · ")
                            .ifBlank { stringResource(R.string.value_unavailable) },
                        monospace = true,
                    )
                    DataRow(
                        label = stringResource(R.string.home_metric_peers_shared),
                        value = if (state.peersQueried) {
                            pluralStringResource(
                                R.plurals.peers_count,
                                state.peers.size,
                                state.peers.size,
                            )
                        } else {
                            stringResource(R.string.value_unavailable)
                        },
                    )
                    DataRow(
                        label = stringResource(R.string.home_metric_underlay),
                        value = underlayLabel(state.underlayTransport),
                    )
                    DataRow(
                        label = stringResource(R.string.home_metric_recovery),
                        value = when {
                            !state.tunnelActive -> stringResource(R.string.value_unavailable)
                            state.rebuildingUnderlay -> stringResource(R.string.recovery_rebuilding_underlay)
                            else -> recoveryPhaseLabel(state.recoveryPhase)
                        },
                    )
                    if (multiNetwork && state.tunMtu != null) {
                        DataRow(
                            label = stringResource(R.string.home_metric_mtu),
                            value = state.tunMtu.toString(),
                            monospace = true,
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))
            }
        }
    }

    if (networkPickerOpen) {
        HomeNetworkPickerSheet(
            state = state,
            profiles = profiles,
            enabledNetworkIds = enabledNetworkIds,
            actionPending = actionPending,
            onDismiss = { networkPickerOpen = false },
            onSetNetworkEnabled = onSetNetworkEnabled,
            onRetryNetwork = onRetryNetwork,
            onOpenNetworks = {
                networkPickerOpen = false
                onOpenNetworks()
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeNetworkPickerSheet(
    state: TunnelUiState,
    profiles: List<SavedNetwork>,
    enabledNetworkIds: Set<String>,
    actionPending: Boolean,
    onDismiss: () -> Unit,
    onSetNetworkEnabled: (String, Boolean) -> Unit,
    onRetryNetwork: (String) -> Unit,
    onOpenNetworks: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.home_network_picker_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = stringResource(R.string.home_network_picker_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (profiles.isEmpty()) {
                EmptyMessage(stringResource(R.string.home_network_picker_empty))
            }
            profiles.forEach { profile ->
                val enabled = profile.networkId in enabledNetworkIds
                val runtime = state.networks[profile.networkId]
                SectionCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = profile.name.ifBlank { profile.networkId },
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        if (runtime != null) {
                            StatusPill(
                                text = networkStateLabel(runtime.state),
                                tone = if (runtime.isFailed) {
                                    StatusTone.ERROR
                                } else {
                                    networkStateTone(runtime.state)
                                },
                            )
                        } else if (enabled) {
                            StatusPill(
                                text = stringResource(R.string.networks_enabled),
                                tone = StatusTone.PRIMARY,
                            )
                        } else {
                            StatusPill(
                                text = stringResource(R.string.networks_disabled),
                                tone = StatusTone.NEUTRAL,
                            )
                        }
                    }
                    DataRow(
                        label = stringResource(R.string.networks_network_id),
                        value = profile.networkId,
                        monospace = true,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (enabled) {
                            TextButton(
                                onClick = { onSetNetworkEnabled(profile.networkId, false) },
                                enabled = !actionPending,
                            ) {
                                Text(stringResource(R.string.action_disconnect))
                            }
                            if (runtime?.isFailed == true) {
                                TextButton(
                                    onClick = { onRetryNetwork(profile.networkId) },
                                    enabled = !actionPending,
                                ) {
                                    Text(stringResource(R.string.action_retry))
                                }
                            }
                        } else {
                            Button(
                                onClick = { onSetNetworkEnabled(profile.networkId, true) },
                                enabled = !actionPending,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.action_connect))
                            }
                        }
                    }
                }
            }
            TextButton(
                onClick = onOpenNetworks,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.action_manage_networks))
            }
        }
    }
}

@Composable
private fun PromptCard(
    title: String,
    body: String,
    actionLabel: String,
    containerColor: Color,
    contentColor: Color,
    onAction: () -> Unit,
    showAddIcon: Boolean = false,
) {
    Card(
        modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor,
        ),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(
                onClick = onAction,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            ) {
                if (showAddIcon) {
                    Icon(Icons.Filled.Add, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                }
                Text(text = actionLabel)
            }
        }
    }
}

@Composable
private fun HintCard(
    text: String,
    containerColor: Color,
    contentColor: Color,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Card(
        modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor,
        ),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
            )
            if (actionLabel != null && onAction != null) {
                TextButton(onClick = onAction) {
                    Text(actionLabel)
                }
            }
        }
    }
}
