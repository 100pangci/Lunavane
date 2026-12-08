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

    private val started = AtomicBoolean(false)
    private var monitor: PhysicalNetworkMonitor? = null
    private var lastScheduledToken: Long? = null
    private var pendingTransitionTimeout: Runnable? = null
    private var pendingStabilityRunnable: Runnable? = null
    private var pendingManualConnectId = 0L
    private var pendingManualDisconnectId = 0L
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
        if (monitor == null) syncMonitor() else monitor?.refresh()
    }

    /**
     * A manual connect. [requestId] is echoed by the VPN service so the caller can
     * follow its pending action; automation-initiated starts use their own ids.
     */
    fun manualConnect(requestId: Long = 0L) {
        ensureStarted()
        pendingManualConnectId = requestId
        pendingManualDisconnectId = 0L
        BootStartupStore.clearManualDisconnect(appContext)
        // The caller is expected to have completed the system VPN consent flow; a
        // fresh check keeps the policy from waiting on stale authorization.
        vpnAuthorized = prepareVpnAllowed()
        dispatch(AutomationEvent.VpnAuthorizationChanged(vpnAuthorized))
        dispatch(AutomationEvent.ManualConnect)
    }

    fun manualDisconnect(requestId: Long = 0L) {
        ensureStarted()
        pendingManualDisconnectId = requestId
        pendingManualConnectId = 0L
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
        if (event is AutomationEvent.VpnRuntimeChanged) cancelTransitionTimeout()
        val outcome = policy.apply(event, nowMillis = System.currentTimeMillis())
        val state = outcome.state
        mutableState.value = state
        syncMonitor()
        scheduleStability(state)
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
            AutomationDecision.DISCONNECT -> stopSession(state)
            else -> Unit
        }
    }

    private fun startSession(state: AutomationState) {
        if (!prepareVpnAllowed()) {
            vpnAuthorized = false
            dispatch(AutomationEvent.VpnAuthorizationChanged(false))
            DiagnosticLog.append("Automation connect skipped: Android VPN authorization is missing")
            return
        }
        val requestId = pendingManualConnectId
        pendingManualConnectId = 0L
        val intent = Intent(appContext, ZeroTierVpnService::class.java)
            .setAction(ZeroTierVpnService.ACTION_CONNECT)
            .putExtra(ZeroTierVpnService.EXTRA_CONNECT_REQUEST_ID, requestId)
            .putExtra(ZeroTierVpnService.EXTRA_AUTOMATION_CONNECT, requestId == 0L)
        deliver(intent, VpnTransition.STARTING)
        DiagnosticLog.append("Automation asked the VPN service to connect (${state.reason})")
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
        deliver(intent, VpnTransition.STOPPING)
        DiagnosticLog.append("Automation asked the VPN service to stop (${state.reason})")
    }

    /**
     * Delivers one command without letting a platform refusal crash the process.
     * A refused start is reported as a failed transition so the engine backs off
     * instead of retrying in a loop, and the reason stays visible in diagnostics.
     */
    private fun deliver(intent: Intent, transition: VpnTransition) {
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
                policy.apply(AutomationEvent.CommandFailed(transition), System.currentTimeMillis())
                mutableState.value = policy.snapshot()
            }
        }.onSuccess {
            mutableBlocked.value = null
            scheduleTransitionTimeout(transition)
        }
    }

    private fun scheduleTransitionTimeout(transition: VpnTransition) {
        cancelTransitionTimeout()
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
            syncMonitor()
        }
        pendingTransitionTimeout = runnable
        handler.postDelayed(runnable, TRANSITION_TIMEOUT_MILLIS)
    }

    private fun cancelTransitionTimeout() {
        pendingTransitionTimeout?.let(handler::removeCallbacks)
        pendingTransitionTimeout = null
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

    private fun syncMonitor() {
        val state = policy.snapshot()
        if (state.requiresMonitor) {
            if (monitor == null) {
                val created = PhysicalNetworkMonitor(
                    context = appContext,
                    onSnapshot = { physical ->
                        if (started.get()) dispatch(AutomationEvent.NetworkChanged(physical))
                    },
                    onCallbackError = { DiagnosticLog.append(it) },
                )
                monitor = created
                created.start()
                created.refresh()
                mutableMonitorActive.value = created.isRunning
            }
            // Keep the process alive in the background while the monitor must run.
            ConnectionAutomationService.ensureRunning(appContext)
        } else {
            monitor?.stop()
            monitor = null
            if (mutableMonitorActive.value) mutableMonitorActive.value = false
            ConnectionAutomationService.stopIfIdle(appContext)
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
