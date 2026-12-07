package nova.lunavane

import nova.lunavane.ui.AppearanceSettings
import nova.lunavane.ui.ThemeMode
import nova.lunavane.vpn.TrafficRoutingConfig
import nova.lunavane.vpn.MultiNetworkRouteRules
import org.json.JSONArray
import org.json.JSONObject

internal enum class ConfigurationApplyMode {
    MERGE,
    OVERWRITE,
}

internal data class ClientConfigurationDocument(
    val networks: NetworkProfileState,
    val trafficRouting: TrafficRoutingConfig,
    val appearance: AppearanceSettings,
    val moonSeeds: List<MoonSeed>,
    val importedMoonIds: Set<String>,
    val importedMoonSources: Map<String, String>,
)

internal data class ConfigurationImportSession(
    val document: ClientConfigurationDocument,
    val conflictingNetworkIds: Set<String>,
    val conflictingRouteRuleKeys: Set<String>,
    val trafficRoutingConflict: Boolean,
)

internal object ClientConfigurationCodec {
    const val MAX_DOCUMENT_BYTES = 2 * 1024 * 1024
    private const val FORMAT = "nova.lunavane.configuration"
    private const val VERSION = 1
    private const val MAX_NETWORKS = 512
    private const val MAX_ROUTE_RULES = 4096
    private const val MAX_MOON_ITEMS = 4096

    fun encode(document: ClientConfigurationDocument): String {
        val root = JSONObject().apply {
            put("format", FORMAT)
            put("version", VERSION)
            put("networks", JSONObject().apply {
                put("profiles", JSONArray().apply {
                    document.networks.profiles.forEach { profile ->
                        put(JSONObject().apply {
                            put("networkId", profile.networkId)
                            put("name", profile.name)
                            put("createdAtMillis", profile.createdAtMillis)
                            put("lastUsedAtMillis", profile.lastUsedAtMillis)
                        })
                    }
                })
                put("selectedNetworkId", document.networks.selectedNetworkId)
                put("enabledNetworkIds", JSONArray().apply {
                    document.networks.enabledNetworkIds.sorted().forEach(::put)
                })
                put("routeRules", JSONObject().apply {
                    document.networks.routeRules.toSortedMap().forEach { (key, value) -> put(key, value) }
                })
            })
            put("trafficRouting", JSONObject(TrafficRoutingJsonCodec.encode(document.trafficRouting)))
            put("appearance", JSONObject().apply {
                put("themeMode", document.appearance.themeMode.name)
                put("dynamicColor", document.appearance.dynamicColor)
            })
            put("moons", JSONObject().apply {
                put("orbitRequests", JSONArray().apply {
                    document.moonSeeds.sortedWith(compareBy(MoonSeed::worldId, MoonSeed::seed)).forEach { entry ->
                        put(JSONObject().apply {
                            put("worldId", entry.worldId)
                            put("seed", entry.seed)
                        })
                    }
                })
                put("importedWorlds", JSONArray().apply {
                    document.importedMoonIds.sorted().forEach { worldId ->
                        put(JSONObject().apply {
                            put("worldId", worldId)
                            put("source", document.importedMoonSources[worldId].orEmpty())
                        })
                    }
                })
            })
        }
        val encoded = root.toString()
        require(encoded.toByteArray(Charsets.UTF_8).size <= MAX_DOCUMENT_BYTES) {
            "Configuration document exceeds the size limit"
        }
        return encoded
    }

