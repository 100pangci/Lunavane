package nova.lunavane.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomePresentationTest {
    @Test
    fun `empty setup has exactly one entry point and no session details`() {
        assertEquals(HomePresentation.ADD_NETWORK, homePresentation(false, 0, false, false))
        assertFalse(homeShowsRuntimeDetails(false))
    }

    @Test
    fun `saved but disabled networks lead to management`() {
        assertEquals(HomePresentation.ENABLE_NETWORKS, homePresentation(true, 0, false, false))
    }

    @Test
    fun `configured or pending session retains connection control`() {
        assertEquals(HomePresentation.SESSION, homePresentation(true, 1, false, false))
        assertEquals(HomePresentation.SESSION, homePresentation(false, 0, false, true))
        assertFalse(homeShowsRuntimeDetails(false))
    }

    @Test
    fun `active tunnel retains details even during profile removal`() {
        assertEquals(HomePresentation.SESSION, homePresentation(false, 0, true, true))
        assertTrue(homeShowsRuntimeDetails(true))
    }
}
