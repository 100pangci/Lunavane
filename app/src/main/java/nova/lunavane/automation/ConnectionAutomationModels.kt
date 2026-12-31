package nova.lunavane.automation

/**
 * Transport of one physical (non-VPN) network. The automation engine only ever
 * looks at physical underlays; Android's VPN interface is never a candidate.
 */
internal enum class PhysicalTransport {
    WIFI,
    CELLULAR,
    ETHERNET,
    OTHER,
}

/**
 * Identity of the Wi-Fi network that currently carries traffic. A null or blank
 * field means Android would not tell us (no permission, location off, masked
 * SSID/BSSID, or the value is not initialized yet). An unknown identity is never
 * treated as a trusted network.
 */
internal data class WifiIdentity(
    val ssid: String? = null,
    val bssid: String? = null,
) {
    val hasSsid: Boolean get() = !ssid.isNullOrBlank()

    companion object {
        val UNKNOWN = WifiIdentity()
    }
}

/**
 * Snapshot of the physical networks. [active] is the physical network that
 * actually carries traffic right now (never a background network), which is what
 * mobile-data auto-connect requires. [available] lists every usable transport so
 * the UI can explain why nothing happened.
 */
internal data class PhysicalNetworkSnapshot(
    val available: Set<PhysicalTransport> = emptySet(),
    val active: PhysicalTransport? = null,
    val usable: Boolean = false,
    val wifi: WifiIdentity? = null,
    /** Stable identity (network handle) of the active physical network. */
    val activeKey: String = "",
    /** False when Wi-Fi identity reads are blocked (permission, location, vendor). */
    val identityKnown: Boolean = true,
) {
    val hasAnyNetwork: Boolean get() = active != null

    /** Stable key of the current physical environment, used to reset windows. */
    val environmentKey: String
        get() = buildString {
            append(activeKey)
            append('|')
            append(active?.name.orEmpty())
            append('|')
            append(wifi?.ssid.orEmpty())
            append('|')
            append(wifi?.bssid.orEmpty())
        }

    companion object {
        val EMPTY = PhysicalNetworkSnapshot()
    }
}

internal enum class TrustedWifiMatchMode {
    /** Match every access point (multi-AP, Mesh and band roaming) with this SSID. */
    SSID,

    /** Require one of the configured BSSIDs as well as the SSID. */
    SSID_AND_BSSID,
}

/**
 * One user-configured trusted-Wi-Fi rule. Matching is a connection-automation
 * condition, not a security boundary: neither an SSID nor a BSSID proves that a
 * network is the one the user meant.
 */
internal data class TrustedWifiProfile(
    val id: String,
    val name: String,
    val ssid: String,
    val bssids: Set<String> = emptySet(),
    val matchMode: TrustedWifiMatchMode = TrustedWifiMatchMode.SSID,
    val enabled: Boolean = true,
)

internal data class TrustedWifiMatch(
    val profileId: String,
    val profileName: String,
    val mode: TrustedWifiMatchMode,
)

internal fun normalizeBssid(raw: String?): String? {
    val value = raw?.trim()?.lowercase() ?: return null
    if (value.isEmpty()) return null
    val parts = value.split(':', '-', '.')
    if (parts.size != 6) return null
    if (parts.any { it.length != 2 || it.any { ch -> ch.digitToIntOrNull(16) == null } }) return null
    return parts.joinToString(":")
}

/** Android masks unavailable access-point identities with these values. */
private val MASKED_BSSIDS = setOf(
    "00:00:00:00:00:00",
    "02:00:00:00:00:00",
)

internal fun normalizeObservedBssid(raw: String?): String? {
    val normalized = normalizeBssid(raw) ?: return null
    return normalized.takeIf { it !in MASKED_BSSIDS }
}

internal fun normalizeObservedSsid(raw: String?): String? {
    val value = raw?.trim() ?: return null
    if (value.isEmpty()) return null
    // Android quotes the SSID in WifiInfo#getSSID. Strip one layer of quotes.
    val unquoted = if (value.length >= 2 && value.startsWith('"') && value.endsWith('"')) {
        value.substring(1, value.length - 1)
    } else {
        value
    }
    return unquoted.takeIf {
        it.isNotBlank() &&
            !it.equals("<unknown ssid>", ignoreCase = true) &&
            !it.equals("unknown ssid", ignoreCase = true)
    }
}

internal fun normalizeObservedWifi(ssid: String?, bssid: String?): WifiIdentity =
    WifiIdentity(ssid = normalizeObservedSsid(ssid), bssid = normalizeObservedBssid(bssid))