    fun decode(raw: String): ClientConfigurationDocument? {
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_DOCUMENT_BYTES) return null
        return runCatching {
            val root = JSONObject(raw)
            require(root.getString("format") == FORMAT)
            require(root.getInt("version") == VERSION)

            val networksObject = root.getJSONObject("networks")
            val profilesArray = networksObject.getJSONArray("profiles")
            require(profilesArray.length() <= MAX_NETWORKS)
            val profiles = (0 until profilesArray.length()).map { index ->
                val item = profilesArray.getJSONObject(index)
                val id = normalizeNetworkId(item.getString("networkId"))
                    ?: error("Invalid network ID")
                val name = item.optString("name").filterNot(Char::isISOControl).take(120)
                SavedNetwork(
                    networkId = id,
                    name = name,
                    createdAtMillis = item.optLong("createdAtMillis", 0L).coerceAtLeast(0L),
                    lastUsedAtMillis = item.optLong("lastUsedAtMillis", 0L).coerceAtLeast(0L),
                )
            }
            require(profiles.map(SavedNetwork::networkId).distinct().size == profiles.size)
            val profileIds = profiles.mapTo(linkedSetOf(), SavedNetwork::networkId)
            val selectedRaw = networksObject.optString("selectedNetworkId")
            val selected = if (selectedRaw.isBlank()) "" else {
                normalizeNetworkId(selectedRaw)?.takeIf { it in profileIds }
                    ?: error("Selected network is not in the profile list")
            }
            val enabledArray = networksObject.getJSONArray("enabledNetworkIds")
            val enabled = (0 until enabledArray.length()).map { index ->
                normalizeNetworkId(enabledArray.getString(index)) ?: error("Invalid enabled network ID")
            }.toSet()
            require(enabled.all { it in profileIds })

            val routeRuleObject = networksObject.getJSONObject("routeRules")
            require(routeRuleObject.length() <= MAX_ROUTE_RULES)
            val rawRules = LinkedHashMap<String, String>()
            val keys = routeRuleObject.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val target = routeRuleObject.getString(key)
                rawRules[key] = if (target.isBlank()) "" else {
                    normalizeNetworkId(target)?.takeIf { it in profileIds }
                        ?: error("Route rule references an unknown network")
                }
            }
            val normalizedRules = MultiNetworkRouteRules.normalize(rawRules)
            require(normalizedRules.size == rawRules.size)

            val trafficObject = root.getJSONObject("trafficRouting")
            val traffic = TrafficRoutingJsonCodec.decode(trafficObject.toString())
                ?: error("Invalid traffic-routing configuration")
            val appearanceObject = root.getJSONObject("appearance")
            val themeMode = ThemeMode.entries.firstOrNull {
                it.name == appearanceObject.getString("themeMode")
            } ?: error("Invalid theme mode")
            val appearance = AppearanceSettings(
                themeMode = themeMode,
                dynamicColor = appearanceObject.getBoolean("dynamicColor"),
            )

            val moonObject = root.getJSONObject("moons")
            val requestsArray = moonObject.getJSONArray("orbitRequests")
            val worldsArray = moonObject.getJSONArray("importedWorlds")
            require(requestsArray.length() <= MAX_MOON_ITEMS && worldsArray.length() <= MAX_MOON_ITEMS)
            val seeds = (0 until requestsArray.length()).map { index ->
                val item = requestsArray.getJSONObject(index)
                val worldId = normalizeWorldId(item.getString("worldId")) ?: error("Invalid Moon world ID")
                val seed = item.getString("seed").lowercase()
                require(seed.length == 10 && seed.any { it != '0' } && seed.all { it.digitToIntOrNull(16) != null })
                MoonSeed(worldId, seed)
            }.distinct()
            val sourceById = LinkedHashMap<String, String>()
            for (index in 0 until worldsArray.length()) {
                val item = worldsArray.getJSONObject(index)
                val worldId = normalizeWorldId(item.getString("worldId")) ?: error("Invalid imported Moon ID")
                sourceById[worldId] = item.optString("source").filterNot(Char::isISOControl).take(120)
            }
            ClientConfigurationDocument(
                networks = NetworkProfileState(
                    profiles = profiles,
                    selectedNetworkId = selected,
                    enabledNetworkIds = enabled,
                    routeRules = normalizedRules,
                ),
                trafficRouting = traffic,
                appearance = appearance,
                moonSeeds = seeds,
                importedMoonIds = sourceById.keys,
                importedMoonSources = sourceById,
            )
        }.getOrNull()
    }
}

