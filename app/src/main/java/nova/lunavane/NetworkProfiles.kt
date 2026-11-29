package nova.lunavane

internal data class SavedNetwork(
    val networkId: String,
    val name: String = "",
    val createdAtMillis: Long,
    val lastUsedAtMillis: Long = 0L,
)

internal data class NetworkProfileState(
    val profiles: List<SavedNetwork> = emptyList(),
    val selectedNetworkId: String = "",
    val enabledNetworkIds: Set<String> = emptySet(),
    val routeRules: Map<String, String> = emptyMap(),
)

internal fun migrateLegacyNetwork(
    state: NetworkProfileState,
    legacyNetworkId: String,
    nowMillis: Long,
): NetworkProfileState {
    val legacyId = normalizeNetworkId(legacyNetworkId) ?: return state
    val profiles = if (state.profiles.any { it.networkId == legacyId }) {
        state.profiles
    } else {
        state.profiles + SavedNetwork(networkId = legacyId, createdAtMillis = nowMillis)
    }
    val selected = normalizeNetworkId(state.selectedNetworkId)
        ?.takeIf { id -> profiles.any { it.networkId == id } }
        ?: legacyId
    return state.copy(profiles = profiles, selectedNetworkId = selected)
}

/**
 * Brings the legacy single-network selection into [NetworkProfileState.enabledNetworkIds].
 *
 * [migrationComplete] is persisted only after the migrated state has been written, so a
 * failed write retries on the next read. Once complete, disabling the selected network
 * must not re-enable it on a later launch.
 */
internal fun migrateEnabledNetworkSelection(
    state: NetworkProfileState,
    migrationComplete: Boolean,
): NetworkProfileState {
    if (migrationComplete) return state
    val selected = normalizeNetworkId(state.selectedNetworkId)
        ?.takeIf { id -> state.profiles.any { it.networkId == id } }
        ?: return state
    if (selected in state.enabledNetworkIds) return state
    return state.copy(enabledNetworkIds = state.enabledNetworkIds + selected)
}

internal fun setSavedNetworkEnabled(
    state: NetworkProfileState,
    networkId: String,
    enabled: Boolean,
): NetworkProfileState? {
    val normalized = normalizeNetworkId(networkId) ?: return null
    if (state.profiles.none { it.networkId == normalized }) return null
    val enabledIds = if (enabled) {
        state.enabledNetworkIds + normalized
    } else {
        state.enabledNetworkIds - normalized
    }
    if (enabledIds == state.enabledNetworkIds) return state
    return state.copy(enabledNetworkIds = enabledIds)
}

/**
 * Sets a route rule target. A null [networkId] removes the rule, an empty string keeps
 * the rule but marks it disabled, and any other value must be a valid network ID.
 */
internal fun setSavedRouteRule(
    state: NetworkProfileState,
    key: String,
    networkId: String?,
): NetworkProfileState? {
    val normalizedKey = key.trim()
    if (normalizedKey.isEmpty()) return null
    val target = when {
        networkId == null -> null
        networkId.trim().isEmpty() -> ""
        else -> normalizeNetworkId(networkId.trim()) ?: return null
    }
    val routeRules = state.routeRules.toMutableMap()
    if (target == null) {
        if (routeRules.remove(normalizedKey) == null) return state
    } else {
        val previous = routeRules.put(normalizedKey, target)
        if (previous == target) return state
    }
    return state.copy(routeRules = routeRules)
}

internal fun addSavedNetwork(
    state: NetworkProfileState,
    networkId: String,
    name: String,
    nowMillis: Long,
): NetworkProfileState? {
    val normalized = normalizeNetworkId(networkId) ?: return null
    if (state.profiles.any { it.networkId == normalized }) return null
    return state.copy(
        profiles = state.profiles + SavedNetwork(
            networkId = normalized,
            name = name.trim(),
            createdAtMillis = nowMillis,
        ),
    )
}

internal fun renameSavedNetwork(
    state: NetworkProfileState,
    networkId: String,
    name: String,
): NetworkProfileState {
    val normalized = normalizeNetworkId(networkId) ?: return state
    return state.copy(
        profiles = state.profiles.map { profile ->
            if (profile.networkId == normalized) profile.copy(name = name.trim()) else profile
        },
    )
}

internal fun selectSavedNetwork(
    state: NetworkProfileState,
    networkId: String,
): NetworkProfileState {
    val normalized = normalizeNetworkId(networkId) ?: return state
    if (state.profiles.none { it.networkId == normalized }) return state
    return state.copy(selectedNetworkId = normalized)
}

internal fun markSavedNetworkUsed(
    state: NetworkProfileState,
    networkId: String,
    usedAtMillis: Long,
): NetworkProfileState {
    val normalized = normalizeNetworkId(networkId) ?: return state
    return state.copy(
        profiles = state.profiles.map { profile ->
            if (profile.networkId == normalized) {
                profile.copy(lastUsedAtMillis = usedAtMillis)
            } else {
                profile
            }
        },
    )
}

internal fun removeSavedNetwork(
    state: NetworkProfileState,
    networkId: String,
): NetworkProfileState {
    val normalized = normalizeNetworkId(networkId) ?: return state
    val profiles = state.profiles.filterNot { it.networkId == normalized }
    val selected = if (state.selectedNetworkId == normalized) {
        profiles.firstOrNull()?.networkId.orEmpty()
    } else {
        state.selectedNetworkId
    }
    return state.copy(
        profiles = profiles,
        selectedNetworkId = selected,
        enabledNetworkIds = state.enabledNetworkIds - normalized,
        routeRules = state.routeRules.filterValues { it != normalized },
    )
}

internal fun moveSavedNetwork(
    state: NetworkProfileState,
    networkId: String,
    offset: Int,
): NetworkProfileState {
    val index = state.profiles.indexOfFirst { it.networkId == networkId }
    val targetIndex = index + offset
    if (index < 0 || targetIndex !in state.profiles.indices) return state
    val profiles = state.profiles.toMutableList()
    val moved = profiles.removeAt(index)
    profiles.add(targetIndex, moved)
    return state.copy(profiles = profiles)
}
