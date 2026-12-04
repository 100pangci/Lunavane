package nova.lunavane

import org.junit.Assert.assertEquals
import org.junit.Test

class BootStartupPolicyTest {
    @Test
    fun bootOptionsAreDisabledByDefault() {
        assertEquals(
            BootStartupDecision.IGNORE,
            decideBootStartup(
                bootId = "count:1",
                settings = BootStartupSettings(),
                enabledNetworkCount = 2,
                vpnAuthorized = true,
                lastHandledBootId = null,
                suppressedBootId = null,
            ),
        )
    }

    @Test
    fun autoConnectRequiresNetworksAndVpnAuthorization() {
        val enabled = BootStartupSettings(autoConnectOnBoot = true)
        assertEquals(
            BootStartupDecision.NO_ENABLED_NETWORKS,
            decision(enabled, enabledNetworkCount = 0, vpnAuthorized = true),
        )
        assertEquals(
            BootStartupDecision.REQUEST_VPN_AUTHORIZATION,
            decision(enabled, enabledNetworkCount = 1, vpnAuthorized = false),
        )
        assertEquals(
            BootStartupDecision.CONNECT,
            decision(enabled, enabledNetworkCount = 2, vpnAuthorized = true),
        )
    }

    @Test
    fun duplicateBootAndManualDisconnectDoNotReconnect() {
        val enabled = BootStartupSettings(autoConnectOnBoot = true)
        assertEquals(
            BootStartupDecision.ALREADY_HANDLED,
            decideBootStartup(
                bootId = "count:4",
                settings = enabled,
                enabledNetworkCount = 1,
                vpnAuthorized = true,
                lastHandledBootId = "count:4",
                suppressedBootId = null,
            ),
        )
        assertEquals(
            BootStartupDecision.SUPPRESSED_AFTER_MANUAL_STOP,
            decideBootStartup(
                bootId = "count:4",
                settings = enabled,
                enabledNetworkCount = 1,
                vpnAuthorized = true,
                lastHandledBootId = null,
                suppressedBootId = "count:4",
            ),
        )
    }

    @Test
    fun startOnBootWithoutAutoConnectDoesNotStartVpn() {
        assertEquals(
            BootStartupDecision.START_ONLY,
            decision(BootStartupSettings(startOnBoot = true), enabledNetworkCount = 3, vpnAuthorized = true),
        )
    }

    private fun decision(
        settings: BootStartupSettings,
        enabledNetworkCount: Int,
        vpnAuthorized: Boolean,
    ): BootStartupDecision = decideBootStartup(
        bootId = "count:4",
        settings = settings,
        enabledNetworkCount = enabledNetworkCount,
        vpnAuthorized = vpnAuthorized,
        lastHandledBootId = null,
        suppressedBootId = null,
    )
}
