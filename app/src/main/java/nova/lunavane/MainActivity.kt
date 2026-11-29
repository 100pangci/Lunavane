package nova.lunavane

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import nova.lunavane.ui.AppearanceSettings
import nova.lunavane.ui.LunavaneApp
import nova.lunavane.ui.NovaTheme
import nova.lunavane.ui.ThemeMode
import nova.lunavane.ui.isValidMoonSeed
import nova.lunavane.ui.isValidMoonWorldId
import nova.lunavane.vpn.ZeroTierVpnService
import nova.lunavane.vpn.stopRequestCompleted
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

class MainActivity : ComponentActivity() {
    private companion object {
        const val PREFERENCES = "nova"
        const val KEY_THEME_MODE = "appearanceMode"
        const val KEY_DYNAMIC_COLOR = "dynamicColor"
        const val ACTION_TIMEOUT_MILLIS = 10_000L
        val operationIds = AtomicLong()
    }

    private enum class PendingKind {
        CONNECT,
        SYNC,
        DISCONNECT,
    }

    private data class PendingAction(
        val kind: PendingKind,
        val requestId: Long = 0L,
        val networkId: String = "",
        val deleteNetworkId: String = "",
    )

    private val preferences by lazy { getSharedPreferences(PREFERENCES, MODE_PRIVATE) }
    private val networkProfiles = MutableStateFlow(NetworkProfileState())
    private val pendingAction = MutableStateFlow<PendingAction?>(null)
    private val permissionPending = MutableStateFlow(false)
    private val permissionDenied = MutableStateFlow(false)
    private val appearance = MutableStateFlow(AppearanceSettings())
    private val markedUsedNetworkIds = mutableSetOf<String>()
    private var routeRuleSyncPending = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        networkProfiles.value = NetworkProfileStore.read(this)
        appearance.value = readAppearance()
        enableEdgeToEdge()
        TunnelState.update { it.copy(moonSeeds = MoonStore.read(this)) }
        setContent {
            val appearanceState by appearance.collectAsState()
            NovaTheme(
                themeMode = appearanceState.themeMode,
                dynamicColor = appearanceState.dynamicColor,
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    val state by TunnelState.state.collectAsState()
                    val diagnostics by DiagnosticLog.entries.collectAsState()
                    val profileState by networkProfiles.collectAsState()
                    val pending by pendingAction.collectAsState()
                    val awaitingPermission by permissionPending.collectAsState()
                    val wasPermissionDenied by permissionDenied.collectAsState()

                    LaunchedEffect(
                        state.tunnelActive,
                        state.lastError,
                        state.status,
                        state.nodeReady,
                        state.nodeState,
                        state.recoveryPhase,
                        state.connectRequestId,
                        state.networkSyncRequestId,
                        state.networks,
                        state.sessionStopCompletedRequestId,
                        pending,
                    ) {
                        val action = pending ?: return@LaunchedEffect
                        when (action.kind) {
                            PendingKind.CONNECT -> {
                                if (state.connectRequestId == action.requestId &&
                                    (state.nodeReady || state.needsConnectionRetry())
                                ) {
                                    finishAction(action)
                                }
                            }
                            PendingKind.SYNC -> {
                                val acknowledged = state.networkSyncRequestId == action.requestId
                                val targetGone = action.deleteNetworkId.isBlank() ||
                                    state.networks[action.deleteNetworkId] == null
                                if (acknowledged && targetGone) {
                                    if (action.deleteNetworkId.isNotBlank()) {
                                        removeSavedNetwork(action.deleteNetworkId)
                                    }
                                    finishAction(action)
                                }
                            }
                            PendingKind.DISCONNECT -> {
                                if (stopRequestCompleted(
                                        action.requestId,
                                        state.sessionStopCompletedRequestId,
                                    )
                                ) {
                                    finishAction(action)
                                }
                            }
                        }
                    }
                    LaunchedEffect(
                        state.tunnelActive,
                        state.networkId,
                        state.networkState,
                        state.targetNetworkIds,
                        state.networks,
                    ) {
                        val authorizedIds = if (state.networks.isNotEmpty() ||
                            state.targetNetworkIds.isNotEmpty()
                        ) {
                            state.networks.values
                                .filter { it.installed && it.state == VirtualNetworkState.AUTHORIZED }
                                .map(NetworkRuntimeUiState::networkId)
                        } else if (state.tunnelActive &&
                            state.networkState == VirtualNetworkState.AUTHORIZED
                        ) {
                            listOf(state.networkId)
                        } else {
                            emptyList()
                        }
                        authorizedIds.forEach { networkId ->
                            if (networkId.isNotBlank() && markedUsedNetworkIds.add(networkId)) {
                                NetworkProfileStore.markUsed(this@MainActivity, networkId)?.let { updated ->
                                    networkProfiles.value = updated
                                }
                            }
                        }
                    }
                    LaunchedEffect(pending, awaitingPermission) {
                        val action = pending ?: return@LaunchedEffect
                        if (awaitingPermission) return@LaunchedEffect
                        delay(ACTION_TIMEOUT_MILLIS)
                        if (action.deleteNetworkId.isNotBlank()) {
                            DiagnosticLog.append(
                                "Timed out waiting for network ${action.deleteNetworkId} to leave; the saved profile was kept",
                            )
                        }
                        finishAction(action)
                    }

                    LunavaneApp(
                        state = state,
                        diagnostics = diagnostics,
                        profiles = profileState.profiles,
                        enabledNetworkIds = profileState.enabledNetworkIds,
                        routeRules = profileState.routeRules,
                        actionPending = pending != null,
                        pendingNetworkId = pending?.networkId.orEmpty(),
                        permissionDenied = wasPermissionDenied,
                        themeMode = appearanceState.themeMode,
                        dynamicColor = appearanceState.dynamicColor,
                        dynamicColorSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
                        appVersion = BuildConfig.VERSION_NAME,
                        onThemeModeChange = ::setThemeMode,
                        onDynamicColorChange = ::setDynamicColor,
                        onConnect = ::connectAll,
                        onDisconnect = ::disconnectAll,
                        onSetNetworkEnabled = ::setNetworkEnabled,
                        onRetryNetwork = ::retryNetwork,
                        onSetRouteRule = ::setRouteRule,
                        onAddNetwork = ::addNetwork,
                        onRenameNetwork = ::renameNetwork,
                        onDeleteNetwork = ::deleteNetwork,
                        onMoveNetwork = ::moveNetwork,
                        onOrbit = ::requestOrbit,
                        onDeorbit = ::requestDeorbit,
                        onRemoveMoonLocally = ::removeMoonLocally,
                        onClearDiagnostics = DiagnosticLog::clear,
                    )
                }
            }
        }
    }

    private fun beginAction(
        kind: PendingKind,
        networkId: String = "",
        deleteNetworkId: String = "",
    ): PendingAction? {
        val action = PendingAction(
            kind = kind,
            requestId = operationIds.incrementAndGet(),
            networkId = networkId,
            deleteNetworkId = deleteNetworkId,
        )
        var claimed = false
        pendingAction.update { current ->
            if (current == null) {
                claimed = true
                action
            } else {
                current
            }
        }
        return if (claimed) action else null
    }

    private fun finishAction(expected: PendingAction? = null) {
        var finished = false
        pendingAction.update { current ->
            if (current != null && (expected == null || current == expected)) {
                finished = true
                null
            } else {
                current
            }
        }
        if (finished) {
            val needsRouteSync = routeRuleSyncPending && TunnelState.state.value.tunnelActive
            routeRuleSyncPending = false
            if (needsRouteSync) sendFireAndForgetSync()
        }
    }

    /**
     * Starts the session for every enabled network. An empty enabled set is never
     * silently populated: the UI sends the user to the Networks tab instead so the
     * explicit disable decisions stay intact.
     */
    private fun connectAll() {
        val action = beginAction(PendingKind.CONNECT) ?: return
        val profiles = NetworkProfileStore.read(this)
        if (profiles.profiles.isEmpty() || profiles.enabledNetworkIds.isEmpty()) {
            DiagnosticLog.append("No enabled network is available to connect")
            finishAction(action)
            return
        }
        applyNetworkProfileState(profiles)
        permissionDenied.value = false
        TunnelState.clearError()
        if (TunnelState.state.value.tunnelActive) {
            startTunnel(action)
        } else {
            requestNotificationPermissionThenVpn()
        }
    }

    /**
     * Enables or disables one network's membership. Enabling an inactive session asks
     * for VPN permission and starts the session; changing a running session is applied
     * with a network sync instead of stopping the tunnel.
     */
    private fun setNetworkEnabled(networkId: String, enabled: Boolean) {
        val normalized = normalizeNetworkId(networkId) ?: return
        val inSession = TunnelState.state.value.tunnelActive
        val action = beginAction(
            kind = if (enabled && !inSession) PendingKind.CONNECT else PendingKind.SYNC,
            networkId = normalized,
        ) ?: return
        val updated = NetworkProfileStore.setEnabled(this, normalized, enabled) ?: run {
            DiagnosticLog.append("Could not update network $normalized")
            finishAction(action)
            return
        }
        applyNetworkProfileState(updated)
        permissionDenied.value = false
        if (enabled) TunnelState.clearError()
        when {
            inSession -> sendSyncRequest(action.requestId)
            enabled -> requestNotificationPermissionThenVpn()
            else -> finishAction(action)
        }
    }

    private fun retryNetwork(networkId: String) {
        val normalized = normalizeNetworkId(networkId) ?: return
        if (normalized !in networkProfiles.value.enabledNetworkIds) {
            setNetworkEnabled(normalized, true)
            return
        }
        if (!TunnelState.state.value.tunnelActive) {
            connectAll()
            return
        }
        val action = beginAction(PendingKind.SYNC, networkId = normalized) ?: return
        permissionDenied.value = false
        sendSyncRequest(action.requestId, retryNetworkId = normalized)
    }

    private fun disconnectAll() {
        val action = beginAction(PendingKind.DISCONNECT) ?: return
        permissionDenied.value = false
        TunnelState.clearError()
        val started = runCatching {
            startService(
                Intent(this, ZeroTierVpnService::class.java)
                    .setAction(ZeroTierVpnService.ACTION_DISCONNECT)
                    .putExtra(ZeroTierVpnService.EXTRA_STOP_REQUEST_ID, action.requestId),
            )
        }.onFailure {
            DiagnosticLog.append("Could not stop the VPN service: ${it.message}")
        }.isSuccess
        if (!started) finishAction(action)
    }

    /**
     * Deleting an enabled or running network first removes it from the desired set and
     * waits for the service to finish TUN cleanup before dropping the saved profile.
     */
    private fun deleteNetwork(networkId: String) {
        val normalized = normalizeNetworkId(networkId) ?: return
        val profiles = networkProfiles.value
        val enabled = normalized in profiles.enabledNetworkIds
        val tunnel = TunnelState.state.value
        val legacyActive = tunnel.networks.isEmpty() &&
            tunnel.targetNetworkIds.isEmpty() &&
            tunnel.tunnelActive &&
            tunnel.networkId == normalized
        val runtimePresent = normalized in tunnel.networks || legacyActive
        if (!enabled && !runtimePresent) {
            removeSavedNetwork(normalized)
            return
        }
        if (!tunnel.tunnelActive) {
            if (enabled) {
                NetworkProfileStore.setEnabled(this, normalized, false)
                    ?.let(::applyNetworkProfileState)
            }
            removeSavedNetwork(normalized)
            return
        }
        val action = beginAction(
            kind = PendingKind.SYNC,
            networkId = normalized,
            deleteNetworkId = normalized,
        ) ?: return
        val updated = NetworkProfileStore.setEnabled(this, normalized, false) ?: run {
            DiagnosticLog.append("Could not disable network $normalized before deleting it")
            finishAction(action)
            return
        }
        applyNetworkProfileState(updated)
        sendSyncRequest(action.requestId)
    }

    private fun addNetwork(networkId: String, name: String): Boolean {
        val normalized = normalizeNetworkId(networkId) ?: return false
        val updated = NetworkProfileStore.add(this, normalized, name) ?: return false
        applyNetworkProfileState(updated)
        return true
    }

    private fun renameNetwork(networkId: String, name: String): Boolean {
        val updated = NetworkProfileStore.rename(this, networkId, name) ?: return false
        applyNetworkProfileState(updated)
        return true
    }

    private fun moveNetwork(networkId: String, offset: Int) {
        NetworkProfileStore.move(this, networkId, offset)?.let(::applyNetworkProfileState)
    }

    private fun removeSavedNetwork(networkId: String) {
        val updated = NetworkProfileStore.remove(this, networkId)
        if (updated == null) {
            DiagnosticLog.append("Could not delete saved network $networkId")
        } else {
            applyNetworkProfileState(updated)
            // Removing the profile also drops route rules that targeted it.
            if (TunnelState.state.value.tunnelActive) {
                if (pendingAction.value == null) {
                    sendFireAndForgetSync()
                } else {
                    routeRuleSyncPending = true
                }
            }
        }
    }

    private fun setRouteRule(key: String, networkId: String?): Boolean {
        val updated = NetworkProfileStore.setRouteRule(this, key, networkId) ?: return false
        applyNetworkProfileState(updated)
        if (TunnelState.state.value.tunnelActive) {
            if (pendingAction.value == null) {
                sendFireAndForgetSync()
            } else {
                routeRuleSyncPending = true
            }
        }
        return true
    }

    private fun applyNetworkProfileState(state: NetworkProfileState) {
        networkProfiles.value = state
    }

    private fun requestNotificationPermissionThenVpn() {
        if (pendingAction.value?.kind != PendingKind.CONNECT) return
        val alreadyGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (alreadyGranted) {
            requestVpnPermission()
            return
        }
        permissionPending.value = true
        val launched = runCatching {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }.isSuccess
        if (!launched) {
            permissionPending.value = false
            DiagnosticLog.append("Could not request notification permission; continuing without notification access")
            requestVpnPermission()
        }
    }

    private fun requestVpnPermission() {
        if (pendingAction.value?.kind != PendingKind.CONNECT) return
        val permissionIntent = VpnService.prepare(this)
        if (permissionIntent != null) {
            permissionPending.value = true
            val launched = runCatching {
                vpnPermission.launch(permissionIntent)
            }.isSuccess
            if (!launched) {
                permissionPending.value = false
                markPermissionDenied()
                finishAction()
            }
        } else {
            pendingAction.value?.let(::startTunnel)
        }
    }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        permissionPending.value = false
        DiagnosticLog.append(
            if (granted) {
                "Notification permission granted"
            } else {
                "Notification permission was not granted; continuing without notification access"
            },
        )
        requestVpnPermission()
    }

    private val vpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        permissionPending.value = false
        if (it.resultCode == RESULT_OK) {
            pendingAction.value?.let(::startTunnel)
        } else {
            markPermissionDenied()
            finishAction()
        }
    }

    private fun markPermissionDenied() {
        permissionDenied.value = true
        DiagnosticLog.append("VPN permission was not granted")
    }

    private fun startTunnel(action: PendingAction) {
        if (action.kind != PendingKind.CONNECT) return
        val intent = Intent(this, ZeroTierVpnService::class.java)
            .setAction(ZeroTierVpnService.ACTION_CONNECT)
            .putExtra(ZeroTierVpnService.EXTRA_CONNECT_REQUEST_ID, action.requestId)
        val started = runCatching {
            ContextCompat.startForegroundService(this, intent)
        }.onFailure { exception ->
            val message = exception.message ?: "Unable to start the VPN service"
            DiagnosticLog.append("Could not start the VPN service: $message")
            TunnelState.update {
                it.copy(
                    status = "Failed",
                    detail = message,
                    lastError = message,
                    connectRequestId = action.requestId,
                )
            }
        }.isSuccess
        if (!started) finishAction(action)
    }

    private fun sendSyncRequest(requestId: Long, retryNetworkId: String = "") {
        val intent = Intent(this, ZeroTierVpnService::class.java)
            .setAction(ZeroTierVpnService.ACTION_SYNC_NETWORKS)
            .putExtra(ZeroTierVpnService.EXTRA_SYNC_REQUEST_ID, requestId)
        if (retryNetworkId.isNotBlank()) {
            intent.putExtra(ZeroTierVpnService.EXTRA_NETWORK_ID, retryNetworkId)
        }
        val started = runCatching {
            startService(intent)
        }.onFailure {
            DiagnosticLog.append("Could not sync networks with the VPN service: ${it.message}")
        }.isSuccess
        if (!started) finishAction()
    }

    private fun sendFireAndForgetSync() {
        val intent = Intent(this, ZeroTierVpnService::class.java)
            .setAction(ZeroTierVpnService.ACTION_SYNC_NETWORKS)
            .putExtra(
                ZeroTierVpnService.EXTRA_SYNC_REQUEST_ID,
                operationIds.incrementAndGet(),
            )
        runCatching {
            startService(intent)
        }.onFailure {
            DiagnosticLog.append("Could not apply route rules to the VPN service: ${it.message}")
        }
    }

    private fun requestOrbit(worldId: String, seed: String) {
        if (!isValidMoonWorldId(worldId) || !isValidMoonSeed(seed)) {
            publishLocalMoonOperation(
                getString(R.string.moon_orbit_invalid),
                MoonOperation(MoonOperationType.ORBIT, MoonOperationOutcome.INVALID_INPUT),
            )
            return
        }
        if (!TunnelState.state.value.tunnelActive || !TunnelState.state.value.nodeReady) {
            val entry = MoonSeed(worldId.lowercase(), seed.lowercase())
            val stored = MoonStore.upsert(this, entry)
            publishLocalMoonOperation(
                if (stored.persisted) {
                    getString(R.string.moon_orbit_saved_pending)
                } else {
                    getString(R.string.moon_save_failed)
                },
                MoonOperation(
                    type = MoonOperationType.ORBIT,
                    outcome = offlineMoonSaveOutcome(stored.persisted),
                    worldId = entry.worldId,
                    seed = entry.seed,
                    succeeded = if (stored.persisted) 1 else 0,
                ),
                if (stored.persisted) stored.entries else MoonStore.read(this),
            )
            return
        }
        startService(
            Intent(this, ZeroTierVpnService::class.java)
                .setAction(ZeroTierVpnService.ACTION_ORBIT)
                .putExtra(ZeroTierVpnService.EXTRA_MOON_WORLD_ID, worldId)
                .putExtra(ZeroTierVpnService.EXTRA_MOON_SEED, seed),
        )
    }

    private fun requestDeorbit(worldId: String) {
        startService(
            Intent(this, ZeroTierVpnService::class.java)
                .setAction(ZeroTierVpnService.ACTION_DEORBIT)
                .putExtra(ZeroTierVpnService.EXTRA_MOON_WORLD_ID, worldId),
        )
    }

    private fun removeMoonLocally(worldId: String) {
        if (!isValidMoonWorldId(worldId)) return
        val result = MoonStore.remove(this, worldId.lowercase())
        publishLocalMoonOperation(
            if (result.persisted) {
                getString(R.string.moon_local_remove_accepted)
            } else {
                getString(R.string.moon_local_remove_failed)
            },
            MoonOperation(
                type = MoonOperationType.LOCAL_REMOVE,
                outcome = localMoonRemovalOutcome(result.persisted),
                worldId = worldId.lowercase(),
                succeeded = if (result.persisted) 1 else 0,
            ),
            if (result.persisted) result.entries else MoonStore.read(this),
        )
    }

    private fun publishLocalMoonOperation(
        message: String,
        operation: MoonOperation,
        entries: List<MoonSeed> = TunnelState.state.value.moonSeeds,
    ) {
        TunnelState.update {
            it.copy(
                moonSeeds = entries,
                moonMessage = message,
                moonOperation = operation,
            )
        }
        DiagnosticLog.append("Moon: $message")
    }

    private fun readAppearance(): AppearanceSettings {
        val savedMode = preferences.getString(KEY_THEME_MODE, null)
        val themeMode = ThemeMode.entries.firstOrNull { it.name == savedMode } ?: ThemeMode.SYSTEM
        return AppearanceSettings(
            themeMode = themeMode,
            dynamicColor = preferences.getBoolean(KEY_DYNAMIC_COLOR, true),
        )
    }

    private fun setThemeMode(mode: ThemeMode) {
        preferences.edit { putString(KEY_THEME_MODE, mode.name) }
        appearance.update { it.copy(themeMode = mode) }
    }

    private fun setDynamicColor(enabled: Boolean) {
        preferences.edit { putBoolean(KEY_DYNAMIC_COLOR, enabled) }
        appearance.update { it.copy(dynamicColor = enabled) }
    }
}
