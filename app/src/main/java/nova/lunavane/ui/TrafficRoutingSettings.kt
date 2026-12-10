package nova.lunavane.ui

import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import nova.lunavane.ui.components.ScreenTabs
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import nova.lunavane.InstalledApplication
import nova.lunavane.InstalledApplicationList
import nova.lunavane.R
import nova.lunavane.SavedNetwork
import nova.lunavane.TrafficRoutingJsonCodec
import nova.lunavane.TunnelUiState
import nova.lunavane.ui.components.SectionCard
import nova.lunavane.vpn.ApplicationRoutingConfig
import nova.lunavane.vpn.ApplicationRoutingMode
import nova.lunavane.vpn.CustomDnsTransport
import nova.lunavane.vpn.CustomRoute
import nova.lunavane.vpn.DnsPolicyMode
import nova.lunavane.vpn.ManagedRouteDecision
import nova.lunavane.vpn.NetworkTrafficPolicy
import nova.lunavane.vpn.TrafficRoutingConfig
import nova.lunavane.vpn.normalizeCidr
import nova.lunavane.vpn.normalizeIpAddress
import nova.lunavane.vpn.normalizeTrafficNetworkId
import java.util.UUID

private val trafficRoutingDraftSaver: Saver<TrafficRoutingConfig, String> = Saver(
    save = { TrafficRoutingJsonCodec.encode(it) },
    restore = { TrafficRoutingJsonCodec.decode(it) },
)

