package nova.lunavane

import android.content.Context
import java.util.Base64

internal object NetworkProfileStore {
    private const val PREFERENCES = "nova"
    private const val KEY_NETWORK_IDS = "savedNetworkIds"
    private const val KEY_NETWORK_ORDER = "savedNetworkOrder"
    private const val KEY_SELECTED_NETWORK_ID = "selectedNetworkId"
    private const val KEY_MIGRATION_COMPLETE = "savedNetworksMigrated"
    private const val KEY_ENABLED_NETWORK_IDS = "enabledNetworkIds"
    private const val KEY_ENABLED_NETWORKS_MIGRATED = "enabledNetworksMigrated"
    private const val KEY_ROUTE_RULES = "routeRules"
    private const val KEY_NETWORK_ID = "networkId"
    private const val PROFILE_PREFIX = "savedNetwork."

    @Synchronized
    fun read(context: Context, nowMillis: Long = System.currentTimeMillis()): NetworkProfileState {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val ids = preferences.getStringSet(KEY_NETWORK_IDS, emptySet()).orEmpty()
            .mapNotNull(::normalizeNetworkId)
            .distinct()
        val storedOrder = preferences.getString(KEY_NETWORK_ORDER, "").orEmpty()
            .split(',')
            .mapNotNull(::normalizeNetworkId)
        val orderedIds = (storedOrder + ids).distinct().filter { it in ids }
        val profiles = orderedIds.map { id ->
            SavedNetwork(
                networkId = id,
                name = preferences.getString(profileKey(id, "name"), "").orEmpty(),
                createdAtMillis = preferences.getLong(profileKey(id, "created"), nowMillis),
                lastUsedAtMillis = preferences.getLong(profileKey(id, "lastUsed"), 0L),
            )
        }
        val selected = preferences.getString(KEY_SELECTED_NETWORK_ID, "").orEmpty()
        var state = NetworkProfileState(
            profiles = profiles,
            selectedNetworkId = selected,
            enabledNetworkIds = preferences.getStringSet(KEY_ENABLED_NETWORK_IDS, emptySet()).orEmpty()
                .mapNotNull(::normalizeNetworkId)
                .toSet(),
            routeRules = decodeRouteRules(preferences.getString(KEY_ROUTE_RULES, null)),
        )
        var needsPersist = false
        val profileMigrationComplete = preferences.getBoolean(KEY_MIGRATION_COMPLETE, false)
        if (!profileMigrationComplete) {
            state = migrateLegacyNetwork(
                state = state,
                legacyNetworkId = preferences.getString(KEY_NETWORK_ID, "").orEmpty(),
                nowMillis = nowMillis,
            )
            needsPersist = true
        }
        val selectedId = normalizeNetworkId(state.selectedNetworkId)
            ?.takeIf { id -> state.profiles.any { it.networkId == id } }
            ?: state.profiles.firstOrNull()?.networkId.orEmpty()
        if (selectedId != state.selectedNetworkId) {
            state = state.copy(selectedNetworkId = selectedId)
            needsPersist = true
        }
        if (profileMigrationComplete &&
            preferences.getString(KEY_NETWORK_ID, "").orEmpty() != selectedId
        ) {
            needsPersist = true
        }
        if (!preferences.getBoolean(KEY_ENABLED_NETWORKS_MIGRATED, false)) {
            state = migrateEnabledNetworkSelection(state, migrationComplete = false)
            needsPersist = true
        }
        val normalizedEnabled = state.enabledNetworkIds
            .mapNotNull(::normalizeNetworkId)
            .filter { id -> state.profiles.any { it.networkId == id } }
            .toSet()
        if (normalizedEnabled != state.enabledNetworkIds) {
            state = state.copy(enabledNetworkIds = normalizedEnabled)
            needsPersist = true
        }
        if (needsPersist) {
            // The migration flags are written in the same atomic commit as the new
            // fields. If the commit fails, the old preferences stay in place and the
            // next read retries the migration.
            persist(
                preferences = preferences,
                state = state,
                migrationComplete = true,
                enabledNetworksMigrated = true,
            )
        }
        return state
    }

    @Synchronized
    fun add(
        context: Context,
        networkId: String,
        name: String,
        nowMillis: Long = System.currentTimeMillis(),
    ): NetworkProfileState? {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val current = read(context, nowMillis)
        val updated = addSavedNetwork(current, networkId, name, nowMillis) ?: return null
        val selected = if (current.selectedNetworkId.isBlank()) {
            selectSavedNetwork(updated, networkId)
        } else {
            updated
        }
        return selected.takeIf { persist(preferences, it) }
    }

    @Synchronized
    fun rename(context: Context, networkId: String, name: String): NetworkProfileState? =
        update(context) { renameSavedNetwork(it, networkId, name) }

    @Synchronized
    fun select(context: Context, networkId: String): NetworkProfileState? =
        update(context) { selectSavedNetwork(it, networkId) }

    @Synchronized
    fun markUsed(
        context: Context,
        networkId: String,
        usedAtMillis: Long = System.currentTimeMillis(),
    ): NetworkProfileState? = update(context) { markSavedNetworkUsed(it, networkId, usedAtMillis) }

    @Synchronized
    fun setEnabled(context: Context, networkId: String, enabled: Boolean): NetworkProfileState? {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val current = read(context)
        val updated = setSavedNetworkEnabled(current, networkId, enabled) ?: return null
        if (updated == current) return current
        return updated.takeIf { persist(preferences, it) }
    }

