package nova.lunavane.automation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import nova.lunavane.DiagnosticLog

/**
 * Manual disconnect entry for surfaces that cannot touch the controller directly,
 * currently the VPN notification's "Disconnect" action.
 *
 * The notification is a `PendingIntent` owned by [nova.lunavane.vpn.ZeroTierVpnService],
 * but a stop sent straight to that service would bypass the automation policy: the
 * session would end while a mobile-data auto-connect stayed armed and could raise it
 * again moments later. Routing the action through [ConnectionAutomationController]
 * `manualDisconnect()` applies the same `UNTIL_NEXT_BOOT` pause as the home screen,
 * so every entry point has identical manual-stop semantics.
 *
 * The receiver is not exported: only this app's notification can send it.
 */
internal class AutomationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            ACTION_MANUAL_DISCONNECT -> {
                DiagnosticLog.append("Manual disconnect requested from the VPN notification")
                ConnectionAutomationRuntime.ensureStarted(context).manualDisconnect()
            }
        }
    }

    companion object {
        const val ACTION_MANUAL_DISCONNECT = "nova.lunavane.automation.MANUAL_DISCONNECT"
    }
}