internal fun previewConfigurationImport(
    currentNetworks: NetworkProfileState,
    currentTraffic: TrafficRoutingConfig,
    imported: ClientConfigurationDocument,
): ConfigurationImportSession {
    val currentProfiles = currentNetworks.profiles.mapTo(hashSetOf(), SavedNetwork::networkId)
    val importedProfiles = imported.networks.profiles.mapTo(hashSetOf(), SavedNetwork::networkId)
    val currentRules = currentNetworks.routeRules
    val importedRules = imported.networks.routeRules
    return ConfigurationImportSession(
        document = imported,
        conflictingNetworkIds = currentProfiles intersect importedProfiles,
        conflictingRouteRuleKeys = currentRules.keys intersect importedRules.keys
            .filterTo(hashSetOf()) { currentRules[it] != importedRules[it] },
        trafficRoutingConflict = currentTraffic != imported.trafficRouting,
    )
}

internal fun applyConfigurationImport(
    current: ClientConfigurationDocument,
    imported: ClientConfigurationDocument,
    mode: ConfigurationApplyMode,
    preferImportedConflicts: Boolean,
    importTrafficRouting: Boolean,
    importAppearance: Boolean,
): ClientConfigurationDocument {
    if (mode == ConfigurationApplyMode.OVERWRITE) {
        return imported.copy(
            trafficRouting = if (importTrafficRouting) imported.trafficRouting else current.trafficRouting,
            appearance = if (importAppearance) imported.appearance else current.appearance,
        )
    }

    val incomingById = imported.networks.profiles.associateBy(SavedNetwork::networkId)
    val mergedProfiles = current.networks.profiles.map { existing ->
        val incoming = incomingById[existing.networkId]
        if (incoming != null && preferImportedConflicts) incoming else existing
    }.toMutableList()
    val existingIds = mergedProfiles.mapTo(hashSetOf(), SavedNetwork::networkId)
    imported.networks.profiles.filterNot { it.networkId in existingIds }.forEach(mergedProfiles::add)
    val mergedIds = mergedProfiles.mapTo(hashSetOf(), SavedNetwork::networkId)
    val selectedNetworkId = when {
        preferImportedConflicts && imported.networks.selectedNetworkId in mergedIds -> imported.networks.selectedNetworkId
        current.networks.selectedNetworkId in mergedIds -> current.networks.selectedNetworkId
        imported.networks.selectedNetworkId in mergedIds -> imported.networks.selectedNetworkId
        else -> mergedProfiles.firstOrNull()?.networkId.orEmpty()
    }
    val rules = current.networks.routeRules.toMutableMap()
    imported.networks.routeRules.forEach { (key, value) ->
        if (preferImportedConflicts || key !in rules) rules[key] = value
    }
    val networkState = NetworkProfileState(
        profiles = mergedProfiles,
        selectedNetworkId = selectedNetworkId,
        enabledNetworkIds = (current.networks.enabledNetworkIds + imported.networks.enabledNetworkIds)
            .intersect(mergedIds),
        routeRules = rules,
    )
    val moonSeeds = (current.moonSeeds + imported.moonSeeds).distinct()
        .sortedWith(compareBy(MoonSeed::worldId, MoonSeed::seed))
    val moonSources = current.importedMoonSources.toMutableMap()
    imported.importedMoonSources.forEach { (id, source) ->
        if (preferImportedConflicts || id !in moonSources) moonSources[id] = source
    }
    return ClientConfigurationDocument(
        networks = networkState,
        trafficRouting = if (importTrafficRouting) imported.trafficRouting else current.trafficRouting,
        appearance = if (importAppearance) imported.appearance else current.appearance,
        moonSeeds = moonSeeds,
        importedMoonIds = current.importedMoonIds + imported.importedMoonIds,
        importedMoonSources = moonSources,
    )
}
