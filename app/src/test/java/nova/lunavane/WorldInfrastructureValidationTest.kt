package nova.lunavane

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorldInfrastructureValidationTest {
    @Test
    fun parsesPlanetAndMoonMetadataWithoutInferringLoadedState() {
        val planet = WorldInfo.parse(
            arrayOf(
                "1\t0123456789abcdef\t42",
                "0123456789\t198.51.100.10:9993\t[2001:db8::1]:9993",
            ),
        )
        val moon = WorldInfo.parse(arrayOf("127\tfedcba9876543210\t7", "abcdef0123\t192.0.2.1:9993"))

        assertEquals(WorldType.PLANET, planet?.type)
        assertEquals("0123456789abcdef", planet?.worldId)
        assertEquals(42L, planet?.timestamp)
        assertEquals(listOf("198.51.100.10:9993", "[2001:db8::1]:9993"), planet?.roots?.single()?.stableEndpoints)
        assertEquals(WorldType.MOON, moon?.type)
        assertEquals("fedcba9876543210", moon?.worldId)
    }

    @Test
    fun rejectsInvalidWorldHeadersAndRootRecords() {
        assertNull(WorldInfo.parse(null))
        assertNull(WorldInfo.parse(emptyArray()))
        assertNull(WorldInfo.parse(arrayOf("2\t0123456789abcdef\t1")))
        assertNull(WorldInfo.parse(arrayOf("1\t0000000000000000\t1")))
        assertNull(WorldInfo.parse(arrayOf("127\t0123456789abcde\t1")))
        assertNull(WorldInfo.parse(arrayOf("1\t0123456789abcdef\tNaN")))
        assertNull(WorldInfo.parse(arrayOf("1\t0123456789abcdef\t1", "bad-root\tendpoint")))
    }

    @Test
    fun worldIdsAreNormalizedAndZeroIdIsRejected() {
        assertEquals("abcdef0123456789", normalizeWorldId("  ABCDEF0123456789 "))
        assertNull(normalizeWorldId("0000000000000000"))
        assertNull(normalizeWorldId("0123456789abcdeg"))
        assertNull(normalizeWorldId("0123456789abcdef0"))
    }

    @Test
    fun sameIdWorldUpdatesRequireCoreSignatureValidation() {
        val current = WorldInfo(WorldType.MOON, "0123456789abcdef", 1, emptyList())
        val updated = current.copy(timestamp = 2)
        val differentWorld = updated.copy(worldId = "fedcba9876543210")

        assertTrue(isWorldUpdateRejected(current, updated, contentsEqual = false) { false })
        assertFalse(isWorldUpdateRejected(current, updated, contentsEqual = false) { true })
        assertFalse(isWorldUpdateRejected(current, updated, contentsEqual = true) {
            error("identical bytes do not need an update signature check")
        })
        assertFalse(isWorldUpdateRejected(current, differentWorld, contentsEqual = false) {
            error("a different World ID is not a same-ID update")
        })
    }
}
