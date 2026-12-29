package nova.lunavane.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.IpPrefix as PlatformIpPrefix
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.core.app.NotificationCompat
import nova.lunavane.DiagnosticLog
import nova.lunavane.MainActivity
import nova.lunavane.NetworkProfileStore
import nova.lunavane.TrafficRoutingStore
import nova.lunavane.NetworkRuntimeUiState
import nova.lunavane.MoonOperation
import nova.lunavane.MoonOperationOutcome
import nova.lunavane.MoonOperationType
import nova.lunavane.MoonSeed
import nova.lunavane.MoonStore
import nova.lunavane.WorldInfrastructureStore
import nova.lunavane.WorldType
import nova.lunavane.normalizeWorldId
import nova.lunavane.NodeState
import nova.lunavane.R
import nova.lunavane.TunnelState
import nova.lunavane.TunnelUiState
import nova.lunavane.VirtualNetworkState
import nova.lunavane.withOperationFailure
import nova.lunavane.automation.ConnectionAutomationRuntime
import nova.lunavane.automation.PhysicalTransport
import nova.lunavane.core.NativeCallbacks
import nova.lunavane.core.NativeCore
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.ConcurrentModificationException
import java.nio.ByteBuffer
import java.nio.channels.CancelledKeyException
import java.nio.channels.ClosedSelectorException
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class ZeroTierVpnService : VpnService() {
    companion object {
        const val ACTION_CONNECT = "nova.lunavane.CONNECT"
        const val ACTION_SYNC_NETWORKS = "nova.lunavane.SYNC_NETWORKS"
        const val ACTION_DISCONNECT = "nova.lunavane.DISCONNECT"
        const val ACTION_ORBIT = "nova.lunavane.ORBIT"
        const val ACTION_DEORBIT = "nova.lunavane.DEORBIT"
        const val ACTION_IMPORT_MOON = "nova.lunavane.IMPORT_MOON"
        const val ACTION_REMOVE_MOON_FILE = "nova.lunavane.REMOVE_MOON_FILE"
        const val ACTION_RESTART_INFRASTRUCTURE = "nova.lunavane.RESTART_INFRASTRUCTURE"
        const val ACTION_RESTART_SESSION = "nova.lunavane.RESTART_SESSION"
        const val EXTRA_WORLD_BYTES = "world_bytes"
        const val EXTRA_WORLD_SOURCE = "world_source"
        const val EXTRA_NETWORK_ID = "network_id"
        const val EXTRA_CONNECT_REQUEST_ID = "connect_request_id"
        const val EXTRA_SYNC_REQUEST_ID = "network_sync_request_id"
        const val EXTRA_STOP_REQUEST_ID = "stop_request_id"
        const val EXTRA_BOOT_AUTOCONNECT = "boot_autoconnect"
        const val EXTRA_AUTOMATION_CONNECT = "automation_connect"
        const val EXTRA_AUTOMATION_DISCONNECT = "automation_disconnect"
        const val EXTRA_SUSPEND_PROFILE_ID = "suspend_profile_id"
        const val EXTRA_MOON_WORLD_ID = "moon_world_id"
        const val EXTRA_MOON_SEED = "moon_seed"
        private const val CHANNEL_ID = "zerotier_tunnel"
        private const val NOTIFICATION_ID = 7
        private const val DISCONNECT_REQUEST_CODE = 71
        private const val PORT = 9993
        private const val MAX_DATAGRAM = 65507
        private const val TUN_UPDATE_WINDOW_MILLIS = 80L
        private const val MAX_DYNAMIC_MULTICAST_GROUPS = 128
        private const val MAX_PACKET_WORK_ITEMS = 1024
        private const val MAX_PACKET_WORK_BYTES = 8L * 1024 * 1024
        private const val PEER_REFRESH_MILLIS = 5_000L
        private const val NETWORK_CONFIG_REMINDER_MILLIS = 15_000L
        private const val NETWORK_SWITCH_DEBOUNCE_MILLIS = 300L
        private const val UNDERLYING_NETWORK_UPDATE_ATTEMPTS = 3
        private const val UNDERLYING_NETWORK_UPDATE_RETRY_MILLIS = 250L
        private const val DEFAULT_ROUTE_REBIND_COOLDOWN_NANOS = 5_000_000_000L

        // NETWORK_UNREACHABLE is intentionally excluded: it can be specific to one
        // destination (for example an IPv6 root on an IPv4-only underlay), and a
        // single failed datagram must not discard a socket that still works for
        // other destinations. Physical network loss is handled by ConnectivityManager
        // callbacks, and a bound socket that cannot reach its network falls back to
        // the protected default route first.
        private val RECOVERABLE_WIRE_FAILURES = setOf(
            WirePacketFailureCategory.SOCKET_CLOSED,
            WirePacketFailureCategory.SOCKET_ERROR,
            WirePacketFailureCategory.IO_ERROR,
        )
    }

    private data class UnderlayCandidate(
        val network: Network,
        val descriptor: NetworkCandidateDescriptor,
        val linkFingerprint: String,
    ) {
        val recoveryKey: String get() =
            "${descriptor.key}|${descriptor.transport}|${descriptor.hasInternet}|${descriptor.validated}|$linkFingerprint"
    }

    private class NetworkObservation {
        var capabilities: NetworkCapabilities? = null
        var linkProperties: LinkProperties? = null
    }

    private enum class DefaultRouteFallbackOutcome {
        INSTALLED,
        OBSOLETE,
        FAILED,
    }

    private class PreparedUdpSocket(
        val channel: DatagramChannel,
        val socket: DatagramSocket,
        val boundToNetwork: Boolean,
    ) {
        var selector: Selector? = null
    }

    private val stopping = AtomicBoolean(false)
    private val networkSwitchRestartPending = AtomicBoolean(false)
    private val networkSwitchDebouncePending = AtomicBoolean(false)
    private val defaultRouteFallbackPending = AtomicBoolean(false)
    private val sessionGeneration = AtomicLong(0)
    private val lifecycleLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val networkConfigExecutor = Executors.newSingleThreadExecutor()
    private val tunOutputLock = Any()
    private val udpSocketLock = Any()
    private val sessionBoundNetworks = mutableSetOf<Network>()
    private val networkCallbackLock = Any()
    private val networkCandidateLock = Any()
    private val networkSwitchDebounceLock = Any()
    private val networkSwitchStateLock = Any()
    private var hasObservedCandidateKey = false
    private var lastObservedCandidateKey: String? = null
    private val coreExecutor = Executors.newSingleThreadExecutor()
    private val packetExecutor = Executors.newSingleThreadExecutor()
    private val recoveryExecutor = Executors.newSingleThreadScheduledExecutor()
    private val networkAttemptExecutor = Executors.newFixedThreadPool(2)
    private val packetWorkBudget = PacketWorkBudget(MAX_PACKET_WORK_ITEMS, MAX_PACKET_WORK_BYTES)
    private val networkAvailableOrder = AtomicLong()
    private val networkCandidates = mutableMapOf<Network, UnderlayCandidate>()
    private val networkObservations = mutableMapOf<Network, NetworkObservation>()
    private val contexts = ConcurrentHashMap<Long, NetworkContext>()
    private val underlayPacketBudget = PacketWorkBudget(512, 4L * 1024 * 1024)
    private val pendingNeighborBudget = PacketWorkBudget(512, 4L * 1024 * 1024)
    private val packetDiagnosticKeys = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var targets = NetworkTargets()
    // CONNECT request that owns the current session generation, used to report a
    // terminal failure to the pending UI action.
    @Volatile private var sessionConnectRequestId = 0L
    // Single owner of the routing revision and the normalized physical LAN prefix
    // snapshot. Every mutation is made while lifecycleLock is held; the TUN builder
    // captures both fields atomically and never writes them back.
    private val physicalLanExclusions = PhysicalLanExclusionLedger()
    private var scheduledTunSession: Long? = null
    private val coreHandle = CoreHandleSlot()
    @Volatile private var appliedTun: AppliedTun? = null
    @Volatile private var udp: DatagramSocket? = null
    @Volatile private var udpChannel: DatagramChannel? = null
    @Volatile private var udpSelector: Selector? = null
    @Volatile private var selectedNetwork: Network? = null
    @Volatile private var socketNetwork: Network? = null
    @Volatile private var socketBoundToNetwork = false
    @Volatile private var lastBindFallbackNanos = 0L
    @Volatile private var lastBoundNetwork: Network? = null
    @Volatile private var activeUnderlayWasLost = false
    @Volatile private var lastWireFailureCategory: String? = null
    @Volatile private var udpReader: Thread? = null
    @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var networkRecovery: NetworkRecoveryManager<UnderlayCandidate>? = null
    private var pendingNetworkSwitchRunnable: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        createChannel(getSystemService(NotificationManager::class.java))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                val automationDisconnect = intent.getBooleanExtra(EXTRA_AUTOMATION_DISCONNECT, false)
                val suspendProfile = intent.getStringExtra(EXTRA_SUSPEND_PROFILE_ID).orEmpty()
                if (automationDisconnect) {
                    TunnelState.update {
                        it.copy(
                            automationStoppedSession = true,
                            automationSuspendedProfile = suspendProfile,
                        )
                    }
                }
                stopTunnel(
                    stopRequestId = intent.getLongExtra(EXTRA_STOP_REQUEST_ID, 0L),
                )
            }
            ACTION_ORBIT -> requestOrbit(
                intent.getStringExtra(EXTRA_MOON_WORLD_ID).orEmpty(),
                intent.getStringExtra(EXTRA_MOON_SEED).orEmpty(),
                startId,
            )
            ACTION_DEORBIT -> requestDeorbit(intent.getStringExtra(EXTRA_MOON_WORLD_ID).orEmpty(), startId)
            ACTION_IMPORT_MOON -> requestMoonImport(
                intent.getStringExtra(EXTRA_MOON_WORLD_ID).orEmpty(),
                intent.getByteArrayExtra(EXTRA_WORLD_BYTES),
                intent.getStringExtra(EXTRA_WORLD_SOURCE),
                startId,
            )
            ACTION_REMOVE_MOON_FILE -> removeMoonFileLocally(
                intent.getStringExtra(EXTRA_MOON_WORLD_ID).orEmpty(),
                startId,
            )
            ACTION_RESTART_INFRASTRUCTURE -> restartSession(startId)
            ACTION_RESTART_SESSION -> restartSession(
                startId,
                connectRequestId = intent.getLongExtra(EXTRA_CONNECT_REQUEST_ID, 0L),
            )
            ACTION_CONNECT -> startOrSyncNetworks(intent, startId)
            ACTION_SYNC_NETWORKS -> syncNetworks(intent, startId)
        }
        return START_NOT_STICKY
    }

    private fun startOrSyncNetworks(intent: Intent, startId: Int) {
        val profile = NetworkProfileStore.read(this)
        val traffic = TrafficRoutingStore.load(this)
        traffic.error?.let(DiagnosticLog::append)
        val desired = profile.enabledNetworkIds.map { it.toULong(16).toLong() }.toSet()
        val requestId = intent.getLongExtra(EXTRA_CONNECT_REQUEST_ID, 0L)
        if (TunnelState.state.value.tunnelActive && !stopping.get()) {
            syncNetworks(intent, startId)
            TunnelState.update { it.copy(connectRequestId = maxOf(it.connectRequestId, requestId)) }
            ConnectionAutomationRuntime.notifyVpnAuthorization(this, true)
            ConnectionAutomationRuntime.notifyVpnRunning(this, true)
            return
        }
        if (desired.isEmpty()) {
            reportOperationFailure(
                kind = "CONNECT",
                requestId = requestId,
                message = "No enabled network is available to connect",
            )
            // No session was created; tell automation explicitly so its STARTING
            // transition cannot linger until a timeout.
            ConnectionAutomationRuntime.notifyVpnRunning(this, false)
            stopSelf(startId)
            return
        }
        val foreground = runCatching {
            startForeground(NOTIFICATION_ID, notification(getString(R.string.notification_starting)))
        }.isSuccess
        if (!foreground) {
            reportOperationFailure(
                kind = "CONNECT",
                requestId = requestId,
                message = "Android refused to start the VPN foreground service",
            )
            ConnectionAutomationRuntime.notifyVpnRunning(this, false)
            stopSelf(startId)
            return
        }
        if (!intent.getBooleanExtra(EXTRA_AUTOMATION_CONNECT, false)) {
            TunnelState.update {
                it.copy(automationStoppedSession = false, automationSuspendedProfile = "")
            }
        }
        synchronized(lifecycleLock) {
            sessionGeneration.incrementAndGet()
            sessionConnectRequestId = requestId
            // No normalized prefix from an earlier generation may seed this one.
            physicalLanExclusions.reset()
            targets = NetworkTargets(
                ids = desired,
                routeRules = profile.routeRules,
                trafficRouting = traffic.config,
            )
            stopping.set(false)
            publish("Starting", "Initializing ZeroTier node for ${desired.size} target network(s)") {
                it.copy(
                    tunnelActive = true,
                    nodeState = NodeState.STARTING,
                    targetNetworkIds = targets.textIds,
                    connectRequestId = maxOf(it.connectRequestId, requestId),
                )
            }
        }
        ConnectionAutomationRuntime.notifyVpnAuthorization(this, true)
        // The runtime is reported as running only after the Core is created and the
        // configured networks were reconciled (see startTunnel), so a failed start
        // keeps the trusted-Wi-Fi recovery intent for a bounded retry.
        startTunnel()
    }

    private fun syncNetworks(intent: Intent, startId: Int) {
        val profile = NetworkProfileStore.read(this)
        val traffic = TrafficRoutingStore.load(this)
        traffic.error?.let(DiagnosticLog::append)
        val requested = profile.enabledNetworkIds.map { it.toULong(16).toLong() }.toSet()
        val requestId = intent.getLongExtra(EXTRA_SYNC_REQUEST_ID, 0L)
        val retryId = intent.getStringExtra(EXTRA_NETWORK_ID)?.toULongOrNull(16)?.toLong()
        val session = synchronized(lifecycleLock) {
            if (stopping.get() || !TunnelState.state.value.tunnelActive) {
                acknowledgeSync(requestId)
                reportOperationFailure(
                    "SYNC",
                    requestId,
                    "The VPN session is not running; the requested change was not applied",
                )
                stopSelf(startId)
                return
            }
            targets = NetworkTargets(
                ids = requested,
                routeRules = profile.routeRules,
                syncRequestId = maxOf(targets.syncRequestId, requestId),
                trafficRouting = traffic.config,
            )
            physicalLanExclusions.bump()
            TunnelState.update { it.copy(targetNetworkIds = targets.textIds) }
            sessionGeneration.get()
        }
        executeCoreTask {
            val handle = coreHandle.get()
            if (isCurrentCore(session, handle)) reconcileMembership(session, handle, retryId)
        }
    }

    private fun startTunnel() {
        val session = synchronized(lifecycleLock) { sessionGeneration.get() }
        executeCoreTask {
            try {
                val callbacks = SessionCallbacks(session)
                val stateDirectory = filesDir.resolve("zerotier").absolutePath
                var customPlanet = WorldInfrastructureStore.customPlanetSelected(this)
                if (customPlanet && !NativeCore.isCustomPlanetValid(stateDirectory)) {
                    if (!WorldInfrastructureStore.useOfficialPlanet(this)) {
                        error("Invalid custom Planet could not be replaced by the official Planet preference")
                    }
                    customPlanet = false
                    TunnelState.update {
                        it.copy(
                            worldRevision = it.worldRevision + 1,
                            infrastructureMessage = getString(R.string.infrastructure_planet_load_failed_fallback),
                        )
                    }
                }
                var handle = NativeCore.create(callbacks, stateDirectory, customPlanet)
                if (handle == 0L && customPlanet) {
                    if (!WorldInfrastructureStore.useOfficialPlanet(this)) {
                        error("Custom Planet failed and the official Planet fallback could not be saved")
                    }
                    customPlanet = false
                    TunnelState.update {
                        it.copy(
                            worldRevision = it.worldRevision + 1,
                            infrastructureMessage = getString(R.string.infrastructure_planet_load_failed_fallback),
                        )
                    }
                    handle = NativeCore.create(callbacks, stateDirectory, false)
                }
                if (handle == 0L) error("ZeroTier core initialization failed")
                callbacks.attachHandle(handle)
                val installed = synchronized(lifecycleLock) {
                    if (!isCurrentSession(session)) {
                        false
                    } else {
                        coreHandle.set(handle)
                        true
                    }
                }
                if (!installed) {
                    NativeCore.destroy(handle)
                    return@executeCoreTask
                }
                val nodeAddress = runCatching { NativeCore.nodeAddress(handle) }.getOrNull()
                TunnelState.update { current ->
                    if (isCurrentCore(session, handle)) current.copy(
                        nodeReady = true,
                        nodeState = NodeState.READY,
                        nodeAddress = nodeAddress ?: current.nodeAddress,
                    ) else current
                }
                restoreMoonSeeds(handle, session)
                observeNetworks(session, handle)
                if (!isCurrentCore(session, handle)) return@executeCoreTask
                reconcileMembership(session, handle)
                schedulePeerRefresh(session, handle)
                if (isCurrentCore(session, handle)) {
                    // The session exists: Core is created, membership was applied and
                    // no exception was thrown. Only now may automation consume a
                    // recovery intent or clear its STARTING transition.
                    ConnectionAutomationRuntime.notifyVpnRunning(this, true)
                }
            } catch (exception: Exception) {
                if (isCurrentSession(session)) {
                    val message = exception.cause?.message ?: exception.message
                        ?: "Unable to start the tunnel"
                    publishForSession(
                        session,
                        null,
                        "Failed",
                        message,
                    ) { it.copy(nodeState = NodeState.FAILED) }
                    reportOperationFailure("CONNECT", sessionConnectRequestId, message)
                    stopTunnel(expectedSession = session)
                }
            }
        }
    }

    private fun isCurrentSession(session: Long): Boolean =
        !stopping.get() && sessionGeneration.get() == session

    private fun isCurrentCore(session: Long, handle: Long): Boolean =
        isCurrentCoreSession(session, handle, sessionGeneration.get(), coreHandle.get(), stopping.get())

    private fun executeCoreTask(action: () -> Unit): Boolean = try {
        coreExecutor.execute(action)
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    private fun executePacketTask(action: () -> Unit): Boolean = try {
        packetExecutor.execute(action)
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    private fun restoreMoonSeeds(handle: Long, session: Long) {
        if (!isCurrentSession(session)) return
        val entries = MoonStore.read(this)
        val importedIds = MoonStore.readImportedWorldIds(this)
        val localMoonIds = WorldInfrastructureStore.snapshot(this).moonFiles
            .filter { it.filePresent && it.info?.type == nova.lunavane.WorldType.MOON }
            .map { it.worldId }
            .toSet()
        val moonFileIds = (importedIds + localMoonIds).toSortedSet()
        updateStateForCore(session, handle) {
            it.copy(moonSeeds = entries, importedMoonIds = importedIds, moonMessage = "")
        }
        if (entries.isEmpty() && moonFileIds.isEmpty()) return
        var failed = 0
        var succeeded = 0
        for (worldId in moonFileIds) {
            if (!isCurrentSession(session)) return
            val bytes = WorldInfrastructureStore.readMoonBytes(this, worldId)
            if (bytes == null || NativeCore.orbit(handle, worldId, "0000000000") != 0) failed++
            else succeeded++
        }
        for (entry in entries) {
            if (!isCurrentSession(session)) return
            if (NativeCore.orbit(handle, entry.worldId, entry.seed) != 0) failed++
            else succeeded++
        }
        if (!isCurrentSession(session)) return
        val total = entries.size + moonFileIds.size
        val message = if (failed == 0) {
            "Restored $total saved Moon item(s); definition status is pending confirmation."
        } else {
            "Restored $succeeded of $total saved Moon item(s); $failed could not be submitted or loaded."
        }
        publishMoonStatusForCore(
            session,
            handle,
            message,
            MoonOperation(
                type = MoonOperationType.RESTORE,
                outcome = if (failed == 0) MoonOperationOutcome.ACCEPTED else MoonOperationOutcome.PARTIAL,
                succeeded = succeeded,
                failed = failed,
            ),
            entries,
        )
    }

    private fun restartSession(startId: Int, connectRequestId: Long = 0L) {
        if (!TunnelState.state.value.tunnelActive || stopping.get()) {
            if (connectRequestId > 0L) {
                startOrSyncNetworks(
                    Intent(this, ZeroTierVpnService::class.java)
                        .setAction(ACTION_CONNECT)
                        .putExtra(EXTRA_CONNECT_REQUEST_ID, connectRequestId),
                    startId,
                )
            } else {
                stopSelf(startId)
            }
            return
        }
        val session = sessionGeneration.get()
        synchronized(this) {
            if (!isCurrentSession(session)) return
            stopTunnel(keepForeground = true, expectedSession = session, internalRestart = true)
            runCatching { setUnderlyingNetworks(emptyArray()) }
            synchronized(lifecycleLock) {
                stopping.set(false)
                if (connectRequestId > 0L) sessionConnectRequestId = connectRequestId
            }
            publish("Reconnecting", "Restarting the ZeroTier session") {
                it.copy(
                    tunnelActive = true,
                    nodeReady = false,
                    nodeState = NodeState.STARTING,
                    targetNetworkIds = targets.textIds,
                    rebuildingUnderlay = true,
                    underlayTransport = null,
                    connectRequestId = maxOf(it.connectRequestId, connectRequestId),
                )
            }
            startTunnel()
        }
    }

    private fun requestMoonImport(
        moonWorldId: String,
        bytes: ByteArray?,
        sourceName: String?,
        startId: Int,
    ) {
        val id = normalizeWorldId(moonWorldId) ?: return
        val data = bytes ?: return
        val info = WorldInfrastructureStore.inspect(data)
        if (info == null || info.type != WorldType.MOON || info.worldId != id) {
            TunnelState.update { it.copy(infrastructureMessage = getString(R.string.infrastructure_moon_import_failed)) }
            return
        }
        val importAction = {
            val session = sessionGeneration.get()
            val handle = coreHandle.get()
            if (isCurrentCore(session, handle)) {
                val result = NativeCore.importMoon(handle, id, data)
                if (result == 0 && MoonStore.addImportedWorld(this, id, sourceName)) {
                    TunnelState.update {
                        it.copy(
                            worldRevision = it.worldRevision + 1,
                            importedMoonIds = MoonStore.readImportedWorldIds(this),
                            infrastructureMessage = getString(R.string.infrastructure_moon_imported, id),
                        )
                    }
                } else {
                    val message = when {
                        result == -1000 -> getString(R.string.infrastructure_moon_signature_rejected)
                        result == 0 -> getString(R.string.infrastructure_storage_failed)
                        else -> getString(R.string.infrastructure_moon_import_failed)
                    }
                    TunnelState.update { it.copy(infrastructureMessage = message) }
                }
            } else {
                importMoonOffline(data, sourceName)
            }
            if (!TunnelState.state.value.tunnelActive) stopSelf(startId)
        }
        if (!executeCoreTask(importAction)) {
            importMoonOffline(data, sourceName)
            if (!TunnelState.state.value.tunnelActive) stopSelf(startId)
        }
    }

    private fun importMoonOffline(data: ByteArray, sourceName: String?) {
        when (val result = WorldInfrastructureStore.importMoonOffline(this, data, sourceName)) {
            is nova.lunavane.WorldImportResult.Success -> TunnelState.update {
                it.copy(
                    worldRevision = it.worldRevision + 1,
                    importedMoonIds = MoonStore.readImportedWorldIds(this),
                    infrastructureMessage = getString(R.string.infrastructure_moon_imported_offline),
                )
            }
            is nova.lunavane.WorldImportResult.Failure -> {
                val message = when (result.reason) {
                    nova.lunavane.WorldImportFailure.INVALID_UPDATE_SIGNATURE ->
                        getString(R.string.infrastructure_moon_signature_rejected)
                    nova.lunavane.WorldImportFailure.STORAGE_ERROR ->
                        getString(R.string.infrastructure_storage_failed)
                    else -> getString(R.string.infrastructure_moon_import_failed)
                }
                TunnelState.update { it.copy(infrastructureMessage = message) }
            }
        }
    }

    private fun removeMoonFileLocally(moonWorldId: String, startId: Int) {
        val id = normalizeWorldId(moonWorldId) ?: return
        val remove = {
            val session = sessionGeneration.get()
            val handle = coreHandle.get()
            val removed = if (isCurrentCore(session, handle)) {
                NativeCore.removeMoonFileLocally(handle, id) == 0 &&
                    MoonStore.removeImportedWorld(this, id)
            } else {
                WorldInfrastructureStore.removeMoonFileOffline(this, id)
            }
            TunnelState.update {
                it.copy(
                    worldRevision = it.worldRevision + 1,
                    importedMoonIds = MoonStore.readImportedWorldIds(this),
                    infrastructureMessage = if (removed) {
                        getString(R.string.infrastructure_moon_local_file_removed, id)
                    } else {
                        getString(R.string.infrastructure_moon_import_failed)
                    },
                )
            }
            if (!TunnelState.state.value.tunnelActive) stopSelf(startId)
        }
        if (!executeCoreTask(remove)) {
            val removed = WorldInfrastructureStore.removeMoonFileOffline(this, id)
            TunnelState.update {
                it.copy(
                    worldRevision = it.worldRevision + 1,
                    importedMoonIds = MoonStore.readImportedWorldIds(this),
                    infrastructureMessage = if (removed) {
                        getString(R.string.infrastructure_moon_local_file_removed, id)
                    } else {
                        getString(R.string.infrastructure_moon_import_failed)
                    },
                )
            }
            if (!TunnelState.state.value.tunnelActive) stopSelf(startId)
        }
    }

    private fun requestOrbit(moonWorldId: String, moonSeed: String, startId: Int) {
        val session = sessionGeneration.get()
        val handle = coreHandle.get()
        if (!isCurrentCore(session, handle)) {
            publishMoonStatus(
                "Connect the ZeroTier node before orbiting a Moon.",
                MoonOperation(MoonOperationType.ORBIT, MoonOperationOutcome.UNAVAILABLE),
            )
            if (handle == 0L) stopSelf(startId)
            return
        }
        if (!isValidHex(moonWorldId, 16) || !isValidHex(moonSeed, 10) ||
            moonWorldId.toULong(16) == 0uL || moonSeed.toULong(16) == 0uL
        ) {
            publishMoonStatus(
                "Enter a 16-digit Moon ID and a non-zero 10-digit seed node address.",
                MoonOperation(MoonOperationType.ORBIT, MoonOperationOutcome.INVALID_INPUT),
            )
            return
        }
        val entry = MoonSeed(moonWorldId.lowercase(), moonSeed.lowercase())
        executeCoreTask {
            if (!isCurrentCore(session, handle)) return@executeCoreTask
            val result = NativeCore.orbit(handle, entry.worldId, entry.seed)
            if (result == 0) {
                val previous = TunnelState.state.value.moonSeeds
                val stored = MoonStore.upsert(this, entry)
                if (isCurrentCore(session, handle)) {
                    val message = if (stored.persisted) {
                        "Orbit request accepted by the Core and saved; Moon definition status is pending confirmation."
                    } else {
                        "Core accepted the orbit request, but saving it locally failed; it will be lost after restart."
                    }
                    publishMoonStatusForCore(
                        session,
                        handle,
                        message,
                        MoonOperation(
                            type = MoonOperationType.ORBIT,
                            outcome = if (stored.persisted) {
                                MoonOperationOutcome.ACCEPTED
                            } else {
                                MoonOperationOutcome.ACCEPTED_NOT_SAVED
                            },
                            worldId = entry.worldId,
                            seed = entry.seed,
                            succeeded = if (stored.persisted) 1 else 0,
                        ),
                        if (stored.persisted) stored.entries else previous,
                    )
                }
            } else if (isCurrentCore(session, handle)) {
                publishMoonStatusForCore(
                    session,
                    handle,
                    "Core could not submit the Moon orbit request (code $result).",
                    MoonOperation(
                        type = MoonOperationType.ORBIT,
                        outcome = MoonOperationOutcome.REJECTED,
                        worldId = entry.worldId,
                        seed = entry.seed,
                        coreCode = result,
                    ),
                )
            }
        }
    }

    private fun requestDeorbit(moonWorldId: String, startId: Int) {
        val session = sessionGeneration.get()
        val handle = coreHandle.get()
        if (!isCurrentCore(session, handle)) {
            publishMoonStatus(
                "Connect the ZeroTier node before deorbiting a Moon.",
                MoonOperation(MoonOperationType.DEORBIT, MoonOperationOutcome.UNAVAILABLE),
            )
            if (handle == 0L) stopSelf(startId)
            return
        }
        if (!isValidHex(moonWorldId, 16) || moonWorldId.toULong(16) == 0uL) {
            publishMoonStatus(
                "Enter a valid 16-digit Moon ID.",
                MoonOperation(MoonOperationType.DEORBIT, MoonOperationOutcome.INVALID_INPUT),
            )
            return
        }
        val worldId = moonWorldId.lowercase()
        executeCoreTask {
            if (!isCurrentCore(session, handle)) return@executeCoreTask
            val result = NativeCore.deorbit(handle, worldId)
            if (result == 0) {
                val previous = TunnelState.state.value.moonSeeds
                val fileStatus = runCatching { NativeCore.moonFileStatus(handle, worldId) }.getOrDefault(-1)
                val stored = if (fileStatus == 0) MoonStore.remove(this, worldId) else null
                if (isCurrentCore(session, handle)) {
                    if (stored == null) {
                        val fileRemains = fileStatus > 0
                        val message = if (fileRemains) {
                            "Core accepted deorbit, but the Moon file is still present; the saved record was kept."
                        } else {
                            "Core accepted deorbit, but the Moon file status could not be checked; the saved record was kept."
                        }
                        publishMoonStatusForCore(
                            session,
                            handle,
                            message,
                            MoonOperation(
                                type = MoonOperationType.DEORBIT,
                                outcome = if (fileRemains) {
                                    MoonOperationOutcome.FILE_REMAINS
                                } else {
                                    MoonOperationOutcome.FILE_STATUS_UNKNOWN
                                },
                                worldId = worldId,
                            ),
                            previous,
                        )
                    } else {
                        val message = if (stored.persisted) {
                            "Deorbit accepted; the Core Moon file is gone and the saved record was removed."
                        } else {
                            "Deorbit accepted and the Core Moon file is gone, but removing the saved record failed."
                        }
                        publishMoonStatusForCore(
                            session,
                            handle,
                            message,
                            MoonOperation(
                                type = MoonOperationType.DEORBIT,
                                outcome = if (stored.persisted) {
                                    MoonOperationOutcome.ACCEPTED
                                } else {
                                    MoonOperationOutcome.RECORD_REMOVE_FAILED
                                },
                                worldId = worldId,
                                succeeded = if (stored.persisted) 1 else 0,
                            ),
                            if (stored.persisted) stored.entries else previous,
                        )
                    }
                }
            } else if (isCurrentCore(session, handle)) {
                publishMoonStatusForCore(
                    session,
                    handle,
                    "Core could not submit the Moon deorbit request (code $result).",
                    MoonOperation(
                        type = MoonOperationType.DEORBIT,
                        outcome = MoonOperationOutcome.REJECTED,
                        worldId = worldId,
                        coreCode = result,
                    ),
                )
            }
        }
    }

    private fun isValidHex(value: String, length: Int): Boolean =
        value.length == length && value.all { it.digitToIntOrNull(16) != null }

    private fun publishMoonStatus(
        message: String,
        operation: MoonOperation? = null,
        entries: List<MoonSeed> = TunnelState.state.value.moonSeeds,
    ) {
        synchronized(lifecycleLock) {
            TunnelState.update {
                it.copy(
                    moonSeeds = entries,
                    moonMessage = message,
                    moonOperation = operation ?: it.moonOperation,
                )
            }
            DiagnosticLog.append("Moon: $message")
        }
    }

    private fun publishMoonStatusForCore(
        session: Long,
        handle: Long,
        message: String,
        operation: MoonOperation? = null,
        entries: List<MoonSeed> = TunnelState.state.value.moonSeeds,
    ) {
        synchronized(lifecycleLock) {
            if (!isCurrentCore(session, handle)) return
            TunnelState.update { current ->
                if (isCurrentCore(session, handle)) {
                    current.copy(
                        moonSeeds = entries,
                        moonMessage = message,
                        moonOperation = operation ?: current.moonOperation,
                    )
                } else {
                    current
                }
            }
            DiagnosticLog.append("Moon: $message")
        }
    }

    private inner class SessionCallbacks(private val session: Long) : NativeCallbacks {
        @Volatile private var handle = 0L

        fun attachHandle(handle: Long) {
            this.handle = handle
        }

        private fun isCurrent(): Boolean = isCurrentCore(session, handle)

        override fun onWirePacket(address: ByteArray, port: Int, packet: ByteArray): Boolean =
            this@ZeroTierVpnService.sendWirePacket(session, handle, address, port, packet)

        override fun onVirtualFrame(
            networkId: Long,
            sourceMac: Long,
            destinationMac: Long,
            etherType: Int,
            vlanId: Int,
            payload: ByteArray,
        ) {
            if (isCurrent()) {
                this@ZeroTierVpnService.handleVirtualFrame(
                    session,
                    handle,
                    networkId,
                    sourceMac,
                    destinationMac,
                    etherType,
                    vlanId,
                    payload,
                )
            }
        }

        override fun onNetworkConfig(networkId: Long, revision: Long, operation: Int, status: Int, configJson: String): Int {
            if (!isCurrent()) return 0
            val context = contexts[networkId] ?: return 0
            if (operation == 3 || operation == 4) {
                updateNetworkConfig(session, handle, context, null, null, VirtualNetworkState.PENDING)
                return 0
            }
            val config = runCatching { NetworkConfig.parse(configJson) }.getOrNull()
            if (config == null || config.networkId != networkId || config.status != status) {
                updateNetworkConfig(session, handle, context, null, null, VirtualNetworkState.CONFIG_ERROR, "Invalid Core configuration")
                return 22
            }
            // The exported multicast list echoes our local subscriptions. It is not a controller
            // policy change and must not invalidate a working port or route snapshot.
            updateNetworkConfig(session, handle, context, config.copy(multicast = emptyList()), revision, networkStateFor(status), statusError(status))
            // Accept the virtual port configuration, not a claim that Android has installed it.
            // Binder work and multicast JNI run later, never synchronously from this callback.
            return 0
        }

        override fun onNodeEvent(eventType: Int, message: String) {
            if (!isCurrent()) return
            // Publishing a status also updates the notification, which is a blocking
            // Binder call, so keep it off the Core native worker.
            executeCoreTask {
                handleNodeEvent(session, handle, eventType, message)
            }
        }
    }

    private fun openUdpSocket(
        network: Network,
        candidateKey: String,
        session: Long,
        handle: Long,
        recovery: NetworkRecoveryManager<UnderlayCandidate>,
        revision: Long,
    ): Boolean {
        val alreadyReady = recovery.runIfCurrentRevision(revision) {
            synchronized(networkCandidateLock) {
                if (networkCandidates[network]?.recoveryKey != candidateKey) {
                    false
                } else {
                    synchronized(lifecycleLock) {
                        if (!isCurrentCore(session, handle) || networkRecovery !== recovery || networkSwitchRestartPending.get() || networkSwitchDebouncePending.get()) {
                            false
                        } else {
                            synchronized(udpSocketLock) {
                                val ready = udpSocketCoversNetworkLocked(network)
                                if (ready) {
                                    selectedNetwork = network
                                }
                                ready
                            }
                        }
                    }
                }
            }
        }
        if (alreadyReady) {
            publishUnderlayTransport(session, handle, network)
            updateUnderlyingNetworksForCore(session, handle, arrayOf(network))
            return true
        }

        val prepared = try {
            prepareUdpSocket(network)
        } catch (exception: Exception) {
            if (isCurrentCore(session, handle)) {
                publishForCore(session, handle, "Degraded", "Could not prepare ZeroTier UDP socket: ${exception.message}")
            }
            return false
        }
        var installedPrepared = false
        val accepted = recovery.runIfCurrentRevision(revision) {
            synchronized(networkCandidateLock) {
                if (networkCandidates[network]?.recoveryKey != candidateKey) {
                    false
                } else {
                    synchronized(lifecycleLock) {
                        if (!isCurrentCore(session, handle) || networkRecovery !== recovery || networkSwitchRestartPending.get() || networkSwitchDebouncePending.get()) {
                            false
                        } else {
                            synchronized(udpSocketLock) {
                                if (udpSocketCoversNetworkLocked(network)) {
                                    selectedNetwork = network
                                    true
                                } else {
                                    val oldNetwork = socketNetwork
                                    closeUdpSocketLocked()
                                    try {
                                        bindPreparedUdpSocket(prepared)
                                        installPreparedUdpSocketLocked(prepared, network, session, handle)
                                        installedPrepared = true
                                        true
                                    } catch (exception: Exception) {
                                        closePreparedUdpSocket(prepared)
                                        val restored = oldNetwork?.let { restoreUdpSocketLocked(it, session, handle) } ?: false
                                        if (!restored) selectedNetwork = null
                                        publishForCore(
                                            session,
                                            handle,
                                            "Degraded",
                                            "Could not bind ZeroTier UDP socket: ${exception.message}",
                                        )
                                        false
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (!installedPrepared) closePreparedUdpSocket(prepared)
        if (!accepted) return false
        publishUnderlayTransport(session, handle, network)
        updateUnderlyingNetworksForCore(session, handle, arrayOf(network))
        if (installedPrepared) {
            if (prepared.boundToNetwork) {
                DiagnosticLog.append("Protected ZeroTier UDP socket bound to ${network}")
            } else {
                DiagnosticLog.append("Protected ZeroTier UDP socket is using the default physical route")
            }
        }
        return true
    }

    private fun publishUnderlayTransport(session: Long, handle: Long, network: Network) {
        val transport = synchronized(networkCandidateLock) {
            networkCandidates[network]?.descriptor?.transport
        }
        val applied = updateStateForCore(session, handle) { it.copy(underlayTransport = transport) }
        if (!applied) return
        // Tell the connection automation which physical underlay actually carries the
        // tunnel. It cannot use Android's default network for this: with Lunavane in a
        // VPN allowlist the default network is the VPN itself. Gated on the session so
        // a callback from a retired generation cannot overwrite the new binding.
        ConnectionAutomationRuntime.notifyUnderlayBinding(
            network,
            physicalTransportOf(transport),
        )
    }

    private fun physicalTransportOf(transport: UnderlayTransport?): PhysicalTransport? =
        when (transport) {
            UnderlayTransport.WIFI -> PhysicalTransport.WIFI
            UnderlayTransport.CELLULAR -> PhysicalTransport.CELLULAR
            UnderlayTransport.ETHERNET -> PhysicalTransport.ETHERNET
            UnderlayTransport.OTHER -> PhysicalTransport.OTHER
            UnderlayTransport.VPN, null -> null
        }

    private fun udpSocketCoversNetworkLocked(network: Network): Boolean {
        val socket = udp
        val channel = udpChannel
        if (socket == null || channel == null || socketNetwork != network) return false
        if (socket.isClosed || !channel.isOpen) return false
        if (socketBoundToNetwork) return true
        return !shouldRetryNetworkBinding(
            socketBoundToNetwork = false,
            lastBindFallbackNanos = lastBindFallbackNanos,
            nowNanos = System.nanoTime(),
            cooldownNanos = DEFAULT_ROUTE_REBIND_COOLDOWN_NANOS,
        )
    }

    private fun prepareUdpSocket(network: Network?): PreparedUdpSocket {
        val channel = DatagramChannel.open()
        try {
            channel.configureBlocking(false)
            val socket = channel.socket()
            socket.reuseAddress = true
            check(protect(socket)) { "Could not protect the ZeroTier UDP socket" }
            var boundToNetwork = false
            if (network != null) {
                try {
                    network.bindSocket(socket)
                    boundToNetwork = true
                } catch (exception: IOException) {
                    DiagnosticLog.append(
                        "Could not bind UDP socket to $network; using its protected default route: ${exception.message}",
                    )
                }
            }
            return PreparedUdpSocket(channel, socket, boundToNetwork)
        } catch (exception: Exception) {
            runCatching { channel.close() }
            throw exception
        }
    }

    private fun bindPreparedUdpSocket(prepared: PreparedUdpSocket) {
        prepared.socket.bind(InetSocketAddress(PORT))
        val selector = Selector.open()
        prepared.selector = selector
        prepared.channel.register(selector, SelectionKey.OP_READ)
    }

    private fun installPreparedUdpSocketLocked(
        prepared: PreparedUdpSocket,
        network: Network,
        session: Long,
        handle: Long,
    ) {
        val channel = prepared.channel
        val selector = checkNotNull(prepared.selector)
        udp = prepared.socket
        udpChannel = channel
        udpSelector = selector
        socketNetwork = network
        selectedNetwork = network
        socketBoundToNetwork = prepared.boundToNetwork
        lastBindFallbackNanos = if (prepared.boundToNetwork) 0L else System.nanoTime()
        lastBoundNetwork = network
        sessionBoundNetworks.add(network)
        udpReader = thread(name = "ZeroTier-udp-$session") {
            val bytes = ByteArray(MAX_DATAGRAM)
            val buffer = ByteBuffer.wrap(bytes)
            while (isCurrentCore(session, handle) && udpChannel === channel && channel.isOpen) {
                try {
                    selector.select()
                    val keys = selector.selectedKeys().iterator()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        keys.remove()
                        if (!key.isValid || !key.isReadable) continue
                        buffer.clear()
                        val remote = channel.receive(buffer) as? InetSocketAddress ?: continue
                        val length = buffer.position()
                        if (length == 0) continue
                        val address = remote.address.address.copyOf()
                        val payload = bytes.copyOf(length)
                        val port = remote.port
                        if (!enqueuePacketWork(session, handle, underlayPacketBudget, length) {
                                if (isCurrentCore(session, handle) && udpChannel === channel) {
                                    NativeCore.processWirePacket(handle, address, port, payload)
                                }
                            }
                        ) {
                            logPacketOnce("packet-work-budget", "Dropped packet work because the bounded packet queue is full")
                        }
                    }
                } catch (exception: IOException) {
                    if (isCurrentCore(session, handle) && udpChannel === channel) {
                        publishForCore(session, handle, "Degraded", "UDP receive failed: ${exception.message}")
                        invalidateUdpSocket(session, handle, channel)
                        notifyTransportFailure(session, handle)
                    }
                    break
                } catch (_: ClosedSelectorException) {
                    break
                } catch (_: CancelledKeyException) {
                    break
                } catch (_: ConcurrentModificationException) {
                    break
                }
            }
        }
    }

    private fun restoreUdpSocketLocked(network: Network, session: Long, handle: Long): Boolean = try {
        val restored = prepareUdpSocket(network)
        try {
            bindPreparedUdpSocket(restored)
            installPreparedUdpSocketLocked(restored, network, session, handle)
            true
        } catch (exception: Exception) {
            closePreparedUdpSocket(restored)
            DiagnosticLog.append("Could not restore the previous UDP network: ${exception.message}")
            false
        }
    } catch (exception: Exception) {
        DiagnosticLog.append("Could not restore the previous UDP network: ${exception.message}")
        false
    }

    private fun closePreparedUdpSocket(prepared: PreparedUdpSocket) {
        runCatching { prepared.selector?.close() }
        runCatching { prepared.channel.close() }
        prepared.socket.close()
    }

    /**
     * Android rejects [setUnderlyingNetworks] until the VPN interface exists, and the
     * first accepted update can transiently fail. Defer while the TUN is not up (the
     * configuration that establishes it will call back here) and retry a transient
     * rejection a few times instead of leaving the VPN bound to stale networks.
     */
    private fun updateUnderlyingNetworksForCore(
        session: Long,
        handle: Long,
        networks: Array<Network>,
        attempt: Int = 0,
    ) {
        mainHandler.post {
            if (!isCurrentCore(session, handle) || appliedTun == null) return@post
            if (socketNetwork != networks.firstOrNull()) return@post
            val updated = runCatching { setUnderlyingNetworks(networks) }.getOrElse {
                DiagnosticLog.append("Could not update VPN underlying network: ${it.message}")
                return@post
            }
            if (updated) {
                if (attempt > 0) {
                    DiagnosticLog.append("VPN underlying network update succeeded after ${attempt + 1} attempts")
                }
                return@post
            }
            if (attempt + 1 < UNDERLYING_NETWORK_UPDATE_ATTEMPTS) {
                mainHandler.postDelayed(
                    {
                        updateUnderlyingNetworksForCore(session, handle, networks, attempt + 1)
                    },
                    UNDERLYING_NETWORK_UPDATE_RETRY_MILLIS,
                )
            } else {
                DiagnosticLog.append("Android did not accept the VPN underlying network update")
            }
        }
    }

    private fun clearUnderlyingNetworksAfterStop() {
        val stoppedGeneration = sessionGeneration.get()
        mainHandler.post {
            if (sessionGeneration.get() != stoppedGeneration || !stopping.get()) return@post
            runCatching { setUnderlyingNetworks(emptyArray()) }
                .onFailure { DiagnosticLog.append("Could not clear VPN underlying network: ${it.message}") }
        }
    }

    private fun closeUdpSocketLocked() {
        val socket = udp
        val channel = udpChannel
        val selector = udpSelector
        udp = null
        udpChannel = null
        udpSelector = null
        socketNetwork = null
        socketBoundToNetwork = false
        udpReader?.interrupt()
        udpReader = null
        runCatching { selector?.close() }
        runCatching { channel?.close() }
        socket?.close()
    }

    private fun invalidateUdpSocket(session: Long, handle: Long, channel: DatagramChannel?) {
        synchronized(udpSocketLock) {
            if (!isCurrentCore(session, handle)) return
            if (channel == null || udpChannel === channel) closeUdpSocketLocked()
        }
    }

    private fun observeNetworks(session: Long, handle: Long) {
        if (!isCurrentCore(session, handle)) return
        val connectivity = getSystemService(ConnectivityManager::class.java)
        lateinit var recovery: NetworkRecoveryManager<UnderlayCandidate>
        recovery = NetworkRecoveryManager(
            scheduler = ExecutorRecoveryScheduler(recoveryExecutor),
            sessionIsCurrent = { isCurrentCore(session, handle) },
            onNetworkAvailable = { candidate, revision ->
                openUdpSocketWithFallback(candidate, session, handle, recovery, revision)
            },
            onNoNetwork = {
                val current = synchronized(lifecycleLock) {
                    if (!isCurrentCore(session, handle)) {
                        false
                    } else {
                        selectedNetwork = null
                        true
                    }
                }
                if (current) {
                    synchronized(udpSocketLock) {
                        if (isCurrentCore(session, handle)) closeUdpSocketLocked()
                    }
                    updateStateForCore(session, handle) { it.copy(underlayTransport = null) }
                    updateUnderlyingNetworksForCore(session, handle, emptyArray())
                    publishForCore(session, handle, "Reconnecting", "Waiting for a physical network for ZeroTier UDP")
                }
            },
            onPhaseChanged = { phase, sequence ->
                val applied = synchronized(lifecycleLock) {
                    if (!isCurrentCore(session, handle)) {
                        false
                    } else {
                        var phaseApplied = false
                        TunnelState.update { current ->
                            if (isCurrentCore(session, handle) && sequence > current.recoveryPhaseSequence) {
                                phaseApplied = true
                                val restored = phase == NetworkRecoveryPhase.READY && current.rebuildingUnderlay
                                current.copy(
                                    recoveryPhase = phase,
                                    recoveryPhaseSequence = sequence,
                                    rebuildingUnderlay = current.rebuildingUnderlay && !restored,
                                )
                            } else {
                                phaseApplied = false
                                current
                            }
                        }
                        phaseApplied
                    }
                }
                if (applied && isCurrentCore(session, handle) &&
                    TunnelState.state.value.recoveryPhaseSequence == sequence
                ) {
                        when (phase) {
                            NetworkRecoveryPhase.RETRY_WAIT -> DiagnosticLog.append("UDP transport recovery retry scheduled")
                            NetworkRecoveryPhase.READY -> {
                                DiagnosticLog.append("UDP transport is ready")
                                publishRecoveryStatus(
                                    session,
                                    handle,
                                    sequence,
                                    "UDP transport is ready",
                                ) { current ->
                                    when {
                                        current.status != "Degraded" -> null
                                        current.networks.values.any { it.installed } -> "Connected"
                                        else -> "Requesting configuration"
                                    }
                                }
                            }
                            NetworkRecoveryPhase.EXHAUSTED -> publishRecoveryStatus(
                                session,
                                handle,
                                sequence,
                                "UDP transport recovery attempts were exhausted",
                            ) { "Degraded" }
                            else -> Unit
                        }
                    }
            },
            attemptExecutor = networkAttemptExecutor,
        )
        val recoveryInstalled = synchronized(lifecycleLock) {
            if (!isCurrentCore(session, handle)) {
                false
            } else {
                networkRecovery = recovery
                true
            }
        }
        if (!recoveryInstalled) {
            recovery.stop()
            return
        }
        synchronized(networkCandidateLock) {
            networkCandidates.clear()
            networkObservations.clear()
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!isCurrentCore(session, handle)) return
                synchronized(networkCandidateLock) {
                    if (!isCurrentCore(session, handle) || networkRecovery !== recovery) return
                    networkObservations.getOrPut(network) { NetworkObservation() }
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                if (!isCurrentCore(session, handle)) return
                refreshNetworkCandidate(
                    network,
                    capabilities = networkCapabilities,
                    recovery = recovery,
                    session = session,
                    handle = handle,
                )
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                if (!isCurrentCore(session, handle)) return
                refreshNetworkCandidate(
                    network,
                    linkProperties = linkProperties,
                    recovery = recovery,
                    session = session,
                    handle = handle,
                )
            }

            override fun onLost(network: Network) {
                if (!isCurrentCore(session, handle)) return
                synchronized(networkCandidateLock) {
                    if (!isCurrentCore(session, handle) || networkRecovery !== recovery) return
                    networkObservations.remove(network)
                    networkCandidates.remove(network)
                }
                val lostBoundNetwork = synchronized(lifecycleLock) {
                    if (!isCurrentCore(session, handle)) {
                        false
                    } else {
                        synchronized(udpSocketLock) {
                            if (!sessionBoundNetworks.contains(network)) {
                                false
                            } else {
                                if (socketNetwork == network) {
                                    selectedNetwork = null
                                    closeUdpSocketLocked()
                                } else if (selectedNetwork == network) {
                                    selectedNetwork = null
                                }
                                true
                            }
                        }
                    }
                }
                if (lostBoundNetwork) {
                    activeUnderlayWasLost = true
                    if (socketNetwork == null) updateUnderlyingNetworksForCore(session, handle, emptyArray())
                    cancelPendingNetworkSwitchReconnect()
                    requestNetworkSwitchReconnect(
                        session,
                        handle,
                        recovery,
                        "Active physical network was lost",
                    )
                } else {
                    updateNetworkCandidate(recovery, session, handle)
                }
            }
        }
        synchronized(networkCallbackLock) {
            if (!isCurrentCore(session, handle) || networkCallback != null) return
            try {
                connectivity.registerNetworkCallback(
                    NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        .build(),
                    callback,
                )
                networkCallback = callback
            } catch (exception: Exception) {
                if (isCurrentCore(session, handle)) {
                    publishForCore(session, handle, "Degraded", "Could not monitor physical networks: ${exception.message}")
                }
            }
        }
    }

    private fun refreshNetworkCandidate(
        network: Network,
        recovery: NetworkRecoveryManager<UnderlayCandidate>,
        session: Long,
        handle: Long,
        capabilities: NetworkCapabilities? = null,
        linkProperties: LinkProperties? = null,
    ) {
        val updated = synchronized(networkCandidateLock) {
            if (!isCurrentCore(session, handle) || networkRecovery !== recovery) return
            val observation = networkObservations.getOrPut(network) { NetworkObservation() }
            if (capabilities != null) observation.capabilities = capabilities
            if (linkProperties != null) observation.linkProperties = linkProperties
            val currentCapabilities = observation.capabilities ?: return@synchronized false
            val currentLinkProperties = observation.linkProperties ?: return@synchronized false
            val transport = when {
                currentCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> UnderlayTransport.WIFI
                currentCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> UnderlayTransport.CELLULAR
                currentCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> UnderlayTransport.ETHERNET
                currentCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> UnderlayTransport.VPN
                else -> UnderlayTransport.OTHER
            }
            val previous = networkCandidates[network]
            val descriptor = NetworkCandidateDescriptor(
                key = network.toString(),
                notVpn = currentCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
                transport = transport,
                hasInternet = currentCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                validated = currentCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                availableOrder = previous?.descriptor?.availableOrder ?: networkAvailableOrder.incrementAndGet(),
            )
            if (!descriptor.notVpn || transport !in setOf(UnderlayTransport.WIFI, UnderlayTransport.CELLULAR, UnderlayTransport.ETHERNET)) {
                networkCandidates.remove(network)
            } else {
                networkCandidates[network] = UnderlayCandidate(
                    network = network,
                    descriptor = descriptor,
                    linkFingerprint = linkPropertiesFingerprint(
                        currentLinkProperties.interfaceName,
                        currentLinkProperties.linkAddresses.map { it.toString() },
                        currentLinkProperties.routes.map { it.toString() },
                        linkPropertiesMtu(currentLinkProperties),
                    ),
                )
            }
            true
        }
        if (updated) updateNetworkCandidate(recovery, session, handle)
    }

    private fun linkPropertiesMtu(linkProperties: LinkProperties): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) linkProperties.mtu else 0

    private fun openUdpSocketWithFallback(
        preferred: UnderlayCandidate,
        session: Long,
        handle: Long,
        recovery: NetworkRecoveryManager<UnderlayCandidate>,
        revision: Long,
    ): Boolean {
        if (!isCurrentCore(session, handle) || networkSwitchRestartPending.get() || networkSwitchDebouncePending.get()) return false
        val candidates = synchronized(networkCandidateLock) {
            val descriptors = networkCandidates.values.map { it.descriptor }
            rankNetworkCandidates(descriptors, socketNetwork?.toString())
                .mapNotNull { descriptor ->
                    networkCandidates.values.firstOrNull { it.descriptor.key == descriptor.key }
                }
        }
        val ordered = listOf(preferred) + candidates.filterNot { it.network == preferred.network }
        for (candidate in ordered) {
            if (!isCurrentCore(session, handle)) return false
            val stillAvailable = synchronized(networkCandidateLock) {
                networkCandidates[candidate.network]?.recoveryKey == candidate.recoveryKey
            }
            if (!stillAvailable) continue
            if (openUdpSocket(candidate.network, candidate.recoveryKey, session, handle, recovery, revision)) return true
        }
        return false
    }

    private fun updateNetworkCandidate(
        recovery: NetworkRecoveryManager<UnderlayCandidate>,
        session: Long,
        handle: Long,
    ) {
        if (!isCurrentCore(session, handle) || networkRecovery !== recovery) return
        val candidate = currentNetworkCandidate(recovery, session, handle)
        val candidateKey = candidate?.recoveryKey
        val candidateChanged = synchronized(networkSwitchStateLock) {
            if (sessionGeneration.get() != session || networkRecovery !== recovery) return
            val changed = hasCandidateKeyChanged(
                lastObservedCandidateKey,
                candidateKey,
                hasObservedCandidateKey,
            )
            hasObservedCandidateKey = true
            lastObservedCandidateKey = candidateKey
            changed
        }
        if (candidateChanged) {
            val shouldRestart = shouldRestartTunnelForNetworkSwitch(
                lastBoundNetwork?.toString(),
                socketNetwork?.toString(),
                candidate?.network?.toString(),
            )
            if (shouldRestart && candidate != null) {
                scheduleNetworkSwitchReconnect(session, handle, recovery, candidate.network)
            } else {
                cancelPendingNetworkSwitchReconnect()
            }
        }
        // Physical LAN prefixes feed the exclusion set even when the underlay candidate did not
        // change (a secondary Wi-Fi/Ethernet interface appearing or disappearing). Without this,
        // "exclude physical LAN" keeps stale exclusions until some unrelated event republishes.
        refreshPhysicalLanExclusions(session, handle)
        recovery.updateCandidate(candidateKey, candidate)
    }

    /**
     * Replans the TUN when the set of physical LAN prefixes used for exclusions changed.
     *
     * The comparison is done on the exact normalized prefix set, not on the active underlay, so
     * a secondary LAN coming or going counts. Bumping the routing revision makes the debounced
     * TUN update recompute with the new exclusions; no Core restart is involved.
     */
    private fun refreshPhysicalLanExclusions(session: Long, handle: Long) {
        if (!isCurrentCore(session, handle)) return
        // Serialized on the NetworkCallback thread. The observation-derived prefixes
        // are published atomically with the routing revision; the TUN builder only
        // consumes this snapshot. The prefix set is kept current even while the
        // exclusion policy is off so enabling it later does not need a callback.
        val observed = physicalLanPrefixesFromObservations()
        val published = synchronized(lifecycleLock) {
            if (!isCurrentCore(session, handle)) return
            physicalLanExclusions.publish(
                observed,
                affectsPlan = targets.trafficRouting.exclusions.excludePhysicalLan,
            )
        }
        if (published.planRevision != null) scheduleTunUpdate(session, handle)
    }

    private fun currentNetworkCandidate(
        recovery: NetworkRecoveryManager<UnderlayCandidate>,
        session: Long,
        handle: Long,
    ): UnderlayCandidate? {
        if (!isCurrentCore(session, handle) || networkRecovery !== recovery) return null
        return synchronized(networkCandidateLock) {
            if (!isCurrentCore(session, handle) || networkRecovery !== recovery) {
                null
            } else {
                val descriptors = networkCandidates.values.map { it.descriptor }
                val selected = selectNetworkCandidate(
                    descriptors,
                    socketNetwork?.toString() ?: selectedNetwork?.toString(),
                ) ?: return@synchronized null
                networkCandidates.values.firstOrNull { it.descriptor.key == selected.key }
            }
        }
    }

    private fun scheduleNetworkSwitchReconnect(
        session: Long,
        handle: Long,
        recovery: NetworkRecoveryManager<UnderlayCandidate>,
        targetNetwork: Network,
    ) {
        if (!isCurrentCore(session, handle) || networkSwitchRestartPending.get()) return
        lateinit var task: Runnable
        task = Runnable {
            val wasPending = synchronized(networkSwitchDebounceLock) {
                if (pendingNetworkSwitchRunnable !== task) {
                    false
                } else {
                    pendingNetworkSwitchRunnable = null
                    true
                }
            }
            if (!wasPending) return@Runnable
            if (!isCurrentCore(session, handle) || networkSwitchRestartPending.get()) {
                clearNetworkSwitchDebouncePending()
                return@Runnable
            }
            val current = currentNetworkCandidate(recovery, session, handle)
            val activeNetwork = socketNetwork
            val switchStillNeeded = shouldRestartTunnelForNetworkSwitch(
                lastBoundNetwork?.toString(),
                activeNetwork?.toString(),
                targetNetwork.toString(),
            )
            if (current?.network == targetNetwork && switchStillNeeded) {
                requestNetworkSwitchReconnect(
                    session,
                    handle,
                    recovery,
                    "Preferred physical network changed",
                    targetNetwork,
                )
            }
            clearNetworkSwitchDebouncePending()
        }
        synchronized(networkSwitchDebounceLock) {
            pendingNetworkSwitchRunnable?.let(mainHandler::removeCallbacks)
            pendingNetworkSwitchRunnable = task
            networkSwitchDebouncePending.set(true)
            if (!mainHandler.postDelayed(task, NETWORK_SWITCH_DEBOUNCE_MILLIS)) {
                pendingNetworkSwitchRunnable = null
                networkSwitchDebouncePending.set(false)
            }
        }
    }

    private fun clearNetworkSwitchDebouncePending() {
        synchronized(networkSwitchDebounceLock) {
            if (pendingNetworkSwitchRunnable == null) networkSwitchDebouncePending.set(false)
        }
    }

    private fun cancelPendingNetworkSwitchReconnect() {
        synchronized(networkSwitchDebounceLock) {
            pendingNetworkSwitchRunnable?.let(mainHandler::removeCallbacks)
            if (pendingNetworkSwitchRunnable != null) networkSwitchDebouncePending.set(false)
            pendingNetworkSwitchRunnable = null
        }
    }

    private fun requestNetworkSwitchReconnect(
        session: Long,
        handle: Long,
        recovery: NetworkRecoveryManager<UnderlayCandidate>,
        reason: String,
        targetNetwork: Network? = null,
    ) {
        if (!isCurrentCore(session, handle) || !networkSwitchRestartPending.compareAndSet(false, true)) return
        if (!mainHandler.post {
                synchronized(this) {
                    if (!isCurrentCore(session, handle) || networkRecovery !== recovery) {
                        networkSwitchRestartPending.set(false)
                        return@synchronized
                    }
                    if (targetNetwork != null && !activeUnderlayWasLost) {
                        val candidate = currentNetworkCandidate(recovery, session, handle)
                        val activeNetwork = socketNetwork
                        val switchStillNeeded = shouldRestartTunnelForNetworkSwitch(
                            lastBoundNetwork?.toString(),
                            activeNetwork?.toString(),
                            targetNetwork.toString(),
                        )
                        if (candidate?.network != targetNetwork || !switchStillNeeded) {
                            networkSwitchRestartPending.set(false)
                            return@synchronized
                        }
                    }
                    cancelPendingNetworkSwitchReconnect()
                    stopTunnel(keepForeground = true, expectedSession = session, internalRestart = true)
                    runCatching { setUnderlyingNetworks(emptyArray()) }
                        .onFailure { DiagnosticLog.append("Could not clear VPN underlying network: ${it.message}") }
                    synchronized(lifecycleLock) { stopping.set(false) }
                    try {
                        publish("Reconnecting", "$reason; restarting the ZeroTier tunnel") {
                            it.copy(
                                tunnelActive = true,
                                nodeReady = false,
                                nodeState = NodeState.STARTING,
                                targetNetworkIds = targets.textIds,
                                rebuildingUnderlay = true,
                                underlayTransport = null,
                            )
                        }
                        startTunnel()
                    } finally {
                        networkSwitchRestartPending.set(false)
                    }
                }
            }
        ) {
            networkSwitchRestartPending.set(false)
        }
    }

    private fun schedulePeerRefresh(session: Long, handle: Long, delayMillis: Long = 0) {
        if (!isCurrentCore(session, handle)) return
        try {
            recoveryExecutor.schedule({
                if (!isCurrentCore(session, handle)) return@schedule
                refreshPeers(session, handle)
                schedulePeerRefresh(session, handle, PEER_REFRESH_MILLIS)
            }, delayMillis, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
        }
    }

    /**
     * ZeroTier does not send a network configuration until the controller authorizes
     * this node. Surface that wait instead of leaving the UI in a generic "connecting"
     * state forever.
     */
    private fun scheduleNetworkConfigReminder(session: Long, handle: Long, context: NetworkContext) {
        try {
            recoveryExecutor.schedule({
                synchronized(lifecycleLock) {
                    if (!isCurrentContext(session, handle, context) || context.state != VirtualNetworkState.JOINING) return@schedule
                    context.state = VirtualNetworkState.PENDING
                    DiagnosticLog.append("${context.text}: waiting for network configuration or controller authorization")
                    physicalLanExclusions.bump()
                }
                scheduleTunUpdate(session, handle)
            }, NETWORK_CONFIG_REMINDER_MILLIS, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun refreshPeers(session: Long, handle: Long) {
        executeCoreTask {
            if (!isCurrentCore(session, handle)) return@executeCoreTask
            contexts.values.forEach { it.configured?.port?.expirePending() }
            val lines = runCatching { NativeCore.peers(handle) }.getOrNull()
            if (!isCurrentCore(session, handle)) return@executeCoreTask
            if (lines == null) {
                DiagnosticLog.append("Peer query failed")
                return@executeCoreTask
            }
            val peers = parsePeerLines(lines)
            TunnelState.update { current ->
                if (isCurrentCore(session, handle)) {
                    current.copy(peers = peers, peersQueried = true)
                } else {
                    current
                }
            }
        }
    }

    private class TunLink(
        private val descriptor: ParcelFileDescriptor,
        private val cancelReader: ParcelFileDescriptor,
        private val cancelWriter: ParcelFileDescriptor,
    ) {
        val fd get() = descriptor.fileDescriptor
        val cancelFd get() = cancelReader.fileDescriptor
        @Volatile var alive = true
        private var readerStarted = false

        fun startReader(session: Long, read: () -> Unit) {
            thread(name = "ZeroTier-tun-$session") {
                try { read() } finally { runCatching { cancelReader.close() } }
            }
            readerStarted = true
        }

        fun close() {
            alive = false
            // HUP on the private cancellation pipe wakes the TUN poll without periodic polling.
            runCatching { cancelWriter.close() }
            runCatching { descriptor.close() }
            if (!readerStarted) runCatching { cancelReader.close() }
        }
    }

    /** The object identity gates queued reads, writes, frames and neighbor-resolution work. */
    private class AppliedTun(
        val link: TunLink,
        val plan: MultiNetworkRoutingPlan,
        val ports: Map<Long, ConfiguredNetwork>,
        // If establish fails, only dispatch where the old installation and new policy agree.
        val filter: MultiNetworkRoutingPlan? = null,
    )

    private var reconciledTargets: NetworkTargets? = null

    private fun isCurrentContext(session: Long, handle: Long, context: NetworkContext): Boolean =
        isCurrentCore(session, handle) && contexts[context.id] === context

    private fun reconcileMembership(session: Long, handle: Long, retryId: Long? = null) {
        val desired = targets
        val retry = retryId?.takeIf { id ->
            contexts[id]?.state?.let { it != VirtualNetworkState.AUTHORIZED && it != VirtualNetworkState.JOINING } == true
        }
        val changes = membershipChanges(desired.ids, contexts.keys.toSet(), setOfNotNull(retry))
        for (id in changes.leave) {
            val context = contexts[id] ?: continue
            val oldPort = synchronized(lifecycleLock) {
                if (!isCurrentContext(session, handle, context)) return
                if (id in targets.ids && id != retry) return@synchronized null
                context.state = VirtualNetworkState.LEAVING
                context.error = null
                physicalLanExclusions.bump()
                context.configured.also { context.configured = null }
            }
            if (context.state != VirtualNetworkState.LEAVING) continue
            oldPort?.port?.close()
            val result = runCatching { NativeCore.leave(handle, context.text) }.getOrDefault(-1)
            synchronized(lifecycleLock) {
                if (!isCurrentContext(session, handle, context)) return
                if (result == 0) {
                    contexts.remove(id, context)
                } else {
                    context.state = VirtualNetworkState.LEAVE_FAILED
                    context.error = "Core Leave failed ($result)"
                }
                physicalLanExclusions.bump()
                DiagnosticLog.append("${context.text}: ${context.error ?: "left ZeroTier network"}")
            }
        }
        for (id in changes.join) {
            val context = synchronized(lifecycleLock) {
                if (!isCurrentCore(session, handle)) return
                if (id !in targets.ids || contexts.containsKey(id)) null else NetworkContext(id).also {
                    contexts[id] = it
                    physicalLanExclusions.bump()
                }
            } ?: continue
            DiagnosticLog.append("${context.text}: joining ZeroTier network")
            // Join may call onNetworkConfig synchronously; the context must already exist.
            val result = runCatching { NativeCore.join(handle, context.text) }.getOrDefault(-1)
            if (result == 0) {
                scheduleNetworkConfigReminder(session, handle, context)
            } else {
                updateNetworkConfig(session, handle, context, null, null, VirtualNetworkState.JOIN_FAILED, "Core Join failed ($result)")
            }
        }
        synchronized(lifecycleLock) {
            if (!isCurrentCore(session, handle)) return
            if (targets === desired) reconciledTargets = desired
            physicalLanExclusions.bump()
        }
        scheduleTunUpdate(session, handle)
    }

    private fun updateNetworkConfig(
        session: Long,
        handle: Long,
        context: NetworkContext,
        config: NetworkConfig?,
        nativeRevision: Long?,
        state: VirtualNetworkState,
        error: String? = null,
    ) {
        val retired = synchronized(lifecycleLock) {
            if (!isCurrentContext(session, handle, context) || context.id !in targets.ids ||
                context.state == VirtualNetworkState.LEAVING || context.state == VirtualNetworkState.LEAVE_FAILED
            ) return
            val old = context.configured
            val new = if (state == VirtualNetworkState.AUTHORIZED && config != null && nativeRevision != null) {
                if (old != null && old.config == config) {
                    old.revision = nativeRevision
                    old
                } else ConfiguredNetwork(nativeRevision, NetworkPort(config, pendingNeighborBudget))
            } else null
            if (old === new && context.offered == config && context.state == state && context.error == error) return
            context.configured = new
            context.offered = config
            if (context.state != state || context.error != error) {
                DiagnosticLog.append("${context.text}: ${state.name}${error?.let { ": $it" }.orEmpty()}")
            }
            context.state = state
            context.error = error
            physicalLanExclusions.bump()
            old?.port?.takeUnless { it === new?.port }
        }
        retired?.close()
        scheduleTunUpdate(session, handle)
    }

    private fun networkStateFor(status: Int): VirtualNetworkState = when (status) {
        1 -> VirtualNetworkState.AUTHORIZED
        2 -> VirtualNetworkState.ACCESS_DENIED
        3 -> VirtualNetworkState.NOT_FOUND
        4 -> VirtualNetworkState.PORT_ERROR
        5 -> VirtualNetworkState.CLIENT_TOO_OLD
        6 -> VirtualNetworkState.AUTH_REQUIRED
        else -> VirtualNetworkState.PENDING
    }

    private fun statusError(status: Int): String? = when (status) {
        2 -> "Core reports access denied"
        3 -> "Core reports network not found"
        4 -> "Core reports virtual port error"
        5 -> "Core reports client too old"
        6 -> "Core reports authentication required"
        else -> null
    }

    private fun scheduleTunUpdate(session: Long, handle: Long) {
        synchronized(lifecycleLock) {
            if (!isCurrentCore(session, handle) || scheduledTunSession == session) return
            scheduledTunSession = session
            mainHandler.postDelayed({
                if (!isCurrentCore(session, handle)) return@postDelayed
                try {
                    networkConfigExecutor.execute {
                        val revision = physicalLanExclusions.revision()
                        try {
                            rebuildTun(session, handle)
                        } finally {
                            synchronized(lifecycleLock) {
                                if (scheduledTunSession == session) {
                                    scheduledTunSession = null
                                    if (physicalLanExclusions.revision() != revision) {
                                        scheduleTunUpdate(session, handle)
                                    }
                                }
                            }
                        }
                    }
                } catch (_: RejectedExecutionException) {
                }
            }, TUN_UPDATE_WINDOW_MILLIS)
        }
    }

    private data class TunInputs(
        val revision: Long,
        val desired: NetworkTargets,
        val ports: Map<Long, ConfiguredNetwork>,
        /**
         * Physical LAN prefixes as observed by the same NetworkCallback that feeds
         * underlay selection. Captured in the snapshot so a delayed callback can
         * never overwrite a newer plan with stale exclusions.
         */
        val physicalLanPrefixes: List<IpPrefix>,
    )

    private fun rebuildTun(session: Long, handle: Long) {
        // Capture the prefix snapshot, its revision, the target configuration and the
        // network members under one lock. The builder never derives prefixes from the
        // observations again, so it cannot pair a stale prefix set with a newer
        // revision (or overwrite the observation owner with its own view).
        val inputs = synchronized(lifecycleLock) {
            if (!isCurrentCore(session, handle)) return
            val physicalLan = physicalLanExclusions.capture()
            TunInputs(
                physicalLan.revision,
                targets,
                contexts.values.filter { it.id in targets.ids }.mapNotNull { context ->
                    context.configured?.let { context.id to it }
                }.toMap(),
                physicalLan.prefixes,
            )
        }
        val packageSnapshot = runCatching {
            packageManager.getInstalledApplications(0).mapTo(linkedSetOf()) { it.packageName }
        }.getOrNull()
        val applicationRouting = resolveApplicationRouting(
            inputs.desired.trafficRouting.application,
            packageSnapshot,
            packageName,
        )
        val plan = MultiNetworkRouting.build(
            configs = inputs.ports.values.map { it.config },
            rules = inputs.desired.routeRules,
            traffic = inputs.desired.trafficRouting,
            physicalLanPrefixes = inputs.physicalLanPrefixes,
            supportsRouteExclusion = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
            applicationRouting = applicationRouting,
        )
        applicationRouting.fallback?.let { fallback ->
            val key = "application-routing:${inputs.desired.trafficRouting.application.mode}:$fallback"
            if (packetDiagnosticKeys.add(key)) {
                DiagnosticLog.append(
                    "Application routing used a fail-closed fallback ($fallback); " +
                        "${applicationRouting.invalidApplications.size} selected package(s) are unavailable",
                )
            }
        }
        synchronized(lifecycleLock) {
            if (!isCurrentCore(session, handle) || physicalLanExclusions.revision() != inputs.revision) return
        }
        var applyError: String? = null
        var newLink: TunLink? = null
        val old = appliedTun
        // A plan the planner rejected for exceeding Android's route limit has no installed routes.
        // Establishing it would tear down a working tunnel and replace it with one that captures
        // nothing (or the wrong traffic), so refuse it before touching VpnService.Builder and keep
        // the old TUN. The planner already recorded the conflict; the previous plan stays published.
        if (planRejectedByRouteLimit(plan.tun)) {
            val blocked = plan.tun.routeExpansionError
            // Keep the old Android interface (the planner's routes cannot be installed),
            // but only when its application selection is identical to the new plan:
            // the packet dispatcher can constrain addresses and routes, but the
            // Android VPN builder owns which applications are allowed at all. If the
            // selection changed, keeping the old interface would keep forwarding for
            // applications the new policy removed, so it is closed instead.
            val reusable = old?.takeIf {
                it.link.alive && canReuseTunAfterPolicyFailure(it.plan.tun, plan.tun)
            }
            // The old view may only continue to forward where the rejected plan still
            // routes identically; everything the new policy forbids is dropped instead
            // of leaking through the previous routes.
            val filtered = reusable?.let {
                AppliedTun(it.link, it.plan, it.ports, plan)
            }
            synchronized(tunOutputLock) {
                synchronized(lifecycleLock) {
                    if (!isCurrentCore(session, handle)) return
                    if (physicalLanExclusions.revision() == inputs.revision) {
                        // The dispatcher must actually use the constrained view. Merely
                        // publishing it would leave appliedTun (the reader's source of
                        // truth) forwarding through the old policy.
                        appliedTun = filtered
                        publishNetworks(plan, filtered, blocked, session, inputs.desired)
                    }
                }
            }
            if (filtered == null) {
                // No old interface can be constrained safely: fail closed by taking
                // the surviving TUN down instead of forwarding under stale routes or a
                // stale application set.
                old?.link?.close()
            }
            // The result belongs to the sync that produced this plan, not to whatever
            // sync request is current while the delayed TUN work finishes.
            reportOperationFailure("SYNC", inputs.desired.syncRequestId, blocked.orEmpty())
            scheduleNotificationUpdate(session)
            return
        }
        // Only the config executor calls establish. Do not hold a service lock across Binder.
        val selected = try {
            when {
                plan.tun.addresses.isEmpty() -> null
                old?.link?.alive == true && sameAndroidTunSettings(old.plan.tun, plan.tun) -> {
                    if (old.ports == inputs.ports && old.plan.rules == plan.rules && old.filter == null) old
                    else AppliedTun(old.link, plan, inputs.ports)
                }
                else -> {
                    openTunLink(plan.tun).also { newLink = it }
                        .let { AppliedTun(it, plan, inputs.ports) }
                }
            }
        } catch (exception: Exception) {
            applyError = exception.message ?: "Android rejected the merged TUN configuration"
            // The packet dispatcher can enforce the new IP policy on the old view, but
            // the per-application set lives in the OS VPN builder and cannot be changed
            // without establishing a new interface. If that set changed, keeping the
            // old interface would keep forwarding for applications the new policy
            // removed: fail closed and take the interface down instead. This is the
            // same rule the route-limit branch uses.
            old?.takeIf {
                it.link.alive && canReuseTunAfterPolicyFailure(it.plan.tun, plan.tun)
            }?.let {
                AppliedTun(it.link, it.plan, it.ports, plan)
            }
        }
        synchronized(tunOutputLock) {
            synchronized(lifecycleLock) {
                if (!isCurrentCore(session, handle)) {
                    newLink?.close()
                    return
                }
                appliedTun = selected
                if (physicalLanExclusions.revision() == inputs.revision) {
                    publishNetworks(plan, selected, applyError, session, inputs.desired)
                }
            }
            if (old?.link !== selected?.link) {
                old?.link?.close()
                if (newLink != null) {
                    val link = checkNotNull(newLink)
                    val spec = plan.tun
                    DiagnosticLog.append("TUN applied: ${spec.addresses.size} addresses, ${spec.routes.size} routes, ${spec.dnsServers.size} DNS servers, MTU ${spec.mtu}")
                    link.startReader(session) { readTunPackets(link, session, handle) }
                } else if (old != null) {
                    DiagnosticLog.append("TUN removed: no usable network addresses")
                }
            } else if (old !== selected) {
                DiagnosticLog.append("Updated ZeroTier route dispatch without replacing Android TUN")
            }
        }
        // A plan that could not be established is a failed sync too, not only a UI
        // error string: the caller that saved the policy must be able to see that it
        // did not reach the live session.
        applyError?.let { error ->
            // Use the request captured with this plan: a delayed failure must describe
            // the sync that produced the rejected configuration, never a newer one.
            reportOperationFailure("SYNC", inputs.desired.syncRequestId, error)
        }
        if (newLink != null) {
            updateUnderlyingNetworksForCore(session, handle, socketNetwork?.let { arrayOf(it) } ?: emptyArray())
        }
        executeCoreTask { syncMulticast(session, handle) }
    }

    private fun openTunLink(spec: TunSpecification): TunLink {
        val (cancelReader, cancelWriter) = ParcelFileDescriptor.createPipe()
        return try {
            TunLink(establishTun(spec), cancelReader, cancelWriter)
        } catch (exception: Exception) {
            runCatching { cancelReader.close() }
            runCatching { cancelWriter.close() }
            throw exception
        }
    }

    /**
     * Physical LAN prefixes for route exclusions, sourced only from the
     * NetworkCallback observations (`NetworkCapabilities` + `LinkProperties`).
     *
     * Deliberately not a synchronous `ConnectivityManager.allNetworks()` query from a
     * callback: those results can be older than the callback being processed, and the
     * snapshot must describe the same physical environment as the underlay candidate.
     */
    private fun physicalLanPrefixesFromObservations(): List<IpPrefix> {
        val observations = synchronized(networkCandidateLock) {
            networkObservations.values.mapNotNull { observation ->
                val capabilities = observation.capabilities ?: return@mapNotNull null
                PhysicalLanObservation(
                    physical = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                        (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)),
                    linkAddresses = observation.linkProperties?.linkAddresses.orEmpty().map { linkAddress ->
                        PhysicalLanLinkAddress(
                            hostAddress = linkAddress.address.hostAddress,
                            prefixLength = linkAddress.prefixLength,
                        )
                    },
                )
            }
        }
        return normalizePhysicalLanPrefixes(observations)
    }

    private fun establishTun(spec: TunSpecification): ParcelFileDescriptor {
        val builder = Builder()
            .setSession("Lunavane")
            .setMtu(spec.mtu)
            .setUnderlyingNetworks(socketNetwork?.let { arrayOf(it) } ?: emptyArray())
            .setBlocking(false)
        spec.addresses.forEach { builder.addAddress(InetAddress.getByAddress(it.address.toByteArray()), it.prefixLength) }
        spec.installedRoutes.forEach { builder.addRoute(InetAddress.getByAddress(it.address.toByteArray()), it.prefixLength) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            spec.excludeRoutes.forEach { prefix ->
                builder.excludeRoute(
                    PlatformIpPrefix(InetAddress.getByAddress(prefix.address.toByteArray()), prefix.prefixLength),
                )
            }
        }
        if (spec.dnsTransport != CustomDnsTransport.SYSTEM_NETWORK) {
            spec.dnsServers.forEach { builder.addDnsServer(InetAddress.getByAddress(it.toByteArray())) }
        }
        if (spec.dnsDomain.isNotBlank()) builder.addSearchDomain(spec.dnsDomain)
        when (spec.applicationRouting?.effectiveMode ?: ApplicationRoutingMode.ALL) {
            ApplicationRoutingMode.ALL -> builder.addDisallowedApplication(packageName)
            ApplicationRoutingMode.ALLOWLIST -> {
                spec.applicationRouting?.allowedPackages.orEmpty().sorted().forEach(builder::addAllowedApplication)
            }
            ApplicationRoutingMode.DENYLIST -> {
                builder.addDisallowedApplication(packageName)
                spec.applicationRouting?.disallowedPackages.orEmpty()
                    .filterNot { it == packageName }
                    .sorted()
                    .forEach(builder::addDisallowedApplication)
            }
        }
        return builder.establish() ?: error("Android did not establish the VPN interface")
    }

    private fun closeTunInterface() = synchronized(tunOutputLock) {
        val old = appliedTun
        appliedTun = null
        old?.link?.close()
    }

    private fun routeText(route: RouteConfig): String = "${route.address}/${route.prefix} via ${route.gateway ?: "direct"}"

    /** Called at the installation boundary, with lifecycleLock held. */
    private fun publishNetworks(
        plan: MultiNetworkRoutingPlan,
        applied: AppliedTun?,
        error: String?,
        session: Long,
        desired: NetworkTargets,
    ) {
        val actual = applied?.plan
        val runtime = contexts.values.sortedBy { it.text }.associate { context ->
            val config = context.offered
            val candidate = plan.network(context.text)
            val actualNetwork = applied?.takeIf {
                context.configured != null && it.ports[context.id] === context.configured && context.id in desired.ids
            }?.plan?.network(context.text)
            val filter = applied?.filter
            val installed = actualNetwork?.addresses.orEmpty().filter { it.applied }.filter { address ->
                filter?.let { it.destinationOwner(address.address) == context.text } ?: true
            }
            val routes = actualNetwork?.routes.orEmpty().filter { route ->
                route.applied && (filter?.network(context.text)?.routes?.any {
                    it.applied && it.prefix == route.prefix && it.gateway == route.gateway
                } ?: (filter == null))
            }
            val networkError = context.error ?: if (context.state == VirtualNetworkState.AUTHORIZED && installed.isEmpty()) {
                when {
                    candidate?.addresses?.none { it.applied } != false -> "No usable address in the merged configuration"
                    error != null -> error
                    else -> "Network configuration is not installed"
                }
            } else null
            context.text to NetworkRuntimeUiState(
                networkId = context.text,
                state = context.state,
                name = config?.name.orEmpty(),
                assignedAddresses = config?.addresses.orEmpty().map { "${it.address}/${it.prefix}" },
                installedAddresses = installed.map { "${it.address}/${it.prefixLength}" },
                activeRoutes = routes.map { "${it.prefix} via ${it.gateway ?: "direct"}" },
                offeredRoutes = config?.routes.orEmpty().map(::routeText),
                dnsServers = config?.dnsServers.orEmpty(),
                dnsDomain = config?.dnsDomain.orEmpty(),
                mtu = config?.mtu,
                installed = installed.isNotEmpty(),
                error = networkError,
            )
        }
        // The captured snapshot owns the request id: a delayed plan that is published
    // after a newer sync must not acknowledge that newer request.
    val acknowledge = if (reconciledTargets === desired) desired.syncRequestId else 0L
        val previous = TunnelState.state.value
        val status = when {
            error != null && applied == null -> "Tunnel error"
            // The new policy could not be installed; the old interface is still
            // forwarding only where the filtered policy allows it. Report the failed
            // application explicitly instead of showing a healthy connection.
            error != null -> "Configuration error"
            previous.status == "Offline" ||
                (previous.status == "Degraded" && previous.recoveryPhase != NetworkRecoveryPhase.READY) -> previous.status
            previous.recoveryPhase == NetworkRecoveryPhase.EXHAUSTED -> "Degraded"
            runtime.values.any { it.installed } && previous.recoveryPhase == NetworkRecoveryPhase.READY -> "Connected"
            else -> "Requesting configuration"
        }
        TunnelState.update {
            it.copy(
                status = status,
                detail = error ?: "${runtime.values.count { network -> network.installed }}/${desired.ids.size} target networks installed in TUN",
                lastError = error.takeIf { applied == null || applied.filter != null },
                tunConfigurationError = error,
                networks = runtime,
                targetNetworkIds = desired.textIds,
                routeConflicts = plan.conflicts,
                networkSyncRequestId = maxOf(it.networkSyncRequestId, acknowledge),
                dnsServers = actual?.tun?.dnsServers.orEmpty().map { address -> address.toString() },
                dnsDomain = actual?.tun?.dnsDomain.orEmpty(),
                tunMtu = actual?.tun?.mtu,
                applicationRouting = actual?.tun?.applicationRouting,
                installedTunRoutes = actual?.tun?.installedRoutes.orEmpty().map { it.toString() },
                excludedTunRoutes = actual?.tun?.let { specification ->
                    effectiveExcludedTunPrefixes(
                        specification,
                        supportsSystemRouteExclusions = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
                    )
                }.orEmpty().map(IpPrefix::toString),
                dnsPolicyMode = actual?.tun?.dnsMode?.name ?: "AUTOMATIC",
                dnsTransport = actual?.tun?.dnsTransport?.name,
            )
        }
        if (previous.routeConflicts != plan.conflicts) {
            DiagnosticLog.append("Routing policy: ${plan.conflicts.size} conflict or restriction(s); ${plan.conflicts.count { it.applied }} applied")
        }
        if (error != null) DiagnosticLog.append("TUN configuration failed: $error")
        scheduleNotificationUpdate(session)
        if (desired.ids.isEmpty() && contexts.isEmpty()) {
            mainHandler.post {
                if (isCurrentSession(session) && targets.ids.isEmpty() && contexts.isEmpty()) stopTunnel(expectedSession = session)
            }
        }
    }

    private fun acknowledgeSync(requestId: Long) {
        if (requestId > 0L) TunnelState.update { it.copy(networkSyncRequestId = maxOf(it.networkSyncRequestId, requestId)) }
    }

    /**
     * Publishes a terminal failure for a caller-visible operation. The request id is
     * part of the result so a late failure from an older request cannot finish a
     * newer pending action.
     */
    private fun reportOperationFailure(kind: String, requestId: Long, message: String) {
        if (requestId <= 0L) return
        // The id, kind and message are one atomic result; an older delayed failure is
        // discarded instead of relabelling the newest request's error.
        TunnelState.update { current -> current.withOperationFailure(requestId, kind, message) }
        DiagnosticLog.append("$kind request failed: $message")
    }

    private fun readTunPackets(link: TunLink, session: Long, handle: Long) {
        val buffer = ByteArray(65536)
        val poll = arrayOf(
            StructPollfd().apply { fd = link.fd; events = OsConstants.POLLIN.toShort() },
            StructPollfd().apply { fd = link.cancelFd; events = OsConstants.POLLIN.toShort() },
        )
        while (isCurrentCore(session, handle) && link.alive) {
            val ready = try {
                Os.poll(poll, -1)
            } catch (exception: ErrnoException) {
                if (exception.errno == OsConstants.EINTR) continue
                onTunIoFailure(session, handle, link, exception)
                break
            } catch (exception: IOException) {
                onTunIoFailure(session, handle, link, exception)
                break
            }
            if (ready == 0) continue
            if (poll[1].revents.toInt() != 0 || !link.alive) break
            val view = appliedTun?.takeIf { it.link === link } ?: break
            val count = try {
                synchronized(tunOutputLock) {
                    if (appliedTun !== view || !link.alive) continue
                    Os.read(link.fd, buffer, 0, buffer.size)
                }
            } catch (exception: ErrnoException) {
                if (exception.errno == OsConstants.EAGAIN || exception.errno == OsConstants.EINTR) continue
                onTunIoFailure(session, handle, link, exception)
                break
            } catch (exception: IOException) {
                onTunIoFailure(session, handle, link, exception)
                break
            }
            if (count <= 0) {
                onTunIoFailure(session, handle, link, IOException("TUN closed"))
                break
            }
            if (appliedTun !== view) continue
            val packet = buffer.copyOf(count)
            val route = view.plan.routeOutbound(packet)
            if (route == null) {
                logPacketOnce("route-no-match", "Dropped TUN packet: no matching route and source ownership")
                continue
            }
            if (view.filter?.let { it.routeOutbound(packet) != route } == true) continue
            val id = route.networkId.toULong(16).toLong()
            val context = contexts[id] ?: continue
            val configured = view.ports[id] ?: continue
            if (!isCurrentPort(session, handle, context, configured, view)) continue
            val destination = route.nextHop ?: packetDestination(packet) ?: continue
            logPacketOnce("${context.text}:dispatch", "Routing TUN packets through ${context.text}")
            configured.port.outbound(packet, destination.toByteArray(), portIo(session, handle, context, configured, view))
        }
    }

    private fun onTunIoFailure(session: Long, handle: Long, link: TunLink, error: Exception) {
        synchronized(lifecycleLock) {
            if (!isCurrentCore(session, handle) || appliedTun?.link !== link || !link.alive) return
            link.alive = false
            physicalLanExclusions.bump()
            publishForCore(session, handle, "Tunnel error", error.message ?: "TUN I/O failed")
        }
        // One attempt for this failure; an unsuccessful establish is not retried here.
        scheduleTunUpdate(session, handle)
    }

    private fun MultiNetworkRoutingPlan.ownsAddress(id: String, ip: IpAddress): Boolean =
        network(id)?.addresses?.any { it.applied && it.address == ip } == true

    private fun packetDestination(packet: ByteArray): IpAddress? = when (packet.firstOrNull()?.let { (it.toInt() and 0xff) ushr 4 }) {
        4 -> IpAddress.fromBytes(packet, 16, 4)
        6 -> IpAddress.fromBytes(packet, 24, 16)
        else -> null
    }

    private fun isCurrentPort(session: Long, handle: Long, context: NetworkContext, configured: ConfiguredNetwork, view: AppliedTun): Boolean =
        appliedTun === view && view.link.alive && context.id in targets.ids &&
            context.configured === configured && isCurrentContext(session, handle, context)

    private fun handleVirtualFrame(
        session: Long,
        handle: Long,
        networkId: Long,
        sourceMac: Long,
        destinationMac: Long,
        etherType: Int,
        vlanId: Int,
        payload: ByteArray,
    ) {
        if (vlanId != 0) return
        val view = appliedTun ?: return
        val context = contexts[networkId] ?: return
        val configured = view.ports[networkId] ?: return
        if (!isCurrentPort(session, handle, context, configured, view)) return
        configured.port.inbound(sourceMac, destinationMac, etherType, payload, portIo(session, handle, context, configured, view, destinationMac))
    }

    private fun portIo(
        session: Long,
        handle: Long,
        context: NetworkContext,
        configured: ConfiguredNetwork,
        view: AppliedTun,
        destinationMac: Long? = null,
    ): NetworkPortIo = object : NetworkPortIo {
        private fun current() = isCurrentPort(session, handle, context, configured, view)

        override fun isCurrent(): Boolean = current()

        override fun ownsAddress(address: ByteArray): Boolean {
            val ip = IpAddress.fromBytes(address, 0, address.size) ?: return false
            return current() && view.plan.ownsAddress(context.text, ip) &&
                (view.filter?.ownsAddress(context.text, ip) ?: true)
        }

        override fun logOnce(key: String, message: String) {
            if (current()) logPacketOnce("${context.text}:$key", "${context.text}: $message")
        }

        override fun send(destinationMac: Long, etherType: Int, packet: ByteArray) {
            if (!current()) return
            if (!enqueuePacketWork(session, handle, context.packetBudget, packet.size) {
                // Serialize the final epoch check and enqueue into the Core against TUN view replacement.
                // Core callbacks never acquire tunOutputLock or wait for a service executor.
                val result = synchronized(tunOutputLock) {
                    if (!current()) return@enqueuePacketWork
                    NativeCore.processVirtualFrame(handle, context.id, configured.revision, configured.config.mac, destinationMac, etherType, 0, packet)
                }
                if (result != 0) logOnce("frame-rejected", "Core rejected an outgoing virtual frame ($result)")
            }) logOnce("packet-work-budget", "Dropped outgoing packet: packet work budget full")
        }

        override fun deliver(packet: ByteArray) {
            if (!current()) return
            val ip = packetDestination(packet) ?: return
            if (ip.isBroadcast) return // Limited broadcast has no unique inbound owner on a shared TUN.
            val accepts = if (ip.isMulticast) {
                fun acceptsGroup(plan: MultiNetworkRoutingPlan): Boolean {
                    val hasFamily = plan.network(context.text)?.addresses?.any { it.applied && it.address.version == ip.version } == true
                    return hasFamily && (plan.isOwnMulticast(context.text, ip, destinationMac) ||
                        (destinationMac != null && MulticastConfig(destinationMac, 0) in context.subscribed))
                }
                acceptsGroup(view.plan) && (view.filter?.let(::acceptsGroup) ?: true)
            } else {
                view.plan.destinationOwner(ip) == context.text &&
                    (view.filter == null || view.filter.destinationOwner(ip) == context.text)
            }
            if (!accepts) return
            val lease = acquirePacketWork(packetWorkBudget, context.packetBudget, packet.size) ?: run {
                logOnce("packet-work-budget", "Dropped inbound packet: packet work budget full")
                return
            }
            val queued = executePacketTask {
                try {
                    synchronized(tunOutputLock) {
                        if (current() && Os.write(view.link.fd, packet, 0, packet.size) != packet.size) {
                            logOnce("tun-short-write", "Dropped a partial TUN write")
                        }
                    }
                } catch (exception: ErrnoException) {
                    when (exception.errno) {
                        OsConstants.EBADF, OsConstants.ENODEV, OsConstants.EIO ->
                            onTunIoFailure(session, handle, view.link, exception)
                        OsConstants.EAGAIN, OsConstants.EINTR, OsConstants.ENOBUFS ->
                            logOnce("tun-backpressure", "Dropped inbound packet: Android TUN was not writable")
                        // A malformed or oversized frame must not rebuild the interface for other networks.
                        else -> logOnce("tun-rejected-packet", "Android TUN rejected an inbound packet (${exception.errno})")
                    }
                } catch (exception: IOException) {
                    onTunIoFailure(session, handle, view.link, exception)
                } finally {
                    lease.release()
                }
            }
            if (!queued) lease.release()
        }

        override fun subscribe(group: MulticastConfig) {
            if (!current() || group in context.subscribed) return
            // Subscriptions share the same finite work budget as outgoing frames.
            enqueuePacketWork(session, handle, context.packetBudget, 0) {
                if (current() && context.dynamicGroups.size < MAX_DYNAMIC_MULTICAST_GROUPS) {
                    context.dynamicGroups.add(group)
                    subscribeGroup(session, handle, context, group)
                }
            }
        }
    }

    private fun logPacketOnce(key: String, message: String) {
        if (packetDiagnosticKeys.size < 512 && packetDiagnosticKeys.add(key)) DiagnosticLog.append(message)
    }

    private fun enqueuePacketWork(session: Long, handle: Long, local: PacketWorkBudget, bytes: Int, action: () -> Unit): Boolean {
        if (!isCurrentCore(session, handle)) return false
        val lease = acquirePacketWork(packetWorkBudget, local, bytes) ?: return false
        val scheduled = executeCoreTask {
            try { action() } finally { lease.release() }
        }
        if (!scheduled) lease.release()
        return scheduled
    }

    private fun subscribeGroup(session: Long, handle: Long, context: NetworkContext, group: MulticastConfig) {
        if (!isCurrentContext(session, handle, context) || group in context.subscribed) return
        val result = NativeCore.multicastSubscribe(handle, context.id, group.mac, group.adi)
        if (result == 0) context.subscribed.add(group)
        else logPacketOnce("${context.text}:subscribe", "${context.text}: multicast subscription failed ($result)")
    }

    private fun syncMulticast(session: Long, handle: Long) {
        if (!isCurrentCore(session, handle)) return
        val view = appliedTun
        for (context in contexts.values) {
            if (!isCurrentContext(session, handle, context)) continue
            val configured = context.configured
            val network = view?.plan?.network(context.text)?.takeIf {
                configured != null && isCurrentPort(session, handle, context, configured, view)
            }
            val addresses = network?.addresses.orEmpty().filter { it.applied }
            val configGroups = addresses.map { assignment ->
                val bytes = assignment.address.toByteArray()
                if (bytes.size == 4) {
                    val adi = bytes.fold(0L) { value, octet -> (value shl 8) or (octet.toLong() and 0xff) }
                    MulticastConfig(0xffffffffffffL, adi)
                } else {
                    val low = bytes.takeLast(3).fold(0L) { value, octet -> (value shl 8) or (octet.toLong() and 0xff) }
                    MulticastConfig(0x3333ff000000L or low, 0)
                }
            }
            if (addresses.isEmpty()) context.dynamicGroups.clear()
            val desired = configGroups.toSet() + context.dynamicGroups
            for (group in context.subscribed - desired) {
                if (!isCurrentContext(session, handle, context)) break
                if (NativeCore.multicastUnsubscribe(handle, context.id, group.mac, group.adi) == 0) context.subscribed.remove(group)
            }
            for (group in desired) subscribeGroup(session, handle, context, group)
        }
    }

    private fun installDefaultRouteSocket(
        session: Long,
        handle: Long,
        failedChannel: DatagramChannel?,
        expectedNetwork: Network?,
    ): DefaultRouteFallbackOutcome {
        val stillRelevant = synchronized(lifecycleLock) {
            if (!isCurrentCore(session, handle) || stopping.get()) {
                false
            } else {
                synchronized(udpSocketLock) {
                    failedChannel != null && udpChannel === failedChannel &&
                        socketNetwork == expectedNetwork && socketBoundToNetwork
                }
            }
        }
        if (!stillRelevant) return DefaultRouteFallbackOutcome.OBSOLETE
        val network = expectedNetwork ?: return DefaultRouteFallbackOutcome.OBSOLETE

        val prepared = try {
            prepareUdpSocket(null)
        } catch (exception: Exception) {
            DiagnosticLog.append("Could not create a default-route UDP socket: ${exception.message}")
            return DefaultRouteFallbackOutcome.FAILED
        }
        var installedPrepared = false
        var installFailed = false
        val installed = synchronized(lifecycleLock) {
            if (!isCurrentCore(session, handle) || stopping.get()) {
                false
            } else {
                synchronized(udpSocketLock) {
                    if (udpChannel !== failedChannel || socketNetwork != network || !socketBoundToNetwork) {
                        false
                    } else {
                        closeUdpSocketLocked()
                        try {
                            bindPreparedUdpSocket(prepared)
                            installPreparedUdpSocketLocked(prepared, network, session, handle)
                            installedPrepared = true
                            true
                        } catch (exception: Exception) {
                            installFailed = true
                            DiagnosticLog.append("Could not install a default-route UDP socket: ${exception.message}")
                            false
                        }
                    }
                }
            }
        }
        if (!installedPrepared) closePreparedUdpSocket(prepared)
        return when {
            installed || installedPrepared -> DefaultRouteFallbackOutcome.INSTALLED
            installFailed -> DefaultRouteFallbackOutcome.FAILED
            else -> DefaultRouteFallbackOutcome.OBSOLETE
        }
    }

    private fun scheduleDefaultRouteFallback(
        session: Long,
        handle: Long,
        failedChannel: DatagramChannel?,
        expectedNetwork: Network?,
    ) {
        if (!isCurrentCore(session, handle) || !defaultRouteFallbackPending.compareAndSet(false, true)) return
        val scheduled = try {
            networkAttemptExecutor.execute {
                try {
                    when (installDefaultRouteSocket(session, handle, failedChannel, expectedNetwork)) {
                        DefaultRouteFallbackOutcome.INSTALLED ->
                            DiagnosticLog.append("UDP socket cannot reach its bound network; using the protected default route")
                        DefaultRouteFallbackOutcome.FAILED -> {
                            logPacketOnce(
                                "default-route-fallback",
                                "Could not switch the ZeroTier UDP socket to the default route",
                            )
                            invalidateUdpSocket(session, handle, failedChannel)
                            notifyTransportFailure(session, handle)
                        }
                        DefaultRouteFallbackOutcome.OBSOLETE -> Unit
                    }
                } finally {
                    defaultRouteFallbackPending.set(false)
                }
            }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
        if (!scheduled) defaultRouteFallbackPending.set(false)
    }

    private fun sendWirePacket(
        session: Long,
        handle: Long,
        address: ByteArray,
        port: Int,
        packet: ByteArray,
    ): Boolean {
        val socket = udp
        val channel = udpChannel
        val result = attemptWirePacketSend(
            sessionIsCurrent = { isCurrentCore(session, handle) },
            stopping = stopping::get,
            socketState = {
                when {
                    socket == null || channel == null -> WirePacketSocketState.MISSING
                    udp !== socket || udpChannel !== channel -> WirePacketSocketState.REPLACED
                    socket.isClosed || !channel.isOpen -> WirePacketSocketState.CLOSED
                    else -> WirePacketSocketState.READY
                }
            },
            send = {
                channel?.send(
                    ByteBuffer.wrap(packet),
                    InetSocketAddress(InetAddress.getByAddress(address), port),
                ) == packet.size
            },
        )
        return when (result) {
            WirePacketSendResult.Sent -> {
                clearWireSendFailure(session, handle)
                true
            }
            WirePacketSendResult.StaleSession,
            WirePacketSendResult.Stopping -> false
            WirePacketSendResult.SocketUnavailable -> {
                reportWireSendFailure(session, handle, "socket-unavailable", "No UDP socket is available")
                // A default-route fallback briefly replaces the socket; recovery already
                // owns this transition, so do not schedule a competing retry.
                if (!defaultRouteFallbackPending.get()) {
                    notifyTransportFailure(session, handle)
                }
                false
            }
            WirePacketSendResult.SocketClosed -> {
                reportWireSendFailure(session, handle, "socket-closed", "UDP socket is closed")
                if (isCurrentCore(session, handle)) {
                    invalidateUdpSocket(session, handle, channel)
                    notifyTransportFailure(session, handle)
                }
                false
            }
            WirePacketSendResult.SocketReplaced -> {
                // This is a normal race with a planned socket replacement; the Core will
                // retransmit. Reporting it as Degraded creates transient false alarms.
                logPacketOnce(
                    "socket-replaced",
                    "Dropped a UDP send because the socket was replaced; the Core will retransmit",
                )
                false
            }
            is WirePacketSendResult.Failed -> {
                if (socket != null && channel != null && udp === socket && udpChannel === channel &&
                    shouldFallbackToDefaultRoute(result.category, socketBoundToNetwork)
                ) {
                    scheduleDefaultRouteFallback(session, handle, channel, socketNetwork)
                    return false
                }
                val category = result.category.name.lowercase().replace('_', '-')
                when {
                    !result.category.isTransportStatusWorthy() -> logPacketOnce(
                        "wire-$category",
                        "UDP send failed ($category): ${result.message}; the Core will retransmit",
                    )
                    else -> reportWireSendFailure(session, handle, category, result.message)
                }
                if (result.category in RECOVERABLE_WIRE_FAILURES && isCurrentCore(session, handle)) {
                    invalidateUdpSocket(session, handle, channel)
                    notifyTransportFailure(session, handle)
                }
                false
            }
        }
    }

    private fun notifyTransportFailure(session: Long, handle: Long) {
        val recovery = synchronized(lifecycleLock) {
            if (isCurrentCore(session, handle)) networkRecovery else null
        }
        recovery?.onTransportFailure()
    }

    private fun notifyTransportSuccess(session: Long, handle: Long) {
        val recovery = synchronized(lifecycleLock) {
            if (isCurrentCore(session, handle)) networkRecovery else null
        }
        recovery?.onTransportSuccess()
    }

    private fun WirePacketFailureCategory.isTransportStatusWorthy(): Boolean = when (this) {
        // These are often per-destination or momentary and should not turn the whole
        // tunnel into "Degraded"; the Core retransmits.
        WirePacketFailureCategory.NETWORK_UNREACHABLE,
        WirePacketFailureCategory.INVALID_DESTINATION,
        WirePacketFailureCategory.SOCKET_BACKPRESSURE,
        -> false
        WirePacketFailureCategory.SOCKET_CLOSED,
        WirePacketFailureCategory.SOCKET_ERROR,
        WirePacketFailureCategory.IO_ERROR,
        WirePacketFailureCategory.CALLBACK_ERROR,
        -> true
    }

    private fun reportWireSendFailure(session: Long, handle: Long, category: String, detail: String): Boolean {
        val shouldReport = synchronized(lifecycleLock) {
            if (!isCurrentCore(session, handle) || lastWireFailureCategory == category) {
                false
            } else {
                lastWireFailureCategory = category
                true
            }
        }
        if (!shouldReport) return false
        executePacketTask {
            publishForCore(session, handle, "Degraded", "UDP send failed ($category): $detail")
        }
        return false
    }

    private fun clearWireSendFailure(session: Long, handle: Long) {
        val previousCategory = synchronized(lifecycleLock) {
            if (!isCurrentCore(session, handle)) return
            lastWireFailureCategory.also { lastWireFailureCategory = null }
        } ?: return
        executePacketTask {
            val detail = "UDP send recovered after $previousCategory"
            DiagnosticLog.append(detail)
            publishForCoreResolved(
                session,
                handle,
                detail,
                statusFor = { current ->
                    if (current.networks.values.any { it.installed }) {
                        "Connected"
                    } else {
                        "Requesting configuration"
                    }
                },
                shouldPublish = { it.status == "Degraded" },
            )
        }
        notifyTransportSuccess(session, handle)
    }

    private fun handleNodeEvent(session: Long, handle: Long, eventType: Int, message: String) {
        if (!isCurrentCore(session, handle)) return
        when (eventType) {
            0 -> publishForCore(session, handle, "Starting", "ZeroTier node initialized")
            1 -> publishForCore(session, handle, "Offline", "No upstream route currently available")
            2 -> publishForCore(session, handle, "Online", "ZeroTier upstream reachable")
            else -> if (message.isNotBlank()) publishForCore(session, handle, "Node event", message)
        }
        if (message.matches(Regex("[0-9a-f]{10}"))) {
            updateStateForCore(session, handle) { it.copy(nodeAddress = message) }
        }
    }

    private fun publishRecoveryStatus(
        session: Long,
        handle: Long,
        sequence: Long,
        detail: String,
        statusFor: (TunnelUiState) -> String?,
    ) {
        synchronized(lifecycleLock) {
            if (!isCurrentCore(session, handle)) return
            var appliedStatus: String? = null
            TunnelState.update { current ->
                val status = if (isCurrentCore(session, handle) &&
                    current.recoveryPhaseSequence == sequence
                ) {
                    statusFor(current)
                } else {
                    null
                }
                if (status != null) {
                    appliedStatus = status
                    current.withPublishedStatus(status, detail)
                } else {
                    current
                }
            }
            val status = appliedStatus ?: return
            DiagnosticLog.append("$status: $detail")
            scheduleNotificationUpdate(session)
        }
    }

    private fun publishForCore(
        session: Long,
        handle: Long,
        status: String,
        detail: String,
        transform: (TunnelUiState) -> TunnelUiState = { it },
    ): Boolean = publishForSession(session, handle, status, detail, transform)

    /** Clear transport errors without claiming connectivity before a network is installed. */
    private fun publishForCoreResolved(
        session: Long,
        handle: Long,
        detail: String,
        statusFor: (TunnelUiState) -> String,
        shouldPublish: (TunnelUiState) -> Boolean,
        transform: (TunnelUiState) -> TunnelUiState = { it },
    ): Boolean = synchronized(lifecycleLock) {
        if (!isCurrentCore(session, handle)) return@synchronized false
        var appliedStatus: String? = null
        TunnelState.update { state ->
            if (isCurrentCore(session, handle) && shouldPublish(state)) {
                val status = statusFor(state)
                appliedStatus = status
                transform(state.withPublishedStatus(status, detail))
            } else {
                appliedStatus = null
                state
            }
        }
        val status = appliedStatus ?: return@synchronized false
        DiagnosticLog.append("$status: $detail")
        scheduleNotificationUpdate(session)
        true
    }

    private fun publishForSession(
        session: Long,
        handle: Long?,
        status: String,
        detail: String,
        transform: (TunnelUiState) -> TunnelUiState = { it },
    ): Boolean = synchronized(lifecycleLock) {
        val current = if (handle == null) isCurrentSession(session) else isCurrentCore(session, handle)
        if (!current) return@synchronized false
        TunnelState.update { state ->
            val stillCurrent = if (handle == null) isCurrentSession(session) else isCurrentCore(session, handle)
            if (stillCurrent) {
                transform(state.withPublishedStatus(status, detail))
            } else {
                state
            }
        }
        DiagnosticLog.append("$status: $detail")
        scheduleNotificationUpdate(session)
        true
    }

    private fun updateStateForCore(
        session: Long,
        handle: Long,
        transform: (TunnelUiState) -> TunnelUiState,
    ): Boolean = synchronized(lifecycleLock) {
        if (!isCurrentCore(session, handle)) return@synchronized false
        var applied = false
        TunnelState.update { state ->
            if (isCurrentCore(session, handle)) {
                applied = true
                transform(state)
            } else {
                applied = false
                state
            }
        }
        applied
    }

    private fun publish(status: String, detail: String, transform: (TunnelUiState) -> TunnelUiState = { it }) {
        synchronized(lifecycleLock) {
            TunnelState.update {
                transform(it.withPublishedStatus(status, detail))
            }
            DiagnosticLog.append("$status: $detail")
            scheduleNotificationUpdate(sessionGeneration.get())
        }
    }

    private fun TunnelUiState.withPublishedStatus(status: String, detail: String): TunnelUiState {
        val updatedError = when (status) {
            "Failed", "Tunnel error", "Configuration error" -> detail
            "Starting", "Reconnecting", "Requesting configuration", "Connected", "Online" -> null
            else -> lastError
        }
        return copy(status = status, detail = detail, lastError = updatedError)
    }

    private fun scheduleNotificationUpdate(session: Long) {
        mainHandler.post {
            if (sessionGeneration.get() != session || stopping.get()) return@post
            updateNotification(TunnelState.state.value.status)
        }
    }

    private fun updateNotification(status: String) {
        val manager = getSystemService(NotificationManager::class.java)
        createChannel(manager)
        manager.notify(NOTIFICATION_ID, notification(notificationStatusText(status)))
    }

    private fun notificationStatusText(status: String): String = getString(
        when (status) {
            "Starting" -> R.string.notification_starting
            "Switching network" -> R.string.notification_switching
            "Requesting configuration" -> R.string.notification_requesting_config
            "Connected" -> R.string.notification_connected
            "Disconnected" -> R.string.notification_disconnected
            "Degraded" -> R.string.notification_degraded
            "Reconnecting" -> R.string.notification_reconnecting
            "Offline" -> R.string.notification_offline
            "Online" -> R.string.notification_online
            "Failed" -> R.string.notification_failed
            "Configuration error" -> R.string.notification_configuration_error
            "Tunnel error" -> R.string.notification_tunnel_error
            "Access denied" -> R.string.notification_access_denied
            "Network not found" -> R.string.notification_not_found
            "Port error" -> R.string.notification_port_error
            "Client too old" -> R.string.notification_client_too_old
            "Authentication required" -> R.string.notification_auth_required
            "Network pending" -> R.string.notification_pending
            "Node event" -> R.string.notification_node_event
            else -> R.string.notification_unknown
        },
    )

    private fun notification(text: String): Notification {
        val launch = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // Go through the automation controller, exactly like the home screen's power
        // action: a direct ACTION_DISCONNECT would stop the session but leave a
        // mobile-data auto-connect armed, so the VPN could come straight back.
        val disconnectIntent = Intent(this, nova.lunavane.automation.AutomationActionReceiver::class.java)
            .setAction(nova.lunavane.automation.AutomationActionReceiver.ACTION_MANUAL_DISCONNECT)
        val disconnect = PendingIntent.getBroadcast(
            this,
            DISCONNECT_REQUEST_CODE,
            disconnectIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(launch)
            .setOngoing(!stopping.get())
            .addAction(0, getString(R.string.action_disconnect), disconnect)
            .build()
    }

    private fun createChannel(manager: NotificationManager) {
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    @Synchronized
    private fun stopTunnel(
        keepForeground: Boolean = false,
        expectedSession: Long? = null,
        stopRequestId: Long = 0L,
        // True when the service immediately starts a successor session. Kept separate
        // from keepForeground: onDestroy()/onRevoke() stop while foreground but must
        // still report the runtime as stopped.
        internalRestart: Boolean = false,
    ) {
        cancelPendingNetworkSwitchReconnect()
        networkSwitchDebouncePending.set(false)
        var stoppedGeneration = 0L
        val handleToStop = synchronized(lifecycleLock) {
            if (expectedSession != null && sessionGeneration.get() != expectedSession) return
            stoppedGeneration = sessionGeneration.incrementAndGet()
            scheduledTunSession = null
            reconciledTargets = null
            // No prefix or revision from the old session may be captured by the next.
            physicalLanExclusions.reset()
            if (!keepForeground) targets = NetworkTargets()
            selectedNetwork = null
            lastBoundNetwork = null
            activeUnderlayWasLost = false
            networkSwitchRestartPending.set(false)
            if (!stopping.compareAndSet(false, true)) null else coreHandle.take()
        }
        synchronized(networkSwitchStateLock) {
            hasObservedCandidateKey = false
            lastObservedCandidateKey = null
        }
        if (handleToStop == null) {
            synchronized(lifecycleLock) {
                TunnelState.reset()
                TunnelState.update {
                    it.copy(
                        sessionStopGeneration = stoppedGeneration,
                        coreStopComplete = false,
                    )
                }
            }
            val queued = executeCoreTask {
                completeStop(stoppedGeneration, stopRequestId, internalRestart)
            }
            if (!queued) completeStop(stoppedGeneration, stopRequestId, internalRestart)
            if (!keepForeground) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return
        }
        clearUnderlyingNetworksAfterStop()
        networkRecovery?.stop()
        networkRecovery = null
        val manager = getSystemService(ConnectivityManager::class.java)
        val callback = synchronized(networkCallbackLock) {
            val current = networkCallback
            networkCallback = null
            current
        }
        runCatching { callback?.let(manager::unregisterNetworkCallback) }
        synchronized(networkCandidateLock) {
            networkCandidates.clear()
            networkObservations.clear()
        }
        synchronized(udpSocketLock) {
            selectedNetwork = null
            lastBindFallbackNanos = 0L
            sessionBoundNetworks.clear()
            closeUdpSocketLocked()
        }
        closeTunInterface()
        val retired = synchronized(lifecycleLock) {
            contexts.values.toList().also { contexts.clear() }
        }
        retired.forEach { it.configured?.port?.close() }
        packetDiagnosticKeys.clear()
        lastWireFailureCategory = null
        synchronized(lifecycleLock) {
            TunnelState.reset()
            TunnelState.update {
                it.copy(
                    sessionStopGeneration = stoppedGeneration,
                    coreStopComplete = false,
                )
            }
        }
        val queued = executeCoreTask {
            try {
                retired.forEach { runCatching { NativeCore.leave(handleToStop, it.text) } }
                runCatching { NativeCore.destroy(handleToStop) }
            } finally {
                coreHandle.clearIf(handleToStop)
                completeStop(stoppedGeneration, stopRequestId, internalRestart)
            }
        }
        if (!queued) {
            runCatching { NativeCore.destroy(handleToStop) }
            coreHandle.clearIf(handleToStop)
            completeStop(stoppedGeneration, stopRequestId, internalRestart)
        }
        DiagnosticLog.append("Tunnel stopped")
        if (!keepForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun completeStop(
        stoppedGeneration: Long,
        stopRequestId: Long,
        internalRestart: Boolean = false,
    ) {
        // Internal restarts (underlay switch, Planet change) stop the old Core but keep the
        // service and immediately start a new session generation. Reporting "stopped" here
        // would make automation believe the VPN is gone, so a trusted-Wi-Fi suspension could
        // be missed or an extra connect issued. Only a stop that left no successor session
        // reports the runtime as not running. The generation gate also keeps a stale cleanup
        // task from overwriting a newer session's state.
        val reportStopped = !internalRestart && synchronized(lifecycleLock) {
            stopping.get() && sessionGeneration.get() == stoppedGeneration
        }
        if (reportStopped) {
            // The session really ended, so the automation monitor must fall back to
            // Android's default network instead of a binding that no longer exists.
            // An internal restart keeps the previous binding on purpose.
            ConnectionAutomationRuntime.notifyUnderlayBinding(null, null)
            ConnectionAutomationRuntime.notifyVpnRunning(this, false)
        }
        TunnelState.update { current ->
            val completed = maxOf(current.sessionStopCompletedGeneration, stoppedGeneration)
            current.copy(
                sessionStopCompletedGeneration = completed,
                sessionStopCompletedRequestId = maxOf(
                    current.sessionStopCompletedRequestId,
                    stopRequestId,
                ),
                // Only a real termination ends an in-flight CONNECT. An internal
                // restart immediately creates a successor session with the same
                // intent to be running, so it must not report the start as lost.
                stoppedConnectRequestId = if (reportStopped) {
                    maxOf(current.stoppedConnectRequestId, current.connectRequestId)
                } else {
                    current.stoppedConnectRequestId
                },
                coreStopComplete = completed >= current.sessionStopGeneration,
            )
        }
    }

    override fun onRevoke() {
        ConnectionAutomationRuntime.notifyVpnAuthorization(this, false)
        stopTunnel()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopTunnel()
        networkConfigExecutor.shutdown()
        networkAttemptExecutor.shutdownNow()
        coreExecutor.shutdown()
        packetExecutor.shutdown()
        recoveryExecutor.shutdownNow()
        super.onDestroy()
    }


}
