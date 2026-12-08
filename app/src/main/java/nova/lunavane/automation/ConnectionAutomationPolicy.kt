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
        state = resolveStaleTransition(state, nowMillis)
        val reduced = reduce(state, event, nowMillis)
        val (evaluated, decision) = evaluate(reduced, nowMillis)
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
            )
            is AutomationEvent.NetworkChanged -> onNetworkChanged(current, event.physical)
            is AutomationEvent.VpnAuthorizationChanged -> current.copy(vpnAuthorized = event.authorized)
            is AutomationEvent.VpnRuntimeChanged -> onRuntimeChanged(current, event.running)
            is AutomationEvent.EnabledNetworksChanged -> current.copy(
                hasEnabledNetworks = event.hasEnabledNetworks,
                // An empty set means the user does not want a session; boot intent ends.
                bootIntent = event.hasEnabledNetworks && current.bootIntent,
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
                VpnTransition.STARTING -> current.copy(
                    transition = VpnTransition.IDLE,
                    failedStartKey = current.physical.environmentKey,
                )
                VpnTransition.STOPPING -> current.copy(transition = VpnTransition.IDLE)
                VpnTransition.IDLE -> current
            }
            is AutomationEvent.CommandFailed -> when (event.transition) {
                VpnTransition.STARTING -> current.copy(
                    transition = VpnTransition.IDLE,
                    failedStartKey = current.physical.environmentKey,
                )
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
            is AutomationEvent.PauseAutomation -> current.copy(
                pause = event.pause,
                forceConnect = false,
                forceStop = false,
                bootIntent = false,
                pendingStability = null,
            )
            AutomationEvent.ResumeAutomation -> current.copy(
                pause = AutomationPause.NONE,
                pendingStability = null,
                manualOverride = null,
                failedStartKey = null,
            )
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
            )
            AutomationEvent.BootCompleted -> current.copy(
                pause = if (current.pause == AutomationPause.UNTIL_NEXT_BOOT) {
                    AutomationPause.NONE
                } else {
                    current.pause
                },
                failedStartKey = null,
            )
        }

    private fun onSettings(
        current: AutomationState,
        settings: ConnectionAutomationSettings,
    ): AutomationState {
        if (settings == current.settings) return current
        var next = current.copy(settings = settings)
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
        if (!settings.anyEnabled && !next.forceConnect) {
            next = next.copy(bootIntent = false)
        }
        return next
    }

    private fun onNetworkChanged(
        current: AutomationState,
        physical: PhysicalNetworkSnapshot,
    ): AutomationState {
        if (physical == current.physical) return current
        var next = current.copy(
            physical = physical,
            matched = if (current.settings.trustedWifiEnabled &&
                physical.active == PhysicalTransport.WIFI
            ) {
                matchTrustedWifi(physical.wifi, current.trustedProfiles)
            } else {
                null
            },
            // The physical environment changed, so a previously failed start may be
            // attempted again. Pending windows are matched by their own condition key:
            // the physical environment for connect windows, the matched rule for
            // suspend windows (so SSID/BSSID roaming does not restart them).
            failedStartKey = current.failedStartKey?.takeIf { it == physical.environmentKey },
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

    private fun recomputeMatch(current: AutomationState): AutomationState {
        if (!current.settings.trustedWifiEnabled ||
            current.physical.active != PhysicalTransport.WIFI
        ) {
            return current.copy(matched = null)
        }
        return current.copy(matched = matchTrustedWifi(current.physical.wifi, current.trustedProfiles))
    }

    private fun onRuntimeChanged(current: AutomationState, running: Boolean): AutomationState {
        if (running == current.vpnRunning) {
            // Still normalise a redundant callback so a stale transition is cleared.
            return if (running) current.copy(transition = VpnTransition.IDLE) else current
        }
        return if (running) {
            current.copy(
                vpnRunning = true,
                transition = VpnTransition.IDLE,
                forceConnect = false,
                forceStop = false,
                bootIntent = false,
                failedStartKey = null,
                // The session is running again, so no window or recovery intent is
                // outstanding; the next evaluation sees the real physical state.
                pendingStability = null,
                confirmedKey = null,
                suspension = null,
            )
        } else {
            current.copy(
                vpnRunning = false,
                transition = if (current.transition == VpnTransition.STOPPING) {
                    VpnTransition.IDLE
                } else {
                    current.transition
                },
                forceStop = false,
            )
        }
    }

    private fun onManualConnect(current: AutomationState, nowMillis: Long): AutomationState = current.copy(
        pause = AutomationPause.NONE,
        forceConnect = !current.vpnRunning,
        forceStop = false,
        bootIntent = false,
        pendingStability = null,
        failedStartKey = null,
        // Connecting by hand on a trusted network is a temporary override: the same
        // rule must not stop the session on the next evaluation.
        manualOverride = current.matched?.let { match ->
            ManualOverride(profileId = match.profileId, createdAtMillis = nowMillis)
        } ?: current.manualOverride,
    )

    private fun onManualDisconnect(current: AutomationState): AutomationState = current.copy(
        pause = AutomationPause.UNTIL_NEXT_BOOT,
        suspension = null,
        manualOverride = null,
        forceConnect = false,
        forceStop = current.vpnRunning,
        bootIntent = false,
        pendingStability = null,
        // A manual stop ends any attempt to start.
        transition = if (current.transition == VpnTransition.STARTING) {
            VpnTransition.IDLE
        } else {
            current.transition
        },
    )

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
        if (current.forceStop) {
            // A manual stop (or a paused state) while the session is still up: issue it now.
            return current.copy(
                forceStop = false,
                transition = VpnTransition.STOPPING,
                phase = AutomationPhase.PAUSED_BY_USER,
                reason = AutomationReason.USER_PAUSED,
            ) to AutomationDecision.DISCONNECT
        }
        if (current.transition == VpnTransition.STOPPING) {
            // Keep the phase that explains why this stop was issued; the command is
            // still in flight, so no new decision is made.
            val stoppingPhase = when {
                current.suspension?.recoveryIntent == true -> AutomationPhase.SUSPENDED_BY_TRUSTED_WIFI
                current.pausedByUser -> AutomationPhase.PAUSED_BY_USER
                else -> AutomationPhase.CONNECTED
            }
            return current.copy(
                phase = stoppingPhase,
                reason = AutomationReason.COMMAND_IN_FLIGHT,
            ) to AutomationDecision.NONE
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
        if (current.transition == VpnTransition.STARTING) {
            return current.copy(
                phase = AutomationPhase.CONNECTING,
                reason = AutomationReason.COMMAND_IN_FLIGHT,
            ) to AutomationDecision.NONE
        }
        if (current.forceStop) {
            return current.copy(
                phase = AutomationPhase.PAUSED_BY_USER,
                reason = AutomationReason.USER_PAUSED,
            ) to AutomationDecision.DISCONNECT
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
                    suspension = current.suspension?.takeIf { it.recoveryIntent },
                ) to AutomationDecision.NONE
                !current.physical.hasAnyNetwork && featureActive -> current.copy(
                    phase = AutomationPhase.WAITING_FOR_NETWORK,
                    reason = AutomationReason.NO_NETWORK,
                ) to AutomationDecision.WAIT_FOR_NETWORK
                else -> current.copy(
                    phase = AutomationPhase.IDLE,
                    reason = AutomationReason.NOTHING_TO_DO,
                ) to AutomationDecision.NONE
            }
        }
        if (!current.vpnAuthorized) {
            return current.copy(
                phase = AutomationPhase.WAITING_FOR_PERMISSION,
                reason = AutomationReason.VPN_NOT_AUTHORIZED,
            ) to AutomationDecision.WAIT_FOR_PERMISSION
        }
        if (current.failedStartKey != null && current.failedStartKey == current.physical.environmentKey) {
            return current.copy(
                phase = AutomationPhase.IDLE,
                reason = AutomationReason.START_BACKOFF,
            ) to AutomationDecision.NONE
        }
        return startDecision(current, nowMillis, reason) { it.copy(bootIntent = false) }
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
    ): String? {
        if (!current.settings.trustedWifiEnabled ||
            physical.active != PhysicalTransport.WIFI
        ) {
            return null
        }
        return matchTrustedWifi(physical.wifi, current.trustedProfiles)
            ?.let(::suspendConditionKey)
    }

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
        return onStart(
            current.copy(
                pendingStability = null,
                confirmedKey = null,
                transition = VpnTransition.STARTING,
                connectNotBeforeMillis = nowMillis + timing.connectCooldownMillis,
                phase = AutomationPhase.CONNECTING,
                reason = reason,
            ),
            // The session is being restored, so the recovery intent is consumed.
        ).copy(
            suspension = if (current.recoveryPending) null else current.suspension,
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
            VpnTransition.STARTING -> current.copy(
                transition = VpnTransition.IDLE,
                failedStartKey = current.physical.environmentKey,
            )
            VpnTransition.STOPPING -> current.copy(transition = VpnTransition.IDLE)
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
        AutomationEvent.ManualConnect -> AutomationTrigger.MANUAL_CONNECT
        AutomationEvent.ManualDisconnect -> AutomationTrigger.MANUAL_DISCONNECT
        is AutomationEvent.PauseAutomation -> AutomationTrigger.PAUSE
        AutomationEvent.ResumeAutomation -> AutomationTrigger.RESUME
        AutomationEvent.BootConnectRequested,
        AutomationEvent.BootCompleted,
        -> AutomationTrigger.BOOT
    }
}
