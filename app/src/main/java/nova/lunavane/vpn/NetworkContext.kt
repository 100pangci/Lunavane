package nova.lunavane.vpn

import nova.lunavane.VirtualNetworkState
import java.util.concurrent.ConcurrentHashMap

/** One Core membership within one service generation. Rejoining allocates a new context. */
internal class NetworkContext(val id: Long) {
    val text = id.networkIdText()
    val packetBudget = PacketWorkBudget(256, 2L * 1024 * 1024)
    // Mutations are serialized on the Core executor; frame callbacks may read this set.
    val subscribed = ConcurrentHashMap.newKeySet<MulticastConfig>()
    val dynamicGroups = mutableSetOf<MulticastConfig>()
    @Volatile var configured: ConfiguredNetwork? = null
    @Volatile var state = VirtualNetworkState.JOINING
    var offered: NetworkConfig? = null
    var error: String? = null
}

internal class ConfiguredNetwork(revision: Long, val port: NetworkPort) {
    @Volatile var revision = revision
    val config: NetworkConfig get() = port.config
}

internal data class NetworkTargets(
    val ids: Set<Long> = emptySet(),
    val routeRules: Map<String, String> = emptyMap(),
    val syncRequestId: Long = 0L,
    val trafficRouting: TrafficRoutingConfig = TrafficRoutingConfig(),
) {
    val textIds: Set<String> get() = ids.mapTo(linkedSetOf(), Long::networkIdText)
}

/**
 * A TUN whose route plan exceeded Android's limit must never be established. Installing it would
 * replace a working tunnel with one that has no (or partial) VPN routes, silently changing which
 * traffic is captured. The service keeps the previous TUN when this returns true.
 */
internal fun planRejectedByRouteLimit(specification: TunSpecification): Boolean =
    specification.routeExpansionError != null

internal fun sameAndroidTunSettings(a: TunSpecification, b: TunSpecification): Boolean =
    a.addresses == b.addresses && a.installedRoutes == b.installedRoutes &&
        a.excludeRoutes == b.excludeRoutes && a.dnsServers == b.dnsServers &&
        a.dnsDomain == b.dnsDomain && a.mtu == b.mtu &&
        a.ipv6Suppressed == b.ipv6Suppressed &&
        a.applicationRouting == b.applicationRouting &&
        a.excludedPrefixes == b.excludedPrefixes &&
        a.mtuUpperBound == b.mtuUpperBound &&
        a.dnsMode == b.dnsMode && a.dnsTransport == b.dnsTransport &&
        a.routeExpansionError == b.routeExpansionError

internal fun effectiveExcludedTunPrefixes(
    specification: TunSpecification,
    supportsSystemRouteExclusions: Boolean,
): List<IpPrefix> {
    if (specification.routeExpansionError != null) return emptyList()
    if (supportsSystemRouteExclusions) return specification.excludeRoutes.distinct()

    return specification.excludedPrefixes.flatMap { excluded ->
        specification.routes.mapNotNull { route ->
            if (!route.overlaps(excluded)) {
                null
            } else if (route.contains(excluded.address)) {
                excluded
            } else {
                route.takeIf { excluded.contains(it.address) }
            }
        }
    }.distinct().sortedWith(
        compareBy<IpPrefix>({ it.version }, { it.prefixLength }, { it.address.toString() }),
    )
}

internal fun acquirePacketWork(
    global: PacketWorkBudget,
    local: PacketWorkBudget,
    bytes: Int,
): PacketWorkLease? {
    val localLease = local.tryAcquire(bytes) ?: return null
    val globalLease = global.tryAcquire(bytes) ?: run {
        localLease.release()
        return null
    }
    return PacketWorkLease {
        globalLease.release()
        localLease.release()
    }
}
