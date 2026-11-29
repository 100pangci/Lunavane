package nova.lunavane.ui

import nova.lunavane.NodeState
import nova.lunavane.TunnelUiState
import nova.lunavane.VirtualNetworkState
import nova.lunavane.hasConnectionError
import nova.lunavane.vpn.NetworkRecoveryPhase

internal enum class ConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    WAITING_FOR_AUTHORIZATION,
    CONNECTED,
    SWITCHING_NETWORK,
    RECOVERING,
    RECOVERY_FAILED,
    ERROR,
}

/** True once the service reports per-network runtime state. */
internal fun TunnelUiState.usesMultiNetworkRuntime(): Boolean =
    targetNetworkIds.isNotEmpty() || networks.isNotEmpty()

/**
 * Derives the user-visible connection state from the service state.
 *
 * With per-network runtime data, a session counts as connected when at least one
 * target network is authorized and installed in the TUN; a failing member does not
 * hide the others, and the session is only an error when no target network can
 * connect. Without that data the legacy single-network mapping is kept so existing
 * callers and tests still work.
 */
internal fun deriveConnectionStatus(state: TunnelUiState): ConnectionStatus {
    if (!state.usesMultiNetworkRuntime()) return deriveLegacyConnectionStatus(state)
    return deriveMultiNetworkConnectionStatus(state)
}

private fun deriveLegacyConnectionStatus(state: TunnelUiState): ConnectionStatus {
    if (state.hasConnectionError()) return ConnectionStatus.ERROR
    if (state.tunnelActive && state.recoveryPhase == NetworkRecoveryPhase.EXHAUSTED) {
        return ConnectionStatus.RECOVERY_FAILED
    }
    if (state.switchingNetwork) return ConnectionStatus.SWITCHING_NETWORK
    if (!state.tunnelActive) return ConnectionStatus.DISCONNECTED
    if (state.networkState == VirtualNetworkState.PENDING) {
        return ConnectionStatus.WAITING_FOR_AUTHORIZATION
    }
    if (state.networkState != VirtualNetworkState.AUTHORIZED) {
        return ConnectionStatus.CONNECTING
    }
    return when (state.recoveryPhase) {
        NetworkRecoveryPhase.SWITCHING -> ConnectionStatus.SWITCHING_NETWORK
        NetworkRecoveryPhase.RECOVERING,
        NetworkRecoveryPhase.RETRY_WAIT,
        NetworkRecoveryPhase.WAITING_FOR_NETWORK,
        -> ConnectionStatus.RECOVERING
        NetworkRecoveryPhase.EXHAUSTED -> ConnectionStatus.RECOVERY_FAILED
        NetworkRecoveryPhase.READY,
        NetworkRecoveryPhase.STOPPED,
        -> if (state.status == "Degraded" || state.status == "Offline") {
            ConnectionStatus.RECOVERING
        } else {
            ConnectionStatus.CONNECTED
        }
    }
}

private fun deriveMultiNetworkConnectionStatus(state: TunnelUiState): ConnectionStatus {
    if (state.hasGlobalConnectionError()) return ConnectionStatus.ERROR
    if (state.tunnelActive && state.recoveryPhase == NetworkRecoveryPhase.EXHAUSTED) {
        return ConnectionStatus.RECOVERY_FAILED
    }
    if (state.switchingNetwork) return ConnectionStatus.SWITCHING_NETWORK
    if (!state.tunnelActive) return ConnectionStatus.DISCONNECTED
    if (state.targetNetworkIds.isEmpty()) return ConnectionStatus.CONNECTING
    if (state.rebuildingUnderlay) return ConnectionStatus.RECOVERING
    when (state.recoveryPhase) {
        NetworkRecoveryPhase.SWITCHING -> return ConnectionStatus.SWITCHING_NETWORK
        NetworkRecoveryPhase.RECOVERING,
        NetworkRecoveryPhase.RETRY_WAIT,
        NetworkRecoveryPhase.WAITING_FOR_NETWORK,
        -> return ConnectionStatus.RECOVERING
        NetworkRecoveryPhase.EXHAUSTED -> return ConnectionStatus.RECOVERY_FAILED
        NetworkRecoveryPhase.READY,
        NetworkRecoveryPhase.STOPPED,
        -> Unit
    }
    if (state.status == "Degraded" || state.status == "Offline") return ConnectionStatus.RECOVERING

    val targetStates = state.targetNetworkIds.map { id ->
        state.networks[id]?.state ?: VirtualNetworkState.IDLE
    }
    // Use the service-derived count so partial sessions agree across the UI.
    if (state.connectedNetworkCount > 0) return ConnectionStatus.CONNECTED
    if (targetStates.any {
            it == VirtualNetworkState.PENDING ||
                it == VirtualNetworkState.ACCESS_DENIED ||
                it == VirtualNetworkState.AUTH_REQUIRED
        }
    ) {
        return ConnectionStatus.WAITING_FOR_AUTHORIZATION
    }
    val targetRuntimes = state.targetNetworkIds.map { id -> state.networks[id] }
    if (targetRuntimes.all { runtime -> runtime != null && runtime.isFailed }) {
        return ConnectionStatus.ERROR
    }
    return ConnectionStatus.CONNECTING
}

private val multiNetworkFailureStatuses = setOf("Failed", "Tunnel error", "Configuration error")

/**
 * Per-network failures stay local to their network; only service-wide failures make
 * the whole session an error.
 */
private fun TunnelUiState.hasGlobalConnectionError(): Boolean =
    lastError != null ||
        status in multiNetworkFailureStatuses ||
        (tunnelActive && nodeState == NodeState.FAILED)

internal val ConnectionStatus.isBusy: Boolean
    get() = this == ConnectionStatus.CONNECTING ||
        this == ConnectionStatus.WAITING_FOR_AUTHORIZATION ||
        this == ConnectionStatus.SWITCHING_NETWORK ||
        this == ConnectionStatus.RECOVERING

internal val ConnectionStatus.isFailure: Boolean
    get() = this == ConnectionStatus.ERROR || this == ConnectionStatus.RECOVERY_FAILED