/**
 * Returns the most specific matching enabled rule, or null. SSID-only rules match
 * every access point of that SSID; exact rules require a known, unmasked BSSID
 * from the configured set.
 */
internal fun matchTrustedWifi(
    identity: WifiIdentity?,
    profiles: List<TrustedWifiProfile>,
): TrustedWifiMatch? {
    val ssid = identity?.ssid?.takeIf { it.isNotBlank() } ?: return null
    val bssid = identity?.bssid?.takeIf { it.isNotBlank() }
    val candidates = profiles.filter { it.enabled && it.ssid == ssid }
    if (candidates.isEmpty()) return null
    val exact = candidates.firstOrNull {
        it.matchMode == TrustedWifiMatchMode.SSID_AND_BSSID && bssid != null && bssid in it.bssids
    }
    val match = exact ?: candidates.firstOrNull { it.matchMode == TrustedWifiMatchMode.SSID }
    return match?.let { TrustedWifiMatch(it.id, it.name, it.matchMode) }
}

/**
 * How long a user pause lasts.
 *
 * - [UNTIL_NEXT_BOOT] is set by a manual disconnect: automation stays off for the
 *   rest of this boot, matching the existing boot auto-connect suppression, and is
 *   cleared when the device boots again.
 * - [EXPLICIT] is set by the pause control and survives reboots until the user
 *   resumes automation.
 */
internal enum class AutomationPause {
    NONE,
    UNTIL_NEXT_BOOT,
    EXPLICIT,
}

internal data class ConnectionAutomationSettings(
    val mobileDataAutoConnect: Boolean = false,
    val trustedWifiEnabled: Boolean = false,
) {
    val anyEnabled: Boolean get() = mobileDataAutoConnect || trustedWifiEnabled
}

/** A suspension caused by trusted Wi-Fi, with the recovery intent it recorded. */
internal data class TrustedWifiSuspension(
    val profileId: String,
    val recoveryIntent: Boolean,
    val sinceMillis: Long = 0L,
)

/**
 * A temporary manual override created by connecting while on a trusted network.
 * It is bound to the matched rule, so roaming between access points of the same
 * trusted network does not end it.
 */
internal data class ManualOverride(
    val profileId: String,
    val createdAtMillis: Long = 0L,
)

internal enum class VpnTransition {
    IDLE,
    STARTING,
    STOPPING,
}

internal enum class AutomationPhase {
    IDLE,
    WAITING_FOR_NETWORK,
    WAITING_FOR_WIFI_IDENTITY,
    WAITING_FOR_PERMISSION,
    CONNECTING,
    CONNECTED,
    SUSPENDED_BY_TRUSTED_WIFI,
    PAUSED_BY_USER,
}

internal enum class AutomationDecision {
    NONE,
    CONNECT,
    /** Rebuilds a running session that reported a connection failure. */
    RESTART,
    DISCONNECT,
    KEEP_CONNECTED,
    WAIT_FOR_NETWORK,
    WAIT_FOR_PERMISSION,
    SUSPENDED_BY_TRUSTED_WIFI,
    PAUSED_BY_USER,
}

internal enum class AutomationTrigger {
    INITIAL,
    RESTORE,
    SETTINGS,
    TRUSTED_PROFILES,
    NETWORK,
    VPN_AUTHORIZATION,
    VPN_RUNTIME,
    STABILITY_ELAPSED,
    TRANSITION_TIMEOUT,
    COMMAND_FAILED,
    RETRY_ELAPSED,
    MANUAL_CONNECT,
    MANUAL_DISCONNECT,
    CANCEL_CONNECT,
    PAUSE,
    RESUME,
    BOOT,
}

/** Why the last evaluation produced its decision; shown in diagnostics. */
internal enum class AutomationReason {
    NOTHING_TO_DO,
    USER_PAUSED,
    COMMAND_IN_FLIGHT,
    STABILITY_WINDOW,
    START_BACKOFF,
    TRUSTED_WIFI_MATCHED,
    WIFI_IDENTITY_UNAVAILABLE,
    TRUSTED_WIFI_OVERRIDE,
    RECOVERY_INTENT,
    BOOT_INTENT,
    MOBILE_DATA_ACTIVE,
    NO_NETWORK,
    NO_ENABLED_NETWORKS,
    VPN_NOT_AUTHORIZED,
    SESSION_ESTABLISHED,
    MANUAL_CONNECT,
}

internal enum class StabilityTarget {
    SUSPEND,
    CONNECT,
}

internal data class PendingStability(
    val token: Long,
    val target: StabilityTarget,
    val conditionKey: String,
    val delayMillis: Long,
)

