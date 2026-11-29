package nova.lunavane.vpn

import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkPortTest {
    private val macA = 0x02000000000aL
    private val macB = 0x02000000000bL
    private val remoteMac = 0x020000000009L

    @Test
    fun outboundQueuesUntilArpResolutionAndUsesTheOriginalIo() {
        val clock = AtomicLong(1_000)
        val global = PacketWorkBudget(maxItems = 16, maxBytes = 100_000)
        val port = NetworkPort(config(macA), global) { clock.get() }
        val io1 = RecordingIo { it.contentEquals(ipv4Bytes("10.0.0.2")) }
        val io2 = RecordingIo { it.contentEquals(ipv4Bytes("10.0.0.2")) }
        val packet = ipv4Packet("10.0.0.2", "10.0.0.9")
        val nextHop = ipv4Bytes("10.0.0.1")

        port.outbound(packet, nextHop, io1)

        assertEquals(1, io1.sends.size)
        val request = io1.sends.single()
        assertEquals(NetworkPort.ARP_ETHER_TYPE, request.etherType)
        assertEquals(NetworkPort.BROADCAST_MAC, request.destinationMac)
        assertEquals(u32(nextHop, 0), u32(request.packet, 24))
        assertEquals(u32(ipv4Bytes("10.0.0.2"), 0), u32(request.packet, 14))
        assertEquals(1, global.inFlightItems)

        port.inbound(
            remoteMac,
            macA,
            NetworkPort.ARP_ETHER_TYPE,
            arpPacket(2, remoteMac, "10.0.0.1", macA, "10.0.0.2"),
            io2,
        )

        assertEquals(0, io2.sends.size)
        assertEquals(2, io1.sends.size)
        val queuedFrame = io1.sends[1]
        assertEquals(NetworkPort.IPV4_ETHER_TYPE, queuedFrame.etherType)
        assertEquals(remoteMac, queuedFrame.destinationMac)
        assertTrue(queuedFrame.packet.contentEquals(packet))
        assertEquals(0, global.inFlightItems)

        port.outbound(packet, nextHop, io1)
        assertEquals(3, io1.sends.size)
        assertEquals(remoteMac, io1.sends.last().destinationMac)
        assertEquals(0, global.inFlightItems)
    }

    @Test
    fun repeatedQueriesToTheSameNeighborAreRateLimited() {
        val clock = AtomicLong(1_000)
        val global = PacketWorkBudget(maxItems = 16, maxBytes = 100_000)
        val port = NetworkPort(config(macA), global) { clock.get() }
        val io = RecordingIo { true }
        val packet = ipv4Packet("10.0.0.2", "10.0.0.9")
        val nextHop = ipv4Bytes("10.0.0.1")

        port.outbound(packet, nextHop, io)
        port.outbound(packet, nextHop, io)
        assertEquals(1, arpRequestCount(io))
        assertEquals(2, global.inFlightItems)

        clock.addAndGet(NetworkPort.IPV4_QUERY_INTERVAL_MILLIS - 1)
        port.outbound(packet, nextHop, io)
        assertEquals(1, arpRequestCount(io))

        clock.addAndGet(1)
        port.outbound(packet, nextHop, io)
        assertEquals(2, arpRequestCount(io))
        assertEquals(4, global.inFlightItems)

        port.inbound(
            remoteMac,
            macA,
            NetworkPort.ARP_ETHER_TYPE,
            arpPacket(2, remoteMac, "10.0.0.1", macA, "10.0.0.2"),
            io,
        )
        assertEquals(0, global.inFlightItems)
        assertEquals(4, io.sends.count { it.etherType == NetworkPort.IPV4_ETHER_TYPE })
    }

    @Test
    fun globalAndNetworkBudgetsAreBothEnforcedAndReleasedOnClose() {
        val global = PacketWorkBudget(maxItems = 8, maxBytes = 1_000_000)
        val portA = NetworkPort(config(macA), global) { 0L }
        val ioA = RecordingIo { true }
        repeat(10) { index ->
            val address = "10.0.1.${index + 1}"
            portA.outbound(ipv4Packet("10.0.0.2", address), ipv4Bytes(address), ioA)
        }
        assertEquals(8, global.inFlightItems)
        portA.close()
        assertEquals(0, global.inFlightItems)

        val global2 = PacketWorkBudget(maxItems = 10_000, maxBytes = 10_000_000)
        val portB = NetworkPort(config(macB), global2) { 0L }
        val ioB = RecordingIo { true }
        repeat(NetworkPort.MAX_NETWORK_PENDING_PACKETS + 10) { index ->
            val address = "10.1.${(index / 256) and 0xff}.${index and 0xff}"
            portB.outbound(ipv4Packet("10.0.0.2", address), ipv4Bytes(address), ioB)
        }
        assertEquals(NetworkPort.MAX_NETWORK_PENDING_PACKETS, global2.inFlightItems)

        // IPv4 and IPv6 share the same network-level pending budget.
        portB.outbound(ipv6Packet("fd00::2", "fd00::9"), ipv6Bytes("fd00::1"), ioB)
        assertEquals(NetworkPort.MAX_NETWORK_PENDING_PACKETS, global2.inFlightItems)

        portB.close()
        assertEquals(0, global2.inFlightItems)
    }

    @Test
    fun reusedAddressesRemainIsolatedBetweenPorts() {
        val routes = listOf(RouteConfig("0.0.0.0", 0, "10.0.0.1"))
        val global = PacketWorkBudget(maxItems = 64, maxBytes = 1_000_000)
        val portA = NetworkPort(
            config(macA, addresses = listOf(AddressConfig("10.0.0.2", 24)), routes = routes),
            global,
        ) { 1_000L }
        val portB = NetworkPort(
            config(macB, addresses = listOf(AddressConfig("10.0.0.2", 24)), routes = routes),
            global,
        ) { 1_000L }
        val ioA = RecordingIo { it.contentEquals(ipv4Bytes("10.0.0.2")) }
        val ioB = RecordingIo { false }
        val packet = ipv4Packet("10.0.0.2", "10.0.0.9")
        val gateway = ipv4Bytes("10.0.0.1")

        portA.outbound(packet, gateway, ioA)
        portA.inbound(
            remoteMac,
            macA,
            NetworkPort.ARP_ETHER_TYPE,
            arpPacket(2, remoteMac, "10.0.0.1", macA, "10.0.0.2"),
            ioA,
        )
        assertEquals(0, global.inFlightItems)

        // The same IPv4 address in another network has its own cache and query.
        portB.outbound(packet, gateway, ioB)
        assertEquals(1, arpRequestCount(ioB))
        assertEquals(1, global.inFlightItems)

        val remoteB = 0x02000000000cL
        portB.inbound(
            remoteB,
            macB,
            NetworkPort.ARP_ETHER_TYPE,
            arpPacket(2, remoteB, "10.0.0.1", macB, "10.0.0.2"),
            ioB,
        )
        assertEquals(0, global.inFlightItems)
        assertTrue(ioA.sends.filter { it.etherType == NetworkPort.IPV4_ETHER_TYPE }.all {
            it.destinationMac == remoteMac
        })

        // An unsolicited reply for A's gateway does not overwrite A's cache.
        val attackerMac = 0x02000000000dL
        portA.inbound(
            attackerMac,
            macA,
            NetworkPort.ARP_ETHER_TYPE,
            arpPacket(2, attackerMac, "10.0.0.1", macA, "10.0.0.2"),
            ioA,
        )
        portA.outbound(packet, gateway, ioA)
        assertEquals(remoteMac, ioA.sends.last().destinationMac)

        // ARP/NDP replies and payload delivery require the merged view to own
        // the address and the address to belong to this port.
        val request = arpPacket(1, remoteMac, "10.0.0.9", 0L, "10.0.0.2")
        portA.inbound(remoteMac, NetworkPort.BROADCAST_MAC, NetworkPort.ARP_ETHER_TYPE, request, ioA)
        assertEquals(1, arpReplyCount(ioA))
        portB.inbound(remoteMac, NetworkPort.BROADCAST_MAC, NetworkPort.ARP_ETHER_TYPE, request, ioB)
        assertEquals(0, arpReplyCount(ioB))

        val inboundData = ipv4Packet("10.0.0.9", "10.0.0.2")
        portA.inbound(remoteMac, macA, NetworkPort.IPV4_ETHER_TYPE, inboundData, ioA)
        assertEquals(1, ioA.delivered.size)
        portB.inbound(remoteMac, macB, NetworkPort.IPV4_ETHER_TYPE, inboundData, ioB)
        assertEquals(0, ioB.delivered.size)
    }

    @Test
    fun closingAReplacedPortReleasesPendingWorkAndRejectsFurtherFrames() {
        val global = PacketWorkBudget(maxItems = 2, maxBytes = 100_000)
        val oldPort = NetworkPort(
            config(macA, addresses = listOf(AddressConfig("10.0.0.2", 24))),
            global,
        ) { 1_000L }
        val oldIo = RecordingIo { it.contentEquals(ipv4Bytes("10.0.0.2")) }
        val packet = ipv4Packet("10.0.0.2", "10.0.0.9")

        oldPort.outbound(packet, ipv4Bytes("10.0.0.1"), oldIo)
        assertEquals(1, global.inFlightItems)
        val sendsBeforeClose = oldIo.sends.size

        oldPort.close()
        oldPort.close()
        assertEquals(0, global.inFlightItems)

        oldPort.outbound(packet, ipv4Bytes("10.0.0.1"), oldIo)
        oldPort.inbound(
            remoteMac,
            macA,
            NetworkPort.ARP_ETHER_TYPE,
            arpPacket(2, remoteMac, "10.0.0.1", macA, "10.0.0.2"),
            oldIo,
        )
        oldPort.inbound(remoteMac, macA, NetworkPort.IPV4_ETHER_TYPE, ipv4Packet("10.0.0.9", "10.0.0.2"), oldIo)
        assertEquals(sendsBeforeClose, oldIo.sends.size)
        assertEquals(0, oldIo.delivered.size)

        val newPort = NetworkPort(
            config(macB, addresses = listOf(AddressConfig("10.0.0.3", 24))),
            global,
        ) { 1_000L }
        val newIo = RecordingIo { it.contentEquals(ipv4Bytes("10.0.0.3")) }
        newPort.outbound(ipv4Packet("10.0.0.3", "10.0.0.9"), ipv4Bytes("10.0.0.1"), newIo)
        assertEquals(1, global.inFlightItems)
        newPort.inbound(remoteMac, macB, NetworkPort.IPV4_ETHER_TYPE, ipv4Packet("10.0.0.9", "10.0.0.3"), newIo)
        assertEquals(1, newIo.delivered.size)

        newPort.close()
        assertEquals(0, global.inFlightItems)
    }

    @Test
    fun expiredPendingAndNeighborEntriesReleaseResources() {
        val clock = AtomicLong(1_000)
        val global = PacketWorkBudget(maxItems = 4, maxBytes = 100_000)
        val port = NetworkPort(config(macA), global) { clock.get() }
        val io = RecordingIo { it.contentEquals(ipv4Bytes("10.0.0.2")) }
        val packet = ipv4Packet("10.0.0.2", "10.0.0.9")
        val nextHop = ipv4Bytes("10.0.0.1")

        port.outbound(packet, nextHop, io)
        assertEquals(1, global.inFlightItems)
        clock.addAndGet(NetworkPort.PENDING_LIFETIME_MILLIS)
        port.outbound(ipv4Packet("10.0.0.2", "224.0.0.1"), ipv4Bytes("224.0.0.1"), io)
        assertEquals(0, global.inFlightItems)

        port.outbound(packet, nextHop, io)
        port.inbound(
            remoteMac,
            macA,
            NetworkPort.ARP_ETHER_TYPE,
            arpPacket(2, remoteMac, "10.0.0.1", macA, "10.0.0.2"),
            io,
        )
        val queriesBeforeExpiry = arpRequestCount(io)
        port.outbound(packet, nextHop, io)
        assertEquals(queriesBeforeExpiry, arpRequestCount(io))

        clock.addAndGet(NetworkPort.NEIGHBOR_TTL_MILLIS)
        port.outbound(packet, nextHop, io)
        assertEquals(queriesBeforeExpiry + 1, arpRequestCount(io))

        port.close()
        assertEquals(0, global.inFlightItems)
    }

    @Test
    fun expirePendingReleasesExpiredAndStaleEpochPackets() {
        val clock = AtomicLong(1_000)
        val global = PacketWorkBudget(maxItems = 8, maxBytes = 100_000)
        val port = NetworkPort(config(macA), global) { clock.get() }
        val io = RecordingIo { true }
        val packet = ipv4Packet("10.0.0.2", "10.0.0.9")
        val nextHop = ipv4Bytes("10.0.0.1")

        port.outbound(packet, nextHop, io)
        assertEquals(1, global.inFlightItems)

        // A periodic refresh before the lifetime expires keeps the packet.
        port.expirePending()
        assertEquals(1, global.inFlightItems)

        clock.addAndGet(NetworkPort.PENDING_LIFETIME_MILLIS)
        port.expirePending()
        assertEquals(0, global.inFlightItems)

        // A superseded TUN epoch is dropped on refresh without waiting for TTL.
        val staleIo = RecordingIo { true }
        port.outbound(packet, nextHop, staleIo)
        assertEquals(1, global.inFlightItems)
        staleIo.current = false
        port.expirePending()
        assertEquals(0, global.inFlightItems)

        val staleSends = staleIo.sends.size
        port.inbound(
            remoteMac,
            macA,
            NetworkPort.ARP_ETHER_TYPE,
            arpPacket(2, remoteMac, "10.0.0.1", macA, "10.0.0.2"),
            io,
        )
        assertEquals(staleSends, staleIo.sends.size)
    }

    @Test
    fun inboundResponsesAndDeliveryAreLimitedToEnabledLocalAddresses() {
        val global = PacketWorkBudget(maxItems = 16, maxBytes = 100_000)
        val portConfig = config(
            macA,
            addresses = listOf(
                AddressConfig("10.0.0.2", 24),
                AddressConfig("fd00::2", 64),
            ),
        )
        val port = NetworkPort(portConfig, global) { 5_000L }
        val localAddresses = setOf(hex(ipv4Bytes("10.0.0.2")), hex(ipv6Bytes("fd00::2")))
        val io = RecordingIo { hex(it) in localAddresses }

        port.inbound(
            remoteMac,
            NetworkPort.BROADCAST_MAC,
            NetworkPort.ARP_ETHER_TYPE,
            arpPacket(1, remoteMac, "10.0.0.9", 0L, "10.0.0.2"),
            io,
        )
        assertEquals(1, io.sends.size)
        val arpReply = io.sends.single()
        assertEquals(NetworkPort.ARP_ETHER_TYPE, arpReply.etherType)
        assertEquals(remoteMac, arpReply.destinationMac)
        assertEquals(2, u16(arpReply.packet, 6))
        assertEquals(u32(ipv4Bytes("10.0.0.2"), 0), u32(arpReply.packet, 14))

        // The installed view may own an address that this port does not.
        val broadIo = RecordingIo { true }
        port.inbound(
            remoteMac,
            NetworkPort.BROADCAST_MAC,
            NetworkPort.ARP_ETHER_TYPE,
            arpPacket(1, remoteMac, "10.0.0.9", 0L, "10.0.0.5"),
            broadIo,
        )
        assertEquals(0, broadIo.sends.size)

        // A duplicate address disabled by the merged view is not answered.
        val disabledIo = RecordingIo { false }
        port.inbound(
            remoteMac,
            NetworkPort.BROADCAST_MAC,
            NetworkPort.ARP_ETHER_TYPE,
            arpPacket(1, remoteMac, "10.0.0.9", 0L, "10.0.0.2"),
            disabledIo,
        )
        assertEquals(0, disabledIo.sends.size)

        port.inbound(
            remoteMac,
            macA,
            NetworkPort.IPV6_ETHER_TYPE,
            neighborSolicitation("fd00::1", "fd00::2", remoteMac),
            io,
        )
        val solicitedAdvertisement = io.sends.last()
        assertEquals(NetworkPort.IPV6_ETHER_TYPE, solicitedAdvertisement.etherType)
        assertEquals(remoteMac, solicitedAdvertisement.destinationMac)
        assertEquals(136, solicitedAdvertisement.packet[40].toInt() and 0xff)
        assertEquals(0x60000000L, u32(solicitedAdvertisement.packet, 44))
        assertTrue(
            solicitedAdvertisement.packet.copyOfRange(48, 64).contentEquals(ipv6Bytes("fd00::2")),
        )

        port.inbound(
            remoteMac,
            NetworkPort.BROADCAST_MAC,
            NetworkPort.IPV6_ETHER_TYPE,
            neighborSolicitation("::", "fd00::2", null),
            io,
        )
        val dadAdvertisement = io.sends.last()
        assertEquals(0x333300000001L, dadAdvertisement.destinationMac)
        assertEquals(0x20000000L, u32(dadAdvertisement.packet, 44))
        assertTrue(dadAdvertisement.packet.copyOfRange(24, 40).contentEquals(ipv6Bytes("ff02::1")))

        port.inbound(remoteMac, macA, NetworkPort.IPV4_ETHER_TYPE, ipv4Packet("10.0.0.9", "10.0.0.2"), io)
        assertEquals(1, io.delivered.size)
        port.inbound(remoteMac, macA, NetworkPort.IPV4_ETHER_TYPE, ipv4Packet("10.0.0.9", "10.0.0.5"), io)
        assertEquals(1, io.delivered.size)
        port.inbound(remoteMac, macA, NetworkPort.IPV4_ETHER_TYPE, ipv4Packet("10.0.0.9", "255.255.255.255"), io)
        assertEquals(2, io.delivered.size)
        port.inbound(remoteMac, macA, NetworkPort.IPV4_ETHER_TYPE, ipv4Packet("10.0.0.9", "10.0.0.255"), io)
        assertEquals(3, io.delivered.size)
        port.inbound(remoteMac, macA, NetworkPort.IPV6_ETHER_TYPE, ipv6Packet("fd00::1", "ff02::1"), io)
        assertEquals(4, io.delivered.size)
        port.inbound(remoteMac, macA, NetworkPort.IPV6_ETHER_TYPE, ipv6Packet("fd00::1", "fd00::2"), io)
        assertEquals(5, io.delivered.size)
        port.inbound(remoteMac, macB, NetworkPort.IPV6_ETHER_TYPE, ipv6Packet("fd00::1", "fd00::2"), io)
        assertEquals(5, io.delivered.size)

        val disabledDelivery = RecordingIo { false }
        port.inbound(remoteMac, macA, NetworkPort.IPV6_ETHER_TYPE, ipv6Packet("fd00::1", "fd00::2"), disabledDelivery)
        assertEquals(0, disabledDelivery.delivered.size)
    }

    @Test
    fun dataFramesAndUnsolicitedArpDoNotOverwriteTheRouteGateway() {
        val clock = AtomicLong(7_000)
        val global = PacketWorkBudget(maxItems = 8, maxBytes = 100_000)
        val port = NetworkPort(
            config(macA, routes = listOf(RouteConfig("0.0.0.0", 0, "10.0.0.1"))),
            global,
        ) { clock.get() }
        val io = RecordingIo { it.contentEquals(ipv4Bytes("10.0.0.2")) }
        val packet = ipv4Packet("10.0.0.2", "10.0.0.9")
        val gateway = ipv4Bytes("10.0.0.1")

        // A routed frame whose source claims the gateway address is not learned.
        port.inbound(remoteMac, macA, NetworkPort.IPV4_ETHER_TYPE, ipv4Packet("10.0.0.1", "10.0.0.2"), io)
        port.outbound(packet, gateway, io)
        assertEquals(1, arpRequestCount(io))

        val legitimateMac = 0x020000000010L
        port.inbound(
            legitimateMac,
            macA,
            NetworkPort.ARP_ETHER_TYPE,
            arpPacket(2, legitimateMac, "10.0.0.1", macA, "10.0.0.2"),
            io,
        )
        assertEquals(0, global.inFlightItems)
        val sendsAfterResolution = io.sends.size

        // With no outstanding query, an unsolicited reply cannot move the cache.
        val attackerMac = 0x0200000000badL
        port.inbound(
            attackerMac,
            macA,
            NetworkPort.ARP_ETHER_TYPE,
            arpPacket(2, attackerMac, "10.0.0.1", macA, "10.0.0.2"),
            io,
        )
        port.outbound(packet, gateway, io)
        assertEquals(sendsAfterResolution + 1, io.sends.size)
        assertEquals(legitimateMac, io.sends.last().destinationMac)
        assertEquals(1, arpRequestCount(io))
    }

    @Test
    fun outboundIpv6SolicitsAndResolvesTheNeighbor() {
        val clock = AtomicLong(1_000)
        val global = PacketWorkBudget(maxItems = 8, maxBytes = 100_000)
        val port = NetworkPort(
            config(macA, addresses = listOf(AddressConfig("fd00::2", 64))),
            global,
        ) { clock.get() }
        val io1 = RecordingIo { it.contentEquals(ipv6Bytes("fd00::2")) }
        val io2 = RecordingIo { it.contentEquals(ipv6Bytes("fd00::2")) }
        val packet = ipv6Packet("fd00::2", "fd00::9")
        val nextHop = ipv6Bytes("fd00::1")

        port.outbound(packet, nextHop, io1)

        assertEquals(1, io1.sends.size)
        val solicitation = io1.sends.single()
        val solicitedNodeMac = ipv6MulticastMac(solicitedNode(nextHop))
        assertEquals(NetworkPort.IPV6_ETHER_TYPE, solicitation.etherType)
        assertEquals(solicitedNodeMac, solicitation.destinationMac)
        assertEquals(135, solicitation.packet[40].toInt() and 0xff)
        assertTrue(solicitation.packet.copyOfRange(48, 64).contentEquals(nextHop))
        assertTrue(io1.subscriptions.any { it.mac == solicitedNodeMac })
        assertEquals(1, global.inFlightItems)

        port.inbound(
            remoteMac,
            macA,
            NetworkPort.IPV6_ETHER_TYPE,
            neighborAdvertisement("fe80::1", "fd00::1", remoteMac),
            io2,
        )

        assertEquals(0, io2.sends.size)
        assertEquals(2, io1.sends.size)
        assertEquals(NetworkPort.IPV6_ETHER_TYPE, io1.sends[1].etherType)
        assertEquals(remoteMac, io1.sends[1].destinationMac)
        assertTrue(io1.sends[1].packet.contentEquals(packet))
        assertEquals(0, global.inFlightItems)
    }

    @Test
    fun multicastAndBroadcastFramesAreSentDirectly() {
        val port = NetworkPort(config(macA), PacketWorkBudget(maxItems = 8, maxBytes = 100_000)) { 0L }
        val io = RecordingIo()

        port.outbound(ipv4Packet("10.0.0.2", "224.0.0.251"), ipv4Bytes("224.0.0.251"), io)
        assertEquals(1, io.sends.size)
        assertEquals(0x01005e0000fbL, io.sends[0].destinationMac)
        assertEquals(1, io.subscriptions.size)

        port.outbound(ipv4Packet("10.0.0.2", "255.255.255.255"), ipv4Bytes("255.255.255.255"), io)
        assertEquals(2, io.sends.size)
        assertEquals(NetworkPort.BROADCAST_MAC, io.sends[1].destinationMac)

        // A directed broadcast of one of this port's subnets is also sent directly.
        port.outbound(ipv4Packet("10.0.0.2", "10.0.0.255"), ipv4Bytes("10.0.0.255"), io)
        assertEquals(3, io.sends.size)
        assertEquals(NetworkPort.BROADCAST_MAC, io.sends[2].destinationMac)

        port.outbound(ipv6Packet("fd00::2", "ff02::fb"), ipv6Bytes("ff02::fb"), io)
        assertEquals(4, io.sends.size)
        assertEquals(0x3333000000fbL, io.sends[3].destinationMac)
        assertEquals(2, io.subscriptions.size)
    }

    @Test
    fun concurrentOutboundCallsShareOneQueryAndReleaseAllLeases() {
        val global = PacketWorkBudget(maxItems = 256, maxBytes = 1_000_000)
        val port = NetworkPort(config(macA), global) { 1_000L }
        val io = RecordingIo { true }
        val nextHop = ipv4Bytes("10.0.0.1")
        val threadCount = 4
        val packetsPerThread = 20
        val start = CountDownLatch(1)

        val workers = (0 until threadCount).map {
            Thread {
                start.await()
                repeat(packetsPerThread) {
                    port.outbound(ipv4Packet("10.0.0.2", "10.0.0.9"), nextHop, io)
                }
            }
        }
        workers.forEach { it.start() }
        start.countDown()
        workers.forEach { it.join() }

        assertEquals(threadCount * packetsPerThread, global.inFlightItems)
        assertEquals(1, arpRequestCount(io))

        port.inbound(
            remoteMac,
            macA,
            NetworkPort.ARP_ETHER_TYPE,
            arpPacket(2, remoteMac, "10.0.0.1", macA, "10.0.0.2"),
            io,
        )
        assertEquals(0, global.inFlightItems)
        assertEquals(
            threadCount * packetsPerThread,
            io.sends.count { it.etherType == NetworkPort.IPV4_ETHER_TYPE },
        )
    }

    private fun config(
        mac: Long,
        addresses: List<AddressConfig> = listOf(AddressConfig("10.0.0.2", 24)),
        routes: List<RouteConfig> = emptyList(),
        multicast: List<MulticastConfig> = emptyList(),
    ): NetworkConfig = NetworkConfig(
        networkId = 1L,
        status = 1,
        name = "test",
        mac = mac,
        mtu = 2800,
        addresses = addresses,
        routes = routes,
        dnsServers = emptyList(),
        dnsDomain = "",
        multicast = multicast,
    )
}

