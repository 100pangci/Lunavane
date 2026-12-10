package nova.lunavane.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationServiceLaunchGateTest {
    @Test
    fun idleStateCannotStopServiceBeforeInitialPromotion() {
        val gate = AutomationServiceLaunchGate()
        val calls = mutableListOf<String>()
        val started = gate.runAfterPromotion(
            promote = {
                assertFalse(gate.foregroundStarted)
                calls += "promote"
                true
            },
            action = {
                assertTrue(gate.foregroundStarted)
                // An immediate idle state (disable/pause raced service start).
                calls += "observe"
                calls += "stop"
            },
        )
        assertTrue(started)
        assertEquals(listOf("promote", "observe", "stop"), calls)
    }

    @Test
    fun notificationStopCommandAlsoRequiresPromotionOnFreshInstance() {
        val gate = AutomationServiceLaunchGate()
        val calls = mutableListOf<String>()
        assertTrue(gate.runAfterPromotion(
            promote = { calls += "promote"; true },
            action = { calls += "pause"; calls += "stop" },
        ))
        assertEquals(listOf("promote", "pause", "stop"), calls)
    }

    @Test
    fun refusedPromotionDoesNotRunCommandsOrDeclareForegroundReadiness() {
        val gate = AutomationServiceLaunchGate()
        var commandRan = false
        assertFalse(gate.runAfterPromotion(
            promote = { false },
            action = { commandRan = true },
        ))
        assertFalse(gate.foregroundStarted)
        assertFalse(commandRan)
    }

    @Test
    fun subsequentCommandsOnSameInstanceDoNotPromoteAgain() {
        val gate = AutomationServiceLaunchGate()
        var promotions = 0
        var commands = 0
        repeat(3) {
            assertTrue(gate.runAfterPromotion(
                promote = { promotions++; true },
                action = { commands++ },
            ))
        }
        assertEquals(1, promotions)
        assertEquals(3, commands)
    }
}
