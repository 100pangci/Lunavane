package nova.lunavane

import android.content.Context
import androidx.core.content.edit
import android.os.SystemClock
import android.provider.Settings

internal data class BootStartupSettings(
    val startOnBoot: Boolean = false,
    val autoConnectOnBoot: Boolean = false,
)

internal enum class BootStartupDecision {
    IGNORE,
    ALREADY_HANDLED,
    SUPPRESSED_AFTER_MANUAL_STOP,
    START_ONLY,
    NO_ENABLED_NETWORKS,
    REQUEST_VPN_AUTHORIZATION,
    CONNECT,
}

internal fun decideBootStartup(
    bootId: String,
    settings: BootStartupSettings,
    enabledNetworkCount: Int,
    vpnAuthorized: Boolean,
    lastHandledBootId: String?,
    suppressedBootId: String?,
): BootStartupDecision = when {
    !settings.startOnBoot && !settings.autoConnectOnBoot -> BootStartupDecision.IGNORE
    lastHandledBootId == bootId -> BootStartupDecision.ALREADY_HANDLED
    settings.autoConnectOnBoot && suppressedBootId == bootId ->
        BootStartupDecision.SUPPRESSED_AFTER_MANUAL_STOP
    !settings.autoConnectOnBoot -> BootStartupDecision.START_ONLY
    enabledNetworkCount <= 0 -> BootStartupDecision.NO_ENABLED_NETWORKS
    !vpnAuthorized -> BootStartupDecision.REQUEST_VPN_AUTHORIZATION
    else -> BootStartupDecision.CONNECT
}

internal enum class BootStartupNotice {
    READY,
    AUTHORIZATION_REQUIRED,
    NO_ENABLED_NETWORKS,
    START_FAILED,
}

internal object BootStartupStore {
    private const val PREFERENCES = "nova"
    private const val KEY_START_ON_BOOT = "startOnBoot"
    private const val KEY_AUTO_CONNECT_ON_BOOT = "autoConnectOnBoot"
    private const val KEY_LAST_HANDLED_BOOT = "lastHandledBootId"
    private const val KEY_SUPPRESSED_BOOT = "autoConnectSuppressedBootId"
    private const val KEY_PENDING_NOTICE = "bootStartupNotice"

    @Synchronized
    fun read(context: Context): BootStartupSettings {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        return BootStartupSettings(
            startOnBoot = preferences.getBoolean(KEY_START_ON_BOOT, false),
            autoConnectOnBoot = preferences.getBoolean(KEY_AUTO_CONNECT_ON_BOOT, false),
        )
    }

    @Synchronized
    fun setStartOnBoot(context: Context, enabled: Boolean): Boolean {
        val editor = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_START_ON_BOOT, enabled)
        if (!enabled) {
            editor.putBoolean(KEY_AUTO_CONNECT_ON_BOOT, false)
                .remove(KEY_PENDING_NOTICE)
        }
        return editor.commit()
    }

    @Synchronized
    fun setAutoConnectOnBoot(context: Context, enabled: Boolean): Boolean {
        val editor = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_CONNECT_ON_BOOT, enabled)
        if (enabled) {
            editor.putBoolean(KEY_START_ON_BOOT, true)
                .remove(KEY_SUPPRESSED_BOOT)
                .remove(KEY_LAST_HANDLED_BOOT)
        } else {
            editor.remove(KEY_PENDING_NOTICE)
        }
        return editor.commit()
    }

    @Synchronized
    fun lastHandledBootId(context: Context): String? = context
        .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        .getString(KEY_LAST_HANDLED_BOOT, null)

    @Synchronized
    fun suppressedBootId(context: Context): String? = context
        .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        .getString(KEY_SUPPRESSED_BOOT, null)

    @Synchronized
    fun claimBoot(context: Context, bootId: String): Boolean {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        if (preferences.getString(KEY_LAST_HANDLED_BOOT, null) == bootId) return false
        return preferences.edit().putString(KEY_LAST_HANDLED_BOOT, bootId).commit()
    }

    @Synchronized
    fun recordManualDisconnect(context: Context, bootId: String) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SUPPRESSED_BOOT, bootId)
            .remove(KEY_PENDING_NOTICE)
            .commit()
    }

    @Synchronized
    fun clearManualDisconnect(context: Context) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_SUPPRESSED_BOOT)
            .remove(KEY_PENDING_NOTICE)
            .commit()
    }

    @Synchronized
    fun saveNotice(context: Context, notice: BootStartupNotice?) {
        val editor = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
        if (notice == null) editor.remove(KEY_PENDING_NOTICE)
        else editor.putString(KEY_PENDING_NOTICE, notice.name)
        editor.commit()
    }

    @Synchronized
    fun pendingNotice(context: Context): BootStartupNotice? = context
        .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        .getString(KEY_PENDING_NOTICE, null)
        ?.let { runCatching { BootStartupNotice.valueOf(it) }.getOrNull() }

    fun currentBootId(context: Context): String {
        val bootCount = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)
        if (bootCount >= 0) return "count:$bootCount"
        val estimatedBootTime = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        return "time:${estimatedBootTime / 60_000L}"
    }
}
