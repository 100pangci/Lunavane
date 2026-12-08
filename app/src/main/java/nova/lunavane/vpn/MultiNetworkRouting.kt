package nova.lunavane.vpn

/**
 * Immutable, pure-Kotlin routing model for multiple simultaneously authorized ZeroTier networks.
 *
 * Network configurations are expected to come from the Core. Configurations whose status is not
 * authorized (`status == 1`) are ignored defensively. Addresses, prefixes, and next hops are parsed
 * locally; no controller-provided value is ever resolved through DNS or the platform resolver.
 */
internal object MultiNetworkRouting {
    fun build(
        configs: List<NetworkConfig>,
        rules: Map<String, String> = emptyMap(),
        traffic: TrafficRoutingConfig = TrafficRoutingConfig(),
        physicalLanPrefixes: List<IpPrefix> = emptyList(),
        supportsRouteExclusion: Boolean = true,
        applicationRouting: ApplicationRoutingResolution? = null,
    ): MultiNetworkRoutingPlan {
        val advanced = prepareAdvancedConfigs(configs, traffic)
        val routeRules = rules.toMutableMap()
        if (traffic.defaultRoutes.ipv4DecisionMade) {
            routeRules["route:ipv4:0.0.0.0/0"] = traffic.defaultRoutes.ipv4NetworkId.orEmpty()
        }
        if (traffic.defaultRoutes.ipv6DecisionMade) {
            routeRules["route:ipv6:::/0"] = traffic.defaultRoutes.ipv6NetworkId.orEmpty()
        }
        when (traffic.dns.mode) {
            DnsPolicyMode.AUTOMATIC -> Unit
            DnsPolicyMode.NETWORK -> routeRules[MultiNetworkRouteRules.DNS_KEY] =
                normalizeTrafficNetworkId(traffic.dns.networkId.orEmpty()).value.orEmpty()
            DnsPolicyMode.DISABLED -> routeRules[MultiNetworkRouteRules.DNS_KEY] = ""
            DnsPolicyMode.CUSTOM -> routeRules[MultiNetworkRouteRules.DNS_KEY] =
                if (traffic.dns.customTransport == CustomDnsTransport.VPN) {
                    normalizeTrafficNetworkId(traffic.dns.networkId.orEmpty()).value.orEmpty()
                } else {
                    ""
                }
        }
        val normalizedRules = MultiNetworkRouteRules.normalize(routeRules)
        val conflicts = advanced.conflicts.toMutableList()
        listOf(
            Triple(traffic.defaultRoutes.ipv4DecisionMade, traffic.defaultRoutes.ipv4NetworkId, "0.0.0.0/0"),
            Triple(traffic.defaultRoutes.ipv6DecisionMade, traffic.defaultRoutes.ipv6NetworkId, "::/0"),
        ).forEach { (decisionMade, rawSelected, target) ->
            val selected = normalizeTrafficNetworkId(rawSelected.orEmpty()).value
            if (decisionMade && selected != null && advanced.configs.none { config ->
                    config.status == 1 && networkIdHex(config.networkId) == selected &&
                        config.routes.any { IpPrefix.parse(it.address, it.prefix)?.toString() == target }
                }
            ) {
                conflicts += conflict(
                    key = "policy:default:$target",
                    kind = RoutingConflictKind.DEFAULT_ROUTE_SELECTION_UNAVAILABLE,
                    prefixLabel = "$target: selected network has no usable default route",
                    networkIds = listOf(selected),
                    description = RoutingConflictDescription.DEFAULT_ROUTE_UNAVAILABLE,
                    descriptionArguments = listOf(target),
                )
            }
        }
        if (traffic.dns.mode == DnsPolicyMode.NETWORK) {
            val selected = normalizeTrafficNetworkId(traffic.dns.networkId.orEmpty()).value
            if (selected == null || advanced.configs.none {
                    it.status == 1 && networkIdHex(it.networkId) == selected && it.dnsServers.isNotEmpty()
                }
            ) {
                conflicts += conflict(
                    key = "policy:dns:network",
                    kind = RoutingConflictKind.CUSTOM_DNS_UNREACHABLE,
                    prefixLabel = "Selected network has no available managed DNS profile",
                    networkIds = listOfNotNull(selected),
                    description = RoutingConflictDescription.MANAGED_DNS_UNAVAILABLE,
                )
            }
        }
        val uniqueConfigs = LinkedHashMap<Long, NetworkConfig>()
        for (config in advanced.configs) {
            if (config.status == 1) uniqueConfigs[config.networkId] = config
        }
        val prepared = uniqueConfigs.values
            .map { prepareNetwork(it, conflicts) }
            .sortedBy(PreparedNetwork::networkId)

        val addressResolution = resolveAddresses(prepared, normalizedRules, conflicts)
        val appliedByNetwork = addressResolution.appliedByNetwork

        val effectiveRoutes = buildEffectiveRouteClaims(prepared, appliedByNetwork)
        val onLinkPrefixes = buildOnLinkPrefixes(prepared, appliedByNetwork, effectiveRoutes)
        val evaluated = evaluateRouteClaims(effectiveRoutes, onLinkPrefixes, appliedByNetwork)
        val summaries = groupRouteClaims(evaluated)
        val prefixConflictKeys = mutableMapOf<IpPrefix, String>()

        for ((prefix, byNetwork) in summaries) {
            val ruleKey = prefixRuleKey(prefix)
            for (summary in byNetwork.values) {
                val gateway = summary.gatewayKey
                when {
                    gateway == null -> {
                        conflicts += conflict(
                            key = ruleKey,
                            kind = RoutingConflictKind.AMBIGUOUS_NEXT_HOP,
                            prefixLabel = prefix.toString(),
                            networkIds = listOf(summary.networkId),
                        )
                        prefixConflictKeys[prefix] = ruleKey
                    }

                    !gateway.valid -> {
                        conflicts += conflict(
                            key = ruleKey,
                            kind = RoutingConflictKind.INVALID_GATEWAY,
                            prefixLabel = prefix.toString(),
                            networkIds = listOf(summary.networkId),
                        )
                        prefixConflictKeys[prefix] = ruleKey
                    }

                    !summary.hasSameFamilyAddress -> {
                        conflicts += conflict(
                            key = ruleKey,
                            kind = RoutingConflictKind.INVALID_ROUTE,
                            prefixLabel = prefix.toString(),
                            networkIds = listOf(summary.networkId),
                        )
                        prefixConflictKeys[prefix] = ruleKey
                    }

                    gateway.address != null && !summary.gatewayResolved -> {
                        conflicts += conflict(
                            key = ruleKey,
                            kind = RoutingConflictKind.GATEWAY_UNRESOLVABLE,
                            prefixLabel = prefix.toString(),
                            networkIds = listOf(summary.networkId),
                        )
                        prefixConflictKeys[prefix] = ruleKey
                    }
                }
            }
        }

        val prefixResolution = resolvePrefixes(
            summaries = summaries,
            rules = normalizedRules,
            conflicts = conflicts,
            conflictKeys = prefixConflictKeys,
        )

        val appliedPrefixOwners = prefixResolution.appliedNetworkByPrefix
        for (specific in appliedPrefixOwners.keys) {
            for (broad in appliedPrefixOwners.keys) {
                if (specific == broad ||
                    specific.version != broad.version ||
                    specific.prefixLength <= broad.prefixLength ||
                    !broad.contains(specific.address)
                ) {
                    continue
                }
                val specificOwner = appliedPrefixOwners.getValue(specific)
                val broadOwner = appliedPrefixOwners.getValue(broad)
                if (specificOwner == broadOwner) continue
                conflicts += RoutingConflict(
                    key = MultiNetworkRouteRules.routeKey(specific),
                    kind = RoutingConflictKind.ROUTE_OVERLAP,
                    prefixLabel = "$specific overlaps $broad",
                    networkIds = listOf(specificOwner, broadOwner).distinct().sorted(),
                    resolvable = true,
                    applied = true,
                )
            }
        }

        val lookup = buildLookup(prefixResolution.states, appliedByNetwork)

        val allAppliedAddresses = appliedByNetwork.values.flatten().distinct()
        val allAppliedRoutes = appliedPrefixOwners.keys
        val hasIpv6 = allAppliedAddresses.any { it.address.version == 6 } ||
            allAppliedRoutes.any { it.version == 6 }
        val controllerMinimumMtu = prepared.asSequence()
            .filter { appliedByNetwork[it.networkId].orEmpty().isNotEmpty() }
            .minOfOrNull(PreparedNetwork::mtu) ?: DEFAULT_MTU
        val mtuLimit = normalizeMtuUpperBound(traffic.mtuUpperBound)
        if (!mtuLimit.isValid) {
            conflicts += conflict(
                key = "policy:mtu",
                kind = RoutingConflictKind.INVALID_LOCAL_POLICY,
                prefixLabel = mtuLimit.error.orEmpty(),
                networkIds = emptyList(),
                description = RoutingConflictDescription.INVALID_MTU_LIMIT,
            )
        }
        val minimumMtu = minOf(controllerMinimumMtu, mtuLimit.value ?: controllerMinimumMtu)
        // Never raise the MTU a controller actually advertised. A user cap can only reduce the
        // merged value; if that crosses the IPv6 floor, suppress IPv6 instead of raising the TUN.
        val ipv6Suppressed = hasIpv6 && minimumMtu < IPV6_MIN_MTU

        // Policy exclusions are known before DNS selection: they depend only on the user's
        // explicit CIDRs and the current physical LAN, never on the selected resolver. Resolve
        // them first so a managed DNS profile whose servers the final route set bypasses is not
        // counted as a usable candidate during disambiguation.
        val policyExclusions = resolvePolicyExclusions(
            configured = traffic.exclusions,
            physicalLanPrefixes = physicalLanPrefixes,
            conflicts = conflicts,
        )
        val managedDns = resolveDns(
            prepared = prepared,
            appliedByNetwork = appliedByNetwork,
            lookup = lookup,
            rules = normalizedRules,
            conflicts = conflicts,
            ipv6Suppressed = ipv6Suppressed,
            policyExclusions = policyExclusions,
        )
        val dns = if (traffic.dns.mode == DnsPolicyMode.CUSTOM &&
            traffic.dns.customTransport == CustomDnsTransport.SYSTEM_NETWORK
        ) {
            val custom = parseCustomDns(traffic.dns, conflicts)
            DnsSelection(
                networkId = null,
                servers = custom,
                domain = normalizeDnsDomain(traffic.dns.customDomain, conflicts),
                candidates = emptyList(),
                disabled = custom.isEmpty(),
                mode = DnsPolicyMode.CUSTOM,
                transport = CustomDnsTransport.SYSTEM_NETWORK,
            )
        } else {
            managedDns.copy(
                mode = traffic.dns.mode,
                disabled = traffic.dns.mode == DnsPolicyMode.DISABLED || managedDns.disabled,
                transport = if (traffic.dns.mode == DnsPolicyMode.CUSTOM) {
                    CustomDnsTransport.VPN
                } else {
                    null
                },
            )
        }

        val tunAddresses = allAppliedAddresses
            .filter { !ipv6Suppressed || it.address.version == 4 }
            .sortedWith(
                compareBy<IpAddressAssignment>(
                    { it.address.version },
                    { it.address.toString() },
                    { it.prefixLength },
                ),
            )
        val tunRoutes = allAppliedRoutes
            .filter { !ipv6Suppressed || it.version == 4 }
            .sortedWith(
                compareBy<IpPrefix>(
                    { it.version },
                    { it.prefixLength },
                    { it.address.toString() },
                ),
            )
        val exclusions = resolveExclusions(
            configured = traffic.exclusions,
            physicalLanPrefixes = physicalLanPrefixes,
            dns = dns,
            conflicts = conflicts,
            preResolved = policyExclusions,
        )
        // Reachability was decided against the VPN route table only. A VPN-transported DNS server
        // that the final exclusion set also bypasses can never be answered through the tunnel, so it
        // must not be presented as an installed resolver. SYSTEM_NETWORK servers are deliberately
        // excluded and never traverse the tunnel; dropping them would discard the user's choice.
        val effectiveDns = applyDnsExclusions(dns, exclusions, conflicts)
        val relevantExclusions = exclusions.filter { excluded ->
            tunRoutes.any { route -> route.overlaps(excluded) }
        }.distinct()
        // Android selects between VPN routes and exclusions by longest-prefix match regardless of
        // which list a prefix came from. A user exclusion that is broader than a VPN route (for
        // example an excluded /16 containing an included /24) therefore loses to the more specific
        // VPN route: the packet still enters the TUN and is then dropped by the exclusion check,
        // which black-holes it. Clip every exclusion to the VPN routes it actually covers so both
        // the system exclusion path and the packet dispatcher describe the same effective coverage.
        val systemExclusions = if (supportsRouteExclusion) {
            relevantExclusions.flatMap { excluded ->
                tunRoutes.mapNotNull { route -> clippedExclusion(excluded, route) }
            }.distinct()
        } else {
            emptyList()
        }
        var routeExpansionDescription: RoutingConflictDescription? = null
        // Each installation path is counted against the exact prefixes it hands to Android:
        // API 33+ installs the VPN routes plus the clipped system exclusions, while older versions
        // install only the expanded CIDR difference.
        var routeExpansionError: String? = when {
            supportsRouteExclusion && tunRoutes.size + systemExclusions.size > MAX_TUN_ROUTE_PREFIXES -> {
                routeExpansionDescription = RoutingConflictDescription.ROUTE_EXPANSION_TOTAL_LIMIT
                "VPN routes and exclusions exceed the Android route limit"
            }
            else -> null
        }
        val installedRoutes = if (routeExpansionError != null) {
            emptyList()
        } else if (supportsRouteExclusion) {
            tunRoutes
        } else {
            buildList {
                for (route in tunRoutes) {
                    when (
                        val difference = cidrDifference(
                            source = route,
                            exclusions = relevantExclusions,
                            maximumPrefixes = (MAX_TUN_ROUTE_PREFIXES - size).coerceAtLeast(0),
                        )
                    ) {
                        is CidrDifferenceResult.Success -> addAll(difference.prefixes)
                        CidrDifferenceResult.LimitExceeded -> {
                            routeExpansionError = "Route exclusions exceed the Android route limit"
                            routeExpansionDescription = RoutingConflictDescription.ROUTE_EXPANSION_DIFFERENCE_LIMIT
                            clear()
                            break
                        }
                    }
                }
            }.distinct()
        }
        val tun = TunSpecification(
            addresses = tunAddresses,
            routes = tunRoutes,
            dnsServers = effectiveDns.servers,
            dnsDomain = effectiveDns.domain,
            mtu = minimumMtu,
            mtuClampedForIpv6 = false,
            ipv6Suppressed = ipv6Suppressed,
            applicationRouting = applicationRouting,
            installedRoutes = installedRoutes,
            excludeRoutes = systemExclusions,
            excludedPrefixes = exclusions,
            routeExpansionError = routeExpansionError,
            mtuUpperBound = mtuLimit.value,
            dnsMode = effectiveDns.mode,
            dnsTransport = effectiveDns.transport,
        )
        if (routeExpansionError != null) {
            conflicts += conflict(
                key = "policy:route-exclusions",
                kind = RoutingConflictKind.EXCLUSION_EXPANSION_LIMIT,
                prefixLabel = routeExpansionError.orEmpty(),
                networkIds = emptyList(),
                description = routeExpansionDescription,
            )
        }

        val networks = prepared.map { network ->
            val routes = mutableListOf<NetworkRoute>()
            val seenRoutes = mutableSetOf<RouteOutputKey>()
            for (evaluatedClaim in evaluated.getValue(network.networkId)) {
                val claim = evaluatedClaim.claim
                // Malformed next hops stay as conflicts; they cannot be installed as TUN routes.
                if (!claim.gatewayValid) continue
                val applied = appliedPrefixOwners[claim.prefix] == network.networkId
                val ruleKey = MultiNetworkRouteRules.routeKey(claim.prefix)
                val conflictKey = prefixConflictKeys[claim.prefix]
                    ?: ruleKey.takeIf { normalizedRules.containsKey(it) }
                if (!seenRoutes.add(RouteOutputKey(claim.prefix, claim.gateway, claim.derived, claim.source, claim.customId))) {
                    continue
                }
                routes += NetworkRoute(
                    prefix = claim.prefix,
                    gateway = claim.gateway,
                    applied = applied && (!ipv6Suppressed || claim.prefix.version == 4),
                    derived = claim.derived,
                    conflictKey = conflictKey,
                    source = claim.source,
                    note = claim.note,
                    suppressedReason = if (applied && ipv6Suppressed && claim.prefix.version == 6) {
                        "IPv6 suppressed by the effective TUN MTU"
                    } else {
                        null
                    },
                )
            }
            NetworkRouting(
                networkId = network.networkId,
                networkIdLong = network.networkIdLong,
                name = network.name,
                mtu = network.mtu,
                addresses = addressResolution.addressOutputs.getValue(network.networkId).map { address ->
                    if (ipv6Suppressed && address.applied && address.address.version == 6) {
                        address.copy(applied = false, suppressedReason = "IPv6 suppressed by the effective TUN MTU")
                    } else {
                        address
                    }
                },
                routes = routes,
                multicast = network.multicast,
                dnsServers = network.dnsServers,
                dnsDomain = network.dnsDomain,
            )
        }

        val stableConflicts = conflicts.distinct().sortedWith(
            compareBy<RoutingConflict>(
                { it.key },
                { it.kind.ordinal },
                { it.prefixLabel },
                { it.networkIds.joinToString(",") },
            ),
        )

        return MultiNetworkRoutingPlan.create(
            networks = networks,
            conflicts = stableConflicts,
            tun = tun,
            dns = effectiveDns,
            rules = normalizedRules,
            lookup = lookup,
            excludedPrefixes = exclusions,
        )
    }

