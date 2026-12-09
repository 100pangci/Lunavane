package nova.lunavane.automation

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Looper
import android.provider.Settings
import androidx.core.content.ContextCompat

/**
 * Result of trying to read the connected access point's identity.
 *
 * [WifiIdentityBlocked] is a normal, expected outcome on Android: SSID/BSSID are
 * location-sensitive, so without the right permission (or with location off) the
 * platform returns `UNKNOWN_SSID`/a masked BSSID. The automation engine treats a
 * blocked or unreadable identity as "unknown" and never as trusted.
 */
internal sealed interface WifiIdentityRead {
    data class Known(val identity: WifiIdentity) : WifiIdentityRead
    data class Blocked(val requirement: WifiPermissionRequirement) : WifiIdentityRead
    data object Unavailable : WifiIdentityRead
}

/**
 * Where the connected access point's identity can come from on a given release.
 *
 * API 29 (`Q`) added `NetworkCapabilities#getTransportInfo()`, which binds the
 * `WifiInfo` to the exact physical `Network`. API 31 (`S`) started redacting
 * location-sensitive callback fields unless the callback was constructed with
 * `FLAG_INCLUDE_LOCATION_INFO`; the source stays `TRANSPORT_INFO`, but the monitor
 * must request the flag while trusted Wi-Fi is enabled. API 26–28 only offer the
 * process-wide `WifiManager.connectionInfo`.
 */
internal enum class WifiIdentitySource {
    /** Trusted Wi-Fi is off; no location-sensitive information is read at all. */
    NONE,

    /** `NetworkCapabilities.transportInfo` from the callback for the active network. */
    TRANSPORT_INFO,

    /** `WifiManager.connectionInfo` on releases without `transportInfo`. */
    PROCESS_CONNECTION_INFO,
}

internal fun wifiIdentitySource(sdkInt: Int, identityRequired: Boolean): WifiIdentitySource = when {
    !identityRequired -> WifiIdentitySource.NONE
    sdkInt >= Build.VERSION_CODES.Q -> WifiIdentitySource.TRANSPORT_INFO
    else -> WifiIdentitySource.PROCESS_CONNECTION_INFO
}

/**
 * Android 12+ sanitizes `NetworkCapabilities` delivered to a `NetworkCallback`
 * unless the callback was created with `FLAG_INCLUDE_LOCATION_INFO`. The flag is
 * requested only when the identity is actually needed and the app can read it:
 * without fine location (or with system location off) the platform would redact
 * the fields anyway.
 */
internal fun includeLocationInfoInCallbacks(
    sdkInt: Int,
    identityRequired: Boolean,
    fineLocationGranted: Boolean,
    locationEnabled: Boolean,
): Boolean = sdkInt >= Build.VERSION_CODES.S &&
    identityRequired &&
    fineLocationGranted &&
    locationEnabled

internal enum class WifiPermissionRequirement {
    /**
     * `ACCESS_FINE_LOCATION`, with system location switched on, on every supported
     * Android release.
     *
     * The connected access point's SSID/BSSID are location-sensitive fields: the
     * platform documents them as requiring "the same permissions as
     * `WifiManager.getScanResults()`", and `getScanResults()` still requires
     * `ACCESS_FINE_LOCATION` on API 33+. `NEARBY_WIFI_DEVICES` is the runtime
     * permission for scanning/connecting and Wi-Fi Aware/P2P APIs; with it alone
     * `getSSID()` returns `UNKNOWN_SSID` and `getBSSID()` returns
     * `02:00:00:00:00:00`. This app only reads the connected network, so it asks
     * for fine location (and coarse alongside it) and never declares or requests
     * the nearby-devices permission.
     */
    FINE_LOCATION,

    /**
     * `ACCESS_BACKGROUND_LOCATION` ("Allow all the time"), with fine location still
     * granted and system location switched on.
     *
     * Fine location is granted "while in use": once the app leaves the foreground,
     * the location app-op is evaluated against process capabilities and
     * SSID/BSSID are redacted again. The automation service declares the
     * `location` foreground-service type to keep that access, but Android 14+
     * refuses to *create* such a service from the background without background
     * location, and some vendor builds drop the capability anyway. "All the time"
     * makes background reads reliable; without it, trusted Wi-Fi matches only
     * while the app is visible or while an already-granted location service runs,
     * and an unreadable identity is treated as unknown, never trusted.
     */
    BACKGROUND_LOCATION,

    /** Wi-Fi itself is off or the platform withholds the connection information. */
    NONE,
}

/**
 * Reads the SSID/BSSID of the current Wi-Fi connection without scanning.
 *
 * Permission matrix (checked against the platform reference):
 * - API 26+ (all supported releases): `ACCESS_FINE_LOCATION` plus system location
 *   enabled is required for `WifiInfo#getSSID/getBSSID`. Android 13+ still gates
 *   these location-sensitive fields on location permission and location state.
 * - `ACCESS_COARSE_LOCATION` is requested together with fine because the platform
 *   offers a single precise/approximate location dialog on API 26–32.
 * - `ACCESS_BACKGROUND_LOCATION` is requested separately, only after fine location
 *   is granted and only while trusted Wi-Fi is on. Without it the identity is
 *   redacted once the app leaves the foreground and no granted `location`
 *   foreground service covers the process; the engine treats that as "unknown",
 *   never as trusted. The automation service declares the `location` type so a
 *   session started while the app is visible keeps access after it backgrounds.
 */
