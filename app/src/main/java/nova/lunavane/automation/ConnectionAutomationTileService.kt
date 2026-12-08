package nova.lunavane.automation

import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import nova.lunavane.MainActivity
import nova.lunavane.R
import nova.lunavane.TunnelState

/**
 * Quick Settings tile for the connection automation and the manual session.
 *
 * The tile never keeps its own connection state: it mirrors the automation phase
 * (trusted-Wi-Fi suspension included) and sends manual commands through the same
 * serialized controller the rest of the app uses. When Android VPN authorization
 * is missing, tapping opens Lunavane's authorization flow instead of attempting a
 * background start that the platform would refuse.
 */
internal class ConnectionAutomationTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var controller: ConnectionAutomationController? = null

    override fun onStartListening() {
        super.onStartListening()
        val active = ConnectionAutomationRuntime.ensureStarted(this)
        controller = active
        scope.launch {
            active.state.collectLatest { state -> render(state) }
        }
    }

    override fun onStopListening() {
        scope.coroutineContext.cancelChildren()
        controller = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        val active = ConnectionAutomationRuntime.ensureStarted(this)
        val state = active.currentState
        when {
            !vpnAuthorized() -> openApp()
            vpnRunning() -> active.manualDisconnect()
            else -> active.manualConnect()
        }.also {
            render(active.currentState)
        }
    }

    private fun vpnRunning(): Boolean = TunnelState.state.value.tunnelActive

    private fun vpnAuthorized(): Boolean = runCatching { VpnService.prepare(this) == null }
        .getOrDefault(false)

    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pending = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(pending)
        } else {
            // Deprecated on API 34+, which is handled above; still the supported
            // overload on older releases.
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }

    private fun render(state: AutomationState) {
        val tile = qsTile ?: return
        val running = TunnelState.state.value.tunnelActive
        val subtitle = when {
            !vpnAuthorized() -> getString(R.string.tile_subtitle_authorization)
            state.pausedByUser -> getString(R.string.tile_subtitle_paused)
            state.phase == AutomationPhase.SUSPENDED_BY_TRUSTED_WIFI ->
                getString(R.string.tile_subtitle_trusted_wifi)
            state.phase == AutomationPhase.WAITING_FOR_NETWORK ->
                getString(R.string.tile_subtitle_waiting_network)
            running -> getString(R.string.tile_subtitle_connected)
            else -> getString(R.string.tile_subtitle_disconnected)
        }
        // Tile#setSubtitle exists from Android 10; on older releases the label alone
        // carries the state and every action still goes through the controller.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = subtitle
        } else {
            tile.label = if (running) {
                getString(R.string.tile_label_state_connected)
            } else {
                getString(R.string.tile_label_state_disconnected)
            }
        }
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }
}
