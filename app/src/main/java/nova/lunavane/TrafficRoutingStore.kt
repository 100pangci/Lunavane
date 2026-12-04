package nova.lunavane

import android.content.Context
import nova.lunavane.vpn.ApplicationRoutingConfig
import nova.lunavane.vpn.ApplicationRoutingMode
import nova.lunavane.vpn.CustomDnsTransport
import nova.lunavane.vpn.CustomRoute
import nova.lunavane.vpn.DefaultRouteSelection
import nova.lunavane.vpn.IpPrefix
import nova.lunavane.vpn.DnsPolicy
import nova.lunavane.vpn.DnsPolicyMode
import nova.lunavane.vpn.ManagedRouteDecision
import nova.lunavane.vpn.NetworkTrafficPolicy
import nova.lunavane.vpn.RouteExclusionConfig
import nova.lunavane.vpn.TrafficRoutingConfig
import nova.lunavane.vpn.normalizeCidr
import nova.lunavane.vpn.normalizeIpAddress
import org.json.JSONArray
import org.json.JSONObject

internal data class TrafficRoutingLoad(
    val config: TrafficRoutingConfig,
    val error: String? = null,
)

internal object TrafficRoutingStore {
    private const val PREFERENCES = "nova"
    private const val KEY_CONFIG = "trafficRoutingConfig.v1"

    @Synchronized
    fun load(context: Context): TrafficRoutingLoad {
        val raw = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(KEY_CONFIG, null)
            ?: return TrafficRoutingLoad(TrafficRoutingConfig())
        val decoded = TrafficRoutingJsonCodec.decode(raw)
        return if (decoded != null) {
            TrafficRoutingLoad(decoded)
        } else {
            TrafficRoutingLoad(
                config = TrafficRoutingConfig(
                    application = ApplicationRoutingConfig(ApplicationRoutingMode.ALLOWLIST),
                ),
                error = "Saved traffic configuration could not be parsed; application routing failed closed",
            )
        }
    }

    fun read(context: Context): TrafficRoutingConfig = load(context).config

    @Synchronized
    fun write(context: Context, config: TrafficRoutingConfig): Boolean = runCatching {
        val editor = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
        stage(editor, config)
        editor.commit()
    }.getOrDefault(false)

    internal fun stage(editor: android.content.SharedPreferences.Editor, config: TrafficRoutingConfig) {
        val encoded = TrafficRoutingJsonCodec.encode(config)
        require(encoded.toByteArray(Charsets.UTF_8).size <= TrafficRoutingJsonCodec.MAX_ENCODED_BYTES)
        editor.putString(KEY_CONFIG, encoded)
    }
}

/** 本地偏好设置与版本化客户端配置共用的流量策略 JSON 编解码器。 */
internal object TrafficRoutingJsonCodec {
    const val MAX_ENCODED_BYTES = 1_048_576
    private const val MAX_PACKAGES = 4096
    private const val MAX_POLICIES = 512
    private const val MAX_CUSTOM_ROUTES = 4096
    private const val MAX_EXCLUSIONS = 4096

