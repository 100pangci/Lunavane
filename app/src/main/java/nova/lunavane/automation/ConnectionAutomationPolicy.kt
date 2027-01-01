package nova.lunavane.automation

internal data class AutomationTiming(
    /** A new trusted-network match must hold this long before the VPN is stopped. */
    val trustedSuspendStabilityMillis: Long = 1_500L,
    /** A connect condition must hold this long before the VPN is started. */
    val connectStabilityMillis: Long = 800L,
    /** Minimum spacing between automation-started connections. */
    val connectCooldownMillis: Long = 4_000L,
    /** A start command without an observed runtime change is treated as lost after this. */
    val transitionTimeoutMillis: Long = 20_000L,
    /**
     * Delays between bounded retries of a failed start. An empty or exhausted list
     * leaves the environment in [AutomationReason.START_BACKOFF] until the physical
     * environment changes or the user acts, so a refused platform start can never
     * become an unbounded retry loop.
     */
    val startRetryDelaysMillis: List<Long> = listOf(5_000L, 20_000L, 60_000L),
)

/**
 * Pure connection-automation state machine.
 *
 * The engine only decides whether the VPN session should exist. It never touches
 * the TUN, the Core or the UDP socket: every input is an [AutomationEvent], every
 * output is an [AutomationDecision] executed by a single serialized controller,
 * and time is supplied by the caller, so the machine is fully testable on the JVM.
 *
 * Priority, highest first:
 * 1. An explicit stop (manual disconnect, trusted-Wi-Fi suspension).
 * 2. A command already in flight is never duplicated.
 * 3. Trusted-Wi-Fi suspension and the recovery intent its stop records.
 * 4. A temporary manual override created by connecting on a trusted network.
 * 5. Mobile-data auto-connect and the boot auto-connect intent.
 *
 * Two timing gates guard network churn: a stability window for each new physical
 * environment, and a minimum cooldown between automation-started connections.
 * Both are expressed as state so the controller only has to schedule the latest
 * pending [PendingStability] token it sees.
 */
