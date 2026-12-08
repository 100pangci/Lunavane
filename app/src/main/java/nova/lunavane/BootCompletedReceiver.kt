package nova.lunavane

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import nova.lunavane.automation.ConnectionAutomationRuntime
import nova.lunavane.automation.ConnectionAutomationStore
import nova.lunavane.vpn.ZeroTierVpnService

internal class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val settings = BootStartupStore.read(context)
        val enabledNetworkCount = if (settings.autoConnectOnBoot) {
            NetworkProfileStore.read(context).enabledNetworkIds.size
        } else {
            0
        }
        val bootId = BootStartupStore.currentBootId(context)
        val permissionGranted = if (settings.autoConnectOnBoot && enabledNetworkCount > 0) {
            runCatching { VpnService.prepare(context) == null }.getOrDefault(false)
        } else {
            false
        }
        val decision = decideBootStartup(
            bootId = bootId,
            settings = settings,
            enabledNetworkCount = enabledNetworkCount,
            vpnAuthorized = permissionGranted,
            lastHandledBootId = BootStartupStore.lastHandledBootId(context),
            suppressedBootId = BootStartupStore.suppressedBootId(context),
        )
        if (decision == BootStartupDecision.IGNORE || decision == BootStartupDecision.ALREADY_HANDLED) return
        if (!BootStartupStore.claimBoot(context, bootId)) return

        // Boot handling is part of the unified connection policy: the automation
        // controller owns the single network listener and decides whether the VPN is
        // started now, held while a trusted network is active, or left alone.
        val autoConnectRequested = settings.autoConnectOnBoot &&
            BootStartupStore.suppressedBootId(context) != bootId
        ConnectionAutomationRuntime.ensureStarted(context).onBoot(autoConnectRequested)

        when (decision) {
            BootStartupDecision.IGNORE,
            BootStartupDecision.ALREADY_HANDLED -> Unit
            BootStartupDecision.SUPPRESSED_AFTER_MANUAL_STOP -> BootStartupStore.saveNotice(context, null)
            BootStartupDecision.START_ONLY -> postNotice(context, BootStartupNotice.READY)
            BootStartupDecision.NO_ENABLED_NETWORKS -> postNotice(context, BootStartupNotice.NO_ENABLED_NETWORKS)
            BootStartupDecision.REQUEST_VPN_AUTHORIZATION ->
                postNotice(context, BootStartupNotice.AUTHORIZATION_REQUIRED)
            BootStartupDecision.CONNECT -> {
                BootStartupStore.saveNotice(context, null)
                // With connection automation enabled the controller already received
                // the boot intent above and decides through one policy, including a
                // trusted Wi-Fi hold. With both automation features off, the existing
                // boot path is kept.
                val automation = ConnectionAutomationStore.read(context)
                if (!automation.settings.anyEnabled) {
                    val serviceIntent = Intent(context, ZeroTierVpnService::class.java)
                        .setAction(ZeroTierVpnService.ACTION_CONNECT)
                        .putExtra(ZeroTierVpnService.EXTRA_BOOT_AUTOCONNECT, true)
                    runCatching {
                        ContextCompat.startForegroundService(context, serviceIntent)
                    }.onFailure {
                        postNotice(context, BootStartupNotice.START_FAILED)
                    }
                }
            }
        }
    }

    private fun postNotice(context: Context, notice: BootStartupNotice) {
        BootStartupStore.saveNotice(context, notice)
        val manager = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.boot_notification_channel_name),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
        }
        val activityIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            NOTICE_REQUEST_CODE + notice.ordinal,
            activityIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val (title, body) = when (notice) {
            BootStartupNotice.READY -> R.string.boot_notice_ready_title to R.string.boot_notice_ready_body
            BootStartupNotice.AUTHORIZATION_REQUIRED ->
                R.string.boot_notice_authorization_title to R.string.boot_notice_authorization_body
            BootStartupNotice.NO_ENABLED_NETWORKS ->
                R.string.boot_notice_no_networks_title to R.string.boot_notice_no_networks_body
            BootStartupNotice.START_FAILED ->
                R.string.boot_notice_start_failed_title to R.string.boot_notice_start_failed_body
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(title))
            .setContentText(context.getString(body))
            .setStyle(NotificationCompat.BigTextStyle().bigText(context.getString(body)))
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID + notice.ordinal, notification) }
    }

    private companion object {
        const val CHANNEL_ID = "boot_startup"
        const val NOTIFICATION_ID = 100
        const val NOTICE_REQUEST_CODE = 100
    }
}
