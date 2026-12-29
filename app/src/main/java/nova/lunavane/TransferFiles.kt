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

    fun stage(bytes: ByteArray): String {
        check(directory.isDirectory || directory.mkdirs())
        val token = UUID.randomUUID().toString()
        val target = file(token)
        try {
            target.writeBytes(bytes)
            return token
        } catch (failure: Exception) {
            target.delete()
            throw failure
        }
    }

    fun discard(token: String) {
        file(token).delete()
    }

    fun prune(now: Long = System.currentTimeMillis()) {
        directory.listFiles()?.forEach {
            if (it.lastModified() < now - 86_400_000L) it.delete()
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
