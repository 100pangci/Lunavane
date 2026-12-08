package nova.lunavane.automation

import android.content.Context
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject

internal data class ConnectionAutomationSnapshot(
    val settings: ConnectionAutomationSettings = ConnectionAutomationSettings(),
    val trustedProfiles: List<TrustedWifiProfile> = emptyList(),
)

/**
 * Persists the automation preference and the trusted-Wi-Fi rules.
 *
 * Runtime state (pause, suspension, override, in-flight commands) is stored by
 * [ConnectionAutomationRuntimeStore] separately, because exporting or importing a
 * client configuration must never carry it.
 */
internal object ConnectionAutomationStore {
    private const val PREFERENCES = "nova"
    private const val KEY_MOBILE_AUTO_CONNECT = "automationMobileDataAutoConnect"
    private const val KEY_TRUSTED_WIFI_ENABLED = "automationTrustedWifiEnabled"
    private const val KEY_TRUSTED_PROFILES = "automationTrustedWifiProfiles.v1"

    @Synchronized
    fun read(context: Context): ConnectionAutomationSnapshot {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        return ConnectionAutomationSnapshot(
            settings = ConnectionAutomationSettings(
                mobileDataAutoConnect = preferences.getBoolean(KEY_MOBILE_AUTO_CONNECT, false),
                trustedWifiEnabled = preferences.getBoolean(KEY_TRUSTED_WIFI_ENABLED, false),
            ),
            trustedProfiles = decodeProfiles(preferences.getString(KEY_TRUSTED_PROFILES, null)),
        )
    }

    @Synchronized
    fun write(context: Context, snapshot: ConnectionAutomationSnapshot): Boolean =
        writeInternal(
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE),
            snapshot,
        )

    internal fun stage(
        editor: android.content.SharedPreferences.Editor,
        snapshot: ConnectionAutomationSnapshot,
    ) {
        val normalized = snapshot.copy(
            trustedProfiles = normalizeTrustedProfiles(snapshot.trustedProfiles),
        )
        editor.putBoolean(KEY_MOBILE_AUTO_CONNECT, normalized.settings.mobileDataAutoConnect)
        editor.putBoolean(KEY_TRUSTED_WIFI_ENABLED, normalized.settings.trustedWifiEnabled)
        editor.putString(KEY_TRUSTED_PROFILES, encodeProfiles(normalized.trustedProfiles))
    }

    private fun writeInternal(
        preferences: android.content.SharedPreferences,
        snapshot: ConnectionAutomationSnapshot,
    ): Boolean = runCatching {
        val editor = preferences.edit()
        stage(editor, snapshot)
        editor.commit()
    }.getOrDefault(false)

    private const val MAX_PROFILES = 64
    private const val MAX_BSSIDS = 32

    internal fun encodeProfiles(profiles: List<TrustedWifiProfile>): String {
        val array = JSONArray()
        profiles.take(MAX_PROFILES).forEach { profile ->
            array.put(
                JSONObject().apply {
                    put("id", profile.id)
                    put("name", profile.name)
                    put("ssid", profile.ssid)
                    put("bssids", JSONArray().apply {
                        profile.bssids.sorted().take(MAX_BSSIDS).forEach(::put)
                    })
                    put("matchMode", profile.matchMode.name)
                    put("enabled", profile.enabled)
                },
            )
        }
        return array.toString()
    }

    internal fun decodeProfiles(raw: String?): List<TrustedWifiProfile> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            val profiles = buildList {
                for (index in 0 until minOf(array.length(), MAX_PROFILES)) {
                    val item = array.getJSONObject(index)
                    val mode = TrustedWifiMatchMode.entries
                        .firstOrNull { it.name == item.optString("matchMode") }
                        ?: TrustedWifiMatchMode.SSID
                    val bssidArray = item.optJSONArray("bssids")
                    val bssids = buildSet {
                        if (bssidArray != null) {
                            for (bssidIndex in 0 until minOf(bssidArray.length(), MAX_BSSIDS)) {
                                normalizeBssid(bssidArray.optString(bssidIndex))?.let(::add)
                            }
                        }
                    }
                    add(
                        TrustedWifiProfile(
                            id = item.optString("id"),
                            name = item.optString("name"),
                            ssid = item.optString("ssid"),
                            bssids = bssids,
                            matchMode = mode,
                            enabled = item.optBoolean("enabled", true),
                        ),
                    )
                }
            }
            normalizeTrustedProfiles(profiles)
        }.getOrDefault(emptyList())
    }
}

