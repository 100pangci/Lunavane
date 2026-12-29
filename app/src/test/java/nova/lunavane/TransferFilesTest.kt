package nova.lunavane

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TransferFilesTest {
    @get:Rule val temp = TemporaryFolder()
    private val files get() = TransferFiles(temp.root)

    @Test fun exactLimitAndOverflow() {
        val data = ByteArray(4097) { it.toByte() }
        assertArrayEquals(data, data.inputStream().readLimited(data.size))
        assertThrows(IOException::class.java) { data.inputStream().readLimited(4096) }
    }

    @Test fun newStoreRestoresOriginalSnapshotOnce() {
        val data = ByteArray(2 * 1024 * 1024) { it.toByte() }
        val token = files.stage(data)
        val output = ByteArrayOutputStream()
        files.write(token) { output }
        assertArrayEquals(data, output.toByteArray())
        assertThrows(IOException::class.java) { files.write(token) { error("Must not open destination") } }
    }

    @Test fun cancelAndPruneRemoveSensitiveBytes() {
        files.discard(files.stage(byteArrayOf(1)))
        assertTrue(temp.root.listFiles()!!.isEmpty())
        files.stage(byteArrayOf(2))
        files.prune(Long.MAX_VALUE)
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun closeFailureIsNotSuccessAndCleansUp() {
        val token = files.stage(byteArrayOf(1))
        assertThrows(IOException::class.java) {
            files.write(token) {
                object : OutputStream() {
                    override fun write(b: Int) = Unit
                    override fun close() = throw IOException("provider failure")
                }
            }
        }
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun pruneProtectsLiveSessionButNotOrphan() {
        val token = files.stage(byteArrayOf(1))
        val orphan = files.stage(byteArrayOf(2))
        files.prune(now = System.currentTimeMillis() + 90_000_000L, active = token)
        assertTrue(files.available(token))
        assertFalse(files.available(orphan))
    }

    @Test fun sessionRejectsInvalidMetadataAndExpiredTokens() {
        val value = ExportSession(files.stage(byteArrayOf(1)), true, false, "backup.json", 1000)
        assertTrue(value.valid(1000))
        assertFalse(value.valid(999))
        assertFalse(value.valid(1000 + ExportSession.LIFETIME))
        assertFalse(value.copy(token = "../other").valid(1001))
        assertFalse(value.copy(name = "").valid(1001))
    }
}