    private data class AdvancedInput(
        val configs: List<NetworkConfig>,
        val conflicts: List<RoutingConflict>,
    )

    private fun prepareAdvancedConfigs(
        configs: List<NetworkConfig>,
        traffic: TrafficRoutingConfig,
    ): AdvancedInput {
        val conflicts = mutableListOf<RoutingConflict>()
        val activeConfigs = configs.filter { it.status == 1 }
            .associateBy { networkIdHex(it.networkId) }
        val policies = traffic.networkPolicies.mapNotNull { (rawId, policy) ->
            normalizeTrafficNetworkId(rawId).value?.let { it to policy }
        }.toMap()
        val duplicateRouteKeys = traffic.customRoutes.mapNotNull(CustomRoute::duplicateKey)
            .groupingBy { it }
            .eachCount()
            .filterValues { it > 1 }
            .keys
        val duplicateIds = traffic.customRoutes.asSequence()
            .map(CustomRoute::id)
            .filter(String::isNotBlank)
            .groupingBy { it }
            .eachCount()
            .filterValues { it > 1 }
            .keys
        val customByNetwork = mutableMapOf<String, MutableList<RouteConfig>>()

        for (route in traffic.customRoutes) {
            if (!route.enabled) continue
            val networkId = normalizeTrafficNetworkId(route.networkId).value
            val prefixText = normalizeCidr(route.destination).value
            val prefix = prefixText?.let { IpPrefix.parse(it) }
            val duplicateKey = route.duplicateKey()
            val conflictKey = "custom:${route.id.ifBlank { prefixText.orEmpty() }}"
            if (route.id.isBlank() || route.id in duplicateIds || duplicateKey in duplicateRouteKeys) {
                conflicts += conflict(
                    key = conflictKey,
                    kind = RoutingConflictKind.CUSTOM_ROUTE_DUPLICATE,
                    prefixLabel = prefixText ?: route.destination,
                    networkIds = listOfNotNull(networkId),
                )
                continue
            }
            if (networkId == null || prefix == null || prefix.isDefault) {
                conflicts += conflict(
                    key = conflictKey,
                    kind = RoutingConflictKind.CUSTOM_ROUTE_INVALID,
                    prefixLabel = route.destination,
                    networkIds = listOfNotNull(networkId),
                )
                continue
            }
            val config = activeConfigs[networkId]
            if (config == null) {
                conflicts += conflict(
                    key = conflictKey,
                    kind = RoutingConflictKind.CUSTOM_ROUTE_INVALID,
                    prefixLabel = "$prefix: selected network is not currently authorized",
                    networkIds = listOf(networkId),
                    description = RoutingConflictDescription.CUSTOM_ROUTE_NETWORK_UNAUTHORIZED,
                    descriptionArguments = listOf(prefix.toString()),
                )
                continue
            }
            val policy = policies[networkId] ?: NetworkTrafficPolicy()
            val onLinkPrefixes = buildList {
                if (policy.acceptManagedAddresses) {
                    config.addresses.forEach { address ->
                        IpPrefix.parse(address.address, address.prefix)?.let(::add)
                    }
                }
                config.routes.filter { routeConfig ->
                    val routePrefix = IpPrefix.parse(routeConfig.address, routeConfig.prefix)
                    routeConfig.gateway.isNullOrBlank() && routePrefix != null &&
                        !routePrefix.isDefault && routeAcceptedByPolicy(policy, routePrefix)
                }.forEach { routeConfig ->
                    IpPrefix.parse(routeConfig.address, routeConfig.prefix)?.let(::add)
                }
            }
            val hasFamilyAddress = policy.acceptManagedAddresses && config.addresses.any { address ->
                IpAddress.parse(address.address)?.version == prefix.version
            }
            val gatewayText = route.nextHop?.takeIf(String::isNotBlank)
            val gateway = gatewayText?.let { normalizeIpAddress(it).value?.let(IpAddress::parse) }
            val reachable = when {
                !hasFamilyAddress -> false
                gatewayText != null -> gateway != null && gateway.version == prefix.version &&
                    onLinkPrefixes.any { it.contains(gateway) }
                else -> onLinkPrefixes.any { onLink ->
                    onLink.version == prefix.version && onLink.contains(prefix.address) &&
                        prefix.prefixLength >= onLink.prefixLength
                }
            }
            if (!reachable) {
                conflicts += conflict(
                    key = conflictKey,
                    kind = if (gatewayText != null) RoutingConflictKind.CUSTOM_ROUTE_UNREACHABLE_NEXT_HOP
                    else RoutingConflictKind.CUSTOM_ROUTE_INVALID,
                    prefixLabel = when {
                        !hasFamilyAddress -> "$prefix: network has no accepted address in this family"
                        gatewayText != null -> "$prefix via ${gatewayText}: next hop is not on-link"
                        else -> "$prefix: destination is not on-link and has no next hop"
                    },
                    networkIds = listOf(networkId),
                    description = when {
                        !hasFamilyAddress -> RoutingConflictDescription.CUSTOM_ROUTE_NO_FAMILY_ADDRESS
                        gatewayText != null -> RoutingConflictDescription.CUSTOM_ROUTE_NEXT_HOP_UNREACHABLE
                        else -> RoutingConflictDescription.CUSTOM_ROUTE_DESTINATION_UNREACHABLE
                    },
                    descriptionArguments = when {
                        !hasFamilyAddress -> listOf(prefix.toString())
                        gatewayText != null -> listOf(prefix.toString(), gatewayText)
                        else -> listOf(prefix.toString())
                    },
                )
                continue
            }
            customByNetwork.getOrPut(networkId) { mutableListOf() } += RouteConfig(
                address = prefix.address.toString(),
                prefix = prefix.prefixLength,
                gateway = gateway?.toString(),
                source = RouteSource.CLIENT_CUSTOM,
                customId = route.id,
                note = route.note.take(MAX_CUSTOM_ROUTE_NOTE_LENGTH),
            )
        }

        val prepared = configs.map { config ->
            val networkId = networkIdHex(config.networkId)
            val policy = policies[networkId] ?: NetworkTrafficPolicy()
            val addresses = if (policy.acceptManagedAddresses) {
                config.addresses
            } else {
                config.addresses.forEach { address ->
                    conflicts += conflict(
                        key = "policy:address:$networkId:${address.address}/${address.prefix}",
                        kind = RoutingConflictKind.LOCAL_POLICY_SUPPRESSED,
                        prefixLabel = "${address.address}/${address.prefix}: ignored by client policy",
                        networkIds = listOf(networkId),
                        description = RoutingConflictDescription.CLIENT_POLICY_ADDRESS_SUPPRESSED,
                        descriptionArguments = listOf("${address.address}/${address.prefix}"),
                    )
                }
                emptyList()
            }
            val acceptedRoutes = config.routes.filter { route ->
                val prefix = IpPrefix.parse(route.address, route.prefix)
                if (prefix == null) return@filter true
                val accepted = routeAcceptedByPolicy(policy, prefix)
                if (!accepted) {
                    conflicts += conflict(
                        key = "policy:route:$networkId:$prefix",
                        kind = RoutingConflictKind.LOCAL_POLICY_SUPPRESSED,
                        prefixLabel = "$prefix: ignored by client policy",
                        networkIds = listOf(networkId),
                        description = RoutingConflictDescription.CLIENT_POLICY_ROUTE_SUPPRESSED,
                        descriptionArguments = listOf(prefix.toString()),
                    )
                }
                accepted
            }
            val dnsModeUsesManaged = traffic.dns.mode == DnsPolicyMode.AUTOMATIC ||
                traffic.dns.mode == DnsPolicyMode.NETWORK
            val dnsServers = when {
                !policy.acceptManagedDns || !dnsModeUsesManaged -> {
                    if (config.dnsServers.isNotEmpty() && !policy.acceptManagedDns) {
                        conflicts += conflict(
                            key = "policy:dns:$networkId",
                            kind = RoutingConflictKind.LOCAL_POLICY_SUPPRESSED,
                            prefixLabel = "Managed DNS ignored by client policy",
                            networkIds = listOf(networkId),
                            description = RoutingConflictDescription.CLIENT_POLICY_DNS_SUPPRESSED,
                        )
                    }
                    emptyList()
                }
                else -> config.dnsServers
            }
            config.copy(
                addresses = addresses,
                routes = acceptedRoutes + customByNetwork[networkId].orEmpty(),
                dnsServers = dnsServers,
            )
        }.toMutableList()

        if (traffic.dns.mode == DnsPolicyMode.CUSTOM &&
            traffic.dns.customTransport == CustomDnsTransport.VPN
        ) {
            val networkId = normalizeTrafficNetworkId(traffic.dns.networkId.orEmpty()).value
            val servers = parseCustomDns(traffic.dns, conflicts)
            val target = prepared.indexOfFirst { networkIdHex(it.networkId) == networkId }
            if (networkId == null || target < 0 || servers.isEmpty()) {
                conflicts += conflict(
                    key = "policy:dns:custom",
                    kind = RoutingConflictKind.CUSTOM_DNS_UNREACHABLE,
                    prefixLabel = "Custom DNS requires a network, valid servers, and an authorized network configuration",
                    networkIds = listOfNotNull(networkId),
                    description = RoutingConflictDescription.CUSTOM_DNS_UNREACHABLE,
                )
            } else {
                prepared[target] = prepared[target].copy(
                    dnsServers = servers.map(IpAddress::toString),
                    dnsDomain = normalizeDnsDomain(traffic.dns.customDomain, conflicts),
                )
            }
        }
        return AdvancedInput(prepared, conflicts)
    }

