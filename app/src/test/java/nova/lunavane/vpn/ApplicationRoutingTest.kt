package nova.lunavane.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApplicationRoutingTest {
    private val ownPackage = "nova.lunavane.debug"

    @Test
    fun defaultsToAllApplicationsWithoutPackageFilters() {
        val result = resolveApplicationRouting(
            config = ApplicationRoutingConfig(),
            installedPackages = setOf("com.example.app"),
            ownPackageName = ownPackage,
        )

        assertEquals(ApplicationRoutingMode.ALL, result.effectiveMode)
        assertTrue(result.allowedPackages.isEmpty())
        assertTrue(result.disallowedPackages.isEmpty())
        assertEquals(0, result.appliedRuleCount)
    }

    @Test
    fun emptyAllowlistUsesOnlyTheHostPackage() {
        val result = resolveApplicationRouting(
            config = ApplicationRoutingConfig(ApplicationRoutingMode.ALLOWLIST),
            installedPackages = setOf("com.example.app"),
            ownPackageName = ownPackage,
        )

        assertEquals(ApplicationRoutingMode.ALLOWLIST, result.effectiveMode)
        assertEquals(setOf(ownPackage), result.allowedPackages)
        assertTrue(result.disallowedPackages.isEmpty())
        assertEquals(ApplicationRoutingFallback.EMPTY_ALLOWLIST, result.fallback)
    }

    @Test
    fun allowlistKeepsInstalledPackagesAndReportsInvalidSelections() {
        val result = resolveApplicationRouting(
            config = ApplicationRoutingConfig(
                mode = ApplicationRoutingMode.ALLOWLIST,
                packages = setOf("com.example.good", "com.example.removed", "bad package"),
            ),
            installedPackages = setOf("com.example.good", ownPackage),
            ownPackageName = ownPackage,
        )

        assertEquals(setOf("com.example.good"), result.allowedPackages)
        assertEquals(
            setOf(
                InvalidApplication("com.example.removed", InvalidApplicationReason.NOT_INSTALLED),
                InvalidApplication("bad package", InvalidApplicationReason.INVALID_PACKAGE_NAME),
            ),
            result.invalidApplications.toSet(),
        )
        assertEquals(null, result.fallback)
    }

    @Test
    fun allowlistWithOnlyStalePackagesFailsClosed() {
        val result = resolveApplicationRouting(
            config = ApplicationRoutingConfig(
                mode = ApplicationRoutingMode.ALLOWLIST,
                packages = setOf("com.example.removed"),
            ),
            installedPackages = emptySet(),
            ownPackageName = ownPackage,
        )

        assertEquals(setOf(ownPackage), result.allowedPackages)
        assertEquals(ApplicationRoutingFallback.NO_INSTALLED_ALLOWLIST_ENTRIES, result.fallback)
    }

    @Test
    fun packageQueryFailureFailsClosedForEitherListMode() {
        listOf(ApplicationRoutingMode.ALLOWLIST, ApplicationRoutingMode.DENYLIST).forEach { mode ->
            val result = resolveApplicationRouting(
                config = ApplicationRoutingConfig(
                    mode = mode,
                    packages = setOf("com.example.app"),
                ),
                installedPackages = null,
                ownPackageName = ownPackage,
            )

            assertEquals(mode, result.requestedMode)
            assertEquals(ApplicationRoutingMode.ALLOWLIST, result.effectiveMode)
            assertEquals(setOf(ownPackage), result.allowedPackages)
            assertTrue(result.disallowedPackages.isEmpty())
            assertEquals(ApplicationRoutingFallback.PACKAGE_QUERY_FAILED, result.fallback)
            assertEquals(
                InvalidApplicationReason.PACKAGE_QUERY_FAILED,
                result.invalidApplications.single().reason,
            )
        }
    }

    @Test
    fun denylistExcludesOnlyInstalledValidPackages() {
        val result = resolveApplicationRouting(
            config = ApplicationRoutingConfig(
                mode = ApplicationRoutingMode.DENYLIST,
                packages = setOf("com.example.blocked", "com.example.removed", "not valid"),
            ),
            installedPackages = setOf("com.example.blocked", ownPackage),
            ownPackageName = ownPackage,
        )

        assertEquals(ApplicationRoutingMode.DENYLIST, result.effectiveMode)
        assertEquals(setOf("com.example.blocked"), result.disallowedPackages)
        assertTrue(result.allowedPackages.isEmpty())
        assertEquals(1, result.appliedRuleCount)
    }

    @Test
    fun emptyDenylistRemainsDenylistMode() {
        val result = resolveApplicationRouting(
            config = ApplicationRoutingConfig(ApplicationRoutingMode.DENYLIST),
            installedPackages = emptySet(),
            ownPackageName = ownPackage,
        )

        assertEquals(ApplicationRoutingMode.DENYLIST, result.effectiveMode)
        assertTrue(result.disallowedPackages.isEmpty())
        assertEquals(null, result.fallback)
    }
}
