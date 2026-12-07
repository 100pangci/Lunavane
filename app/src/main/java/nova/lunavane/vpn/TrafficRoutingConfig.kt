package nova.lunavane.vpn

/** 客户端本地流量策略；这些设置不会修改 ZeroTier 控制器下发的配置。 */
data class TrafficRoutingConfig(
    val application: ApplicationRoutingConfig = ApplicationRoutingConfig(),
    val networkPolicies: Map<String, NetworkTrafficPolicy> = emptyMap(),
    val defaultRoutes: DefaultRouteSelection = DefaultRouteSelection(),
    val customRoutes: List<CustomRoute> = emptyList(),
    val exclusions: RouteExclusionConfig = RouteExclusionConfig(),
    val dns: DnsPolicy = DnsPolicy(),
    val mtuUpperBound: Int? = null,
)

data class NetworkTrafficPolicy(
    val acceptManagedAddresses: Boolean = true,
    val acceptManagedRoutes: Boolean = true,
    val acceptIpv4DefaultRoute: Boolean = true,
    val acceptIpv6DefaultRoute: Boolean = true,
    val acceptManagedDns: Boolean = true,
    /** 键为规范化 CIDR；缺失时沿用 acceptManagedRoutes。 */
    val managedRouteDecisions: Map<String, ManagedRouteDecision> = emptyMap(),
)

enum class ManagedRouteDecision {
    USE,
    IGNORE,
}

data class DefaultRouteSelection(
    val ipv4NetworkId: String? = null,
    val ipv4DecisionMade: Boolean = false,
    val ipv6NetworkId: String? = null,
    val ipv6DecisionMade: Boolean = false,
)

data class CustomRoute(
    val id: String,
    val destination: String,
    val networkId: String,
    val nextHop: String? = null,
    val enabled: Boolean = true,
    val note: String = "",
)

data class RouteExclusionConfig(
    val cidrs: Set<String> = emptySet(),
    val excludePhysicalLan: Boolean = false,
)

enum class DnsPolicyMode {
    AUTOMATIC,
    NETWORK,
    DISABLED,
    CUSTOM,
}

enum class CustomDnsTransport {
    VPN,
    SYSTEM_NETWORK,
}

data class DnsPolicy(
    val mode: DnsPolicyMode = DnsPolicyMode.AUTOMATIC,
    val networkId: String? = null,
    val customServers: List<String> = emptyList(),
    val customDomain: String = "",
    val customTransport: CustomDnsTransport = CustomDnsTransport.VPN,
)

internal data class TrafficPolicyValidation<T>(
    val value: T?,
    val error: String? = null,
) {
    val isValid: Boolean get() = error == null
}

/** 校验并规范化用户输入的 CIDR；无效输入不会进入 Android 路由表。 */
internal fun normalizeCidr(text: String): TrafficPolicyValidation<String> {
    val prefix = IpPrefix.parse(text)
        ?: return TrafficPolicyValidation(null, "invalid CIDR")
    return TrafficPolicyValidation(prefix.toString())
}

/** 校验字面 IP 地址，不允许主机名触发 DNS 查询。 */
internal fun normalizeIpAddress(text: String): TrafficPolicyValidation<String> {
    val address = IpAddress.parse(text)
        ?: return TrafficPolicyValidation(null, "invalid IP address")
    if (address.isUnspecified || address.isMulticast || address.isBroadcast) {
        return TrafficPolicyValidation(null, "address is not a usable unicast address")
    }
    return TrafficPolicyValidation(address.toString())
}

/** 验证网络 ID 并统一为 16 位小写十六进制。 */
internal fun normalizeTrafficNetworkId(text: String): TrafficPolicyValidation<String> {
    val normalized = text.trim().lowercase()
    if (normalized.length != 16 || normalized.any { it.digitToIntOrNull(16) == null }) {
        return TrafficPolicyValidation(null, "invalid network ID")
    }
    return TrafficPolicyValidation(normalized)
}

/** 自定义路由只能以规范化前缀、网络和下一跳的组合作为重复检测键。 */
internal fun CustomRoute.duplicateKey(): String? {
    val cidr = normalizeCidr(destination).value ?: return null
    val network = normalizeTrafficNetworkId(networkId).value ?: return null
    val gateway = nextHop?.takeIf(String::isNotBlank)
    if (gateway != null && normalizeIpAddress(gateway).value == null) return null
    return "$network|$cidr"
}

/** 约束自定义 MTU 上限；最终值仍由规划器与网络实际 MTU 取最小值。 */
internal fun normalizeMtuUpperBound(value: Int?): TrafficPolicyValidation<Int?> {
    if (value == null) return TrafficPolicyValidation(null)
    if (value !in 576..9000) return TrafficPolicyValidation(null, "MTU must be between 576 and 9000")
    return TrafficPolicyValidation(value)
}
