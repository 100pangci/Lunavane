package nova.lunavane

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkProfilesTest {
    @Test
    fun migratesLegacyNetworkWithoutDuplicateAndKeepsSelection() {
        val existing = SavedNetwork("aaaaaaaaaaaaaaaa", name = "Home", createdAtMillis = 10L)
        val state = NetworkProfileState(listOf(existing), existing.networkId)

        val migrated = migrateLegacyNetwork(state, "8056C2E21C000001", nowMillis = 20L)

        assertEquals(listOf(existing, SavedNetwork("8056c2e21c000001", createdAtMillis = 20L)), migrated.profiles)
        assertEquals(existing.networkId, migrated.selectedNetworkId)
        assertEquals(migrated, migrateLegacyNetwork(migrated, "8056c2e21c000001", nowMillis = 30L))
    }

    @Test
    fun rejectsInvalidAndDuplicateNetworkIds() {
        val state = addSavedNetwork(NetworkProfileState(), "8056C2E21C000001", "Home", 10L)!!

        assertNull(addSavedNetwork(state, "8056c2e21c000001", "Duplicate", 20L))
        assertNull(addSavedNetwork(state, "not-a-network-id", "Invalid", 20L))
        assertEquals("8056c2e21c000001", state.profiles.single().networkId)
    }

    @Test
    fun renamesAndSelectsSavedNetworks() {
        val home = SavedNetwork("aaaaaaaaaaaaaaaa", "Home", createdAtMillis = 10L)
        val lab = SavedNetwork("bbbbbbbbbbbbbbbb", createdAtMillis = 20L)
        val state = NetworkProfileState(listOf(home, lab), home.networkId)

        val updated = selectSavedNetwork(renameSavedNetwork(state, lab.networkId, " Lab "), lab.networkId)

        assertEquals("Lab", updated.profiles.last().name)
        assertEquals(lab.networkId, updated.selectedNetworkId)
    }

    @Test
    fun removesSavedNetworkAndChoosesNextProfileWhenSelectedOneIsDeleted() {
        val first = SavedNetwork("aaaaaaaaaaaaaaaa", createdAtMillis = 10L)
        val selected = SavedNetwork("bbbbbbbbbbbbbbbb", createdAtMillis = 20L)
        val state = NetworkProfileState(listOf(first, selected), selected.networkId)

        val updated = removeSavedNetwork(state, selected.networkId)

        assertEquals(listOf(first), updated.profiles)
        assertEquals(first.networkId, updated.selectedNetworkId)
        assertEquals(state, removeSavedNetwork(state, "cccccccccccccccc"))
    }

    @Test
    fun recordsUseTimeAndChangesDisplayOrder() {
        val first = SavedNetwork("aaaaaaaaaaaaaaaa", createdAtMillis = 10L)
        val second = SavedNetwork("bbbbbbbbbbbbbbbb", createdAtMillis = 20L)
        val state = NetworkProfileState(listOf(first, second), first.networkId)

        val reordered = moveSavedNetwork(state, second.networkId, -1)
        val marked = markSavedNetworkUsed(reordered, second.networkId, 100L)

        assertEquals(listOf(second.copy(lastUsedAtMillis = 100L), first), marked.profiles)
        assertEquals(100L, marked.profiles.first().lastUsedAtMillis)
    }

    @Test
    fun migratesSelectedNetworkIntoEnabledSetOnlyOnce() {
        val home = SavedNetwork("aaaaaaaaaaaaaaaa", "Home", createdAtMillis = 10L)
        val other = SavedNetwork("bbbbbbbbbbbbbbbb", createdAtMillis = 20L)
        val state = NetworkProfileState(listOf(home, other), home.networkId)

        val migrated = migrateEnabledNetworkSelection(state, migrationComplete = false)

        assertEquals(setOf(home.networkId), migrated.enabledNetworkIds)
        assertEquals(
            migrated,
            migrateEnabledNetworkSelection(migrated, migrationComplete = false),
        )

        val disabled = setSavedNetworkEnabled(migrated, home.networkId, false)!!
        assertEquals(emptySet<String>(), disabled.enabledNetworkIds)
        assertEquals(
            disabled,
            migrateEnabledNetworkSelection(disabled, migrationComplete = true),
        )
    }

    @Test
    fun enableStateOnlyTracksSavedNetworksAndNormalizesIds() {
        val home = SavedNetwork("aaaaaaaaaaaaaaaa", "Home", createdAtMillis = 10L)
        val state = NetworkProfileState(listOf(home), home.networkId)

        val enabled = setSavedNetworkEnabled(state, "AAAAAAAAAAAAAAAA", true)!!
        val disabled = setSavedNetworkEnabled(enabled, home.networkId, false)!!

        assertEquals(setOf(home.networkId), enabled.enabledNetworkIds)
        assertEquals(emptySet<String>(), disabled.enabledNetworkIds)
        assertNull(setSavedNetworkEnabled(state, "bbbbbbbbbbbbbbbb", true))
        assertNull(setSavedNetworkEnabled(state, "not-a-network-id", true))
    }

    @Test
    fun routeRulesSupportAssignDisableAndClear() {
        val home = SavedNetwork("aaaaaaaaaaaaaaaa", "Home", createdAtMillis = 10L)
        val state = NetworkProfileState(listOf(home), home.networkId)

        val assigned = setSavedRouteRule(state, " 10.0.0.0/8 ", "AAAAAAAAAAAAAAAA")!!
        val disabled = setSavedRouteRule(assigned, "10.0.0.0/8", "")!!
        val cleared = setSavedRouteRule(disabled, "10.0.0.0/8", null)!!

        assertEquals(mapOf("10.0.0.0/8" to home.networkId), assigned.routeRules)
        assertEquals("", disabled.routeRules["10.0.0.0/8"])
        assertTrue(cleared.routeRules.isEmpty())
        assertNull(setSavedRouteRule(state, " ", home.networkId))
        assertNull(setSavedRouteRule(state, "10.0.0.0/8", "not-a-network-id"))
    }

    @Test
    fun removingSavedNetworkClearsItsEnabledAndRouteSelections() {
        val first = SavedNetwork("aaaaaaaaaaaaaaaa", createdAtMillis = 10L)
        val second = SavedNetwork("bbbbbbbbbbbbbbbb", createdAtMillis = 20L)
        val state = NetworkProfileState(
            profiles = listOf(first, second),
            selectedNetworkId = first.networkId,
            enabledNetworkIds = setOf(first.networkId, second.networkId),
            routeRules = mapOf(
                "10.0.0.0/8" to first.networkId,
                "192.168.0.0/16" to second.networkId,
                "disabled" to "",
            ),
        )

        val updated = removeSavedNetwork(state, first.networkId)

        assertEquals(listOf(second), updated.profiles)
        assertEquals(second.networkId, updated.selectedNetworkId)
        assertEquals(setOf(second.networkId), updated.enabledNetworkIds)
        assertEquals(
            mapOf(
                "192.168.0.0/16" to second.networkId,
                "disabled" to "",
            ),
            updated.routeRules,
        )
    }
}
