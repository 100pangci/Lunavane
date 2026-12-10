package nova.lunavane.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsNavigationTest {
    @Test
    fun primarySettingsReturnToOverview() {
        listOf(SettingsPage.APPEARANCE, SettingsPage.BOOT, SettingsPage.AUTOMATION,
            SettingsPage.TRAFFIC_ROUTING, SettingsPage.CONFIGURATION, SettingsPage.ABOUT).forEach {
            assertEquals(SettingsPage.ROOT, it.parent())
        }
    }

    @Test
    fun nestedSettingsReturnToTheirOwnCategory() {
        assertEquals(SettingsPage.AUTOMATION, SettingsPage.TRUSTED_WIFI.parent())
        assertEquals(SettingsPage.TRAFFIC_ROUTING, SettingsPage.ROUTE_RULES.parent())
        assertEquals(SettingsPage.ABOUT, SettingsPage.LICENSES.parent())
    }
}
