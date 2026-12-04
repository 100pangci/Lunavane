package nova.lunavane.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteExclusionTest {
    @Test
    fun ipv4DifferenceProducesMinimalNonOverlappingPrefixes() {
        val result = cidrDifference(
            source = prefix("192.0.2.0/24"),
            exclusions = listOf(prefix("192.0.2.64/26")),
            maximumPrefixes = 16,
        )

        assertEquals(
            listOf(prefix("192.0.2.128/25"), prefix("192.0.2.0/26")),
            (result as CidrDifferenceResult.Success).prefixes,
        )
    }

    @Test
    fun ipv4DifferenceHandlesBothAddressBoundaries() {
        val result = cidrDifference(
            source = prefix("192.0.2.0/30"),
            exclusions = listOf(prefix("192.0.2.0/32"), prefix("192.0.2.3/32")),
            maximumPrefixes = 8,
        )

        assertEquals(
            listOf(prefix("192.0.2.1/32"), prefix("192.0.2.2/32")),
            (result as CidrDifferenceResult.Success).prefixes,
        )
    }

    @Test
    fun ipv6DifferenceHandlesCompressedAddressAndBoundary() {
        val result = cidrDifference(
            source = prefix("2001:db8::/126"),
            exclusions = listOf(prefix("2001:db8::1/128")),
            maximumPrefixes = 8,
        )

        assertEquals(
            listOf(prefix("2001:db8::2/127"), prefix("2001:db8::/128")),
            (result as CidrDifferenceResult.Success).prefixes,
        )
    }

    @Test
    fun exclusionOutsideSourceDoesNotChangePrefix() {
        val source = prefix("10.0.0.0/8")
        val result = cidrDifference(source, listOf(prefix("192.168.0.0/16")), 1)

        assertEquals(listOf(source), (result as CidrDifferenceResult.Success).prefixes)
    }

    @Test
    fun zeroPrefixBudgetRejectsAnUnchangedRoute() {
        val result = cidrDifference(
            source = prefix("10.0.0.0/8"),
            exclusions = emptyList(),
            maximumPrefixes = 0,
        )

        assertTrue(result is CidrDifferenceResult.LimitExceeded)
    }

    @Test
    fun overlappingAndNestedExclusionsAreMerged() {
        val result = cidrDifference(
            source = prefix("10.0.0.0/24"),
            exclusions = listOf(prefix("10.0.0.64/26"), prefix("10.0.0.96/27"), prefix("10.0.0.0/26")),
            maximumPrefixes = 16,
        )

        assertEquals(
            listOf(prefix("10.0.0.128/25")),
            (result as CidrDifferenceResult.Success).prefixes,
        )
    }

    @Test
    fun fullCoverReturnsNoRoutes() {
        val result = cidrDifference(
            source = prefix("2001:db8::/64"),
            exclusions = listOf(prefix("2001:db8::/48")),
            maximumPrefixes = 0,
        )

        assertEquals(emptyList<IpPrefix>(), (result as CidrDifferenceResult.Success).prefixes)
    }

    @Test
    fun routeExpansionLimitFailsInsteadOfReturningPartialCoverage() {
        val result = cidrDifference(
            source = prefix("0.0.0.0/0"),
            exclusions = listOf(prefix("10.0.0.0/8")),
            maximumPrefixes = 2,
        )

        assertTrue(result is CidrDifferenceResult.LimitExceeded)
    }

    @Test
    fun routesNeverContainAnExcludedAddress() {
        val source = prefix("10.0.0.0/24")
        val excluded = prefix("10.0.0.32/27")
        val result = (cidrDifference(source, listOf(excluded), 32) as CidrDifferenceResult.Success)
        val excludedStart = IpAddress.parse("10.0.0.32")!!
        val excludedEnd = IpAddress.parse("10.0.0.63")!!
        val routes = result.prefixes

        assertTrue(routes.all { !it.contains(excludedStart) && !it.contains(excludedEnd) })
        assertTrue(routes.all { source.contains(it.address) && it.prefixLength >= source.prefixLength })
    }

    private fun prefix(text: String): IpPrefix = IpPrefix.parse(text) ?: error("Invalid test CIDR: $text")
}
