package nova.lunavane.vpn

import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.LinkedHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A single installed virtual network port.
 *
 * The port owns only the link-local concerns of one ZeroTier network: neighbour
 * caches, neighbour solicitation, ARP, and destination filtering. Longest-prefix
 * routing, JNI, and TUN access stay in the parent service; the installed view is
 * provided through [NetworkPortIo].
 *
 * Every queued packet keeps the [NetworkPortIo] that was current when it was
 * queued. Resolved packets are therefore always emitted through their original
 * view, and a stale view can reject them instead of leaking an old packet into a
 * newer tunnel.
 */
internal class NetworkPort(
    val config: NetworkConfig,
    private val globalPendingBudget: PacketWorkBudget,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : AutoCloseable {
    companion object {
        internal const val ARP_ETHER_TYPE = 0x0806
        internal const val IPV4_ETHER_TYPE = 0x0800
        internal const val IPV6_ETHER_TYPE = 0x86dd

        internal const val BROADCAST_MAC = 0xffffffffffffL

        internal const val MAX_NEIGHBOR_ENTRIES = 256
        internal const val NEIGHBOR_TTL_MILLIS = 120_000L
        internal const val PENDING_LIFETIME_MILLIS = 30_000L
        internal const val IPV4_QUERY_INTERVAL_MILLIS = 1_000L
        internal const val IPV6_QUERY_INTERVAL_MILLIS = 3_000L
        internal const val MAX_NETWORK_PENDING_PACKETS = 256
        internal const val MAX_NETWORK_PENDING_BYTES = 2L * 1024 * 1024

        private const val IPV4_BROADCAST = 0xffffffffL
        private const val IPV6_ALL_NODES_MULTICAST = 0x333300000001L
        private const val ICMPV6_NEIGHBOR_SOLICITATION = 135
        private const val ICMPV6_NEIGHBOR_ADVERTISEMENT = 136
        private const val IPV6_NEXT_HEADER_ICMPV6 = 58
        private const val NEIGHBOR_OPTION_TARGET_LINK_LAYER_ADDRESS = 2

        private const val INVALID_OUTBOUND_LOG_KEY = "network-port:invalid-outbound"
        private const val INVALID_INBOUND_LOG_KEY = "network-port:invalid-inbound"
        private const val PENDING_BUDGET_LOG_KEY = "network-port:pending-budget"
        private const val IPV4_NEIGHBOR_REQUEST_LOG_KEY = "network-port:ipv4-neighbor-request"
        private const val IPV6_NEIGHBOR_REQUEST_LOG_KEY = "network-port:ipv6-neighbor-request"
        private const val ARP_REPLY_LOG_KEY = "network-port:arp-reply"
        private const val ARP_RESPONSE_LOG_KEY = "network-port:arp-response"
        private const val NDP_RESPONSE_LOG_KEY = "network-port:ndp-response"
        private const val NEIGHBOR_RESOLVED_LOG_KEY = "network-port:neighbor-resolved"
        private const val ADDRESS_CONFLICT_LOG_KEY = "network-port:ipv6-address-conflict"
    }

    private data class NeighborEntry(val mac: Long, val expiresAtMillis: Long)

    private class PendingPacket(
        val packet: ByteArray,
        val etherType: Int,
        val io: NetworkPortIo,
        val globalLease: PacketWorkLease,
        val networkLease: PacketWorkLease,
        val enqueuedAtMillis: Long,
    )

    private val lock = ReentrantLock()
    private val networkPendingBudget = PacketWorkBudget(
        MAX_NETWORK_PENDING_PACKETS,
        MAX_NETWORK_PENDING_BYTES,
    )
    private val neighbors = LinkedHashMap<String, NeighborEntry>(16, 0.75f, true)
    private val pending = HashMap<String, ArrayDeque<PendingPacket>>()
    private val lastQueryAtMillis = HashMap<String, Long>()
    private val localAddresses = parseLocalAddresses(config.addresses)
    private val gatewayNeighborKeys: Set<String> = config.routes
        .mapNotNull { route -> route.gateway?.let(::parseAddress) }
        .filter { address -> address.size == 4 || address.size == 16 }
        .map(::addressKey)
        .toSet()

    @Volatile
    private var closed = false

    /**
     * Processes one packet read from the TUN for this network.
     *
     * [nextHop] is already resolved by the routing layer and is the raw 4-byte
     * IPv4 or 16-byte IPv6 address. For multicast and broadcast destinations the
     * caller passes the destination itself; those frames are emitted directly.
     */
    fun outbound(packet: ByteArray, nextHop: ByteArray, io: NetworkPortIo) {
        if (closed) return
        lock.withLock {
            if (closed) return
            val now = nowMillis()
            pruneLocked(now)
            if (packet.size >= 20 && (packet[0].toInt() ushr 4) == 4) {
                outboundIpv4Locked(packet, nextHop, io, now)
            } else if (packet.size >= 40 && (packet[0].toInt() ushr 4) == 6) {
                outboundIpv6Locked(packet, nextHop, io, now)
            } else {
                io.logOnce(INVALID_OUTBOUND_LOG_KEY, "Dropped an outbound packet with an unsupported IP header")
            }
        }
    }

    /**
     * Processes one virtual frame delivered by the Core for this network.
     *
     * ARP and neighbour discovery are answered only for addresses that still
     * belong to this port and are enabled in the current installed view. Data
     * packets are forwarded to [NetworkPortIo.deliver] only when they are
     * broadcast, multicast, or addressed to an enabled local address.
     */
    fun inbound(
        sourceMac: Long,
        destMac: Long,
        etherType: Int,
        payload: ByteArray,
        io: NetworkPortIo,
    ) {
        if (closed) return
        lock.withLock {
            if (closed) return
            val now = nowMillis()
            pruneLocked(now)
            when (etherType) {
                ARP_ETHER_TYPE -> handleArpLocked(payload, io, now)
                IPV4_ETHER_TYPE -> handleIpv4Locked(destMac, payload, io)
                IPV6_ETHER_TYPE -> handleIpv6Locked(sourceMac, destMac, payload, io, now)
            }
        }
    }

    /**
     * Stops all processing and releases every pending packet lease.
     */
    override fun close() {
        lock.withLock {
            if (closed) return
            closed = true
            releaseAllPendingLocked()
            lastQueryAtMillis.clear()
            neighbors.clear()
        }
    }

    /**
     * Enforces neighbour and pending-packet lifetimes using the current clock.
     *
     * This is safe to call periodically (for example every few seconds) so an
     * idle port does not keep expired packets or their leases in memory.
     * Pending packets queued through an [NetworkPortIo] that reports
     * [NetworkPortIo.isCurrent] as false are also dropped immediately.
     */
    fun expirePending() {
        if (closed) return
        lock.withLock {
            if (closed) return
            pruneLocked(nowMillis())
        }
    }

    private fun outboundIpv4Locked(packet: ByteArray, nextHop: ByteArray, io: NetworkPortIo, now: Long) {
        if (nextHop.size != 4) {
            io.logOnce(INVALID_OUTBOUND_LOG_KEY, "Dropped an IPv4 packet without a 4-byte next hop")
            return
        }
        val destination = u32(packet, 16)
        if (destination == IPV4_BROADCAST || destination in localAddresses.ipv4Broadcasts) {
            io.send(BROADCAST_MAC, IPV4_ETHER_TYPE, packet)
            return
        }
        if (isIpv4Multicast(destination)) {
            val destinationMac = ipv4MulticastMac(destination)
            io.subscribe(MulticastConfig(destinationMac, 0L))
            io.send(destinationMac, IPV4_ETHER_TYPE, packet)
            return
        }

        val key = addressKey(nextHop)
        val cachedMac = cachedNeighborLocked(key, now)
        if (cachedMac != null) {
            io.send(cachedMac, IPV4_ETHER_TYPE, packet)
            return
        }

        val queued = enqueuePendingLocked(key, packet, IPV4_ETHER_TYPE, io, now)
        if (!queued && pending[key]?.isNotEmpty() != true) return
        requestIpv4NeighborLocked(key, packet, nextHop, io, now)
    }

    private fun outboundIpv6Locked(packet: ByteArray, nextHop: ByteArray, io: NetworkPortIo, now: Long) {
        if (nextHop.size != 16) {
            io.logOnce(INVALID_OUTBOUND_LOG_KEY, "Dropped an IPv6 packet without a 16-byte next hop")
            return
        }
        val destination = packet.copyOfRange(24, 40)
        if (isIpv6Multicast(destination)) {
            val destinationMac = ipv6MulticastMac(destination)
            io.subscribe(MulticastConfig(destinationMac, 0L))
            io.send(destinationMac, IPV6_ETHER_TYPE, packet)
            return
        }

        val key = addressKey(nextHop)
        val cachedMac = cachedNeighborLocked(key, now)
        if (cachedMac != null) {
            io.send(cachedMac, IPV6_ETHER_TYPE, packet)
            return
        }

        val queued = enqueuePendingLocked(key, packet, IPV6_ETHER_TYPE, io, now)
        if (!queued && pending[key]?.isNotEmpty() != true) return
        requestIpv6NeighborLocked(key, packet, nextHop, io, now)
    }

    private fun requestIpv4NeighborLocked(
        key: String,
        packet: ByteArray,
        nextHop: ByteArray,
        io: NetworkPortIo,
        now: Long,
    ) {
        val previous = lastQueryAtMillis[key]
        if (previous != null && now >= previous && now - previous < IPV4_QUERY_INTERVAL_MILLIS) return
        val source = packet.copyOfRange(12, 16)
        io.logOnce(
            IPV4_NEIGHBOR_REQUEST_LOG_KEY,
            "Sending ARP request for IPv4 next hop ${ipv4Text(nextHop)}",
        )
        io.send(BROADCAST_MAC, ARP_ETHER_TYPE, buildArpRequest(config.mac, source, nextHop))
        lastQueryAtMillis[key] = now
    }

    private fun requestIpv6NeighborLocked(
        key: String,
        packet: ByteArray,
        nextHop: ByteArray,
        io: NetworkPortIo,
        now: Long,
    ) {
        val previous = lastQueryAtMillis[key]
        if (previous != null && now >= previous && now - previous < IPV6_QUERY_INTERVAL_MILLIS) return
        val source = packet.copyOfRange(8, 24)
        val solicitationDestination = solicitedNodeAddress(nextHop)
        val destinationMac = ipv6MulticastMac(solicitationDestination)
        io.logOnce(
            IPV6_NEIGHBOR_REQUEST_LOG_KEY,
            "Sending neighbor solicitation for IPv6 next hop ${ipv6Text(nextHop)}",
        )
        io.subscribe(MulticastConfig(destinationMac, 0L))
        io.send(
            destinationMac,
            IPV6_ETHER_TYPE,
            buildNeighborSolicitation(source, nextHop, config.mac),
        )
        lastQueryAtMillis[key] = now
    }

    private fun enqueuePendingLocked(
        key: String,
        packet: ByteArray,
        etherType: Int,
        io: NetworkPortIo,
        now: Long,
    ): Boolean {
        val globalLease = globalPendingBudget.tryAcquire(packet.size)
        if (globalLease == null) {
            io.logOnce(
                PENDING_BUDGET_LOG_KEY,
                "Dropped a packet waiting for neighbour resolution because the global packet budget is full",
            )
            return false
        }
        val networkLease = networkPendingBudget.tryAcquire(packet.size)
        if (networkLease == null) {
            globalLease.release()
            io.logOnce(
                PENDING_BUDGET_LOG_KEY,
                "Dropped a packet waiting for neighbour resolution because this network's packet budget is full",
            )
            return false
        }
        pending.getOrPut(key) { ArrayDeque() }.addLast(
            PendingPacket(
                packet = packet.copyOf(),
                etherType = etherType,
                io = io,
                globalLease = globalLease,
                networkLease = networkLease,
                enqueuedAtMillis = now,
            ),
        )
        return true
    }

    private fun cachedNeighborLocked(key: String, now: Long): Long? {
        val entry = neighbors[key] ?: return null
        if (entry.expiresAtMillis <= now) {
            neighbors.remove(key)
            return null
        }
        return entry.mac
    }

    private fun handleIpv4Locked(destMac: Long, packet: ByteArray, io: NetworkPortIo) {
        if (packet.size < 20 || (packet[0].toInt() ushr 4) != 4) {
            io.logOnce(INVALID_INBOUND_LOG_KEY, "Dropped an inbound IPv4 frame with an invalid header")
            return
        }
        if (isIpv4DestinationForPortLocked(destMac, packet, io)) {
            io.deliver(packet)
        }
    }

    private fun handleIpv6Locked(
        sourceMac: Long,
        destMac: Long,
        packet: ByteArray,
        io: NetworkPortIo,
        now: Long,
    ) {
        if (packet.size < 40 || (packet[0].toInt() ushr 4) != 6) {
            io.logOnce(INVALID_INBOUND_LOG_KEY, "Dropped an inbound IPv6 frame with an invalid header")
            return
        }
        val nextHeader = packet[6].toInt() and 0xff
        if (nextHeader == IPV6_NEXT_HEADER_ICMPV6 && packet.size >= 64) {
            when (packet[40].toInt() and 0xff) {
                ICMPV6_NEIGHBOR_SOLICITATION -> {
                    answerNeighborSolicitationLocked(sourceMac, packet, io)
                    return
                }
                ICMPV6_NEIGHBOR_ADVERTISEMENT -> {
                    learnNeighborAdvertisementLocked(sourceMac, packet, io, now)
                    return
                }
            }
        }
        if (isIpv6DestinationForPortLocked(destMac, packet, io)) {
            io.deliver(packet)
        }
    }

    private fun handleArpLocked(packet: ByteArray, io: NetworkPortIo, now: Long) {
        if (packet.size < 28 ||
            u16(packet, 0) != 1 ||
            u16(packet, 2) != IPV4_ETHER_TYPE ||
            packet[4].toInt() != 6 ||
            packet[5].toInt() != 4
        ) {
            return
        }
        val operation = u16(packet, 6)
        val senderMac = u48(packet, 8)
        val senderIp = u32(packet, 14)
        val targetIp = u32(packet, 24)

        if (operation == 2 && isUsableUnicastMac(senderMac) && isUsableIpv4Address(senderIp)) {
            val key = addressKey(u32Bytes(senderIp))
            if (canResolveNeighborLocked(key)) {
                io.logOnce(ARP_REPLY_LOG_KEY, "Received an ARP reply from ${ipv4Text(u32Bytes(senderIp))} over ZeroTier")
                resolveNeighborLocked(key, senderMac, now, io)
            }
        }

        if (operation != 1) return
        val local = localAddresses.ipv4[targetIp] ?: return
        if (!io.ownsAddress(local)) return
        if (!isUsableUnicastMac(senderMac)) return
        val reply = buildArpReply(config.mac, local, senderMac, u32Bytes(senderIp))
        io.send(senderMac, ARP_ETHER_TYPE, reply)
        io.logOnce(ARP_RESPONSE_LOG_KEY, "Answered an ARP request for ${ipv4Text(local)}")
    }

    private fun answerNeighborSolicitationLocked(sourceMac: Long, packet: ByteArray, io: NetworkPortIo) {
        val target = packet.copyOfRange(48, 64)
        val local = localAddresses.ipv6[addressKey(target)] ?: return
        if (!io.ownsAddress(local)) return
        val source = packet.copyOfRange(8, 24)
        val dad = source.all { it == 0.toByte() }
        val destination = if (dad) allNodesAddress() else source
        val destinationMac = if (dad) IPV6_ALL_NODES_MULTICAST else sourceMac
        if (!dad && !isUsableUnicastMac(destinationMac)) return
        val advertisement = buildNeighborAdvertisement(local, destination, target, config.mac, !dad)
        io.send(destinationMac, IPV6_ETHER_TYPE, advertisement)
        io.logOnce(NDP_RESPONSE_LOG_KEY, "Answered a neighbor solicitation for ${ipv6Text(local)}")
    }

    private fun learnNeighborAdvertisementLocked(
        sourceMac: Long,
        packet: ByteArray,
        io: NetworkPortIo,
        now: Long,
    ) {
        val target = packet.copyOfRange(48, 64)
        if (target.all { it == 0.toByte() } || isIpv6Multicast(target)) return
        val key = addressKey(target)
        if (isLocalAddressKey(key)) {
            io.logOnce(
                ADDRESS_CONFLICT_LOG_KEY,
                "Received a neighbor advertisement for a local IPv6 address",
            )
            return
        }
        if (!canResolveNeighborLocked(key)) return

        var targetMac = sourceMac
        var offset = 64
        while (offset + 2 <= packet.size) {
            val type = packet[offset].toInt() and 0xff
            val optionLength = (packet[offset + 1].toInt() and 0xff) * 8
            if (optionLength == 0 || offset + optionLength > packet.size) break
            if (type == NEIGHBOR_OPTION_TARGET_LINK_LAYER_ADDRESS && optionLength >= 8) {
                targetMac = u48(packet, offset + 2)
                break
            }
            offset += optionLength
        }
        if (!isUsableUnicastMac(targetMac)) return
        resolveNeighborLocked(key, targetMac, now, io)
    }

    /**
     * A neighbour mapping is accepted only for a query this port actually
     * issued. IPv4 data frames are never used to infer a MAC address, so a
     * routed source cannot move an on-link gateway. Route gateways additionally
     * require a recorded outstanding query.
     */
    private fun canResolveNeighborLocked(key: String): Boolean =
        pending.containsKey(key) &&
            (key !in gatewayNeighborKeys || lastQueryAtMillis.containsKey(key))

    private fun resolveNeighborLocked(key: String, mac: Long, now: Long, io: NetworkPortIo) {
        val queuedPackets = pending.remove(key) ?: return
        lastQueryAtMillis.remove(key)
        if (!isUsableUnicastMac(mac) || isLocalAddressKey(key)) {
            releasePendingLocked(queuedPackets)
            return
        }
        rememberNeighborLocked(key, mac, now)
        val queuedCount = queuedPackets.size
        while (queuedPackets.isNotEmpty()) {
            val pendingPacket = queuedPackets.removeFirst()
            try {
                if (!closed && isCurrentEpoch(pendingPacket.io)) {
                    pendingPacket.io.send(mac, pendingPacket.etherType, pendingPacket.packet)
                }
            } catch (_: Exception) {
                // A stale or failing view must not retain the remaining leases.
            } finally {
                pendingPacket.globalLease.release()
                pendingPacket.networkLease.release()
            }
        }
        io.logOnce(
            NEIGHBOR_RESOLVED_LOG_KEY,
            "Resolved a link-layer neighbour; forwarded $queuedCount queued packet(s)",
        )
    }

    private fun rememberNeighborLocked(key: String, mac: Long, now: Long) {
        if (isLocalAddressKey(key)) return
        neighbors.remove(key)
        neighbors[key] = NeighborEntry(mac, now + NEIGHBOR_TTL_MILLIS)
        while (neighbors.size > MAX_NEIGHBOR_ENTRIES) {
            val eldest = neighbors.entries.iterator()
            if (!eldest.hasNext()) break
            eldest.next()
            eldest.remove()
        }
    }

    private fun isIpv4DestinationForPortLocked(destMac: Long, packet: ByteArray, io: NetworkPortIo): Boolean {
        val destination = u32(packet, 16)
        if (destination == IPV4_BROADCAST || destination in localAddresses.ipv4Broadcasts) return true
        if (isIpv4Multicast(destination)) return true
        if (destMac == BROADCAST_MAC) return true
        if (destMac != config.mac) return false
        val local = localAddresses.ipv4[destination] ?: return false
        return io.ownsAddress(local)
    }

    private fun isIpv6DestinationForPortLocked(destMac: Long, packet: ByteArray, io: NetworkPortIo): Boolean {
        val destination = packet.copyOfRange(24, 40)
        if (isIpv6Multicast(destination)) return true
        if (destMac == BROADCAST_MAC) return true
        if (destMac != config.mac) return false
        val local = localAddresses.ipv6[addressKey(destination)] ?: return false
        return io.ownsAddress(local)
    }

    private fun pruneLocked(now: Long) {
        val neighborEntries = neighbors.entries.iterator()
        while (neighborEntries.hasNext()) {
            if (neighborEntries.next().value.expiresAtMillis <= now) {
                neighborEntries.remove()
            }
        }

        val pendingEntries = pending.entries.iterator()
        while (pendingEntries.hasNext()) {
            val pendingEntry = pendingEntries.next()
            val key = pendingEntry.key
            val packets = pendingEntry.value.iterator()
            while (packets.hasNext()) {
                val pendingPacket = packets.next()
                if (now - pendingPacket.enqueuedAtMillis >= PENDING_LIFETIME_MILLIS ||
                    !isCurrentEpoch(pendingPacket.io)
                ) {
                    packets.remove()
                    pendingPacket.globalLease.release()
                    pendingPacket.networkLease.release()
                }
            }
            if (pendingEntry.value.isEmpty()) {
                pendingEntries.remove()
                lastQueryAtMillis.remove(key)
            }
        }

        val queries = lastQueryAtMillis.entries.iterator()
        while (queries.hasNext()) {
            if (!pending.containsKey(queries.next().key)) {
                queries.remove()
            }
        }
    }

    private fun releasePendingLocked(packets: ArrayDeque<PendingPacket>) {
        while (packets.isNotEmpty()) {
            val pendingPacket = packets.removeFirst()
            pendingPacket.globalLease.release()
            pendingPacket.networkLease.release()
        }
    }

    private fun releaseAllPendingLocked() {
        for (packets in pending.values) {
            releasePendingLocked(packets)
        }
        pending.clear()
    }

    private fun isLocalAddressKey(key: String): Boolean = localAddresses.keys.contains(key)

    private fun isCurrentEpoch(io: NetworkPortIo): Boolean =
        runCatching { io.isCurrent() }.getOrDefault(false)
}

/**
 * The installed view of the parent VPN service for one port.
 *
 * Implementations validate their generation and port before emitting a frame or
 * a packet; a stale view is expected to drop work silently.
 */
internal interface NetworkPortIo {
    fun send(destinationMac: Long, etherType: Int, packet: ByteArray)

    fun deliver(packet: ByteArray)

    fun subscribe(group: MulticastConfig)

    fun ownsAddress(address: ByteArray): Boolean

    fun logOnce(key: String, message: String)

    /**
     * Whether this view can still emit work. The default keeps test doubles and
     * single-view callers simple; the service overrides it to reject packets
     * queued under a superseded TUN epoch.
     */
    fun isCurrent(): Boolean = true
}

private class LocalAddresses(
    val ipv4: Map<Long, ByteArray>,
    val ipv6: Map<String, ByteArray>,
    val keys: Set<String>,
    val ipv4Broadcasts: Set<Long>,
)

private fun parseLocalAddresses(addresses: List<AddressConfig>): LocalAddresses {
    val ipv4 = LinkedHashMap<Long, ByteArray>()
    val ipv6 = LinkedHashMap<String, ByteArray>()
    val keys = HashSet<String>()
    val ipv4Broadcasts = HashSet<Long>()
    for (address in addresses) {
        val bytes = parseAddress(address.address) ?: continue
        when (bytes.size) {
            4 -> {
                val value = u32(bytes, 0)
                ipv4[value] = bytes
                keys.add(addressKey(bytes))
                val prefix = address.prefix.coerceIn(0, 32)
                if (prefix in 1..30) {
                    val broadcast = value or (0xffffffffL ushr prefix)
                    if (broadcast != 0xffffffffL) ipv4Broadcasts.add(broadcast)
                }
            }
            16 -> {
                ipv6[addressKey(bytes)] = bytes
                keys.add(addressKey(bytes))
            }
        }
    }
    return LocalAddresses(ipv4, ipv6, keys, ipv4Broadcasts)
}

private fun parseAddress(text: String): ByteArray? = IpAddress.parse(text)?.toByteArray()

private fun addressKey(address: ByteArray): String {
    val digits = "0123456789abcdef"
    val builder = StringBuilder(address.size * 2)
    for (byte in address) {
        val value = byte.toInt() and 0xff
        builder.append(digits[value ushr 4])
        builder.append(digits[value and 0x0f])
    }
    return builder.toString()
}

private fun isIpv4Multicast(address: Long): Boolean = (address and 0xf0000000L) == 0xe0000000L

private fun isUsableIpv4Address(address: Long): Boolean =
    address != 0L && address != 0xffffffffL && !isIpv4Multicast(address)

private fun isIpv6Multicast(address: ByteArray): Boolean =
    address.isNotEmpty() && (address[0].toInt() and 0xff) == 0xff

private fun isUsableUnicastMac(mac: Long): Boolean =
    mac != 0L && mac != NetworkPort.BROADCAST_MAC && (mac and 0x010000000000L) == 0L

private fun ipv4MulticastMac(address: Long): Long =
    0x01005e000000L or
        (((address ushr 16) and 0x7f) shl 16) or
        (((address ushr 8) and 0xff) shl 8) or
        (address and 0xff)

private fun ipv6MulticastMac(address: ByteArray): Long =
    0x333300000000L or
        ((address[12].toLong() and 0xff) shl 24) or
        ((address[13].toLong() and 0xff) shl 16) or
        ((address[14].toLong() and 0xff) shl 8) or
        (address[15].toLong() and 0xff)

private fun solicitedNodeAddress(target: ByteArray): ByteArray = ByteArray(16).apply {
    this[0] = 0xff.toByte()
    this[1] = 0x02
    this[11] = 0x01
    this[12] = 0xff.toByte()
    target.copyInto(this, 13, 13, 16)
}

private fun allNodesAddress(): ByteArray = ByteArray(16).apply {
    this[0] = 0xff.toByte()
    this[1] = 0x02
    this[15] = 1
}

private fun buildArpRequest(sourceMac: Long, sourceIp: ByteArray, targetIp: ByteArray): ByteArray =
    ByteBuffer.allocate(28).order(ByteOrder.BIG_ENDIAN).apply {
        putShort(1)
        putShort(NetworkPort.IPV4_ETHER_TYPE.toShort())
        put(6)
        put(4)
        putShort(1)
        put(macBytes(sourceMac))
        put(sourceIp)
        put(ByteArray(6))
        put(targetIp)
    }.array()

private fun buildArpReply(
    sourceMac: Long,
    sourceIp: ByteArray,
    destinationMac: Long,
    destinationIp: ByteArray,
): ByteArray =
    ByteBuffer.allocate(28).order(ByteOrder.BIG_ENDIAN).apply {
        putShort(1)
        putShort(NetworkPort.IPV4_ETHER_TYPE.toShort())
        put(6)
        put(4)
        putShort(2)
        put(macBytes(sourceMac))
        put(sourceIp)
        put(macBytes(destinationMac))
        put(destinationIp)
    }.array()

private fun buildNeighborSolicitation(source: ByteArray, target: ByteArray, sourceMac: Long): ByteArray {
    val destination = solicitedNodeAddress(target)
    val unspecifiedSource = source.all { it == 0.toByte() }
    val icmp = ByteBuffer.allocate(if (unspecifiedSource) 24 else 32).order(ByteOrder.BIG_ENDIAN).apply {
        put(135.toByte())
        put(0)
        putShort(0)
        putInt(0)
        put(target)
        if (!unspecifiedSource) {
            put(1)
            put(1)
            put(macBytes(sourceMac))
        }
    }.array()
    setIcmpv6Checksum(icmp, source, destination)
    return buildIpv6Packet(source, destination, icmp)
}

private fun buildNeighborAdvertisement(
    source: ByteArray,
    destination: ByteArray,
    target: ByteArray,
    sourceMac: Long,
    solicited: Boolean,
): ByteArray {
    val icmp = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN).apply {
        put(136.toByte())
        put(0)
        putShort(0)
        putInt((if (solicited) 0x40000000 else 0) or 0x20000000)
        put(target)
        put(2)
        put(1)
        put(macBytes(sourceMac))
    }.array()
    setIcmpv6Checksum(icmp, source, destination)
    return buildIpv6Packet(source, destination, icmp)
}

