package nova.lunavane.automation

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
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
 * - `ACCESS_BACKGROUND_LOCATION` is never requested. The identity is read while
 *   the user has enabled the feature and the automation foreground service is
 *   running, which the platform treats as foreground location access even with
 *   the screen off. If a vendor build still withholds the identity in the
 *   background, the result is "unknown", never trusted.
 */
internal object WifiIdentityReader {
    fun requiredPermission(): String = Manifest.permission.ACCESS_FINE_LOCATION

    fun requiredRequirement(): WifiPermissionRequirement =
        WifiPermissionRequirement.FINE_LOCATION

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    fun locationEnabled(context: Context): Boolean = runCatching {
        Settings.Secure.getInt(
            context.contentResolver,
            Settings.Secure.LOCATION_MODE,
            Settings.Secure.LOCATION_MODE_OFF,
        ) != Settings.Secure.LOCATION_MODE_OFF
    }.getOrDefault(true)

    /** Permissions to request at runtime; both share the system location dialog. */
    fun permissions(): List<String> = listOf(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
    )

    /**
     * Reads the currently connected access point. Call on any thread; it only
     * queries the manager and returns a value type.
     */
    fun read(context: Context): WifiIdentityRead {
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
        val info = runCatching { wifiManager.connectionInfo }.getOrNull()
            ?: return WifiIdentityRead.Unavailable
        val identity = normalizeObservedWifi(
            ssid = runCatching { info.ssid }.getOrNull(),
            bssid = runCatching { info.bssid }.getOrNull(),
        )
        return if (identity.hasSsid) {
            WifiIdentityRead.Known(identity)
        } else {
            // The platform withheld the SSID even though we hold the permission
            // (vendor restriction or an OEM-specific background restriction).
            WifiIdentityRead.Blocked(requiredRequirement())
        }
    }

    /** True when reads happen on a thread that can safely query the manager. */
    val canRead = Looper.myLooper() != null
}
