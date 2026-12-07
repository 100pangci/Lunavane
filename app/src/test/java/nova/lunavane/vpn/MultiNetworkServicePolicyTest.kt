package nova.lunavane.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiNetworkServicePolicyTest {
    @Test fun aBusyNetworkLeavesRoomForOthersAndReleasesBothLimits() {
        val global = PacketWorkBudget(3, 40)
        val a = PacketWorkBudget(2, 20)
        val b = PacketWorkBudget(2, 30)
        val first = checkNotNull(acquirePacketWork(global, a, 10))
        val second = checkNotNull(acquirePacketWork(global, a, 10))
        assertNull(acquirePacketWork(global, a, 1))
        val third = checkNotNull(acquirePacketWork(global, b, 20))
        assertNull(acquirePacketWork(global, b, 1))
        assertEquals(1, b.inFlightItems) // Failed global acquisition returned the local lease.
        first.release()
        val retried = acquirePacketWork(global, b, 10)
        assertNotNull(retried)
        retried?.release()
        first.release()
        second.release()
        third.release()
        assertEquals(0, global.inFlightItems)
        assertEquals(0L, global.inFlightBytes)
        assertEquals(0, a.inFlightItems + b.inFlightItems)
    }

    @Test fun gatewayOnlyChangesDoNotReplaceTheAndroidTun() {
        val base = NetworkConfig(
            networkId = 1, status = 1, name = "Test", mac = 1, mtu = 2800,
            addresses = listOf(AddressConfig("10.0.0.10", 24)),
            routes = listOf(RouteConfig("192.0.2.0", 24, "10.0.0.1")),
            dnsServers = emptyList(), dnsDomain = "", multicast = emptyList(),
        )
        val original = MultiNetworkRouting.build(listOf(base))
        val changed = MultiNetworkRouting.build(listOf(base.copy(routes = listOf(RouteConfig("192.0.2.0", 24, "10.0.0.2")))))
        val source = requireNotNull(IpAddress.parse("10.0.0.10"))
        val destination = requireNotNull(IpAddress.parse("192.0.2.18"))
        assertEquals(IpAddress.parse("10.0.0.1"), original.routeOutbound(source, destination)?.nextHop)
        assertEquals(IpAddress.parse("10.0.0.2"), changed.routeOutbound(source, destination)?.nextHop)
        assertTrue(sameAndroidTunSettings(original.tun, changed.tun))
        assertFalse(sameAndroidTunSettings(original.tun, changed.tun.copy(mtu = 1400)))
        assertFalse(sameAndroidTunSettings(original.tun, changed.tun.copy(
            routes = emptyList(),
            installedRoutes = emptyList(),
        )))
    }
}