/**
 * Runtime automation state that must survive a process restart but is never part
 * of an exported client configuration.
 *
 * - The pause mode and [manualOverride] belong to the user's explicit choices.
 * - [suspension] records why the VPN is currently off so a reboot or an app start
 *   while still on the trusted network still knows the resume intent.
 */
internal object ConnectionAutomationRuntimeStore {
    private const val PREFERENCES = "nova"
    private const val KEY_PAUSE = "automationPause"
    private const val KEY_PAUSE_BOOT = "automationPauseBootId"
    private const val KEY_SUSPENDED_PROFILE = "automationSuspendedProfile"
    private const val KEY_SUSPENDED_SINCE = "automationSuspendedSince"
    private const val KEY_OVERRIDE_PROFILE = "automationOverrideProfile"
    private const val KEY_OVERRIDE_SINCE = "automationOverrideSince"

    internal data class TransientState(
        val pause: AutomationPause = AutomationPause.NONE,
        val suspension: TrustedWifiSuspension? = null,
        val manualOverride: ManualOverride? = null,
    )

    @Synchronized
    fun read(context: Context): TransientState {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val suspendedProfile = preferences.getString(KEY_SUSPENDED_PROFILE, null)
            ?.takeIf { it.isNotBlank() }
        val overrideProfile = preferences.getString(KEY_OVERRIDE_PROFILE, null)
            ?.takeIf { it.isNotBlank() }
        val storedPause = preferences.getString(KEY_PAUSE, null)
            ?.let { raw -> AutomationPause.entries.firstOrNull { it.name == raw } }
            ?: AutomationPause.NONE
        // A manual-disconnect pause is only valid for the boot that produced it. The
        // boot receiver normally clears it, but it may never run (boot startup off),
        // so the stored boot id is the authority.
        val pause = if (storedPause == AutomationPause.UNTIL_NEXT_BOOT &&
            preferences.getString(KEY_PAUSE_BOOT, null) !=
            nova.lunavane.BootStartupStore.currentBootId(context)
        ) {
            AutomationPause.NONE
        } else {
            storedPause
        }
        return TransientState(
            pause = pause,
            suspension = suspendedProfile?.let {
                TrustedWifiSuspension(
                    profileId = it,
                    recoveryIntent = true,
                    sinceMillis = preferences.getLong(KEY_SUSPENDED_SINCE, 0L),
                )
            },
            manualOverride = overrideProfile?.let {
                ManualOverride(
                    profileId = it,
                    createdAtMillis = preferences.getLong(KEY_OVERRIDE_SINCE, 0L),
                )
            },
        )
    }

    @Synchronized
    fun write(
        context: Context,
        state: AutomationState,
    ): Boolean = runCatching {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit {
            if (state.pause == AutomationPause.NONE) {
                remove(KEY_PAUSE)
                remove(KEY_PAUSE_BOOT)
            } else {
                putString(KEY_PAUSE, state.pause.name)
                if (state.pause == AutomationPause.UNTIL_NEXT_BOOT) {
                    putString(
                        KEY_PAUSE_BOOT,
                        nova.lunavane.BootStartupStore.currentBootId(context),
                    )
                } else {
                    remove(KEY_PAUSE_BOOT)
                }
            }
            val suspension = state.suspension?.takeIf { it.recoveryIntent }
            if (suspension == null) {
                remove(KEY_SUSPENDED_PROFILE)
                remove(KEY_SUSPENDED_SINCE)
            } else {
                putString(KEY_SUSPENDED_PROFILE, suspension.profileId)
                putLong(KEY_SUSPENDED_SINCE, suspension.sinceMillis)
            }
            val override = state.manualOverride
            if (override == null) {
                remove(KEY_OVERRIDE_PROFILE)
                remove(KEY_OVERRIDE_SINCE)
            } else {
                putString(KEY_OVERRIDE_PROFILE, override.profileId)
                putLong(KEY_OVERRIDE_SINCE, override.createdAtMillis)
            }
        }
        true
    }.getOrDefault(false)

    /** Ends a pause that is only valid for one boot, e.g. after the device restarts. */
    @Synchronized
    fun clearUntilNextBootPause(context: Context) {
        val current = read(context)
        if (current.pause != AutomationPause.UNTIL_NEXT_BOOT) return
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit {
            remove(KEY_PAUSE)
            remove(KEY_PAUSE_BOOT)
        }
    }

    @Synchronized
    fun clearManualState(context: Context) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit {
            remove(KEY_PAUSE)
            remove(KEY_PAUSE_BOOT)
            remove(KEY_SUSPENDED_PROFILE)
            remove(KEY_SUSPENDED_SINCE)
            remove(KEY_OVERRIDE_PROFILE)
            remove(KEY_OVERRIDE_SINCE)
        }
    }
}
