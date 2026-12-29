package nova.lunavane

import android.app.Application
import android.net.Uri
import android.os.Bundle
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.UUID
import nova.lunavane.core.NativeCore
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nova.lunavane.automation.ConnectionAutomationStore
import kotlinx.coroutines.delay
import nova.lunavane.ui.AppearanceSettings

internal sealed interface TransferEvent {
    data class Configuration(val message: Int?, val error: Boolean) : TransferEvent
    data class World(val message: Int) : TransferEvent
}

internal class DocumentTransfers(
    private val app: Application,
    private val saved: SavedStateHandle,
) : AndroidViewModel(app) {
    private val files by lazy { TransferFiles(File(app.cacheDir, "document-exports")) }
    private val queue = Channel<TransferEvent>(Channel.UNLIMITED)
    val events = queue.receiveAsFlow()
    val preview = MutableStateFlow<ConfigurationImportSession?>(null)
    val infrastructure = MutableStateFlow(InfrastructureSnapshot(false, null))
    private var refresh: Job? = null

    fun refreshInfrastructure() {
        refresh?.cancel()
        refresh = viewModelScope.launch {
            val snapshot = withContext(documentIo) {
                runCatching { WorldInfrastructureStore.snapshot(app) }
                    .onFailure { reportTransferFailure("World snapshot", it) }.getOrNull()
            }
            if (snapshot != null) infrastructure.value = snapshot
        }
    }

    private var working = false
    private var session: ExportSession? = null
    private var expiry: Job? = null
    val ready = MutableStateFlow<ExportSession?>(null)
    val busy get() = working || session != null

    init {
        val state = saved.get<Bundle>("export")
        val token = state?.getString("token") ?: saved.remove<String>("token")
        val configuration = state?.getBoolean("configuration") ?: (saved.remove<Boolean>("configuration") == true)
        saved.remove<Boolean>("wifi")
        val restored = if (state != null && token != null && state.containsKey("configuration")) {
            ExportPhase.entries.find { it.name == state.getString("phase") }?.let {
                ExportSession(token, configuration, state.getBoolean("wifi"), state.getString("name").orEmpty(),
                    state.getLong("created"), it)
            }
        } else null
        if (restored != null && restored.valid(System.currentTimeMillis())) {
            // Register synchronously: ActivityResultRegistry may deliver before the IO check returns.
            session = restored
            scheduleExpiry(restored)
        } else if (state != null || token != null) {
            saved.remove<Bundle>("export")
            queue.trySend(failed(configuration))
            DiagnosticLog.append("Invalid or expired export session")
        }
        val active = session
        viewModelScope.launch {
            val recovered = withContext(documentIo) {
                runCatching {
                    if (active == null && token != null) files.discard(token)
                    files.prune(active = active?.token)
                    when {
                        active == null || !files.available(active.token) -> null
                        active.name == PENDING_PLANET -> active.copy(
                            name = planetName(files.stagedWorld(active.token, NativeCore.maxWorldBytes())),
                        )
                        else -> active
                    }
                }.onFailure { reportTransferFailure("snapshot recovery", it) }.getOrNull()
            }
            if (active != null && session == active) {
                if (recovered == null) abandon(active)
                else if (active.phase == ExportPhase.READY) persist(recovered)
            }
        }
    }

    private fun persist(value: ExportSession, staged: Boolean = true) {
        saved["export"] = Bundle().apply {
            putString("token", value.token)
            putString("phase", value.phase.name)
            putString("name", value.name)
            putBoolean("configuration", value.configuration)
            putBoolean("wifi", value.wifi)
            putLong("created", value.created)
        }
        session = value
        ready.value = value.takeIf { staged && it.phase == ExportPhase.READY }
    }

    private fun scheduleExpiry(value: ExportSession) {
        expiry = viewModelScope.launch {
            delay((value.created + ExportSession.LIFETIME - System.currentTimeMillis()).coerceAtLeast(1))
            session?.takeIf { it.token == value.token }?.let(::abandon)
        }
    }

    // Both the launch and transition run on Main, without a suspension point.
    fun launchPicker(value: ExportSession, launch: (String) -> Unit): Boolean {
        if (session != value || ready.value != value) return false
        if (!value.valid(System.currentTimeMillis())) {
            abandon(value)
            return false
        }
        try {
            launch(value.name)
        } catch (failure: Exception) {
            reportTransferFailure("picker launch", failure)
            abandon(value)
            return false
        }
        persist(value.copy(phase = ExportPhase.WAITING))
        return true
    }

    // Registry delivers pending results at STARTED. If this Activity is already
    // resumed without a result, allow a short grace period for delayed delivery.
    suspend fun recoverLostResult() {
        val waiting = session?.takeIf { it.phase == ExportPhase.WAITING } ?: return
        delay(5000)
        if (session == waiting) abandon(waiting)
    }

    private fun clearSession() {
        expiry?.cancel()
        saved.remove<Bundle>("export")
        session = null
        ready.value = null
    }

    private fun abandon(value: ExportSession) {
        clearSession()
        documentScope.launch(documentIo) { files.discard(value.token) }
        DiagnosticLog.append("Export session abandoned")
        queue.trySend(failed(value.configuration))
    }

    fun currentConfiguration(appearance: AppearanceSettings, includeWifi: Boolean = true): ClientConfigurationDocument {
        val automation = ConnectionAutomationStore.read(app)
        return ClientConfigurationDocument(
            networks = NetworkProfileStore.read(app),
            trafficRouting = TrafficRoutingStore.read(app),
            appearance = appearance,
            moonSeeds = MoonStore.read(app),
            importedMoonIds = MoonStore.readImportedWorldIds(app),
            importedMoonSources = MoonStore.readImportedSources(app),
            trustedWifi = TrustedWifiConfiguration(
                trustedWifiEnabled = includeWifi && automation.settings.trustedWifiEnabled,
                profiles = if (includeWifi) automation.trustedProfiles else emptyList(),
            ),
        )
    }

    private fun runTransfer(failure: TransferEvent, durable: Boolean = false, action: () -> TransferEvent) {
        if (busy) {
            queue.trySend(TransferEvent.World(R.string.document_transfer_busy))
            return
        }
        working = true
        val scope = if (durable) documentScope else viewModelScope
        scope.launch {
            val event = try {
                withContext(documentIo) {
                    try {
                        action()
                    } catch (error: Exception) {
                        reportTransferFailure("transfer", error)
                        failure
                    }
                }
            } finally {
                working = false
            }
            if (event is TransferEvent.Configuration && event.message == R.string.configuration_import_invalid) {
                DiagnosticLog.append("Rejected an invalid client configuration document")
            }
            queue.send(event)
        }
    }

    fun importConfiguration(uri: Uri) {
        runTransfer(TransferEvent.Configuration(R.string.configuration_import_invalid, true)) {
            val bytes = checkNotNull(app.contentResolver.openInputStream(uri)).use {
                it.readLimited(ClientConfigurationCodec.MAX_DOCUMENT_BYTES)
            }
            val document = checkNotNull(ClientConfigurationCodec.decode(bytes.toString(Charsets.UTF_8)))
            preview.value = previewConfigurationImport(
                NetworkProfileStore.read(app), TrafficRoutingStore.read(app), document,
                ConnectionAutomationStore.read(app).trustedProfiles.mapTo(hashSetOf()) { it.id },
            )
            TransferEvent.Configuration(null, false)
        }
    }

    val worlds = WorldOperations(app)

    fun exportConfiguration(appearance: AppearanceSettings, includeWifi: Boolean) {
        prepare(true, includeWifi, "lunavane-config.json") {
            ClientConfigurationCodec.encode(currentConfiguration(appearance, includeWifi)).toByteArray()
        }
    }

    private companion object {
        const val PENDING_PLANET = "planet.world"
    }

    private fun planetName(bytes: ByteArray): String {
        val id = WorldInfrastructureStore.inspect(bytes)?.worldId ?: "planet"
        return "planet-$id.world"
    }

    fun exportWorld(moonId: String? = null) {
        if (moonId == null) {
            prepare(false, false, PENDING_PLANET) { checkNotNull(WorldInfrastructureStore.readPlanetBytes(app)) }
        } else {
            val id = normalizeWorldId(moonId) ?: return
            prepare(false, false, "moon-$id.moon") { checkNotNull(WorldInfrastructureStore.readMoonBytes(app, id)) }
        }
    }

    private fun prepare(configuration: Boolean, wifi: Boolean, name: String, create: () -> ByteArray) {
        if (busy) {
            queue.trySend(TransferEvent.World(R.string.document_transfer_busy))
            return
        }
        // onSaveInstanceState may run while staging on IO. Reserve the token first;
        // restoration only accepts a complete, atomically published snapshot.
        val value = ExportSession(UUID.randomUUID().toString(), configuration, wifi, name, System.currentTimeMillis())
        persist(value, staged = false)
        scheduleExpiry(value)
        viewModelScope.launch {
            val staged = withContext(documentIo) {
                runCatching {
                    val bytes = create()
                    val filename = if (name == PENDING_PLANET) planetName(bytes) else name
                    files.stage(bytes, value.token)
                    value.copy(name = filename)
                }.onFailure { reportTransferFailure("export staging", it) }.getOrNull()
            }
            if (session != value) return@launch
            if (staged == null) {
                clearSession()
                queue.send(if (configuration) failed(true) else TransferEvent.World(R.string.infrastructure_export_unavailable))
            } else {
                persist(staged)
            }
        }
    }

    private fun failed(configuration: Boolean) = if (configuration) {
        TransferEvent.Configuration(R.string.configuration_export_failed, true)
    } else {
        TransferEvent.World(R.string.infrastructure_export_failed)
    }

    fun finish(configuration: Boolean, uri: Uri?) {
        val value = session
        if (value == null || value.configuration != configuration || value.phase != ExportPhase.WAITING) {
            DiagnosticLog.append("Unexpected document picker result")
            queue.trySend(failed(configuration))
            return
        }
        if (!value.valid(System.currentTimeMillis())) return abandon(value)
        clearSession()
        val token = value.token
        val wifi = value.wifi
        if (uri == null) {
            documentScope.launch(documentIo) { files.discard(token) }
            DiagnosticLog.append("Document export cancelled")
            return
        }
        runTransfer(failed(configuration), durable = true) {
            try {
                files.write(token) { app.contentResolver.openOutputStream(uri, "wt") }
            } catch (failure: Exception) {
                DiagnosticLog.append("Document export failed")
                throw failure
            }
            if (configuration) {
                DiagnosticLog.append(
                    if (wifi) "Exported client configuration including trusted Wi-Fi identifiers"
                    else "Exported client configuration without trusted Wi-Fi identifiers",
                )
                TransferEvent.Configuration(R.string.configuration_export_complete, false)
            } else {
                TransferEvent.World(R.string.infrastructure_export_complete)
            }
        }
    }
}
