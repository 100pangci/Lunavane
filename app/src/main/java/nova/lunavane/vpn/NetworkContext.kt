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
