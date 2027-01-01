package nova.lunavane.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import nova.lunavane.ui.components.WelcomeOrbit
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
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
import nova.lunavane.automation.AutomationState
import nova.lunavane.ui.components.ClickableRow
import nova.lunavane.ui.components.DataRow
import nova.lunavane.ui.components.PowerButton
import nova.lunavane.ui.components.ScreenContentPadding
import nova.lunavane.ui.components.SectionCard

internal val HomeSplitWidth = 880.dp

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
    onOpenNetworks: () -> Unit,
    onOpenAddNetwork: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenTrustedWifi: () -> Unit,
) {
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
        automationState.phase == AutomationPhase.WAITING_FOR_WIFI_IDENTITY ->
            stringResource(R.string.automation_phase_waiting_wifi)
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
        automationState.phase == AutomationPhase.WAITING_FOR_WIFI_IDENTITY ->
            stringResource(R.string.home_automation_waiting_wifi_body)
        automationState.phase == AutomationPhase.WAITING_FOR_PERMISSION ->
            stringResource(R.string.home_automation_waiting_permission_body)
        else -> null
    }

    val presentation = homePresentation(hasNetworks, enabledCount, state.tunnelActive, actionPending)
    val setup = presentation != HomePresentation.SESSION
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val split = state.tunnelActive && maxWidth >= 760.dp && maxWidth > maxHeight
        val hasNotices = bootNotice != null || permissionDenied || automationBlocked != null ||
            automationState.phase == AutomationPhase.PAUSED_BY_USER || status.isFailure
        val centerSetup = setup && !hasNotices
        val centerIdle = !setup && !state.tunnelActive && !actionPending && !hasNotices && automationHeadline == null
        val compactHome = maxHeight < 480.dp
        val buttonSize = when {
            split && maxHeight >= 400.dp -> 200.dp
            compactHome -> 120.dp
            state.tunnelActive || maxHeight < 560.dp -> 168.dp
            else -> 208.dp
        }
        HomeLayout(
            split = split,
            centered = centerSetup || centerIdle,
            control = {
                if (setup) {
                    // One state, one explanation, one action. No disabled power
                    // control or empty detail table before a network exists.
                    Column(
                        modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        WelcomeOrbit(compact = compactHome)
                        Spacer(Modifier.height(24.dp))
                        Text(
                            stringResource(if (hasNetworks) R.string.home_enable_network_title else R.string.home_add_network_title),
                            style = MaterialTheme.typography.headlineMedium,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            stringResource(if (hasNetworks) R.string.home_enable_network_body else R.string.home_add_network_body),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(24.dp))
                        Button(onClick = if (hasNetworks) onOpenNetworks else onOpenAddNetwork, modifier = Modifier.widthIn(min = 204.dp).heightIn(min = 54.dp)) {
                            if (!hasNetworks) {
                                Icon(Icons.Filled.Add, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                            }
                            Text(stringResource(if (hasNetworks) R.string.action_manage_networks else R.string.action_add_network))
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = if (compactHome || state.tunnelActive) 12.dp else 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        PowerButton(
                            status = status,
                            enabled = powerEnabled,
                            contentDescription = powerDescription,
                            stateDescription = automationHeadline?.takeUnless { state.tunnelActive } ?: connectionStatusLabel(status),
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
                            animationSpec = if (motionEnabled) tween(150) else snap(),
                            label = "connection-status",
                        ) { shownStatus ->
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = if (!state.tunnelActive && automationHeadline != null) automationHeadline
                                        else connectionStatusLabel(shownStatus),
                                    style = MaterialTheme.typography.headlineMedium,
                                    color = when {
                                        shownStatus.isFailure -> MaterialTheme.colorScheme.error
                                        shownStatus == ConnectionStatus.CONNECTED || (!state.tunnelActive && automationHeadline != null) -> MaterialTheme.colorScheme.primary
                                        else -> MaterialTheme.colorScheme.onSurface
                                    },
                                    textAlign = TextAlign.Center,
                                )
                                Text(
                                    text = if (!state.tunnelActive && automationBody != null) automationBody
                                        else connectionStatusDescription(shownStatus, state),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                        if (connectPending) {
                            TextButton(onClick = onCancelConnect) { Text(stringResource(R.string.action_cancel_connect)) }
                        } else if (!state.tunnelActive && automationState.phase == AutomationPhase.PAUSED_BY_USER) {
                            TextButton(onClick = onResumeAutomation) { Text(stringResource(R.string.automation_resume)) }
                        } else if (!state.tunnelActive && automationState.phase == AutomationPhase.WAITING_FOR_WIFI_IDENTITY) {
                            TextButton(onClick = onOpenTrustedWifi) {
                                Text(stringResource(R.string.automation_trusted_wifi_manage))
                            }
                        } else if (!state.tunnelActive && automationState.phase == AutomationPhase.SUSPENDED_BY_TRUSTED_WIFI) {
                            TextButton(onClick = onOpenDiagnostics) { Text(stringResource(R.string.action_open_diagnostics)) }
                        }
                    }
                }
            },
            details = {
                if (!setup && hasNetworks) {
                    val target = profiles.singleOrNull { it.networkId in enabledNetworkIds }
                    SectionCard(compact = !state.tunnelActive) {
                        ClickableRow(
                            title = target?.let { it.name.ifBlank { it.networkId } }
                                ?: stringResource(R.string.nav_networks),
                            monospaceTitle = target != null && target.name.isBlank(),
                            leading = {
                                Icon(
                                    painterResource(R.drawable.ic_luna_mesh),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(28.dp),
                                )
                            },
                            subtitle = stringResource(R.string.home_enabled_networks, enabledCount, profiles.size),
                            onClick = onOpenNetworks,
                        )
                    }
                }
                if ((setup || state.tunnelActive) && automationState.phase == AutomationPhase.PAUSED_BY_USER) {
                    PromptCard(
                        title = stringResource(R.string.home_automation_paused_title),
                        body = automationBody.orEmpty(),
                        actionLabel = stringResource(R.string.automation_resume),
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        onAction = onResumeAutomation,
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
                        shape = MaterialTheme.shapes.medium,
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = state.lastError ?: stringResource(R.string.home_error_hint),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            TextButton(onClick = onOpenDiagnostics) {
                                Text(stringResource(R.string.action_open_diagnostics))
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

                if (homeShowsRuntimeDetails(state.tunnelActive)) SectionCard(title = stringResource(R.string.home_connection_details)) {
                    if (multiNetwork && state.targetNetworkIds.size > 1) {
                        DataRow(
                            label = stringResource(R.string.home_metric_networks),
                            value = stringResource(
                                R.string.home_metric_networks_value,
                                state.connectedNetworkCount,
                                state.targetNetworkIds.size,
                            ),
                        )
                    } else if (!multiNetwork) {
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
            },
        )
    }
}

@Composable
private fun HomeLayout(
    split: Boolean,
    centered: Boolean,
    control: @Composable () -> Unit,
    details: @Composable () -> Unit,
) {
    Box(Modifier.fillMaxSize().padding(ScreenContentPadding), contentAlignment = Alignment.Center) {
        if (split) {
            Row(
                modifier = Modifier.widthIn(max = HomeSplitWidth).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(32.dp),
            ) {
                Column(
                    modifier = Modifier.weight(.42f).fillMaxHeight().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.Center,
                ) { control() }
                Column(
                    modifier = Modifier.weight(.58f).fillMaxHeight().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                ) { details() }
            }
        } else {
            Column(
                modifier = Modifier.widthIn(max = 480.dp).fillMaxSize().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = if (centered) Arrangement.Center else Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
            ) {
                control()
                details()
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
) {
    Card(
        modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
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
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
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
