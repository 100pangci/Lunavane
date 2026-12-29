package nova.lunavane

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nova.lunavane.automation.ConnectionAutomationStore
import nova.lunavane.core.NativeCore
import nova.lunavane.ui.AppearanceSettings

internal sealed interface TransferEvent {
    data class Choose(val configuration: Boolean, val name: String) : TransferEvent
    data class Configuration(val message: Int?, val error: Boolean) : TransferEvent
    data class World(val message: Int, val restart: Boolean = false) : TransferEvent
    data class MoonRemoved(val id: String) : TransferEvent
    data class Imported(val planet: Boolean, val result: WorldImportResult) : TransferEvent
    data class OnlineMoon(val id: String, val bytes: ByteArray, val source: String?) : TransferEvent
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
    private val documentIo = Dispatchers.IO.limitedParallelism(1)

    fun refreshInfrastructure() {
        refresh?.cancel()
        refresh = viewModelScope.launch {
            infrastructure.value = withContext(documentIo) { WorldInfrastructureStore.snapshot(app) }
        }
    }

    private var working = false
    val busy get() = working || saved.contains("token")

    init {
        viewModelScope.launch(Dispatchers.IO) { files.prune() }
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

    private fun runTransfer(failure: TransferEvent, action: () -> TransferEvent) {
        if (busy) {
            queue.trySend(TransferEvent.World(R.string.document_transfer_busy))
            return
        }
        working = true
        viewModelScope.launch {
            val event = try {
                withContext(documentIo) {
                    try {
                        action()
                    } catch (_: Exception) {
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

    fun importWorld(uri: Uri, planet: Boolean) {
        runTransfer(TransferEvent.World(R.string.infrastructure_import_read_failed)) {
            val resolver = app.contentResolver
            val bytes = checkNotNull(resolver.openInputStream(uri)).use {
                it.readLimited(NativeCore.maxWorldBytes().coerceAtLeast(1))
            }
            val source = runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            }.getOrNull()
            if (planet) {
                TransferEvent.Imported(true, WorldInfrastructureStore.importPlanet(app, bytes, source))
            } else {
                val info = WorldInfrastructureStore.inspect(bytes)
                when {
                    info?.type != WorldType.MOON -> TransferEvent.World(R.string.infrastructure_world_invalid)
                    TunnelState.state.value.tunnelActive -> TransferEvent.OnlineMoon(info.worldId, bytes, source)
                    else -> TransferEvent.Imported(false, WorldInfrastructureStore.importMoonOffline(app, bytes, source))
                }
            }
        }
    }

    fun usePlanet(custom: Boolean) {
        runTransfer(TransferEvent.World(R.string.infrastructure_storage_failed)) {
            when {
                custom && WorldInfrastructureStore.useCustomPlanet(app) ->
                    TransferEvent.World(R.string.infrastructure_planet_custom_selected, restart = true)
                custom -> TransferEvent.World(R.string.infrastructure_planet_custom_unavailable)
                WorldInfrastructureStore.useOfficialPlanet(app) ->
                    TransferEvent.World(R.string.infrastructure_planet_official_selected, restart = true)
                else -> TransferEvent.World(R.string.infrastructure_storage_failed)
            }
        }
    }

    fun deleteCustomPlanet() {
        runTransfer(TransferEvent.World(R.string.infrastructure_planet_delete_failed)) {
            val selected = WorldInfrastructureStore.customPlanetSelected(app)
            if (WorldInfrastructureStore.deleteCustomPlanet(app)) {
                TransferEvent.World(R.string.infrastructure_planet_deleted, restart = true)
            } else {
                TransferEvent.World(
                    R.string.infrastructure_planet_delete_failed,
                    restart = selected && !WorldInfrastructureStore.customPlanetSelected(app),
                )
            }
        }
    }

    fun removeOfflineMoon(id: String) {
        runTransfer(TransferEvent.World(R.string.infrastructure_moon_import_failed)) {
            check(!TunnelState.state.value.tunnelActive && WorldInfrastructureStore.removeMoonFileOffline(app, id))
            TransferEvent.MoonRemoved(id)
        }
    }

    fun exportConfiguration(appearance: AppearanceSettings, includeWifi: Boolean) {
        prepare(true, includeWifi) {
            val document = currentConfiguration(appearance, includeWifi)
            "lunavane-config.json" to ClientConfigurationCodec.encode(document).toByteArray()
        }
    }

    fun exportWorld(moonId: String? = null) {
        prepare(false, false) {
            if (moonId == null) {
                val bytes = checkNotNull(WorldInfrastructureStore.readPlanetBytes(app))
                val id = WorldInfrastructureStore.inspect(bytes)?.worldId ?: "planet"
                "planet-$id.world" to bytes
            } else {
                val id = checkNotNull(normalizeWorldId(moonId))
                "moon-$id.moon" to checkNotNull(WorldInfrastructureStore.readMoonBytes(app, id))
            }
        }
    }

    private fun prepare(configuration: Boolean, wifi: Boolean, create: () -> Pair<String, ByteArray>) {
        if (busy) {
            queue.trySend(TransferEvent.World(R.string.document_transfer_busy))
            return
        }
        working = true
        viewModelScope.launch {
            try {
                val staged = withContext(documentIo) {
                    runCatching {
                        val (name, bytes) = create()
                        name to files.stage(bytes)
                    }.getOrNull()
                }
                if (staged == null) {
                    DiagnosticLog.append("Could not prepare document export")
                    queue.send(if (configuration) failed(true) else TransferEvent.World(R.string.infrastructure_export_unavailable))
                    return@launch
                }
                saved["token"] = staged.second
                saved["wifi"] = wifi
                saved["configuration"] = configuration
                working = false
                queue.send(TransferEvent.Choose(configuration, staged.first))
            } finally {
                working = false
            }
        }
    }

    private fun failed(configuration: Boolean) = if (configuration) {
        TransferEvent.Configuration(R.string.configuration_export_failed, true)
    } else {
        TransferEvent.World(R.string.infrastructure_export_failed)
    }

    fun finish(configuration: Boolean, uri: Uri?, launchFailed: Boolean = false) {
        val token = saved.remove<String>("token")
        val wifi = saved.remove<Boolean>("wifi") == true
        val matches = saved.remove<Boolean>("configuration") == configuration
        if (token == null || !matches) {
            DiagnosticLog.append("Document export session unavailable")
            if (token != null) viewModelScope.launch(Dispatchers.IO) { files.discard(token) }
            queue.trySend(failed(configuration))
            return
        }
        if (uri == null) {
            viewModelScope.launch(Dispatchers.IO) { files.discard(token) }
            DiagnosticLog.append(if (launchFailed) "Could not open document picker" else "Document export cancelled")
            if (launchFailed) queue.trySend(failed(configuration))
            return
        }
        runTransfer(failed(configuration)) {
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
