package nova.lunavane.vpn

import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkMembershipTest {
    @Test fun joinsAndLeavesOnlyChangedMembers() {
        assertEquals(MembershipChanges(listOf(1L), listOf(3L)), membershipChanges(setOf(2L, 3L), setOf(1L, 2L)))
        assertEquals(MembershipChanges(emptyList(), emptyList()), membershipChanges(setOf(1L, 2L), setOf(2L, 1L)))
    }

    @Test fun retriesOneNetworkWithoutLeavingOtherNetworks() {
        assertEquals(MembershipChanges(listOf(2L), listOf(2L)), membershipChanges(setOf(1L, 2L), setOf(1L, 2L), setOf(2L)))
    }

    @Test fun rebuildingRestoresLatestDesiredSetInUnsignedIdOrder() {
        val desiredBeforeLoss = setOf(-1L, 1L, 2L)
        val desiredDuringRecovery = desiredBeforeLoss - 1L + 3L
        val afterCoreRebuilt = membershipChanges(desiredDuringRecovery, emptySet())
        assertEquals(MembershipChanges(emptyList(), listOf(2L, 3L, -1L)), afterCoreRebuilt)
        assertEquals("ffffffffffffffff", afterCoreRebuilt.join.last().networkIdText())
    }
}
