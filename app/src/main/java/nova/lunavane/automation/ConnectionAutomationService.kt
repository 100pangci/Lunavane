package nova.lunavane.automation

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import nova.lunavane.DiagnosticLog
import nova.lunavane.MainActivity
import nova.lunavane.R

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
 * While trusted Wi-Fi is on it also declares the `location` type: with a
 * while-in-use location grant, the SSID/BSSID reads only stay available to this
 * process through a granted `location` foreground service once no activity is
 * visible. The type is dropped again when the feature is off or the permission is
 * missing, because the manifest and the platform then do not allow it.
 *
 * A refused foreground-service start is reported to the UI ("background listening
 * unavailable") instead of being retried silently.
 */
internal class ConnectionAutomationService : Service() {
    // Initial preference restoration is queued on the main looper by the
    // controller. Observe it on the next dispatch, not synchronously in onCreate.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val launchGate = AutomationServiceLaunchGate()
    private var observing = false
    private var idleStopRequested = false
    private var latestStartId = 0
    private var foregroundType = 0
    private var lastRenderedSignature: String? = null
    private val onVisibilityChanged: () -> Unit = {
        scope.launch { render(ConnectionAutomationRuntime.controller(this@ConnectionAutomationService).currentState) }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel(getSystemService(NotificationManager::class.java))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        // A startForegroundService request is an obligation even if automation
        // was disabled, paused or finished while Android was starting us. Fulfil
        // it before subscribing to state, restoring preferences or handling STOP.
        val started = launchGate.runAfterPromotion(
            promote = {
                val state = ConnectionAutomationRuntime.controller(this).currentState
                if (promote(notification(state), chooseForegroundType(state))) {
                    running.set(true)
                    ConnectionAutomationRuntime.notifyListenerReady()
                    true
                } else {
                    false
                }
            },
            action = {
                val controller = ConnectionAutomationRuntime.ensureStarted(this)
                when (intent?.action) {
                    ACTION_PAUSE, ACTION_STOP -> controller.pauseAutomation()
                    ACTION_RESUME -> controller.resumeAutomation()
                }
                if (!observing) {
                    observing = true
                    AutomationAppVisibility.addListener(onVisibilityChanged)
                    scope.launch {
                        controller.state.collectLatest { state -> render(state) }
                    }
                } else {
                    // A newer start can arrive without a changed StateFlow value.
                    // Recheck idle shutdown after its queued commands are applied.
                    scope.launch { render(controller.currentState) }
                }
            },
        )
        if (!started) {
            ConnectionAutomationRuntime.notifyListenerBlocked(
                "Android refused to promote the automation foreground service",
            )
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        // STOP posts a pause to the controller. Its idle state will stop the
        // already-promoted service, without racing a subsequent start request.
        return if (intent?.action == ACTION_STOP) START_NOT_STICKY else START_STICKY
    }

    override fun onDestroy() {
        running.set(false)
        startRequested.set(false)
        AutomationAppVisibility.removeListener(onVisibilityChanged)
        scope.cancel()
        // Never reset the controller here: a destroy of the listener service must not
        // discard a pause, an in-flight VPN command or the recovery intent. Detach
        // only the monitor that depended on this service.
        ConnectionAutomationRuntime.notifyAutomationServiceDestroyed(restartIfNeeded = idleStopRequested)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun render(state: AutomationState) {
        // The observer is only installed after initial promotion; keep this
        // guard so an early callback can never stop a pending foreground start.
        if (!launchGate.foregroundStarted) return
        if (!state.requiresMonitor) {
            // Do not cancel a newer Android start that has not been delivered.
            if (stopSelfResult(latestStartId)) idleStopRequested = true
            return
        }
        val desiredType = chooseForegroundType(state)
        val signature = listOf(
            state.phase.name,
            state.pausedByUser,
            state.recoveryPending,
            state.matched?.profileId.orEmpty(),
            state.physical.active?.name.orEmpty(),
            state.transition.name,
            desiredType,
        ).joinToString("|")
        if (signature == lastRenderedSignature) return
        lastRenderedSignature = signature
        val notification = notification(state)
        if (desiredType != foregroundType) {
            // Turning trusted Wi-Fi on or off changes whether the service needs the
            // `location` type. Declaring it again is how a running foreground service
            // changes its type; a refusal is reported, never retried in a loop.
            if (!promote(notification, desiredType)) {
                ConnectionAutomationRuntime.notifyListenerBlocked(
                    "Android refused to update the automation foreground service type",
                )
                idleStopRequested = false
                stopSelfResult(latestStartId)
                return
            }
        } else {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, notification)
        }
    }

    /**
     * Requests `location` on top of `specialUse` only while the platform's
     * preconditions hold: trusted Wi-Fi is on, fine location is granted, and the
     * app either has "all the time" location or is visibly in the foreground.
     */
    private fun chooseForegroundType(state: AutomationState): Int =
        AutomationForegroundServiceType.choose(
            sdkInt = Build.VERSION.SDK_INT,
            trustedWifiEnabled = state.settings.trustedWifiEnabled,
            fineLocationGranted = WifiIdentityReader.hasPermission(this),
            backgroundLocationGranted = WifiIdentityReader.hasBackgroundLocationPermission(this),
            processForeground = AutomationAppVisibility.isVisible,
            // Already running with the type: keep it until the feature or the
            // permission goes away, because the platform holds the while-in-use
            // access for the lifetime of the service.
            locationTypeActive = AutomationForegroundServiceType.includesLocation(foregroundType),
        )

    /**
     * Promotes the service and returns whether a foreground notification was really
     * installed. The launch gate and running flag are set only on success: a
     * refused promotion must never make the controller believe the listener is running.
     */
    private fun promote(notification: Notification, desired: Int): Boolean {
        // A `location` service cannot be created from the background without "all
        // the time" location (Android 14+). Falling back to the base type keeps the
        // listener alive; the identity is then unknown off-foreground, exactly as
        // when background location is denied, and never trusted by mistake.
        if (runCatching {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, desired)
            }.isSuccess
        ) {
            foregroundType = desired
            return true
        }
        val base = AutomationForegroundServiceType.base(Build.VERSION.SDK_INT)
        if (desired == base) return false
        val fallback = runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, base)
        }.isSuccess
        if (!fallback) return false
        foregroundType = base
        return true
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
            state.phase == AutomationPhase.SUSPENDED_BY_TRUSTED_WIFI && !state.recoveryPending ->
                getString(R.string.home_automation_suspended_manual_body)
            state.phase == AutomationPhase.SUSPENDED_BY_TRUSTED_WIFI ->
                getString(R.string.automation_notification_suspended)
            state.phase == AutomationPhase.WAITING_FOR_WIFI_IDENTITY ->
                getString(R.string.automation_notification_waiting_wifi)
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

        /** True from a successful onStartCommand promotion until onDestroy. */
        private val running = AtomicBoolean(false)

        /**
         * True between issuing the start and the service reporting back. This makes
         * repeated state changes idempotent instead of enqueueing a burst of start
         * commands before the first one has even reached onStartCommand.
         */
        private val startRequested = AtomicBoolean(false)

        /**
         * Ensures the listener service exists. Returns false when Android refused the
         * start; the caller reports that once instead of retrying in a loop.
         */
        fun ensureRunning(context: Context): Boolean {
            if (running.get()) return true
            if (!startRequested.compareAndSet(false, true)) return true
            val intent = Intent(context, ConnectionAutomationService::class.java)
                .setAction(ACTION_START)
            return runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { exception ->
                    startRequested.set(false)
                    val message = exception.message ?: exception.javaClass.simpleName
                    ConnectionAutomationRuntime.notifyListenerBlocked(message)
                    DiagnosticLog.append("Background automation listening is unavailable: $message")
                }
                .isSuccess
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