internal object WifiIdentityReader {
    fun requiredPermission(): String = Manifest.permission.ACCESS_FINE_LOCATION

    /**
     * The requirement to show while the identity is blocked because fine location
     * (or system location) is missing. Background location is requested separately
     * once this one is in place, so it is not part of this label.
     */
    fun requiredRequirement(): WifiPermissionRequirement = WifiPermissionRequirement.FINE_LOCATION

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * True when "Allow all the time" location is granted. Before Android 10 the
     * foreground grant already covers background reads, so this is always true.
     */
    fun hasBackgroundLocationPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_BACKGROUND_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED

    fun locationEnabled(context: Context): Boolean = runCatching {
        Settings.Secure.getInt(
            context.contentResolver,
            Settings.Secure.LOCATION_MODE,
            Settings.Secure.LOCATION_MODE_OFF,
        ) != Settings.Secure.LOCATION_MODE_OFF
    }.getOrDefault(true)

    /** Permissions to request together; both share the system location dialog. */
    fun permissions(): List<String> = listOf(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
    )

    /**
     * Reads the access point that belongs to the physical network being observed.
     *
     * Android 10+ exposes the connected `WifiInfo` through the network's
     * `NetworkCapabilities` (`getTransportInfo()`), which is the only way to bind
     * the identity to the exact `Network` that carries traffic on dual-Wi-Fi or
     * secondary-interface devices. Older releases only offer the process-wide
     * `WifiManager.connectionInfo`; that compatibility path is kept, because there
     * is at most one Wi-Fi connection to describe there.
     *
     * A missing `NetworkCapabilities`, a null transport info or a redacted
     * SSID/BSSID all mean "unknown". Unknown is never matched as trusted.
     */
    fun read(
        context: Context,
        capabilities: NetworkCapabilities? = null,
    ): WifiIdentityRead {
        val wifiManager = context.applicationContext
            .getSystemService(WifiManager::class.java)
            ?: return WifiIdentityRead.Unavailable
        val enabled = runCatching { wifiManager.isWifiEnabled }.getOrDefault(true)
        if (!enabled) return WifiIdentityRead.Unavailable

        // SSID/BSSID are location-sensitive on every supported release: the platform
        // redacts them without fine location and system location switched on. Checking
        // first lets the UI explain the exact requirement instead of an "unknown SSID".
        if (!hasPermission(context)) {
            return WifiIdentityRead.Blocked(requiredRequirement())
        }
        if (!locationEnabled(context)) {
            return WifiIdentityRead.Blocked(requiredRequirement())
        }
        val info = when (wifiIdentitySource(Build.VERSION.SDK_INT, identityRequired = true)) {
            WifiIdentitySource.NONE -> return WifiIdentityRead.Unavailable
            WifiIdentitySource.TRANSPORT_INFO -> {
                // Explicit SDK guard for lint; wifiIdentitySource already guarantees
                // API 29+ for this branch.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    return WifiIdentityRead.Unavailable
                }
                // Without capabilities from the callback we cannot prove which Wi-Fi
                // network this read belongs to. Returning the process-wide connection
                // would be wrong on an Ethernet or secondary-Wi-Fi underlay. On API 31+
                // the platform also omits the WifiInfo unless the callback requested
                // FLAG_INCLUDE_LOCATION_INFO, so a missing transport info stays unknown.
                if (capabilities == null) return WifiIdentityRead.Blocked(WifiPermissionRequirement.NONE)
                capabilities.transportInfo as? WifiInfo
            }
            WifiIdentitySource.PROCESS_CONNECTION_INFO ->
                runCatching { wifiManager.connectionInfo }.getOrNull()
        } ?: return if (hasBackgroundLocationPermission(context)) {
            WifiIdentityRead.Blocked(WifiPermissionRequirement.NONE)
        } else {
            WifiIdentityRead.Blocked(WifiPermissionRequirement.BACKGROUND_LOCATION)
        }
        val identity = normalizeObservedWifi(
            ssid = runCatching { info.ssid }.getOrNull(),
            bssid = runCatching { info.bssid }.getOrNull(),
        )
        return if (identity.hasSsid) {
            WifiIdentityRead.Known(identity)
        } else if (hasBackgroundLocationPermission(context)) {
            // Fine location and background access are both held, yet the platform
            // still withheld the SSID: a vendor restriction or Wi-Fi is not the
            // active transport. Nothing else can be requested here.
            WifiIdentityRead.Blocked(WifiPermissionRequirement.NONE)
        } else {
            // The app is outside the foreground and no granted location foreground
            // service covers it, so the platform redacts the identity.
            WifiIdentityRead.Blocked(WifiPermissionRequirement.BACKGROUND_LOCATION)
        }
    }

    /** True when reads happen on a thread that can safely query the manager. */
    val canRead = Looper.myLooper() != null
}