    private fun routeAcceptedByPolicy(policy: NetworkTrafficPolicy, prefix: IpPrefix): Boolean {
        if (prefix.isDefault) {
            return if (prefix.version == 4) policy.acceptIpv4DefaultRoute else policy.acceptIpv6DefaultRoute
        }
        return when (policy.managedRouteDecisions[prefix.toString()]) {
            ManagedRouteDecision.USE -> true
            ManagedRouteDecision.IGNORE -> false
            null -> policy.acceptManagedRoutes
        }
    }

    private fun parseCustomDns(policy: DnsPolicy, conflicts: MutableList<RoutingConflict>): List<IpAddress> {
        if (policy.customServers.isEmpty() || policy.customServers.size > MAX_CUSTOM_DNS_SERVERS) {
            conflicts += conflict(
                key = "policy:dns:custom:count",
                kind = RoutingConflictKind.INVALID_DNS,
                prefixLabel = "Custom DNS requires between 1 and $MAX_CUSTOM_DNS_SERVERS servers",
                networkIds = emptyList(),
                description = RoutingConflictDescription.CUSTOM_DNS_SERVER_COUNT,
                descriptionArguments = listOf(MAX_CUSTOM_DNS_SERVERS.toString()),
            )
            return emptyList()
        }
        var allValid = true
        val servers = policy.customServers.mapNotNull { raw ->
            val normalized = normalizeIpAddress(raw)
            val address = normalized.value?.let(IpAddress::parse)
            if (address == null) {
                allValid = false
                conflicts += conflict(
                    key = "policy:dns:custom:$raw",
                    kind = RoutingConflictKind.INVALID_DNS,
                    prefixLabel = "$raw: invalid custom DNS address",
                    networkIds = emptyList(),
                    description = RoutingConflictDescription.CUSTOM_DNS_INVALID_ADDRESS,
                    descriptionArguments = listOf(raw),
                )
            }
            address
        }.distinct()
        return servers.takeIf { allValid && it.isNotEmpty() }.orEmpty()
    }

    private fun normalizeDnsDomain(domain: String, conflicts: MutableList<RoutingConflict>): String {
        val normalized = domain.trim().trimEnd('.').lowercase()
        if (normalized.isEmpty()) return ""
        val valid = normalized.length <= 253 && normalized.split('.').all { label ->
            label.length in 1..63 && label.firstOrNull()?.let { it.isLetterOrDigit() } == true &&
                label.lastOrNull()?.let { it.isLetterOrDigit() } == true &&
                label.all { it.isLetterOrDigit() || it == '-' }
        }
        if (valid) return normalized
        conflicts += conflict(
            key = "policy:dns:custom:domain",
            kind = RoutingConflictKind.INVALID_DNS,
            prefixLabel = "Custom DNS search domain is invalid",
            networkIds = emptyList(),
            description = RoutingConflictDescription.CUSTOM_DNS_INVALID_DOMAIN,
        )
        return ""
    }

    /**
     * Drops VPN-transported DNS servers whose addresses the final exclusion set bypasses.
     *
     * The exclusion set is applied to the TUN route table and to packet dispatch, so a resolver
     * inside an excluded prefix is unreachable through the tunnel even though its managed route
     * exists. Servers sent through the physical system network are intentionally excluded and are
     * left untouched.
     */
    private fun applyDnsExclusions(
        dns: DnsSelection,
        exclusions: List<IpPrefix>,
        conflicts: MutableList<RoutingConflict>,
    ): DnsSelection {
        if (dns.transport == CustomDnsTransport.SYSTEM_NETWORK) return dns
        if (dns.servers.isEmpty() || exclusions.isEmpty()) return dns

        val reachable = dns.servers.filterNot { server -> exclusions.any { it.contains(server) } }
        if (reachable.size == dns.servers.size) return dns

        val excludedServers = dns.servers.filter { server -> exclusions.any { it.contains(server) } }
        excludedServers.forEach { server ->
            conflicts += conflict(
                key = "dns:excluded:$server",
                kind = RoutingConflictKind.DNS_CONFLICT,
                prefixLabel = "DNS $server",
                networkIds = listOfNotNull(dns.networkId),
                description = RoutingConflictDescription.DNS_EXCLUDED_BY_LOCAL_POLICY,
                descriptionArguments = listOf(server.toString()),
            )
        }
        // A profile is installed as a single unit. Dropping only part of it would silently leave
        // Android with a resolver list the user did not choose; a partially excluded profile is
        // disabled rather than installed with fewer servers.
        return dns.copy(servers = emptyList(), disabled = true)
    }

