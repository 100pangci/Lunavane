package nova.lunavane

import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import nova.lunavane.ui.AppearanceSettings
import nova.lunavane.vpn.ZeroTierVpnService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentTransfersTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun restore(saved: SavedStateHandle): SavedStateHandle {
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(saved.get<Bundle>("export"))
            parcel.setDataPosition(0)
            return SavedStateHandle(mapOf("export" to parcel.readBundle()))
        } finally {
            parcel.recycle()
        }
    }

    private suspend fun claimReady(model: DocumentTransfers) {
        val session = withTimeout(10000) { model.ready.filterNotNull().first() }
        withContext(Dispatchers.Main) {
            assertTrue(model.launchPicker(session) { assertEquals(session.name, it) })
            assertFalse(model.launchPicker(session) { error("duplicate launch") })
        }
    }

    @Test fun processLossBeforePickerReplaysOnlyUnclaimedLaunch() = runBlocking {
        val saved = SavedStateHandle()
        lateinit var beforeStaging: SavedStateHandle
        val original = withContext(Dispatchers.Main) {
            DocumentTransfers(app, saved).also {
                it.exportConfiguration(AppearanceSettings(), true)
                beforeStaging = restore(saved)
            }
        }
        val pending = withTimeout(10000) { original.ready.filterNotNull().first() }
        val restored = withContext(Dispatchers.Main) { DocumentTransfers(app, beforeStaging) }
        assertEquals(pending, withTimeout(10000) { restored.ready.filterNotNull().first() })
        withContext(Dispatchers.Main) {
            assertFalse(restored.launchPicker(pending) {
                assertEquals(pending.name, it)
                throw IllegalStateException("picker unavailable")
            })
            assertFalse(restored.busy)
        }
        assertEquals(TransferEvent.Configuration(R.string.configuration_export_failed, true),
            withTimeout(10000) { restored.events.first() })
    }

    @Test fun lostResultAfterResumeUnlocksExport() = runBlocking {
        val saved = SavedStateHandle()
        val model = withContext(Dispatchers.Main) {
            DocumentTransfers(app, saved).also { it.exportConfiguration(AppearanceSettings(), false) }
        }
        claimReady(model)
        withContext(Dispatchers.Main) {
            val restored = DocumentTransfers(app, restore(saved))
            restored.recoverLostResult()
            assertFalse(restored.busy)
            assertEquals(null, restored.ready.value)
        }
    }

    @Test fun waitingSessionDoesNotRelaunchAndCanCancel() = runBlocking {
        val saved = SavedStateHandle()
        val model = withContext(Dispatchers.Main) {
            DocumentTransfers(app, saved).also { it.exportConfiguration(AppearanceSettings(), false) }
        }
        claimReady(model)
        val restored = withContext(Dispatchers.Main) { DocumentTransfers(app, restore(saved)) }
        withContext(documentIo) { Unit }
        withContext(Dispatchers.Main) {
            assertTrue(restored.busy)
            assertEquals(null, restored.ready.value)
            restored.finish(true, null)
            assertFalse(restored.busy)
        }
    }

    @Test fun expiredOrEvictedExportReleasesBusy() = runBlocking {
        for (expired in listOf(true, false)) {
            val saved = SavedStateHandle()
            val model = withContext(Dispatchers.Main) {
                DocumentTransfers(app, saved).also { it.exportConfiguration(AppearanceSettings(), false) }
            }
            val value = withTimeout(10000) { model.ready.filterNotNull().first() }
            if (!expired) TransferFiles(File(app.cacheDir, "document-exports")).discard(value.token)
            val restored = withContext(Dispatchers.Main) {
                val state = restore(saved)
                if (expired) state.get<Bundle>("export")?.putLong("created", 1L)
                DocumentTransfers(app, state)
            }
            assertEquals(TransferEvent.Configuration(R.string.configuration_export_failed, true),
                withTimeout(10000) { restored.events.first() })
            withContext(Dispatchers.Main) { assertFalse(restored.busy) }
        }
    }

    @Test fun planetSwitchDispatchesRestartWithoutUiCollector() = runBlocking {
        val dispatched = CompletableDeferred<String?>()
        val prefs = "test-world-${System.nanoTime()}"
        val context = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String?, mode: Int) = app.getSharedPreferences(prefs, mode)
            override fun startService(service: Intent): ComponentName? {
                dispatched.complete(service.action)
                return service.component
            }
        }
        val previous = TunnelState.state.value.infrastructureMessage
        try {
            WorldOperations(context) { true }.usePlanet(false)
            assertEquals(ZeroTierVpnService.ACTION_RESTART_INFRASTRUCTURE, withTimeout(10000) { dispatched.await() })
        } finally {
            app.deleteSharedPreferences(prefs)
            TunnelState.update { it.copy(infrastructureMessage = previous) }
        }
    }

    @Test fun backgroundFailurePublishesWithoutActivityAndRedactsUri() = runBlocking {
        val previous = TunnelState.state.value.infrastructureMessage
        val secret = "private-source-identifier"
        try {
            TunnelState.update { it.copy(infrastructureMessage = "") }
            val last = DiagnosticLog.entries.value.maxOfOrNull { it.id } ?: 0L
            WorldOperations(app).importWorld(Uri.fromFile(File(app.cacheDir, secret)), true)
            withTimeout(10000) { TunnelState.state.first { it.infrastructureMessage.isNotEmpty() } }
            assertEquals(app.getString(R.string.infrastructure_import_read_failed), TunnelState.state.value.infrastructureMessage)
            val logs = DiagnosticLog.entries.value.filter { it.id > last }
            assertTrue(logs.any { it.message.contains("FileNotFoundException") })
            assertFalse(logs.any { it.message.contains(secret) })
        } finally {
            TunnelState.update { it.copy(infrastructureMessage = previous) }
        }
    }

    @Test fun activityRecreationRetainsTransferOwner() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var before: DocumentTransfers
            scenario.onActivity { before = ViewModelProvider(it)[DocumentTransfers::class.java] }
            scenario.recreate()
            scenario.onActivity { assertSame(before, ViewModelProvider(it)[DocumentTransfers::class.java]) }
        }
    }

    @Test fun restoredExportWritesOnlyAfterPickerReturns() = runBlocking {
        val target = File.createTempFile("transfer", ".json", app.cacheDir)
        try {
            val saved = SavedStateHandle()
            val original = withContext(Dispatchers.Main) {
                DocumentTransfers(app, saved).also { it.exportConfiguration(AppearanceSettings(), true) }
            }
            claimReady(original)
            val restored = withContext(Dispatchers.Main) {
                val state = restore(saved)
                DocumentTransfers(app, state).also { it.finish(true, Uri.fromFile(target)) }
            }
            val result = withTimeout(10000) { restored.events.first() }
            assertEquals(TransferEvent.Configuration(R.string.configuration_export_complete, false), result)
            assertTrue(ClientConfigurationCodec.decode(target.readText()) != null)
        } finally {
            target.delete()
        }
        Unit
    }

    @Test fun cancellingDoesNotLogSuccessfulWifiExport() = runBlocking {
        val last = DiagnosticLog.entries.value.maxOfOrNull { it.id } ?: 0L
        val model = withContext(Dispatchers.Main) {
            DocumentTransfers(app, SavedStateHandle()).also { it.exportConfiguration(AppearanceSettings(), true) }
        }
        claimReady(model)
        withContext(Dispatchers.Main) { model.finish(true, null) }
        assertFalse(DiagnosticLog.entries.value.any { it.id > last && it.message.startsWith("Exported") })
    }

    @Test fun missingWorldSnapshotReportsFailure() = runBlocking {
        val model = withContext(Dispatchers.Main) {
            DocumentTransfers(app, SavedStateHandle()).also { it.finish(false, Uri.EMPTY) }
        }
        val result = withTimeout(10000) { model.events.first() }
        assertEquals(TransferEvent.World(R.string.infrastructure_export_failed), result)
    }
}
