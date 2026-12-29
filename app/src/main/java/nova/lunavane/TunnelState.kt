package nova.lunavane

import nova.lunavane.vpn.ApplicationRoutingResolution
import nova.lunavane.vpn.NetworkRecoveryPhase
import nova.lunavane.vpn.PeerInfo
import nova.lunavane.vpn.RoutingConflict
import nova.lunavane.vpn.UnderlayTransport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal enum class NodeState {
    IDLE,
    STARTING,
    READY,
    FAILED,
}

internal enum class VirtualNetworkState {
    IDLE,
    JOINING,
    AUTHORIZED,
    PENDING,
    ACCESS_DENIED,
    NOT_FOUND,
    PORT_ERROR,
    CLIENT_TOO_OLD,
    AUTH_REQUIRED,
    JOIN_FAILED,
    LEFT,
    CONFIG_ERROR,
    LEAVING,
    LEAVE_FAILED,
}

internal val VirtualNetworkState.isNetworkFailure: Boolean
    get() = when (this) {
        VirtualNetworkState.NOT_FOUND, VirtualNetworkState.PORT_ERROR,
        VirtualNetworkState.CLIENT_TOO_OLD, VirtualNetworkState.JOIN_FAILED,
        VirtualNetworkState.CONFIG_ERROR, VirtualNetworkState.LEAVE_FAILED -> true
        else -> false
    }

internal data class NetworkRuntimeUiState(
    val networkId: String,
    val state: VirtualNetworkState = VirtualNetworkState.JOINING,
    val name: String = "",
    val assignedAddresses: List<String> = emptyList(),
    val activeRoutes: List<String> = emptyList(),
    val dnsServers: List<String> = emptyList(),
    val dnsDomain: String = "",
    val mtu: Int? = null,
    val installed: Boolean = false,
    val error: String? = null,
    val installedAddresses: List<String> = emptyList(),
    val offeredRoutes: List<String> = emptyList(),
) {
    val isFailed: Boolean get() = state.isNetworkFailure ||
        (state == VirtualNetworkState.AUTHORIZED && !installed && error != null)
}

internal enum class MoonOperationType {
    ORBIT,
    DEORBIT,
    LOCAL_REMOVE,
    RESTORE,
}

internal enum class MoonOperationOutcome {
    ACCEPTED,
    ACCEPTED_NOT_SAVED,
    PARTIAL,
    REJECTED,
    UNAVAILABLE,
    INVALID_INPUT,
    FILE_REMAINS,
    FILE_STATUS_UNKNOWN,
    RECORD_REMOVE_FAILED,
    SAVED_PENDING,
    SAVE_FAILED,
    LOCAL_REMOVED,
    LOCAL_REMOVE_FAILED,
}

/**
 * Structured result of the most recent Moon operation. The raw [TunnelUiState.moonMessage]
 * remains available for diagnostics, while this value lets the UI localize the outcome
 * without parsing service-generated text.
 */
internal data class MoonOperation(
    val type: MoonOperationType,
    val outcome: MoonOperationOutcome,
    val worldId: String = "",
    val seed: String = "",
    val succeeded: Int = 0,
    val failed: Int = 0,
    val coreCode: Int? = null,
)

