package nova.lunavane

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import nova.lunavane.core.NativeCore
import nova.lunavane.vpn.ZeroTierVpnService

// Work already accepted by the app must outlive an Activity and its ViewModel.
internal val documentIo = Dispatchers.IO.limitedParallelism(1)
internal val documentScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

internal fun reportTransferFailure(operation: String, failure: Throwable) {
    DiagnosticLog.append("Document $operation failed (${failure.javaClass.simpleName})")
}

internal class WorldOperations(
    private val app: Context,
    private val tunnelActive: () -> Boolean = { TunnelState.state.value.tunnelActive },
) {
    private data class Feedback(
        val message: Int,
        val restart: Boolean = false,
        val id: String? = null,
        val changed: Boolean = restart,
    )

    private fun submit(failure: Feedback, action: () -> Feedback?) {
        documentScope.launch(documentIo) {
            val result = try {
                action()
            } catch (error: Exception) {
                reportTransferFailure("World operation", error)
                failure
            }
            if (result == null) return@launch
            val text = result.id?.let { app.getString(result.message, it) } ?: app.getString(result.message)
            TunnelState.update {
                it.copy(
                    infrastructureMessage = text,
                    worldRevision = if (result.changed) it.worldRevision + 1 else it.worldRevision,
                )
            }
            if (result.restart && tunnelActive()) {
                try {
                    send(ZeroTierVpnService.ACTION_RESTART_INFRASTRUCTURE)
                } catch (error: Exception) {
                    reportTransferFailure("Planet restart", error)
                    TunnelState.update { it.copy(infrastructureMessage = app.getString(R.string.infrastructure_restart_failed)) }
                }
            }
        }
    }

    private fun send(action: String, configure: Intent.() -> Unit = {}) {
        checkNotNull(app.startService(Intent(app, ZeroTierVpnService::class.java).setAction(action).apply(configure)))
    }

    private fun onlineMoon(id: String, bytes: ByteArray, source: String?): Feedback {
        return try {
            send(ZeroTierVpnService.ACTION_IMPORT_MOON) {
                putExtra(ZeroTierVpnService.EXTRA_MOON_WORLD_ID, id)
                putExtra(ZeroTierVpnService.EXTRA_WORLD_BYTES, bytes)
                putExtra(ZeroTierVpnService.EXTRA_WORLD_SOURCE, source)
            }
            Feedback(R.string.infrastructure_moon_import_submitted)
        } catch (error: Exception) {
            reportTransferFailure("Moon submission", error)
            Feedback(R.string.infrastructure_moon_import_failed)
        }
    }

    private fun updateMoonIds() {
        val ids = MoonStore.readImportedWorldIds(app)
        TunnelState.update { it.copy(importedMoonIds = ids) }
    }

    private fun imported(planet: Boolean, result: WorldImportResult): Feedback {
        if (result is WorldImportResult.Failure) return Feedback(errorMessage(result.reason))
        if (planet) return Feedback(R.string.infrastructure_planet_imported, restart = true)
        updateMoonIds()
        return Feedback(R.string.infrastructure_moon_imported_offline, changed = true)
    }

    private fun errorMessage(reason: WorldImportFailure) = when (reason) {
        WorldImportFailure.TOO_LARGE -> R.string.infrastructure_world_too_large
        WorldImportFailure.INVALID_WORLD -> R.string.infrastructure_world_invalid
        WorldImportFailure.WRONG_TYPE -> R.string.infrastructure_world_wrong_type
        WorldImportFailure.INVALID_UPDATE_SIGNATURE -> R.string.infrastructure_world_update_rejected
        WorldImportFailure.STORAGE_ERROR -> R.string.infrastructure_storage_failed
    }

    fun removeMoon(worldId: String) {
        val id = normalizeWorldId(worldId) ?: return
        submit(Feedback(R.string.infrastructure_moon_import_failed)) {
            if (tunnelActive()) {
                send(ZeroTierVpnService.ACTION_REMOVE_MOON_FILE) {
                    putExtra(ZeroTierVpnService.EXTRA_MOON_WORLD_ID, id)
                }
                return@submit null
            }
            check(WorldInfrastructureStore.removeMoonFileOffline(app, id))
            updateMoonIds()
            Feedback(R.string.infrastructure_moon_local_file_removed, id = id, changed = true)
        }
    }

    fun importWorld(uri: Uri, planet: Boolean) {
        submit(Feedback(R.string.infrastructure_import_read_failed)) {
            val resolver = app.contentResolver
            val bytes = checkNotNull(resolver.openInputStream(uri)).use {
                it.readLimited(NativeCore.maxWorldBytes().coerceAtLeast(1))
            }
            val source = runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            }.onFailure { reportTransferFailure("source metadata", it) }.getOrNull()
            if (planet) {
                imported(true, WorldInfrastructureStore.importPlanet(app, bytes, source))
            } else {
                val info = WorldInfrastructureStore.inspect(bytes)
                when {
                    info?.type != WorldType.MOON -> Feedback(R.string.infrastructure_world_invalid)
                    tunnelActive() -> onlineMoon(info.worldId, bytes, source)
                    else -> imported(false, WorldInfrastructureStore.importMoonOffline(app, bytes, source))
                }
            }
        }
    }

    fun usePlanet(custom: Boolean) {
        submit(Feedback(R.string.infrastructure_storage_failed)) {
            when {
                custom && WorldInfrastructureStore.useCustomPlanet(app) ->
                    Feedback(R.string.infrastructure_planet_custom_selected, restart = true)
                custom -> Feedback(R.string.infrastructure_planet_custom_unavailable)
                WorldInfrastructureStore.useOfficialPlanet(app) ->
                    Feedback(R.string.infrastructure_planet_official_selected, restart = true)
                else -> Feedback(R.string.infrastructure_storage_failed)
            }
        }
    }

    fun deleteCustomPlanet() {
        submit(Feedback(R.string.infrastructure_planet_delete_failed)) {
            val selected = WorldInfrastructureStore.customPlanetSelected(app)
            if (WorldInfrastructureStore.deleteCustomPlanet(app)) {
                Feedback(R.string.infrastructure_planet_deleted, restart = true)
            } else {
                Feedback(
                    R.string.infrastructure_planet_delete_failed,
                    restart = selected && !WorldInfrastructureStore.customPlanetSelected(app),
                )
            }
        }
    }
}
