package nova.lunavane.automation

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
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

internal enum class WifiPermissionRequirement {
    /** Android 13+: NEARBY_WIFI_DEVICES (with neverForLocation). */
    NEARBY_WIFI_DEVICES,

    /** Android 12 and lower: ACCESS_FINE_LOCATION was required for SSID/BSSID. */
    FINE_LOCATION,

    /** Wi-Fi itself is off or the platform withholds the connection information. */
    NONE,
}

/**
 * Reads the SSID/BSSID of the current Wi-Fi connection without scanning.
 *
 * Permission matrix (checked against the platform reference):
 * - API 33+ (`targetSdk` 33+): `NEARBY_WIFI_DEVICES` with
 *   `usesPermissionFlags="neverForLocation"` is sufficient for
 *   `WifiInfo#getSSID/getBSSID`.
 * - API 26–32: `ACCESS_FINE_LOCATION` plus system location enabled is required;
 *   without it Android returns `UNKNOWN_SSID` and the masked BSSID.
 * `ACCESS_BACKGROUND_LOCATION` is never needed because identity is only read while
 * the user has enabled the feature and the automation listener runs in the
 * foreground-service/activity lifetime, not as a background location request.
 */
internal object WifiIdentityReader {
    fun requiredPermission(): String? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.NEARBY_WIFI_DEVICES
    } else {
        Manifest.permission.ACCESS_FINE_LOCATION
    }

    fun requiredRequirement(): WifiPermissionRequirement =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            WifiPermissionRequirement.NEARBY_WIFI_DEVICES
        } else {
            WifiPermissionRequirement.FINE_LOCATION
        }

    fun hasPermission(context: Context): Boolean {
        val permission = requiredPermission() ?: return true
        return ContextCompat.checkSelfPermission(context, permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun locationEnabled(context: Context): Boolean = runCatching {
        Settings.Secure.getInt(
            context.contentResolver,
            Settings.Secure.LOCATION_MODE,
            Settings.Secure.LOCATION_MODE_OFF,
        ) != Settings.Secure.LOCATION_MODE_OFF
    }.getOrDefault(true)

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

        // On API 33+ identity fields need the nearby permission; on older releases
        // they need fine location and location switched on. Checking first lets the
        // UI explain the exact requirement instead of showing an "unknown SSID".
        if (!hasPermission(context)) {
            return WifiIdentityRead.Blocked(requiredRequirement())
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && !locationEnabled(context)) {
            return WifiIdentityRead.Blocked(WifiPermissionRequirement.FINE_LOCATION)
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
            // (vendor restriction, location off on an OEM build, or not yet set up).
            WifiIdentityRead.Blocked(requiredRequirement())
        }
    }

    /** True when reads happen on a thread that can safely query the manager. */
    val canRead = Looper.myLooper() != null
}
