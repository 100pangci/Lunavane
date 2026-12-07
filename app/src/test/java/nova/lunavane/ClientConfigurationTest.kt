package nova.lunavane

import nova.lunavane.ui.AppearanceSettings
import nova.lunavane.ui.ThemeMode
import nova.lunavane.vpn.ApplicationRoutingConfig
import nova.lunavane.vpn.ApplicationRoutingMode
import nova.lunavane.vpn.CustomDnsTransport
import nova.lunavane.vpn.CustomRoute
import nova.lunavane.vpn.DefaultRouteSelection
import nova.lunavane.vpn.DnsPolicy
import nova.lunavane.vpn.DnsPolicyMode
import nova.lunavane.vpn.ManagedRouteDecision
import nova.lunavane.vpn.NetworkTrafficPolicy
import nova.lunavane.vpn.RouteExclusionConfig
import nova.lunavane.vpn.TrafficRoutingConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClientConfigurationTest {
    private val networkA = "0123456789abcdef"
    private val networkB = "fedcba9876543210"

    @Test
    fun versionedJsonRoundTripsSupportedSettingsWithoutIdentityOrBootState() {
        val document = ClientConfigurationDocument(
            networks = NetworkProfileState(
                profiles = listOf(
                    SavedNetwork(networkA, "Home", 1_000L, 2_000L),
                    SavedNetwork(networkB, "Lab", 3_000L, 4_000L),
                ),
                selectedNetworkId = networkA,
                enabledNetworkIds = setOf(networkA, networkB),
                routeRules = mapOf("dns" to networkB),
            ),
            trafficRouting = TrafficRoutingConfig(
                application = ApplicationRoutingConfig(
                    mode = ApplicationRoutingMode.ALLOWLIST,
                    packages = setOf("com.example.allowed"),
                ),
                networkPolicies = mapOf(
                    networkA to NetworkTrafficPolicy(
                        acceptManagedRoutes = false,
                        managedRouteDecisions = mapOf("192.0.2.0/24" to ManagedRouteDecision.USE),
                    ),
                ),
                defaultRoutes = DefaultRouteSelection(
                    ipv4NetworkId = networkA,
                    ipv4DecisionMade = true,
                    ipv6DecisionMade = true,
                ),
                customRoutes = listOf(
                    CustomRoute("route-1", "198.51.100.0/24", networkA, "192.0.2.1", note = "via lab"),
                ),
                exclusions = RouteExclusionConfig(setOf("203.0.113.0/24"), excludePhysicalLan = true),
                dns = DnsPolicy(
                    mode = DnsPolicyMode.CUSTOM,
                    networkId = networkA,
                    customServers = listOf("192.0.2.53"),
                    customDomain = "example.test",
                    customTransport = CustomDnsTransport.SYSTEM_NETWORK,
                ),
                mtuUpperBound = 1380,
            ),
            appearance = AppearanceSettings(ThemeMode.DARK, dynamicColor = false),
            moonSeeds = listOf(MoonSeed("0011223344556677", "0123456789")),
            importedMoonIds = setOf("8899aabbccddeeff"),
            importedMoonSources = mapOf("8899aabbccddeeff" to "moon.moon"),
        )

        val raw = ClientConfigurationCodec.encode(document)
        val decoded = ClientConfigurationCodec.decode(raw)

        assertEquals(document, decoded)
        assertFalse(raw.contains("identity", ignoreCase = true))
        assertFalse(raw.contains("autoConnectOnBoot", ignoreCase = true))
    }

    @Test
    fun rejectsUnsupportedVersionAndUnknownRouteTargets() {
        val valid = ClientConfigurationCodec.encode(document())
        assertNull(ClientConfigurationCodec.decode(valid.replace("\"version\":1", "\"version\":99")))
        val unknownTarget = ClientConfigurationCodec.encode(
            document(rules = mapOf("dns" to networkB)),
        )
        assertNull(ClientConfigurationCodec.decode(unknownTarget))
    }

    @Test
    fun mergeKeepsLocalConflictsAndUnionsEnabledProfilesByDefault() {
        val current = document(
            profiles = listOf(SavedNetwork(networkA, "Local name", 1L)),
            selected = networkA,
            enabled = setOf(networkA),
            rules = mapOf("dns" to networkA),
            traffic = TrafficRoutingConfig(application = ApplicationRoutingConfig(ApplicationRoutingMode.DENYLIST)),
        )
        val incoming = document(
            profiles = listOf(SavedNetwork(networkA, "Imported name", 2L), SavedNetwork(networkB, "New", 3L)),
            selected = networkB,
            enabled = setOf(networkB),
            rules = mapOf("dns" to networkB, "address:ipv4:192.0.2.1" to networkB),
            traffic = TrafficRoutingConfig(application = ApplicationRoutingConfig(ApplicationRoutingMode.ALLOWLIST)),
        )

        val merged = applyConfigurationImport(
            current = current,
            imported = incoming,
            mode = ConfigurationApplyMode.MERGE,
            preferImportedConflicts = false,
            importTrafficRouting = false,
            importAppearance = false,
        )

        assertEquals(listOf("Local name", "New"), merged.networks.profiles.map(SavedNetwork::name))
        assertEquals(networkA, merged.networks.routeRules["dns"])
        assertEquals(networkB, merged.networks.routeRules["address:ipv4:192.0.2.1"])
        assertEquals(setOf(networkA, networkB), merged.networks.enabledNetworkIds)
        assertEquals(networkA, merged.networks.selectedNetworkId)
        assertEquals(current.trafficRouting, merged.trafficRouting)
    }

    @Test
    fun mergeCanPreferImportedConflictsAndTrafficPolicy() {
        val current = document(
            profiles = listOf(SavedNetwork(networkA, "Local", 1L)),
            selected = networkA,
            enabled = setOf(networkA),
            rules = mapOf("dns" to networkA),
        )
        val incoming = document(
            profiles = listOf(SavedNetwork(networkA, "Imported", 2L)),
            selected = networkA,
            enabled = setOf(networkA),
            rules = mapOf("dns" to ""),
            traffic = TrafficRoutingConfig(application = ApplicationRoutingConfig(ApplicationRoutingMode.ALLOWLIST)),
        )

        val merged = applyConfigurationImport(
            current = current,
            imported = incoming,
            mode = ConfigurationApplyMode.MERGE,
            preferImportedConflicts = true,
            importTrafficRouting = true,
            importAppearance = true,
        )

        assertEquals("Imported", merged.networks.profiles.single().name)
        assertEquals("", merged.networks.routeRules["dns"])
        assertEquals(incoming.trafficRouting, merged.trafficRouting)
        assertEquals(incoming.appearance, merged.appearance)
    }

    @Test
    fun overwriteUsesImportedNetworkStateButCanKeepLocalTrafficPolicy() {
        val current = document(traffic = TrafficRoutingConfig(application = ApplicationRoutingConfig(ApplicationRoutingMode.DENYLIST)))
        val incoming = document(
            profiles = listOf(SavedNetwork(networkB, "Imported", 2L)),
            selected = networkB,
            enabled = setOf(networkB),
            traffic = TrafficRoutingConfig(application = ApplicationRoutingConfig(ApplicationRoutingMode.ALLOWLIST)),
        )

        val replaced = applyConfigurationImport(
            current = current,
            imported = incoming,
            mode = ConfigurationApplyMode.OVERWRITE,
            preferImportedConflicts = false,
            importTrafficRouting = false,
            importAppearance = false,
        )

        assertEquals(incoming.networks, replaced.networks)
        assertEquals(current.trafficRouting, replaced.trafficRouting)
    }

    @Test
    fun previewReportsConflictingNetworkAndRouteValues() {
        val current = document(
            profiles = listOf(SavedNetwork(networkA, "Local", 1L)),
            selected = networkA,
            rules = mapOf("dns" to networkA),
        )
        val incoming = document(
            profiles = listOf(SavedNetwork(networkA, "Imported", 2L)),
            selected = networkA,
            rules = mapOf("dns" to networkB),
        )

        val preview = previewConfigurationImport(current.networks, current.trafficRouting, incoming)

        assertEquals(setOf(networkA), preview.conflictingNetworkIds)
        assertEquals(setOf("dns"), preview.conflictingRouteRuleKeys)
        assertNotNull(preview)
    }

    private fun document(
        profiles: List<SavedNetwork> = listOf(SavedNetwork(networkA, "Network", 1L)),
        selected: String = networkA,
        enabled: Set<String> = emptySet(),
        rules: Map<String, String> = emptyMap(),
        traffic: TrafficRoutingConfig = TrafficRoutingConfig(),
    ) = ClientConfigurationDocument(
        networks = NetworkProfileState(profiles, selected, enabled, rules),
        trafficRouting = traffic,
        appearance = AppearanceSettings(ThemeMode.SYSTEM, true),
        moonSeeds = emptyList(),
        importedMoonIds = emptySet(),
        importedMoonSources = emptyMap(),
    )
}
