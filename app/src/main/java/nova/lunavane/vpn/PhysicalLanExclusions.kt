package nova.lunavane.vpn

/**
 * One link address reported by a `LinkProperties` callback.
 *
 * Kept platform-neutral so the normalization can be tested on the JVM without
 * touching Android's `LinkAddress`.
 */
internal data class PhysicalLanLinkAddress(
    val hostAddress: String?,
    val prefixLength: Int,
)

/**
 * The part of one network observation that feeds physical-LAN exclusions.
 *
 * [physical] is true only for VPN-capable NON-VPN Wi-Fi/Ethernet networks; the
 * service derives it from the same `NetworkCapabilities` that select the underlay.
 */
internal data class PhysicalLanObservation(
    val physical: Boolean,
    val linkAddresses: List<PhysicalLanLinkAddress>,
)

private val physicalLanRanges = listOf(
    "10.0.0.0/8",
    "172.16.0.0/12",
    "192.168.0.0/16",
    "169.254.0.0/16",
    "fc00::/7",
    "fe80::/10",
).mapNotNull { IpPrefix.parse(it) }

/**
 * Normalizes the observed physical interfaces into local LAN prefixes.
 *
 * Only private/link-local prefixes on physical Wi-Fi/Ethernet observations count.
 * The result is deduplicated but intentionally not ordered: callers compare it as
 * a set. Scope suffixes on IPv6 addresses (`fe80::1%wlan0`) are stripped before
 * parsing.
 */
internal fun normalizePhysicalLanPrefixes(
    observations: List<PhysicalLanObservation>,
): List<IpPrefix> {
    val linkAddresses = observations.flatMap { observation ->
        if (!observation.physical) emptyList() else observation.linkAddresses
    }
    return linkAddresses.mapNotNull { linkAddress ->
        val host = linkAddress.hostAddress?.substringBefore('%') ?: return@mapNotNull null
        val address = IpAddress.parse(host) ?: return@mapNotNull null
        val prefix = IpPrefix.of(address, linkAddress.prefixLength) ?: return@mapNotNull null
        prefix.takeIf { candidate ->
            physicalLanRanges.any { range ->
                range.version == candidate.version &&
                    range.contains(candidate.address) &&
                    candidate.prefixLength >= range.prefixLength
            }
        }
    }.distinct()
}

/** Result of publishing one observation-derived prefix set. */
internal data class PhysicalLanPublish(
    /** New routing revision that must replan the TUN, or null when no replan is due. */
    val planRevision: Long?,
    /** True when the normalized prefix set itself changed. */
    val prefixesChanged: Boolean,
)

/**
 * The single owner of the normalized physical LAN prefix snapshot and its routing
 * revision.
 *
 * All mutations and captures are atomic under the same intrinsic lock, so a TUN
 * plan can never combine prefixes captured during one observation generation with
 * a routing revision that already belongs to the next one. The service still holds
 * its lifecycle lock around the wider `targets`/membership snapshot; this ledger is
 * a leaf lock and never calls back into the service, which keeps the lock order
 * one-way.
 *
 * [publish] is called only from the serialized `NetworkCallback` observation path.
 * The TUN builder only reads [capture] and never writes this state back.
 */
internal class PhysicalLanExclusionLedger {
    private val lock = Any()
    private var revision = 0L
    private var prefixes: List<IpPrefix> = emptyList()

    fun revision(): Long = synchronized(lock) { revision }

    /** Bumps the revision for a target, membership, policy or session change. */
    fun bump(): Long = synchronized(lock) {
        revision += 1
        revision
    }

    /**
     * Publishes the prefixes observed by the network callback.
     *
     * [affectsPlan] is true while the user asked to exclude the physical LAN. When
     * it is false the snapshot is still kept current for a later policy change, but
     * no revision is spent because no installed plan depends on it.
     */
    fun publish(observed: List<IpPrefix>, affectsPlan: Boolean): PhysicalLanPublish =
        synchronized(lock) {
            val changed = prefixes.toSet() != observed.toSet()
            if (!changed) return@synchronized PhysicalLanPublish(null, false)
            prefixes = observed
            if (!affectsPlan) return@synchronized PhysicalLanPublish(null, true)
            revision += 1
            PhysicalLanPublish(revision, true)
        }

    /** Snapshot of the prefixes and -revision of the same logical plan version. */
    fun capture(): PhysicalLanCapture = synchronized(lock) {
        PhysicalLanCapture(revision, prefixes)
    }

    /** Ends one session generation: no prefix from the old session may survive. */
    fun reset(): Long = synchronized(lock) {
        prefixes = emptyList()
        revision += 1
        revision
    }
}

internal data class PhysicalLanCapture(
    val revision: Long,
    val prefixes: List<IpPrefix>,
)

/**
 * Whether the previously installed TUN may keep carrying traffic after the new
 * configuration could not be installed.
 *
 * The Android VPN builder owns the per-application selection and cannot change it
 * without establishing a new interface. A packet filter can enforce source,
 * destination and exclusion rules, but it cannot revoke or grant an application's
 * access. Keeping the old interface is therefore only safe when both plans select
 * the same applications; otherwise the caller must take the interface down and
 * report the policy application failure instead of silently forwarding under the
 * stale application set.
 */
internal fun canReuseTunAfterPolicyFailure(
    previous: TunSpecification?,
    next: TunSpecification,
): Boolean = previous != null && previous.applicationRouting == next.applicationRouting