private class RecordingIo(
    private val owns: (ByteArray) -> Boolean = { false },
) : NetworkPortIo {
    data class Sent(val destinationMac: Long, val etherType: Int, val packet: ByteArray)

    var current: Boolean = true
    val sends = mutableListOf<Sent>()
    val delivered = mutableListOf<ByteArray>()
    val subscriptions = mutableListOf<MulticastConfig>()
    val logs = mutableListOf<Pair<String, String>>()

    override fun send(destinationMac: Long, etherType: Int, packet: ByteArray) {
        sends += Sent(destinationMac, etherType, packet.copyOf())
    }

    override fun deliver(packet: ByteArray) {
        delivered += packet.copyOf()
    }

    override fun subscribe(group: MulticastConfig) {
        subscriptions += group
    }

    override fun ownsAddress(address: ByteArray): Boolean = owns(address)

    override fun logOnce(key: String, message: String) {
        logs += key to message
    }

    override fun isCurrent(): Boolean = current
}

private fun arpRequestCount(io: RecordingIo): Int =
    io.sends.count {
        it.etherType == NetworkPort.ARP_ETHER_TYPE && u16(it.packet, 6) == 1
    }

private fun arpReplyCount(io: RecordingIo): Int =
    io.sends.count {
        it.etherType == NetworkPort.ARP_ETHER_TYPE && u16(it.packet, 6) == 2
    }

