package nova.lunavane.vpn

import java.math.BigInteger

internal sealed interface CidrDifferenceResult {
    data class Success(val prefixes: List<IpPrefix>) : CidrDifferenceResult
    data object LimitExceeded : CidrDifferenceResult
}

/**
 * 计算一个 VPN 前缀减去排除前缀后的最小 CIDR 集合。
 *
 * 仅返回原始前缀的子集，不会生成更宽的前缀。结果数量超过上限时整体失败，调用方
 * 必须报告不支持，不能忽略排除规则后继续扩大 TUN 路由。
 */
internal fun cidrDifference(
    source: IpPrefix,
    exclusions: Collection<IpPrefix>,
    maximumPrefixes: Int,
): CidrDifferenceResult {
    if (maximumPrefixes < 0) return CidrDifferenceResult.LimitExceeded
    val bits = source.address.bitLength
    val sourceRange = source.toRange()
    val clipped = exclusions.asSequence()
        .filter { it.version == source.version }
        .map(IpPrefix::toRange)
        .filter { it.end >= sourceRange.start && it.start <= sourceRange.end }
        .map { range ->
            AddressRange(
                start = range.start.max(sourceRange.start),
                end = range.end.min(sourceRange.end),
            )
        }
        .sortedBy(AddressRange::start)
        .toList()
    if (clipped.isEmpty()) {
        return if (maximumPrefixes >= 1) {
            CidrDifferenceResult.Success(listOf(source))
        } else {
            CidrDifferenceResult.LimitExceeded
        }
    }

    val merged = mutableListOf<AddressRange>()
    for (range in clipped) {
        val previous = merged.lastOrNull()
        if (previous != null && range.start <= previous.end + BigInteger.ONE) {
            merged[merged.lastIndex] = AddressRange(previous.start, previous.end.max(range.end))
        } else {
            merged += range
        }
    }

    val remaining = mutableListOf<AddressRange>()
    var cursor = sourceRange.start
    for (excluded in merged) {
        if (cursor < excluded.start) remaining += AddressRange(cursor, excluded.start - BigInteger.ONE)
        cursor = maxOf(cursor, excluded.end + BigInteger.ONE)
        if (cursor > sourceRange.end) break
    }
    if (cursor <= sourceRange.end) remaining += AddressRange(cursor, sourceRange.end)

    val result = mutableListOf<IpPrefix>()
    for (range in remaining) {
        var address = range.start
        while (address <= range.end) {
            val alignmentBits = if (address == BigInteger.ZERO) bits else address.lowestSetBit
            val remainingBits = (range.end - address + BigInteger.ONE).bitLength() - 1
            val hostBits = minOf(alignmentBits, remainingBits)
            val prefixLength = bits - hostBits
            val prefix = IpPrefix.of(address.toIpAddress(source.version), prefixLength)
                ?: return CidrDifferenceResult.LimitExceeded
            result += prefix
            if (result.size > maximumPrefixes) return CidrDifferenceResult.LimitExceeded
            address += BigInteger.ONE.shiftLeft(hostBits)
        }
    }
    return CidrDifferenceResult.Success(result.distinct().sortedWith(
        compareBy<IpPrefix>({ it.version }, { it.prefixLength }, { it.address.toString() }),
    ))
}

private data class AddressRange(val start: BigInteger, val end: BigInteger)

private fun IpPrefix.toRange(): AddressRange {
    val start = BigInteger(1, address.toByteArray())
    val hostBits = address.bitLength - prefixLength
    val size = BigInteger.ONE.shiftLeft(hostBits)
    return AddressRange(start, start + size - BigInteger.ONE)
}

private fun BigInteger.toIpAddress(version: Int): IpAddress {
    val size = if (version == 4) 4 else 16
    val raw = toByteArray()
    val bytes = ByteArray(size)
    val sourceOffset = (raw.size - size).coerceAtLeast(0)
    val count = minOf(raw.size, size)
    raw.copyInto(bytes, destinationOffset = size - count, startIndex = sourceOffset, endIndex = sourceOffset + count)
    return IpAddress.fromBytes(bytes, 0, size) ?: error("Invalid address length")
}