    fun encode(config: TrafficRoutingConfig): String {
        require(config.application.packages.size <= MAX_PACKAGES)
        require(config.networkPolicies.size <= MAX_POLICIES)
        require(config.customRoutes.size <= MAX_CUSTOM_ROUTES)
        require(config.exclusions.cidrs.size <= MAX_EXCLUSIONS)
        require(config.dns.customServers.size <= 4)
        require(config.networkPolicies.values.all { it.managedRouteDecisions.size <= MAX_EXCLUSIONS })
        val root = JSONObject()
        root.put("version", 1)
        root.put("application", JSONObject().apply {
            put("mode", config.application.mode.name)
            put("packages", JSONArray().apply {
                config.application.packages.sorted().forEach(::put)
            })
        })
        root.put("networkPolicies", JSONArray().apply {
            config.networkPolicies.toSortedMap().forEach { (networkId, policy) ->
                put(JSONObject().apply {
                    put("networkId", networkId)
                    put("acceptManagedAddresses", policy.acceptManagedAddresses)
                    put("acceptManagedRoutes", policy.acceptManagedRoutes)
                    put("acceptIpv4DefaultRoute", policy.acceptIpv4DefaultRoute)
                    put("acceptIpv6DefaultRoute", policy.acceptIpv6DefaultRoute)
                    put("acceptManagedDns", policy.acceptManagedDns)
                    put("routeDecisions", JSONObject().apply {
                        policy.managedRouteDecisions.toSortedMap().forEach { (cidr, decision) ->
                            put(cidr, decision.name)
                        }
                    })
                })
            }
        })
        root.put("defaultRoutes", JSONObject().apply {
            put("ipv4NetworkId", config.defaultRoutes.ipv4NetworkId)
            put("ipv4DecisionMade", config.defaultRoutes.ipv4DecisionMade)
            put("ipv6NetworkId", config.defaultRoutes.ipv6NetworkId)
            put("ipv6DecisionMade", config.defaultRoutes.ipv6DecisionMade)
        })
        root.put("customRoutes", JSONArray().apply {
            config.customRoutes.sortedBy(CustomRoute::id).forEach { route ->
                put(JSONObject().apply {
                    put("id", route.id)
                    put("destination", route.destination)
                    put("networkId", route.networkId)
                    put("nextHop", route.nextHop)
                    put("enabled", route.enabled)
                    put("note", route.note)
                })
            }
        })
        root.put("exclusions", JSONObject().apply {
            put("cidrs", JSONArray().apply {
                config.exclusions.cidrs.sorted().forEach(::put)
            })
            put("excludePhysicalLan", config.exclusions.excludePhysicalLan)
        })
        root.put("dns", JSONObject().apply {
            put("mode", config.dns.mode.name)
            put("networkId", config.dns.networkId)
            put("customServers", JSONArray().apply { config.dns.customServers.forEach(::put) })
            put("customDomain", config.dns.customDomain)
            put("customTransport", config.dns.customTransport.name)
        })
        root.put("mtuUpperBound", config.mtuUpperBound)
        return root.toString()
    }

    fun decode(raw: String): TrafficRoutingConfig? {
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_ENCODED_BYTES) return null
        return runCatching {
            val root = JSONObject(raw)
            require(root.optInt("version", -1) == 1)
            val app = root.optJSONObject("application") ?: error("Missing application policy")
            val packages = app.optJSONArray("packages")?.readStrings(MAX_PACKAGES)
                ?: error("Invalid application package list")
            val applicationMode = enumValueOrNull<ApplicationRoutingMode>(app.optString("mode"))
                ?: error("Invalid application routing mode")
            val application = ApplicationRoutingConfig(
                mode = applicationMode,
                packages = packages.filter { it.length <= 255 }.toSet(),
            )

            val policies = LinkedHashMap<String, NetworkTrafficPolicy>()
            val policyArray = root.optJSONArray("networkPolicies") ?: error("Missing network policies")
            require(policyArray.length() <= MAX_POLICIES)
            for (index in 0 until policyArray.length()) {
                val item = policyArray.optJSONObject(index) ?: error("Invalid network policy")
                val networkId = item.optString("networkId").trim().lowercase()
                if (networkId.length != 16 || networkId.any { it.digitToIntOrNull(16) == null }) {
                    error("Invalid network policy ID")
                }
                val routeDecisions = LinkedHashMap<String, ManagedRouteDecision>()
                val decisions = item.optJSONObject("routeDecisions") ?: error("Missing route decisions")
                require(decisions.length() <= MAX_EXCLUSIONS)
                val keys = decisions.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val cidr = normalizeCidr(key).value ?: error("Invalid managed route CIDR")
                    require(IpPrefix.parse(cidr)?.isDefault == false)
                    val decision = enumValueOrNull<ManagedRouteDecision>(decisions.optString(key))
                        ?: error("Invalid managed route decision")
                    routeDecisions[cidr] = decision
                }
                policies[networkId] = NetworkTrafficPolicy(
                    acceptManagedAddresses = item.getBoolean("acceptManagedAddresses"),
                    acceptManagedRoutes = item.getBoolean("acceptManagedRoutes"),
                    acceptIpv4DefaultRoute = item.getBoolean("acceptIpv4DefaultRoute"),
                    acceptIpv6DefaultRoute = item.getBoolean("acceptIpv6DefaultRoute"),
                    acceptManagedDns = item.getBoolean("acceptManagedDns"),
                    managedRouteDecisions = routeDecisions,
                )
            }

