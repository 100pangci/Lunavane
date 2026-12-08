package nova.lunavane.automation

import android.content.pm.ServiceInfo

/**
 * Chooses the foreground-service type bitmask for [ConnectionAutomationService].
 *
 * The listener itself only needs `specialUse`. The `location` type is added while
 * trusted Wi-Fi automation can read the connected access point, because Android
 * gates the SSID/BSSID on the location app-op: with a "while in use" grant the
 * process only keeps location access while a visible activity exists or while a
 * `location` foreground service that was allowed to start is running. Without the
 * type, the identity is redacted as soon as the app leaves the foreground and
 * trusted matching silently stops working.
 *
 * On Android 14+ a `location` service also cannot be *created* from the
 * background unless [backgroundLocationGranted] is true, so the type is only
 * requested when the platform will accept it; [processForeground] is a hint that
 * the app currently has a visible activity. A refusal at promotion time falls
 * back to the base type.
 *
 * [locationTypeActive] means this service already runs with the `location` type.
 * The platform keeps its while-in-use access for as long as that service lives,
 * so leaving the foreground must not downgrade it; the type is only dropped when
 * the feature is off or the location permission is gone.
 */
internal object AutomationForegroundServiceType {
    /** The type the service always declares; 0 below Android 14, which has no type flag. */
    fun base(sdkInt: Int): Int =
        if (sdkInt >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0

    fun choose(
        sdkInt: Int,
        trustedWifiEnabled: Boolean,
        fineLocationGranted: Boolean,
        backgroundLocationGranted: Boolean,
        processForeground: Boolean,
        locationTypeActive: Boolean = false,
    ): Int {
        val base = base(sdkInt)
        // The type argument only exists from Android 10 and only matters when the
        // feature can actually read the identity.
        if (sdkInt < 29 || !trustedWifiEnabled || !fineLocationGranted) return base
        if (locationTypeActive) {
            return base or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        }
        val locationAllowed = backgroundLocationGranted || sdkInt < 34 || processForeground
        return if (locationAllowed) {
            base or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        } else {
            base
        }
    }

    fun includesLocation(type: Int): Boolean =
        (type and ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) != 0
}