    /**
     * Explicit route exclusions (user CIDRs plus the current physical LAN). These are known
     * before DNS selection; SYSTEM_NETWORK DNS servers are appended later by [resolveExclusions].
     */
    private fun resolvePolicyExclusions(
        configured: RouteExclusionConfig,
        physicalLanPrefixes: List<IpPrefix>,
        conflicts: MutableList<RoutingConflict>,
    ): List<IpPrefix> {
        val prefixes = mutableListOf<IpPrefix>()
        configured.cidrs.forEach { raw ->
            val normalized = normalizeCidr(raw).value
            val prefix = normalized?.let { IpPrefix.parse(it) }
            if (prefix == null) {
                conflicts += conflict(
                    key = "policy:exclude:$raw",
                    kind = RoutingConflictKind.INVALID_LOCAL_POLICY,
                    prefixLabel = "$raw: invalid exclusion CIDR",
                    networkIds = emptyList(),
                    description = RoutingConflictDescription.INVALID_EXCLUSION_CIDR,
                    descriptionArguments = listOf(raw),
                )
            } else {
                prefixes += prefix
            }
        }
        if (configured.excludePhysicalLan) {
            if (physicalLanPrefixes.isEmpty()) {
                conflicts += conflict(
                    key = "policy:exclude:physical-lan",
                    kind = RoutingConflictKind.LOCAL_POLICY_SUPPRESSED,
                    prefixLabel = "No current physical LAN prefix is available",
                    networkIds = emptyList(),
                    description = RoutingConflictDescription.PHYSICAL_LAN_UNAVAILABLE,
                )
            } else {
                prefixes += physicalLanPrefixes
            }
        }
        return prefixes.distinct()
    }

    private fun resolveExclusions(
        configured: RouteExclusionConfig,
        physicalLanPrefixes: List<IpPrefix>,
        dns: DnsSelection,
        conflicts: MutableList<RoutingConflict>,
        preResolved: List<IpPrefix>? = null,
    ): List<IpPrefix> {
        val prefixes = (preResolved ?: resolvePolicyExclusions(
            configured = configured,
            physicalLanPrefixes = physicalLanPrefixes,
            conflicts = conflicts,
        )).toMutableList()
        if (dns.mode == DnsPolicyMode.CUSTOM && dns.transport == CustomDnsTransport.SYSTEM_NETWORK) {
            prefixes += dns.servers.map { IpPrefix.of(it, it.bitLength) ?: error("Validated DNS address") }
        }
        return prefixes.distinct()
    }

    private fun prepareNetwork(
        config: NetworkConfig,
        conflicts: MutableList<RoutingConflict>,
    ): PreparedNetwork {
        val networkId = networkIdHex(config.networkId)
        val addresses = LinkedHashMap<IpAddress, IpAddressAssignment>()
        config.addresses.forEachIndexed { index, address ->
            val parsed = IpAddress.parse(address.address)
            if (parsed == null || address.prefix !in 0..parsed.bitLength) {
                conflicts += invalid(
                    kind = RoutingConflictKind.INVALID_ADDRESS,
                    key = "invalid:address:$networkId:$index",
                    label = "${address.address}/${address.prefix}",
                    networkId = networkId,
                )
                return@forEachIndexed
            }
            val assignment = IpAddressAssignment(parsed, address.prefix)
            val previous = addresses[parsed]
            // One interface cannot own two different prefix lengths for the same address. Keep the
            // most specific assignment and deduplicate exact repeats.
            if (previous == null || assignment.prefixLength > previous.prefixLength) {
                addresses[parsed] = assignment
            }
        }

        val routes = mutableListOf<RouteClaim>()
        config.routes.forEachIndexed { index, route ->
            val prefix = IpPrefix.parse(route.address, route.prefix)
            if (prefix == null) {
                conflicts += invalid(
                    kind = RoutingConflictKind.INVALID_ROUTE,
                    key = "invalid:route:$networkId:$index",
                    label = "${route.address}/${route.prefix}",
                    networkId = networkId,
                )
                return@forEachIndexed
            }
            val gatewayText = route.gateway?.trim().orEmpty()
            if (gatewayText.isEmpty()) {
                routes += RouteClaim(
                    networkId = networkId,
                    prefix = prefix,
                    gateway = null,
                    gatewayValid = true,
                    derived = false,
                    order = index,
                    source = route.source,
                    customId = route.customId,
                    note = route.note,
                )
                return@forEachIndexed
            }
            val parsedGateway = IpAddress.parse(gatewayText)
            val gatewayValid = parsedGateway != null &&
                parsedGateway.version == prefix.version &&
                !parsedGateway.isUnspecified &&
                !parsedGateway.isMulticast &&
                !parsedGateway.isBroadcast
            routes += RouteClaim(
                networkId = networkId,
                prefix = prefix,
                gateway = parsedGateway.takeIf { gatewayValid },
                gatewayValid = gatewayValid,
                derived = false,
                order = index,
                source = route.source,
                customId = route.customId,
                note = route.note,
            )
        }

        val dnsServers = mutableListOf<IpAddress>()
        config.dnsServers.forEachIndexed { index, server ->
            val parsed = IpAddress.parse(server)
            if (parsed == null) {
                conflicts += invalid(
                    kind = RoutingConflictKind.INVALID_DNS,
                    key = "invalid:dns:$networkId:$index",
                    label = server,
                    networkId = networkId,
                )
            } else if (parsed !in dnsServers) {
                dnsServers += parsed
            }
        }

        return PreparedNetwork(
            networkId = networkId,
            networkIdLong = config.networkId,
            name = config.name,
            mtu = config.mtu.takeIf { it in MIN_MTU..MAX_MTU } ?: DEFAULT_MTU,
            addresses = addresses.values.toList(),
            explicitRoutes = routes,
            dnsServers = dnsServers,
            dnsDomain = config.dnsDomain,
            multicast = config.multicast.distinct(),
        )
    }

    private fun resolveAddresses(
        prepared: List<PreparedNetwork>,
        rules: Map<String, String>,
        conflicts: MutableList<RoutingConflict>,
    ): AddressResolution {
        val appliedByNetwork = prepared.associate { network ->
            network.networkId to mutableListOf<IpAddressAssignment>()
        }
        val addressOutputs = prepared.associate { network ->
            network.networkId to mutableListOf<NetworkAddress>()
        }
        val claimsByAddress = LinkedHashMap<IpAddress, MutableList<AddressClaim>>()
        for (network in prepared) {
            for (assignment in network.addresses) {
                claimsByAddress.getOrPut(assignment.address) { mutableListOf() }
                    .add(AddressClaim(network.networkId, assignment))
            }
        }

        for ((address, claims) in claimsByAddress) {
            val networkIds = claims.map(AddressClaim::networkId).distinct().sorted()
            val duplicateAcrossNetworks = networkIds.size > 1
            val ruleKey = MultiNetworkRouteRules.addressKey(address)
            val hasRule = rules.containsKey(ruleKey)
            val ruleValue = rules[ruleKey].orEmpty()
            var selected: String? = null
            var disabled = false
            var unresolved = false

            if (hasRule) {
                when {
                    ruleValue.isEmpty() -> disabled = true
                    ruleValue in networkIds -> selected = ruleValue
                    else -> {
                        unresolved = true
                        conflicts += conflict(
                            key = ruleKey,
                            kind = RoutingConflictKind.ROUTE_RULE_UNRESOLVED,
                            prefixLabel = address.toString(),
                            networkIds = networkIds,
                        )
                    }
                }
            } else if (duplicateAcrossNetworks) {
                unresolved = true
            } else {
                selected = networkIds.single()
            }
            if (disabled) selected = null

            if (duplicateAcrossNetworks) {
                conflicts += RoutingConflict(
                    key = ruleKey,
                    kind = RoutingConflictKind.DUPLICATE_ADDRESS,
                    prefixLabel = address.toString(),
                    networkIds = networkIds,
                    resolvable = true,
                    applied = !unresolved,
                    selectedNetworkId = selected,
                )
            }

            val conflictKey = ruleKey.takeIf { duplicateAcrossNetworks || hasRule }
            for (claim in claims) {
                val applied = selected == claim.networkId
                if (applied) {
                    appliedByNetwork.getValue(claim.networkId).add(claim.assignment)
                }
                addressOutputs.getValue(claim.networkId).add(
                    NetworkAddress(
                        address = claim.assignment.address,
                        prefixLength = claim.assignment.prefixLength,
                        applied = applied,
                        conflictKey = conflictKey,
                    ),
                )
            }
        }

        return AddressResolution(
            appliedByNetwork = appliedByNetwork.mapValues { it.value.toList() },
            addressOutputs = addressOutputs.mapValues { it.value.toList() },
        )
    }

    private fun buildEffectiveRouteClaims(
        prepared: List<PreparedNetwork>,
        appliedByNetwork: Map<String, List<IpAddressAssignment>>,
    ): Map<String, List<RouteClaim>> = prepared.associate { network ->
        // Applied addresses always contribute their on-link subnet so a network that only pushes
        // remote prefixes or a default route can still reach its own subnet. An explicit route for
        // the same prefix wins and is not duplicated.
        val explicitPrefixes = network.explicitRoutes.mapTo(mutableSetOf()) { it.prefix }
        val derivedPrefixes = LinkedHashSet<IpPrefix>()
        val derived = mutableListOf<RouteClaim>()
        appliedByNetwork[network.networkId].orEmpty().forEachIndexed { index, assignment ->
            val prefix = assignment.prefix
            if (prefix in explicitPrefixes || !derivedPrefixes.add(prefix)) {
                return@forEachIndexed
            }
            derived += RouteClaim(
                networkId = network.networkId,
                prefix = prefix,
                gateway = null,
                gatewayValid = true,
                derived = true,
                order = network.explicitRoutes.size + index,
            )
        }
        network.networkId to (network.explicitRoutes + derived)
    }

    private fun buildOnLinkPrefixes(
        prepared: List<PreparedNetwork>,
        appliedByNetwork: Map<String, List<IpAddressAssignment>>,
        effectiveRoutes: Map<String, List<RouteClaim>>,
    ): Map<String, Set<IpPrefix>> = prepared.associate { network ->
        val prefixes = LinkedHashSet<IpPrefix>()
        appliedByNetwork[network.networkId].orEmpty().forEach { prefixes += it.prefix }
        effectiveRoutes.getValue(network.networkId).forEach { claim ->
            if (claim.gateway == null && claim.gatewayValid && claim.source == RouteSource.CONTROLLER) {
                prefixes += claim.prefix
            }
        }
        network.networkId to prefixes.toSet()
    }

    private fun evaluateRouteClaims(
        effectiveRoutes: Map<String, List<RouteClaim>>,
        onLinkPrefixes: Map<String, Set<IpPrefix>>,
        appliedByNetwork: Map<String, List<IpAddressAssignment>>,
    ): Map<String, List<EvaluatedRouteClaim>> = effectiveRoutes.mapValues { (networkId, claims) ->
        val addressFamilies = appliedByNetwork[networkId].orEmpty()
            .mapTo(HashSet()) { it.address.version }
        claims.map { claim ->
            val familyAvailable = claim.prefix.version in addressFamilies
            val resolved = when {
                !claim.gatewayValid -> false
                // A network cannot install a route for a family it has no applied address in.
                !familyAvailable -> false
                claim.gateway == null && claim.source == RouteSource.CONTROLLER -> true
                claim.gateway == null -> onLinkPrefixes[networkId].orEmpty().any { onLink ->
                    onLink.contains(claim.prefix.address) && claim.prefix.prefixLength >= onLink.prefixLength
                }
                else -> onLinkPrefixes[networkId].orEmpty().any { it.contains(claim.gateway) }
            }
            EvaluatedRouteClaim(claim, resolved, familyAvailable)
        }
    }