private fun ipv4Bytes(address: String): ByteArray = InetAddress.getByName(address).address

private fun ipv6Bytes(address: String): ByteArray = InetAddress.getByName(address).address

private fun ipv4Packet(source: String, destination: String): ByteArray {
    val payload = ByteArray(8) { 0x11 }
    val totalLength = 20 + payload.size
    return ByteBuffer.allocate(totalLength).order(ByteOrder.BIG_ENDIAN).apply {
        put(0x45)
        put(0)
        putShort(totalLength.toShort())
        putShort(0)
        putShort(0x4000)
        put(64)
        put(17)
        putShort(0)
        put(ipv4Bytes(source))
        put(ipv4Bytes(destination))
        put(payload)
    }.array()
}

private fun ipv6Packet(
    source: String,
    destination: String,
    nextHeader: Int = 59,
    payload: ByteArray = ByteArray(0),
): ByteArray = ipv6PacketRaw(ipv6Bytes(source), ipv6Bytes(destination), nextHeader, payload)

private fun ipv6PacketRaw(
    source: ByteArray,
    destination: ByteArray,
    nextHeader: Int,
    payload: ByteArray,
): ByteArray = ByteBuffer.allocate(40 + payload.size).order(ByteOrder.BIG_ENDIAN).apply {
    putInt(0x60000000)
    putShort(payload.size.toShort())
    put(nextHeader.toByte())
    put(64)
    put(source)
    put(destination)
    put(payload)
}.array()

