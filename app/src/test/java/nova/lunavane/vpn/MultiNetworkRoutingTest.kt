package nova.lunavane.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiNetworkRoutingTest {
    private val networkA = 0x1111111111111111L
    private val networkB = 0x2222222222222222L
    private val networkC = 0x3333333333333333L

    @Test
    fun parsesAndCanonicalizesAddressesAndPrefixes() {
        assertEquals("192.0.2.1", ip("192.0.2.1").toString())
        assertNull(IpAddress.parse("256.0.0.1"))
        assertNull(IpAddress.parse("192.0.2"))
        assertNull(IpAddress.parse("010.0.0.1"))
        assertEquals("2001:db8::1", ip("2001:0DB8:0:0:0:0:0:1").toString())
        assertEquals("::ffff:c0a8:1", ip("::ffff:192.168.0.1").toString())
        assertNull(IpAddress.parse("fe80::1%wlan0"))
        assertNull(IpAddress.parse("2001:db8::1::2"))
        assertNull(IpAddress.parse("1:2:3:4:5:6:7"))
        assertEquals("10.1.2.0/24", prefix("10.1.2.3/24").toString())
        assertNull(IpPrefix.parse("10.1.2.3", 33))
        assertEquals("::/0", prefix("0:0:0:0:0:0:0:0/0").toString())
        assertEquals(
            "2001:db8:0:1::",
            ip("2001:0DB8:0000:0001:0000:0000:0000:0000").mask(64).toString(),
        )
    }

    @Test
    fun normalizesRouteRuleKeysAndValuesFailClosed() {
        val canonical = MultiNetworkRouteRules.routeKey(prefix("192.0.2.5/24"))
        assertEquals("route:ipv4:192.0.2.0/24", canonical)
        val normalized = MultiNetworkRouteRules.normalize(
            mapOf(
                " ROUTE:IPV4:192.0.2.5/24 " to "00000000000000AB",
                "route:ipv6:2001:DB8:0:0::/32" to "not-a-network",
                "address:ipv4:192.0.2.1" to "",
                "bogus" to "0000000000000001",
            ),
        )
        assertEquals("00000000000000ab", normalized[canonical])
        assertEquals("", normalized["route:ipv6:2001:db8::/32"])
        assertEquals("", normalized["address:ipv4:192.0.2.1"])
        assertFalse(normalized.containsKey("bogus"))
    }

    @Test
    fun longestPrefixMatchIsGlobalAndSourceMismatchNeverFallsBack() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(RouteConfig("10.0.0.0", 24)),
        )
        val b = config(
            networkB,
            addresses = listOf(AddressConfig("10.1.0.2", 24)),
            routes = listOf(RouteConfig("10.0.0.0", 8), RouteConfig("10.1.0.0", 24)),
        )
        val plan = MultiNetworkRouting.build(listOf(a, b))
        val destination = ip("10.0.0.9")

        assertEquals(id(networkA), plan.routeOutbound(ip("10.0.0.2"), destination)?.networkId)
        assertNull(plan.routeOutbound(ip("10.1.0.2"), destination))
        // 10.0.0.99 is inside A's subnet, but it is not an applied local address.
        assertNull(plan.routeOutbound(ip("10.0.0.99"), destination))
    }

    @Test
    fun dualStackLongestPrefixMatchUsesTheCorrectFamily() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("2001:db8:1::2", 64)),
            routes = listOf(RouteConfig("2001:db8::", 32)),
        )
        val b = config(
            networkB,
            addresses = listOf(AddressConfig("2001:db8:2::2", 64)),
            routes = listOf(RouteConfig("2001:db8::", 16), RouteConfig("2001:db8:2::", 64)),
        )
        val plan = MultiNetworkRouting.build(listOf(a, b))
        val destination = ip("2001:db8:1::9")

        assertEquals(id(networkA), plan.routeOutbound(ip("2001:db8:1::2"), destination)?.networkId)
        assertNull(plan.routeOutbound(ip("2001:db8:2::2"), destination))
    }

    @Test
    fun defaultsRequireAnExplicitOwnerEvenWhenOnlyOneExists() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(RouteConfig("0.0.0.0", 0, "10.0.0.1")),
        )
        val b = config(
            networkB,
            addresses = listOf(AddressConfig("10.1.0.2", 24)),
            routes = listOf(RouteConfig("0.0.0.0", 0, "10.1.0.1")),
        )
        val defaultKey = routeRule("0.0.0.0/0")
        val noRule = MultiNetworkRouting.build(listOf(a, b))
        assertEquals(0, noRule.tun.routes.count(IpPrefix::isDefault))
        assertNull(noRule.routeOutbound(ip("10.0.0.2"), ip("8.8.8.8")))
        val conflict = noRule.conflicts.single { it.kind == RoutingConflictKind.DEFAULT_ROUTE }
        assertFalse(conflict.applied)
        assertEquals(2, conflict.networkIds.size)

        val single = MultiNetworkRouting.build(listOf(a))
        assertNull(single.routeOutbound(ip("10.0.0.2"), ip("8.8.8.8")))
        assertFalse(single.conflicts.single { it.kind == RoutingConflictKind.DEFAULT_ROUTE }.applied)

        val selected = MultiNetworkRouting.build(
            listOf(a, b),
            mapOf(defaultKey to id(networkA)),
        )
        assertTrue(selected.tun.routes.contains(prefix("0.0.0.0/0")))
        val route = selected.routeOutbound(ip("10.0.0.2"), ip("8.8.8.8"))
        assertEquals(id(networkA), route?.networkId)
        assertEquals(ip("10.0.0.1"), route?.nextHop)
        assertNull(selected.routeOutbound(ip("10.1.0.2"), ip("8.8.8.8")))
        assertTrue(selected.conflicts.single { it.kind == RoutingConflictKind.DEFAULT_ROUTE }.applied)
    }

    @Test
    fun defaultGatewayCanResolveThroughAPrivateLanOnLinkRoute() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(
                RouteConfig("192.168.50.0", 24),
                RouteConfig("0.0.0.0", 0, "192.168.50.1"),
            ),
        )
        val plan = MultiNetworkRouting.build(
            listOf(a),
            mapOf(routeRule("0.0.0.0/0") to id(networkA)),
        )
        val route = plan.routeOutbound(ip("10.0.0.2"), ip("203.0.113.9"))
        assertEquals(id(networkA), route?.networkId)
        assertEquals(ip("192.168.50.1"), route?.nextHop)
        assertTrue(plan.conflicts.none { it.kind == RoutingConflictKind.GATEWAY_UNRESOLVABLE })
    }

    @Test
    fun explicitDisableOfAConflictedPrefixStillDropsThatPrefix() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.5.0.2", 24)),
            routes = listOf(RouteConfig("10.5.0.0", 16)),
        )
        val b = config(
            networkB,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(
                RouteConfig("10.5.0.0", 16),
                RouteConfig("0.0.0.0", 0, "10.0.0.1"),
            ),
        )
        val plan = MultiNetworkRouting.build(
            listOf(a, b),
            mapOf(
                routeRule("0.0.0.0/0") to id(networkB),
                routeRule("10.5.0.0/16") to "",
            ),
        )
        assertTrue(plan.tun.routes.contains(prefix("0.0.0.0/0")))
        assertFalse(plan.tun.routes.contains(prefix("10.5.0.0/16")))
        // The disabled, conflicted prefix shadows B's explicitly selected default route.
        assertNull(plan.routeOutbound(ip("10.0.0.2"), ip("10.5.1.1")))
        val conflict = plan.conflicts.single { it.kind == RoutingConflictKind.DUPLICATE_ROUTE }
        assertTrue(conflict.applied)
        assertNull(conflict.selectedNetworkId)
    }

    @Test
    fun duplicateRouteCanBeAssignedToOneNetworkOrStayBlocked() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.5.0.2", 24)),
            routes = listOf(RouteConfig("10.5.0.0", 16)),
        )
        val b = config(
            networkB,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(RouteConfig("10.5.0.0", 16)),
        )
        val routeKey = routeRule("10.5.0.0/16")

        val noRule = MultiNetworkRouting.build(listOf(a, b))
        assertFalse(noRule.tun.routes.contains(prefix("10.5.0.0/16")))
        assertNull(noRule.routeOutbound(ip("10.5.0.2"), ip("10.5.1.1")))
        val unresolved = noRule.conflicts.single { it.kind == RoutingConflictKind.DUPLICATE_ROUTE }
        assertFalse(unresolved.applied)
        assertEquals(listOf(id(networkA), id(networkB)), unresolved.networkIds)

        val selected = MultiNetworkRouting.build(listOf(a, b), mapOf(routeKey to id(networkA)))
        assertTrue(selected.tun.routes.contains(prefix("10.5.0.0/16")))
        assertEquals(id(networkA), selected.routeOutbound(ip("10.5.0.2"), ip("10.5.1.1"))?.networkId)
        assertNull(selected.routeOutbound(ip("10.0.0.2"), ip("10.5.1.1")))
        assertEquals(
            id(networkA),
            selected.conflicts.single { it.kind == RoutingConflictKind.DUPLICATE_ROUTE }
                .selectedNetworkId,
        )

        val invalidRule = MultiNetworkRouting.build(listOf(a, b), mapOf(routeKey to id(networkC)))
        assertFalse(invalidRule.tun.routes.contains(prefix("10.5.0.0/16")))
        assertTrue(invalidRule.conflicts.any { it.kind == RoutingConflictKind.ROUTE_RULE_UNRESOLVED })
    }

    @Test
    fun multipleNextHopsInOneNetworkAreAmbiguousAndShadowBroaderRoutes() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(
                RouteConfig("10.6.0.0", 16, "10.0.0.1"),
                RouteConfig("10.6.0.0", 16, "10.0.0.3"),
            ),
        )
        val b = config(
            networkB,
            addresses = listOf(AddressConfig("10.1.0.2", 24)),
            routes = listOf(RouteConfig("0.0.0.0", 0, "10.1.0.1")),
        )
        val defaultKey = routeRule("0.0.0.0/0")
        val ambiguousKey = routeRule("10.6.0.0/16")

        val noRule = MultiNetworkRouting.build(listOf(a, b), mapOf(defaultKey to id(networkB)))
        assertNull(noRule.routeOutbound(ip("10.0.0.2"), ip("10.6.1.1")))
        assertTrue(noRule.conflicts.any { it.kind == RoutingConflictKind.AMBIGUOUS_NEXT_HOP })
        assertFalse(noRule.tun.routes.contains(prefix("10.6.0.0/16")))

        val selected = MultiNetworkRouting.build(
            listOf(a, b),
            mapOf(defaultKey to id(networkB), ambiguousKey to id(networkA)),
        )
        assertNull(selected.routeOutbound(ip("10.0.0.2"), ip("10.6.1.1")))
        assertFalse(selected.tun.routes.contains(prefix("10.6.0.0/16")))
    }

    @Test
    fun gatewaysResolveOnlyInsideTheSameNetwork() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(
                RouteConfig("10.7.0.0", 16, "10.0.0.1"),
                RouteConfig("10.8.0.0", 16, "10.9.0.1"),
            ),
        )
        val b = config(
            networkB,
            addresses = listOf(AddressConfig("10.9.0.2", 24)),
            routes = listOf(RouteConfig("10.9.0.0", 24)),
        )
        val plan = MultiNetworkRouting.build(listOf(a, b))

        assertEquals(id(networkA), plan.routeOutbound(ip("10.0.0.2"), ip("10.7.1.1"))?.networkId)
        assertEquals(ip("10.0.0.1"), plan.routeOutbound(ip("10.0.0.2"), ip("10.7.1.1"))?.nextHop)
        assertNull(plan.routeOutbound(ip("10.0.0.2"), ip("10.8.1.1")))
        assertTrue(plan.conflicts.any {
            it.kind == RoutingConflictKind.GATEWAY_UNRESOLVABLE &&
                it.prefixLabel == "10.8.0.0/16"
        })
        val network = plan.network(id(networkA))!!
        assertTrue(network.routes.single { it.prefix == prefix("10.7.0.0/16") }.applied)
        assertFalse(network.routes.single { it.prefix == prefix("10.8.0.0/16") }.applied)
    }

    @Test
    fun unusableClaimsDoNotShadowHealthyPrefixesOrBroaderRoutes() {
        val healthy = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(
                RouteConfig("10.6.0.0", 16),
                RouteConfig("0.0.0.0", 0, "10.0.0.1"),
            ),
        )
        val broken = config(
            networkB,
            routes = listOf(
                RouteConfig("10.6.0.0", 16),
                RouteConfig("10.8.0.0", 16),
            ),
        )
        val plan = MultiNetworkRouting.build(
            listOf(healthy, broken),
            mapOf(routeRule("0.0.0.0/0") to id(networkA)),
        )

        // B has no applied address at all, so its claims cannot shadow A's identical /16.
        assertEquals(
            id(networkA),
            plan.routeOutbound(ip("10.0.0.2"), ip("10.6.1.1"))?.networkId,
        )
        // B's invalid /16 is omitted from LPM, so the authorized default still carries traffic.
        assertEquals(
            id(networkA),
            plan.routeOutbound(ip("10.0.0.2"), ip("10.8.1.1"))?.networkId,
        )
        assertEquals(
            ip("10.0.0.1"),
            plan.routeOutbound(ip("10.0.0.2"), ip("10.8.1.1"))?.nextHop,
        )
        assertTrue(plan.tun.routes.contains(prefix("10.6.0.0/16")))
        assertFalse(plan.tun.routes.contains(prefix("10.8.0.0/16")))
        val duplicate = plan.conflicts.single {
            it.kind == RoutingConflictKind.DUPLICATE_ROUTE &&
                it.prefixLabel == "10.6.0.0/16"
        }
        assertTrue(duplicate.applied)
        assertEquals(id(networkA), duplicate.selectedNetworkId)
        assertTrue(plan.conflicts.any {
            it.kind == RoutingConflictKind.INVALID_ROUTE &&
                it.prefixLabel == "10.8.0.0/16" &&
                it.networkIds == listOf(id(networkB))
        })
        assertFalse(
            plan.network(id(networkB))!!.routes
                .single { it.prefix == prefix("10.8.0.0/16") }
                .applied,
        )
    }

    @Test
    fun routesRequireAnAppliedAddressOfTheSameFamily() {
        val ipv6Only = config(
            networkA,
            addresses = listOf(AddressConfig("2001:db8::2", 64)),
            routes = listOf(RouteConfig("10.30.0.0", 16)),
        )
        val ipv4 = config(
            networkB,
            addresses = listOf(AddressConfig("10.31.0.2", 24)),
            routes = listOf(RouteConfig("10.30.0.0", 16)),
        )
        val plan = MultiNetworkRouting.build(listOf(ipv6Only, ipv4))

        assertEquals(
            id(networkB),
            plan.routeOutbound(ip("10.31.0.2"), ip("10.30.1.1"))?.networkId,
        )
        assertFalse(
            plan.network(id(networkA))!!.routes
                .single { it.prefix == prefix("10.30.0.0/16") }
                .applied,
        )
        assertTrue(plan.conflicts.any {
            it.kind == RoutingConflictKind.INVALID_ROUTE &&
                it.prefixLabel == "10.30.0.0/16" &&
                it.networkIds == listOf(id(networkA))
        })
        // The IPv6-only network still installs its own on-link IPv6 subnet.
        assertTrue(plan.network(id(networkA))!!.routes.any {
            it.prefix == prefix("2001:db8::/64") && it.derived && it.applied
        })

        // An explicit rule that selects the unusable claim fails closed instead of leaking to B.
        val pinnedBroken = MultiNetworkRouting.build(
            listOf(ipv6Only, ipv4),
            mapOf(routeRule("10.30.0.0/16") to id(networkA)),
        )
        assertNull(pinnedBroken.routeOutbound(ip("10.31.0.2"), ip("10.30.1.1")))
        assertFalse(pinnedBroken.tun.routes.contains(prefix("10.30.0.0/16")))
    }

    @Test
    fun appliedOnLinkSubnetIsInstalledAlongsideExplicitRemoteRoutes() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.40.0.2", 24)),
            routes = listOf(
                RouteConfig("192.0.2.0", 24),
                RouteConfig("0.0.0.0", 0, "10.40.0.1"),
            ),
        )
        val plan = MultiNetworkRouting.build(
            listOf(a),
            mapOf(routeRule("0.0.0.0/0") to id(networkA)),
        )

        val onLink = plan.network(id(networkA))!!.routes
            .filter { it.prefix == prefix("10.40.0.0/24") }
        assertEquals(1, onLink.size)
        assertTrue(onLink.single().derived)
        assertTrue(onLink.single().applied)
        val local = plan.routeOutbound(ip("10.40.0.2"), ip("10.40.0.9"))
        assertEquals(id(networkA), local?.networkId)
        assertNull(local?.nextHop)
        assertEquals(
            ip("10.40.0.1"),
            plan.routeOutbound(ip("10.40.0.2"), ip("203.0.113.9"))?.nextHop,
        )
        assertTrue(plan.tun.routes.contains(prefix("10.40.0.0/24")))
        assertTrue(plan.conflicts.none {
            it.kind == RoutingConflictKind.DUPLICATE_ROUTE &&
                it.prefixLabel == "10.40.0.0/24"
        })

        // An explicit route with the identical prefix suppresses the derived duplicate.
        val explicitSame = config(
            networkA,
            addresses = listOf(AddressConfig("10.41.0.2", 24)),
            routes = listOf(RouteConfig("10.41.0.0", 24, "10.41.0.1")),
        )
        val same = MultiNetworkRouting.build(listOf(explicitSame))
        val sameRoutes = same.network(id(networkA))!!.routes
            .filter { it.prefix == prefix("10.41.0.0/24") }
        assertEquals(1, sameRoutes.size)
        assertFalse(sameRoutes.single().derived)
    }

    @Test
    fun emptyRoutesDeriveOnLinkSubnetsAndReturnNullNextHop() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
        )
        val plan = MultiNetworkRouting.build(listOf(a))
        val route = plan.network(id(networkA))!!.routes.single()
        assertTrue(route.derived)
        assertTrue(route.applied)
        assertEquals(prefix("10.0.0.0/24"), route.prefix)
        assertEquals(null, route.gateway)
        assertTrue(plan.tun.routes.contains(prefix("10.0.0.0/24")))
        val outbound = plan.routeOutbound(ip("10.0.0.2"), ip("10.0.0.9"))
        assertEquals(id(networkA), outbound?.networkId)
        assertNull(outbound?.nextHop)
    }

    @Test
    fun overlappingRoutesAreAdvisoryAndBothRemainApplied() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(RouteConfig("10.0.0.0", 24)),
        )
        val b = config(
            networkB,
            addresses = listOf(AddressConfig("10.0.1.2", 24)),
            routes = listOf(RouteConfig("10.0.0.0", 16)),
        )
        val plan = MultiNetworkRouting.build(listOf(a, b))
        assertTrue(plan.tun.routes.containsAll(listOf(prefix("10.0.0.0/24"), prefix("10.0.0.0/16"))))
        val overlap = plan.conflicts.single { it.kind == RoutingConflictKind.ROUTE_OVERLAP }
        assertTrue(overlap.applied)
        assertTrue(overlap.resolvable)
        assertEquals(listOf(id(networkA), id(networkB)), overlap.networkIds)
        assertEquals(id(networkA), plan.routeOutbound(ip("10.0.0.2"), ip("10.0.0.9"))?.networkId)
        assertEquals(id(networkB), plan.routeOutbound(ip("10.0.1.2"), ip("10.0.1.9"))?.networkId)
        // B's source is not owned by the more-specific A route, and no /16 fallback is allowed.
        assertNull(plan.routeOutbound(ip("10.0.1.2"), ip("10.0.0.9")))
    }

    @Test
    fun duplicateLocalAddressesRequireExplicitPreference() {
        val a = config(networkA, addresses = listOf(AddressConfig("10.9.0.2", 24)))
        val b = config(networkB, addresses = listOf(AddressConfig("10.9.0.2", 24)))
        val addressKey = MultiNetworkRouteRules.addressKey(ip("10.9.0.2"))

        val noRule = MultiNetworkRouting.build(listOf(a, b))
        assertTrue(noRule.tun.addresses.isEmpty())
        assertNull(noRule.routeOutbound(ip("10.9.0.2"), ip("10.9.0.9")))
        val conflict = noRule.conflicts.single { it.kind == RoutingConflictKind.DUPLICATE_ADDRESS }
        assertFalse(conflict.applied)
        assertTrue(noRule.network(id(networkA))!!.addresses.none { it.applied })

        val selected = MultiNetworkRouting.build(listOf(a, b), mapOf(addressKey to id(networkA)))
        assertEquals(1, selected.tun.addresses.size)
        assertEquals(ip("10.9.0.2"), selected.tun.addresses.single().address)
        assertEquals(id(networkA), selected.routeOutbound(ip("10.9.0.2"), ip("10.9.0.9"))?.networkId)
        assertTrue(selected.network(id(networkB))!!.addresses.none { it.applied })
        assertTrue(
            selected.conflicts.single { it.kind == RoutingConflictKind.DUPLICATE_ADDRESS }.applied,
        )

        val disabled = MultiNetworkRouting.build(listOf(a, b), mapOf(addressKey to ""))
        assertTrue(disabled.tun.addresses.isEmpty())
    }

    @Test
    fun invalidControllerFieldsAreReportedWithoutThrowing() {
        val invalid = config(
            networkC,
            name = "invalid",
            addresses = listOf(
                AddressConfig("999.1.1.1", 24),
                AddressConfig("10.0.0.2", 40),
                AddressConfig("10.3.0.2", 24),
            ),
            routes = listOf(
                RouteConfig("10.0.0.0", 33),
                RouteConfig("10.1.0.0", 16, "not-an-ip"),
                RouteConfig("10.2.0.0", 16, "2001:db8::1"),
            ),
            dnsServers = listOf("dns.example", "10.0.0.53"),
        )
        val stale = config(
            networkA,
            name = "old",
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
        )
        val replacement = config(
            networkA,
            name = "new",
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
        )
        val ignored = config(
            networkB,
            status = 2,
            addresses = listOf(AddressConfig("10.9.9.9", 24)),
        )
        val plan = MultiNetworkRouting.build(listOf(invalid, ignored, stale, replacement))

        assertEquals(
            listOf(id(networkA), id(networkC)),
            plan.networks.map(NetworkRouting::networkId),
        )
        assertEquals("new", plan.network(id(networkA))!!.name)
        assertEquals("invalid", plan.network(id(networkC))!!.name)
        assertEquals(2, plan.conflicts.count { it.kind == RoutingConflictKind.INVALID_ADDRESS })
        assertEquals(1, plan.conflicts.count { it.kind == RoutingConflictKind.INVALID_ROUTE })
        assertEquals(2, plan.conflicts.count { it.kind == RoutingConflictKind.INVALID_GATEWAY })
        assertEquals(1, plan.conflicts.count { it.kind == RoutingConflictKind.INVALID_DNS })
        // "dns.example" is treated as an invalid literal, never resolved through platform DNS.
        assertTrue(plan.dns.servers.isEmpty())
    }

    @Test
    fun directedBroadcastNeverOverridesAnExactLocalAddressOrAnotherNetworksRoute() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
        )
        val b = config(
            networkB,
            addresses = listOf(AddressConfig("10.0.0.255", 32)),
            routes = listOf(RouteConfig("10.0.0.255", 32)),
        )
        val collision = MultiNetworkRouting.build(listOf(a, b))
        // 10.0.0.255 is A's /24 broadcast, but B owns it as an exact local address. B's /32 must
        // win LPM, and A's source must not be accepted for B's route.
        assertNull(collision.routeOutbound(ip("10.0.0.2"), ip("10.0.0.255")))
        assertEquals(
            id(networkB),
            collision.routeOutbound(ip("10.0.0.255"), ip("10.0.0.255"))?.networkId,
        )
        assertEquals(id(networkB), collision.destinationOwner(ip("10.0.0.255")))

        val onLink = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(RouteConfig("192.0.2.0", 24)),
        )
        val moreSpecific = config(
            networkB,
            addresses = listOf(AddressConfig("10.1.0.2", 24)),
            routes = listOf(RouteConfig("10.0.0.128", 25)),
        )
        val overlapPlan = MultiNetworkRouting.build(listOf(onLink, moreSpecific))
        // A's derived /24 is installed, but B's /25 is more specific for A's broadcast address. The
        // broadcast heuristic must not bypass LPM and hand the packet to A with A as the source.
        assertTrue(overlapPlan.tun.routes.contains(prefix("10.0.0.0/24")))
        assertNull(overlapPlan.routeOutbound(ip("10.0.0.2"), ip("10.0.0.255")))
    }

    @Test
    fun lowMtuSuppressesIpv6InsteadOfRaisingTheAdvertisedMtu() {
        val dualStack = config(
            networkA,
            mtu = 1200,
            addresses = listOf(
                AddressConfig("10.0.0.2", 24),
                AddressConfig("2001:db8::2", 64),
            ),
            routes = listOf(
                RouteConfig("10.0.0.0", 24),
                RouteConfig("2001:db8::", 64),
            ),
        )
        val ipv4Only = config(
            networkB,
            mtu = 1500,
            addresses = listOf(AddressConfig("10.1.0.2", 24)),
            routes = listOf(RouteConfig("10.1.0.0", 24)),
        )
        val plan = MultiNetworkRouting.build(listOf(dualStack, ipv4Only))

        assertEquals(1200, plan.tun.mtu)
        assertFalse(plan.tun.mtuClampedForIpv6)
        assertTrue(plan.tun.ipv6Suppressed)
        assertTrue(plan.tun.addresses.none { it.address.version == 6 })
        assertTrue(plan.tun.routes.none { it.version == 6 })
        assertTrue(plan.tun.addresses.any { it.address.version == 4 })
        assertNull(plan.routeOutbound(ip("2001:db8::2"), ip("2001:db8::9")))
        assertNull(plan.destinationOwner(ip("2001:db8::2")))

        val supported = config(
            networkA,
            mtu = 1280,
            addresses = listOf(AddressConfig("2001:db8::2", 64)),
            routes = listOf(RouteConfig("2001:db8::", 64)),
        )
        val supportedPlan = MultiNetworkRouting.build(listOf(supported))
        assertEquals(1280, supportedPlan.tun.mtu)
        assertFalse(supportedPlan.tun.ipv6Suppressed)
        assertTrue(supportedPlan.tun.routes.contains(prefix("2001:db8::/64")))
        assertEquals(
            id(networkA),
            supportedPlan.routeOutbound(ip("2001:db8::2"), ip("2001:db8::9"))?.networkId,
        )

        val invalidMtu = config(
            networkA,
            mtu = 100,
            addresses = listOf(AddressConfig("2001:db8::2", 64)),
            routes = listOf(RouteConfig("2001:db8::", 64)),
        )
        val invalidMtuPlan = MultiNetworkRouting.build(listOf(invalidMtu))
        assertEquals(2800, invalidMtuPlan.network(id(networkA))!!.mtu)
        assertFalse(invalidMtuPlan.tun.ipv6Suppressed)
    }

    @Test
    fun dnsSelectionRequiresSameOwnerExplicitRoutesAndAvoidsDefaults() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(RouteConfig("10.0.0.0", 24)),
            dnsServers = listOf("10.0.0.53"),
            dnsDomain = "a.internal",
        )
        val b = config(
            networkB,
            addresses = listOf(AddressConfig("10.1.0.2", 24)),
            routes = listOf(RouteConfig("10.1.0.0", 24)),
            dnsServers = listOf("10.1.0.53"),
            dnsDomain = "b.internal",
        )
        val multiple = MultiNetworkRouting.build(listOf(a, b))
        assertNull(multiple.dns.networkId)
        assertTrue(multiple.dns.servers.isEmpty())
        assertEquals(listOf(id(networkA), id(networkB)), multiple.dns.candidates)
        val profileConflict = multiple.conflicts.single {
            it.kind == RoutingConflictKind.DNS_CONFLICT && it.key == MultiNetworkRouteRules.DNS_KEY
        }
        assertFalse(profileConflict.applied)
        assertEquals(2, profileConflict.networkIds.size)

        val chosen = MultiNetworkRouting.build(
            listOf(a, b),
            mapOf(MultiNetworkRouteRules.DNS_KEY to id(networkA)),
        )
        assertEquals(id(networkA), chosen.dns.networkId)
        assertEquals(listOf(ip("10.0.0.53")), chosen.dns.servers)
        assertEquals("a.internal", chosen.dns.domain)
        assertTrue(
            chosen.conflicts.single {
                it.kind == RoutingConflictKind.DNS_CONFLICT &&
                    it.key == MultiNetworkRouteRules.DNS_KEY
            }.applied,
        )

        val disabled = MultiNetworkRouting.build(
            listOf(a, b),
            mapOf(MultiNetworkRouteRules.DNS_KEY to ""),
        )
        assertNull(disabled.dns.networkId)
        assertTrue(disabled.dns.servers.isEmpty())
        assertTrue(disabled.dns.disabled)
    }

    @Test
    fun dnsNeverUsesAnotherOwnersRouteOrTheDefaultRoute() {
        val ownerMismatch = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(RouteConfig("10.0.0.0", 24)),
            dnsServers = listOf("10.2.0.53"),
        )
        val routeOwner = config(
            networkB,
            addresses = listOf(AddressConfig("10.1.0.2", 24)),
            routes = listOf(RouteConfig("10.2.0.0", 24)),
        )
        val mismatchPlan = MultiNetworkRouting.build(listOf(ownerMismatch, routeOwner))
        assertNull(mismatchPlan.dns.networkId)
        assertTrue(mismatchPlan.dns.servers.isEmpty())
        assertTrue(mismatchPlan.conflicts.any {
            it.kind == RoutingConflictKind.DNS_CONFLICT && it.key == "dns:10.2.0.53"
        })

        val defaultOnly = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(RouteConfig("0.0.0.0", 0, "10.0.0.1")),
            dnsServers = listOf("8.8.8.8"),
        )
        val defaultPlan = MultiNetworkRouting.build(
            listOf(defaultOnly),
            mapOf(routeRule("0.0.0.0/0") to id(networkA)),
        )
        assertTrue(defaultPlan.tun.routes.contains(prefix("0.0.0.0/0")))
        assertNull(defaultPlan.dns.networkId)
        assertTrue(defaultPlan.dns.servers.isEmpty())
        assertTrue(defaultPlan.conflicts.any {
            it.kind == RoutingConflictKind.DNS_CONFLICT && it.key == "dns:8.8.8.8"
        })
    }

    @Test
    fun tunSpecificationIsMergedDeduplicatedAndGatewayIndependent() {
        val a = config(
            networkA,
            mtu = 1500,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(
                RouteConfig("10.0.0.0", 24, "10.0.0.1"),
                RouteConfig("10.0.0.0", 24, "10.0.0.1"),
            ),
        )
        val b = config(
            networkB,
            mtu = 1400,
            addresses = listOf(AddressConfig("10.1.0.2", 24)),
            routes = listOf(RouteConfig("10.1.0.0", 24)),
        )
        val plan = MultiNetworkRouting.build(listOf(a, b))
        val changedGateway = config(
            networkA,
            mtu = 1500,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(RouteConfig("10.0.0.0", 24, "10.0.0.3")),
        )
        val changed = MultiNetworkRouting.build(listOf(changedGateway, b))

        assertEquals(1400, plan.tun.mtu)
        assertFalse(plan.tun.ipv6Suppressed)
        assertEquals(
            listOf(prefix("10.0.0.0/24"), prefix("10.1.0.0/24")),
            plan.tun.routes,
        )
        assertEquals(listOf(ip("10.0.0.2"), ip("10.1.0.2")), plan.tun.addresses.map { it.address })
        assertEquals(plan.tun, changed.tun)
        assertEquals(1, plan.network(id(networkA))!!.routes.size)
        assertEquals(ip("10.0.0.1"), plan.network(id(networkA))!!.routes.single().gateway)
        assertEquals(ip("10.0.0.3"), changed.network(id(networkA))!!.routes.single().gateway)
    }

    @Test
    fun multicastAndBroadcastUseTheUniqueExactSourceOwnerAndInboundOwners() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            multicast = listOf(MulticastConfig(0x01005e000001L, 7L)),
        )
        val b = config(
            networkB,
            addresses = listOf(AddressConfig("10.1.0.2", 24)),
        )
        val plan = MultiNetworkRouting.build(listOf(a, b))
        val sourceA = ip("10.0.0.2")

        assertEquals(id(networkA), plan.routeOutbound(sourceA, ip("224.0.0.251"))?.networkId)
        assertEquals(id(networkA), plan.routeOutbound(sourceA, ip("255.255.255.255"))?.networkId)
        assertEquals(id(networkA), plan.routeOutbound(sourceA, ip("10.0.0.255"))?.networkId)
        assertNull(plan.routeOutbound(sourceA, ip("10.1.0.255")))
        assertNull(plan.routeOutbound(ip("10.0.0.99"), ip("224.0.0.251")))

        assertEquals(id(networkA), plan.destinationOwner(ip("10.0.0.2")))
        assertEquals(id(networkA), plan.destinationOwner(ip("10.0.0.255")))
        assertNull(plan.destinationOwner(ip("10.0.0.3")))
        assertNull(plan.destinationOwner(ip("255.255.255.255")))
        assertNull(plan.destinationOwner(ip("224.0.0.251")))

        assertTrue(plan.isOwnMulticast(id(networkA), ip("224.0.0.1")))
        assertTrue(plan.isOwnMulticast(id(networkB), ip("224.0.0.1")))
        assertTrue(plan.isOwnMulticast(id(networkA), ip("255.255.255.255")))
        assertTrue(plan.ownsMulticastMac(id(networkA), 0x01005e000001L))
        assertFalse(plan.ownsMulticastMac(id(networkB), 0x01005e000001L))
        assertTrue(
            plan.isOwnMulticast(
                id(networkA),
                ip("239.1.2.3"),
                destinationMac = 0x01005e000001L,
            ),
        )
        assertFalse(
            plan.isOwnMulticast(
                id(networkB),
                ip("239.1.2.3"),
                destinationMac = 0x01005e000001L,
            ),
        )
    }

    @Test
    fun ipv6OwnMulticastCoversAllNodesAndSolicitedNodeAddresses() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("2001:db8::2", 64)),
        )
        val b = config(
            networkB,
            addresses = listOf(AddressConfig("10.1.0.2", 24)),
        )
        val plan = MultiNetworkRouting.build(listOf(a, b))
        val solicited = ip("ff02::1:ff00:2")

        assertTrue(plan.isOwnMulticast(id(networkA), ip("ff02::1")))
        assertTrue(plan.isOwnMulticast(id(networkA), solicited))
        assertFalse(plan.isOwnMulticast(id(networkA), ip("ff02::1:ff00:3")))
        assertFalse(plan.isOwnMulticast(id(networkB), ip("ff02::1")))
        assertEquals(
            id(networkA),
            plan.routeOutbound(ip("2001:db8::2"), ip("ff02::1"))?.networkId,
        )
        assertNull(plan.destinationOwner(ip("ff02::1")))
    }

    @Test
    fun outboundPacketParsingHonorsOffsetAndFamily() {
        val a = config(
            networkA,
            addresses = listOf(
                AddressConfig("10.0.0.2", 24),
                AddressConfig("2001:db8::2", 64),
            ),
            routes = listOf(
                RouteConfig("10.0.0.0", 24),
                RouteConfig("2001:db8::", 64),
            ),
        )
        val plan = MultiNetworkRouting.build(listOf(a))
        val ipv4 = ByteArray(20)
        ipv4[0] = 0x45
        ip("10.0.0.2").toByteArray().copyInto(ipv4, 12)
        ip("10.0.0.9").toByteArray().copyInto(ipv4, 16)
        assertEquals(id(networkA), plan.routeOutbound(ipv4)?.networkId)

        val shifted = ByteArray(ipv4.size + 4)
        ipv4.copyInto(shifted, 4)
        assertEquals(id(networkA), plan.routeOutbound(shifted, offset = 4)?.networkId)
        assertNull(plan.routeOutbound(ipv4, offset = 1))
        assertNull(plan.routeOutbound(ByteArray(19)))

        val ipv6 = ByteArray(40)
        ipv6[0] = 0x60
        ip("2001:db8::2").toByteArray().copyInto(ipv6, 8)
        ip("2001:db8::9").toByteArray().copyInto(ipv6, 24)
        assertEquals(id(networkA), plan.routeOutbound(ipv6)?.networkId)
        assertNull(plan.routeOutbound(ipv6.copyOf(39)))
        assertNull(plan.routeOutbound(ByteArray(20).also { it[0] = 0x90.toByte() }))
    }

    @Test
    fun perNetworkPoliciesFilterAddressesRoutesDefaultsAndDnsBeforeResolution() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(
                RouteConfig("192.0.2.0", 24),
                RouteConfig("0.0.0.0", 0, "10.0.0.1"),
            ),
            dnsServers = listOf("10.0.0.53"),
        )
        val policy = NetworkTrafficPolicy(
            acceptManagedAddresses = false,
            acceptManagedRoutes = false,
            acceptIpv4DefaultRoute = false,
            acceptManagedDns = false,
        )
        val plan = MultiNetworkRouting.build(
            configs = listOf(a),
            traffic = TrafficRoutingConfig(
                networkPolicies = mapOf(id(networkA) to policy),
                defaultRoutes = DefaultRouteSelection(id(networkA), ipv4DecisionMade = true),
            ),
        )

        assertTrue(plan.tun.addresses.isEmpty())
        assertTrue(plan.tun.routes.isEmpty())
        assertTrue(plan.tun.dnsServers.isEmpty())
        assertTrue(plan.conflicts.any { it.kind == RoutingConflictKind.LOCAL_POLICY_SUPPRESSED })
    }

    @Test
    fun perRouteDecisionCanOverrideNetworkRouteDefault() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(RouteConfig("192.0.2.0", 24)),
        )
        val accepted = MultiNetworkRouting.build(
            configs = listOf(a),
            traffic = TrafficRoutingConfig(
                networkPolicies = mapOf(
                    id(networkA) to NetworkTrafficPolicy(
                        acceptManagedRoutes = false,
                        managedRouteDecisions = mapOf("192.0.2.0/24" to ManagedRouteDecision.USE),
                    ),
                ),
            ),
        )
        assertTrue(accepted.tun.routes.contains(prefix("192.0.2.0/24")))

        val rejected = MultiNetworkRouting.build(
            configs = listOf(a),
            traffic = TrafficRoutingConfig(
                networkPolicies = mapOf(
                    id(networkA) to NetworkTrafficPolicy(
                        acceptManagedRoutes = true,
                        managedRouteDecisions = mapOf("192.0.2.0/24" to ManagedRouteDecision.IGNORE),
                    ),
                ),
            ),
        )
        assertFalse(rejected.tun.routes.contains(prefix("192.0.2.0/24")))
    }

    @Test
    fun explicitDefaultExitIsPerFamilyAndHonorsNetworkAcceptancePolicy() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24), AddressConfig("2001:db8:1::2", 64)),
            routes = listOf(
                RouteConfig("0.0.0.0", 0, "10.0.0.1"),
                RouteConfig("::", 0, "2001:db8:1::1"),
            ),
        )
        val b = config(
            networkB,
            addresses = listOf(AddressConfig("10.1.0.2", 24)),
            routes = listOf(RouteConfig("0.0.0.0", 0, "10.1.0.1")),
        )
        val plan = MultiNetworkRouting.build(
            configs = listOf(a, b),
            traffic = TrafficRoutingConfig(
                networkPolicies = mapOf(
                    id(networkA) to NetworkTrafficPolicy(acceptIpv4DefaultRoute = false),
                ),
                defaultRoutes = DefaultRouteSelection(
                    ipv4NetworkId = id(networkB),
                    ipv4DecisionMade = true,
                    ipv6NetworkId = id(networkA),
                    ipv6DecisionMade = true,
                ),
            ),
        )

        assertEquals(id(networkB), plan.routeOutbound(ip("10.1.0.2"), ip("8.8.8.8"))?.networkId)
        assertNull(plan.routeOutbound(ip("10.0.0.2"), ip("8.8.8.8")))
        assertEquals(id(networkA), plan.routeOutbound(ip("2001:db8:1::2"), ip("2001:4860:4860::8888"))?.networkId)
        assertTrue(plan.tun.routes.contains(prefix("0.0.0.0/0")))
        assertTrue(plan.tun.routes.contains(prefix("::/0")))
    }

    @Test
    fun customRoutesRequireReachableSameFamilyNextHops() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
        )
        val valid = CustomRoute(
            id = "valid",
            destination = "192.0.2.0/24",
            networkId = id(networkA),
            nextHop = "10.0.0.1",
        )
        val invalid = CustomRoute(
            id = "invalid",
            destination = "198.51.100.0/24",
            networkId = id(networkA),
            nextHop = "10.9.0.1",
        )
        val customDefault = CustomRoute(
            id = "custom-default",
            destination = "0.0.0.0/0",
            networkId = id(networkA),
            nextHop = "10.0.0.1",
        )
        val plan = MultiNetworkRouting.build(
            configs = listOf(a),
            traffic = TrafficRoutingConfig(customRoutes = listOf(valid, invalid, customDefault)),
        )

        assertEquals(id(networkA), plan.routeOutbound(ip("10.0.0.2"), ip("192.0.2.1"))?.networkId)
        assertEquals(ip("10.0.0.1"), plan.routeOutbound(ip("10.0.0.2"), ip("192.0.2.1"))?.nextHop)
        assertNull(plan.routeOutbound(ip("10.0.0.2"), ip("198.51.100.1")))
        assertTrue(plan.conflicts.any {
            it.kind == RoutingConflictKind.CUSTOM_ROUTE_UNREACHABLE_NEXT_HOP && it.key == "custom:invalid"
        })
        assertFalse(plan.tun.routes.contains(prefix("0.0.0.0/0")))
        assertTrue(plan.conflicts.any {
            it.kind == RoutingConflictKind.CUSTOM_ROUTE_INVALID && it.key == "custom:custom-default"
        })
    }

    @Test
    fun systemDnsAndExplicitExclusionsAreAppliedToVpnRoutes() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(RouteConfig("0.0.0.0", 0, "10.0.0.1")),
        )
        val plan = MultiNetworkRouting.build(
            configs = listOf(a),
            traffic = TrafficRoutingConfig(
                defaultRoutes = DefaultRouteSelection(id(networkA), ipv4DecisionMade = true),
                exclusions = RouteExclusionConfig(
                    cidrs = setOf("192.0.2.0/24"),
                    excludePhysicalLan = true,
                ),
                dns = DnsPolicy(
                    mode = DnsPolicyMode.CUSTOM,
                    customServers = listOf("8.8.8.8"),
                    customDomain = "example.test",
                    customTransport = CustomDnsTransport.SYSTEM_NETWORK,
                ),
            ),
            physicalLanPrefixes = listOf(prefix("172.16.0.0/16")),
            supportsRouteExclusion = true,
        )

        assertEquals(listOf(ip("8.8.8.8")), plan.tun.dnsServers)
        assertEquals(DnsPolicyMode.CUSTOM, plan.tun.dnsMode)
        assertEquals(CustomDnsTransport.SYSTEM_NETWORK, plan.tun.dnsTransport)
        assertTrue(plan.tun.excludeRoutes.containsAll(listOf(
            prefix("192.0.2.0/24"),
            prefix("172.16.0.0/16"),
            prefix("8.8.8.8/32"),
        )))
        assertNull(plan.routeOutbound(ip("10.0.0.2"), ip("8.8.8.8")))
        assertTrue(plan.tun.routes.contains(prefix("0.0.0.0/0")))
    }

    @Test
    fun olderAndroidReceivesExactRouteDifferenceInsteadOfSystemExclusions() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(RouteConfig("0.0.0.0", 0, "10.0.0.1")),
        )
        val plan = MultiNetworkRouting.build(
            configs = listOf(a),
            rules = mapOf(routeRule("0.0.0.0/0") to id(networkA)),
            traffic = TrafficRoutingConfig(exclusions = RouteExclusionConfig(cidrs = setOf("10.0.0.0/24"))),
            supportsRouteExclusion = false,
        )

        assertTrue(plan.tun.excludeRoutes.isEmpty())
        assertFalse(plan.tun.installedRoutes.any { it.overlaps(prefix("10.0.0.0/24")) })
        assertTrue(plan.tun.routes.contains(prefix("0.0.0.0/0")))
        assertNull(plan.routeOutbound(ip("10.0.0.2"), ip("10.0.0.5")))
        assertEquals(id(networkA), plan.routeOutbound(ip("10.0.0.2"), ip("8.8.8.8"))?.networkId)
    }

    @Test
    fun dnsModesSelectManagedCustomAndDisabledProfiles() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            dnsServers = listOf("10.0.0.53"),
            dnsDomain = "managed.test",
        )
        val selected = MultiNetworkRouting.build(
            configs = listOf(a),
            traffic = TrafficRoutingConfig(dns = DnsPolicy(mode = DnsPolicyMode.NETWORK, networkId = id(networkA))),
        )
        assertEquals(listOf(ip("10.0.0.53")), selected.dns.servers)
        assertEquals(id(networkA), selected.dns.networkId)

        val custom = MultiNetworkRouting.build(
            configs = listOf(a),
            traffic = TrafficRoutingConfig(
                dns = DnsPolicy(
                    mode = DnsPolicyMode.CUSTOM,
                    networkId = id(networkA),
                    customServers = listOf("10.0.0.54"),
                    customDomain = "custom.test",
                    customTransport = CustomDnsTransport.VPN,
                ),
            ),
        )
        assertEquals(listOf(ip("10.0.0.54")), custom.dns.servers)
        assertEquals("custom.test", custom.dns.domain)
        assertEquals(CustomDnsTransport.VPN, custom.dns.transport)

        val disabled = MultiNetworkRouting.build(
            configs = listOf(a),
            traffic = TrafficRoutingConfig(dns = DnsPolicy(mode = DnsPolicyMode.DISABLED)),
        )
        assertTrue(disabled.dns.disabled)
        assertTrue(disabled.tun.dnsServers.isEmpty())
    }

    @Test
    fun managedDnsBypassedByAnExclusionIsReportedAndDisabled() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(RouteConfig("10.0.0.0", 24)),
            dnsServers = listOf("10.0.0.53"),
        )
        val plan = MultiNetworkRouting.build(
            configs = listOf(a),
            rules = mapOf(MultiNetworkRouteRules.DNS_KEY to id(networkA)),
            traffic = TrafficRoutingConfig(
                exclusions = RouteExclusionConfig(cidrs = setOf("10.0.0.0/24")),
            ),
            supportsRouteExclusion = true,
        )

        // The resolver's route exists, but the final exclusion set bypasses it, so it must not be
        // advertised as an installed resolver and the conflict must be visible to the user.
        assertTrue(plan.tun.dnsServers.isEmpty())
        assertTrue(plan.dns.disabled)
        assertTrue(plan.conflicts.any {
            it.description == RoutingConflictDescription.DNS_EXCLUDED_BY_LOCAL_POLICY
        })
    }

    @Test
    fun automaticDnsIgnoresExcludedCandidateBeforeDecidingAmbiguity() {
        // Two managed DNS profiles would normally be ambiguous. One of them is bypassed by the
        // user's exclusion set, so it must drop out before disambiguation: the remaining profile
        // is selected instead of "two candidates -> install neither".
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(RouteConfig("10.0.0.0", 24)),
            dnsServers = listOf("10.0.0.53"),
            dnsDomain = "a.internal",
        )
        val b = config(
            networkB,
            addresses = listOf(AddressConfig("10.1.0.2", 24)),
            routes = listOf(RouteConfig("10.1.0.0", 24)),
            dnsServers = listOf("10.1.0.53"),
            dnsDomain = "b.internal",
        )
        val plan = MultiNetworkRouting.build(
            configs = listOf(a, b),
            traffic = TrafficRoutingConfig(
                exclusions = RouteExclusionConfig(cidrs = setOf("10.1.0.0/24")),
            ),
            supportsRouteExclusion = true,
        )

        assertEquals(id(networkA), plan.dns.networkId)
        assertEquals(listOf(ip("10.0.0.53")), plan.tun.dnsServers)
        assertEquals(listOf(id(networkA)), plan.dns.candidates)
        assertTrue(plan.conflicts.any {
            it.description == RoutingConflictDescription.DNS_EXCLUDED_BY_LOCAL_POLICY
        })
    }

    @Test
    fun explicitDnsRuleStillSelectsAnExcludedProfileAndDisablesIt() {
        // An explicit rule naming the only profile is kept as the selection so applyDnsExclusions
        // can disable the profile and report the exclusion; it must not silently fall through to
        // "no profile" without an explanation.
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(RouteConfig("10.0.0.0", 24)),
            dnsServers = listOf("10.0.0.53"),
        )
        val plan = MultiNetworkRouting.build(
            configs = listOf(a),
            rules = mapOf(MultiNetworkRouteRules.DNS_KEY to id(networkA)),
            traffic = TrafficRoutingConfig(
                exclusions = RouteExclusionConfig(cidrs = setOf("10.0.0.0/24")),
            ),
            supportsRouteExclusion = true,
        )

        assertTrue(plan.dns.disabled)
        assertTrue(plan.tun.dnsServers.isEmpty())
        assertTrue(plan.conflicts.any {
            it.description == RoutingConflictDescription.DNS_EXCLUDED_BY_LOCAL_POLICY
        })
    }

    @Test
    fun systemNetworkDnsIsNotDroppedWhenItIsExcluded() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(RouteConfig("0.0.0.0", 0, "10.0.0.1")),
        )
        val plan = MultiNetworkRouting.build(
            configs = listOf(a),
            traffic = TrafficRoutingConfig(
                defaultRoutes = DefaultRouteSelection(id(networkA), ipv4DecisionMade = true),
                exclusions = RouteExclusionConfig(cidrs = setOf("192.0.2.0/24")),
                dns = DnsPolicy(
                    mode = DnsPolicyMode.CUSTOM,
                    customServers = listOf("192.0.2.53"),
                    customTransport = CustomDnsTransport.SYSTEM_NETWORK,
                ),
            ),
            supportsRouteExclusion = true,
        )

        // SYSTEM_NETWORK servers are intentionally routed outside the tunnel; their address is an
        // exclusion, not a resolver, so the choice must survive the exclusion filter.
        assertEquals(listOf(ip("192.0.2.53")), plan.tun.dnsServers)
        assertEquals(CustomDnsTransport.SYSTEM_NETWORK, plan.tun.dnsTransport)
        assertTrue(plan.tun.excludeRoutes.contains(prefix("192.0.2.0/24")))
    }

    @Test
    fun broadExclusionIsClippedToTheVpnRoutesItCovers() {
        // VPN includes 192.168.1.0/24 but the user excludes the broader 192.168.0.0/16. Android's
        // longest-prefix match would keep sending 192.168.1.x into the TUN because the more specific
        // /24 route beats the /16 exclusion, then Lunavane drops the packet as excluded, which
        // black-holes the traffic. The exclusion must be clipped to the /24 route it actually covers.
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(RouteConfig("192.168.1.0", 24, "10.0.0.1")),
        )
        val plan = MultiNetworkRouting.build(
            configs = listOf(a),
            traffic = TrafficRoutingConfig(exclusions = RouteExclusionConfig(cidrs = setOf("192.168.0.0/16"))),
            supportsRouteExclusion = true,
        )

        assertEquals(listOf(prefix("192.168.1.0/24")), plan.tun.excludeRoutes)
        // The logical exclusion set still describes intent, but every system exclusion is now a
        // subset of a VPN route so Android and the dispatcher agree on what is bypassed.
        assertTrue(plan.tun.excludeRoutes.all { excluded ->
            plan.tun.installedRoutes.any { route -> route.contains(excluded.address) }
        })
    }

    @Test
    fun narrowerExclusionInsideARouteIsInstalledUnchanged() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(RouteConfig("0.0.0.0", 0, "10.0.0.1")),
        )
        val plan = MultiNetworkRouting.build(
            configs = listOf(a),
            traffic = TrafficRoutingConfig(
                defaultRoutes = DefaultRouteSelection(id(networkA), ipv4DecisionMade = true),
                exclusions = RouteExclusionConfig(cidrs = setOf("10.0.0.0/24")),
            ),
            supportsRouteExclusion = true,
        )

        assertTrue(plan.tun.excludeRoutes.contains(prefix("10.0.0.0/24")))
    }

    @Test
    fun sameStartAddressExclusionUsesTheMoreSpecificPrefixIpv4() {
        // Excluded 10.1.0.0/16 and VPN route 10.1.0.0/24 share a start address. Clipping by
        // "route contains the excluded start address" would emit the wider /16, Android's
        // longest-prefix match would still pick the /24 route, and the dispatcher would drop the
        // packet: a black hole. The intersection is the /24, so that is what must be excluded.
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(RouteConfig("10.1.0.0", 24, "10.0.0.1")),
        )
        val plan = MultiNetworkRouting.build(
            configs = listOf(a),
            traffic = TrafficRoutingConfig(exclusions = RouteExclusionConfig(cidrs = setOf("10.1.0.0/16"))),
            supportsRouteExclusion = true,
        )

        assertEquals(listOf(prefix("10.1.0.0/24")), plan.tun.excludeRoutes)
        assertTrue(plan.tun.excludeRoutes.none { it.prefixLength < 24 })
    }

    @Test
    fun sameStartAddressExclusionUsesTheMoreSpecificPrefixIpv6() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("fd00::2", 64)),
            routes = listOf(RouteConfig("fd00:1::", 64, "fd00::1")),
        )
        val plan = MultiNetworkRouting.build(
            configs = listOf(a),
            traffic = TrafficRoutingConfig(
                exclusions = RouteExclusionConfig(cidrs = setOf("fd00:1::/48")),
            ),
            supportsRouteExclusion = true,
        )

        assertEquals(listOf(prefix("fd00:1::/64")), plan.tun.excludeRoutes)
        assertTrue(plan.tun.excludeRoutes.none { it.prefixLength < 64 })
    }

    @Test
    fun clippedExclusionIntersectsSameStartAddressPrefixes() {
        assertEquals(prefix("10.1.0.0/24"), clippedExclusion(
            excluded = prefix("10.1.0.0/16"),
            route = prefix("10.1.0.0/24"),
        ))
        assertEquals(prefix("10.1.0.0/24"), clippedExclusion(
            excluded = prefix("10.1.0.0/24"),
            route = prefix("10.1.0.0/16"),
        ))
        assertEquals(prefix("fd00:1::/64"), clippedExclusion(
            excluded = prefix("fd00:1::/48"),
            route = prefix("fd00:1::/64"),
        ))
        assertNull(clippedExclusion(
            excluded = prefix("192.168.0.0/16"),
            route = prefix("10.0.0.0/8"),
        ))
    }

    @Test
    fun routeLimitFailureKeepsThePlanRejected() {
        val a = config(
            networkA,
            addresses = listOf(AddressConfig("10.0.0.2", 24)),
            routes = listOf(RouteConfig("0.0.0.0", 0, "10.0.0.1")),
        )
        // Each isolated /32 hole carved out of a /0 default costs dozens of sibling prefixes, so a
        // handful of scattered exclusions exceed the 256-prefix cap on the legacy CIDR-difference
        // path.
        val exclusions = (1..20).mapTo(linkedSetOf()) { "10.$it.0.1/32" }
        val plan = MultiNetworkRouting.build(
            configs = listOf(a),
            rules = mapOf(routeRule("0.0.0.0/0") to id(networkA)),
            traffic = TrafficRoutingConfig(exclusions = RouteExclusionConfig(cidrs = exclusions)),
            supportsRouteExclusion = false,
        )

        // The expanded difference exceeds the route cap, so the planner must flag the failure and
        // hand the service an empty installed set rather than a silently trimmed one.
        assertTrue(planRejectedByRouteLimit(plan.tun))
        assertTrue(plan.tun.installedRoutes.isEmpty())
        assertTrue(plan.conflicts.any {
            it.kind == RoutingConflictKind.EXCLUSION_EXPANSION_LIMIT
        })
    }

    @Test
    fun mtuUpperBoundOnlyLowersNetworkMinimumAndCanSuppressIpv6() {
        val dualStack = config(
            networkA,
            mtu = 1500,
            addresses = listOf(AddressConfig("10.0.0.2", 24), AddressConfig("2001:db8::2", 64)),
        )
        val lowered = MultiNetworkRouting.build(
            configs = listOf(dualStack),
            traffic = TrafficRoutingConfig(mtuUpperBound = 1380),
        )
        assertEquals(1380, lowered.tun.mtu)
        assertFalse(lowered.tun.ipv6Suppressed)

        val tooLow = MultiNetworkRouting.build(
            configs = listOf(dualStack),
            traffic = TrafficRoutingConfig(mtuUpperBound = 1200),
        )
        assertEquals(1200, tooLow.tun.mtu)
        assertTrue(tooLow.tun.ipv6Suppressed)
        assertTrue(tooLow.tun.addresses.none { it.address.version == 6 })
        assertTrue(tooLow.tun.routes.none { it.version == 6 })
    }

    private fun config(
        id: Long,
        name: String = id(id),
        status: Int = 1,
        mtu: Int = 2800,
        addresses: List<AddressConfig> = emptyList(),
        routes: List<RouteConfig> = emptyList(),
        dnsServers: List<String> = emptyList(),
        dnsDomain: String = "",
        multicast: List<MulticastConfig> = emptyList(),
    ): NetworkConfig = NetworkConfig(
        networkId = id,
        status = status,
        name = name,
        mac = 0L,
        mtu = mtu,
        addresses = addresses,
        routes = routes,
        dnsServers = dnsServers,
        dnsDomain = dnsDomain,
        multicast = multicast,
    )

    private fun ip(text: String): IpAddress = IpAddress.parse(text)!!

    private fun prefix(text: String): IpPrefix = IpPrefix.parse(text)!!

    private fun routeRule(text: String): String = MultiNetworkRouteRules.routeKey(prefix(text))

    private fun id(value: Long): String = value.toULong().toString(16).padStart(16, '0')
}
