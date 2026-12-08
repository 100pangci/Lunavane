package nova.lunavane.automation

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import nova.lunavane.DiagnosticLog
import nova.lunavane.MainActivity
import nova.lunavane.R
import nova.lunavane.TunnelState

/**
 * Keeps exactly one physical-network listener alive while connection automation
 * needs to observe the network without a VPN session.
 *
 * This service owns no Core, TUN or UDP socket. It exists because a trusted-Wi-Fi
 * suspension stops the VPN foreground service, and Android would otherwise stop
 * scheduling network callbacks for the process. It is a `specialUse` foreground
 * service with a visible notification and pause/resume/stop actions, running only
 * while [AutomationState.requiresMonitor] is true and stopped as soon as that
 * becomes false.
 *
 * A refused foreground-service start is reported to the UI ("background listening
 * unavailable") instead of being retried silently.
 */
internal class ConnectionAutomationService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var foregroundStarted = false
    private var lastRenderedSignature: String? = null

    override fun onCreate() {
        super.onCreate()
        createChannel(getSystemService(NotificationManager::class.java))
        val controller = ConnectionAutomationRuntime.ensureStarted(this)
        scope.launch {
            controller.state.collectLatest { state -> render(state) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> ConnectionAutomationRuntime.ensureStarted(this).pauseAutomation()
            ACTION_RESUME -> ConnectionAutomationRuntime.ensureStarted(this).resumeAutomation()
            ACTION_STOP -> {
                ConnectionAutomationRuntime.ensureStarted(this).pauseAutomation()
                stopSelf()
                return START_NOT_STICKY
            }
        }
        // Show a notification immediately; the flow renders the accurate text next.
        if (!foregroundStarted) promote(notification(ConnectionAutomationRuntime.controller(this).currentState))
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        ConnectionAutomationRuntime.controller(this).shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun render(state: AutomationState) {
        if (!state.requiresMonitor) {
            stopSelf()
            return
        }
        val signature = listOf(
            state.phase.name,
            state.pausedByUser,
            state.matched?.profileId.orEmpty(),
            state.physical.active?.name.orEmpty(),
            state.transition.name,
        ).joinToString("|")
        if (signature == lastRenderedSignature) return
        lastRenderedSignature = signature
        val notification = notification(state)
        if (!foregroundStarted) {
            promote(notification)
        } else {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun promote(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
        foregroundStarted = true
    }

    private fun notification(state: AutomationState): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val body = when {
            state.pausedByUser -> getString(R.string.automation_notification_paused)
            state.phase == AutomationPhase.SUSPENDED_BY_TRUSTED_WIFI ->
                getString(R.string.automation_notification_suspended)
            state.phase == AutomationPhase.WAITING_FOR_NETWORK ->
                getString(R.string.automation_notification_waiting_network)
            else -> getString(R.string.automation_notification_watching)
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.automation_notification_title))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        builder.addAction(
            0,
            getString(
                if (state.pausedByUser) R.string.automation_action_resume
                else R.string.automation_action_pause,
            ),
            servicePendingIntent(
                if (state.pausedByUser) ACTION_RESUME else ACTION_PAUSE,
                if (state.pausedByUser) RESUME_REQUEST else PAUSE_REQUEST,
            ),
        )
        builder.addAction(
            0,
            getString(R.string.automation_action_stop),
            servicePendingIntent(ACTION_STOP, STOP_REQUEST),
        )
        return builder.build()
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, ConnectionAutomationService::class.java).setAction(action)
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun createChannel(manager: NotificationManager) {
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.automation_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    companion object {
        private const val CHANNEL_ID = "connection_automation"
        private const val NOTIFICATION_ID = 8
        private const val PAUSE_REQUEST = 200
        private const val RESUME_REQUEST = 201
        private const val STOP_REQUEST = 202
        const val ACTION_START = "nova.lunavane.automation.START"
        const val ACTION_STOP = "nova.lunavane.automation.STOP"
        const val ACTION_PAUSE = "nova.lunavane.automation.PAUSE"
        const val ACTION_RESUME = "nova.lunavane.automation.RESUME"

        /** Starts the service; a platform refusal is surfaced, never retried in a loop. */
        fun ensureRunning(context: Context) {
            val intent = Intent(context, ConnectionAutomationService::class.java)
                .setAction(ACTION_START)
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { exception ->
                    val message = exception.message ?: exception.javaClass.simpleName
                    TunnelState.update { it.copy(automationListenerBlocked = message) }
                    DiagnosticLog.append("Background automation listening is unavailable: $message")
                }
        }

        /** Stops the service only if nothing still needs the monitor. */
        fun stopIfIdle(context: Context) {
            val controller = ConnectionAutomationRuntime.controller(context)
            if (controller.currentState.requiresMonitor) return
            runCatching {
                context.stopService(Intent(context, ConnectionAutomationService::class.java))
            }
        }

        /** Asks the tile to re-read state after an automation change. */
        fun requestTileRefresh(context: Context) {
            runCatching {
                TileService.requestListeningState(
                    context,
                    ComponentName(context, ConnectionAutomationTileService::class.java),
                )
            }
        }

        /** Asks the VPN notification-free UI to re-read the tile. */
        fun notifyStateChanged(context: Context) {
            requestTileRefresh(context)
        }
    }
}