private fun arpPacket(
    operation: Int,
    senderMac: Long,
    senderIp: String,
    targetMac: Long,
    targetIp: String,
): ByteArray = ByteBuffer.allocate(28).order(ByteOrder.BIG_ENDIAN).apply {
    putShort(1)
    putShort(NetworkPort.IPV4_ETHER_TYPE.toShort())
    put(6)
    put(4)
    putShort(operation.toShort())
    put(macBytes(senderMac))
    put(ipv4Bytes(senderIp))
    put(macBytes(targetMac))
    put(ipv4Bytes(targetIp))
}.array()

private fun neighborSolicitation(source: String, target: String, sourceMac: Long?): ByteArray {
    val sourceBytes = ipv6Bytes(source)
    val targetBytes = ipv6Bytes(target)
    val destination = solicitedNode(targetBytes)
    val icmp = ByteBuffer.allocate(if (sourceMac == null) 24 else 32).order(ByteOrder.BIG_ENDIAN).apply {
        put(135.toByte())
        put(0)
        putShort(0)
        putInt(0)
        put(targetBytes)
        if (sourceMac != null) {
            put(1)
            put(1)
            put(macBytes(sourceMac))
        }
    }.array()
    return ipv6PacketRaw(sourceBytes, destination, 58, icmp)
}