    private fun groupRouteClaims(
        evaluated: Map<String, List<EvaluatedRouteClaim>>,
    ): Map<IpPrefix, Map<String, NetworkPrefixSummary>> {
        val grouped = LinkedHashMap<IpPrefix, LinkedHashMap<String, MutableList<EvaluatedRouteClaim>>>()
        for ((networkId, claims) in evaluated) {
            for (claim in claims) {
                grouped.getOrPut(claim.claim.prefix) { LinkedHashMap() }
                    .getOrPut(networkId) { mutableListOf() }
                    .add(claim)
            }
        }
        return grouped.mapValues { (prefix, byNetwork) ->
            byNetwork.mapValues { (networkId, claims) ->
                val gateways = claims
                    .map { GatewayKey(it.claim.gateway, it.claim.gatewayValid) }
                    .distinct()
                val uniqueGateway = gateways.singleOrNull()
                val uniqueClaim = uniqueGateway?.let { key ->
                    claims.first { GatewayKey(it.claim.gateway, it.claim.gatewayValid) == key }
                }
                NetworkPrefixSummary(
                    networkId = networkId,
                    prefix = prefix,
                    claims = claims,
                    gatewayKey = uniqueGateway,
                    gatewayResolved = uniqueClaim?.gatewayResolved == true,
                    hasSameFamilyAddress = claims.first().addressFamilyAvailable,
                )
            }
        }
    }

    private fun resolvePrefixes(
        summaries: Map<IpPrefix, Map<String, NetworkPrefixSummary>>,
        rules: Map<String, String>,
        conflicts: MutableList<RoutingConflict>,
        conflictKeys: MutableMap<IpPrefix, String>,
    ): PrefixResolution {
        val states = LinkedHashMap<IpPrefix, PrefixState>()
        val appliedNetworkByPrefix = LinkedHashMap<IpPrefix, String>()

        for ((prefix, byNetwork) in summaries) {
            val claimingIds = byNetwork.keys.sorted()
            val usableIds = byNetwork.values
                .filter(NetworkPrefixSummary::usable)
                .map(NetworkPrefixSummary::networkId)
                .sorted()
            val ruleKey = prefixRuleKey(prefix)
            val hasRule = rules.containsKey(ruleKey)
            val ruleValue = rules[ruleKey].orEmpty()
            var selected: String? = null
            var decisionApplied = false
            var invalidRule = false

            if (hasRule) {
                if (ruleValue.isEmpty()) {
                    decisionApplied = true
                } else {
                    val summary = byNetwork[ruleValue]
                    if (summary == null) {
                        invalidRule = true
                    } else if (summary.usable) {
                        selected = ruleValue
                        decisionApplied = true
                    }
                }
            } else if (!prefix.isDefault && usableIds.size == 1) {
                // Only claims that can actually carry traffic participate in rule-free LPM. A
                // broken claim (no same-family address, ambiguous or unresolvable next hop) must
                // not block a healthy network's identical prefix.
                selected = usableIds.single()
            }

            if (selected != null) {
                val summary = byNetwork.getValue(selected)
                states[prefix] = PrefixState.Applied(
                    prefix = prefix,
                    networkId = selected,
                    gateway = summary.gateway,
                )
                appliedNetworkByPrefix[prefix] = selected
            } else if (hasRule || prefix.isDefault || usableIds.size > 1) {
                // Explicit preferences (including disable), defaults, and genuine ambiguity among
                // usable claims drop exactly this prefix. Unresolved claims without a user rule do
                // not shadow it, so traffic may still use a healthy broader prefix.
                states[prefix] = PrefixState.Shadowed(prefix)
            }

            if (invalidRule) {
                conflicts += conflict(
                    key = ruleKey,
                    kind = RoutingConflictKind.ROUTE_RULE_UNRESOLVED,
                    prefixLabel = prefix.toString(),
                    networkIds = claimingIds,
                )
                conflictKeys[prefix] = ruleKey
            }
            if (prefix.isDefault) {
                conflicts += RoutingConflict(
                    key = ruleKey,
                    kind = RoutingConflictKind.DEFAULT_ROUTE,
                    prefixLabel = prefix.toString(),
                    networkIds = claimingIds,
                    resolvable = true,
                    applied = decisionApplied,
                    selectedNetworkId = selected,
                )
                conflictKeys[prefix] = ruleKey
            } else if (claimingIds.size > 1) {
                conflicts += RoutingConflict(
                    key = ruleKey,
                    kind = RoutingConflictKind.DUPLICATE_ROUTE,
                    prefixLabel = prefix.toString(),
                    networkIds = claimingIds,
                    resolvable = true,
                    applied = selected != null || decisionApplied,
                    selectedNetworkId = selected,
                )
                conflictKeys[prefix] = ruleKey
            }
        }

        return PrefixResolution(
            states = states,
            appliedNetworkByPrefix = appliedNetworkByPrefix,
            prefixConflictKeys = conflictKeys,
        )
    }

    private fun buildLookup(
        states: Map<IpPrefix, PrefixState>,
        appliedByNetwork: Map<String, List<IpAddressAssignment>>,
    ): RoutingLookup {
        val byLengthV4 = LinkedHashMap<Int, MutableMap<IpAddress, PrefixState>>()
        val byLengthV6 = LinkedHashMap<Int, MutableMap<IpAddress, PrefixState>>()
        for ((prefix, state) in states) {
            val target = if (prefix.version == 4) byLengthV4 else byLengthV6
            target.getOrPut(prefix.prefixLength) { LinkedHashMap() }[prefix.address] = state
        }

        val exactOwners = LinkedHashMap<IpAddress, MutableList<String>>()
        val broadcastOwners = LinkedHashMap<IpAddress, MutableList<String>>()
        for ((networkId, assignments) in appliedByNetwork) {
            for (assignment in assignments) {
                exactOwners.getOrPut(assignment.address) { mutableListOf() }
                    .addIfMissing(networkId)
                val ipv4 = assignment.address as? IpAddress.V4 ?: continue
                if (assignment.prefixLength !in 1..30) continue
                val hostMask = -1 ushr assignment.prefixLength
                val broadcast = IpAddress.V4(ipv4.value or hostMask)
                if (broadcast.isBroadcast) continue
                broadcastOwners.getOrPut(broadcast) { mutableListOf() }
                    .addIfMissing(networkId)
            }
        }

        val frozenByVersion = mapOf(
            4 to byLengthV4.mapValues { (_, entries) -> entries.toMap() },
            6 to byLengthV6.mapValues { (_, entries) -> entries.toMap() },
        )
        return RoutingLookup(
            statesByVersion = frozenByVersion,
            appliedAssignmentsByNetwork = appliedByNetwork.mapValues { it.value.toList() },
            exactAddressOwners = exactOwners.mapValues { it.value.distinct().sorted() },
            broadcastOwners = broadcastOwners.mapValues { it.value.distinct().sorted() },
        )
    }

    private fun resolveDns(
        prepared: List<PreparedNetwork>,
        appliedByNetwork: Map<String, List<IpAddressAssignment>>,
        lookup: RoutingLookup,
        rules: Map<String, String>,
        conflicts: MutableList<RoutingConflict>,
        ipv6Suppressed: Boolean,
        policyExclusions: List<IpPrefix>,
    ): DnsSelection {
        for (network in prepared) {
            for (server in network.dnsServers) {
                if (!dnsServerReachable(
                        server = server,
                        networkId = network.networkId,
                        lookup = lookup,
                        appliedByNetwork = appliedByNetwork,
                        ipv6Suppressed = ipv6Suppressed,
                    )
                ) {
                    conflicts += conflict(
                        key = "dns:$server",
                        kind = RoutingConflictKind.DNS_CONFLICT,
                        prefixLabel = "DNS $server",
                        networkIds = listOf(network.networkId),
                    )
                }
            }
        }

        // A profile is route-reachable when every one of its servers has an installed,
        // same-owner route. Reachability alone is not enough: the final exclusion set can
        // bypass a whole profile, and such a profile must not count as a candidate while
        // automatic selection is deciding between several. Filter first, disambiguate after.
        val routeReachable = prepared
            .filter { network ->
                network.dnsServers.isNotEmpty() &&
                    network.dnsServers.all { server ->
                        dnsServerReachable(
                            server = server,
                            networkId = network.networkId,
                            lookup = lookup,
                            appliedByNetwork = appliedByNetwork,
                            ipv6Suppressed = ipv6Suppressed,
                        )
                    }
            }
            .map(PreparedNetwork::networkId)
            .sorted()
        val reachableById = prepared.associateBy(PreparedNetwork::networkId)
        val candidates = routeReachable.filter { networkId ->
            reachableById.getValue(networkId).dnsServers.none { server ->
                policyExclusions.any { excluded -> excluded.contains(server) }
            }
        }
        // Profiles whose routes exist but whose servers the exclusions bypass are reported here
        // so the user sees why automatic selection ignored them.
        routeReachable.filterNot(candidates::contains).forEach { networkId ->
            val blocked = reachableById.getValue(networkId).dnsServers
                .first { server -> policyExclusions.any { it.contains(server) } }
            conflicts += conflict(
                key = "dns:excluded:$blocked",
                kind = RoutingConflictKind.DNS_CONFLICT,
                prefixLabel = "DNS $blocked",
                networkIds = listOf(networkId),
                description = RoutingConflictDescription.DNS_EXCLUDED_BY_LOCAL_POLICY,
                descriptionArguments = listOf(blocked.toString()),
            )
        }
        val dnsNetworkIds = prepared
            .filter { it.dnsServers.isNotEmpty() }
            .map(PreparedNetwork::networkId)
            .sorted()
        val hasDnsNetworks = dnsNetworkIds.isNotEmpty()

        val hasRule = rules.containsKey(MultiNetworkRouteRules.DNS_KEY)
        val ruleValue = rules[MultiNetworkRouteRules.DNS_KEY].orEmpty()
        var selected: String? = null
        var disabled = false
        var unresolved = false
        if (hasDnsNetworks) {
            if (hasRule) {
                when {
                    ruleValue.isEmpty() -> disabled = true
                    // An explicit selection may name a profile that the exclusion set bypasses:
                    // applyDnsExclusions() then disables it and reports the exclusion conflict,
                    // which is more informative than dropping the rule silently.
                    ruleValue in routeReachable -> selected = ruleValue
                    else -> unresolved = true
                }
            } else if (candidates.size == 1) {
                selected = candidates.single()
            } else {
                unresolved = true
            }
        }

        if (hasDnsNetworks && (hasRule || candidates.size != 1)) {
            conflicts += RoutingConflict(
                key = MultiNetworkRouteRules.DNS_KEY,
                kind = RoutingConflictKind.DNS_CONFLICT,
                prefixLabel = "DNS profile",
                networkIds = candidates.ifEmpty { dnsNetworkIds },
                resolvable = candidates.isNotEmpty(),
                applied = !unresolved,
                selectedNetworkId = selected,
            )
        }

        val selectedNetwork = selected?.let { id ->
            prepared.firstOrNull { it.networkId == id }
        }
        return DnsSelection(
            networkId = selectedNetwork?.networkId,
            servers = selectedNetwork?.dnsServers.orEmpty(),
            domain = selectedNetwork?.dnsDomain.orEmpty(),
            candidates = candidates,
            disabled = disabled,
        )
    }

