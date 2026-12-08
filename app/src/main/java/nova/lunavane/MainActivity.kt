package nova.lunavane

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import nova.lunavane.core.NativeCore
import nova.lunavane.ui.AppearanceSettings
import nova.lunavane.ui.LunavaneApp
import nova.lunavane.ui.NovaTheme
import nova.lunavane.ui.ThemeMode
import nova.lunavane.ui.isValidMoonSeed
import nova.lunavane.ui.isValidMoonWorldId
import nova.lunavane.automation.AutomationAppVisibility
import nova.lunavane.automation.AutomationState
import nova.lunavane.automation.ConnectionAutomationRuntime
import nova.lunavane.automation.ConnectionAutomationSnapshot
import nova.lunavane.automation.ConnectionAutomationStore
import nova.lunavane.automation.TrustedWifiProfile
import nova.lunavane.automation.WifiIdentityReader
import nova.lunavane.automation.removeTrustedProfile
import nova.lunavane.automation.upsertTrustedProfile
import nova.lunavane.vpn.TrafficRoutingConfig
import nova.lunavane.vpn.ZeroTierVpnService
import nova.lunavane.vpn.stopRequestCompleted
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class MainActivity : ComponentActivity() {
    private companion object {
        const val PREFERENCES = "nova"
        const val KEY_THEME_MODE = "appearanceMode"
        const val KEY_DYNAMIC_COLOR = "dynamicColor"
        const val KEY_WORLD_DOCUMENT_KIND = "worldDocumentKind"
        const val ACTION_TIMEOUT_MILLIS = 10_000L
        const val START_WAIT_TIMEOUT_MILLIS = 20_000L
        const val CONNECT_TIMEOUT_MILLIS = 25_000L
        val operationIds = AtomicLong()
    }

    private enum class PendingKind {
        CONNECT,
        SYNC,
        DISCONNECT,
    }

    private enum class WorldDocumentKind {
        PLANET,
        MOON,
    }

    private data class PendingAction(
        val kind: PendingKind,
        val requestId: Long = 0L,
        val networkId: String = "",
        val deleteNetworkId: String = "",
    )

    private val preferences by lazy { getSharedPreferences(PREFERENCES, MODE_PRIVATE) }
    private val networkProfiles = MutableStateFlow(NetworkProfileState())
    private val trafficRouting = MutableStateFlow(TrafficRoutingConfig())
    private val installedApplications = MutableStateFlow(InstalledApplicationList())
    private val configurationImportPreview = MutableStateFlow<ConfigurationImportSession?>(null)
    private val configurationImportError = MutableStateFlow<String?>(null)

    /**
     * Whether the last configuration message is an error. Kept as typed state so the
     * screen never has to compare localized strings to decide a colour.
     */
    private val configurationMessageIsError = MutableStateFlow(false)
    private val packageLoadExecutor = Executors.newSingleThreadExecutor()
    private val packageLoadSequence = AtomicLong()
    private val configurationIoExecutor = Executors.newSingleThreadExecutor()
    private val configurationIoSequence = AtomicLong()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingAction = MutableStateFlow<PendingAction?>(null)
    private val permissionPending = MutableStateFlow(false)
    private val permissionDenied = MutableStateFlow(false)
    private val appearance = MutableStateFlow(AppearanceSettings())
    private val bootSettings = MutableStateFlow(BootStartupSettings())
    private val automationSnapshot = MutableStateFlow(ConnectionAutomationSnapshot())
    private val automationState = MutableStateFlow(AutomationState())
    private val automationBlocked = MutableStateFlow<String?>(null)
    private val trafficRoutingApplying = MutableStateFlow(false)
    private val trafficRoutingApplyFailed = MutableStateFlow(false)
    private var trafficRoutingSyncRequestId = 0L
    private val wifiPermissionDenied = MutableStateFlow(false)
    private val wifiLocationOff = MutableStateFlow(false)
    private val wifiBackgroundLocationMissing = MutableStateFlow(false)
    private val bootNotice = MutableStateFlow<BootStartupNotice?>(null)
    private val infrastructure = MutableStateFlow(InfrastructureSnapshot(false, null))
    private val markedUsedNetworkIds = mutableSetOf<String>()
    private var routeRuleSyncPending = false
    private var pendingWorldDocumentKind = WorldDocumentKind.PLANET
    private var pendingExportBytes: ByteArray? = null
    private var pendingConfigurationExportBytes: ByteArray? = null

    private val configurationDocumentPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importConfigurationDocument(uri)
    }
    private val configurationDocumentWriter = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) writeConfigurationDocument(uri)
        else pendingConfigurationExportBytes = null
    }

    private val worldDocumentPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importWorldDocument(uri, pendingWorldDocumentKind)
    }
    private val worldDocumentWriter = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        if (uri != null) writeWorldDocument(uri)
        else pendingExportBytes = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingWorldDocumentKind = savedInstanceState
            ?.getString(KEY_WORLD_DOCUMENT_KIND)
            ?.let { runCatching { WorldDocumentKind.valueOf(it) }.getOrNull() }
            ?: WorldDocumentKind.PLANET
        networkProfiles.value = NetworkProfileStore.read(this)
        val routingLoad = TrafficRoutingStore.load(this)
        trafficRouting.value = routingLoad.config
        routingLoad.error?.let(DiagnosticLog::append)
        loadInstalledApplications()
        appearance.value = readAppearance()
        bootSettings.value = BootStartupStore.read(this)
        bootNotice.value = BootStartupStore.pendingNotice(this)
        infrastructure.value = WorldInfrastructureStore.snapshot(this)
        automationSnapshot.value = ConnectionAutomationStore.read(this)
        val automationController = ConnectionAutomationRuntime.ensureStarted(this)
        automationState.value = automationController.currentState
        updateWifiPermissionState()
        enableEdgeToEdge()
        TunnelState.update {
            it.copy(
                moonSeeds = MoonStore.read(this),
                importedMoonIds = MoonStore.readImportedWorldIds(this),
            )
        }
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
                    val trafficRoutingState by trafficRouting.collectAsState()
                    val installedApplicationsState by installedApplications.collectAsState()
                    val configurationPreviewState by configurationImportPreview.collectAsState()
                    val configurationErrorState by configurationImportError.collectAsState()
                    val configurationErrorIsFailure by configurationMessageIsError.collectAsState()
                    val pending by pendingAction.collectAsState()
                    val awaitingPermission by permissionPending.collectAsState()
                    val wasPermissionDenied by permissionDenied.collectAsState()
                    val bootSettingsState by bootSettings.collectAsState()
                    val bootNoticeState by bootNotice.collectAsState()
                    val infrastructureState by infrastructure.collectAsState()
                    val automationSettingsState by automationSnapshot.collectAsState()
                    val wifiDeniedState by wifiPermissionDenied.collectAsState()
                    val wifiLocationOffState by wifiLocationOff.collectAsState()
                    val wifiBackgroundMissingState by wifiBackgroundLocationMissing.collectAsState()
                    val automationController = remember {
                        ConnectionAutomationRuntime.ensureStarted(this@MainActivity)
                    }
                    val automationRuntime by automationController.state.collectAsState()
                    val automationBlockedState by automationController.blocked.collectAsState()
                    val automationListenerBlockedState by automationController.listenerBlocked.collectAsState()
                    val trafficRoutingApplyingState by trafficRoutingApplying.collectAsState()
                    val trafficRoutingApplyFailedState by trafficRoutingApplyFailed.collectAsState()
                    LaunchedEffect(automationRuntime) {
                        automationState.value = automationRuntime
                    }

                    LaunchedEffect(state.infrastructureMessage, state.importedMoonIds) {
                        if (state.infrastructureMessage.isNotBlank()) {
                            infrastructure.value = WorldInfrastructureStore.snapshot(this@MainActivity)
                        }
                    }

                    LaunchedEffect(
                        state.tunnelActive,
                        state.lastError,
                        state.status,
                        state.nodeReady,
                        state.nodeState,
                        state.recoveryPhase,
                        state.connectRequestId,
                        state.stoppedConnectRequestId,
                        state.operationFailureRequestId,
                        state.operationFailureKind,
                        state.operationFailureMessage,
                        state.networkSyncRequestId,
                        state.networks,
                        state.sessionStopCompletedRequestId,
                        pending,
                    ) {
                        val action = pending ?: return@LaunchedEffect
                        val failureKind = when (action.kind) {
                            PendingKind.CONNECT -> "CONNECT"
                            PendingKind.SYNC -> "SYNC"
                            PendingKind.DISCONNECT -> "DISCONNECT"
                        }
                        if (state.operationFailureRequestId >= action.requestId &&
                            state.operationFailureKind == failureKind
                        ) {
                            DiagnosticLog.append(
                                state.operationFailureMessage
                                    ?: "The ${failureKind.lowercase()} request failed",
                            )
                            if (action.deleteNetworkId.isNotBlank()) {
                                DiagnosticLog.append(
                                    "Kept saved network ${action.deleteNetworkId} because its sync failed",
                                )
                            }
                            finishAction(action)
                            return@LaunchedEffect
                        }
                        when (action.kind) {
                            PendingKind.CONNECT -> {
                                // A real session stop (not an internal restart) cancels an
                                // in-flight connect: the latest user intent wins.
                                val stopped = action.requestId > 0L &&
                                    state.stoppedConnectRequestId >= action.requestId
                                if (stopped) {
                                    DiagnosticLog.append(
                                        "Connection request ${action.requestId} ended with the session stop",
                                    )
                                    finishAction(action)
                                } else if (state.connectRequestId >= action.requestId &&
                                    (state.nodeReady || state.needsConnectionRetry())
                                ) {
                                    finishAction(action)
                                }
                            }
                            PendingKind.SYNC -> {
                                val acknowledged = state.networkSyncRequestId >= action.requestId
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
                    LaunchedEffect(pending, awaitingPermission, state.tunnelActive) {
                        val action = pending ?: return@LaunchedEffect
                        // A system permission dialog has its own result callback; the
                        // pending action must not time out underneath it.
                        if (awaitingPermission) return@LaunchedEffect
                        val timeoutMillis = when {
                            // Nothing has reached the service yet: this is the
                            // "waiting for a physical network" phase, which the user
                            // can cancel from the power button.
                            action.kind == PendingKind.CONNECT && !state.tunnelActive ->
                                START_WAIT_TIMEOUT_MILLIS
                            action.kind == PendingKind.CONNECT -> CONNECT_TIMEOUT_MILLIS
                            else -> ACTION_TIMEOUT_MILLIS
                        }
                        delay(timeoutMillis)
                        if (action.kind == PendingKind.CONNECT) {
                            // Withdraw the intent as well, so a session cannot appear
                            // after the UI has reported that the request ended.
                            ConnectionAutomationRuntime.ensureStarted(this@MainActivity)
                                .cancelManualConnect()
                            DiagnosticLog.append(
                                "Timed out waiting for the VPN session; the connect request was withdrawn",
                            )
                        }
                        if (action.deleteNetworkId.isNotBlank()) {
                            DiagnosticLog.append(
                                "Timed out waiting for network ${action.deleteNetworkId} to leave; the saved profile was kept",
                            )
                        }
                        finishAction(action)
                    }
                    LaunchedEffect(
                        state.networkSyncRequestId,
                        state.operationFailureRequestId,
                        state.operationFailureKind,
                        state.operationFailureMessage,
                    ) {
                        val requestId = trafficRoutingSyncRequestId
                        if (requestId <= 0L) return@LaunchedEffect
                        val failed = state.operationFailureRequestId >= requestId &&
                            state.operationFailureKind == "SYNC"
                        when {
                            failed -> {
                                trafficRoutingSyncRequestId = 0L
                                trafficRoutingApplying.value = false
                                trafficRoutingApplyFailed.value = true
                                DiagnosticLog.append(
                                    state.operationFailureMessage
                                        ?: "The active session could not apply the traffic-routing settings",
                                )
                            }
                            state.networkSyncRequestId >= requestId -> {
                                trafficRoutingSyncRequestId = 0L
                                trafficRoutingApplying.value = false
                                trafficRoutingApplyFailed.value = false
                                DiagnosticLog.append(
                                    "Applied client traffic-routing preferences to the active session",
                                )
                            }
                        }
                    }
                    LaunchedEffect(state.tunnelActive) {
                        if (!state.tunnelActive && trafficRoutingSyncRequestId > 0L) {
                            trafficRoutingSyncRequestId = 0L
                            trafficRoutingApplying.value = false
                            trafficRoutingApplyFailed.value = false
                        }
                    }

                    LunavaneApp(
                        state = state,
                        diagnostics = diagnostics,
                        profiles = profileState.profiles,
                        enabledNetworkIds = profileState.enabledNetworkIds,
                        routeRules = profileState.routeRules,
                        trafficRouting = trafficRoutingState,
                        installedApplications = installedApplicationsState,
                        configurationPreview = configurationPreviewState,
                        configurationImportError = configurationErrorState,
                        configurationMessageIsError = configurationErrorIsFailure,
                        trafficRoutingApplying = trafficRoutingApplyingState,
                        trafficRoutingApplyFailed = trafficRoutingApplyFailedState,
                        actionPending = pending != null,
                        connectPending = pending?.kind == PendingKind.CONNECT,
                        pendingNetworkId = pending?.networkId.orEmpty(),
                        permissionDenied = wasPermissionDenied,
                        themeMode = appearanceState.themeMode,
                        dynamicColor = appearanceState.dynamicColor,
                        dynamicColorSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
                        appVersion = BuildConfig.VERSION_NAME,
                        bootSettings = bootSettingsState,
                        bootNotice = bootNoticeState,
                        automationSettings = automationSettingsState,
                        automationState = automationRuntime,
                        // A refused command and a listener that cannot stay alive are
                        // separate failures, but both belong in the same UI notice.
                        automationBlocked = automationBlockedState ?: automationListenerBlockedState,
                        wifiPermissionDenied = wifiDeniedState,
                        wifiLocationOff = wifiLocationOffState,
                        wifiBackgroundLocationMissing = wifiBackgroundMissingState,
                        infrastructure = infrastructureState,
                        infrastructureMessage = state.infrastructureMessage,
                        onThemeModeChange = ::setThemeMode,
                        onDynamicColorChange = ::setDynamicColor,
                        onSetStartOnBoot = ::setStartOnBoot,
                        onSetAutoConnectOnBoot = ::setAutoConnectOnBoot,
                        onSetMobileDataAutoConnect = ::setMobileDataAutoConnect,
                        onSetTrustedWifiEnabled = ::setTrustedWifiEnabled,
                        onSaveTrustedProfile = ::saveTrustedProfile,
                        onDeleteTrustedProfile = ::deleteTrustedProfile,
                        onSetTrustedProfileEnabled = ::setTrustedProfileEnabled,
                        onPauseAutomation = ::pauseAutomation,
                        onResumeAutomation = ::resumeAutomation,
                        onRequestWifiPermission = ::requestWifiPermission,
                        onRequestBackgroundLocation = ::requestBackgroundLocation,
                        onOpenLocationSettings = ::openLocationSettings,
                        onRefreshWifiIdentity = ::refreshWifiIdentity,
                        onDismissBootNotice = ::dismissBootNotice,
                        onImportPlanet = ::launchPlanetImport,
                        onExportPlanet = ::exportPlanet,
                        onUseOfficialPlanet = ::useOfficialPlanet,
                        onUseCustomPlanet = ::useCustomPlanet,
                        onDeleteCustomPlanet = ::deleteCustomPlanet,
                        onImportMoon = ::launchMoonImport,
                        onExportMoon = ::exportMoon,
                        onDeleteMoonFile = ::deleteMoonFileLocally,
                        onDeorbitManagedMoon = ::deorbitManagedMoon,
                        onConnect = ::connectAll,
                        onDisconnect = ::disconnectAll,
                        onCancelConnect = ::cancelPendingAction,
                        onSetNetworkEnabled = ::setNetworkEnabled,
                        onRetryNetwork = ::retryNetwork,
                        onSetRouteRule = ::setRouteRule,
                        onSaveTrafficRouting = ::saveTrafficRouting,
                        onReloadApplications = ::loadInstalledApplications,
                        onImportConfiguration = ::launchConfigurationImport,
                        onExportConfiguration = ::launchConfigurationExport,
                        onDismissConfigurationPreview = ::dismissConfigurationPreview,
                        onApplyConfiguration = ::applyConfigurationImportFromUi,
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

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(KEY_WORLD_DOCUMENT_KIND, pendingWorldDocumentKind.name)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        // Android 14 only lets a background app create a `location` foreground
        // service with "all the time" location; the automation service checks this
        // flag when it picks its foreground-service type.
        AutomationAppVisibility.update(true)
    }

    override fun onResume() {
        super.onResume()
        bootSettings.value = BootStartupStore.read(this)
        bootNotice.value = BootStartupStore.pendingNotice(this)
        infrastructure.value = WorldInfrastructureStore.snapshot(this)
        trafficRouting.value = TrafficRoutingStore.load(this).config
        // Location permission or the system location switch may have changed while the
        // user was in system settings; re-evaluate before showing the trusted-Wi-Fi page.
        updateWifiPermissionState()
        ConnectionAutomationRuntime.ensureStarted(this).refreshNetworkIdentity()
        loadInstalledApplications()
    }

    override fun onStop() {
        AutomationAppVisibility.update(false)
        super.onStop()
    }

    override fun onDestroy() {
        packageLoadSequence.incrementAndGet()
        configurationIoSequence.incrementAndGet()
        packageLoadExecutor.shutdownNow()
        configurationIoExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun loadInstalledApplications() {
        val request = packageLoadSequence.incrementAndGet()
        installedApplications.value = installedApplications.value.copy(loading = true, queryFailed = false)
        runCatching {
            packageLoadExecutor.execute {
                val result = runCatching {
                    val applications = packageManager.getInstalledApplications(0)
                        .map { info ->
                            InstalledApplication(
                                packageName = info.packageName,
                                label = runCatching { info.loadLabel(packageManager).toString() }
                                    .getOrDefault(info.packageName),
                                isSystem = info.flags and (ApplicationInfo.FLAG_SYSTEM or
                                    ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0,
                            )
                        }
                        .sortedWith(compareBy<InstalledApplication, String>(String.CASE_INSENSITIVE_ORDER) { it.label }
                            .thenBy(InstalledApplication::packageName))
                    InstalledApplicationList(applications = applications, loading = false)
                }.getOrElse {
                    InstalledApplicationList(loading = false, queryFailed = true)
                }
                mainHandler.post {
                    if (!isFinishing && !isDestroyed && packageLoadSequence.get() == request) {
                        installedApplications.value = result
                    }
                }
            }
        }.onFailure {
            installedApplications.value = InstalledApplicationList(loading = false, queryFailed = true)
        }
    }

    private fun saveTrafficRouting(config: TrafficRoutingConfig): Boolean {
        if (!TrafficRoutingStore.write(this, config)) {
            DiagnosticLog.append("Could not save traffic-routing preferences")
            return false
        }
        trafficRouting.value = config
        DiagnosticLog.append("Saved client traffic-routing preferences")
        // Saving to disk and applying to the live session are separate outcomes. The
        // UI must not call this a success until the service acknowledges the sync.
        if (TunnelState.state.value.tunnelActive) {
            val requestId = operationIds.incrementAndGet()
            trafficRoutingSyncRequestId = requestId
            trafficRoutingApplying.value = true
            trafficRoutingApplyFailed.value = false
            sendTrackedSyncRequest(requestId)
        } else {
            trafficRoutingSyncRequestId = 0L
            trafficRoutingApplying.value = false
            trafficRoutingApplyFailed.value = false
        }
        return true
    }

    private fun sendTrackedSyncRequest(requestId: Long) {
        val intent = Intent(this, ZeroTierVpnService::class.java)
            .setAction(ZeroTierVpnService.ACTION_SYNC_NETWORKS)
            .putExtra(ZeroTierVpnService.EXTRA_SYNC_REQUEST_ID, requestId)
        val started = runCatching {
            startService(intent)
        }.onFailure {
            DiagnosticLog.append("Could not apply traffic-routing settings to the VPN service: ${it.message}")
        }.isSuccess
        if (!started) {
            trafficRoutingSyncRequestId = 0L
            trafficRoutingApplying.value = false
            trafficRoutingApplyFailed.value = true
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
        val tunnel = TunnelState.state.value
        if (tunnel.tunnelActive) {
            // The power button only offers connect when the runtime reports a
            // failure, so this is a retry: the controller rebuilds Core/TUN/underlay
            // through the service instead of pretending a sync fixed it.
            ConnectionAutomationRuntime.ensureStarted(this).manualConnect(action.requestId)
            if (!tunnel.hasConnectionError()) finishAction(action)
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
        if (enabled) {
            BootStartupStore.clearManualDisconnect(this)
            bootNotice.value = BootStartupStore.pendingNotice(this)
        }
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
        bootNotice.value = null
        permissionDenied.value = false
        TunnelState.clearError()
        // The controller records the manual stop for this boot and owns delivery, so
        // a manual stop always pauses automation and suppresses boot reconnect.
        ConnectionAutomationRuntime.ensureStarted(this).manualDisconnect(action.requestId)
    }

    /**
     * Cancels a connection that is still waiting for a physical network, the VPN
     * permission dialog or the service. This is not a manual stop: automation is not
     * paused, and the controller withdraws any start that had already been issued.
     */
    private fun cancelPendingAction() {
        val action = pendingAction.value ?: return
        if (action.kind != PendingKind.CONNECT) return
        ConnectionAutomationRuntime.ensureStarted(this).cancelManualConnect()
        permissionPending.value = false
        DiagnosticLog.append("Connect request ${action.requestId} was cancelled")
        finishAction(action)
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
        val action = pendingAction.value
        // The request may have been cancelled while the consent dialog was open.
        if (action == null || action.kind != PendingKind.CONNECT) return@registerForActivityResult
        if (it.resultCode == RESULT_OK) {
            startTunnel(action)
        } else {
            markPermissionDenied()
            finishAction(action)
        }
    }

    /**
     * Grants the location permissions Android needs to read the connected Wi-Fi
     * identity. Requested only when the user turns trusted Wi-Fi on, never at
     * startup; mobile-data auto-connect never depends on it.
     */
    private val wifiIdentityPermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true
        DiagnosticLog.append(
            if (granted) {
                "Wi-Fi identity permission granted"
            } else {
                "Wi-Fi identity permission was not granted; trusted Wi-Fi stays unmatched"
            },
        )
        updateWifiPermissionState()
        if (granted && !WifiIdentityReader.locationEnabled(this)) {
            openLocationSettings()
        }
        ConnectionAutomationRuntime.ensureStarted(this).refreshNetworkIdentity()
        // "All the time" is a separate step on Android 11+ that leaves the app for
        // the system settings page. It is offered as an explicit action on the
        // trusted-Wi-Fi page (see the missing-background-location notice) instead of
        // being launched right after every foreground grant.
    }

    /**
     * `ACCESS_BACKGROUND_LOCATION` cannot be requested together with fine location.
     * On Android 11+ the request opens the system location settings page instead of
     * showing a dialog, and the result arrives through this callback as well.
     */
    private val backgroundLocationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        DiagnosticLog.append(
            if (granted) {
                "Background Wi-Fi identity access granted"
            } else {
                "Background Wi-Fi identity access was not granted; " +
                    "trusted Wi-Fi matching only works while the app is visible"
            },
        )
        updateWifiPermissionState()
        ConnectionAutomationRuntime.ensureStarted(this).refreshNetworkIdentity()
    }

    private fun markPermissionDenied() {
        permissionDenied.value = true
        DiagnosticLog.append("VPN permission was not granted")
    }

    private fun startTunnel(action: PendingAction) {
        if (action.kind != PendingKind.CONNECT) return
        // The controller performs the start with the caller's request id and records
        // that this was a manual action, so automation never overrides it.
        ConnectionAutomationRuntime.ensureStarted(this).manualConnect(action.requestId)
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

    private fun setStartOnBoot(enabled: Boolean) {
        if (BootStartupStore.setStartOnBoot(this, enabled)) {
            bootSettings.value = BootStartupStore.read(this)
            bootNotice.value = BootStartupStore.pendingNotice(this)
        }
    }

    private fun setAutoConnectOnBoot(enabled: Boolean) {
        if (BootStartupStore.setAutoConnectOnBoot(this, enabled)) {
            bootSettings.value = BootStartupStore.read(this)
            bootNotice.value = BootStartupStore.pendingNotice(this)
        }
    }

    private fun dismissBootNotice() {
        BootStartupStore.saveNotice(this, null)
        bootNotice.value = null
    }

    private fun launchPlanetImport() {
        pendingWorldDocumentKind = WorldDocumentKind.PLANET
        worldDocumentPicker.launch(arrayOf("application/octet-stream", "*/*"))
    }

    private fun launchMoonImport() {
        pendingWorldDocumentKind = WorldDocumentKind.MOON
        worldDocumentPicker.launch(arrayOf("application/octet-stream", "*/*"))
    }

    private fun importWorldDocument(uri: Uri, kind: WorldDocumentKind) {
        val bytes = try {
            contentResolver.openInputStream(uri)?.use { input ->
                val limit = NativeCore.maxWorldBytes().coerceAtLeast(1)
                val output = ByteArrayOutputStream(minOf(limit, 4096))
                val buffer = ByteArray(4096)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > limit) throw IOException("World file exceeds the Core limit")
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            } ?: throw IOException("The selected document could not be opened")
        } catch (_: Exception) {
            showInfrastructureMessage(R.string.infrastructure_import_read_failed)
            return
        }
        val sourceName = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        when (kind) {
            WorldDocumentKind.PLANET -> when (
                val result = WorldInfrastructureStore.importPlanet(this, bytes, sourceName)
            ) {
                is WorldImportResult.Failure -> showWorldImportFailure(result.reason)
                is WorldImportResult.Success -> {
                    infrastructure.value = WorldInfrastructureStore.snapshot(this)
                    showInfrastructureMessage(R.string.infrastructure_planet_imported)
                    restartInfrastructureSessionIfActive()
                }
            }
            WorldDocumentKind.MOON -> {
                val info = WorldInfrastructureStore.inspect(bytes)
                if (info == null || info.type != WorldType.MOON) {
                    showInfrastructureMessage(R.string.infrastructure_world_invalid)
                    return
                }
                if (TunnelState.state.value.tunnelActive) {
                    runCatching {
                        startService(
                            Intent(this, ZeroTierVpnService::class.java)
                                .setAction(ZeroTierVpnService.ACTION_IMPORT_MOON)
                                .putExtra(ZeroTierVpnService.EXTRA_MOON_WORLD_ID, info.worldId)
                                .putExtra(ZeroTierVpnService.EXTRA_WORLD_BYTES, bytes)
                                .putExtra(ZeroTierVpnService.EXTRA_WORLD_SOURCE, sourceName),
                        )
                        showInfrastructureMessage(R.string.infrastructure_moon_import_submitted)
                    }.onFailure {
                        showInfrastructureMessage(R.string.infrastructure_moon_import_failed)
                    }
                } else {
                    when (val result = WorldInfrastructureStore.importMoonOffline(this, bytes, sourceName)) {
                        is WorldImportResult.Failure -> showWorldImportFailure(result.reason)
                        is WorldImportResult.Success -> {
                            TunnelState.update {
                                it.copy(importedMoonIds = MoonStore.readImportedWorldIds(this))
                            }
                            showInfrastructureMessage(R.string.infrastructure_moon_imported_offline)
                        }
                    }
                }
            }
        }
    }

    private fun showWorldImportFailure(reason: WorldImportFailure) {
        val message = when (reason) {
            WorldImportFailure.TOO_LARGE -> R.string.infrastructure_world_too_large
            WorldImportFailure.INVALID_WORLD -> R.string.infrastructure_world_invalid
            WorldImportFailure.WRONG_TYPE -> R.string.infrastructure_world_wrong_type
            WorldImportFailure.INVALID_UPDATE_SIGNATURE -> R.string.infrastructure_world_update_rejected
            WorldImportFailure.STORAGE_ERROR -> R.string.infrastructure_storage_failed
        }
        showInfrastructureMessage(message)
    }

    private fun showInfrastructureMessage(messageRes: Int, vararg arguments: Any) {
        TunnelState.update { it.copy(infrastructureMessage = getString(messageRes, *arguments)) }
        infrastructure.value = WorldInfrastructureStore.snapshot(this)
    }

    private fun restartInfrastructureSessionIfActive() {
        if (!TunnelState.state.value.tunnelActive) return
        runCatching {
            startService(
                Intent(this, ZeroTierVpnService::class.java)
                    .setAction(ZeroTierVpnService.ACTION_RESTART_INFRASTRUCTURE),
            )
        }.onFailure {
            showInfrastructureMessage(R.string.infrastructure_restart_failed)
        }
    }

    private fun useOfficialPlanet() {
        if (!WorldInfrastructureStore.useOfficialPlanet(this)) {
            showInfrastructureMessage(R.string.infrastructure_storage_failed)
            return
        }
        infrastructure.value = WorldInfrastructureStore.snapshot(this)
        showInfrastructureMessage(R.string.infrastructure_planet_official_selected)
        restartInfrastructureSessionIfActive()
    }

    private fun useCustomPlanet() {
        if (!WorldInfrastructureStore.useCustomPlanet(this)) {
            showInfrastructureMessage(R.string.infrastructure_planet_custom_unavailable)
            return
        }
        infrastructure.value = WorldInfrastructureStore.snapshot(this)
        showInfrastructureMessage(R.string.infrastructure_planet_custom_selected)
        restartInfrastructureSessionIfActive()
    }

    private fun deleteCustomPlanet() {
        val customPlanetWasSelected = WorldInfrastructureStore.customPlanetSelected(this)
        if (!WorldInfrastructureStore.deleteCustomPlanet(this)) {
            showInfrastructureMessage(R.string.infrastructure_planet_delete_failed)
            if (customPlanetWasSelected && !WorldInfrastructureStore.customPlanetSelected(this)) {
                restartInfrastructureSessionIfActive()
            }
            return
        }
        infrastructure.value = WorldInfrastructureStore.snapshot(this)
        showInfrastructureMessage(R.string.infrastructure_planet_deleted)
        restartInfrastructureSessionIfActive()
    }

    private fun exportPlanet() {
        val bytes = WorldInfrastructureStore.readPlanetBytes(this)
        if (bytes == null) {
            showInfrastructureMessage(R.string.infrastructure_export_unavailable)
            return
        }
        val id = WorldInfrastructureStore.inspect(bytes)?.worldId ?: "planet"
        launchWorldExport(bytes, "planet-$id.world")
    }

    private fun exportMoon(worldId: String) {
        val normalized = normalizeWorldId(worldId) ?: return
        val bytes = WorldInfrastructureStore.readMoonBytes(this, normalized)
        if (bytes == null) {
            showInfrastructureMessage(R.string.infrastructure_export_unavailable)
            return
        }
        launchWorldExport(bytes, "moon-$normalized.moon")
    }

    private fun launchWorldExport(bytes: ByteArray, filename: String) {
        pendingExportBytes = bytes
        worldDocumentWriter.launch(filename)
    }

    private fun writeWorldDocument(uri: Uri) {
        val bytes = pendingExportBytes ?: return
        pendingExportBytes = null
        val written = runCatching {
            contentResolver.openOutputStream(uri, "wt")?.use { output -> output.write(bytes) }
                ?: throw IOException("The selected document could not be opened")
        }.isSuccess
        showInfrastructureMessage(
            if (written) R.string.infrastructure_export_complete
            else R.string.infrastructure_export_failed,
        )
    }

    private fun persistAutomationSnapshot(
        transform: (ConnectionAutomationSnapshot) -> ConnectionAutomationSnapshot,
    ) {
        val current = ConnectionAutomationStore.read(this)
        val updated = transform(current)
        if (!ConnectionAutomationStore.write(this, updated)) {
            DiagnosticLog.append("Could not persist connection automation settings")
            return
        }
        automationSnapshot.value = ConnectionAutomationStore.read(this)
        ConnectionAutomationRuntime.ensureStarted(this).reloadPreferences()
        updateWifiPermissionState()
    }

    private fun setMobileDataAutoConnect(enabled: Boolean) {
        persistAutomationSnapshot { current ->
            current.copy(settings = current.settings.copy(mobileDataAutoConnect = enabled))
        }
        DiagnosticLog.append("Mobile-data auto-connect ${if (enabled) "enabled" else "disabled"}")
    }

    private fun setTrustedWifiEnabled(enabled: Boolean) {
        persistAutomationSnapshot { current ->
            current.copy(settings = current.settings.copy(trustedWifiEnabled = enabled))
        }
        DiagnosticLog.append("Trusted Wi-Fi ${if (enabled) "enabled" else "disabled"}")
        // Ask for the identity permission only when the feature is turned on.
        // Background location is not requested here: on Android 11+ it leaves the
        // app for the system settings page, so the trusted-Wi-Fi page offers it as
        // an explicit action instead of interrupting every toggle.
        if (enabled && !WifiIdentityReader.hasPermission(this)) {
            requestWifiPermission()
        }
    }

    private fun saveTrustedProfile(profile: TrustedWifiProfile) {
        persistAutomationSnapshot { current ->
            current.copy(trustedProfiles = upsertTrustedProfile(current.trustedProfiles, profile))
        }
        ConnectionAutomationRuntime.ensureStarted(this).refreshNetworkIdentity()
    }

    private fun deleteTrustedProfile(profileId: String) {
        persistAutomationSnapshot { current ->
            current.copy(trustedProfiles = removeTrustedProfile(current.trustedProfiles, profileId))
        }
        ConnectionAutomationRuntime.ensureStarted(this).refreshNetworkIdentity()
    }

    private fun setTrustedProfileEnabled(profileId: String, enabled: Boolean) {
        persistAutomationSnapshot { current ->
            val profiles = current.trustedProfiles.map { profile ->
                if (profile.id == profileId) profile.copy(enabled = enabled) else profile
            }
            current.copy(trustedProfiles = profiles)
        }
        ConnectionAutomationRuntime.ensureStarted(this).refreshNetworkIdentity()
    }

    private fun pauseAutomation() {
        ConnectionAutomationRuntime.ensureStarted(this).pauseAutomation()
        DiagnosticLog.append("Automation paused by the user")
    }

    private fun resumeAutomation() {
        ConnectionAutomationRuntime.ensureStarted(this).resumeAutomation()
        DiagnosticLog.append("Automation resumed by the user")
    }

    private fun requestWifiPermission() {
        val permissions = WifiIdentityReader.permissions()
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            if (!WifiIdentityReader.locationEnabled(this)) {
                // SSID/BSSID stay redacted until system location is switched on.
                openLocationSettings()
            } else {
                ConnectionAutomationRuntime.ensureStarted(this).refreshNetworkIdentity()
            }
            updateWifiPermissionState()
            requestBackgroundLocationIfNeeded()
            return
        }
        runCatching { wifiIdentityPermission.launch(missing.toTypedArray()) }.onFailure {
            DiagnosticLog.append("Could not request the Wi-Fi identity permission: ${it.message}")
            updateWifiPermissionState()
        }
    }

    /**
     * Asks for "Allow all the time" once trusted Wi-Fi is on and fine location is
     * already granted. Without it the connected identity is redacted as soon as the
     * app leaves the foreground, and Android 14+ refuses to create the
     * `location`-type automation service from the background.
     */
    private fun requestBackgroundLocationIfNeeded() {
        val enabled = automationSnapshot.value.settings.trustedWifiEnabled
        if (!enabled ||
            !WifiIdentityReader.hasPermission(this) ||
            WifiIdentityReader.hasBackgroundLocationPermission(this)
        ) {
            updateWifiPermissionState()
            return
        }
        runCatching {
            backgroundLocationPermission.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }.onFailure {
            DiagnosticLog.append("Could not request background location access: ${it.message}")
            updateWifiPermissionState()
        }
    }

    /** The trusted-Wi-Fi page's "allow in the background" action. */
    private fun requestBackgroundLocation() {
        requestBackgroundLocationIfNeeded()
    }

    private fun openLocationSettings() {
        val launched = runCatching {
            startActivity(
                Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.isSuccess
        if (!launched) {
            DiagnosticLog.append("Could not open the system location settings")
        }
    }

    private fun refreshWifiIdentity() {
        ConnectionAutomationRuntime.ensureStarted(this).refreshNetworkIdentity()
        updateWifiPermissionState()
    }

    private fun updateWifiPermissionState() {
        val enabled = automationSnapshot.value.settings.trustedWifiEnabled
        val hasPermission = WifiIdentityReader.hasPermission(this)
        wifiPermissionDenied.value = enabled && !hasPermission
        wifiLocationOff.value = enabled && hasPermission && !WifiIdentityReader.locationEnabled(this)
        wifiBackgroundLocationMissing.value = enabled &&
            hasPermission &&
            !WifiIdentityReader.hasBackgroundLocationPermission(this)
    }

    private fun currentClientConfiguration(
        includeTrustedWifi: Boolean = true,
    ): ClientConfigurationDocument {
        val automation = ConnectionAutomationStore.read(this)
        return ClientConfigurationDocument(
            networks = NetworkProfileStore.read(this),
            trafficRouting = TrafficRoutingStore.read(this),
            appearance = appearance.value,
            moonSeeds = MoonStore.read(this),
            importedMoonIds = MoonStore.readImportedWorldIds(this),
            importedMoonSources = MoonStore.readImportedSources(this),
            trustedWifi = if (includeTrustedWifi) {
                TrustedWifiConfiguration(
                    trustedWifiEnabled = automation.settings.trustedWifiEnabled,
                    profiles = automation.trustedProfiles,
                )
            } else {
                TrustedWifiConfiguration(trustedWifiEnabled = false, profiles = emptyList())
            },
        )
    }

    private fun setConfigurationMessage(messageRes: Int?, isError: Boolean) {
        configurationImportError.value = messageRes?.let(::getString)
        configurationMessageIsError.value = isError && messageRes != null
    }

    private fun launchConfigurationImport() {
        configurationIoSequence.incrementAndGet()
        setConfigurationMessage(null, isError = false)
        configurationImportPreview.value = null
        configurationDocumentPicker.launch(arrayOf("application/json", "text/json", "*/*"))
    }

    private fun importConfigurationDocument(uri: Uri) {
        val request = configurationIoSequence.incrementAndGet()
        runCatching {
            configurationIoExecutor.execute {
                val session = runCatching {
                    val raw = contentResolver.openInputStream(uri)?.use { input ->
                        val output = ByteArrayOutputStream(4096)
                        val buffer = ByteArray(4096)
                        var total = 0
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > ClientConfigurationCodec.MAX_DOCUMENT_BYTES) {
                                throw IOException("Configuration file exceeds the supported size")
                            }
                            output.write(buffer, 0, count)
                        }
                        output.toByteArray().toString(Charsets.UTF_8)
                    } ?: throw IOException("The selected document could not be opened")
                    val document = ClientConfigurationCodec.decode(raw)
                        ?: throw IOException("The selected configuration is invalid")
                    previewConfigurationImport(
                        currentNetworks = NetworkProfileStore.read(this@MainActivity),
                        currentTraffic = TrafficRoutingStore.read(this@MainActivity),
                        imported = document,
                        currentTrustedWifiIds = ConnectionAutomationStore.read(this@MainActivity)
                            .trustedProfiles.mapTo(hashSetOf()) { it.id },
                    )
                }.getOrNull()
                mainHandler.post {
                    if (!isFinishing && !isDestroyed && configurationIoSequence.get() == request) {
                        if (session == null) {
                            configurationImportPreview.value = null
                            setConfigurationMessage(R.string.configuration_import_invalid, isError = true)
                            DiagnosticLog.append("Rejected an invalid client configuration document")
                        } else {
                            setConfigurationMessage(null, isError = false)
                            configurationImportPreview.value = session
                        }
                    }
                }
            }
        }.onFailure {
            if (!isFinishing && !isDestroyed && configurationIoSequence.get() == request) {
                configurationImportPreview.value = null
                setConfigurationMessage(R.string.configuration_import_invalid, isError = true)
                DiagnosticLog.append("Rejected an invalid client configuration document")
            }
        }
    }

    private fun launchConfigurationExport(includeTrustedWifi: Boolean) {
        setConfigurationMessage(null, isError = false)
        val request = configurationIoSequence.incrementAndGet()
        runCatching {
            configurationIoExecutor.execute {
                val bytes = runCatching {
                    ClientConfigurationCodec.encode(
                        currentClientConfiguration(includeTrustedWifi = includeTrustedWifi),
                    ).toByteArray(Charsets.UTF_8)
                }.getOrNull()
                mainHandler.post {
                    if (!isFinishing && !isDestroyed && configurationIoSequence.get() == request) {
                        if (bytes == null) {
                            setConfigurationMessage(R.string.configuration_export_failed, isError = true)
                            DiagnosticLog.append("Could not create the client configuration export")
                        } else {
                            pendingConfigurationExportBytes = bytes
                            configurationDocumentWriter.launch("lunavane-config.json")
                            if (includeTrustedWifi) {
                                DiagnosticLog.append("Exported client configuration including trusted Wi-Fi identifiers")
                            }
                        }
                    }
                }
            }
        }.onFailure {
            setConfigurationMessage(R.string.configuration_export_failed, isError = true)
            DiagnosticLog.append("Could not create the client configuration export: ${it.message}")
        }
    }

    private fun writeConfigurationDocument(uri: Uri) {
        val bytes = pendingConfigurationExportBytes ?: return
        pendingConfigurationExportBytes = null
        val request = configurationIoSequence.incrementAndGet()
        runCatching {
            configurationIoExecutor.execute {
                val written = runCatching {
                    contentResolver.openOutputStream(uri, "wt")?.use { output -> output.write(bytes) }
                        ?: throw IOException("The selected document could not be opened")
                }.isSuccess
                mainHandler.post {
                    if (!isFinishing && !isDestroyed && configurationIoSequence.get() == request) {
                        setConfigurationMessage(
                            if (written) {
                                R.string.configuration_export_complete
                            } else {
                                R.string.configuration_export_failed
                            },
                            isError = !written,
                        )
                        if (written) {
                            DiagnosticLog.append("Exported client configuration without identity or World binaries")
                        }
                    }
                }
            }
        }.onFailure {
            setConfigurationMessage(R.string.configuration_export_failed, isError = true)
            DiagnosticLog.append("Could not write the client configuration export: ${it.message}")
        }
    }

    private fun dismissConfigurationPreview() {
        configurationImportPreview.value = null
        setConfigurationMessage(null, isError = false)
    }

    // 同步提交用于确认多个偏好域写入成功，并在失败时执行回滚。
    @SuppressLint("ApplySharedPref")
    private fun applyConfigurationImportFromUi(
        mode: ConfigurationApplyMode,
        preferImportedConflicts: Boolean,
        importTrafficRouting: Boolean,
        importAppearance: Boolean,
        importTrustedWifi: Boolean = false,
    ): Boolean {
        val session = configurationImportPreview.value ?: return false
        val current = currentClientConfiguration()
        val updated = applyConfigurationImport(
            current = current,
            imported = session.document,
            mode = mode,
            preferImportedConflicts = preferImportedConflicts,
            importTrafficRouting = importTrafficRouting,
            importAppearance = importAppearance,
            importTrustedWifi = importTrustedWifi,
        )
        val preferences = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
        val editor = preferences.edit()
        val removedIds = current.networks.profiles.mapTo(hashSetOf(), SavedNetwork::networkId) -
            updated.networks.profiles.mapTo(hashSetOf(), SavedNetwork::networkId)
        try {
            NetworkProfileStore.stage(editor, updated.networks, removedIds = removedIds)
            TrafficRoutingStore.stage(editor, updated.trafficRouting)
            MoonStore.stage(
                editor,
                updated.moonSeeds,
                updated.importedMoonIds,
                updated.importedMoonSources,
            )
            editor.putString(KEY_THEME_MODE, updated.appearance.themeMode.name)
            editor.putBoolean(KEY_DYNAMIC_COLOR, updated.appearance.dynamicColor)
            val currentAutomation = ConnectionAutomationStore.read(this)
            ConnectionAutomationStore.stage(
                editor,
                ConnectionAutomationSnapshot(
                    settings = currentAutomation.settings.copy(
                        // Import never enables the trusted-Wi-Fi feature itself.
                        trustedWifiEnabled = currentAutomation.settings.trustedWifiEnabled,
                    ),
                    trustedProfiles = if (importTrustedWifi) {
                        updated.trustedWifi.profiles
                    } else {
                        currentAutomation.trustedProfiles
                    },
                ),
            )
        } catch (exception: Exception) {
            DiagnosticLog.append("Could not stage imported configuration: ${exception.message}")
            return false
        }
        if (!editor.commit()) {
            val rollback = preferences.edit()
            val oldRemovedIds = updated.networks.profiles.mapTo(hashSetOf(), SavedNetwork::networkId) -
                current.networks.profiles.mapTo(hashSetOf(), SavedNetwork::networkId)
            NetworkProfileStore.stage(rollback, current.networks, removedIds = oldRemovedIds)
            TrafficRoutingStore.stage(rollback, current.trafficRouting)
            MoonStore.stage(
                rollback,
                current.moonSeeds,
                current.importedMoonIds,
                current.importedMoonSources,
            )
            rollback.putString(KEY_THEME_MODE, current.appearance.themeMode.name)
            rollback.putBoolean(KEY_DYNAMIC_COLOR, current.appearance.dynamicColor)
            ConnectionAutomationStore.stage(
                rollback,
                ConnectionAutomationStore.read(this),
            )
            rollback.commit()
            DiagnosticLog.append("Could not commit imported configuration; the previous preferences were restored")
            return false
        }
        networkProfiles.value = NetworkProfileStore.read(this)
        trafficRouting.value = updated.trafficRouting
        appearance.value = updated.appearance
        TunnelState.update {
            it.copy(
                moonSeeds = MoonStore.read(this),
                importedMoonIds = MoonStore.readImportedWorldIds(this),
            )
        }
        infrastructure.value = WorldInfrastructureStore.snapshot(this)
        automationSnapshot.value = ConnectionAutomationStore.read(this)
        ConnectionAutomationRuntime.ensureStarted(this).reloadPreferences()
        configurationImportPreview.value = null
        setConfigurationMessage(R.string.configuration_import_complete, isError = false)
        DiagnosticLog.append("Imported client configuration using ${mode.name.lowercase()} mode")
        if (TunnelState.state.value.tunnelActive) sendFireAndForgetSync()
        return true
    }

    private fun deleteMoonFileLocally(worldId: String) {
        val normalized = normalizeWorldId(worldId) ?: return
        if (TunnelState.state.value.tunnelActive) {
            runCatching {
                startService(
                    Intent(this, ZeroTierVpnService::class.java)
                        .setAction(ZeroTierVpnService.ACTION_REMOVE_MOON_FILE)
                        .putExtra(ZeroTierVpnService.EXTRA_MOON_WORLD_ID, normalized),
                )
            }.onFailure {
                showInfrastructureMessage(R.string.infrastructure_moon_import_failed)
            }
            return
        }
        if (WorldInfrastructureStore.removeMoonFileOffline(this, normalized)) {
            TunnelState.update {
                it.copy(importedMoonIds = MoonStore.readImportedWorldIds(this))
            }
            infrastructure.value = WorldInfrastructureStore.snapshot(this)
            showInfrastructureMessage(R.string.infrastructure_moon_local_file_removed, normalized)
        } else {
            showInfrastructureMessage(R.string.infrastructure_moon_import_failed)
        }
    }

    private fun deorbitManagedMoon(worldId: String) {
        requestDeorbit(worldId)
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