    /**
     * Updates the network selected for a route rule. A null [networkId] removes the
     * rule, an empty string marks it disabled, and any other value must be a valid
     * network ID.
     */
    @Synchronized
    fun setRouteRule(context: Context, key: String, networkId: String?): NetworkProfileState? {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val current = read(context)
        val updated = setSavedRouteRule(current, key, networkId) ?: return null
        if (updated == current) return current
        return updated.takeIf { persist(preferences, it) }
    }

    @Synchronized
    fun remove(context: Context, networkId: String): NetworkProfileState? {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val current = read(context)
        val normalized = normalizeNetworkId(networkId) ?: return null
        val updated = removeSavedNetwork(current, normalized)
        if (updated.profiles.size == current.profiles.size) return null
        return updated.takeIf {
            persist(preferences, it, removedIds = setOf(normalized))
        }
    }

    @Synchronized
    fun move(context: Context, networkId: String, offset: Int): NetworkProfileState? =
        update(context) { moveSavedNetwork(it, networkId, offset) }

    private fun update(
        context: Context,
        transform: (NetworkProfileState) -> NetworkProfileState,
    ): NetworkProfileState? {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val current = read(context)
        val updated = transform(current)
        if (updated == current) return current
        return updated.takeIf { persist(preferences, it) }
    }

    private fun persist(
        preferences: android.content.SharedPreferences,
        state: NetworkProfileState,
        migrationComplete: Boolean = true,
        enabledNetworksMigrated: Boolean = true,
        removedIds: Set<String> = emptySet(),
    ): Boolean {
        val editor = preferences.edit()
        stage(editor, state, migrationComplete, enabledNetworksMigrated, removedIds)
        return editor.commit()
    }

    internal fun stage(
        editor: android.content.SharedPreferences.Editor,
        state: NetworkProfileState,
        migrationComplete: Boolean = true,
        enabledNetworksMigrated: Boolean = true,
        removedIds: Set<String> = emptySet(),
    ) {
        val normalizedProfiles = state.profiles.mapNotNull { profile ->
            normalizeNetworkId(profile.networkId)?.let { id -> profile.copy(networkId = id) }
        }.distinctBy(SavedNetwork::networkId)
        val normalizedRouteRules = state.routeRules.mapNotNull { (key, target) ->
            val normalizedKey = key.trim()
            when {
                normalizedKey.isEmpty() -> null
                target.isEmpty() -> normalizedKey to ""
                else -> normalizeNetworkId(target)?.let { id -> normalizedKey to id }
            }
        }.toMap()
        val normalizedState = state.copy(
            profiles = normalizedProfiles,
            selectedNetworkId = normalizeNetworkId(state.selectedNetworkId)
                ?.takeIf { selected -> normalizedProfiles.any { it.networkId == selected } }
                ?: normalizedProfiles.firstOrNull()?.networkId.orEmpty(),
            enabledNetworkIds = state.enabledNetworkIds
                .mapNotNull(::normalizeNetworkId)
                .filter { id -> normalizedProfiles.any { it.networkId == id } }
                .toSet(),
            routeRules = normalizedRouteRules,
        )
        editor.putStringSet(KEY_NETWORK_IDS, normalizedState.profiles.map(SavedNetwork::networkId).toSet())
        editor.putString(KEY_NETWORK_ORDER, normalizedState.profiles.joinToString(",", transform = SavedNetwork::networkId))
        editor.putString(KEY_SELECTED_NETWORK_ID, normalizedState.selectedNetworkId)
        editor.putString(KEY_NETWORK_ID, normalizedState.selectedNetworkId)
        editor.putBoolean(KEY_MIGRATION_COMPLETE, migrationComplete)
        editor.putStringSet(KEY_ENABLED_NETWORK_IDS, normalizedState.enabledNetworkIds)
        editor.putBoolean(KEY_ENABLED_NETWORKS_MIGRATED, enabledNetworksMigrated)
        editor.putString(KEY_ROUTE_RULES, encodeRouteRules(normalizedState.routeRules))
        normalizedState.profiles.forEach { profile ->
            editor.putString(profileKey(profile.networkId, "name"), profile.name)
            editor.putLong(profileKey(profile.networkId, "created"), profile.createdAtMillis)
            editor.putLong(profileKey(profile.networkId, "lastUsed"), profile.lastUsedAtMillis)
        }
        removedIds.forEach { id ->
            editor.remove(profileKey(id, "name"))
            editor.remove(profileKey(id, "created"))
            editor.remove(profileKey(id, "lastUsed"))
        }
    }

    private fun encodeRouteRules(rules: Map<String, String>): String = rules.entries
        .sortedBy { it.key }
        .joinToString("\n") { (key, value) ->
            "${encodeRouteRulePart(key)}:${encodeRouteRulePart(value)}"
        }

    private fun decodeRouteRules(raw: String?): Map<String, String> {
        if (raw.isNullOrEmpty()) return emptyMap()
        return raw.lineSequence().mapNotNull { line ->
            val separator = line.indexOf(':')
            if (separator < 0) return@mapNotNull null
            val key = decodeRouteRulePart(line.substring(0, separator))?.trim()
            val value = decodeRouteRulePart(line.substring(separator + 1))?.trim()
            when {
                key.isNullOrEmpty() -> null
                value.isNullOrEmpty() -> key to ""
                else -> normalizeNetworkId(value)?.let { id -> key to id }
            }
        }.toMap()
    }

    private fun encodeRouteRulePart(value: String): String =
        Base64.getUrlEncoder().withoutPadding()
            .encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun decodeRouteRulePart(value: String): String? = runCatching {
        String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8)
    }.getOrNull()

    private fun profileKey(networkId: String, field: String): String = "$PROFILE_PREFIX$networkId.$field"
}