internal data class AutomationState(
    val settings: ConnectionAutomationSettings = ConnectionAutomationSettings(),
    val trustedProfiles: List<TrustedWifiProfile> = emptyList(),
    val physical: PhysicalNetworkSnapshot = PhysicalNetworkSnapshot.EMPTY,
    val vpnAuthorized: Boolean = false,
    val vpnRunning: Boolean = false,
    val transition: VpnTransition = VpnTransition.IDLE,
    /** Why automation is paused; manual disconnect uses UNTIL_NEXT_BOOT. */
    val pause: AutomationPause = AutomationPause.NONE,
    val suspension: TrustedWifiSuspension? = null,
    val manualOverride: ManualOverride? = null,
    val matched: TrustedWifiMatch? = null,
    val pendingStability: PendingStability? = null,
    val forceConnect: Boolean = false,
    val forceStop: Boolean = false,
    val bootIntent: Boolean = false,
    val failedStartKey: String? = null,
    /** Number of bounded retries already consumed for [failedStartKey]. */
    val startFailureCount: Int = 0,
    /** Earliest wall clock for the next bounded start retry (0 = none pending). */
    val retryAtMillis: Long = 0L,
    /** Environment whose stability window already elapsed. */
    val confirmedKey: String? = null,
    /** Earliest wall clock at which automation may start a session again. */
    val connectNotBeforeMillis: Long = 0L,
    val hasEnabledNetworks: Boolean = true,
    val phase: AutomationPhase = AutomationPhase.IDLE,
    val reason: AutomationReason = AutomationReason.NOTHING_TO_DO,
    val lastTrigger: AutomationTrigger = AutomationTrigger.INITIAL,
    val lastDecision: AutomationDecision = AutomationDecision.NONE,
    val lastDecisionAtMillis: Long = 0L,
    val nextToken: Long = 0L,
) {
    val pausedByUser: Boolean get() = pause != AutomationPause.NONE

    val overrideActive: Boolean
        get() = manualOverride != null && matched != null && manualOverride.profileId == matched.profileId

    val recoveryPending: Boolean get() = suspension?.recoveryIntent == true

    /** A missing BSSID only matters for an exact rule on the observed SSID. */
    val wifiMatchPending: Boolean
        get() {
            if (!settings.trustedWifiEnabled || physical.active != PhysicalTransport.WIFI || matched != null) {
                return false
            }
            val wifi = physical.wifi?.takeIf { physical.identityKnown && it.hasSsid }
            return trustedProfiles.any { rule ->
                rule.enabled && (wifi == null ||
                    (rule.ssid == wifi.ssid && rule.matchMode == TrustedWifiMatchMode.SSID_AND_BSSID &&
                        normalizeObservedBssid(wifi.bssid) == null))
            }
        }

    /** True when the single automation listener must stay registered. */
    val requiresMonitor: Boolean
        get() = !pausedByUser && (
            settings.anyEnabled ||
                forceConnect ||
                forceStop ||
                bootIntent ||
                recoveryPending ||
                manualOverride != null ||
                transition != VpnTransition.IDLE ||
                retryAtMillis > 0L
            )
}

internal data class AutomationOutcome(
    val state: AutomationState,
    val decision: AutomationDecision,
)

internal sealed interface AutomationEvent {
    data class SettingsChanged(val settings: ConnectionAutomationSettings) : AutomationEvent
    data class TrustedProfilesChanged(val profiles: List<TrustedWifiProfile>) : AutomationEvent
    data class RestoreTransient(
        val pause: AutomationPause,
        val suspension: TrustedWifiSuspension?,
        val manualOverride: ManualOverride?,
    ) : AutomationEvent
    data class NetworkChanged(val physical: PhysicalNetworkSnapshot) : AutomationEvent
    data class VpnAuthorizationChanged(val authorized: Boolean) : AutomationEvent
    data class VpnRuntimeChanged(val running: Boolean) : AutomationEvent
    data class EnabledNetworksChanged(val hasEnabledNetworks: Boolean) : AutomationEvent
    data class StabilityElapsed(val token: Long) : AutomationEvent
    data class TransitionTimedOut(val transition: VpnTransition) : AutomationEvent
    data class CommandFailed(val transition: VpnTransition) : AutomationEvent
    data object RetryElapsed : AutomationEvent
    data object ManualConnect : AutomationEvent
    data object ManualDisconnect : AutomationEvent
    data object CancelConnect : AutomationEvent
    data class PauseAutomation(val pause: AutomationPause = AutomationPause.EXPLICIT) : AutomationEvent
    data object ResumeAutomation : AutomationEvent
    data object BootCompleted : AutomationEvent
    data object BootConnectRequested : AutomationEvent
}
