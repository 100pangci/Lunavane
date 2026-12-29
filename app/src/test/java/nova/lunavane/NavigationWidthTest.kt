package nova.lunavane

import androidx.compose.ui.unit.dp
import nova.lunavane.ui.useNavigationRail
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationWidthTest {
    @Test fun railMustLeaveRoomForContent() {
        assertFalse(useNavigationRail(600.dp))
        assertFalse(useNavigationRail(679.dp))
        assertTrue(useNavigationRail(680.dp))
        assertTrue(useNavigationRail(840.dp))
    }
}