    private fun dnsServerReachable(
        server: IpAddress,
        networkId: String,
        lookup: RoutingLookup,
        appliedByNetwork: Map<String, List<IpAddressAssignment>>,
        ipv6Suppressed: Boolean,
    ): Boolean {
        if (ipv6Suppressed && server.version == 6) return false
        val state = lookup.lookup(server) as? PrefixState.Applied ?: return false
        // A default route is never sufficient evidence that a DNS server is explicitly reachable.
        if (state.prefix.isDefault) return false
        // The DNS server must be owned by the same profile that supplied it. A route owned by a
        // different network would make the selected profile only appear usable.
        if (state.networkId != networkId) return false
        return appliedByNetwork[networkId].orEmpty().any { assignment ->
            assignment.address.version == server.version
        }
    }

    private fun conflict(
        key: String,
        kind: RoutingConflictKind,
        prefixLabel: String,
        networkIds: List<String>,
        description: RoutingConflictDescription? = null,
        descriptionArguments: List<String> = emptyList(),
    ): RoutingConflict = RoutingConflict(
        key = key,
        kind = kind,
        prefixLabel = prefixLabel,
        networkIds = networkIds.distinct().sorted(),
        resolvable = false,
        applied = false,
        description = description,
        descriptionArguments = descriptionArguments,
    )

    private fun invalid(
        kind: RoutingConflictKind,
        key: String,
        label: String,
        networkId: String,
    ): RoutingConflict = conflict(
        key = key,
        kind = kind,
        prefixLabel = label,
        networkIds = listOf(networkId),
    )

    private fun prefixRuleKey(prefix: IpPrefix): String =
        MultiNetworkRouteRules.run { routeKey(prefix) }

    private fun networkIdHex(networkId: Long): String =
        networkId.toULong().toString(16).padStart(16, '0')
}

/**
 * Persisted route-rule contract.
 *
 * Keys are canonical:
 * - `route:ipv4:192.0.2.0/24` or `route:ipv6:2001:db8::/64` for a route/default decision,
 * - `address:ipv4:192.0.2.1` for a duplicate local-address decision,
 * - `dns` for DNS profile selection.
 *
 * Values are lower-case, zero-padded 16-character ZeroTier network IDs. An empty value explicitly
 * disables the route/address/DNS selection. Malformed non-empty values normalize to empty so
 * malformed persisted state fails closed instead of silently selecting a network.
 */
internal object MultiNetworkRouteRules {
    const val DNS_KEY: String = "dns"

    private const val ROUTE_PREFIX = "route:"
    private const val ADDRESS_PREFIX = "address:"

    fun routeKey(prefix: IpPrefix): String =
        "$ROUTE_PREFIX${familyName(prefix.version)}:$prefix"

    fun routeKey(address: String, prefixLength: Int): String? =
        IpPrefix.parse(address, prefixLength)?.let(::routeKey)

    fun addressKey(address: IpAddress): String =
        "$ADDRESS_PREFIX${familyName(address.version)}:$address"

    fun addressKey(address: String): String? =
        IpAddress.parse(address)?.let(::addressKey)

    fun normalize(rules: Map<String, String>): Map<String, String> {
        val normalized = LinkedHashMap<String, String>()
        for ((key, value) in rules) {
            val canonicalKey = canonicalRuleKey(key) ?: continue
            normalized[canonicalKey] = canonicalRuleValue(value)
        }
        return normalized
    }

    private fun canonicalRuleKey(raw: String): String? {
        val key = raw.trim().lowercase()
        if (key == DNS_KEY) return DNS_KEY
        if (key.startsWith(ROUTE_PREFIX)) {
            val rest = key.substring(ROUTE_PREFIX.length)
            val separator = rest.indexOf(':')
            if (separator <= 0 || separator >= rest.lastIndex) return null
            val family = rest.substring(0, separator)
            val prefix = IpPrefix.parse(rest.substring(separator + 1)) ?: return null
            return routeKey(prefix).takeIf { family == familyName(prefix.version) }
        }
        if (key.startsWith(ADDRESS_PREFIX)) {
            val rest = key.substring(ADDRESS_PREFIX.length)
            val separator = rest.indexOf(':')
            if (separator <= 0 || separator >= rest.lastIndex) return null
            val family = rest.substring(0, separator)
            val address = IpAddress.parse(rest.substring(separator + 1)) ?: return null
            return addressKey(address).takeIf { family == familyName(address.version) }
        }
        return null
    }

    private fun canonicalRuleValue(value: String): String {
        val normalized = value.trim().lowercase()
        if (normalized.isEmpty()) return ""
        return normalized.takeIf { candidate ->
            candidate.length == 16 && candidate.all { it.digitToIntOrNull(16) != null }
        }.orEmpty()
    }

    private fun familyName(version: Int): String = if (version == 4) "ipv4" else "ipv6"
}

/**
 * Parsed IPv4/IPv6 address. Equality and ordering are based on the byte value, never on the
 * textual form supplied by a controller.
 */
internal sealed class IpAddress {
    abstract val version: Int
    abstract val bitLength: Int
    abstract val isMulticast: Boolean
    abstract val isUnspecified: Boolean
    abstract val isBroadcast: Boolean

    abstract fun toByteArray(): ByteArray
    abstract fun mask(prefixLength: Int): IpAddress

    fun isInPrefix(prefix: IpPrefix): Boolean =
        version == prefix.version && mask(prefix.prefixLength) == prefix.address

    internal data class V4(val value: Int) : IpAddress() {
        override val version: Int get() = 4
        override val bitLength: Int get() = 32
        override val isMulticast: Boolean get() = ((value ushr 28) and 0x0f) == 0x0e
        override val isUnspecified: Boolean get() = value == 0
        override val isBroadcast: Boolean get() = value == -1

        override fun toByteArray(): ByteArray = byteArrayOf(
            (value ushr 24).toByte(),
            (value ushr 16).toByte(),
            (value ushr 8).toByte(),
            value.toByte(),
        )

        override fun mask(prefixLength: Int): IpAddress {
            require(prefixLength in 0..32)
            val mask = if (prefixLength == 0) 0 else -1 shl (32 - prefixLength)
            return V4(value and mask)
        }

        override fun toString(): String =
            "${(value ushr 24) and 0xff}." +
                "${(value ushr 16) and 0xff}." +
                "${(value ushr 8) and 0xff}." +
                "${value and 0xff}"

        companion object {
            fun parse(text: String): V4? {
                val parts = text.split('.')
                if (parts.size != 4) return null
                var value = 0
                for (part in parts) {
                    if (part.isEmpty() || part.length > 3) return null
                    if (part.length > 1 && part[0] == '0') return null
                    var octet = 0
                    for (character in part) {
                        val digit = character.digitToIntOrNull(10) ?: return null
                        octet = octet * 10 + digit
                    }
                    if (octet > 255) return null
                    value = (value shl 8) or octet
                }
                return V4(value)
            }
        }
    }

    internal data class V6(val high: Long, val low: Long) : IpAddress() {
        override val version: Int get() = 6
        override val bitLength: Int get() = 128
        override val isMulticast: Boolean get() = ((high ushr 56) and 0xffL) == 0xffL
        override val isUnspecified: Boolean get() = high == 0L && low == 0L
        override val isBroadcast: Boolean get() = false

        override fun toByteArray(): ByteArray {
            val bytes = ByteArray(16)
            for (index in 0 until 8) {
                bytes[index] = (high ushr (56 - index * 8)).toByte()
                bytes[index + 8] = (low ushr (56 - index * 8)).toByte()
            }
            return bytes
        }

        override fun mask(prefixLength: Int): IpAddress {
            require(prefixLength in 0..128)
            val highBits = prefixLength.coerceAtMost(64)
            val lowBits = (prefixLength - 64).coerceAtLeast(0)
            return V6(maskLong(high, highBits), maskLong(low, lowBits))
        }

        override fun toString(): String {
            val groups = IntArray(8) { index ->
                if (index < 4) {
                    ((high ushr (48 - index * 16)) and 0xffff).toInt()
                } else {
                    ((low ushr (48 - (index - 4) * 16)) and 0xffff).toInt()
                }
            }
            var bestStart = -1
            var bestLength = 0
            var index = 0
            while (index < groups.size) {
                if (groups[index] == 0) {
                    var end = index
                    while (end < groups.size && groups[end] == 0) end++
                    val length = end - index
                    if (length >= 2 && length > bestLength) {
                        bestStart = index
                        bestLength = length
                    }
                    index = end
                } else {
                    index++
                }
            }
            if (bestStart < 0) return groups.joinToString(":") { it.toString(16) }
            val before = groups.take(bestStart).joinToString(":") { it.toString(16) }
            val after = groups.drop(bestStart + bestLength).joinToString(":") { it.toString(16) }
            return when {
                before.isEmpty() && after.isEmpty() -> "::"
                before.isEmpty() -> "::$after"
                after.isEmpty() -> "$before::"
                else -> "$before::$after"
            }
        }

