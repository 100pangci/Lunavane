package nova.lunavane.vpn

/** Commands are per network and deterministic. Rebuilding a Core supplies an empty membership map. */
internal data class MembershipChanges(val leave: List<Long>, val join: List<Long>)

internal fun membershipChanges(
    desired: Set<Long>,
    current: Set<Long>,
    retry: Set<Long> = emptySet(),
): MembershipChanges {
    val replace = retry.intersect(desired).intersect(current)
    return MembershipChanges(
        leave = ((current - desired) + replace).sortedBy(Long::toULong),
        join = ((desired - current) + replace).sortedBy(Long::toULong),
    )
}

internal fun Long.networkIdText(): String = toULong().toString(16).padStart(16, '0')
