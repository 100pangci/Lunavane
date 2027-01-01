package nova.lunavane.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import nova.lunavane.R
import nova.lunavane.automation.AutomationDecision
import nova.lunavane.automation.AutomationPhase
import nova.lunavane.automation.AutomationReason
import nova.lunavane.automation.AutomationTrigger
import nova.lunavane.automation.PhysicalTransport
import nova.lunavane.automation.WifiPermissionRequirement

@Composable
internal fun automationPhaseLabel(phase: AutomationPhase): String = stringResource(
    when (phase) {
        AutomationPhase.IDLE -> R.string.automation_phase_idle
        AutomationPhase.WAITING_FOR_NETWORK -> R.string.automation_phase_waiting_network
        AutomationPhase.WAITING_FOR_WIFI_IDENTITY -> R.string.automation_phase_waiting_wifi
        AutomationPhase.WAITING_FOR_PERMISSION -> R.string.automation_phase_waiting_permission
        AutomationPhase.CONNECTING -> R.string.automation_phase_connecting
        AutomationPhase.CONNECTED -> R.string.automation_phase_connected
        AutomationPhase.SUSPENDED_BY_TRUSTED_WIFI -> R.string.automation_phase_suspended
        AutomationPhase.PAUSED_BY_USER -> R.string.automation_phase_user_paused
    },
)

@Composable
internal fun automationReasonLabel(reason: AutomationReason): String = stringResource(
    when (reason) {
        AutomationReason.NOTHING_TO_DO -> R.string.automation_reason_nothing
        AutomationReason.USER_PAUSED -> R.string.automation_reason_user_paused
        AutomationReason.COMMAND_IN_FLIGHT -> R.string.automation_reason_command
        AutomationReason.STABILITY_WINDOW -> R.string.automation_reason_stability
        AutomationReason.START_BACKOFF -> R.string.automation_reason_backoff
        AutomationReason.TRUSTED_WIFI_MATCHED -> R.string.automation_reason_trusted
        AutomationReason.WIFI_IDENTITY_UNAVAILABLE -> R.string.automation_current_wifi_unreadable
        AutomationReason.TRUSTED_WIFI_OVERRIDE -> R.string.automation_reason_override
        AutomationReason.RECOVERY_INTENT -> R.string.automation_reason_recovery
        AutomationReason.BOOT_INTENT -> R.string.automation_reason_boot
        AutomationReason.MOBILE_DATA_ACTIVE -> R.string.automation_reason_mobile
        AutomationReason.NO_NETWORK -> R.string.automation_reason_no_network
        AutomationReason.NO_ENABLED_NETWORKS -> R.string.automation_reason_no_networks
        AutomationReason.VPN_NOT_AUTHORIZED -> R.string.automation_reason_no_permission
        AutomationReason.SESSION_ESTABLISHED -> R.string.automation_reason_established
        AutomationReason.MANUAL_CONNECT -> R.string.automation_reason_manual
    },
)

@Composable
internal fun automationTriggerLabel(trigger: AutomationTrigger): String = stringResource(
    when (trigger) {
        AutomationTrigger.INITIAL -> R.string.automation_trigger_initial
        AutomationTrigger.RESTORE -> R.string.automation_trigger_restore
        AutomationTrigger.SETTINGS -> R.string.automation_trigger_settings
        AutomationTrigger.TRUSTED_PROFILES -> R.string.automation_trigger_profiles
        AutomationTrigger.NETWORK -> R.string.automation_trigger_network
        AutomationTrigger.VPN_AUTHORIZATION -> R.string.automation_trigger_authorization
        AutomationTrigger.VPN_RUNTIME -> R.string.automation_trigger_vpn_runtime
        AutomationTrigger.STABILITY_ELAPSED -> R.string.automation_trigger_stability
        AutomationTrigger.TRANSITION_TIMEOUT -> R.string.automation_trigger_timeout
        AutomationTrigger.COMMAND_FAILED -> R.string.automation_trigger_failure
        AutomationTrigger.RETRY_ELAPSED -> R.string.automation_trigger_retry
        AutomationTrigger.MANUAL_CONNECT -> R.string.automation_trigger_manual_connect
        AutomationTrigger.MANUAL_DISCONNECT -> R.string.automation_trigger_manual_disconnect
        AutomationTrigger.CANCEL_CONNECT -> R.string.automation_trigger_cancel_connect
        AutomationTrigger.PAUSE -> R.string.automation_trigger_pause
        AutomationTrigger.RESUME -> R.string.automation_trigger_resume
        AutomationTrigger.BOOT -> R.string.automation_trigger_boot
    },
)

@Composable
internal fun automationDecisionLabel(decision: AutomationDecision): String = stringResource(
    when (decision) {
        AutomationDecision.NONE -> R.string.automation_reason_nothing
        AutomationDecision.CONNECT -> R.string.action_connect
        AutomationDecision.RESTART -> R.string.action_retry
        AutomationDecision.DISCONNECT -> R.string.action_disconnect
        AutomationDecision.KEEP_CONNECTED -> R.string.home_status_connected
        AutomationDecision.WAIT_FOR_NETWORK -> R.string.automation_phase_waiting_network
        AutomationDecision.WAIT_FOR_PERMISSION -> R.string.automation_phase_waiting_permission
        AutomationDecision.SUSPENDED_BY_TRUSTED_WIFI -> R.string.automation_phase_suspended
        AutomationDecision.PAUSED_BY_USER -> R.string.automation_phase_user_paused
    },
)

@Composable
internal fun physicalTransportLabel(transport: PhysicalTransport?): String = stringResource(
    when (transport) {
        PhysicalTransport.WIFI -> R.string.underlay_wifi
        PhysicalTransport.CELLULAR -> R.string.underlay_cellular
        PhysicalTransport.ETHERNET -> R.string.underlay_ethernet
        PhysicalTransport.OTHER -> R.string.underlay_other
        null -> R.string.value_unavailable
    },
)

@Composable
internal fun wifiPermissionLabel(requirement: WifiPermissionRequirement): String = stringResource(
    when (requirement) {
        // SSID/BSSID are location-sensitive on every supported release, Android 13+
        // included; NEARBY_WIFI_DEVICES does not unlock them.
        WifiPermissionRequirement.FINE_LOCATION -> R.string.automation_permission_location
        WifiPermissionRequirement.BACKGROUND_LOCATION -> R.string.automation_permission_background
        WifiPermissionRequirement.NONE -> R.string.automation_permission_denied
    },
)
