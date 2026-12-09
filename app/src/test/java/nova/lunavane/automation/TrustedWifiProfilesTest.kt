package nova.lunavane.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrustedWifiProfilesTest {
    @Test
    fun identitySourceMatchesEachSupportedAndroidRelease() {
        // API 26-28 predate NetworkCapabilities.transportInfo.
        assertEquals(WifiIdentitySource.PROCESS_CONNECTION_INFO, wifiIdentitySource(26, true))
        assertEquals(WifiIdentitySource.PROCESS_CONNECTION_INFO, wifiIdentitySource(28, true))
        // API 29-30 expose the WifiInfo bound to the callback's Network.
        assertEquals(WifiIdentitySource.TRANSPORT_INFO, wifiIdentitySource(29, true))
        assertEquals(WifiIdentitySource.TRANSPORT_INFO, wifiIdentitySource(30, true))
        // API 31+ also need the callback flag, but the source stays transportInfo.
        assertEquals(WifiIdentitySource.TRANSPORT_INFO, wifiIdentitySource(31, true))
        assertEquals(WifiIdentitySource.TRANSPORT_INFO, wifiIdentitySource(36, true))
        // Nothing location-sensitive is requested while trusted Wi-Fi is off.
        assertEquals(WifiIdentitySource.NONE, wifiIdentitySource(29, false))
        assertEquals(WifiIdentitySource.NONE, wifiIdentitySource(36, false))
    }

    @Test
    fun locationInfoIsRequestedOnlyWhenTrustedWifiCanReadIt() {
        assertFalse(includeLocationInfoInCallbacks(30, true, true, true))
        assertFalse(includeLocationInfoInCallbacks(31, false, true, true))
        assertFalse(includeLocationInfoInCallbacks(31, true, false, true))
        assertFalse(includeLocationInfoInCallbacks(31, true, true, false))
        assertTrue(includeLocationInfoInCallbacks(31, true, true, true))
        assertTrue(includeLocationInfoInCallbacks(36, true, true, true))
    }

    @Test
    fun bssidNormalizationAcceptsCommonSeparators() {
        assertEquals("aa:bb:cc:dd:ee:ff", normalizeBssid("AA:BB:CC:DD:EE:FF"))
        assertEquals("aa:bb:cc:dd:ee:ff", normalizeBssid("aa-bb-cc-dd-ee-ff"))
        assertEquals("aa:bb:cc:dd:ee:ff", normalizeBssid("aa.bb.cc.dd.ee.ff"))
        assertEquals("aa:bb:cc:dd:ee:ff", normalizeBssid("  aa:bb:cc:dd:ee:ff  "))
    }

    @Test
    fun bssidNormalizationRejectsMalformedValues() {
        assertNull(normalizeBssid(null))
        assertNull(normalizeBssid(""))
        assertNull(normalizeBssid("aa:bb:cc:dd:ee"))
        assertNull(normalizeBssid("aa:bb:cc:dd:ee:ff:11"))
        assertNull(normalizeBssid("gg:bb:cc:dd:ee:ff"))
        assertNull(normalizeBssid("a:bb:cc:dd:ee:ff"))
        assertNull(normalizeBssid("aa:bb:cc:dd:ee:ff:12"))
    }

    @Test
    fun maskedObservedBssidsAreRejected() {
        assertNull(normalizeObservedBssid("00:00:00:00:00:00"))
        assertNull(normalizeObservedBssid("02:00:00:00:00:00"))
        assertEquals("aa:bb:cc:dd:ee:ff", normalizeObservedBssid("aa:bb:cc:dd:ee:ff"))
    }

    @Test
    fun observedSsidStripsQuotesAndRejectsPlaceholders() {
        assertEquals("Home", normalizeObservedSsid("\"Home\""))
        assertEquals("Home", normalizeObservedSsid("Home"))
        assertNull(normalizeObservedSsid(null))
        assertNull(normalizeObservedSsid(""))
        assertNull(normalizeObservedSsid("<unknown ssid>"))
        assertNull(normalizeObservedSsid("UNKNOWN SSID"))
        assertNull(normalizeObservedSsid("\"\""))
    }

    @Test
    fun matchPrefersAnExactRuleOverAnSsidOnlyRule() {
        val ssidOnly = TrustedWifiProfile(
            id = "ssid-rule",
            name = "Home (any AP)",
            ssid = "Home",
            matchMode = TrustedWifiMatchMode.SSID,
        )
        val exact = TrustedWifiProfile(
            id = "exact-rule",
            name = "Home (kitchen AP)",
            ssid = "Home",
            bssids = setOf("aa:bb:cc:dd:ee:ff"),
            matchMode = TrustedWifiMatchMode.SSID_AND_BSSID,
        )
        val profiles = listOf(ssidOnly, exact)

        val exactMatch = matchTrustedWifi(WifiIdentity("Home", "aa:bb:cc:dd:ee:ff"), profiles)
        assertEquals("exact-rule", exactMatch?.profileId)

        val roaming = matchTrustedWifi(WifiIdentity("Home", "11:22:33:44:55:66"), profiles)
        assertEquals("ssid-rule", roaming?.profileId)
    }

    @Test
    fun disabledRulesAndUnknownIdentitiesNeverMatch() {
        val disabled = TrustedWifiProfile(
            id = "disabled",
            name = "Home",
            ssid = "Home",
            enabled = false,
        )
        assertNull(matchTrustedWifi(WifiIdentity("Home", null), listOf(disabled)))
        assertNull(matchTrustedWifi(WifiIdentity.UNKNOWN, listOf(disabled)))
        assertNull(matchTrustedWifi(null, listOf(disabled)))
        assertNull(
            matchTrustedWifi(
                WifiIdentity("Home", "aa:bb:cc:dd:ee:ff"),
                listOf(
                    TrustedWifiProfile(
                        id = "exact-no-bssid",
                        name = "Home",
                        ssid = "Home",
                        matchMode = TrustedWifiMatchMode.SSID_AND_BSSID,
                    ),
                ),
            ),
        )
    }

    @Test
    fun normalizationDowngradesAnExactRuleWithoutBssids() {
        val normalized = normalizeTrustedProfile(
            TrustedWifiProfile(
                id = "rule",
                name = "",
                ssid = "\"Home\"",
                bssids = setOf("not-a-bssid"),
                matchMode = TrustedWifiMatchMode.SSID_AND_BSSID,
            ),
        )
        assertNotNull(normalized)
        assertEquals(TrustedWifiMatchMode.SSID, normalized?.matchMode)
        assertEquals("Home", normalized?.ssid)
        assertEquals("Home", normalized?.name)
        assertTrue(normalized?.bssids?.isEmpty() == true)
    }

    @Test
    fun normalizationRejectsRulesWithoutAnSsid() {
        assertNull(
            normalizeTrustedProfile(
                TrustedWifiProfile(id = "rule", name = "x", ssid = "  "),
            ),
        )
        assertNull(
            normalizeTrustedProfile(
                TrustedWifiProfile(id = "rule", name = "x", ssid = "<unknown ssid>"),
            ),
        )
    }

    @Test
    fun profileIdsAreStableAndSafe() {
        val generated = generateTrustedProfileId()
        assertEquals(16, generated.length)
        assertTrue(isValidProfileId(generated))
        assertFalse(isValidProfileId(""))
        assertFalse(isValidProfileId("has space"))
        assertFalse(isValidProfileId("a".repeat(65)))
        // An invalid incoming id is replaced, never persisted verbatim.
        val normalized = normalizeTrustedProfile(
            TrustedWifiProfile(id = "bad id!", name = "n", ssid = "Home"),
            fallbackId = "fallback",
        )
        assertEquals("fallback", normalized?.id)
    }

    @Test
    fun duplicateIdsAreDroppedOnNormalization() {
        val profiles = listOf(
            TrustedWifiProfile(id = "same", name = "A", ssid = "NetA"),
            TrustedWifiProfile(id = "same", name = "B", ssid = "NetB"),
            TrustedWifiProfile(id = "other", name = "C", ssid = "NetC"),
        )
        val normalized = normalizeTrustedProfiles(profiles)
        assertEquals(2, normalized.size)
        assertEquals(listOf("same", "other"), normalized.map { it.id })
    }

    @Test
    fun upsertAndRemoveKeepOrder() {
        val base = listOf(
            TrustedWifiProfile(id = "a", name = "A", ssid = "NetA"),
            TrustedWifiProfile(id = "b", name = "B", ssid = "NetB"),
        )
        val inserted = upsertTrustedProfile(
            base,
            TrustedWifiProfile(id = "c", name = "C", ssid = "NetC"),
        )
        assertEquals(listOf("a", "b", "c"), inserted.map { it.id })

        val replaced = upsertTrustedProfile(
            inserted,
            TrustedWifiProfile(id = "b", name = "B2", ssid = "NetB"),
        )
        assertEquals("B2", replaced.first { it.id == "b" }.name)
        assertEquals(listOf("a", "b", "c"), replaced.map { it.id })

        assertEquals(listOf("a", "c"), removeTrustedProfile(replaced, "b").map { it.id })
        // A rule that cannot match is not added at all.
        assertEquals(base, upsertTrustedProfile(base, TrustedWifiProfile(id = "x", name = "x", ssid = "")))
    }
}