        companion object {
            fun parse(text: String): V6? {
                if (text.isEmpty() || text.contains('%')) return null
                var converted = text
                if (converted.contains('.')) {
                    val lastColon = converted.lastIndexOf(':')
                    if (lastColon < 0) return null
                    val ipv4 = V4.parse(converted.substring(lastColon + 1)) ?: return null
                    val bytes = ipv4.toByteArray()
                    val high16 = ((bytes[0].toInt() and 0xff) shl 8) or
                        (bytes[1].toInt() and 0xff)
                    val low16 = ((bytes[2].toInt() and 0xff) shl 8) or
                        (bytes[3].toInt() and 0xff)
                    converted = converted.substring(0, lastColon + 1) +
                        high16.toString(16) + ":" + low16.toString(16)
                }

                val compression = converted.indexOf("::")
                if (compression >= 0 && converted.indexOf("::", compression + 2) >= 0) {
                    return null
                }
                val groups: List<Int>
                if (compression >= 0) {
                    val leftText = converted.substring(0, compression)
                    val rightText = converted.substring(compression + 2)
                    val left = if (leftText.isEmpty()) {
                        emptyList()
                    } else {
                        parseGroups(leftText) ?: return null
                    }
                    val right = if (rightText.isEmpty()) {
                        emptyList()
                    } else {
                        parseGroups(rightText) ?: return null
                    }
                    if (left.size + right.size > 7) return null
                    groups = left + List(8 - left.size - right.size) { 0 } + right
                } else {
                    if (converted.startsWith(':') || converted.endsWith(':')) return null
                    groups = parseGroups(converted) ?: return null
                    if (groups.size != 8) return null
                }

                var high = 0L
                var low = 0L
                for (groupIndex in 0 until 8) {
                    val group = groups[groupIndex].toLong()
                    if (groupIndex < 4) {
                        high = (high shl 16) or group
                    } else {
                        low = (low shl 16) or group
                    }
                }
                return V6(high, low)
            }

            private fun parseGroups(text: String): List<Int>? {
                val pieces = text.split(':')
                if (pieces.any { it.isEmpty() || it.length > 4 }) return null
                val groups = ArrayList<Int>(pieces.size)
                for (piece in pieces) {
                    var group = 0
                    for (character in piece) {
                        val digit = character.digitToIntOrNull(16) ?: return null
                        group = (group shl 4) or digit
                    }
                    groups += group
                }
                return groups
            }

            private fun maskLong(value: Long, bits: Int): Long = when {
                bits <= 0 -> 0L
                bits >= 64 -> value
                else -> value and (-1L shl (64 - bits))
            }
        }
    }

    companion object {
        fun parse(text: String): IpAddress? {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return null
            return if (trimmed.contains(':')) V6.parse(trimmed) else V4.parse(trimmed)
        }

        fun fromBytes(bytes: ByteArray, offset: Int, length: Int): IpAddress? {
            if (length != 4 && length != 16) return null
            if (offset < 0 || offset > bytes.size - length) return null
            if (length == 4) {
                val value = ((bytes[offset].toInt() and 0xff) shl 24) or
                    ((bytes[offset + 1].toInt() and 0xff) shl 16) or
                    ((bytes[offset + 2].toInt() and 0xff) shl 8) or
                    (bytes[offset + 3].toInt() and 0xff)
                return V4(value)
            }
            var high = 0L
            var low = 0L
            for (index in 0 until 8) {
                high = (high shl 8) or (bytes[offset + index].toLong() and 0xffL)
                low = (low shl 8) or (bytes[offset + 8 + index].toLong() and 0xffL)
            }
            return V6(high, low)
        }
    }
}

internal data class IpPrefix(
    val address: IpAddress,
    val prefixLength: Int,
) {
    init {
        require(prefixLength in 0..address.bitLength) { "Invalid prefix length" }
        require(address == address.mask(prefixLength)) { "Prefix address is not canonical" }
    }

    val version: Int get() = address.version
    val isDefault: Boolean get() = prefixLength == 0

    fun contains(candidate: IpAddress): Boolean = candidate.isInPrefix(this)

    fun overlaps(other: IpPrefix): Boolean =
        version == other.version && (contains(other.address) || other.contains(address))

    override fun toString(): String = "$address/$prefixLength"

    companion object {
        fun parse(address: String, prefixLength: Int): IpPrefix? {
            val parsed = IpAddress.parse(address) ?: return null
            return of(parsed, prefixLength)
        }

        fun parse(text: String): IpPrefix? {
            val trimmed = text.trim()
            val slash = trimmed.lastIndexOf('/')
            if (slash <= 0 || slash == trimmed.lastIndex) return null
            val prefixLength = trimmed.substring(slash + 1).toIntOrNull() ?: return null
            return parse(trimmed.substring(0, slash), prefixLength)
        }

        fun of(address: IpAddress, prefixLength: Int): IpPrefix? {
            if (prefixLength !in 0..address.bitLength) return null
            return IpPrefix(address.mask(prefixLength), prefixLength)
        }
    }
}

internal data class IpAddressAssignment(
    val address: IpAddress,
    val prefixLength: Int,
) {
    init {
        require(prefixLength in 0..address.bitLength) { "Invalid address prefix length" }
    }

    val prefix: IpPrefix
        get() = IpPrefix.of(address, prefixLength) ?: error("Validated address prefix")

    fun contains(candidate: IpAddress): Boolean = candidate.isInPrefix(prefix)
}

internal enum class RoutingConflictKind {
    DUPLICATE_ROUTE,
    DEFAULT_ROUTE,
    ROUTE_OVERLAP,
    AMBIGUOUS_NEXT_HOP,
    GATEWAY_UNRESOLVABLE,
    DUPLICATE_ADDRESS,
    INVALID_ROUTE,
    INVALID_ADDRESS,
    INVALID_GATEWAY,
    ROUTE_RULE_UNRESOLVED,
    DNS_CONFLICT,
    INVALID_DNS,
    LOCAL_POLICY_SUPPRESSED,
    CUSTOM_ROUTE_INVALID,
    CUSTOM_ROUTE_DUPLICATE,
    CUSTOM_ROUTE_UNREACHABLE_NEXT_HOP,
    DEFAULT_ROUTE_SELECTION_UNAVAILABLE,
    CUSTOM_DNS_UNREACHABLE,
    INVALID_LOCAL_POLICY,
    EXCLUSION_EXPANSION_LIMIT,
}

internal enum class RoutingConflictDescription {
    DEFAULT_ROUTE_UNAVAILABLE,
    MANAGED_DNS_UNAVAILABLE,
    CUSTOM_DNS_UNREACHABLE,
    DNS_EXCLUDED_BY_LOCAL_POLICY,
    CLIENT_POLICY_ADDRESS_SUPPRESSED,
    CLIENT_POLICY_ROUTE_SUPPRESSED,
    CLIENT_POLICY_DNS_SUPPRESSED,
    CUSTOM_DNS_SERVER_COUNT,
    CUSTOM_DNS_INVALID_ADDRESS,
    CUSTOM_DNS_INVALID_DOMAIN,
    INVALID_EXCLUSION_CIDR,
    PHYSICAL_LAN_UNAVAILABLE,
    INVALID_MTU_LIMIT,
    ROUTE_EXPANSION_TOTAL_LIMIT,
    ROUTE_EXPANSION_DIFFERENCE_LIMIT,
    CUSTOM_ROUTE_NETWORK_UNAUTHORIZED,
    CUSTOM_ROUTE_NO_FAMILY_ADDRESS,
    CUSTOM_ROUTE_NEXT_HOP_UNREACHABLE,
    CUSTOM_ROUTE_DESTINATION_UNREACHABLE,
}

internal data class RoutingConflict(
    val key: String,
    val kind: RoutingConflictKind,
    val prefixLabel: String,
    val networkIds: List<String>,
    val resolvable: Boolean,
    val applied: Boolean,
    val selectedNetworkId: String? = null,
    val description: RoutingConflictDescription? = null,
    val descriptionArguments: List<String> = emptyList(),
)

internal data class NetworkAddress(
    val address: IpAddress,
    val prefixLength: Int,
    val applied: Boolean,
    val conflictKey: String? = null,
    val suppressedReason: String? = null,
)

internal data class NetworkRoute(
    val prefix: IpPrefix,
    val gateway: IpAddress?,
    val applied: Boolean,
    val derived: Boolean = false,
    val conflictKey: String? = null,
    val source: RouteSource = RouteSource.CONTROLLER,
    val note: String = "",
    val suppressedReason: String? = null,
)

internal data class NetworkRouting(
    val networkId: String,
    val networkIdLong: Long,
    val name: String,
    val mtu: Int,
    val addresses: List<NetworkAddress>,
    val routes: List<NetworkRoute>,
    val multicast: List<MulticastConfig>,
    val dnsServers: List<IpAddress>,
    val dnsDomain: String,
)

internal data class TunSpecification(
    val addresses: List<IpAddressAssignment>,
    /** Logical LPM routes. */
    val routes: List<IpPrefix>,
    val dnsServers: List<IpAddress>,
    val dnsDomain: String,
    val mtu: Int,
    val mtuClampedForIpv6: Boolean,
    val ipv6Suppressed: Boolean = false,
    val applicationRouting: ApplicationRoutingResolution? = null,
    /** Prefixes passed to addRoute; on API 26–32 these are the exact CIDR difference. */
    val installedRoutes: List<IpPrefix> = routes,
    /** API 33+ exclusions passed to VpnService.Builder.excludeRoute. */
    val excludeRoutes: List<IpPrefix> = emptyList(),
    /** Excluded destinations are also rejected by the packet dispatcher and old-view filter. */
    val excludedPrefixes: List<IpPrefix> = emptyList(),
    val routeExpansionError: String? = null,
    val mtuUpperBound: Int? = null,
    val dnsMode: DnsPolicyMode = DnsPolicyMode.AUTOMATIC,
    val dnsTransport: CustomDnsTransport? = null,
)

internal data class DnsSelection(
    val networkId: String?,
    val servers: List<IpAddress>,
    val domain: String,
    val candidates: List<String>,
    val disabled: Boolean,
    val mode: DnsPolicyMode = DnsPolicyMode.AUTOMATIC,
    val transport: CustomDnsTransport? = null,
)

internal data class OutboundRoute(
    val networkId: String,
    val nextHop: IpAddress?,
)

