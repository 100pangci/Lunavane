package nova.lunavane.automation

import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationForegroundServiceTypeTest {
    private fun choose(
        sdkInt: Int,
        trustedWifiEnabled: Boolean = true,
        fineLocationGranted: Boolean = true,
        backgroundLocationGranted: Boolean = false,
        processForeground: Boolean = false,
        locationTypeActive: Boolean = false,
    ) = AutomationForegroundServiceType.choose(
        sdkInt = sdkInt,
        trustedWifiEnabled = trustedWifiEnabled,
        fineLocationGranted = fineLocationGranted,
        backgroundLocationGranted = backgroundLocationGranted,
        processForeground = processForeground,
        locationTypeActive = locationTypeActive,
    )

    @Test
    fun preAndroidTenDoesNotPassAType() {
        assertEquals(0, choose(26))
        assertEquals(0, choose(28, trustedWifiEnabled = false))
    }

    @Test
    fun androidTenThroughThirteenAddsLocationWheneverTheFeatureIsOn() {
        assertTrue(
            AutomationForegroundServiceType.includesLocation(
                choose(29, backgroundLocationGranted = false, processForeground = false),
            ),
        )
        assertTrue(
            AutomationForegroundServiceType.includesLocation(
                choose(33, backgroundLocationGranted = false, processForeground = false),
            ),
        )
    }

    @Test
    fun androidFourteenOnlyAddsLocationWhenThePlatformWillAcceptIt() {
        val base = AutomationForegroundServiceType.base(34)
        assertEquals(base, choose(34))
        // Started from the background without "all the time" location: the platform
        // would refuse a location service, so only the base type is requested.
        assertEquals(base, choose(34, backgroundLocationGranted = false, processForeground = false))
        assertTrue(
            AutomationForegroundServiceType.includesLocation(
                choose(34, backgroundLocationGranted = true),
            ),
        )
        assertTrue(
            AutomationForegroundServiceType.includesLocation(
                choose(34, processForeground = true),
            ),
        )
    }

    @Test
    fun locationIsNeverRequestedWithoutTheFeatureOrPermission() {
        val base = AutomationForegroundServiceType.base(34)
        assertEquals(base, choose(34, trustedWifiEnabled = false, backgroundLocationGranted = true))
        assertEquals(base, choose(34, fineLocationGranted = false, backgroundLocationGranted = true))
        assertFalse(
            AutomationForegroundServiceType.includesLocation(
                choose(29, trustedWifiEnabled = false),
            ),
        )
        assertFalse(
            AutomationForegroundServiceType.includesLocation(
                choose(29, fineLocationGranted = false),
            ),
        )
    }

    @Test
    fun anActiveLocationTypeSurvivesLeavingTheForeground() {
        // Promoted while visible without "all the time": the platform keeps the
        // while-in-use access for the service's lifetime, so leaving the foreground
        // must not downgrade the type.
        assertTrue(
            AutomationForegroundServiceType.includesLocation(
                choose(
                    34,
                    backgroundLocationGranted = false,
                    processForeground = false,
                    locationTypeActive = true,
                ),
            ),
        )
        assertTrue(
            AutomationForegroundServiceType.includesLocation(
                choose(33, locationTypeActive = true),
            ),
        )
        // Turning the feature off still drops it.
        assertFalse(
            AutomationForegroundServiceType.includesLocation(
                choose(34, trustedWifiEnabled = false, locationTypeActive = true),
            ),
        )
        // Losing fine location drops it too.
        assertFalse(
            AutomationForegroundServiceType.includesLocation(
                choose(33, fineLocationGranted = false, locationTypeActive = true),
            ),
        )
    }

    @Test
    fun baseTypeKeepsSpecialUseOnlyOnAndroidFourteen() {
        assertEquals(0, AutomationForegroundServiceType.base(33))
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            AutomationForegroundServiceType.base(34),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            AutomationForegroundServiceType.base(36),
        )
    }
}