/** Package names are a Set in the model but an ArrayList is what the Bundle holds. */
private val selectedPackagesSaver: Saver<Set<String>, ArrayList<String>> = Saver(
    save = { ArrayList(it) },
    restore = { it.toSet() },
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TrafficRoutingSettingsScreen(
    config: TrafficRoutingConfig,
    profiles: List<SavedNetwork>,
    tunnelState: TunnelUiState,
    installedApplications: InstalledApplicationList,
    applying: Boolean,
    applyFailed: Boolean,
    onOpenRouteRules: () -> Unit,
    onReloadApplications: () -> Unit,
    onSave: (TrafficRoutingConfig) -> Boolean,
) {
    // The draft survives an Activity recreation (rotation, dark-mode change). Saving
    // it through the same JSON codec used on disk also keeps the stored and edited
    // shapes identical. A new persisted config resets the draft.
    var draft by rememberSaveable(config, stateSaver = trafficRoutingDraftSaver) {
        mutableStateOf(config)
    }
    var showingApplications by rememberSaveable { mutableStateOf(false) }
    var section by rememberSaveable { mutableStateOf(0) }
    var routeDestination by rememberSaveable { mutableStateOf("") }
    var routeNetwork by rememberSaveable { mutableStateOf("") }
    var routeNextHop by rememberSaveable { mutableStateOf("") }
    var exclusionInput by rememberSaveable { mutableStateOf("") }
    var dnsServersInput by rememberSaveable(config.dns.customServers) {
        mutableStateOf(config.dns.customServers.joinToString(", "))
    }
    var dnsDomainInput by rememberSaveable(config.dns.customDomain) {
        mutableStateOf(config.dns.customDomain)
    }
    var mtuInput by rememberSaveable(config.mtuUpperBound) {
        mutableStateOf(config.mtuUpperBound?.toString().orEmpty())
    }
    var mtuInputError by rememberSaveable(config.mtuUpperBound) { mutableStateOf(false) }
    var inputError by rememberSaveable { mutableStateOf("") }
    var saved by rememberSaveable { mutableStateOf(false) }
    val invalidCidrMessage = stringResource(R.string.traffic_validation_invalid_cidr)
    val invalidMtuMessage = stringResource(R.string.traffic_validation_invalid_mtu)
    val savedNetworkMessage = stringResource(R.string.traffic_validation_saved_network)
    val invalidGatewayMessage = stringResource(R.string.traffic_validation_invalid_gateway)
    val duplicateRouteMessage = stringResource(R.string.traffic_validation_duplicate_route)
    val defaultCustomRouteMessage = stringResource(R.string.traffic_validation_default_custom_route)
    val listStates = listOf(rememberLazyListState(), rememberLazyListState(), rememberLazyListState(), rememberLazyListState())
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        ScreenTabs(
            labels = listOf(
                stringResource(R.string.ui_apps),
                stringResource(R.string.nav_networks),
                stringResource(R.string.traffic_routing_title_short),
                stringResource(R.string.ui_dns_mtu),
            ),
            selected = section,
            onSelect = { section = it },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            state = listStates[section],
            contentPadding = SettingsEditorPadding,
            verticalArrangement = Arrangement.spacedBy(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
        if (section == 2) {
        item {
            SectionCard {
                nova.lunavane.ui.components.ClickableRow(
                    title = stringResource(R.string.networks_route_rules_title),
                    subtitle = stringResource(R.string.networks_route_rules_desc),
                    onClick = onOpenRouteRules,
                )
            }
        }
        }
        if (section == 0) {
        item {
            SectionCard(title = stringResource(R.string.traffic_app_routing_title)) {
                Text(
                    stringResource(R.string.traffic_app_routing_summary),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ApplicationRoutingMode.entries.forEach { mode ->
                    RoutingChoice(
                        label = stringResource(mode.label()),
                        selected = draft.application.mode == mode,
                        onClick = { draft = draft.copy(application = draft.application.copy(mode = mode)); saved = false },
                    )
                }
                Text(
                    stringResource(R.string.traffic_app_selected_count, draft.application.packages.size),
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedButton(onClick = { showingApplications = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.traffic_manage_applications))
                }
            }
        }

        }
        if (section == 1) {
        item {
            SectionCard(title = stringResource(R.string.traffic_network_policies_title)) {
                Text(
                    stringResource(R.string.traffic_network_policies_summary),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (profiles.isEmpty()) {
                    Text(stringResource(R.string.traffic_no_saved_networks), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        profiles.forEach { profile ->
            item(key = "policy:${profile.networkId}") {
                var showRouteDecisions by rememberSaveable(profile.networkId) { mutableStateOf(false) }
                val policy = draft.networkPolicies[profile.networkId] ?: NetworkTrafficPolicy()
                val runtime = tunnelState.networks[profile.networkId]
                SectionCard(title = profile.name.ifBlank { profile.networkId }) {
                    Text(
                        profile.networkId,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    PolicySwitch(
                        title = stringResource(R.string.traffic_accept_addresses),
                        checked = policy.acceptManagedAddresses,
                        onCheckedChange = { value ->
                            draft = draft.withNetworkPolicy(profile.networkId, policy.copy(acceptManagedAddresses = value)); saved = false
                        },
                    )
                    PolicySwitch(
                        title = stringResource(R.string.traffic_accept_routes),
                        checked = policy.acceptManagedRoutes,
                        onCheckedChange = { value ->
                            draft = draft.withNetworkPolicy(profile.networkId, policy.copy(acceptManagedRoutes = value)); saved = false
                        },
                    )
                    PolicySwitch(
                        title = stringResource(R.string.traffic_accept_ipv4_default),
                        checked = policy.acceptIpv4DefaultRoute,
                        onCheckedChange = { value ->
                            draft = draft.withNetworkPolicy(profile.networkId, policy.copy(acceptIpv4DefaultRoute = value)); saved = false
                        },
                    )
                    PolicySwitch(
                        title = stringResource(R.string.traffic_accept_ipv6_default),
                        checked = policy.acceptIpv6DefaultRoute,
                        onCheckedChange = { value ->
                            draft = draft.withNetworkPolicy(profile.networkId, policy.copy(acceptIpv6DefaultRoute = value)); saved = false
                        },
                    )
                    PolicySwitch(
                        title = stringResource(R.string.traffic_accept_managed_dns),
                        checked = policy.acceptManagedDns,
                        onCheckedChange = { value ->
                            draft = draft.withNetworkPolicy(profile.networkId, policy.copy(acceptManagedDns = value)); saved = false
                        },
                    )
                    val routePrefixes = runtime?.offeredRoutes.orEmpty().mapNotNull { route ->
                        normalizeCidr(route.substringBefore(" via ")).value
                    }.distinct().filterNot { it.endsWith("/0") }
                    if (routePrefixes.isNotEmpty()) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        SettingsDisclosure(
                            title = stringResource(R.string.traffic_controller_route_decisions),
                            summary = stringResource(R.string.settings_route_count, routePrefixes.size),
                            expanded = showRouteDecisions,
                            onToggle = { showRouteDecisions = !showRouteDecisions },
                        )
                        if (showRouteDecisions) routePrefixes.forEach { cidr ->
                            ManagedRouteDecisionRow(
                                cidr = cidr,
                                decision = policy.managedRouteDecisions[cidr],
                                inheritedUse = policy.acceptManagedRoutes,
                                onDecision = { decision ->
                                    val decisions = policy.managedRouteDecisions.toMutableMap()
                                    if (decision == null) decisions.remove(cidr) else decisions[cidr] = decision
                                    draft = draft.withNetworkPolicy(
                                        profile.networkId,
                                        policy.copy(managedRouteDecisions = decisions),
                                    )
                                    saved = false
                                },
                            )
                        }
                    }
                }
            }
        }

        }
        if (section == 2) {
        item {
            SectionCard(title = stringResource(R.string.traffic_default_routes_title)) {
                DefaultRoutePicker(
                    label = stringResource(R.string.traffic_ipv4_default_route),
                    options = profiles.map { it.networkId to it.name.ifBlank { it.networkId } },
                    selected = draft.defaultRoutes.ipv4NetworkId,
                    decided = draft.defaultRoutes.ipv4DecisionMade,
                    onSelect = { id ->
                        draft = draft.copy(defaultRoutes = draft.defaultRoutes.copy(ipv4NetworkId = id, ipv4DecisionMade = true)); saved = false
                    },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                DefaultRoutePicker(
                    label = stringResource(R.string.traffic_ipv6_default_route),
                    options = profiles.map { it.networkId to it.name.ifBlank { it.networkId } },
                    selected = draft.defaultRoutes.ipv6NetworkId,
                    decided = draft.defaultRoutes.ipv6DecisionMade,
                    onSelect = { id ->
                        draft = draft.copy(defaultRoutes = draft.defaultRoutes.copy(ipv6NetworkId = id, ipv6DecisionMade = true)); saved = false
                    },
                )
                Text(
                    stringResource(R.string.traffic_default_route_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item {
            SectionCard(title = stringResource(R.string.traffic_custom_routes_title)) {
                OutlinedTextField(
                    value = routeDestination,
                    onValueChange = { routeDestination = it; inputError = "" },
                    label = { Text(stringResource(R.string.traffic_route_destination)) },
                    placeholder = { Text("10.40.0.0/16") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = routeNetwork,
                    onValueChange = { routeNetwork = it; inputError = "" },
                    label = { Text(stringResource(R.string.traffic_route_network_id)) },
                    placeholder = { Text(profiles.firstOrNull()?.networkId.orEmpty()) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = routeNextHop,
                    onValueChange = { routeNextHop = it; inputError = "" },
                    label = { Text(stringResource(R.string.traffic_route_next_hop_optional)) },
                    placeholder = { Text("10.40.0.1") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (inputError.isNotBlank()) Text(inputError, color = MaterialTheme.colorScheme.error)
                Button(
                    onClick = {
                        val destination = normalizeCidr(routeDestination).value
                        val network = normalizeTrafficNetworkId(routeNetwork).value
                        val nextHop = routeNextHop.takeIf(String::isNotBlank)?.let { normalizeIpAddress(it).value }
                        when {
                            destination == null -> inputError = invalidCidrMessage
                            destination.endsWith("/0") -> inputError = defaultCustomRouteMessage
                            network == null || profiles.none { it.networkId == network } -> inputError = savedNetworkMessage
                            routeNextHop.isNotBlank() && nextHop == null -> inputError = invalidGatewayMessage
                            draft.customRoutes.any { it.networkId == network && normalizeCidr(it.destination).value == destination } ->
                                inputError = duplicateRouteMessage
                            else -> {
                                draft = draft.copy(
                                    customRoutes = draft.customRoutes + CustomRoute(
                                        id = UUID.randomUUID().toString(),
                                        destination = destination,
                                        networkId = network,
                                        nextHop = nextHop,
                                    ),
                                )
                                routeDestination = ""
                                routeNextHop = ""
                                saved = false
                                inputError = ""
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.traffic_add_custom_route)) }
                draft.customRoutes.forEach { route ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(route.destination, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "${route.networkId}${route.nextHop?.let { " · $it" }.orEmpty()}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(onClick = {
                            draft = draft.copy(customRoutes = draft.customRoutes.filterNot { it.id == route.id }); saved = false
                        }) { Text(stringResource(R.string.action_remove)) }
                    }
                }
            }
        }

        item {
            SectionCard(title = stringResource(R.string.traffic_exclusions_title)) {
                PolicySwitch(
                    title = stringResource(R.string.traffic_exclude_physical_lan),
                    checked = draft.exclusions.excludePhysicalLan,
                    onCheckedChange = { enabled ->
                        draft = draft.copy(exclusions = draft.exclusions.copy(excludePhysicalLan = enabled)); saved = false
                    },
                )
                Text(
                    stringResource(R.string.traffic_exclusions_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = exclusionInput,
                    onValueChange = { exclusionInput = it; inputError = "" },
                    label = { Text(stringResource(R.string.traffic_exclusion_cidr)) },
                    placeholder = { Text("192.168.0.0/16") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(
                    onClick = {
                        val cidr = normalizeCidr(exclusionInput).value
                        if (cidr == null) inputError = invalidCidrMessage
                        else {
                            draft = draft.copy(exclusions = draft.exclusions.copy(cidrs = draft.exclusions.cidrs + cidr))
                            exclusionInput = ""
                            inputError = ""
                            saved = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.traffic_add_exclusion)) }
                draft.exclusions.cidrs.sorted().forEach { cidr ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(cidr, modifier = Modifier.weight(1f), fontFamily = FontFamily.Monospace)
                        TextButton(onClick = {
                            draft = draft.copy(exclusions = draft.exclusions.copy(cidrs = draft.exclusions.cidrs - cidr)); saved = false
                        }) { Text(stringResource(R.string.action_remove)) }
                    }
                }
            }
        }

        }
        if (section == 3) {
        item {
            SectionCard(title = stringResource(R.string.traffic_dns_title)) {
                DnsPolicyMode.entries.forEach { mode ->
                    RoutingChoice(
                        label = stringResource(mode.label()),
                        selected = draft.dns.mode == mode,
                        onClick = { draft = draft.copy(dns = draft.dns.copy(mode = mode)); saved = false },
                    )
                }
                if (draft.dns.mode == DnsPolicyMode.NETWORK ||
                    (draft.dns.mode == DnsPolicyMode.CUSTOM && draft.dns.customTransport == CustomDnsTransport.VPN)
                ) {
                    profiles.forEach { profile ->
                        RoutingChoice(
                            label = profile.name.ifBlank { profile.networkId },
                            selected = draft.dns.networkId == profile.networkId,
                            onClick = { draft = draft.copy(dns = draft.dns.copy(networkId = profile.networkId)); saved = false },
                        )
                    }
                }
                if (draft.dns.mode == DnsPolicyMode.CUSTOM) {
                    // Transport is chosen before the server list because it decides whether those
                    // servers are installed as VPN resolvers or merely routed outside the tunnel.
                    CustomDnsTransport.entries.forEach { transport ->
                        RoutingChoice(
                            label = stringResource(transport.label()),
                            selected = draft.dns.customTransport == transport,
                            onClick = { draft = draft.copy(dns = draft.dns.copy(customTransport = transport)); saved = false },
                        )
                    }
                    OutlinedTextField(
                        value = dnsServersInput,
                        onValueChange = { value ->
                            dnsServersInput = value
                            draft = draft.copy(dns = draft.dns.copy(
                                customServers = value.split(',').map(String::trim).filter(String::isNotBlank),
                            ))
                            saved = false
                        },
                        label = { Text(stringResource(R.string.traffic_dns_servers)) },
                        placeholder = { Text("10.0.0.53, 2001:db8::53") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        supportingText = if (draft.dns.customTransport == CustomDnsTransport.SYSTEM_NETWORK) {
                            { Text(stringResource(R.string.traffic_dns_system_transport_hint)) }
                        } else {
                            null
                        },
                    )
                    OutlinedTextField(
                        value = dnsDomainInput,
                        onValueChange = { dnsDomainInput = it; draft = draft.copy(dns = draft.dns.copy(customDomain = it)); saved = false },
                        label = { Text(stringResource(R.string.traffic_dns_search_domain)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        item {
            SectionCard(title = stringResource(R.string.traffic_mtu_title)) {
                OutlinedTextField(
                    value = mtuInput,
                    onValueChange = { value ->
                        mtuInput = value.filter(Char::isDigit)
                        val number = mtuInput.toIntOrNull()
                        val valid = mtuInput.isBlank() || number?.let { it in 576..9000 } == true
                        mtuInputError = !valid
                        if (valid) {
                            draft = draft.copy(mtuUpperBound = number)
                            saved = false
                        }
                    },
                    label = { Text(stringResource(R.string.traffic_mtu_cap)) },
                    placeholder = { Text(stringResource(R.string.traffic_mtu_automatic)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    isError = mtuInputError,
                    supportingText = if (mtuInputError) {
                        { Text(invalidMtuMessage, color = MaterialTheme.colorScheme.error) }
                    } else {
                        null
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    stringResource(R.string.traffic_mtu_summary),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        }
        }
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(
                modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
            when {
                // Saved and applied are distinct: the persisted draft reaches the live
                // session only after the service acknowledges the sync.
                applyFailed -> Text(
                    stringResource(R.string.traffic_apply_failed),
                    color = MaterialTheme.colorScheme.error,
                )
                applying -> Text(
                    stringResource(R.string.traffic_applying),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                saved -> Text(stringResource(R.string.traffic_saved), color = MaterialTheme.colorScheme.primary)
            }
            Button(
                onClick = { saved = onSave(draft) },
                enabled = !mtuInputError && !applying,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.action_save))
            }
            }
        }
    }
    if (showingApplications) {
        ModalBottomSheet(onDismissRequest = { showingApplications = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        ApplicationSelectionScreen(
            config = draft.application,
            applications = installedApplications,
            onReload = onReloadApplications,
            onSave = { application ->
                draft = draft.copy(application = application)
                saved = false
                showingApplications = false
                true
            },
        )
        }
    }

}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ApplicationSelectionScreen(
    config: ApplicationRoutingConfig,
    applications: InstalledApplicationList,
    onReload: () -> Unit,
    onSave: (ApplicationRoutingConfig) -> Boolean,
) {
    var selected by rememberSaveable(config, stateSaver = selectedPackagesSaver) {
        mutableStateOf(config.packages)
    }
    var query by rememberSaveable { mutableStateOf("") }
    var selectedOnly by rememberSaveable { mutableStateOf(false) }
    var systemFilter by rememberSaveable { mutableStateOf("ALL") }
    var saved by rememberSaveable { mutableStateOf(false) }
    val filtered = remember(applications.applications, query, selectedOnly, systemFilter, selected) {
        applications.applications.asSequence()
            .filter { systemFilter == "ALL" || (systemFilter == "SYSTEM") == it.isSystem }
            .filter { !selectedOnly || it.packageName in selected }
            .filter { query.isBlank() || it.label.contains(query, ignoreCase = true) || it.packageName.contains(query, ignoreCase = true) }
            .toList()
    }
    val unavailable = if (applications.loading || applications.queryFailed) emptySet() else {
        selected - applications.applications.mapTo(hashSetOf(), InstalledApplication::packageName)
    }

    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
    LazyColumn(
        modifier = Modifier.weight(1f).fillMaxWidth(),
        contentPadding = SettingsEditorPadding,
        verticalArrangement = Arrangement.spacedBy(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        item {
            SectionCard(title = stringResource(R.string.traffic_app_list_title)) {
                Text(
                    stringResource(R.string.traffic_app_list_summary),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(stringResource(R.string.action_search)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("ALL", "USER", "SYSTEM").forEach { filter ->
                        FilterChip(
                            selected = systemFilter == filter,
                            onClick = { systemFilter = filter },
                            label = {
                                Text(stringResource(when (filter) {
                                    "USER" -> R.string.traffic_apps_user
                                    "SYSTEM" -> R.string.traffic_apps_system
                                    else -> R.string.traffic_apps_all
                                }))
                            },
                        )
                    }
                }
                FilterChip(
                    selected = selectedOnly,
                    onClick = { selectedOnly = !selectedOnly },
                    label = { Text(stringResource(R.string.traffic_apps_selected_only)) },
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { selected = selected + filtered.map(InstalledApplication::packageName); saved = false }) {
                        Text(stringResource(R.string.traffic_apps_select_visible))
                    }
                    TextButton(onClick = { selected = selected - filtered.map(InstalledApplication::packageName).toSet(); saved = false }) {
                        Text(stringResource(R.string.traffic_apps_clear_visible))
                    }
                    TextButton(onClick = onReload) { Text(stringResource(R.string.action_reload)) }
                }
                if (applications.loading) Text(stringResource(R.string.traffic_apps_loading))
                if (applications.queryFailed) Text(
                    stringResource(R.string.traffic_apps_query_failed),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        items(unavailable.sorted(), key = { "unavailable:$it" }) { packageName ->
            SectionCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = true, onCheckedChange = {
                        selected = selected - packageName
                        saved = false
                    })
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.traffic_app_unavailable), style = MaterialTheme.typography.bodyMedium)
                        Text(packageName, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
        items(filtered, key = InstalledApplication::packageName) { application ->
            ApplicationSelectionRow(
                application = application,
                selected = application.packageName in selected,
                onSelection = { checked ->
                    selected = if (checked) selected + application.packageName else selected - application.packageName
                    saved = false
                },
            )
        }
        item { Spacer(Modifier.height(8.dp)) }
    }
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(
                Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(stringResource(R.string.traffic_app_selected_count, selected.size), style = MaterialTheme.typography.labelMedium)
                Button(onClick = { saved = onSave(config.copy(packages = selected)) }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.action_save))
                }
            }
        }
    }

}

@Composable
private fun ApplicationSelectionRow(
    application: InstalledApplication,
    selected: Boolean,
    onSelection: (Boolean) -> Unit,
) {

    SectionCard {
        Row(
            modifier = Modifier.fillMaxWidth().clickable { onSelection(!selected) },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Checkbox(checked = selected, onCheckedChange = onSelection)
            ApplicationIcon(packageName = application.packageName)
            Column(Modifier.weight(1f)) {
                Text(application.label.ifBlank { application.packageName }, style = MaterialTheme.typography.bodyLarge)
                Text(application.packageName, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                Text(
                    stringResource(if (application.isSystem) R.string.traffic_apps_system else R.string.traffic_apps_user),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ApplicationIcon(packageName: String) {
    val context = LocalContext.current
    var bitmap by remember(packageName) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(context, packageName) {
        bitmap = withContext(Dispatchers.IO) {
            runCatching {
                context.packageManager.getApplicationIcon(packageName)
                    .toBitmap(width = 64, height = 64)
                    .asImageBitmap()
            }.getOrNull()
        }
    }
    bitmap?.let { loaded ->
        Image(bitmap = loaded, contentDescription = null, modifier = Modifier.size(40.dp))
    } ?: Spacer(Modifier.size(40.dp))
}

@Composable
private fun ManagedRouteDecisionRow(
    cidr: String,
    decision: ManagedRouteDecision?,
    inheritedUse: Boolean,
    onDecision: (ManagedRouteDecision?) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(cidr, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            RouteDecision.entries.forEach { entry ->
                FilterChip(
                    selected = when (entry) {
                        RouteDecision.DEFAULT -> decision == null
                        RouteDecision.USE -> decision == ManagedRouteDecision.USE
                        RouteDecision.IGNORE -> decision == ManagedRouteDecision.IGNORE
                    },
                    onClick = {
                        onDecision(when (entry) {
                            RouteDecision.DEFAULT -> null
                            RouteDecision.USE -> ManagedRouteDecision.USE
                            RouteDecision.IGNORE -> ManagedRouteDecision.IGNORE
                        })
                    },
                    label = {
                        Text(stringResource(when (entry) {
                            RouteDecision.DEFAULT -> R.string.traffic_route_default
                            RouteDecision.USE -> R.string.traffic_route_use
                            RouteDecision.IGNORE -> R.string.traffic_route_ignore
                        }))
                    },
                )
            }
            Text(
                stringResource(if ((decision == ManagedRouteDecision.USE) || (decision == null && inheritedUse)) {
                    R.string.traffic_route_effective_use
                } else R.string.traffic_route_effective_ignore),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DefaultRoutePicker(
    label: String,
    options: List<Pair<String, String>>,
    selected: String?,
    decided: Boolean,
    onSelect: (String?) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        RoutingChoice(
            label = stringResource(R.string.traffic_default_no_network),
            selected = decided && selected == null,
            onClick = { onSelect(null) },
        )
        options.distinctBy { it.first }.forEach { (id, name) ->
            RoutingChoice(label = name, selected = selected == id, onClick = { onSelect(id) })
        }
        if (!decided) Text(
            stringResource(R.string.traffic_default_unresolved),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun PolicySwitch(title: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange).heightIn(min = 64.dp).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun RoutingChoice(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().selectable(selected = selected, role = Role.RadioButton, onClick = onClick).heightIn(min = 56.dp).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

private fun TrafficRoutingConfig.withNetworkPolicy(networkId: String, policy: NetworkTrafficPolicy): TrafficRoutingConfig =
    copy(networkPolicies = networkPolicies + (networkId to policy))

private enum class RouteDecision { DEFAULT, USE, IGNORE }

private fun ApplicationRoutingMode.label(): Int = when (this) {
    ApplicationRoutingMode.ALL -> R.string.traffic_app_mode_all
    ApplicationRoutingMode.ALLOWLIST -> R.string.traffic_app_mode_allowlist
    ApplicationRoutingMode.DENYLIST -> R.string.traffic_app_mode_denylist
}

private fun DnsPolicyMode.label(): Int = when (this) {
    DnsPolicyMode.AUTOMATIC -> R.string.traffic_dns_automatic
    DnsPolicyMode.NETWORK -> R.string.traffic_dns_network
    DnsPolicyMode.DISABLED -> R.string.traffic_dns_disabled
    DnsPolicyMode.CUSTOM -> R.string.traffic_dns_custom
}

private fun CustomDnsTransport.label(): Int = when (this) {
    CustomDnsTransport.VPN -> R.string.traffic_dns_vpn_transport
    CustomDnsTransport.SYSTEM_NETWORK -> R.string.traffic_dns_system_transport
}
