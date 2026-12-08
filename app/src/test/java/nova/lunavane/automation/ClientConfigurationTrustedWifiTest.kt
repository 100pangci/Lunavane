package nova.lunavane.automation

import nova.lunavane.ClientConfigurationCodec
import nova.lunavane.ClientConfigurationDocument
import nova.lunavane.ConfigurationApplyMode
import nova.lunavane.NetworkProfileState
import nova.lunavane.SavedNetwork
import nova.lunavane.TrustedWifiConfiguration
import nova.lunavane.applyConfigurationImport
import nova.lunavane.previewConfigurationImport
import nova.lunavane.ui.AppearanceSettings
import nova.lunavane.ui.ThemeMode
import nova.lunavane.vpn.TrafficRoutingConfig
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClientConfigurationTrustedWifiTest {
    private val networkA = "0123456789abcdef"

    private val homeRule = TrustedWifiProfile(
        id = "home-rule",
        name = "Home",
        ssid = "Home",
        bssids = setOf("aa:bb:cc:dd:ee:ff"),
        matchMode = TrustedWifiMatchMode.SSID_AND_BSSID,
    )

    private val officeRule = TrustedWifiProfile(
        id = "office-rule",
        name = "Office",
        ssid = "Office",
        matchMode = TrustedWifiMatchMode.SSID,
    )

    private fun document(
        trusted: TrustedWifiConfiguration = TrustedWifiConfiguration(),
        enabled: Set<String> = emptySet(),
    ) = ClientConfigurationDocument(
        networks = NetworkProfileState(
            profiles = listOf(SavedNetwork(networkA, "Network", 1L)),
            selectedNetworkId = networkA,
            enabledNetworkIds = enabled,
        ),
        trafficRouting = TrafficRoutingConfig(),
        appearance = AppearanceSettings(ThemeMode.SYSTEM, true),
        moonSeeds = emptyList(),
        importedMoonIds = emptySet(),
        importedMoonSources = emptyMap(),
        trustedWifi = trusted,
    )

    @Test
    fun versionTwoRoundTripsTrustedWifiRules() {
        val encoded = ClientConfigurationCodec.encode(
            document(TrustedWifiConfiguration(true, listOf(homeRule, officeRule))),
        )
        val decoded = ClientConfigurationCodec.decode(encoded)
        assertNotNull(decoded)
        assertEquals(2, decoded?.trustedWifi?.profiles?.size)
        val home = decoded?.trustedWifi?.profiles?.first { it.id == "home-rule" }
        assertEquals("Home", home?.ssid)
        assertEquals(TrustedWifiMatchMode.SSID_AND_BSSID, home?.matchMode)
        assertEquals(setOf("aa:bb:cc:dd:ee:ff"), home?.bssids)
    }

    @Test
    fun versionOneDocumentsRemainImportable() {
        // Take a real v2 document, drop the trustedWiFi block and downgrade the
        // version: that is exactly what a Phase 3 export looks like.
        val legacy = JSONObject(ClientConfigurationCodec.encode(document())).apply {
            put("version", 1)
            remove("trustedWifi")
        }.toString()
        val decoded = ClientConfigurationCodec.decode(legacy)
        assertNotNull(decoded)
        assertEquals(1, decoded?.networks?.profiles?.size)
        assertTrue(decoded?.trustedWifi?.profiles?.isEmpty() == true)
        assertFalse(decoded?.trustedWifi?.trustedWifiEnabled == true)
    }

    @Test
    fun unknownFutureVersionsAreRejected() {
        val encoded = JSONObject(ClientConfigurationCodec.encode(document())).apply {
            put("version", 99)
        }.toString()
        assertNull(ClientConfigurationCodec.decode(encoded))
    }

    @Test
    fun invalidTrustedWifiRulesRejectTheWholeDocument() {
        val encoded = JSONObject(ClientConfigurationCodec.encode(document())).apply {
            put("trustedWifi", JSONObject().apply {
                put("enabled", true)
                put("profiles", org.json.JSONArray().apply {
                    put(JSONObject().apply {
                        put("id", "valid")
                        put("name", "Valid")
                        put("ssid", "Home")
                        put("matchMode", "SSID")
                    })
                    put(JSONObject().apply {
                        put("id", "invalid")
                        put("name", "Invalid")
                        put("ssid", "<unknown ssid>")
                        put("matchMode", "SSID")
                    })
                })
            })
        }.toString()
        // A malformed rule rejects the document instead of silently storing a rule
        // the user cannot reason about.
        assertNull(ClientConfigurationCodec.decode(encoded))
    }

    @Test
    fun duplicateTrustedRuleIdsRejectTheWholeDocument() {
        val encoded = JSONObject(ClientConfigurationCodec.encode(document())).apply {
            put("trustedWifi", JSONObject().apply {
                put("enabled", true)
                put("profiles", org.json.JSONArray().apply {
                    repeat(2) {
                        put(JSONObject().apply {
                            put("id", "same")
                            put("name", "Same")
                            put("ssid", "Home")
                            put("matchMode", "SSID")
                        })
                    }
                })
            })
        }.toString()
        assertNull(ClientConfigurationCodec.decode(encoded))
    }

    @Test
    fun aMaskedBssidCannotEnterThroughAnImport() {
        val encoded = JSONObject(ClientConfigurationCodec.encode(document())).apply {
            put("trustedWifi", JSONObject().apply {
                put("enabled", false)
                put("profiles", org.json.JSONArray().apply {
                    put(JSONObject().apply {
                        put("id", "masked")
                        put("name", "Masked")
                        put("ssid", "Home")
                        put("matchMode", "SSID_AND_BSSID")
                        put("bssids", org.json.JSONArray().apply { put("00:00:00:00:00:00") })
                    })
                })
            })
        }.toString()
        val decoded = ClientConfigurationCodec.decode(encoded)
        // With no usable BSSID the exact rule degrades to SSID matching rather than
        // claiming an identity the platform masks.
        val profile = decoded?.trustedWifi?.profiles?.single()
        assertNotNull(profile)
        assertEquals(TrustedWifiMatchMode.SSID, profile?.matchMode)
        assertTrue(profile?.bssids?.isEmpty() == true)
    }

    @Test
    fun importingNeverEnablesAutomationAndKeepsTheLocalFlag() {
        val current = document(TrustedWifiConfiguration(false, listOf(officeRule)))
        val imported = document(TrustedWifiConfiguration(true, listOf(homeRule)))
        val merged = applyConfigurationImport(
            current = current,
            imported = imported,
            mode = ConfigurationApplyMode.MERGE,
            preferImportedConflicts = false,
            importTrafficRouting = false,
            importAppearance = false,
            importTrustedWifi = true,
        )
        assertFalse(merged.trustedWifi.trustedWifiEnabled)
        assertEquals(setOf("home-rule", "office-rule"), merged.trustedWifi.profiles.map { it.id }.toSet())
    }

    @Test
    fun localTrustedWifiIsKeptWhenTheImportDoesNotIncludeIt() {
        val current = document(TrustedWifiConfiguration(true, listOf(officeRule)))
        val imported = document(TrustedWifiConfiguration(false, listOf(homeRule)))
        val merged = applyConfigurationImport(
            current = current,
            imported = imported,
            mode = ConfigurationApplyMode.OVERWRITE,
            preferImportedConflicts = false,
            importTrafficRouting = false,
            importAppearance = false,
            importTrustedWifi = false,
        )
        assertEquals(listOf(officeRule), merged.trustedWifi.profiles)
        assertTrue(merged.trustedWifi.trustedWifiEnabled)
    }

    @Test
    fun previewReportsConflictingTrustedRulesByStableIdentity() {
        val current = document(TrustedWifiConfiguration(true, listOf(homeRule)))
        val imported = document(TrustedWifiConfiguration(true, listOf(homeRule, officeRule)))
        val preview = previewConfigurationImport(
            currentNetworks = current.networks,
            currentTraffic = current.trafficRouting,
            imported = imported,
            currentTrustedWifiIds = setOf("home-rule"),
        )
        assertEquals(setOf("home-rule"), preview.conflictingTrustedWifiIds)
        val unrelated = previewConfigurationImport(
            currentNetworks = current.networks,
            currentTraffic = current.trafficRouting,
            imported = document(TrustedWifiConfiguration(true, listOf(officeRule))),
            currentTrustedWifiIds = setOf("home-rule"),
        )
        assertTrue(unrelated.conflictingTrustedWifiIds.isEmpty())
    }

    @Test
    fun theExportNeverCarriesRuntimeStateOrSecrets() {
        val encoded = ClientConfigurationCodec.encode(
            document(TrustedWifiConfiguration(true, listOf(homeRule))),
        )
        // Only the rule's own fields: no pause, suspension, override or password.
        assertTrue(encoded.contains("home-rule"))
        assertFalse(encoded.contains("automationPause", ignoreCase = true))
        assertFalse(encoded.contains("suspension", ignoreCase = true))
        assertFalse(encoded.contains("manualOverride", ignoreCase = true))
        assertFalse(encoded.contains("password", ignoreCase = true))
        assertFalse(encoded.contains("privateKey", ignoreCase = true))
    }
}
