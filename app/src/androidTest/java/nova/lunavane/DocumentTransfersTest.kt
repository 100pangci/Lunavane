package nova.lunavane

import android.app.Application
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import nova.lunavane.ui.AppearanceSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentTransfersTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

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
            assertTrue(withTimeout(10000) { original.events.first() } is TransferEvent.Choose)
            val restored = withContext(Dispatchers.Main) {
                val state = SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) })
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
        assertTrue(withTimeout(10000) { model.events.first() } is TransferEvent.Choose)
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
