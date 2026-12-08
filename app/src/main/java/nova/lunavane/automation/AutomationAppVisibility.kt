package nova.lunavane.automation

import java.util.concurrent.CopyOnWriteArraySet

/**
 * Process-level visibility flag, maintained by [nova.lunavane.MainActivity].
 *
 * Android 14 only lets an app create a `location` foreground service from the
 * background when it holds "all the time" location. While a visible activity
 * exists the request is allowed, so the automation service consults this flag
 * before adding the `location` type. Once the service was promoted while the app
 * was visible, the platform keeps its while-in-use access until the service is
 * stopped, which is what covers a later screen-off or background transition.
 *
 * The active automation service subscribes so a visibility change re-evaluates its
 * type without waiting for the next policy event.
 */
internal object AutomationAppVisibility {
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    @Volatile
    private var visible = false

    val isVisible: Boolean get() = visible

    fun update(appVisible: Boolean) {
        if (visible == appVisible) return
        visible = appVisible
        listeners.forEach { it() }
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }
}