private fun neighborAdvertisement(source: String, target: String, targetMac: Long): ByteArray {
    val sourceBytes = ipv6Bytes(source)
    val targetBytes = ipv6Bytes(target)
    val icmp = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN).apply {
        put(136.toByte())
        put(0)
        putShort(0)
        putInt(0x60000000)
        put(targetBytes)
        put(2)
        put(1)
        put(macBytes(targetMac))
    }.array()
    return ipv6PacketRaw(sourceBytes, ipv6Bytes("fd00::2"), 58, icmp)
}

private fun solicitedNode(target: ByteArray): ByteArray = ByteArray(16).apply {
    this[0] = 0xff.toByte()
    this[1] = 0x02
    this[11] = 0x01
    this[12] = 0xff.toByte()
    target.copyInto(this, 13, 13, 16)
}

private fun ipv6MulticastMac(address: ByteArray): Long =
    0x333300000000L or
        ((address[12].toLong() and 0xff) shl 24) or
        ((address[13].toLong() and 0xff) shl 16) or
        ((address[14].toLong() and 0xff) shl 8) or
        (address[15].toLong() and 0xff)

private fun macBytes(mac: Long): ByteArray = ByteArray(6) { index -> (mac ushr ((5 - index) * 8)).toByte() }

private fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
    for (byte in bytes) {
        val value = byte.toInt() and 0xff
        append("0123456789abcdef"[value ushr 4])
        append("0123456789abcdef"[value and 0x0f])
    }
}

private fun u16(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)

private fun u32(bytes: ByteArray, offset: Int): Long =
    ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
