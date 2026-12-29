package nova.lunavane

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import nova.lunavane.automation.ConnectionAutomationRuntime
import nova.lunavane.automation.WifiIdentityReader

internal class AutomationPermissionCoordinator(
    private val activity: ComponentActivity,
    private val trustedWifiEnabled: () -> Boolean,
) {
    val wifiPermissionDenied = MutableStateFlow(false)
    val wifiLocationOff = MutableStateFlow(false)
    val wifiBackgroundLocationMissing = MutableStateFlow(false)

    /**
     * Grants the location permissions Android needs to read the connected Wi-Fi
     * identity. Requested only when the user turns trusted Wi-Fi on, never at
     * startup; mobile-data auto-connect never depends on it.
     */
    private val wifiIdentityPermission = activity.registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true
        DiagnosticLog.append(
            if (granted) {
                "Wi-Fi identity permission granted"
            } else {
                "Wi-Fi identity permission was not granted; trusted Wi-Fi stays unmatched"
            },
        )
        updateWifiPermissionState()
        if (granted && !WifiIdentityReader.locationEnabled(activity)) {
            openLocationSettings()
        }
        ConnectionAutomationRuntime.ensureStarted(activity).refreshNetworkIdentity()
        // "All the time" is a separate step on Android 11+ that leaves the app for
        // the system settings page. It is offered as an explicit action on the
        // trusted-Wi-Fi page (see the missing-background-location notice) instead of
        // being launched right after every foreground grant.
    }

    /**
     * `ACCESS_BACKGROUND_LOCATION` cannot be requested together with fine location.
     * On Android 11+ the request opens the system location settings page instead of
     * showing a dialog, and the result arrives through this callback as well.
     */
    private val backgroundLocationPermission = activity.registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        DiagnosticLog.append(
            if (granted) {
                "Background Wi-Fi identity access granted"
            } else {
                "Background Wi-Fi identity access was not granted; " +
                    "trusted Wi-Fi matching only works while the app is visible"
            },
        )
        updateWifiPermissionState()
        ConnectionAutomationRuntime.ensureStarted(activity).refreshNetworkIdentity()
    }

    fun requestWifiPermission() {
        val permissions = WifiIdentityReader.permissions()
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(activity, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            if (!WifiIdentityReader.locationEnabled(activity)) {
                // SSID/BSSID stay redacted until system location is switched on.
                openLocationSettings()
            } else {
                ConnectionAutomationRuntime.ensureStarted(activity).refreshNetworkIdentity()
            }
            updateWifiPermissionState()
            requestBackgroundLocationIfNeeded()
            return
        }
        runCatching { wifiIdentityPermission.launch(missing.toTypedArray()) }.onFailure {
            DiagnosticLog.append("Could not request the Wi-Fi identity permission: ${it.message}")
            updateWifiPermissionState()
        }
    }

    /**
     * Asks for "Allow all the time" once trusted Wi-Fi is on and fine location is
     * already granted. Without it the connected identity is redacted as soon as the
     * app leaves the foreground, and Android 14+ refuses to create the
     * `location`-type automation service from the background.
     */
    private fun requestBackgroundLocationIfNeeded() {
        val enabled = trustedWifiEnabled()
        if (!enabled ||
            !WifiIdentityReader.hasPermission(activity) ||
            WifiIdentityReader.hasBackgroundLocationPermission(activity)
        ) {
            updateWifiPermissionState()
            return
        }
        runCatching {
            backgroundLocationPermission.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }.onFailure {
            DiagnosticLog.append("Could not request background location access: ${it.message}")
            updateWifiPermissionState()
        }
    }

    /** The trusted-Wi-Fi page's "allow in the background" action. */
    fun requestBackgroundLocation() {
        requestBackgroundLocationIfNeeded()
    }

    fun openLocationSettings() {
        val launched = runCatching {
            activity.startActivity(
                Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.isSuccess
        if (!launched) {
            DiagnosticLog.append("Could not open the system location settings")
        }
    }

    fun refreshWifiIdentity() {
        ConnectionAutomationRuntime.ensureStarted(activity).refreshNetworkIdentity()
        updateWifiPermissionState()
    }

    fun updateWifiPermissionState() {
        val enabled = trustedWifiEnabled()
        val hasPermission = WifiIdentityReader.hasPermission(activity)
        wifiPermissionDenied.value = enabled && !hasPermission
        wifiLocationOff.value = enabled && hasPermission && !WifiIdentityReader.locationEnabled(activity)
        wifiBackgroundLocationMissing.value = enabled &&
            hasPermission &&
            !WifiIdentityReader.hasBackgroundLocationPermission(activity)
    }
}