            val defaultRoutes = root.optJSONObject("defaultRoutes") ?: error("Missing default routes")
            val customRoutesArray = root.optJSONArray("customRoutes") ?: error("Missing custom routes")
            require(customRoutesArray.length() <= MAX_CUSTOM_ROUTES)
            val customRoutes = (0 until customRoutesArray.length()).map { index ->
                val item = customRoutesArray.optJSONObject(index) ?: error("Invalid custom route")
                val id = item.getString("id")
                val destination = item.getString("destination")
                val networkId = item.getString("networkId").trim().lowercase()
                require(id.isNotBlank() && id.length <= 120)
                require(normalizeCidr(destination).isValid)
                require(networkId.length == 16 && networkId.all { it.digitToIntOrNull(16) != null })
                val nextHop = item.optString("nextHop").takeIf(String::isNotBlank)
                if (nextHop != null) require(normalizeIpAddress(nextHop).isValid)
                CustomRoute(
                    id = id,
                    destination = destination,
                    networkId = networkId,
                    nextHop = nextHop,
                    enabled = item.getBoolean("enabled"),
                    note = item.optString("note").take(120),
                )
            }
            val exclusionObject = root.optJSONObject("exclusions") ?: error("Missing exclusions")
            val cidrs = exclusionObject.optJSONArray("cidrs")?.readStrings(MAX_EXCLUSIONS)
                ?: error("Invalid route exclusions")
            require(cidrs.all { normalizeCidr(it).isValid })
            val dnsObject = root.optJSONObject("dns") ?: error("Missing DNS policy")
            val dnsServers = dnsObject.optJSONArray("customServers")?.readStrings(4)
                ?: error("Invalid custom DNS server list")
            val dnsMode = enumValueOrNull<DnsPolicyMode>(dnsObject.optString("mode"))
                ?: error("Invalid DNS policy mode")
            val dnsTransport = enumValueOrNull<CustomDnsTransport>(dnsObject.optString("customTransport"))
                ?: error("Invalid custom DNS transport")
            val mtu = if (root.isNull("mtuUpperBound")) {
                null
            } else {
                root.optInt("mtuUpperBound", -1).takeIf { it in 576..9000 }
                    ?: error("Invalid MTU upper bound")
            }
            TrafficRoutingConfig(
                application = application,
                networkPolicies = policies,
                defaultRoutes = DefaultRouteSelection(
                    ipv4NetworkId = defaultRoutes.optString("ipv4NetworkId").takeIf(String::isNotBlank),
                    ipv4DecisionMade = defaultRoutes.getBoolean("ipv4DecisionMade"),
                    ipv6NetworkId = defaultRoutes.optString("ipv6NetworkId").takeIf(String::isNotBlank),
                    ipv6DecisionMade = defaultRoutes.getBoolean("ipv6DecisionMade"),
                ),
                customRoutes = customRoutes,
                exclusions = RouteExclusionConfig(
                    cidrs = cidrs.toSet(),
                    excludePhysicalLan = exclusionObject.getBoolean("excludePhysicalLan"),
                ),
                dns = DnsPolicy(
                    mode = dnsMode,
                    networkId = dnsObject.optString("networkId").takeIf(String::isNotBlank),
                    customServers = dnsServers,
                    customDomain = dnsObject.optString("customDomain").take(253),
                    customTransport = dnsTransport,
                ),
                mtuUpperBound = mtu,
            )
        }.getOrNull()
    }

    private fun JSONArray?.readStrings(maximum: Int): List<String>? {
        if (this == null) return emptyList()
        if (length() > maximum) return null
        return (0 until length()).map(::getString)
    }

    private inline fun <reified T : Enum<T>> enumValueOrNull(value: String): T? =
        enumValues<T>().firstOrNull { it.name == value }
}
