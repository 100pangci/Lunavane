package nova.lunavane.vpn

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhysicalLanExclusionTest {
    private fun prefix(text: String): IpPrefix = requireNotNull(IpPrefix.parse(text))

    private fun observation(
        physical: Boolean,
        vararg addresses: Pair<String?, Int>,
    ) = PhysicalLanObservation(
        physical = physical,
        linkAddresses = addresses.map { (host, length) -> PhysicalLanLinkAddress(host, length) },
    )

    @Test
    fun normalizationKeepsOnlyPrivatePhysicalLinkAddresses() {
        val normalized = normalizePhysicalLanPrefixes(
            listOf(
                observation(
                    physical = true,
                    "192.168.1.20" to 24,
                    "10.4.5.6" to 8,
                    "203.0.113.9" to 24,
                    "fe80::1%wlan0" to 64,
                ),
                // A cellular observation never contributes physical-LAN exclusions.
                observation(physical = false, "172.16.8.1" to 16),
                observation(physical = true, "192.168.1.20" to 24),
                observation(physical = true, null to 24),
            ),
        )

        assertEquals(
            listOf("192.168.1.0/24", "10.0.0.0/8", "fe80::/64").map(::prefix).toSet(),
            normalized.toSet(),
        )
        assertEquals(normalized.size, normalized.distinct().size)
        // Public addresses and CIDRs broader than the private range are dropped.
        assertFalse(prefix("203.0.113.0/24") in normalized)
        assertFalse(prefix("10.0.0.0/7") in normalized)
    }

    @Test
    fun publishingBumpsThePlanRevisionOnlyWhenTheExclusionApplies() {
        val ledger = PhysicalLanExclusionLedger()
        val a = listOf(prefix("192.168.1.0/24"))
        val b = listOf(prefix("172.16.0.0/16"))

        val first = ledger.publish(a, affectsPlan = true)
        assertEquals(1L, first.planRevision)
        assertTrue(first.prefixesChanged)
        assertEquals(PhysicalLanCapture(1L, a), ledger.capture())

        val unchanged = ledger.publish(a, affectsPlan = true)
        assertNull(unchanged.planRevision)
        assertFalse(unchanged.prefixesChanged)

        // The snapshot stays current while the policy is off, but no revision is spent.
        val whileDisabled = ledger.publish(b, affectsPlan = false)
        assertNull(whileDisabled.planRevision)
        assertTrue(whileDisabled.prefixesChanged)
        assertEquals(PhysicalLanCapture(1L, b), ledger.capture())

        // A later plan-relevant update starts from the current snapshot and bumps once.
        val reenabled = ledger.publish(a, affectsPlan = true)
        assertEquals(2L, reenabled.planRevision)
        assertEquals(PhysicalLanCapture(2L, a), ledger.capture())
    }

    @Test
    fun resetDropsEveryPrefixAndAdvancesTheRevision() {
        val ledger = PhysicalLanExclusionLedger()
        ledger.publish(listOf(prefix("192.168.1.0/24")), affectsPlan = true)
        val resetRevision = ledger.reset()
        assertEquals(2L, resetRevision)
        assertEquals(PhysicalLanCapture(2L, emptyList()), ledger.capture())
    }

    /**
     * Deterministic consistency check for the capture contract: concurrent
     * publications may interleave with captures, but a captured (revision, prefixes)
     * pair must always describe the same published snapshot. A hidden two-field read
     * would eventually return a new prefix set with the previous revision.
     */
    @Test
    fun concurrentPublishAndCaptureNeverTearTheSnapshot() {
        val ledger = PhysicalLanExclusionLedger()
        val sets = listOf(
            listOf(prefix("192.168.1.0/24")),
            listOf(prefix("172.16.0.0/16")),
            listOf(prefix("10.1.0.0/16"), prefix("fd00::1/64")),
        )
        val expected = ConcurrentHashMap<Long, Set<IpPrefix>>()
        val stop = AtomicBoolean(false)
        val mismatch = java.util.concurrent.atomic.AtomicReference<String?>(null)

        val writer = Thread {
            var index = 0
            while (!stop.get()) {
                val value = sets[index % sets.size]
                ledger.publish(value, affectsPlan = true).planRevision?.let { revision ->
                    expected[revision] = value.toSet()
                }
                index++
            }
        }
        val reader = Thread {
            repeat(100_000) {
                val capture = ledger.capture()
                val published = expected[capture.revision]
                if (published != null && published != capture.prefixes.toSet()) {
                    mismatch.compareAndSet(
                        null,
                        "revision ${capture.revision} paired with ${capture.prefixes} instead of $published",
                    )
                }
            }
        }

        writer.start()
        try {
            reader.start()
            reader.join()
        } finally {
            stop.set(true)
            writer.join()
        }
        assertNull(mismatch.get())
    }

    private fun specification(
        routing: ApplicationRoutingResolution?,
        routeExpansionError: String? = null,
    ) = TunSpecification(
        addresses = emptyList(),
        routes = emptyList(),
        dnsServers = emptyList(),
        dnsDomain = "",
        mtu = 1400,
        mtuClampedForIpv6 = false,
        applicationRouting = routing,
        routeExpansionError = routeExpansionError,
    )

    private fun resolution(
        mode: ApplicationRoutingMode,
        packages: Set<String>,
    ) = ApplicationRoutingResolution(
        requestedMode = mode,
        effectiveMode = mode,
        allowedPackages = if (mode == ApplicationRoutingMode.ALLOWLIST) packages else emptySet(),
        disallowedPackages = if (mode == ApplicationRoutingMode.DENYLIST) packages else emptySet(),
        invalidApplications = emptyList(),
    )

    @Test
    fun aFailedPlanMayReuseTheOldTunOnlyWithTheSameApplicationSelection() {
        val all = specification(resolution(ApplicationRoutingMode.ALL, emptySet()))
        val allAgain = specification(resolution(ApplicationRoutingMode.ALL, emptySet()))
        val allowlist = specification(
            resolution(ApplicationRoutingMode.ALLOWLIST, setOf("com.example.browser")),
        )
        val otherAllowlist = specification(
            resolution(ApplicationRoutingMode.ALLOWLIST, setOf("com.example.chat")),
        )

        assertTrue(canReuseTunAfterPolicyFailure(all, allAgain))
        assertFalse(canReuseTunAfterPolicyFailure(all, allowlist))
        assertFalse(canReuseTunAfterPolicyFailure(allowlist, otherAllowlist))
        assertFalse(canReuseTunAfterPolicyFailure(null, all))
        // The same rule also guards a plan the planner rejected for the route limit.
        assertFalse(
            canReuseTunAfterPolicyFailure(
                all,
                specification(
                    resolution(ApplicationRoutingMode.DENYLIST, setOf("com.example.browser")),
                    routeExpansionError = "VPN routes and exclusions exceed the Android route limit",
                ),
            ),
        )
    }
}