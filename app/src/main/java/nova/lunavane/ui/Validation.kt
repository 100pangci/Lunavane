package nova.lunavane.ui

import nova.lunavane.isValidNetworkId as isValidNetworkProfileId
import nova.lunavane.vpn.IpPrefix
import nova.lunavane.vpn.MultiNetworkRouteRules

private fun isHex(value: String): Boolean = value.all { it.digitToIntOrNull(16) != null }

internal fun sanitizeHexInput(value: String, maxLength: Int): String =
    value.filter { it.digitToIntOrNull(16) != null }.take(maxLength).lowercase()

internal fun isValidHexId(value: String, length: Int, requireNonZero: Boolean = false): Boolean =
    value.length == length && isHex(value) && (!requireNonZero || value.toULongOrNull(16) != 0uL)

internal fun isValidNetworkId(value: String): Boolean = isValidNetworkProfileId(value)

internal fun isValidMoonWorldId(value: String): Boolean = isValidHexId(value, 16, requireNonZero = true)

internal fun isValidMoonSeed(value: String): Boolean = isValidHexId(value, 10, requireNonZero = true)

/**
 * Route rule keys are IP prefixes such as `10.0.0.0/8` or `fd00::/64`.
 */
internal fun isValidRoutePrefix(value: String): Boolean {
    val text = value.trim()
    val slash = text.lastIndexOf('/')
    if (slash <= 0 || slash == text.lastIndex) return false
    val address = text.substring(0, slash)
    if (address.any(Char::isWhitespace)) return false
    val prefix = text.substring(slash + 1).toIntOrNull() ?: return false
    return when {
        address.contains(':') -> prefix in 0..128 && isValidIpv6Literal(address)
        address.contains('.') -> prefix in 0..32 && isValidIpv4Literal(address)
        else -> false
    }
}

/**
 * Converts a user-entered IPv4/IPv6 CIDR prefix into the canonical rule key used by the
 * routing layer (`route:ipv4:<prefix>` or `route:ipv6:<prefix>`). Host bits are masked by
 * [IpPrefix.parse], so `192.0.2.5/24` and `192.0.2.0/24` produce the same rule key.
 */
internal fun canonicalRoutePrefixKey(value: String): String? {
    val text = value.trim()
    if (!isValidRoutePrefix(text)) return null
    return IpPrefix.parse(text)?.let { prefix -> MultiNetworkRouteRules.routeKey(prefix) }
}

private fun isValidIpv4Literal(value: String): Boolean {
    val parts = value.split('.')
    if (parts.size != 4) return false
    return parts.all { part ->
        part.isNotEmpty() &&
            part.all { it in '0'..'9' } &&
            (part.length == 1 || part.first() != '0') &&
            part.toIntOrNull()?.let { it in 0..255 } == true
    }
}

private fun isValidIpv6Literal(value: String): Boolean {
    if (value.isEmpty()) return false
    if (value.any { it != ':' && it.digitToIntOrNull(16) == null }) return false
    val compressed = value.indexOf("::")
    val hasCompression = compressed >= 0
    if (hasCompression && value.indexOf("::", compressed + 2) >= 0) return false
    val groups = if (hasCompression) {
        val head = value.substring(0, compressed)
        val tail = value.substring(compressed + 2)
        val left = if (head.isEmpty()) emptyList() else head.split(':')
        val right = if (tail.isEmpty()) emptyList() else tail.split(':')
        left + right
    } else {
        if (value.startsWith(':') || value.endsWith(':')) return false
        value.split(':')
    }
    if (groups.any { group ->
            group.isEmpty() ||
                group.length > 4 ||
                group.any { it.digitToIntOrNull(16) == null }
        }
    ) {
        return false
    }
    return if (hasCompression) groups.size <= 7 else groups.size == 8
}
