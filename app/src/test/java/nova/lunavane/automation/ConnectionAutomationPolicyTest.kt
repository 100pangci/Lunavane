package nova.lunavane.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionAutomationPolicyTest {
    private val wifiNetwork = "net-wifi"
    private val cellNetwork = "net-cell"

    private fun wifi(
        ssid: String? = "Home",
        bssid: String? = "aa:bb:cc:dd:ee:ff",
        key: String = wifiNetwork,
        usable: Boolean = true,
    ) = PhysicalNetworkSnapshot(
        available = setOf(PhysicalTransport.WIFI),
        active = PhysicalTransport.WIFI,
        usable = usable,
        wifi = WifiIdentity(ssid, bssid),
        activeKey = key,
    )

    private fun cellular(key: String = cellNetwork) = PhysicalNetworkSnapshot(
        available = setOf(PhysicalTransport.CELLULAR),
        active = PhysicalTransport.CELLULAR,
        usable = true,
        wifi = WifiIdentity.UNKNOWN,
        activeKey = key,
    )

    private fun ethernet() = PhysicalNetworkSnapshot(
        available = setOf(PhysicalTransport.ETHERNET),
        active = PhysicalTransport.ETHERNET,
        usable = true,
        activeKey = "net-eth",
    )

    private fun offNetwork() = PhysicalNetworkSnapshot.EMPTY

    private val trustedHome = TrustedWifiProfile(
        id = "home-rule",
        name = "Home",
        ssid = "Home",
        matchMode = TrustedWifiMatchMode.SSID,
    )

    private fun authored(
        mobileData: Boolean = false,
        trusted: Boolean = true,
        profiles: List<TrustedWifiProfile> = listOf(trustedHome),
        networks: Boolean = true,
        timing: AutomationTiming = AutomationTiming(),
    ): ConnectionAutomationPolicy {
        val policy = ConnectionAutomationPolicy(timing)
        policy.apply(
            AutomationEvent.SettingsChanged(
                ConnectionAutomationSettings(
                    mobileDataAutoConnect = mobileData,
                    trustedWifiEnabled = trusted,
                ),
            ),
            0L,
        )
        policy.apply(AutomationEvent.TrustedProfilesChanged(profiles), 0L)
        policy.apply(AutomationEvent.EnabledNetworksChanged(networks), 0L)
        policy.apply(AutomationEvent.VpnAuthorizationChanged(true), 0L)
        return policy
    }

    /** Runs a stability timer to completion when one was armed. */
    private fun settle(policy: ConnectionAutomationPolicy, now: Long): AutomationOutcome {
        val pending = policy.snapshot().pendingStability ?: return policy.snapshot().let {
            AutomationOutcome(it, AutomationDecision.NONE)
        }
        return policy.apply(
            AutomationEvent.StabilityElapsed(pending.token),
            now + pending.delayMillis,
        )
    }

    // ------------------------------------------------------------------
    // Defaults and manual precedence
    // ------------------------------------------------------------------

    @Test
    fun defaultsMatchNothingAndNeverStartSessions() {
        val policy = ConnectionAutomationPolicy()
        policy.apply(AutomationEvent.NetworkChanged(cellular()), 0L)
        val outcome = policy.apply(AutomationEvent.VpnAuthorizationChanged(true), 1_000L)
        assertTrue(outcome.decision != AutomationDecision.CONNECT)
        assertFalse(outcome.state.settings.anyEnabled)
    }

    @Test
    fun manualDisconnectSuppressesEveryAutomationUntilNextBoot() {
        val policy = authored(mobileData = true, trusted = false)
        policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_000L)
        settle(policy, 1_000L)
        val running = policy.apply(AutomationEvent.VpnRuntimeChanged(true), 3_000L)
        assertEquals(AutomationDecision.KEEP_CONNECTED, running.decision)

        val stopped = policy.apply(AutomationEvent.ManualDisconnect, 4_000L)
        assertEquals(AutomationDecision.DISCONNECT, stopped.decision)
        assertEquals(AutomationPause.UNTIL_NEXT_BOOT, stopped.state.pause)

        // A network change must not immediately reconnect.
        val afterChange = policy.apply(AutomationEvent.VpnRuntimeChanged(false), 5_000L)
        assertEquals(AutomationDecision.PAUSED_BY_USER, afterChange.decision)
        val onNetwork = policy.apply(AutomationEvent.NetworkChanged(wifi(key = "net-other")), 6_000L)
        assertEquals(AutomationDecision.PAUSED_BY_USER, onNetwork.decision)
        assertFalse(onNetwork.state.requiresMonitor)

        // Nor does the migrated trusted-Wi-Fi state fabricate a recovery intent.
        assertNull(onNetwork.state.suspension)
        assertFalse(onNetwork.state.recoveryPending)
    }

    @Test
    fun bootClearsOnlyTheUntilNextBootPause() {
        val policy = authored(mobileData = true, trusted = false)
        policy.apply(AutomationEvent.VpnRuntimeChanged(true), 1_000L)
        policy.apply(AutomationEvent.ManualDisconnect, 1_000L)
        val booted = policy.apply(AutomationEvent.BootCompleted, 2_000L)
        assertEquals(AutomationPause.NONE, booted.state.pause)

        policy.apply(AutomationEvent.PauseAutomation(AutomationPause.EXPLICIT), 3_000L)
        val afterBoot = policy.apply(AutomationEvent.BootCompleted, 4_000L)
        assertEquals(AutomationPause.EXPLICIT, afterBoot.state.pause)
    }

    @Test
    fun explicitPauseAndResumeAreHonoured() {
        val policy = authored(mobileData = true, trusted = false)
        policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_000L)
        val pausedBeforeStart = policy.apply(AutomationEvent.PauseAutomation(), 1_100L)
        assertEquals(AutomationDecision.PAUSED_BY_USER, pausedBeforeStart.decision)
        assertNull(pausedBeforeStart.state.pendingStability)

        policy.apply(AutomationEvent.ResumeAutomation, 1_500L)
        val settled = settle(policy, 1_500L)
        assertEquals(AutomationDecision.CONNECT, settled.decision)
        policy.apply(AutomationEvent.VpnRuntimeChanged(true), 2_000L)

        // Pausing while running keeps the current session: pause only ignores rules.
        val pausedRunning = policy.apply(AutomationEvent.PauseAutomation(), 3_000L)
        assertEquals(AutomationDecision.KEEP_CONNECTED, pausedRunning.decision)
        assertEquals(AutomationPhase.CONNECTED, pausedRunning.state.phase)
        assertEquals(AutomationReason.USER_PAUSED, pausedRunning.state.reason)
    }

    // ------------------------------------------------------------------
    // Mobile data auto-connect
    // ------------------------------------------------------------------

    @Test
    fun mobileDataStartsOnlyWhenCellularIsTheActiveTransport() {
        val policy = authored(mobileData = true, trusted = false)
        // Wi-Fi present but not active: nothing starts.
        val wifiOnly = policy.apply(AutomationEvent.NetworkChanged(wifi()), 1_000L)
        assertEquals(AutomationDecision.NONE, wifiOnly.decision)

        val onCell = policy.apply(AutomationEvent.NetworkChanged(cellular()), 2_000L)
        assertEquals(AutomationDecision.NONE, onCell.decision)
        assertNotNull(onCell.state.pendingStability)

        val ready = settle(policy, 2_000L)
        assertEquals(AutomationDecision.CONNECT, ready.decision)
        assertEquals(AutomationReason.MOBILE_DATA_ACTIVE, ready.state.reason)
    }

    @Test
    fun movingFromMobileDataToOrdinaryWifiKeepsTheSession() {
        val policy = authored(mobileData = true, trusted = false)
        policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_000L)
        settle(policy, 1_000L)
        val started = policy.apply(AutomationEvent.VpnRuntimeChanged(true), 3_000L)
        assertEquals(AutomationDecision.KEEP_CONNECTED, started.decision)

        val moved = policy.apply(AutomationEvent.NetworkChanged(wifi()), 5_000L)
        assertEquals(AutomationDecision.KEEP_CONNECTED, moved.decision)
        assertFalse(moved.state.vpnRunning.not())
    }

    @Test
    fun simultaneousWifiAndCellularDoesNotTriggerMobileConnect() {
        val both = wifi().let { snapshot ->
            snapshot.copy(available = setOf(PhysicalTransport.WIFI, PhysicalTransport.CELLULAR))
        }
        val policy = authored(mobileData = true, trusted = false)
        val outcome = policy.apply(AutomationEvent.NetworkChanged(both), 1_000L)
        assertNull(outcome.state.pendingStability)
        assertEquals(AutomationDecision.NONE, outcome.decision)
    }

    @Test
    fun cellularLosingTheActiveRoleNeverConnects() {
        val policy = authored(mobileData = true, trusted = false)
        policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_000L)
        val lost = policy.apply(AutomationEvent.NetworkChanged(offNetwork()), 2_000L)
        assertEquals(AutomationDecision.WAIT_FOR_NETWORK, lost.decision)
        assertEquals(AutomationPhase.WAITING_FOR_NETWORK, lost.state.phase)
        val arrived = policy.apply(AutomationEvent.NetworkChanged(wifi()), 3_000L)
        // Wi-Fi is active, so mobile-data auto-connect must not act.
        assertEquals(AutomationDecision.NONE, arrived.decision)
    }

    // ------------------------------------------------------------------
    // Trusted Wi-Fi
    // ------------------------------------------------------------------

    @Test
    fun enteringTrustedWifiSuspendsOnlyAfterAStabilityWindow() {
        val policy = authored(trusted = true)
        policy.apply(AutomationEvent.NetworkChanged(ethernet()), 1_000L)
        policy.apply(AutomationEvent.VpnRuntimeChanged(true), 2_000L)

        val matched = policy.apply(AutomationEvent.NetworkChanged(wifi()), 3_000L)
        assertEquals(AutomationDecision.KEEP_CONNECTED, matched.decision)
        assertTrue(matched.state.matched != null)
        assertNotNull(matched.state.pendingStability)
        val token = matched.state.pendingStability!!.token

        // Roaming to another access point with the same SSID must not flap or
        // restart the window.
        val roam = policy.apply(
            AutomationEvent.NetworkChanged(wifi(bssid = "11:22:33:44:55:66", key = wifiNetwork)),
            4_000L,
        )
        assertEquals(AutomationDecision.KEEP_CONNECTED, roam.decision)
        assertEquals(token, roam.state.pendingStability?.token)
    }

    @Test
    fun theStabilityWindowOnlyCountsForTheMatchedEnvironment() {
        val policy = authored(trusted = true)
        policy.apply(AutomationEvent.NetworkChanged(wifi(key = "net-home")), 1_000L)
        policy.apply(AutomationEvent.VpnRuntimeChanged(true), 1_500L)
        val pending = policy.snapshot().pendingStability
        assertNotNull(pending)

        // A different network arrives before the window elapses: nothing suspends.
        val other = policy.apply(AutomationEvent.NetworkChanged(wifi(ssid = "Office", key = "net-off")), 2_000L)
        assertEquals(AutomationDecision.KEEP_CONNECTED, other.decision)

        // A late timer for the old environment is ignored.
        val stale = policy.apply(AutomationEvent.StabilityElapsed(pending!!.token), 2_500L)
        assertEquals(AutomationDecision.KEEP_CONNECTED, stale.decision)
    }

    @Test
    fun suspensionStopsTheSessionAndLeavingReconnects() {
        val policy = authored(trusted = true)
        policy.apply(AutomationEvent.NetworkChanged(ethernet()), 1_000L)
        policy.apply(AutomationEvent.VpnRuntimeChanged(true), 1_500L)
        val matched = policy.apply(AutomationEvent.NetworkChanged(wifi()), 2_000L)
        assertEquals(AutomationDecision.KEEP_CONNECTED, matched.decision)
        val pending = matched.state.pendingStability ?: error("expected suspend window")
        val suspend = policy.apply(
            AutomationEvent.StabilityElapsed(pending.token),
            2_000L + pending.delayMillis,
        )
        assertEquals(AutomationDecision.DISCONNECT, suspend.decision)
        assertEquals(AutomationPhase.SUSPENDED_BY_TRUSTED_WIFI, suspend.state.phase)
        assertTrue(suspend.state.recoveryPending)

        val stopped = policy.apply(AutomationEvent.VpnRuntimeChanged(false), 4_000L)
        assertEquals(AutomationDecision.SUSPENDED_BY_TRUSTED_WIFI, stopped.decision)
        assertTrue(stopped.state.recoveryPending)

        // Leaving arms the cooldown/recovery windows; drain them until the start.
        var outcome = policy.apply(AutomationEvent.NetworkChanged(ethernet()), 6_000L)
        var now = 6_000L
        repeat(4) {
            if (outcome.decision != AutomationDecision.CONNECT) {
                val window = policy.snapshot().pendingStability ?: return@repeat
                now += window.delayMillis
                outcome = policy.apply(AutomationEvent.StabilityElapsed(window.token), now)
            }
        }
        assertEquals(AutomationDecision.CONNECT, outcome.decision)
        assertEquals(AutomationReason.RECOVERY_INTENT, outcome.state.reason)
        // Issuing the start does not consume the recovery intent: only a session that
        // really starts (VpnRuntimeChanged(true)) may clear it.
        assertTrue(outcome.state.recoveryPending)
        val running = policy.apply(AutomationEvent.VpnRuntimeChanged(true), now + 1_000L)
        assertFalse(running.state.recoveryPending)
    }

    @Test
    fun movingBetweenTrustedNetworksKeepsTheSessionStopped() {
        val office = TrustedWifiProfile(
            id = "office-rule",
            name = "Office",
            ssid = "Office",
            matchMode = TrustedWifiMatchMode.SSID,
        )
        val policy = authored(trusted = true, profiles = listOf(trustedHome, office))
        policy.apply(AutomationEvent.NetworkChanged(wifi(ssid = "Home", key = "net-home")), 1_000L)
        policy.apply(AutomationEvent.VpnRuntimeChanged(true), 1_500L)
        settle(policy, 1_000L)
        policy.apply(AutomationEvent.VpnRuntimeChanged(false), 4_000L)

        val moved = policy.apply(
            AutomationEvent.NetworkChanged(wifi(ssid = "Office", bssid = null, key = "net-office")),
            6_000L,
        )
        assertEquals(AutomationDecision.SUSPENDED_BY_TRUSTED_WIFI, moved.decision)
        assertTrue(moved.state.recoveryPending)
    }

    @Test
    fun trustedUnavailableKeepsTheRecoveryIntentWithoutChurn() {
        val policy = authored(trusted = true)
        policy.apply(AutomationEvent.SettingsChanged(
            ConnectionAutomationSettings(mobileDataAutoConnect = false, trustedWifiEnabled = true),
        ), 0L)
        policy.apply(AutomationEvent.RestoreTransient(
            pause = AutomationPause.NONE,
            suspension = TrustedWifiSuspension("home-rule", recoveryIntent = true, sinceMillis = 1_000L),
            manualOverride = null,
        ), 1_000L)
        // No Wi-Fi identity readable at all (no permission): the suspension stays.
        val blocked = policy.apply(
            AutomationEvent.NetworkChanged(
                PhysicalNetworkSnapshot(
                    available = setOf(PhysicalTransport.WIFI),
                    active = PhysicalTransport.WIFI,
                    usable = true,
                    wifi = WifiIdentity.UNKNOWN,
                    activeKey = "net-unknown",
                    identityKnown = false,
                ),
            ),
            2_000L,
        )
        assertEquals(AutomationDecision.NONE, blocked.decision)
        assertTrue(blocked.state.recoveryPending)
        assertNull(blocked.state.pendingStability)
        assertEquals(AutomationPhase.WAITING_FOR_WIFI_IDENTITY, blocked.state.phase)
        val stillBlocked = policy.apply(AutomationEvent.VpnAuthorizationChanged(true), 10_000L)
        assertNull(stillBlocked.state.pendingStability)
        assertTrue(stillBlocked.state.recoveryPending)
        policy.apply(AutomationEvent.NetworkChanged(cellular()), 11_000L)
        val recovered = settle(policy, 11_000L)
        assertEquals(AutomationDecision.CONNECT, recovered.decision)
        assertEquals(AutomationReason.RECOVERY_INTENT, recovered.state.reason)
    }

    @Test
    fun bootWaitsForWifiIdentityThenRespectsTrustedMatch() {
        val policy = authored(mobileData = true)
        policy.apply(AutomationEvent.BootConnectRequested, 0L)
        val hidden = wifi(ssid = null, bssid = null).copy(
            identityKnown = false,
            available = setOf(PhysicalTransport.WIFI, PhysicalTransport.CELLULAR),
        )
        val waiting = policy.apply(AutomationEvent.NetworkChanged(hidden), 500L)
        assertEquals(AutomationPhase.WAITING_FOR_WIFI_IDENTITY, waiting.state.phase)
        assertTrue(waiting.state.bootIntent)
        assertNull(waiting.state.matched)
        assertNull(waiting.state.pendingStability)
        val visible = policy.apply(AutomationEvent.NetworkChanged(wifi()), 5_000L)
        assertEquals(AutomationDecision.SUSPENDED_BY_TRUSTED_WIFI, visible.decision)
        assertTrue(visible.state.recoveryPending)
        policy.apply(AutomationEvent.NetworkChanged(wifi(ssid = "Cafe")), 6_000L)
        assertEquals(AutomationDecision.CONNECT, settle(policy, 6_000L).decision)
    }

    @Test
    fun redactionInvalidatesAnAlreadyArmedBootTimer() {
        val policy = authored()
        policy.apply(AutomationEvent.BootConnectRequested, 0L)
        val cafe = wifi(ssid = "Cafe")
        val pending = policy.apply(AutomationEvent.NetworkChanged(cafe), 100L)
        val token = checkNotNull(pending.state.pendingStability).token
        policy.apply(AutomationEvent.NetworkChanged(cafe.copy(identityKnown = false)), 250L)
        val stale = policy.apply(AutomationEvent.StabilityElapsed(token), 950L)
        assertEquals(AutomationReason.WIFI_IDENTITY_UNAVAILABLE, stale.state.reason)
        assertNull(stale.state.pendingStability)
        policy.apply(AutomationEvent.NetworkChanged(cafe), 1_000L)
        assertEquals(AutomationDecision.CONNECT, settle(policy, 1_000L).decision)
    }

    @Test
    fun onlyAnApplicableExactRuleNeedsAnUnmaskedBssid() {
        val exact = trustedHome.copy(
            matchMode = TrustedWifiMatchMode.SSID_AND_BSSID,
            bssids = setOf("aa:bb:cc:dd:ee:ff"),
        )
        val policy = authored(profiles = listOf(exact))
        policy.apply(AutomationEvent.BootConnectRequested, 0L)
        for (masked in listOf(null, "02:00:00:00:00:00", "00:00:00:00:00:00")) {
            val blocked = policy.apply(AutomationEvent.NetworkChanged(wifi(bssid = masked)), 1_000L)
            assertEquals(AutomationPhase.WAITING_FOR_WIFI_IDENTITY, blocked.state.phase)
            assertNull(blocked.state.pendingStability)
        }
        policy.apply(AutomationEvent.NetworkChanged(wifi(ssid = "Cafe", bssid = null)), 2_000L)
        assertEquals(AutomationDecision.CONNECT, settle(policy, 2_000L).decision)
    }

    @Test
    fun disabledOrRemovedRulesNeverBlockBoot() {
        val policy = authored()
        policy.apply(AutomationEvent.BootConnectRequested, 0L)
        val unknown = wifi(ssid = null, bssid = null)
        policy.apply(AutomationEvent.NetworkChanged(unknown), 1_000L)
        for (profiles in listOf(listOf(trustedHome.copy(enabled = false)), emptyList())) {
            val ready = policy.apply(AutomationEvent.TrustedProfilesChanged(profiles), 1_100L)
            assertNotNull(ready.state.pendingStability)
        }
        assertEquals(AutomationDecision.CONNECT, settle(policy, 1_100L).decision)
    }

    @Test
    fun switchingOffWifiMatchingReleasesOnlyThePendingBootRequest() {
        val policy = authored()
        policy.apply(AutomationEvent.BootConnectRequested, 0L)
        val waiting = policy.apply(AutomationEvent.NetworkChanged(wifi(ssid = null)), 100L)
        assertEquals(AutomationPhase.WAITING_FOR_WIFI_IDENTITY, waiting.state.phase)
        policy.apply(AutomationEvent.SettingsChanged(ConnectionAutomationSettings()), 200L)
        val start = settle(policy, 200L)
        assertEquals(AutomationDecision.CONNECT, start.decision)
        assertEquals(AutomationReason.BOOT_INTENT, start.state.reason)
        assertFalse(policy.apply(AutomationEvent.VpnRuntimeChanged(true), 1_500L).state.bootIntent)
    }

    @Test
    fun manualConnectBypassesUnreadableWifiAndRunningVpnStaysUp() {
        val policy = authored()
        policy.apply(AutomationEvent.BootConnectRequested, 0L)
        policy.apply(AutomationEvent.NetworkChanged(wifi(ssid = null, bssid = null)), 100L)
        policy.apply(AutomationEvent.ManualConnect, 500L)
        assertEquals(AutomationDecision.CONNECT, settle(policy, 500L).decision)
        policy.apply(AutomationEvent.VpnRuntimeChanged(true), 1_500L)
        val blocked = policy.apply(AutomationEvent.NetworkChanged(wifi().copy(identityKnown = false)), 2_000L)
        assertNull(blocked.state.matched)
        assertNull(blocked.state.pendingStability)
        assertEquals(AutomationDecision.KEEP_CONNECTED, blocked.decision)
    }

    @Test
    fun manualDisconnectWhileWaitingCancelsTheDeferredBootStart() {
        val policy = authored(mobileData = true)
        policy.apply(AutomationEvent.BootConnectRequested, 0L)
        policy.apply(AutomationEvent.NetworkChanged(wifi(ssid = null)), 100L)
        policy.apply(AutomationEvent.ManualDisconnect, 200L)
        val changed = policy.apply(AutomationEvent.NetworkChanged(cellular()), 2_000L)
        assertFalse(changed.state.bootIntent)
        assertNull(changed.state.pendingStability)
        assertEquals(AutomationDecision.PAUSED_BY_USER, changed.decision)
    }

    @Test
    fun sameSsidWithoutExactBssidDoesNotMatchAnExactRule() {
        val exact = TrustedWifiProfile(
            id = "exact-rule",
            name = "Home exact",
            ssid = "Home",
            bssids = setOf("aa:bb:cc:dd:ee:ff"),
            matchMode = TrustedWifiMatchMode.SSID_AND_BSSID,
        )
        val policy = authored(trusted = true, profiles = listOf(exact))
        policy.apply(AutomationEvent.NetworkChanged(ethernet()), 1_000L)
        policy.apply(AutomationEvent.VpnRuntimeChanged(true), 1_500L)
        val other = policy.apply(
            AutomationEvent.NetworkChanged(wifi(bssid = "11:22:33:44:55:66")),
            2_000L,
        )
        assertNull(other.state.matched)
        assertEquals(AutomationDecision.KEEP_CONNECTED, other.decision)
    }

    @Test
    fun maskedOrMissingIdentityIsNeverTrusted() {
        val exact = TrustedWifiProfile(
            id = "exact-rule",
            name = "Home exact",
            ssid = "Home",
            bssids = setOf("aa:bb:cc:dd:ee:ff"),
            matchMode = TrustedWifiMatchMode.SSID_AND_BSSID,
        )
        val policy = authored(trusted = true, profiles = listOf(exact))
        policy.apply(AutomationEvent.NetworkChanged(ethernet()), 1_000L)
        policy.apply(AutomationEvent.VpnRuntimeChanged(true), 1_500L)

        // A masked BSSID read from the platform never matches an exact rule.
        val masked = policy.apply(
            AutomationEvent.NetworkChanged(wifi(bssid = "02:00:00:00:00:00")),
            2_000L,
        )
        assertNull(masked.state.matched)
        val missing = policy.apply(
            AutomationEvent.NetworkChanged(wifi(ssid = null, bssid = null, key = "net-x")),
            3_000L,
        )
        assertNull(missing.state.matched)
        // The real access point still matches.
        val real = policy.apply(
            AutomationEvent.NetworkChanged(wifi(bssid = "aa:bb:cc:dd:ee:ff", key = "net-y")),
            4_000L,
        )
        assertNotNull(real.state.matched)
    }

    @Test
    fun manualConnectOnTrustedWifiCreatesATemporaryOverride() {
        val policy = authored(trusted = true)
        policy.apply(AutomationEvent.NetworkChanged(wifi()), 1_000L)
        val forced = policy.apply(AutomationEvent.ManualConnect, 2_000L)
        assertNotNull(forced.state.manualOverride)
        assertEquals(AutomationDecision.NONE, forced.decision)
        val pending = policy.snapshot().pendingStability ?: error("expected connect window")
        val started = policy.apply(
            AutomationEvent.StabilityElapsed(pending.token),
            2_000L + pending.delayMillis,
        )
        assertEquals(AutomationDecision.CONNECT, started.decision)
        assertEquals(AutomationReason.MANUAL_CONNECT, started.state.reason)

        val running = policy.apply(AutomationEvent.VpnRuntimeChanged(true), 4_000L)
        assertEquals(AutomationDecision.KEEP_CONNECTED, running.decision)
        assertEquals(AutomationReason.TRUSTED_WIFI_OVERRIDE, running.state.reason)
        // The session must not be suspended for the same trusted network.
        val stay = policy.apply(AutomationEvent.NetworkChanged(wifi(key = wifiNetwork)), 6_000L)
        assertEquals(AutomationDecision.KEEP_CONNECTED, stay.decision)
    }

    @Test
    fun theOverrideEndsWhenTheNetworkChanges() {
        val policy = authored(trusted = true)
        policy.apply(AutomationEvent.NetworkChanged(wifi()), 1_000L)
        policy.apply(AutomationEvent.ManualConnect, 2_000L)
        val pending = policy.snapshot().pendingStability ?: error("expected connect window")
        policy.apply(AutomationEvent.StabilityElapsed(pending.token), 2_000L + pending.delayMillis)
        policy.apply(AutomationEvent.VpnRuntimeChanged(true), 4_000L)

        val other = policy.apply(AutomationEvent.NetworkChanged(ethernet()), 5_000L)
        assertNull(other.state.manualOverride)
        assertEquals(AutomationDecision.KEEP_CONNECTED, other.decision)
    }

    // ------------------------------------------------------------------
    // Boot, authorization, enabled set
    // ------------------------------------------------------------------

    @Test
    fun bootConnectWaitsForAuthorization() {
        val policy = ConnectionAutomationPolicy()
        policy.apply(AutomationEvent.SettingsChanged(ConnectionAutomationSettings()), 0L)
        policy.apply(AutomationEvent.BootConnectRequested, 1_000L)
        policy.apply(AutomationEvent.NetworkChanged(ethernet()), 2_000L)
        val denied = policy.apply(AutomationEvent.VpnAuthorizationChanged(false), 3_000L)
        assertEquals(AutomationDecision.WAIT_FOR_PERMISSION, denied.decision)
        assertEquals(AutomationPhase.WAITING_FOR_PERMISSION, denied.state.phase)

        val granted = policy.apply(AutomationEvent.VpnAuthorizationChanged(true), 4_000L)
        assertEquals(AutomationDecision.NONE, granted.decision)
        assertNotNull(granted.state.pendingStability)
        val ready = settle(policy, 4_000L)
        assertEquals(AutomationDecision.CONNECT, ready.decision)
        assertEquals(AutomationReason.BOOT_INTENT, ready.state.reason)
    }

    @Test
    fun bootOnTrustedWifiHoldsTheStartAndConnectsAfterLeaving() {
        val policy = authored(trusted = true)
        policy.apply(AutomationEvent.BootConnectRequested, 1_000L)
        val trusted = policy.apply(AutomationEvent.NetworkChanged(wifi()), 2_000L)
        assertEquals(AutomationDecision.SUSPENDED_BY_TRUSTED_WIFI, trusted.decision)
        assertEquals(AutomationPhase.SUSPENDED_BY_TRUSTED_WIFI, trusted.state.phase)
        assertFalse(trusted.state.vpnRunning)

        val left = policy.apply(AutomationEvent.NetworkChanged(ethernet()), 3_000L)
        assertNotNull(left.state.pendingStability)

        // Drain the stability/cooldown windows until the recovery start is issued.
        var outcome = left
        var now = 3_000L
        repeat(4) {
            if (outcome.decision != AutomationDecision.CONNECT) {
                val pending = policy.snapshot().pendingStability ?: return@repeat
                now += pending.delayMillis
                outcome = policy.apply(AutomationEvent.StabilityElapsed(pending.token), now)
            }
        }
        assertEquals(AutomationDecision.CONNECT, outcome.decision)
        assertEquals(AutomationReason.RECOVERY_INTENT, outcome.state.reason)
    }

    @Test
    fun anEmptyEnabledSetNeverStartsASession() {
        val policy = authored(mobileData = true, trusted = false, networks = false)
        policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_000L)
        settle(policy, 1_000L)
        val outcome = policy.apply(AutomationEvent.EnabledNetworksChanged(false), 3_000L)
        assertEquals(AutomationDecision.NONE, outcome.decision)
        assertEquals(AutomationReason.NO_ENABLED_NETWORKS, outcome.state.reason)
        assertFalse(outcome.state.bootIntent)
    }

    // ------------------------------------------------------------------
    // Concurrency / debounce
    // ------------------------------------------------------------------

    @Test
    fun duplicateAndOutOfOrderCallbacksDoNotFlap() {
        val policy = authored(mobileData = true, trusted = false)
        val first = policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_000L)
        val duplicate = policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_010L)
        assertEquals(AutomationDecision.NONE, duplicate.decision)
        assertEquals(first.state.pendingStability?.token, duplicate.state.pendingStability?.token)

        // A late "nothing active" snapshot for an older network must be superseded by
        // the next real snapshot, not produce a start.
        policy.apply(AutomationEvent.NetworkChanged(offNetwork()), 1_100L)
        val again = policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_200L)
        assertNotNull(again.state.pendingStability)
    }

    @Test
    fun fastFlappingBetweenNetworksRestartsOnlyTheLatestWindow() {
        val policy = authored(trusted = true)
        policy.apply(AutomationEvent.NetworkChanged(ethernet()), 1_000L)
        policy.apply(AutomationEvent.VpnRuntimeChanged(true), 1_500L)
        policy.apply(AutomationEvent.NetworkChanged(wifi(key = "net-a")), 2_000L)
        val tokenA = policy.snapshot().pendingStability?.token
        // Back on an ordinary network: the trusted window is dropped, not confirmed.
        val back = policy.apply(AutomationEvent.NetworkChanged(ethernet()), 2_100L)
        assertNull(back.state.pendingStability)
        assertEquals(AutomationDecision.KEEP_CONNECTED, back.decision)
        val again = policy.apply(AutomationEvent.NetworkChanged(wifi(key = "net-b")), 2_200L)
        val tokenB = again.state.pendingStability?.token
        assertNotNull(tokenB)
        assertTrue(tokenA != tokenB)

        // A late timer from the discarded window must never suspend.
        val stale = policy.apply(AutomationEvent.StabilityElapsed(tokenA!!), 2_300L)
        assertEquals(AutomationDecision.KEEP_CONNECTED, stale.decision)
        assertEquals(AutomationPhase.CONNECTED, stale.state.phase)
        assertNull(stale.state.suspension)
    }

    @Test
    fun commandsInFlightAreNeverDuplicated() {
        val policy = authored(mobileData = true, trusted = false)
        policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_000L)
        val window = policy.snapshot().pendingStability ?: error("expected connect window")
        val start = policy.apply(AutomationEvent.StabilityElapsed(window.token), 2_000L)
        assertEquals(AutomationDecision.CONNECT, start.decision)
        assertEquals(VpnTransition.STARTING, start.state.transition)

        val retrigger = policy.apply(AutomationEvent.NetworkChanged(cellular()), 2_200L)
        assertEquals(AutomationDecision.NONE, retrigger.decision)
        assertEquals(VpnTransition.STARTING, retrigger.state.transition)

        val failed = policy.apply(AutomationEvent.CommandFailed(VpnTransition.STARTING), 2_500L)
        assertEquals(AutomationDecision.NONE, failed.decision)
        assertEquals(AutomationReason.START_BACKOFF, failed.state.reason)
        // The same environment must not retry in a loop.
        val retry = policy.apply(AutomationEvent.NetworkChanged(cellular()), 3_000L)
        assertEquals(AutomationDecision.NONE, retry.decision)
        assertNull(retry.state.pendingStability)
        // A different network clears the backoff and arms a fresh window.
        val other = policy.apply(AutomationEvent.NetworkChanged(cellular(key = "net-cell-2")), 4_000L)
        assertNotNull(other.state.pendingStability)
    }

    @Test
    fun aStartCooldownAppliesAfterASuspension() {
        val policy = authored(trusted = true)
        policy.apply(AutomationEvent.NetworkChanged(ethernet()), 1_000L)
        policy.apply(AutomationEvent.VpnRuntimeChanged(true), 1_500L)
        val matched = policy.apply(AutomationEvent.NetworkChanged(wifi()), 2_000L)
        val pending = matched.state.pendingStability ?: error("expected suspend window")
        val suspendedAt = 2_000L + pending.delayMillis
        policy.apply(AutomationEvent.StabilityElapsed(pending.token), suspendedAt)
        policy.apply(AutomationEvent.VpnRuntimeChanged(false), 4_000L)

        // Leaving immediately after a stop must respect the cooldown window.
        val left = policy.apply(AutomationEvent.NetworkChanged(ethernet()), 4_100L)
        assertEquals(AutomationDecision.WAIT_FOR_NETWORK, left.decision)
        val window = left.state.pendingStability ?: error("expected cooldown window")
        // The window never ends before the cooldown itself.
        assertTrue(window.delayMillis > 0)
        val later = policy.apply(AutomationEvent.StabilityElapsed(window.token), suspendedAt + 4_000L)
        // Once both the cooldown and the environment stability have elapsed the
        // recovery start is issued.
        if (later.decision != AutomationDecision.CONNECT) {
            val second = later.state.pendingStability ?: error("expected connect window")
            val started = policy.apply(
                AutomationEvent.StabilityElapsed(second.token),
                suspendedAt + 4_000L + second.delayMillis,
            )
            assertEquals(AutomationDecision.CONNECT, started.decision)
        }
    }

    @Test
    fun aTransitionWithoutARuntimeChangeIsResolvedAsFailed() {
        val policy = authored(mobileData = true, trusted = false)
        policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_000L)
        val first = policy.snapshot().pendingStability ?: error("expected connect window")
        val started = policy.apply(AutomationEvent.StabilityElapsed(first.token), 2_000L)
        assertEquals(AutomationDecision.CONNECT, started.decision)
        val timeout = policy.apply(
            AutomationEvent.TransitionTimedOut(VpnTransition.STARTING),
            3_000L,
        )
        assertEquals(VpnTransition.IDLE, timeout.state.transition)
        assertEquals(AutomationReason.START_BACKOFF, timeout.state.reason)
        // A lost command counts as a failed start for this exact environment.
        assertEquals(timeout.state.physical.environmentKey, timeout.state.failedStartKey)
    }

    @Test
    fun aControllerTimeoutCountsAsOneFailureAfterThePolicyDeadline() {
        val policy = authored(mobileData = true, trusted = false)
        policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_000L)
        val window = policy.snapshot().pendingStability!!
        val startedAt = 1_000L + window.delayMillis
        assertEquals(AutomationDecision.CONNECT, settle(policy, 1_000L).decision)

        val timedOutAt = startedAt + 25_000L
        val timeout = policy.apply(AutomationEvent.TransitionTimedOut(VpnTransition.STARTING), timedOutAt)
        assertEquals(1, timeout.state.startFailureCount)
        assertEquals(timedOutAt + 5_000L, timeout.state.retryAtMillis)
        val duplicate = policy.apply(AutomationEvent.TransitionTimedOut(VpnTransition.STARTING), timedOutAt + 1L)
        assertEquals(timeout.state, duplicate.state)
        assertEquals(AutomationDecision.NONE, duplicate.decision)
    }

    @Test
    fun aLateStartFailureDoesNotCancelAStopInFlight() {
        val policy = authored(mobileData = true, trusted = false)
        policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_000L)
        assertEquals(AutomationDecision.CONNECT, settle(policy, 1_000L).decision)
        val stopping = policy.apply(AutomationEvent.ManualDisconnect, 2_000L)
        assertEquals(VpnTransition.STOPPING, stopping.state.transition)

        val late = policy.apply(AutomationEvent.CommandFailed(VpnTransition.STARTING), 2_100L)
        assertEquals(stopping.state, late.state)
        assertEquals(AutomationDecision.NONE, late.decision)
    }

    @Test
    fun bootOnlyConnectRetriesOnWifiAndClearsIntentAfterSuccess() {
        val policy = authored(mobileData = false, trusted = false)
        policy.apply(AutomationEvent.NetworkChanged(wifi()), 1_000L)
        policy.apply(AutomationEvent.BootConnectRequested, 1_100L)
        assertEquals(AutomationDecision.CONNECT, settle(policy, 1_100L).decision)
        val failed = policy.apply(AutomationEvent.CommandFailed(VpnTransition.STARTING), 2_000L)
        assertTrue(failed.state.bootIntent)
        assertTrue(failed.state.requiresMonitor)
        assertEquals(7_000L, failed.state.retryAtMillis)
        val retry = policy.apply(AutomationEvent.RetryElapsed, failed.state.retryAtMillis)
        val restarted = if (retry.decision == AutomationDecision.CONNECT) retry
            else settle(policy, failed.state.retryAtMillis)
        assertEquals(AutomationDecision.CONNECT, restarted.decision)

        val connected = policy.apply(AutomationEvent.VpnRuntimeChanged(true), 8_000L)
        assertFalse(connected.state.bootIntent)
        val disconnected = policy.apply(AutomationEvent.VpnRuntimeChanged(false), 9_000L)
        assertEquals(AutomationDecision.NONE, disconnected.decision)
        assertFalse(disconnected.state.requiresMonitor)
    }

    @Test
    fun staleSuspensionIsNotRecreatedAfterRestartAndBoot() {
        val policy = authored(trusted = true, mobileData = true)
        policy.apply(AutomationEvent.RestoreTransient(
            pause = AutomationPause.NONE,
            suspension = TrustedWifiSuspension("home-rule", recoveryIntent = true, sinceMillis = 1_000L),
            manualOverride = null,
        ), 0L)
        val cell = policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_000L)
        assertTrue(cell.state.recoveryPending)
        // The recovery intent wins over mobile data once the windows elapse: it is
        // the user's outstanding expectation from the discarded session.
        var outcome = cell
        var now = 1_000L
        repeat(4) {
            if (outcome.decision != AutomationDecision.CONNECT) {
                val pending = policy.snapshot().pendingStability ?: return@repeat
                now += pending.delayMillis
                outcome = policy.apply(AutomationEvent.StabilityElapsed(pending.token), now)
            }
        }
        assertEquals(AutomationDecision.CONNECT, outcome.decision)
        assertEquals(AutomationReason.RECOVERY_INTENT, outcome.state.reason)
        assertTrue(outcome.state.recoveryPending)
        val running = policy.apply(AutomationEvent.VpnRuntimeChanged(true), now + 1_000L)
        assertFalse(running.state.recoveryPending)
    }

    @Test
    fun dualSimUnderlaySwitchKeepsTheDecisionStable() {
        val policy = authored(mobileData = true, trusted = false)
        policy.apply(AutomationEvent.NetworkChanged(cellular(key = "sim-1")), 1_000L)
        settle(policy, 1_000L)
        policy.apply(AutomationEvent.VpnRuntimeChanged(true), 3_000L)
        // SIM switching: a different cellular handle, same transport.
        val switched = policy.apply(AutomationEvent.NetworkChanged(cellular(key = "sim-2")), 6_000L)
        assertEquals(AutomationDecision.KEEP_CONNECTED, switched.decision)
        assertEquals(AutomationPhase.CONNECTED, switched.state.phase)
    }

    @Test
    fun vpnDataNetworkIsNeverTreatedAsPhysical() {
        // The monitor filters VPN transports before the policy sees them; this test
        // pins the contract that a snapshot with no active physical network cannot
        // start a session even with every automation feature on.
        val policy = authored(mobileData = true, trusted = true)
        val outcome = policy.apply(AutomationEvent.NetworkChanged(offNetwork()), 1_000L)
        assertTrue(outcome.decision != AutomationDecision.CONNECT)
        assertEquals(AutomationDecision.WAIT_FOR_NETWORK, outcome.decision)
    }

    // ------------------------------------------------------------------
    // Pre-release hardening regressions
    // ------------------------------------------------------------------

    @Test
    fun manualDisconnectDuringStartingCancelsTheDeliveredStart() {
        val policy = authored(mobileData = true, trusted = false)
        policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_000L)
        val started = settle(policy, 1_000L)
        assertEquals(AutomationDecision.CONNECT, started.decision)
        assertEquals(VpnTransition.STARTING, started.state.transition)

        // The start was already delivered, so the latest manual intent must still
        // produce a DISCONNECT instead of waiting for the start to surface.
        val stopped = policy.apply(AutomationEvent.ManualDisconnect, 2_500L)
        assertEquals(AutomationDecision.DISCONNECT, stopped.decision)
        // The intent is consumed into an explicit STOPPING transition, so a later
        // "not running" report can complete it and no second stop is ever issued.
        assertEquals(VpnTransition.STOPPING, stopped.state.transition)
        assertFalse(stopped.state.forceStop)
        assertEquals(AutomationPause.UNTIL_NEXT_BOOT, stopped.state.pause)

        val repeated = policy.apply(AutomationEvent.NetworkChanged(cellular()), 2_600L)
        assertTrue(repeated.decision != AutomationDecision.DISCONNECT)
        val confirmed = policy.apply(AutomationEvent.VpnRuntimeChanged(false), 2_700L)
        assertEquals(VpnTransition.IDLE, confirmed.state.transition)
    }

    @Test
    fun cancelConnectWithdrawsTheStartWithoutPausingAutomation() {
        val policy = authored(mobileData = true, trusted = false)
        policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_000L)
        val started = settle(policy, 1_000L)
        assertEquals(AutomationDecision.CONNECT, started.decision)

        val cancelled = policy.apply(AutomationEvent.CancelConnect, 2_500L)
        assertEquals(AutomationDecision.DISCONNECT, cancelled.decision)
        assertEquals(AutomationPause.NONE, cancelled.state.pause)
        assertFalse(cancelled.state.pausedByUser)
        assertEquals(VpnTransition.STOPPING, cancelled.state.transition)
        assertFalse(cancelled.state.forceStop)
    }

    @Test
    fun cancelConnectWhileWaitingForNetworkDoesNotStartLater() {
        val policy = authored(mobileData = true, trusted = false)
        val waiting = policy.apply(AutomationEvent.NetworkChanged(offNetwork()), 1_000L)
        assertEquals(AutomationDecision.WAIT_FOR_NETWORK, waiting.decision)

        val cancelled = policy.apply(AutomationEvent.CancelConnect, 1_100L)
        assertTrue(cancelled.decision != AutomationDecision.CONNECT)
        assertEquals(AutomationPause.NONE, cancelled.state.pause)
    }

    @Test
    fun aStartThatNeverRunsIsRecordedAsAFailure() {
        val policy = authored(mobileData = true, trusted = false)
        policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_000L)
        val started = settle(policy, 1_000L)
        assertEquals(AutomationDecision.CONNECT, started.decision)

        // The service reports "not running" before the start was ever observed as
        // running: that attempt failed and must enter the bounded retry path.
        val failed = policy.apply(AutomationEvent.VpnRuntimeChanged(false), 2_000L)
        assertEquals(VpnTransition.IDLE, failed.state.transition)
        assertEquals(failed.state.physical.environmentKey, failed.state.failedStartKey)
        assertEquals(1, failed.state.startFailureCount)
        assertEquals(AutomationReason.START_BACKOFF, failed.state.reason)
    }

    @Test
    fun cancelledStartingSessionConvergesWithoutRepeatedStopCommands() {
        val policy = authored(mobileData = false, trusted = false)
        policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_000L)
        policy.apply(AutomationEvent.ManualConnect, 1_100L)
        val started = settle(policy, 1_100L)
        assertEquals(AutomationDecision.CONNECT, started.decision)
        assertEquals(VpnTransition.STARTING, started.state.transition)

        // STARTING -> CancelConnect -> exactly one DISCONNECT -> STOPPING.
        val cancelled = policy.apply(AutomationEvent.CancelConnect, 2_000L)
        assertEquals(AutomationDecision.DISCONNECT, cancelled.decision)
        assertEquals(VpnTransition.STOPPING, cancelled.state.transition)
        assertFalse(cancelled.state.forceStop)

        // Repeated network events must neither re-send the stop nor leave STOPPING.
        repeat(3) { index ->
            val repeated = policy.apply(
                AutomationEvent.NetworkChanged(cellular()),
                2_100L + index,
            )
            assertEquals(AutomationDecision.NONE, repeated.decision)
            assertEquals(VpnTransition.STOPPING, repeated.state.transition)
        }

        // The VPN never reported running; its completion still ends STOPPING.
        val confirmed = policy.apply(AutomationEvent.VpnRuntimeChanged(false), 2_500L)
        assertEquals(VpnTransition.IDLE, confirmed.state.transition)
        assertEquals(AutomationDecision.NONE, confirmed.decision)
        assertFalse(confirmed.state.vpnRunning)
    }

    @Test
    fun lateStartSuccessDoesNotOverrideACancel() {
        val policy = authored(mobileData = false, trusted = false)
        policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_000L)
        policy.apply(AutomationEvent.ManualConnect, 1_100L)
        settle(policy, 1_100L)
        val cancelled = policy.apply(AutomationEvent.CancelConnect, 2_000L)
        assertEquals(VpnTransition.STOPPING, cancelled.state.transition)

        // The delayed STARTING success belongs to the generation the cancel just
        // stopped. It may be recorded, but it must not resurrect the session.
        val late = policy.apply(AutomationEvent.VpnRuntimeChanged(true), 2_100L)
        assertTrue(late.state.vpnRunning)
        assertEquals(VpnTransition.STOPPING, late.state.transition)
        assertTrue(late.decision != AutomationDecision.CONNECT)
        assertTrue(late.decision != AutomationDecision.KEEP_CONNECTED)

        val redundant = policy.apply(AutomationEvent.VpnRuntimeChanged(true), 2_200L)
        assertEquals(VpnTransition.STOPPING, redundant.state.transition)
        assertTrue(redundant.decision != AutomationDecision.CONNECT)

        val completed = policy.apply(AutomationEvent.VpnRuntimeChanged(false), 2_300L)
        assertEquals(VpnTransition.IDLE, completed.state.transition)
        assertFalse(completed.state.vpnRunning)
    }

    @Test
    fun stopFailureAndTimeoutLeaveARecoverableState() {
        val policy = authored(mobileData = false, trusted = false)
        policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_000L)
        policy.apply(AutomationEvent.ManualConnect, 1_100L)
        settle(policy, 1_100L)
        policy.apply(AutomationEvent.CancelConnect, 2_000L)

        // A delivery failure ends STOPPING without inventing a running session.
        val failed = policy.apply(AutomationEvent.CommandFailed(VpnTransition.STOPPING), 2_100L)
        assertEquals(VpnTransition.IDLE, failed.state.transition)
        assertFalse(failed.state.forceStop)

        // The user can immediately ask for a fresh connection again.
        val reconnect = policy.apply(AutomationEvent.ManualConnect, 2_200L)
        assertTrue(
            reconnect.decision == AutomationDecision.CONNECT ||
                reconnect.decision == AutomationDecision.WAIT_FOR_NETWORK,
        )
        val started = settle(policy, 2_200L)
        assertEquals(AutomationDecision.CONNECT, started.decision)
        assertEquals(VpnTransition.STARTING, started.state.transition)

        // A stop timeout for a session that did report running keeps that fact and
        // does not repeat the stop on its own.
        policy.apply(AutomationEvent.VpnRuntimeChanged(true), 6_000L)
        val stopping = policy.apply(AutomationEvent.ManualDisconnect, 6_100L)
        assertEquals(AutomationDecision.DISCONNECT, stopping.decision)
        assertEquals(VpnTransition.STOPPING, stopping.state.transition)
        // A repeated manual stop while the stop is in flight is consumed, not sent.
        val repeatedStop = policy.apply(AutomationEvent.ManualDisconnect, 6_150L)
        assertEquals(AutomationDecision.NONE, repeatedStop.decision)
        assertEquals(VpnTransition.STOPPING, repeatedStop.state.transition)
        assertFalse(repeatedStop.state.forceStop)
        val timedOut = policy.apply(AutomationEvent.TransitionTimedOut(VpnTransition.STOPPING), 6_500L)
        assertEquals(VpnTransition.IDLE, timedOut.state.transition)
        assertTrue(timedOut.state.vpnRunning)
        assertTrue(timedOut.decision != AutomationDecision.DISCONNECT)

        // The latest manual intent can still issue a new stop.
        val retried = policy.apply(AutomationEvent.ManualDisconnect, 6_600L)
        assertEquals(AutomationDecision.DISCONNECT, retried.decision)
        assertEquals(VpnTransition.STOPPING, retried.state.transition)
    }

    @Test
    fun cancelClearsTheRecoveryIntent() {
        val policy = authored(trusted = true)
        policy.apply(
            AutomationEvent.RestoreTransient(
                pause = AutomationPause.NONE,
                suspension = TrustedWifiSuspension(
                    profileId = "home-rule",
                    recoveryIntent = true,
                    sinceMillis = 1_000L,
                ),
                manualOverride = null,
            ),
            0L,
        )
        policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_000L)
        val recoveryStart = settle(policy, 1_000L)
        assertEquals(AutomationDecision.CONNECT, recoveryStart.decision)
        assertTrue(recoveryStart.state.recoveryPending)

        val cancelled = policy.apply(AutomationEvent.CancelConnect, 1_900L)
        assertEquals(AutomationDecision.DISCONNECT, cancelled.decision)
        assertFalse(cancelled.state.recoveryPending)
        assertNull(cancelled.state.suspension)

        policy.apply(AutomationEvent.VpnRuntimeChanged(false), 2_000L)
        val afterChange = policy.apply(AutomationEvent.NetworkChanged(cellular(key = "cell-2")), 2_100L)
        assertTrue(afterChange.decision != AutomationDecision.CONNECT)
        assertFalse(afterChange.state.recoveryPending)
    }

    @Test
    fun failedStartsKeepTheRecoveryIntentUntilTheSessionRuns() {
        val policy = authored(trusted = true)
        policy.apply(
            AutomationEvent.RestoreTransient(
                pause = AutomationPause.NONE,
                suspension = TrustedWifiSuspension(
                    profileId = "home-rule",
                    recoveryIntent = true,
                    sinceMillis = 1_000L,
                ),
                manualOverride = null,
            ),
            0L,
        )
        policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_000L)
        val window = policy.snapshot().pendingStability!!
        var now = 1_000L + window.delayMillis
        var outcome = policy.apply(AutomationEvent.StabilityElapsed(window.token), now)
        assertEquals(AutomationDecision.CONNECT, outcome.decision)
        assertTrue(outcome.state.recoveryPending)

        // Three bounded retries (5 s, 20 s, 60 s), recovery intent kept throughout.
        for (delay in listOf(5_000L, 20_000L, 60_000L)) {
            val failedAt = now + 100L
            val failure = policy.apply(
                AutomationEvent.CommandFailed(VpnTransition.STARTING),
                failedAt,
            )
            assertTrue(failure.state.recoveryPending)
            assertEquals(failedAt + delay, failure.state.retryAtMillis)
            val retryAt = failure.state.retryAtMillis
            outcome = policy.apply(AutomationEvent.RetryElapsed, retryAt)
            var retriedAt = retryAt
            if (outcome.decision != AutomationDecision.CONNECT) {
                // A retry re-arms the normal stability window before starting.
                val retryWindow = outcome.state.pendingStability ?: error("expected retry window")
                retriedAt += retryWindow.delayMillis
                outcome = policy.apply(
                    AutomationEvent.StabilityElapsed(retryWindow.token),
                    retriedAt,
                )
            }
            assertEquals(AutomationDecision.CONNECT, outcome.decision)
            assertTrue(outcome.state.recoveryPending)
            now = retriedAt
        }

        // The fourth failure exhausts the list: no timer, no further start.
        val exhaustedFailure = policy.apply(AutomationEvent.CommandFailed(VpnTransition.STARTING), now + 100L)
        assertEquals(0L, exhaustedFailure.state.retryAtMillis)
        val exhausted = policy.apply(AutomationEvent.RetryElapsed, now + 200L)
        assertTrue(exhausted.decision != AutomationDecision.CONNECT)
        assertEquals(AutomationReason.START_BACKOFF, exhausted.state.reason)
        assertTrue(exhausted.state.recoveryPending)
        val sameEnvironment = policy.apply(AutomationEvent.NetworkChanged(cellular()), now + 300L)
        assertTrue(sameEnvironment.decision != AutomationDecision.CONNECT)

        // A different environment re-arms a bounded sequence; only a running session
        // consumes the recovery intent.
        val moved = policy.apply(
            AutomationEvent.NetworkChanged(cellular(key = "net-cell-2")),
            now + 1_000L,
        )
        val newWindow = moved.state.pendingStability ?: error("expected a fresh window")
        val runningAt = now + 1_000L + newWindow.delayMillis
        val startedAgain = policy.apply(
            AutomationEvent.StabilityElapsed(newWindow.token),
            runningAt,
        )
        assertEquals(AutomationDecision.CONNECT, startedAgain.decision)
        assertTrue(startedAgain.state.recoveryPending)
        val running = policy.apply(AutomationEvent.VpnRuntimeChanged(true), runningAt + 500L)
        assertFalse(running.state.recoveryPending)
    }

    @Test
    fun manualConnectOnARunningSessionRequestsARestart() {
        val policy = authored(trusted = false)
        policy.apply(AutomationEvent.NetworkChanged(cellular()), 1_000L)
        settle(policy, 1_000L)
        val running = policy.apply(AutomationEvent.VpnRuntimeChanged(true), 3_000L)
        assertEquals(AutomationDecision.KEEP_CONNECTED, running.decision)

        val retry = policy.apply(AutomationEvent.ManualConnect, 4_000L)
        assertEquals(AutomationDecision.RESTART, retry.decision)
        assertEquals(VpnTransition.STARTING, retry.state.transition)
        assertEquals(AutomationPhase.CONNECTING, retry.state.phase)
    }
}