internal data class TunnelUiState(
    val status: String = "Disconnected",
    val detail: String = "",
    val tunnelActive: Boolean = false,
    val nodeReady: Boolean = false,
    val nodeAddress: String = "",
    val networkId: String = "",
    val networkName: String = "",
    val switchingNetwork: Boolean = false,
    val switchingToNetworkId: String = "",
    val coreStopComplete: Boolean = true,
    val sessionStopGeneration: Long = 0L,
    val sessionStopCompletedGeneration: Long = 0L,
    val sessionStopCompletedRequestId: Long = 0L,
    val connectRequestId: Long = 0L,
    /** Last CONNECT request whose in-flight session was really terminated. */
    val stoppedConnectRequestId: Long = 0L,
    /**
     * Terminal failure of a CONNECT/SYNC/DISCONNECT request. The pending UI action
     * matches both the request id and [operationFailureKind]; a stale result can
     * therefore never finish a newer request.
     */
    val operationFailureRequestId: Long = 0L,
    val operationFailureKind: String? = null,
    val operationFailureMessage: String? = null,
    val assignedAddresses: List<String> = emptyList(),
    val activeRoutes: List<String> = emptyList(),
    val dnsServers: List<String> = emptyList(),
    val dnsDomain: String = "",
    val moonSeeds: List<MoonSeed> = emptyList(),
    val importedMoonIds: Set<String> = emptySet(),
    val moonMessage: String = "",
    val infrastructureMessage: String = "",
    val worldRevision: Long = 0,
    val moonOperation: MoonOperation? = null,
    val peers: List<PeerInfo> = emptyList(),
    val peersQueried: Boolean = false,
    val nodeState: NodeState = NodeState.IDLE,
    val networkState: VirtualNetworkState = VirtualNetworkState.IDLE,
    val recoveryPhase: NetworkRecoveryPhase = NetworkRecoveryPhase.WAITING_FOR_NETWORK,
    val recoveryPhaseSequence: Long = 0L,
    val underlayTransport: UnderlayTransport? = null,
    val lastError: String? = null,
    val targetNetworkIds: Set<String> = emptySet(),
    val networks: Map<String, NetworkRuntimeUiState> = emptyMap(),
    val routeConflicts: List<RoutingConflict> = emptyList(),
    val networkSyncRequestId: Long = 0L,
    val rebuildingUnderlay: Boolean = false,
    val tunMtu: Int? = null,
    val tunConfigurationError: String? = null,
    val applicationRouting: ApplicationRoutingResolution? = null,
    val installedTunRoutes: List<String> = emptyList(),
    val excludedTunRoutes: List<String> = emptyList(),
    val dnsPolicyMode: String = "AUTOMATIC",
    val dnsTransport: String? = null,
    /** Set when an automation stop was requested by trusted Wi-Fi, kept for diagnostics. */
    val automationSuspendedProfile: String = "",
    /** Set when the last session ended because automation asked it to. */
    val automationStoppedSession: Boolean = false,
) {
    val connectedNetworkCount: Int
        get() = if (tunnelActive && !rebuildingUnderlay && recoveryPhase == NetworkRecoveryPhase.READY &&
            status != "Offline" && status != "Tunnel error"
        ) networks.values.count { it.installed && it.state == VirtualNetworkState.AUTHORIZED } else 0
    val waitingNetworkCount: Int
        get() = targetNetworkIds.count { id ->
            when (networks[id]?.state) {
                null, VirtualNetworkState.IDLE, VirtualNetworkState.JOINING, VirtualNetworkState.PENDING,
                VirtualNetworkState.ACCESS_DENIED, VirtualNetworkState.AUTH_REQUIRED -> true
                else -> false
            }
        }
    val failedNetworkCount: Int get() = networks.values.count { it.isFailed }
}

/**
 * Merges one terminal CONNECT/SYNC/DISCONNECT result into the UI state.
 *
 * The request id, kind and message are written as a single unit. A late result for
 * an older request is ignored entirely instead of overwriting the kind/message of a
 * newer result, which would attach one request's error to another request's id.
 * Results with no caller-visible request id (automation commands) are not recorded.
 */
internal fun TunnelUiState.withOperationFailure(
    requestId: Long,
    kind: String,
    message: String,
): TunnelUiState {
    if (requestId <= 0L || requestId < operationFailureRequestId) return this
    return copy(
        operationFailureRequestId = requestId,
        operationFailureKind = kind,
        operationFailureMessage = message,
        lastError = if (kind == "CONNECT") message else lastError,
    )
}

/**
 * True when the recorded terminal failure belongs to this exact request. Request
 * ids are globally unique and monotonic, so a failure from any other request —
 * including a newer one — must never finish this pending action.
 */
internal fun TunnelUiState.operationFailureMatches(requestId: Long, kind: String): Boolean =
    requestId > 0L && operationFailureRequestId == requestId && operationFailureKind == kind

internal object TunnelState {
    private val mutableState = MutableStateFlow(TunnelUiState())
    val state = mutableState.asStateFlow()

    fun update(transform: (TunnelUiState) -> TunnelUiState) = mutableState.update(transform)

    fun clearError() = mutableState.update { it.copy(lastError = null) }

    fun reset(preserveSwitchingNetwork: Boolean = false) {
        mutableState.update { current ->
            TunnelUiState(
                moonSeeds = current.moonSeeds,
                importedMoonIds = current.importedMoonIds,
                moonMessage = current.moonMessage,
                infrastructureMessage = current.infrastructureMessage,
                worldRevision = current.worldRevision,
                moonOperation = current.moonOperation,
                switchingNetwork = preserveSwitchingNetwork && current.switchingNetwork,
                switchingToNetworkId = if (preserveSwitchingNetwork) current.switchingToNetworkId else "",
                coreStopComplete = current.coreStopComplete,
                sessionStopGeneration = current.sessionStopGeneration,
                sessionStopCompletedGeneration = current.sessionStopCompletedGeneration,
                sessionStopCompletedRequestId = current.sessionStopCompletedRequestId,
                connectRequestId = current.connectRequestId,
                stoppedConnectRequestId = current.stoppedConnectRequestId,
                operationFailureRequestId = current.operationFailureRequestId,
                operationFailureKind = current.operationFailureKind,
                operationFailureMessage = current.operationFailureMessage,
                networkSyncRequestId = current.networkSyncRequestId,
                lastError = current.lastError,
            )
        }
    }
}