internal class ConnectionAutomationPolicy(
    private val timing: AutomationTiming = AutomationTiming(),
) {
    private var state = AutomationState()
    private var transitionStartedAtMillis: Long? = null

    fun snapshot(): AutomationState = state

    fun apply(event: AutomationEvent, nowMillis: Long): AutomationOutcome {
        val reportedTransition = when (event) {
            is AutomationEvent.TransitionTimedOut -> event.transition
            is AutomationEvent.CommandFailed -> event.transition
            else -> null
        }
        if (reportedTransition == null) {
            state = resolveStaleTransition(state, nowMillis)
        } else if (reportedTransition == VpnTransition.IDLE ||
            state.transition != reportedTransition
        ) {
            // A fallback expiration or a later command already settled this report.
            return AutomationOutcome(state, AutomationDecision.NONE)
        }
        // An explicit timeout already resolves the pending transition below.
        // Expiring it above as well would consume two attempts for one failure.
        val reduced = reduce(state, event, nowMillis)
        val (evaluated, decision) = evaluate(reduced, nowMillis)
        // Every transition change starts (or ends) its own timeout window. Without
        // this, a STOPPING transition would inherit the timestamp of the STARTING
        // transition it cancelled and be resolved as stale too early.
        if (evaluated.transition == VpnTransition.IDLE) {
            transitionStartedAtMillis = null
        } else if (evaluated.transition != reduced.transition ||
            transitionStartedAtMillis == null
        ) {
            transitionStartedAtMillis = nowMillis
        }
        val changed = evaluated != reduced && decision != AutomationDecision.NONE
        state = evaluated.copy(
            lastTrigger = triggerFor(event),
            lastDecision = decision,
            lastDecisionAtMillis = if (changed) nowMillis else evaluated.lastDecisionAtMillis,
        )
        return AutomationOutcome(state, decision)
    }

    // ---------------------------------------------------------------------
    // Reducers
    // ---------------------------------------------------------------------

    private fun reduce(current: AutomationState, event: AutomationEvent, nowMillis: Long): AutomationState =
        when (event) {
            is AutomationEvent.SettingsChanged -> onSettings(current, event.settings)
            is AutomationEvent.TrustedProfilesChanged ->
                current.copy(trustedProfiles = normalizeTrustedProfiles(event.profiles))
                    .let { recomputeMatch(it) }
            is AutomationEvent.RestoreTransient -> current.copy(
                // A pause that only lasted until the next boot ends when the process
                // restarts after a reboot.
                pause = event.pause,
                suspension = event.suspension?.takeIf { it.recoveryIntent },
                manualOverride = event.manualOverride,
                // Process restart invalidates in-flight command bookkeeping.
                transition = VpnTransition.IDLE,
                pendingStability = null,
                confirmedKey = null,
                forceConnect = false,
                forceStop = false,
                startFailureCount = 0,
                retryAtMillis = 0L,
            )
            is AutomationEvent.NetworkChanged -> onNetworkChanged(current, event.physical)
            is AutomationEvent.VpnAuthorizationChanged -> current.copy(vpnAuthorized = event.authorized)
            is AutomationEvent.VpnRuntimeChanged -> onRuntimeChanged(current, event.running, nowMillis)
            is AutomationEvent.EnabledNetworksChanged -> current.copy(
                hasEnabledNetworks = event.hasEnabledNetworks,
                // An empty set means the user does not want a session; boot intent ends.
                bootIntent = event.hasEnabledNetworks && current.bootIntent,
                retryAtMillis = if (event.hasEnabledNetworks) current.retryAtMillis else 0L,
                startFailureCount = if (event.hasEnabledNetworks) current.startFailureCount else 0,
            )
            is AutomationEvent.StabilityElapsed -> {
                // A late timer for an older window must not end the current one.
                if (current.pendingStability?.token != event.token) {
                    current
                } else {
                    current.copy(
                        pendingStability = null,
                        confirmedKey = current.pendingStability.conditionKey,
                    )
                }
            }
            is AutomationEvent.TransitionTimedOut -> when (event.transition) {
                VpnTransition.STARTING -> recordStartFailure(current, nowMillis)
                // The stop did not surface. Keep whatever runtime the service last
                // reported so another manual stop or a later runtime callback can
                // recover; the engine itself never re-sends the command.
                VpnTransition.STOPPING -> current.copy(
                    transition = VpnTransition.IDLE,
                    forceStop = false,
                )
                VpnTransition.IDLE -> current
            }
            is AutomationEvent.CommandFailed -> when (event.transition) {
                VpnTransition.STARTING -> recordStartFailure(current, nowMillis)
                VpnTransition.STOPPING -> current.copy(
                    transition = VpnTransition.IDLE,
                    forceStop = false,
                    // A failed automation stop must not keep the engine believing the
                    // session is gone; the trusted rule stays matched and a later
                    // network event retries.
                )
                VpnTransition.IDLE -> current
            }
            AutomationEvent.ManualConnect -> onManualConnect(current, nowMillis)
            AutomationEvent.ManualDisconnect -> onManualDisconnect(current)
            AutomationEvent.CancelConnect -> onCancelConnect(current)
            is AutomationEvent.PauseAutomation -> current.copy(
                pause = event.pause,
                forceConnect = false,
                forceStop = false,
                bootIntent = false,
                pendingStability = null,
                startFailureCount = 0,
                retryAtMillis = 0L,
            )
            AutomationEvent.ResumeAutomation -> current.copy(
                pause = AutomationPause.NONE,
                pendingStability = null,
                manualOverride = null,
                failedStartKey = null,
                startFailureCount = 0,
                retryAtMillis = 0L,
            )
            // Purely a timer wakeup: the following evaluate() decides whether the
            // bounded backoff has elapsed.
            AutomationEvent.RetryElapsed -> current
            AutomationEvent.BootConnectRequested -> current.copy(
                bootIntent = true,
                // A boot clears a pause that only lasted until the next boot.
                pause = if (current.pause == AutomationPause.UNTIL_NEXT_BOOT) {
                    AutomationPause.NONE
                } else {
                    current.pause
                },
                // A previous boot's failed start no longer applies after a reboot.
                failedStartKey = null,
                startFailureCount = 0,
                retryAtMillis = 0L,
            )
            AutomationEvent.BootCompleted -> current.copy(
                pause = if (current.pause == AutomationPause.UNTIL_NEXT_BOOT) {
                    AutomationPause.NONE
                } else {
                    current.pause
                },
                failedStartKey = null,
                startFailureCount = 0,
                retryAtMillis = 0L,
            )
        }

    private fun onSettings(
        current: AutomationState,
        settings: ConnectionAutomationSettings,
    ): AutomationState {
        if (settings == current.settings) return current
        // A settings edit is a fresh user intent; it re-arms a start that was backed
        // off, including one exhausted by the bounded retry sequence.
        var next = current.copy(
            settings = settings,
            failedStartKey = null,
            startFailureCount = 0,
            retryAtMillis = 0L,
        )
        // Turning trusted Wi-Fi off must not leave a suspension that can never end.
        if (!settings.trustedWifiEnabled) {
            next = next.copy(
                suspension = next.suspension?.takeIf { it.recoveryIntent },
                manualOverride = null,
                matched = null,
            )
        } else {
            next = recomputeMatch(next)
        }
        // The boot request is independent of the mobile and Wi-Fi rule switches.
        return next
    }

    private fun onNetworkChanged(
        current: AutomationState,
        physical: PhysicalNetworkSnapshot,
    ): AutomationState {
        if (physical == current.physical) return current
        val sameEnvironment = physical.environmentKey == current.physical.environmentKey
        var next = current.copy(
            physical = physical,
            matched = trustedMatch(current, physical),
            // The physical environment changed, so a previously failed start may be
            // attempted again. Pending windows are matched by their own condition key:
            // the physical environment for connect windows, the matched rule for
            // suspend windows (so SSID/BSSID roaming does not restart them).
            failedStartKey = current.failedStartKey?.takeIf { it == physical.environmentKey },
            // A different environment is exactly the "valid environment change" that
            // re-arms a bounded retry sequence.
            startFailureCount = if (sameEnvironment) current.startFailureCount else 0,
            retryAtMillis = if (sameEnvironment) current.retryAtMillis else 0L,
            pendingStability = current.pendingStability?.takeIf { pending ->
                pending.conditionKey == physical.environmentKey ||
                    pending.conditionKey == nextSuspendKey(current, physical)
            },
            confirmedKey = current.confirmedKey?.takeIf {
                it == physical.environmentKey || it == nextSuspendKey(current, physical)
            },
        )
        // A temporary override only survives while the same rule still matches.
        val override = next.manualOverride?.takeIf { candidate ->
            next.matched != null && next.matched.profileId == candidate.profileId
        }
        next = next.copy(manualOverride = override)
        // Finished a trusted suspension and now off the trusted network: the recovery
        // intent is consumed only when a start is actually decided.
        return next
    }

    private fun trustedMatch(current: AutomationState, physical: PhysicalNetworkSnapshot): TrustedWifiMatch? {
        if (!current.settings.trustedWifiEnabled || physical.active != PhysicalTransport.WIFI ||
            !physical.identityKnown
        ) return null
        return matchTrustedWifi(physical.wifi, current.trustedProfiles)
    }

    private fun recomputeMatch(current: AutomationState): AutomationState =
        current.copy(matched = trustedMatch(current, current.physical))

    private fun onRuntimeChanged(
        current: AutomationState,
        running: Boolean,
        nowMillis: Long,
    ): AutomationState {
        if (running) {
            if (current.vpnRunning) {
                // A redundant running callback still clears a stale transition, but it
                // must not clear a STOPPING transition: a late success from the start a
                // stop just cancelled must wait for the stop to complete or time out.
                return if (current.transition == VpnTransition.STOPPING) {
                    current
                } else {
                    current.copy(transition = VpnTransition.IDLE, forceStop = false)
                }
            }
            if (current.transition == VpnTransition.STOPPING) {
                // The latest user intent was a stop. A start that surfaces afterwards is
                // exactly the delayed STARTING success this state machine must not let
                // override that intent; remember the runtime but stay in STOPPING until
                // the stop completes, fails, or times out.
                return current.copy(vpnRunning = true)
            }
            return current.copy(
                vpnRunning = true,
                transition = VpnTransition.IDLE,
                forceConnect = false,
                forceStop = false,
                bootIntent = false,
                failedStartKey = null,
                startFailureCount = 0,
                retryAtMillis = 0L,
                // The session is running again, so no window or recovery intent is
                // outstanding; the next evaluation sees the real physical state. The
                // recovery intent is consumed here, not when the start is issued, so
                // a failed or timed-out start keeps it for the bounded retries.
                pendingStability = null,
                confirmedKey = null,
                suspension = null,
            )
        }
        if (current.vpnRunning) {
            return current.copy(
                vpnRunning = false,
                transition = if (current.transition == VpnTransition.STOPPING) {
                    VpnTransition.IDLE
                } else {
                    current.transition
                },
                forceStop = false,
            )
        }
        // The service reported that it is not running while a start was still in
        // flight: that start failed before this machine could observe a running
        // session. Record it so the bounded retry (or the lack of any intent)
        // decides the next step instead of leaving CONNECTING forever. A STOPPING
        // transition is completed instead: the stop was issued for a start that
        // never surfaced, and this "not running" report is its confirmation.
        return when (current.transition) {
            VpnTransition.STARTING -> recordStartFailure(current, nowMillis)
            VpnTransition.STOPPING -> current.copy(
                transition = VpnTransition.IDLE,
                forceStop = false,
            )
            VpnTransition.IDLE -> current
        }
    }

    private fun onManualConnect(current: AutomationState, nowMillis: Long): AutomationState = current.copy(
        pause = AutomationPause.NONE,
        // A manual connect is always an explicit intent: while the session is up it
        // becomes a restart request for a failed session, while it is stopped it
        // starts the session.
        forceConnect = true,
        forceStop = false,
        bootIntent = false,
        pendingStability = null,
        failedStartKey = null,
        startFailureCount = 0,
        retryAtMillis = 0L,
        // Connecting by hand on a trusted network is a temporary override: the same
        // rule must not stop the session on the next evaluation.
        manualOverride = current.matched?.let { match ->
            ManualOverride(profileId = match.profileId, createdAtMillis = nowMillis)
        } ?: current.manualOverride,
    )

    /**
     * A manual stop outranks every pending intent, including a start that has been
     * delivered but has not surfaced as a running session yet. [forceStop] is set
     * for a STARTING transition so the controller still sends DISCONNECT; that
     * cancels the in-flight start inside the service generation gate.
     */
    private fun onManualDisconnect(current: AutomationState): AutomationState = current.copy(
        pause = AutomationPause.UNTIL_NEXT_BOOT,
        suspension = null,
        manualOverride = null,
        forceConnect = false,
        forceStop = current.vpnRunning || current.transition == VpnTransition.STARTING,
        bootIntent = false,
        pendingStability = null,
        startFailureCount = 0,
        retryAtMillis = 0L,
        // A manual stop ends any attempt to start.
        transition = if (current.transition == VpnTransition.STARTING) {
            VpnTransition.IDLE
        } else {
            current.transition
        },
    )

    /**
     * The user cancelled a connection that was still waiting for a network or for
     * the VPN service. It is not a manual stop: no boot-long pause is recorded. If
     * a start was already delivered, a DISCONNECT is still issued so the session
     * cannot appear after the UI says the request was cancelled.
     */
    private fun onCancelConnect(current: AutomationState): AutomationState = current.copy(
        forceConnect = false,
        forceStop = current.vpnRunning || current.transition == VpnTransition.STARTING,
        bootIntent = false,
        pendingStability = null,
        failedStartKey = null,
        startFailureCount = 0,
        retryAtMillis = 0L,
        // A cancelled connection must not be resurrected later by the recovery intent
        // recorded with a trusted-Wi-Fi suspension. The suspension itself is kept so a
        // still-matching trusted network continues to describe the runtime state.
        suspension = current.suspension?.takeIf { !it.recoveryIntent },
        transition = if (current.transition == VpnTransition.STARTING) {
            VpnTransition.IDLE
        } else {
            current.transition
        },
    )

    private fun recordStartFailure(current: AutomationState, nowMillis: Long): AutomationState {
        val attempts = current.startFailureCount + 1
        // The list holds the wait *before* each allowed retry. Once every entry has
        // been used up there is no further retry, so no timer is armed either.
        val delay = if (attempts <= timing.startRetryDelaysMillis.size) {
            timing.startRetryDelaysMillis[attempts - 1]
        } else {
            0L
        }
        return current.copy(
            transition = VpnTransition.IDLE,
            failedStartKey = current.physical.environmentKey,
            startFailureCount = attempts,
            retryAtMillis = if (delay > 0L) nowMillis + delay else 0L,
        )
    }

    // ---------------------------------------------------------------------
    // Evaluation
    // ---------------------------------------------------------------------

    private fun evaluate(current: AutomationState, nowMillis: Long): Pair<AutomationState, AutomationDecision> =
        if (current.vpnRunning || current.transition == VpnTransition.STOPPING) {
            evaluateRunning(current, nowMillis)
        } else {
            evaluateStopped(current, nowMillis)
        }

    private fun evaluateRunning(
        current: AutomationState,
        nowMillis: Long,
    ): Pair<AutomationState, AutomationDecision> {
        if (current.transition == VpnTransition.STOPPING) {
            // A stop is already in flight. This branch must run before the forceStop
            // branch so a repeated manual stop (or a cancel) cannot enqueue a second
            // stop command; the intent is consumed into the existing transition. A
            // stop issued from a stopped state (cancelled start) keeps that phase
            // instead of claiming a connected tunnel.
            val stoppingPhase = when {
                current.suspension?.recoveryIntent == true -> AutomationPhase.SUSPENDED_BY_TRUSTED_WIFI
                current.pausedByUser -> AutomationPhase.PAUSED_BY_USER
                !current.vpnRunning -> current.phase
                else -> AutomationPhase.CONNECTED
            }
            return current.copy(
                forceStop = false,
                phase = stoppingPhase,
                reason = AutomationReason.COMMAND_IN_FLIGHT,
            ) to AutomationDecision.NONE
        }
        if (current.forceStop) {
            // A manual stop (or a cancelled start) while the session is still up:
            // issue it now and consume the intent into an explicit STOPPING state. The
            // stop command is never re-sent; only a runtime change, failure or timeout
            // ends the transition.
            return current.copy(
                forceStop = false,
                transition = VpnTransition.STOPPING,
                phase = if (current.pausedByUser) {
                    AutomationPhase.PAUSED_BY_USER
                } else {
                    AutomationPhase.CONNECTED
                },
                reason = if (current.pausedByUser) {
                    AutomationReason.USER_PAUSED
                } else {
                    AutomationReason.COMMAND_IN_FLIGHT
                },
            ) to AutomationDecision.DISCONNECT
        }
        if (current.forceConnect) {
            // A manual connect while the session is still up is a retry of a failed
            // session: rebuild Core/TUN/underlay through the service's restart path.
            // The caller has already decided this is needed (the UI only offers
            // connect when the connection is reported as failed).
            return current.copy(
                forceConnect = false,
                transition = VpnTransition.STARTING,
                phase = AutomationPhase.CONNECTING,
                reason = AutomationReason.MANUAL_CONNECT,
            ) to AutomationDecision.RESTART
        }
        val shouldSuspend = current.settings.trustedWifiEnabled &&
            current.matched != null &&
            !current.overrideActive &&
            !current.pausedByUser &&
            !current.forceStop
        if (!shouldSuspend) {
            // A pending suspension for a rule that no longer applies must not confirm
            // itself later.
            val pending = current.pendingStability?.takeIf {
                it.target != StabilityTarget.SUSPEND
            }
            return current.copy(
                pendingStability = pending,
                phase = AutomationPhase.CONNECTED,
                reason = when {
                    current.pausedByUser -> AutomationReason.USER_PAUSED
                    current.overrideActive -> AutomationReason.TRUSTED_WIFI_OVERRIDE
                    else -> AutomationReason.SESSION_ESTABLISHED
                },
            ) to AutomationDecision.KEEP_CONNECTED
        }
        val match = current.matched ?: return current to AutomationDecision.NONE
        // The window is keyed by the matched rule, not the access point, so roaming
        // between BSSIDs of the same trusted network never restarts it.
        val conditionKey = suspendConditionKey(match)
        if (current.confirmedKey != conditionKey) {
            return withStability(
                current,
                StabilityTarget.SUSPEND,
                timing.trustedSuspendStabilityMillis,
                conditionKey,
            ).copy(
                phase = AutomationPhase.CONNECTED,
                reason = AutomationReason.STABILITY_WINDOW,
            ) to AutomationDecision.KEEP_CONNECTED
        }
        // The window elapsed for this environment and the rule still matches.
        return current.copy(
            pendingStability = null,
            confirmedKey = null,
            phase = AutomationPhase.SUSPENDED_BY_TRUSTED_WIFI,
            reason = AutomationReason.TRUSTED_WIFI_MATCHED,
            transition = VpnTransition.STOPPING,
            connectNotBeforeMillis = nowMillis + timing.connectCooldownMillis,
            suspension = TrustedWifiSuspension(
                profileId = match.profileId,
                recoveryIntent = true,
                sinceMillis = nowMillis,
            ),
        ) to AutomationDecision.DISCONNECT
    }

    private fun evaluateStopped(
        current: AutomationState,
        nowMillis: Long,
    ): Pair<AutomationState, AutomationDecision> {
        // A stop/cancel outranks an in-flight start: a manual disconnect during
        // STARTING must cancel the start instead of waiting for it to surface. The
        // intent is consumed here and turned into an explicit STOPPING transition, so
        // repeated events cannot enqueue a second stop command and a runtime report
        // of "not running" (whether or not the VPN ever reported "running") has a
        // transition to complete.
        if (current.forceStop) {
            return current.copy(
                forceStop = false,
                transition = VpnTransition.STOPPING,
                phase = if (current.pausedByUser) {
                    AutomationPhase.PAUSED_BY_USER
                } else {
                    AutomationPhase.IDLE
                },
                reason = if (current.pausedByUser) {
                    AutomationReason.USER_PAUSED
                } else {
                    AutomationReason.COMMAND_IN_FLIGHT
                },
            ) to AutomationDecision.DISCONNECT
        }
        if (current.transition == VpnTransition.STARTING) {
            return current.copy(
                phase = AutomationPhase.CONNECTING,
                reason = AutomationReason.COMMAND_IN_FLIGHT,
            ) to AutomationDecision.NONE
        }
        if (current.pausedByUser) {
            return current.copy(
                phase = AutomationPhase.PAUSED_BY_USER,
                reason = AutomationReason.USER_PAUSED,
            ) to AutomationDecision.PAUSED_BY_USER
        }
        if (current.forceConnect) {
            return startDecision(current, nowMillis, AutomationReason.MANUAL_CONNECT) {
                it.copy(forceConnect = false)
            }
        }
        val suspended = current.settings.trustedWifiEnabled &&
            current.matched != null &&
            !current.overrideActive
        if (suspended) {
            val match = current.matched ?: return current to AutomationDecision.NONE
            // Keep an existing recovery intent, including while moving to another
            // trusted network: the resume still applies once no rule matches. A boot
            // or explicit intent that was pending when the trusted network appeared
            // is exactly what the recovery intent remembers.
            val recovery = current.suspension?.recoveryIntent == true || current.bootIntent
            val suspension = TrustedWifiSuspension(
                profileId = match.profileId,
                recoveryIntent = recovery,
                sinceMillis = current.suspension?.takeIf { recovery }?.sinceMillis ?: nowMillis,
            )
            return current.copy(
                suspension = suspension,
                phase = AutomationPhase.SUSPENDED_BY_TRUSTED_WIFI,
                reason = AutomationReason.TRUSTED_WIFI_MATCHED,
                retryAtMillis = 0L,
                pendingStability = current.pendingStability?.takeIf {
                    it.target == StabilityTarget.SUSPEND
                },
            ) to AutomationDecision.SUSPENDED_BY_TRUSTED_WIFI
        }
        val reason = connectReason(current)
        if (reason == null) {
            val featureActive = current.settings.anyEnabled || current.recoveryPending
            return when {
                !current.hasEnabledNetworks && featureActive -> current.copy(
                    phase = AutomationPhase.IDLE,
                    reason = AutomationReason.NO_ENABLED_NETWORKS,
                    // Nothing to start until the user enables a network.
                    bootIntent = false,
                    retryAtMillis = 0L,
                    suspension = current.suspension?.takeIf { it.recoveryIntent },
                ) to AutomationDecision.NONE
                !current.physical.hasAnyNetwork && featureActive -> current.copy(
                    phase = AutomationPhase.WAITING_FOR_NETWORK,
                    reason = AutomationReason.NO_NETWORK,
                    retryAtMillis = 0L,
                ) to AutomationDecision.WAIT_FOR_NETWORK
                else -> current.copy(
                    phase = AutomationPhase.IDLE,
                    reason = AutomationReason.NOTHING_TO_DO,
                    retryAtMillis = 0L,
                ) to AutomationDecision.NONE
            }
        }
        if (!current.vpnAuthorized) {
            return current.copy(
                phase = AutomationPhase.WAITING_FOR_PERMISSION,
                reason = AutomationReason.VPN_NOT_AUTHORIZED,
            ) to AutomationDecision.WAIT_FOR_PERMISSION
        }
        // Redaction is not evidence that we left a trusted network. Keep boot and
        // recovery requests pending until callbacks or a rule edit resolve the match.
        // Running sessions and explicit connects never go through this gate.
        if (current.hasEnabledNetworks && current.wifiMatchPending) {
            return current.copy(
                phase = AutomationPhase.WAITING_FOR_WIFI_IDENTITY,
                reason = AutomationReason.WIFI_IDENTITY_UNAVAILABLE,
                pendingStability = null,
                confirmedKey = null,
            ) to AutomationDecision.NONE
        }
        if (current.failedStartKey != null && current.failedStartKey == current.physical.environmentKey) {
            // Bounded retries: wait for the scheduled backoff, then allow one more
            // start. Once the list is exhausted the environment stays backed off
            // until it changes or the user acts; there is no unbounded retry loop.
            val exhausted = current.startFailureCount > timing.startRetryDelaysMillis.size
            if (exhausted || current.retryAtMillis > nowMillis) {
                return current.copy(
                    phase = AutomationPhase.IDLE,
                    reason = AutomationReason.START_BACKOFF,
                ) to AutomationDecision.NONE
            }
        }
        // Keep the boot intent through transport/service failures, just like Wi-Fi
        // recovery. A running session (or explicit cancellation) consumes it.
        return startDecision(current, nowMillis, reason) { it }
    }

    /**
     * Returns why the session should start now, or null. A recovery intent only
     * counts while trusted Wi-Fi is still enabled; the "still on the trusted
     * network" case already returned above.
     */
    private fun connectReason(current: AutomationState): AutomationReason? = when {
        current.recoveryPending -> AutomationReason.RECOVERY_INTENT
        current.bootIntent && current.physical.hasAnyNetwork -> AutomationReason.BOOT_INTENT
        current.settings.mobileDataAutoConnect &&
            current.physical.active == PhysicalTransport.CELLULAR -> AutomationReason.MOBILE_DATA_ACTIVE
        else -> null
    }

    /**
     * Arms a stability window for the current environment. Re-arming the same
     * environment and target keeps the existing token, so duplicate snapshots and
     * repeated evaluations cannot postpone the window forever; only a genuinely
     * new condition restarts it.
     */
    private fun withStability(
        current: AutomationState,
        target: StabilityTarget,
        delayMillis: Long,
        conditionKey: String = current.physical.environmentKey,
    ): AutomationState {
        val existing = current.pendingStability
        if (existing != null &&
            existing.target == target &&
            existing.conditionKey == conditionKey
        ) {
            return current.copy(
                pendingStability = existing.copy(delayMillis = delayMillis),
            )
        }
        val token = current.nextToken + 1
        return current.copy(
            pendingStability = PendingStability(
                token = token,
                target = target,
                conditionKey = conditionKey,
                delayMillis = delayMillis,
            ),
            nextToken = token,
        )
    }

    private fun suspendConditionKey(match: TrustedWifiMatch): String = "rule:${match.profileId}"

    /** Condition key of the rule the new snapshot would match, if any. */
    private fun nextSuspendKey(
        current: AutomationState,
        physical: PhysicalNetworkSnapshot,
    ): String? = trustedMatch(current, physical)?.let(::suspendConditionKey)

    private fun startDecision(
        current: AutomationState,
        nowMillis: Long,
        reason: AutomationReason,
        onStart: (AutomationState) -> AutomationState,
    ): Pair<AutomationState, AutomationDecision> {
        if (!current.vpnAuthorized) {
            return current.copy(
                phase = AutomationPhase.WAITING_FOR_PERMISSION,
                reason = AutomationReason.VPN_NOT_AUTHORIZED,
            ) to AutomationDecision.WAIT_FOR_PERMISSION
        }
        if (current.physical.active == null) {
            return current.copy(
                phase = AutomationPhase.WAITING_FOR_NETWORK,
                reason = AutomationReason.NO_NETWORK,
            ) to AutomationDecision.WAIT_FOR_NETWORK
        }
        if (!current.hasEnabledNetworks) {
            return current.copy(
                phase = AutomationPhase.IDLE,
                reason = AutomationReason.NO_ENABLED_NETWORKS,
                bootIntent = false,
                forceConnect = false,
            ) to AutomationDecision.NONE
        }
        if (nowMillis < current.connectNotBeforeMillis) {
            return withStability(
                current,
                StabilityTarget.CONNECT,
                current.connectNotBeforeMillis - nowMillis,
            ).copy(
                phase = AutomationPhase.WAITING_FOR_NETWORK,
                reason = AutomationReason.STABILITY_WINDOW,
            ) to AutomationDecision.WAIT_FOR_NETWORK
        }
        if (current.confirmedKey != current.physical.environmentKey) {
            return withStability(
                current,
                StabilityTarget.CONNECT,
                timing.connectStabilityMillis,
            ).copy(
                phase = AutomationPhase.WAITING_FOR_NETWORK,
                reason = AutomationReason.STABILITY_WINDOW,
            ) to AutomationDecision.NONE
        }
        transitionStartedAtMillis = nowMillis
        // The recovery intent is deliberately kept: it is consumed only when the
        // service reports the session as running. A start that fails, times out or
        // is refused therefore remains recoverable through the bounded retries.
        return onStart(
            current.copy(
                pendingStability = null,
                confirmedKey = null,
                transition = VpnTransition.STARTING,
                connectNotBeforeMillis = nowMillis + timing.connectCooldownMillis,
                retryAtMillis = 0L,
                phase = AutomationPhase.CONNECTING,
                reason = reason,
            ),
        ) to AutomationDecision.CONNECT
    }

    /**
     * A command that never surfaced as a runtime change must not block automation
     * forever. The controller also reports a timeout, but this guard covers a
     * forgotten callback as well.
     */
    private fun resolveStaleTransition(current: AutomationState, nowMillis: Long): AutomationState {
        if (current.transition == VpnTransition.IDLE) {
            transitionStartedAtMillis = null
            return current
        }
        val started = transitionStartedAtMillis ?: run {
            transitionStartedAtMillis = nowMillis
            return current
        }
        if (nowMillis - started < timing.transitionTimeoutMillis) return current
        transitionStartedAtMillis = null
        return when (current.transition) {
            VpnTransition.STARTING -> recordStartFailure(current, nowMillis)
            VpnTransition.STOPPING -> current.copy(
                transition = VpnTransition.IDLE,
                forceStop = false,
            )
            VpnTransition.IDLE -> current
        }
    }

    private fun triggerFor(event: AutomationEvent): AutomationTrigger = when (event) {
        is AutomationEvent.SettingsChanged -> AutomationTrigger.SETTINGS
        is AutomationEvent.TrustedProfilesChanged -> AutomationTrigger.TRUSTED_PROFILES
        is AutomationEvent.RestoreTransient -> AutomationTrigger.RESTORE
        is AutomationEvent.NetworkChanged -> AutomationTrigger.NETWORK
        is AutomationEvent.VpnAuthorizationChanged -> AutomationTrigger.VPN_AUTHORIZATION
        is AutomationEvent.VpnRuntimeChanged -> AutomationTrigger.VPN_RUNTIME
        is AutomationEvent.EnabledNetworksChanged -> AutomationTrigger.SETTINGS
        is AutomationEvent.StabilityElapsed -> AutomationTrigger.STABILITY_ELAPSED
        is AutomationEvent.TransitionTimedOut -> AutomationTrigger.TRANSITION_TIMEOUT
        is AutomationEvent.CommandFailed -> AutomationTrigger.COMMAND_FAILED
        AutomationEvent.RetryElapsed -> AutomationTrigger.RETRY_ELAPSED
        AutomationEvent.ManualConnect -> AutomationTrigger.MANUAL_CONNECT
        AutomationEvent.ManualDisconnect -> AutomationTrigger.MANUAL_DISCONNECT
        AutomationEvent.CancelConnect -> AutomationTrigger.CANCEL_CONNECT
        is AutomationEvent.PauseAutomation -> AutomationTrigger.PAUSE
        AutomationEvent.ResumeAutomation -> AutomationTrigger.RESUME
        AutomationEvent.BootConnectRequested,
        AutomationEvent.BootCompleted,
        -> AutomationTrigger.BOOT
    }
}