private fun buildIpv6Packet(source: ByteArray, destination: ByteArray, payload: ByteArray): ByteArray =
    ByteBuffer.allocate(40 + payload.size).order(ByteOrder.BIG_ENDIAN).apply {
        putInt(0x60000000)
        putShort(payload.size.toShort())
        put(58)
        put(255.toByte())
        put(source)
        put(destination)
        put(payload)
    }.array()

private fun setIcmpv6Checksum(icmp: ByteArray, source: ByteArray, destination: ByteArray) {
    var sum = 0L
    fun addWords(bytes: ByteArray) {
        var index = 0
        while (index + 1 < bytes.size) {
            sum += ((bytes[index].toInt() and 0xff) shl 8) or (bytes[index + 1].toInt() and 0xff)
            index += 2
        }
        if (index < bytes.size) sum += (bytes[index].toInt() and 0xff) shl 8
    }
    addWords(source)
    addWords(destination)
    sum += icmp.size.toLong()
    sum += 58
    addWords(icmp)
    while (sum ushr 16 != 0L) sum = (sum and 0xffff) + (sum ushr 16)
    val checksum = sum.inv().toInt() and 0xffff
    icmp[2] = (checksum ushr 8).toByte()
    icmp[3] = checksum.toByte()
}

private fun u16(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)

private fun u32(bytes: ByteArray, offset: Int): Long =
    ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL

private fun u32Bytes(value: Long): ByteArray =
    ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(value.toInt()).array()

private fun u48(bytes: ByteArray, offset: Int): Long =
    (0 until 6).fold(0L) { value, index -> (value shl 8) or (bytes[offset + index].toLong() and 0xff) }

private fun macBytes(mac: Long): ByteArray =
    ByteArray(6) { index -> (mac ushr ((5 - index) * 8)).toByte() }

private fun ipv4Text(address: ByteArray): String =
    runCatching { InetAddress.getByAddress(address).hostAddress }.getOrDefault("unknown")

private fun ipv6Text(address: ByteArray): String =
    runCatching { InetAddress.getByAddress(address).hostAddress }.getOrDefault("unknown")
