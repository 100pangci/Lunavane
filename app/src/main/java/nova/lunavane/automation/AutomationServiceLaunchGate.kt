package nova.lunavane.automation

/**
 * Serializes a service instance's initial foreground promotion with its start
 * commands. Android's startForegroundService contract must be satisfied before
 * any command or state observer can stop the service. Used on the main looper.
 */
internal class AutomationServiceLaunchGate {
    var foregroundStarted: Boolean = false
        private set

    fun runAfterPromotion(promote: () -> Boolean, action: () -> Unit): Boolean {
        if (!foregroundStarted) {
            if (!promote()) return false
            foregroundStarted = true
        }
        action()
        return true
    }
}
