package nova.lunavane.automation

import java.util.UUID

private val ID_CHARACTERS = "0123456789abcdef"

internal fun generateTrustedProfileId(): String = UUID.randomUUID().toString()
    .filter { it in ID_CHARACTERS }
    .take(16)

internal fun sanitizeTrustedName(raw: String, fallback: String = ""): String {
    val cleaned = raw.filterNot(Char::isISOControl).trim().take(60)
    return cleaned.ifBlank { fallback.take(60) }
}

/**
 * Normalizes one rule. Returns null when the rule cannot ever match a real
 * network (missing SSID or an exact rule with no valid BSSID).
 */
internal fun normalizeTrustedProfile(
    profile: TrustedWifiProfile,
    fallbackId: String = generateTrustedProfileId(),
): TrustedWifiProfile? {
    val ssid = normalizeObservedSsid(profile.ssid) ?: return null
    // Masked placeholders are what the platform reports when it withholds the
    // access point; they can never identify a real AP, so they are not stored.
    val bssids = profile.bssids.mapNotNull(::normalizeObservedBssid).toSet()
    val mode = when {
        profile.matchMode == TrustedWifiMatchMode.SSID_AND_BSSID && bssids.isEmpty() ->
            TrustedWifiMatchMode.SSID
        else -> profile.matchMode
    }
    return TrustedWifiProfile(
        id = profile.id.takeIf(::isValidProfileId) ?: fallbackId,
        name = sanitizeTrustedName(profile.name, ssid),
        ssid = ssid,
        bssids = if (mode == TrustedWifiMatchMode.SSID_AND_BSSID) bssids else emptySet(),
        matchMode = mode,
        enabled = profile.enabled,
    )
}

internal fun isValidProfileId(value: String): Boolean =
    value.length in 1..64 && value.all { it.isLetterOrDigit() || it == '-' || it == '_' }

/**
 * Profile IDs must stay unique inside one settings write. Duplicates are dropped
 * so a malformed import cannot create rules that cannot be edited or deleted
 * independently.
 */
internal fun normalizeTrustedProfiles(profiles: List<TrustedWifiProfile>): List<TrustedWifiProfile> {
    val seen = HashSet<String>()
    return profiles.mapNotNull { raw ->
        val profile = normalizeTrustedProfile(raw) ?: return@mapNotNull null
        if (!seen.add(profile.id)) null else profile
    }
}

/** Adds or replaces one rule and keeps list order stable. */
internal fun upsertTrustedProfile(
    profiles: List<TrustedWifiProfile>,
    profile: TrustedWifiProfile,
): List<TrustedWifiProfile> {
    val normalized = normalizeTrustedProfile(profile) ?: return profiles
    val index = profiles.indexOfFirst { it.id == normalized.id }
    return if (index >= 0) {
        profiles.toMutableList().also { it[index] = normalized }
    } else {
        profiles + normalized
    }
}

internal fun removeTrustedProfile(
    profiles: List<TrustedWifiProfile>,
    profileId: String,
): List<TrustedWifiProfile> = profiles.filterNot { it.id == profileId }
