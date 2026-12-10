package nova.lunavane.automation

import android.content.Context
import android.content.Intent
import android.net.Network
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import nova.lunavane.BootStartupStore
import nova.lunavane.DiagnosticLog
import nova.lunavane.NetworkProfileStore
import nova.lunavane.TunnelState
import nova.lunavane.withOperationFailure
import nova.lunavane.vpn.ZeroTierVpnService

/**
 * The one serialized entry point for connection automation.
 *
 * Every automation input — network callbacks, VPN runtime changes, settings edits,
 * manual commands and stability timers — is posted to the main looper and applied
 * to a single [ConnectionAutomationPolicy]. The controller executes the resulting
 * decision through the existing VPN service intents. Nothing else starts or stops
 * the session on automation's behalf, so the activity, receivers, the Quick
 * Settings tile and the notification cannot drift apart.
 *
 * The controller is a process singleton owned by [ConnectionAutomationRuntime].
 * The monitor is registered only while [AutomationState.requiresMonitor] is true;
 * a trusted-Wi-Fi suspension keeps the monitor but has no Core, TUN or UDP socket
 * behind it.
 */
internal class ConnectionAutomationController(
    context: Context,
    private val policy: ConnectionAutomationPolicy = ConnectionAutomationPolicy(),
) {
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val mutableState = MutableStateFlow(policy.snapshot())
    val state = mutableState.asStateFlow()

    /** Why a start/stop could not be delivered, e.g. a refused background start. */
    private val mutableBlocked = MutableStateFlow<String?>(null)
    val blocked = mutableBlocked.asStateFlow()

    /** True while the single automation network monitor is registered. */
    private val mutableMonitorActive = MutableStateFlow(false)
    val monitorActive = mutableMonitorActive.asStateFlow()

    /**
     * Why the background listener could not be kept alive. Kept separate from
     * [blocked] (a command the platform refused) so the UI can explain each case.
     */
    private val mutableListenerBlocked = MutableStateFlow<String?>(null)
    val listenerBlocked = mutableListenerBlocked.asStateFlow()

    private val started = AtomicBoolean(false)
    private var monitor: PhysicalNetworkMonitor? = null
    private var lastScheduledToken: Long? = null
    private var pendingTransitionTimeout: Runnable? = null
    private var pendingTransitionRequestId = 0L
    /** Transition whose confirmation the scheduled timeout is waiting for. */
    private var pendingTransitionTimeoutKind: VpnTransition? = null
    private var pendingStabilityRunnable: Runnable? = null
    private var pendingRetryRunnable: Runnable? = null
    private var scheduledRetryAtMillis = 0L
    private var pendingManualConnectId = 0L
    private var pendingManualDisconnectId = 0L
    /** Last caller-visible connect id not yet confirmed as a running session. */
    private var inFlightManualConnectId = 0L
    private var vpnAuthorized = false
    private var hasEnabledNetworks = true

    val currentState: AutomationState get() = policy.snapshot()

    /** Loads persisted inputs and applies the first decision. Safe to call repeatedly. */
    fun ensureStarted() {
        if (!started.compareAndSet(false, true)) {
            reloadPreferences()
            return
        }
        val snapshot = ConnectionAutomationStore.read(appContext)
        val transient = ConnectionAutomationRuntimeStore.read(appContext)
        vpnAuthorized = prepareVpnAllowed()
        hasEnabledNetworks = NetworkProfileStore.read(appContext).enabledNetworkIds.isNotEmpty()
        dispatch(AutomationEvent.SettingsChanged(snapshot.settings))
        dispatch(AutomationEvent.TrustedProfilesChanged(snapshot.trustedProfiles))
        dispatch(
            AutomationEvent.RestoreTransient(
                pause = transient.pause,
                suspension = transient.suspension,
                manualOverride = transient.manualOverride,
            ),
        )
        dispatch(AutomationEvent.VpnAuthorizationChanged(vpnAuthorized))
        dispatch(AutomationEvent.EnabledNetworksChanged(hasEnabledNetworks))
        DiagnosticLog.append("Connection automation started")
    }

    /** Releases every listener and timer; used only when the whole feature is off. */
    fun shutdown() {
        if (!started.compareAndSet(true, false)) return
        cancelStabilityTimer()
        cancelTransitionTimeout()
        cancelRetryTimer()
        monitor?.stop()
        monitor = null
        mutableMonitorActive.value = false
        lastScheduledToken = null
        DiagnosticLog.append("Connection automation stopped")
    }

    fun reloadPreferences() {
        val snapshot = ConnectionAutomationStore.read(appContext)
        hasEnabledNetworks = NetworkProfileStore.read(appContext).enabledNetworkIds.isNotEmpty()
        dispatch(AutomationEvent.SettingsChanged(snapshot.settings))
        dispatch(AutomationEvent.TrustedProfilesChanged(snapshot.trustedProfiles))
        dispatch(AutomationEvent.EnabledNetworksChanged(hasEnabledNetworks))
    }

    fun onVpnAuthorizationChanged(authorized: Boolean) {
        vpnAuthorized = authorized
        dispatch(AutomationEvent.VpnAuthorizationChanged(authorized))
    }

    fun onVpnRuntimeChanged(running: Boolean) {
        dispatch(AutomationEvent.VpnRuntimeChanged(running))
    }

    /**
     * The VPN service bound its socket to a different physical underlay (or lost
     * its binding). Re-reads the snapshot so the policy sees the change; the
     * registry itself is updated by [ConnectionAutomationRuntime.notifyUnderlayBinding].
     */
    fun onUnderlayBindingChanged() {
        if (!started.get()) return
        handler.post {
            if (started.get()) monitor?.refresh()
        }
    }

    /** Re-reads the active network identity after a permission or location change. */
    fun refreshNetworkIdentity() {
        ensureStarted()
        if (monitor == null) {
            syncMonitor()
        } else {
            // Ask Android for a fresh callback delivery instead of re-reading the
            // NetworkCapabilities cached before the permission/location change; those
            // may carry the redacted WifiInfo snapshot forever.
            monitor?.refreshIdentity()
        }
    }

    /**
     * A manual connect. [requestId] is echoed by the VPN service so the caller can
     * follow its pending action; automation-initiated starts use their own ids.
     */
    fun manualConnect(requestId: Long = 0L) {
        ensureStarted()
        pendingManualConnectId = requestId
        inFlightManualConnectId = requestId
        pendingManualDisconnectId = 0L
        BootStartupStore.clearManualDisconnect(appContext)
        // The caller is expected to have completed the system VPN consent flow; a
        // fresh check keeps the policy from waiting on stale authorization.
        vpnAuthorized = prepareVpnAllowed()
        dispatch(AutomationEvent.VpnAuthorizationChanged(vpnAuthorized))
        dispatch(AutomationEvent.ManualConnect)
    }

    /**
     * Cancels a manual connection that has not produced a running session yet. This
     * is not a manual stop: no pause is recorded. If the service already received the
     * start, the controller emits a stop so the session cannot appear afterwards.
     */
    fun cancelManualConnect() {
        ensureStarted()
        pendingManualConnectId = 0L
        endInFlightConnectIfNotRunning()
        dispatch(AutomationEvent.CancelConnect)
    }

    fun manualDisconnect(requestId: Long = 0L) {
        ensureStarted()
        pendingManualDisconnectId = requestId
        pendingManualConnectId = 0L
        // A manual stop outranks a connect that has not produced a running session
        // yet (the UI may be waiting for a physical network). Tell that caller its
        // request ended; if the session is up, the real stop reports it instead.
        endInFlightConnectIfNotRunning()
        // Kept in sync with the queue so a boot receiver that races the service still
        // sees the manual stop for this boot.
        BootStartupStore.recordManualDisconnect(appContext, BootStartupStore.currentBootId(appContext))
        dispatch(AutomationEvent.ManualDisconnect)
    }

    fun pauseAutomation() {
        ensureStarted()
        dispatch(AutomationEvent.PauseAutomation(AutomationPause.EXPLICIT))
    }

    fun resumeAutomation() {
        ensureStarted()
        dispatch(AutomationEvent.ResumeAutomation)
    }

    /** Handles the decision made by [nova.lunavane.BootCompletedReceiver]. */
    fun onBoot(autoConnectRequested: Boolean) {
        ensureStarted()
        ConnectionAutomationRuntimeStore.clearUntilNextBootPause(appContext)
        dispatch(AutomationEvent.BootCompleted)
        if (autoConnectRequested) {
            dispatch(AutomationEvent.BootConnectRequested)
        }
    }

    // ---------------------------------------------------------------------
    // Event plumbing
    // ---------------------------------------------------------------------

    private fun dispatch(event: AutomationEvent) {
        handler.post { applyEvent(event) }
    }

    private fun applyEvent(event: AutomationEvent) {
        if (!started.get()) return
        if (event is AutomationEvent.VpnRuntimeChanged) {
            // Only a runtime report that can confirm the pending transition ends its
            // timeout. A late "running" report must not cancel the STOPPING timeout:
            // the policy deliberately keeps STOPPING until the stop itself completes.
            val confirmsPending = when (pendingTransitionTimeoutKind) {
                VpnTransition.STARTING, null -> true
                VpnTransition.STOPPING -> !event.running
                VpnTransition.IDLE -> true
            }
            if (confirmsPending) cancelTransitionTimeout()
            if (event.running && policy.snapshot().transition != VpnTransition.STOPPING) {
                inFlightManualConnectId = 0L
            }
        }
        val outcome = policy.apply(event, nowMillis = System.currentTimeMillis())
        val state = outcome.state
        mutableState.value = state
        syncMonitor()
        scheduleStability(state)
        scheduleRetry(state)
        persistRuntimeState(state)
        execute(outcome.decision, state)
        ConnectionAutomationService.notifyStateChanged(appContext)
        if (event is AutomationEvent.VpnRuntimeChanged ||
            event is AutomationEvent.StabilityElapsed ||
            event is AutomationEvent.VpnAuthorizationChanged ||
            event is AutomationEvent.NetworkChanged
        ) {
            DiagnosticLog.append(
                "Automation: ${triggerName(event)} -> ${outcome.decision} " +
                    "(${state.phase}, ${state.reason})",
            )
        }
    }

    private fun triggerName(event: AutomationEvent): String = when (event) {
        is AutomationEvent.NetworkChanged -> "network change"
        is AutomationEvent.VpnRuntimeChanged -> "VPN runtime"
        is AutomationEvent.VpnAuthorizationChanged -> "VPN authorization"
        is AutomationEvent.StabilityElapsed -> "stability window"
        else -> "event"
    }

    private fun execute(decision: AutomationDecision, state: AutomationState) {
        when (decision) {
            AutomationDecision.CONNECT -> startSession(state)
            AutomationDecision.RESTART -> restartSession(state)
            AutomationDecision.DISCONNECT -> stopSession(state)
            else -> Unit
        }
    }

    private fun startSession(state: AutomationState) {
        val requestId = pendingManualConnectId
        if (!prepareVpnAllowed()) {
            pendingManualConnectId = 0L
            vpnAuthorized = false
            dispatch(AutomationEvent.VpnAuthorizationChanged(false))
            DiagnosticLog.append("Automation connect skipped: Android VPN authorization is missing")
            reportCommandFailure(
                VpnTransition.STARTING,
                requestId,
                "Android VPN authorization is missing",
            )
            return
        }
        pendingManualConnectId = 0L
        val intent = Intent(appContext, ZeroTierVpnService::class.java)
            .setAction(ZeroTierVpnService.ACTION_CONNECT)
            .putExtra(ZeroTierVpnService.EXTRA_CONNECT_REQUEST_ID, requestId)
            .putExtra(ZeroTierVpnService.EXTRA_AUTOMATION_CONNECT, requestId == 0L)
        deliver(intent, VpnTransition.STARTING, requestId)
        DiagnosticLog.append("Automation asked the VPN service to connect (${state.reason})")
    }

    /**
     * Rebuilds Core/TUN/UDP for an already-running session. The service keeps the
     * same foreground service and session generation gate, so an old callback can
     * never overwrite the new session.
     */
    private fun restartSession(state: AutomationState) {
        val requestId = pendingManualConnectId
        if (!prepareVpnAllowed()) {
            pendingManualConnectId = 0L
            vpnAuthorized = false
            dispatch(AutomationEvent.VpnAuthorizationChanged(false))
            DiagnosticLog.append("Automation restart skipped: Android VPN authorization is missing")
            reportCommandFailure(
                VpnTransition.STARTING,
                requestId,
                "Android VPN authorization is missing",
            )
            return
        }
        pendingManualConnectId = 0L
        val intent = Intent(appContext, ZeroTierVpnService::class.java)
            .setAction(ZeroTierVpnService.ACTION_RESTART_SESSION)
            .putExtra(ZeroTierVpnService.EXTRA_CONNECT_REQUEST_ID, requestId)
        deliver(intent, VpnTransition.STARTING, requestId)
        DiagnosticLog.append("Automation asked the VPN service to restart the session (${state.reason})")
    }

    private fun stopSession(state: AutomationState) {
        val requestId = pendingManualDisconnectId
        pendingManualDisconnectId = 0L
        val intent = Intent(appContext, ZeroTierVpnService::class.java)
            .setAction(ZeroTierVpnService.ACTION_DISCONNECT)
            .putExtra(ZeroTierVpnService.EXTRA_STOP_REQUEST_ID, requestId)
            .putExtra(ZeroTierVpnService.EXTRA_AUTOMATION_DISCONNECT, requestId == 0L)
            .putExtra(
                ZeroTierVpnService.EXTRA_SUSPEND_PROFILE_ID,
                state.suspension?.profileId.orEmpty(),
            )
        deliver(intent, VpnTransition.STOPPING, requestId)
        DiagnosticLog.append("Automation asked the VPN service to stop (${state.reason})")
    }

    /**
     * Delivers one command without letting a platform refusal crash the process.
     * A refused start is reported as a failed transition so the engine backs off
     * instead of retrying in a loop, and the reason stays visible in diagnostics.
     */
    private fun deliver(intent: Intent, transition: VpnTransition, requestId: Long) {
        // A new command supersedes the confirmation wait of the previous one. Cancel
        // it before attempting delivery: if delivery fails, the old timer must not
        // fire later and record a failure for a transition that is already gone.
        cancelTransitionTimeout()
        val isConnect = transition == VpnTransition.STARTING
        val outcome = runCatching {
            if (isConnect) {
                ContextCompat.startForegroundService(appContext, intent)
            } else {
                appContext.startService(intent)
            }
        }
        outcome.onFailure { exception ->
            val message = exception.message ?: exception.javaClass.simpleName
            mutableBlocked.value = message
            DiagnosticLog.append("Automation could not deliver a ${transition.name.lowercase()} command: $message")
            handler.post {
                val outcome = policy.apply(
                    AutomationEvent.CommandFailed(transition),
                    System.currentTimeMillis(),
                )
                mutableState.value = outcome.state
                scheduleRetry(outcome.state)
                reportCommandFailure(transition, requestId, message)
            }
        }.onSuccess {
            mutableBlocked.value = null
            scheduleTransitionTimeout(transition, requestId)
        }
    }

    private fun scheduleTransitionTimeout(transition: VpnTransition, requestId: Long) {
        cancelTransitionTimeout()
        pendingTransitionRequestId = requestId
        pendingTransitionTimeoutKind = transition
        val runnable = Runnable {
            pendingTransitionTimeout = null
            if (!started.get()) return@Runnable
            val outcome = policy.apply(
                AutomationEvent.TransitionTimedOut(transition),
                System.currentTimeMillis(),
            )
            mutableState.value = outcome.state
            DiagnosticLog.append(
                "Automation saw no VPN runtime change after a ${transition.name.lowercase()} command",
            )
            scheduleRetry(outcome.state)
            reportCommandFailure(
                transition,
                pendingTransitionRequestId,
                "The VPN service did not acknowledge the ${transition.name.lowercase()} command",
            )
            pendingTransitionRequestId = 0L
            pendingTransitionTimeoutKind = null
            syncMonitor()
        }
        pendingTransitionTimeout = runnable
        handler.postDelayed(runnable, TRANSITION_TIMEOUT_MILLIS)
    }

    private fun cancelTransitionTimeout() {
        pendingTransitionTimeout?.let(handler::removeCallbacks)
        pendingTransitionTimeout = null
        pendingTransitionRequestId = 0L
        pendingTransitionTimeoutKind = null
    }

    /**
     * Reports a failed delivery to the UI's pending action without inventing a
     * connection error for automation-issued commands (request id 0).
     */
    private fun reportCommandFailure(transition: VpnTransition, requestId: Long, message: String) {
        if (requestId <= 0L) return
        val kind = if (transition == VpnTransition.STARTING) "CONNECT" else "DISCONNECT"
        if (kind == "CONNECT" && inFlightManualConnectId == requestId) {
            inFlightManualConnectId = 0L
        }
        TunnelState.update { current ->
            current.withOperationFailure(requestId, kind, message)
        }
        DiagnosticLog.append("The ${transition.name.lowercase()} request could not be delivered: $message")
    }

    /**
     * Ends a caller-visible connect request that never became a running session,
     * when the latest user intent (cancel or manual stop) supersedes it. A running
     * session is left to the service's real stop notification.
     */
    private fun endInFlightConnectIfNotRunning() {
        val requestId = inFlightManualConnectId
        if (requestId <= 0L || policy.snapshot().vpnRunning) return
        inFlightManualConnectId = 0L
        TunnelState.update { current ->
            current.copy(stoppedConnectRequestId = maxOf(current.stoppedConnectRequestId, requestId))
        }
    }

    private fun scheduleStability(state: AutomationState) {
        val pending = state.pendingStability
        if (pending == null) {
            cancelStabilityTimer()
            lastScheduledToken = null
            return
        }
        if (lastScheduledToken == pending.token) return
        cancelStabilityTimer()
        lastScheduledToken = pending.token
        val token = pending.token
        val runnable = Runnable {
            pendingStabilityRunnable = null
            if (!started.get()) return@Runnable
            dispatch(AutomationEvent.StabilityElapsed(token))
        }
        pendingStabilityRunnable = runnable
        handler.postDelayed(runnable, pending.delayMillis)
    }

    private fun cancelStabilityTimer() {
        pendingStabilityRunnable?.let(handler::removeCallbacks)
        pendingStabilityRunnable = null
    }

    /**
     * One wakeup per scheduled bounded retry. The token is the wall-clock instant,
     * so a state change that replaces the retry time cancels the older wakeup.
     */
    private fun scheduleRetry(state: AutomationState) {
        val retryAt = state.retryAtMillis
        val delay = retryAt - System.currentTimeMillis()
        if (retryAt <= 0L || delay <= 0L) {
            cancelRetryTimer()
            return
        }
        if (scheduledRetryAtMillis == retryAt && pendingRetryRunnable != null) return
        cancelRetryTimer()
        scheduledRetryAtMillis = retryAt
        val runnable = Runnable {
            pendingRetryRunnable = null
            scheduledRetryAtMillis = 0L
            if (!started.get()) return@Runnable
            if (policy.snapshot().retryAtMillis != retryAt) return@Runnable
            dispatch(AutomationEvent.RetryElapsed)
        }
        pendingRetryRunnable = runnable
        handler.postDelayed(runnable, delay)
    }

    private fun cancelRetryTimer() {
        pendingRetryRunnable?.let(handler::removeCallbacks)
        pendingRetryRunnable = null
        scheduledRetryAtMillis = 0L
    }

    private fun syncMonitor() {
        val state = policy.snapshot()
        if (state.requiresMonitor) {
            if (monitor == null) {
                val created = PhysicalNetworkMonitor(
                    context = appContext,
                    identityRequired = state.settings.trustedWifiEnabled,
                    onSnapshot = { physical ->
                        if (started.get()) dispatch(AutomationEvent.NetworkChanged(physical))
                    },
                    onCallbackError = { DiagnosticLog.append(it) },
                )
                monitor = created
                created.start()
                created.refresh()
                mutableMonitorActive.value = created.isRunning
                if (!created.isRunning) {
                    reportListenerBlocked("The automation network monitor could not be registered")
                }
            } else {
                // Location-sensitive WifiInfo is requested only while trusted Wi-Fi
                // needs it. Toggling the feature re-registers the callback so the
                // platform either includes or stops including that information.
                monitor?.setIdentityRequired(state.settings.trustedWifiEnabled)
            }
            // Keep the process alive in the background while the monitor must run.
            // A refusal is already reported once by ensureRunning, never retried in a
            // loop; the next state change will try once more.
            ConnectionAutomationService.ensureRunning(appContext)
        } else {
            monitor?.stop()
            monitor = null
            if (mutableMonitorActive.value) mutableMonitorActive.value = false
            mutableListenerBlocked.value = null
            // The service observes this state and stops itself only after it has
            // fulfilled any outstanding startForegroundService request. Stopping
            // it here can cancel an in-flight start before foreground promotion.
        }
    }

    /** Called by the foreground service after its notification was promoted. */
    fun onServiceReady() {
        mutableListenerBlocked.value = null
    }

    fun reportListenerBlocked(message: String) {
        mutableListenerBlocked.value = message
        DiagnosticLog.append("Background automation listening is unavailable: $message")
    }

    /**
     * The foreground service was destroyed. Stop the monitor that depended on it,
     * but keep the policy and any in-flight VPN operation intact: destroying the
     * listener service must never terminate a session or discard a pause.
     */
    fun onServiceDestroyed(restartIfNeeded: Boolean) {
        monitor?.stop()
        monitor = null
        mutableMonitorActive.value = false
        // A quick disable/enable can make the monitor necessary again between
        // stopSelf and onDestroy. Recheck only for an intentional idle stop; do
        // not retry a refused promotion or an externally stopped service in a loop.
        if (restartIfNeeded) {
            handler.post {
                if (started.get() && policy.snapshot().requiresMonitor) syncMonitor()
            }
        }
    }

    private fun persistRuntimeState(state: AutomationState) {
        if (state.pause == AutomationPause.NONE &&
            state.suspension == null &&
            state.manualOverride == null
        ) {
            ConnectionAutomationRuntimeStore.clearManualState(appContext)
        } else {
            ConnectionAutomationRuntimeStore.write(appContext, state)
        }
    }

    private fun prepareVpnAllowed(): Boolean =
        runCatching { VpnService.prepare(appContext) == null }.getOrDefault(false)

    private companion object {
        const val TRANSITION_TIMEOUT_MILLIS = 25_000L
    }
}

