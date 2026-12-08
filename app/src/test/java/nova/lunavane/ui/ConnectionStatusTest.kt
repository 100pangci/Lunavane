package nova.lunavane.ui

import nova.lunavane.NetworkRuntimeUiState
import nova.lunavane.NodeState
import nova.lunavane.TunnelUiState
import nova.lunavane.VirtualNetworkState
import nova.lunavane.needsConnectionRetry
import nova.lunavane.vpn.NetworkRecoveryPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionStatusTest {
    @Test
    fun `inactive tunnel is disconnected`() {
        assertEquals(ConnectionStatus.DISCONNECTED, deriveConnectionStatus(TunnelUiState()))
    }

    @Test
    fun `inactive tunnel with last error is error`() {
        val state = TunnelUiState(lastError = "Core initialization failed")
        assertEquals(ConnectionStatus.ERROR, deriveConnectionStatus(state))
    }

    @Test
    fun `active tunnel alone is not connected`() {
        val state = TunnelUiState(tunnelActive = true, nodeState = NodeState.STARTING)
        assertEquals(ConnectionStatus.CONNECTING, deriveConnectionStatus(state))
    }

    @Test
    fun `joining network is connecting`() {
        val state = TunnelUiState(
            tunnelActive = true,
            nodeState = NodeState.READY,
            networkState = VirtualNetworkState.JOINING,
            recoveryPhase = NetworkRecoveryPhase.READY,
        )
        assertEquals(ConnectionStatus.CONNECTING, deriveConnectionStatus(state))
    }

    @Test
    fun `pending network waits for authorization`() {
        val state = TunnelUiState(
            tunnelActive = true,
            nodeReady = true,
            nodeState = NodeState.READY,
            networkState = VirtualNetworkState.PENDING,
            recoveryPhase = NetworkRecoveryPhase.READY,
        )
        assertEquals(ConnectionStatus.WAITING_FOR_AUTHORIZATION, deriveConnectionStatus(state))
    }

    @Test
    fun `authorized network with ready transport is connected`() {
        val state = authorizedState()
        assertEquals(ConnectionStatus.CONNECTED, deriveConnectionStatus(state))
    }

    @Test
    fun `user network switch remains switching until the target transport is ready`() {
        val switching = authorizedState().copy(
            switchingNetwork = true,
            switchingToNetworkId = "bbbbbbbbbbbbbbbb",
            recoveryPhase = NetworkRecoveryPhase.RECOVERING,
        )

        assertEquals(ConnectionStatus.SWITCHING_NETWORK, deriveConnectionStatus(switching))
        assertEquals(
            ConnectionStatus.RECOVERING,
            deriveConnectionStatus(switching.copy(switchingNetwork = false, switchingToNetworkId = "")),
        )
        assertEquals(
            ConnectionStatus.CONNECTED,
            deriveConnectionStatus(
                switching.copy(
                    switchingNetwork = false,
                    switchingToNetworkId = "",
                    recoveryPhase = NetworkRecoveryPhase.READY,
                ),
            ),
        )
    }

    @Test
    fun `switching is visible while the old session is being stopped`() {
        assertEquals(
            ConnectionStatus.SWITCHING_NETWORK,
            deriveConnectionStatus(TunnelUiState(switchingNetwork = true)),
        )
    }

    @Test
    fun `authorized network during switch reports switching`() {
        val state = authorizedState(recoveryPhase = NetworkRecoveryPhase.SWITCHING)
        assertEquals(ConnectionStatus.SWITCHING_NETWORK, deriveConnectionStatus(state))
    }

    @Test
    fun `authorized network during recovery reports recovering`() {
        val state = authorizedState(recoveryPhase = NetworkRecoveryPhase.RECOVERING)
        assertEquals(ConnectionStatus.RECOVERING, deriveConnectionStatus(state))
        assertEquals(
            ConnectionStatus.RECOVERING,
            deriveConnectionStatus(authorizedState(recoveryPhase = NetworkRecoveryPhase.RETRY_WAIT)),
        )
    }

    @Test
    fun `exhausted recovery is recovery failure`() {
        val state = authorizedState(recoveryPhase = NetworkRecoveryPhase.EXHAUSTED)
        assertEquals(ConnectionStatus.RECOVERY_FAILED, deriveConnectionStatus(state))
    }

    @Test
    fun `fatal network states are errors`() {
        for (networkState in listOf(
            VirtualNetworkState.ACCESS_DENIED,
            VirtualNetworkState.NOT_FOUND,
            VirtualNetworkState.PORT_ERROR,
            VirtualNetworkState.CLIENT_TOO_OLD,
            VirtualNetworkState.AUTH_REQUIRED,
            VirtualNetworkState.JOIN_FAILED,
            VirtualNetworkState.CONFIG_ERROR,
        )) {
            assertEquals(
                networkState.name,
                ConnectionStatus.ERROR,
                deriveConnectionStatus(authorizedState().copy(networkState = networkState)),
            )
        }
    }

    @Test
    fun `failed node is error`() {
        val state = authorizedState().copy(nodeState = NodeState.FAILED)
        assertEquals(ConnectionStatus.ERROR, deriveConnectionStatus(state))
    }

    @Test
    fun `degraded or offline status while transport is ready reports recovering`() {
        assertEquals(
            ConnectionStatus.RECOVERING,
            deriveConnectionStatus(authorizedState().copy(status = "Degraded")),
        )
        assertEquals(
            ConnectionStatus.RECOVERING,
            deriveConnectionStatus(authorizedState().copy(status = "Offline")),
        )
    }

    @Test
    fun `unhealthy active sessions allow a connection retry`() {
        assertTrue(authorizedState(recoveryPhase = NetworkRecoveryPhase.EXHAUSTED).needsConnectionRetry())
        assertTrue(authorizedState().copy(networkState = VirtualNetworkState.JOIN_FAILED).needsConnectionRetry())
        assertFalse(authorizedState().needsConnectionRetry())
    }

    @Test
    fun `multi network session with an installed target is connected`() {
        val state = multiNetworkState(
            runtime("aaaaaaaaaaaaaaaa"),
            runtime("bbbbbbbbbbbbbbbb", VirtualNetworkState.JOINING, installed = false),
        )

        assertTrue(state.usesMultiNetworkRuntime())
        assertEquals(ConnectionStatus.CONNECTED, deriveConnectionStatus(state))
    }

    @Test
    fun `multi network pending target waits for authorization`() {
        val state = multiNetworkState(
            runtime("aaaaaaaaaaaaaaaa", VirtualNetworkState.PENDING, installed = false),
            runtime("bbbbbbbbbbbbbbbb", VirtualNetworkState.JOINING, installed = false),
        )

        assertEquals(ConnectionStatus.WAITING_FOR_AUTHORIZATION, deriveConnectionStatus(state))
    }

    @Test
    fun `one healthy network hides another target failure`() {
        val state = multiNetworkState(
            runtime("aaaaaaaaaaaaaaaa"),
            runtime("bbbbbbbbbbbbbbbb", VirtualNetworkState.JOIN_FAILED, installed = false),
        )

        assertEquals(ConnectionStatus.CONNECTED, deriveConnectionStatus(state))
        assertEquals(1, state.failedNetworkCount)
    }

    @Test
    fun `all target network failures are a connection error`() {
        val state = multiNetworkState(
            runtime("aaaaaaaaaaaaaaaa", VirtualNetworkState.JOIN_FAILED, installed = false),
            runtime("bbbbbbbbbbbbbbbb", VirtualNetworkState.NOT_FOUND, installed = false),
        )

        assertEquals(ConnectionStatus.ERROR, deriveConnectionStatus(state))
    }

    @Test
    fun `authorized but uninstalled network with an error is a failure`() {
        val state = multiNetworkState(
            runtime("aaaaaaaaaaaaaaaa", installed = false).copy(error = "TUN install failed"),
        )

        assertEquals(ConnectionStatus.ERROR, deriveConnectionStatus(state))
    }

    @Test
    fun `multi network recovery failure overrides per network state`() {
        val state = multiNetworkState(
            runtime("aaaaaaaaaaaaaaaa"),
            recoveryPhase = NetworkRecoveryPhase.EXHAUSTED,
        )

        assertEquals(ConnectionStatus.RECOVERY_FAILED, deriveConnectionStatus(state))
    }

    @Test
    fun `multi network underlay rebuild reports recovering`() {
        val state = multiNetworkState(
            runtime("aaaaaaaaaaaaaaaa"),
            rebuildingUnderlay = true,
        )

        assertEquals(ConnectionStatus.RECOVERING, deriveConnectionStatus(state))
    }

    @Test
    fun `multi network without targets while active is connecting`() {
        val state = TunnelUiState(
            tunnelActive = true,
            recoveryPhase = NetworkRecoveryPhase.READY,
            networks = mapOf("aaaaaaaaaaaaaaaa" to runtime("aaaaaaaaaaaaaaaa")),
        )

        assertEquals(ConnectionStatus.CONNECTING, deriveConnectionStatus(state))
    }

    @Test
    fun `global error wins over connected target networks`() {
        val state = multiNetworkState(runtime("aaaaaaaaaaaaaaaa")).copy(lastError = "Core failed")

        assertEquals(ConnectionStatus.ERROR, deriveConnectionStatus(state))
    }

    @Test
    fun `a failed configuration keeps the session an error even while a target is installed`() {
        // The old TUN can still carry some traffic under the fail-closed filter; the
        // UI must not present that as a healthy connection.
        val state = multiNetworkState(runtime("aaaaaaaaaaaaaaaa")).copy(
            status = "Configuration error",
            lastError = "Route exclusions exceed the Android route limit",
        )

        assertEquals(ConnectionStatus.ERROR, deriveConnectionStatus(state))
    }

    @Test
    fun `a failed configuration on the legacy path is an error`() {
        val state = authorizedState().copy(status = "Configuration error")

        assertEquals(ConnectionStatus.ERROR, deriveConnectionStatus(state))
    }

    private fun authorizedState(
        recoveryPhase: NetworkRecoveryPhase = NetworkRecoveryPhase.READY,
    ): TunnelUiState = TunnelUiState(
        status = "Connected",
        tunnelActive = true,
        nodeReady = true,
        nodeState = NodeState.READY,
        networkState = VirtualNetworkState.AUTHORIZED,
        recoveryPhase = recoveryPhase,
    )

    private fun runtime(
        networkId: String,
        state: VirtualNetworkState = VirtualNetworkState.AUTHORIZED,
        installed: Boolean = state == VirtualNetworkState.AUTHORIZED,
    ): NetworkRuntimeUiState = NetworkRuntimeUiState(
        networkId = networkId,
        state = state,
        installed = installed,
    )

    private fun multiNetworkState(
        vararg runtimes: NetworkRuntimeUiState,
        recoveryPhase: NetworkRecoveryPhase = NetworkRecoveryPhase.READY,
        rebuildingUnderlay: Boolean = false,
    ): TunnelUiState = TunnelUiState(
        status = "Connected",
        tunnelActive = true,
        nodeReady = true,
        nodeState = NodeState.READY,
        recoveryPhase = recoveryPhase,
        rebuildingUnderlay = rebuildingUnderlay,
        targetNetworkIds = runtimes.map(NetworkRuntimeUiState::networkId).toSet(),
        networks = runtimes.associateBy(NetworkRuntimeUiState::networkId),
    )
}
