package nova.lunavane

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

internal fun InputStream.readLimited(limit: Int): ByteArray {
    val output = ByteArrayOutputStream(minOf(limit, 4096))
    val buffer = ByteArray(4096)
    while (true) {
        val count = read(buffer)
        if (count < 0) return output.toByteArray()
        if (count > limit - output.size()) throw IOException("Document exceeds size limit")
        output.write(buffer, 0, count)
    }
}

/** Only a random token, never document bytes, goes into saved state. */
internal class TransferFiles(private val directory: File) {
    private fun file(token: String): File {
        require(UUID.fromString(token).toString() == token)
        return File(directory, token)
    }

    fun stage(bytes: ByteArray, token: String = UUID.randomUUID().toString()): String {
        check(directory.isDirectory || directory.mkdirs())
        val target = file(token)
        val pending = File(directory, "$token.tmp")
        try {
            pending.writeBytes(bytes)
            check(pending.renameTo(target))
            return token
        } catch (failure: Exception) {
            pending.delete()
            throw failure
        }
    }

    fun stagedWorld(token: String, limit: Int) = file(token).inputStream().use { it.readLimited(limit) }

    fun available(token: String): Boolean = file(token).let { it.isFile && it.length() > 0 }

    fun discard(token: String) {
        file(token).delete()
    }

    fun prune(now: Long = System.currentTimeMillis(), active: String? = null) {
        directory.listFiles()?.forEach {
            if (it.name != active && it.lastModified() < now - 86_400_000L) it.delete()
        }
    }

    fun write(token: String, destination: () -> OutputStream?) {
        val source = file(token)
        try {
            source.inputStream().use { input ->
                val stream = destination() ?: throw IOException("Cannot open document")
                stream.use { input.copyTo(it) }
            }
        } finally {
            source.delete()
        }
    }
}

internal enum class ExportPhase { READY, WAITING }

internal data class ExportSession(
    val token: String,
    val configuration: Boolean,
    val wifi: Boolean,
    val name: String,
    val created: Long,
    val phase: ExportPhase = ExportPhase.READY,
) {
    fun valid(now: Long): Boolean = name.isNotBlank() && created > 0 && created <= now &&
        now - created < LIFETIME && runCatching { UUID.fromString(token).toString() == token }.getOrDefault(false)

    companion object {
        const val LIFETIME = 48 * 60 * 60 * 1000L
    }
}