/**
 * Process-wide holder. A single controller exists for the whole process no matter
 * which component (activity, VPN service, automation service, tile) touches it
 * first, which is what keeps a single policy and a single network monitor.
 */
internal object ConnectionAutomationRuntime {
    private val lock = Any()
    @Volatile
    private var instance: ConnectionAutomationController? = null

    fun controller(context: Context): ConnectionAutomationController = synchronized(lock) {
        instance ?: ConnectionAutomationController(context.applicationContext).also { instance = it }
    }

    /** Creates and starts the controller without requiring a UI. */
    fun ensureStarted(context: Context): ConnectionAutomationController {
        val controller = controller(context)
        controller.ensureStarted()
        return controller
    }

    fun notifyVpnRunning(context: Context, running: Boolean) {
        if (!running && instance == null) return
        ensureStarted(context).onVpnRuntimeChanged(running)
    }

    /**
     * Detaches the listener service without creating a controller when nothing
     * started it. A destroyed idle service must not reset a policy that other
     * components are still using.
     */
    fun notifyAutomationServiceDestroyed(restartIfNeeded: Boolean) {
        synchronized(lock) { instance }?.onServiceDestroyed(restartIfNeeded)
    }

    /** Reports a foreground-service failure without touching the VPN operation. */
    fun notifyListenerBlocked(message: String) {
        synchronized(lock) { instance }?.reportListenerBlocked(message)
    }

    fun notifyListenerReady() {
        synchronized(lock) { instance }?.onServiceReady()
    }

    fun notifyVpnAuthorization(context: Context, authorized: Boolean) {
        ensureStarted(context).onVpnAuthorizationChanged(authorized)
    }

    /**
     * Records the physical underlay the running session is bound to (or clears
     * the binding). This deliberately does not create the controller: the VPN
     * service may report its binding before any automation feature is enabled,
     * and [UnderlayBinding] is only a registry.
     */
    fun notifyUnderlayBinding(network: Network?, transport: PhysicalTransport?) {
        if (network == null || transport == null) {
            UnderlayBinding.clear()
        } else {
            UnderlayBinding.update(network, transport)
        }
        instance?.onUnderlayBindingChanged()
    }
}