internal class MultiNetworkRoutingPlan private constructor(
    val networks: List<NetworkRouting>,
    val conflicts: List<RoutingConflict>,
    val tun: TunSpecification,
    val dns: DnsSelection,
    val rules: Map<String, String>,
    private val lookup: RoutingLookup,
    private val excludedPrefixes: List<IpPrefix>,
) {
    private val networksById = networks.associateBy(NetworkRouting::networkId)

    fun network(networkId: String): NetworkRouting? =
        networksById[networkId.trim().lowercase()]

    /**
     * Parses the IP header at [offset] and returns the owning network and next hop.
     *
     * A null [OutboundRoute.nextHop] means the destination is on-link. A null result means the
     * packet must be dropped. Source addresses are accepted only when they exactly match an applied
     * local address of the selected network; a mismatch never falls back to a broader route.
     */
    fun routeOutbound(packet: ByteArray, offset: Int = 0): OutboundRoute? {
        if (offset < 0 || offset >= packet.size) return null
        val version = (packet[offset].toInt() ushr 4) and 0x0f
        val headerLength = when (version) {
            4 -> 20
            6 -> 40
            else -> return null
        }
        if (packet.size - offset < headerLength) return null
        val addressLength = if (version == 4) 4 else 16
        val sourceOffset = offset + if (version == 4) 12 else 8
        val destinationOffset = offset + if (version == 4) 16 else 24
        val source = IpAddress.fromBytes(packet, sourceOffset, addressLength) ?: return null
        val destination = IpAddress.fromBytes(packet, destinationOffset, addressLength)
            ?: return null
        return routeOutbound(source, destination)
    }

    fun routeOutbound(source: IpAddress, destination: IpAddress): OutboundRoute? {
        if (source.version != destination.version) return null
        if (tun.ipv6Suppressed && source.version == 6) return null
        if (excludedPrefixes.any { it.contains(destination) }) return null
        if (source.isUnspecified || source.isMulticast || source.isBroadcast) return null
        val sourceOwners = lookup.exactAddressOwners[source].orEmpty()
        // Exact ownership wins even when another network treats the same address as a directed
        // broadcast. Without an exact applied owner this rejects broadcast and foreign addresses.
        if (sourceOwners.isEmpty()) return null
        val exactDestinationOwners = lookup.exactAddressOwners[destination].orEmpty()

        if (destination.isMulticast) {
            // Multicast is not selected by a destination route. It follows the unique network that
            // owns the packet's source address.
            val owner = sourceOwners.singleOrNull() ?: return null
            return OutboundRoute(owner, nextHop = null)
        }

        if (exactDestinationOwners.isNotEmpty()) {
            // A directed broadcast address can also be another network's configured local address.
            // Exact local ownership wins over the broadcast heuristic; never short-circuit LPM.
            return unicastRoute(sourceOwners, destination)
        }

        if (destination.isBroadcast) {
            // Limited broadcast has no unicast owner. It follows the unique exact source owner.
            val owner = sourceOwners.singleOrNull() ?: return null
            return OutboundRoute(owner, nextHop = null)
        }

        val directedBroadcastOwners = lookup.broadcastOwners[destination].orEmpty()
        if (directedBroadcastOwners.isNotEmpty()) {
            // A directed broadcast must not steal a destination that LPM already routes to another
            // network or that an unresolved prefix shadows. Only fall back to the source owner's
            // on-link broadcast when no route claims the destination.
            return when (val state = lookup.lookup(destination)) {
                is PrefixState.Shadowed -> null
                is PrefixState.Applied -> {
                    if (state.networkId !in sourceOwners) return null
                    val sourceOwner = sourceOwners.singleOrNull()
                    if (sourceOwner != null &&
                        sourceOwner == state.networkId &&
                        sourceOwner in directedBroadcastOwners
                    ) {
                        OutboundRoute(sourceOwner, nextHop = null)
                    } else {
                        OutboundRoute(state.networkId, state.gateway)
                    }
                }

                null -> {
                    val sourceOwner = sourceOwners.singleOrNull() ?: return null
                    if (sourceOwner in directedBroadcastOwners) {
                        OutboundRoute(sourceOwner, nextHop = null)
                    } else {
                        null
                    }
                }
            }
        }

        return unicastRoute(sourceOwners, destination)
    }

    private fun unicastRoute(
        sourceOwners: List<String>,
        destination: IpAddress,
    ): OutboundRoute? {
        val state = lookup.lookup(destination) as? PrefixState.Applied ?: return null
        if (state.networkId !in sourceOwners) return null
        return OutboundRoute(state.networkId, state.gateway)
    }

    /**
     * Returns the unique network that owns an inbound unicast destination or directed broadcast.
     * Multicast and limited broadcast intentionally return null; use [isOwnMulticast] or the
     * service's own subscription state for those.
     */
    fun destinationOwner(destination: IpAddress): String? {
        if (tun.ipv6Suppressed && destination.version == 6) return null
        if (excludedPrefixes.any { it.contains(destination) }) return null
        if (destination.isMulticast) return null
        val exact = lookup.exactAddressOwners[destination]
        if (!exact.isNullOrEmpty()) return exact.singleOrNull()
        return lookup.broadcastOwners[destination]?.singleOrNull()
    }

    fun ownsMulticastMac(networkId: String, mac: Long): Boolean =
        network(networkId)?.multicast?.any { it.mac == mac } == true

    /**
     * Checks whether a multicast or limited-broadcast destination is known to belong to
     * [networkId]. This covers the network's configured multicast MACs, IPv4 all-hosts, IPv6
     * all-nodes, solicited-node multicast addresses of the network's applied IPv6 addresses, and
     * IPv4 limited broadcast on a network with an applied IPv4 address. Dynamic subscriptions
     * remain the service's responsibility and can be checked before calling this helper.
     */
    fun isOwnMulticast(
        networkId: String,
        destination: IpAddress,
        destinationMac: Long? = null,
    ): Boolean {
        if (tun.ipv6Suppressed && destination.version == 6) return false
        if (excludedPrefixes.any { it.contains(destination) }) return false
        val routing = network(networkId) ?: return false
        if (destination.isBroadcast) {
            return routing.addresses.any { it.applied && it.address.version == 4 }
        }
        if (!destination.isMulticast) return false
        if (routing.addresses.none { it.applied && it.address.version == destination.version }) {
            return false
        }
        if (destinationMac != null && ownsMulticastMac(networkId, destinationMac)) return true
        val derivedMac = destination.multicastMac()
        if (derivedMac != null && ownsMulticastMac(networkId, derivedMac)) return true
        return when (destination.version) {
            4 -> destination == IPV4_ALL_HOSTS
            else -> {
                if (destination == IPV6_ALL_NODES) return true
                routing.addresses.asSequence()
                    .filter(NetworkAddress::applied)
                    .mapNotNull { it.address as? IpAddress.V6 }
                    .any { solicitedNode(it) == destination }
            }
        }
    }

    companion object {
        internal fun create(
            networks: List<NetworkRouting>,
            conflicts: List<RoutingConflict>,
            tun: TunSpecification,
            dns: DnsSelection,
            rules: Map<String, String>,
            lookup: RoutingLookup,
            excludedPrefixes: List<IpPrefix> = emptyList(),
        ): MultiNetworkRoutingPlan = MultiNetworkRoutingPlan(
            networks = networks,
            conflicts = conflicts,
            tun = tun,
            dns = dns,
            rules = rules,
            lookup = lookup,
            excludedPrefixes = excludedPrefixes,
        )
    }
}

internal sealed interface PrefixState {
    val prefix: IpPrefix

    data class Applied(
        override val prefix: IpPrefix,
        val networkId: String,
        val gateway: IpAddress?,
    ) : PrefixState

    data class Shadowed(override val prefix: IpPrefix) : PrefixState
}

internal class RoutingLookup(
    private val statesByVersion: Map<Int, Map<Int, Map<IpAddress, PrefixState>>>,
    val appliedAssignmentsByNetwork: Map<String, List<IpAddressAssignment>>,
    val exactAddressOwners: Map<IpAddress, List<String>>,
    val broadcastOwners: Map<IpAddress, List<String>>,
) {
    private val lengthsByVersion = statesByVersion.mapValues { (_, entries) -> entries.keys.sortedDescending() }

    fun lookup(address: IpAddress): PrefixState? {
        val byLength = statesByVersion[address.version] ?: return null
        for (length in lengthsByVersion.getValue(address.version)) {
            byLength.getValue(length)[address.mask(length)]?.let { return it }
        }
        return null
    }
}

private data class AddressClaim(
    val networkId: String,
    val assignment: IpAddressAssignment,
)

private data class RouteClaim(
    val networkId: String,
    val prefix: IpPrefix,
    val gateway: IpAddress?,
    val gatewayValid: Boolean,
    val derived: Boolean,
    val order: Int,
    val source: RouteSource = RouteSource.CONTROLLER,
    val customId: String? = null,
    val note: String = "",
)

private data class EvaluatedRouteClaim(
    val claim: RouteClaim,
    val gatewayResolved: Boolean,
    val addressFamilyAvailable: Boolean,
)

private data class GatewayKey(
    val address: IpAddress?,
    val valid: Boolean,
)

private data class NetworkPrefixSummary(
    val networkId: String,
    val prefix: IpPrefix,
    val claims: List<EvaluatedRouteClaim>,
    val gatewayKey: GatewayKey?,
    val gatewayResolved: Boolean,
    val hasSameFamilyAddress: Boolean,
) {
    val usable: Boolean
        get() = gatewayKey != null && gatewayKey.valid && gatewayResolved && hasSameFamilyAddress

    val gateway: IpAddress?
        get() = gatewayKey?.address
}

private data class PreparedNetwork(
    val networkId: String,
    val networkIdLong: Long,
    val name: String,
    val mtu: Int,
    val addresses: List<IpAddressAssignment>,
    val explicitRoutes: List<RouteClaim>,
    val dnsServers: List<IpAddress>,
    val dnsDomain: String,
    val multicast: List<MulticastConfig>,
)

private data class AddressResolution(
    val appliedByNetwork: Map<String, List<IpAddressAssignment>>,
    val addressOutputs: Map<String, List<NetworkAddress>>,
)

private data class PrefixResolution(
    val states: Map<IpPrefix, PrefixState>,
    val appliedNetworkByPrefix: Map<IpPrefix, String>,
    val prefixConflictKeys: Map<IpPrefix, String>,
)

private data class RouteOutputKey(
    val prefix: IpPrefix,
    val gateway: IpAddress?,
    val derived: Boolean,
    val source: RouteSource,
    val customId: String?,
)

private fun MutableList<String>.addIfMissing(value: String) {
    if (value !in this) add(value)
}

private fun IpAddress.multicastMac(): Long? = when (this) {
    is IpAddress.V4 -> if (isMulticast) {
        0x01005e000000L or (value.toLong() and 0x7fffffL)
    } else {
        null
    }

    is IpAddress.V6 -> if (isMulticast) {
        0x333300000000L or (low and 0xffffffffL)
    } else {
        null
    }
}

private fun solicitedNode(address: IpAddress.V6): IpAddress.V6 = IpAddress.V6(
    high = IPV6_SOLICITED_NODE_BASE.high,
    low = IPV6_SOLICITED_NODE_BASE.low or (address.low and 0xffffffL),
)

private const val MIN_MTU = 576
private const val MAX_MTU = 9000
private const val DEFAULT_MTU = 2800
private const val IPV6_MIN_MTU = 1280
private const val MAX_TUN_ROUTE_PREFIXES = 256
private const val MAX_CUSTOM_DNS_SERVERS = 4
private const val MAX_CUSTOM_ROUTE_NOTE_LENGTH = 120

private val IPV4_ALL_HOSTS = IpAddress.V4((224 shl 24) or 1)
private val IPV6_ALL_NODES = IpAddress.parse("ff02::1") as IpAddress.V6
private val IPV6_SOLICITED_NODE_BASE = IpAddress.parse("ff02::1:ff00:0") as IpAddress.V6
