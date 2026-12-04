package nova.lunavane

import android.content.Context
import android.util.AtomicFile
import androidx.core.content.edit
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale
import nova.lunavane.core.NativeCore

internal enum class WorldType {
    PLANET,
    MOON,
}

internal data class WorldRootInfo(
    val nodeId: String,
    val stableEndpoints: List<String>,
)

internal data class WorldInfo(
    val type: WorldType,
    val worldId: String,
    val timestamp: Long,
    val roots: List<WorldRootInfo>,
) {
    companion object {
        fun parse(nativeFields: Array<String>?): WorldInfo? {
            if (nativeFields.isNullOrEmpty()) return null
            val header = nativeFields.first().split('\t')
            if (header.size != 3) return null
            val type = when (header[0]) {
                "1" -> WorldType.PLANET
                "127" -> WorldType.MOON
                else -> return null
            }
            val worldId = normalizeWorldId(header[1]) ?: return null
            val timestamp = header[2].toLongOrNull() ?: return null
            val roots = nativeFields.drop(1).mapNotNull { line ->
                val fields = line.split('\t')
                val nodeId = fields.firstOrNull()?.let(::normalizeNodeId) ?: return@mapNotNull null
                WorldRootInfo(nodeId, fields.drop(1).filter(String::isNotBlank))
            }
            if (roots.size != nativeFields.size - 1) return null
            return WorldInfo(type, worldId, timestamp, roots)
        }

        private fun normalizeNodeId(value: String): String? {
            val normalized = value.lowercase(Locale.ROOT)
            return normalized.takeIf { it.length == 10 && it.all { ch -> ch.digitToIntOrNull(16) != null } }
        }
    }
}

internal data class MoonFileEntry(
    val worldId: String,
    val info: WorldInfo?,
    val imported: Boolean,
    val orbitRequestCount: Int,
    val filePresent: Boolean = false,
    val sourceName: String? = null,
    val error: String? = null,
)

internal data class InfrastructureSnapshot(
    val customPlanetSelected: Boolean,
    val planet: WorldInfo?,
    val planetSourceName: String? = null,
    val customPlanetAvailable: Boolean = false,
    val planetError: String? = null,
    val moonFiles: List<MoonFileEntry> = emptyList(),
)

internal sealed interface WorldImportResult {
    data class Success(val info: WorldInfo) : WorldImportResult
    data class Failure(val reason: WorldImportFailure) : WorldImportResult
}

internal enum class WorldImportFailure {
    TOO_LARGE,
    INVALID_WORLD,
    WRONG_TYPE,
    INVALID_UPDATE_SIGNATURE,
    STORAGE_ERROR,
}

internal object WorldInfrastructureStore {
    private const val PREFERENCES = "nova"
    private const val KEY_CUSTOM_PLANET_SELECTED = "customPlanetSelected"
    private const val KEY_CUSTOM_PLANET_SOURCE = "customPlanetSourceName"
    private val maxWorldBytes: Int get() = NativeCore.maxWorldBytes().coerceAtLeast(1)

    fun customPlanetSelected(context: Context): Boolean = context
        .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        .getBoolean(KEY_CUSTOM_PLANET_SELECTED, false)

    fun snapshot(context: Context): InfrastructureSnapshot {
        val stateDir = stateDirectory(context)
        val customSelected = customPlanetSelected(context)
        val customPlanetFile = customPlanetFile(context)
        val customPlanetAvailable = readWorldFile(customPlanetFile, WorldType.PLANET).info != null
        val planetFile = if (customSelected) customPlanetFile else File(stateDir, "planet")
        val planetRead = readWorldFile(planetFile, WorldType.PLANET)
        val orbitCounts = MoonStore.read(context).groupingBy(MoonSeed::worldId).eachCount()
        val importedIds = MoonStore.readImportedWorldIds(context)
        val moonDir = File(stateDir, "moons.d")
        val fileIds = moonDir.listFiles().orEmpty().mapNotNull { file ->
            val match = MOON_FILENAME.matchEntire(file.name) ?: return@mapNotNull null
            val id = normalizeWorldId(match.groupValues[1]) ?: return@mapNotNull null
            if (!isRegularFileWithoutFollowingLinks(file)) null else id
        }
        val ids = (importedIds + orbitCounts.keys + fileIds).distinct().sorted()
        val moons = ids.map { id ->
            val file = moonFile(context, id)
            val filePresent = isRegularFileWithoutFollowingLinks(file)
            val read = readWorldFile(file, WorldType.MOON)
            val imported = id in importedIds
            MoonFileEntry(
                worldId = id,
                info = read.info,
                imported = imported,
                orbitRequestCount = orbitCounts[id] ?: 0,
                filePresent = filePresent,
                sourceName = MoonStore.readImportedSource(context, id),
                error = read.error ?: if (imported && !filePresent) "missing" else null,
            )
        }
        return InfrastructureSnapshot(
            customPlanetSelected = customSelected,
            planet = planetRead.info,
            planetSourceName = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getString(KEY_CUSTOM_PLANET_SOURCE, null),
            customPlanetAvailable = customPlanetAvailable,
            planetError = planetRead.error ?: if (customSelected && !isRegularFileWithoutFollowingLinks(planetFile)) {
                "missing"
            } else {
                null
            },
            moonFiles = moons,
        )
    }

    fun importPlanet(context: Context, bytes: ByteArray, sourceName: String? = null): WorldImportResult {
        val info = inspect(bytes) ?: return invalidResult(bytes)
        if (info.type != WorldType.PLANET) return WorldImportResult.Failure(WorldImportFailure.WRONG_TYPE)
        val currentFile = if (customPlanetSelected(context)) {
            customPlanetFile(context)
        } else {
            File(stateDirectory(context), "planet")
        }
        val current = readBytes(currentFile)
        if (rejectsWorldUpdate(current, info, bytes)) {
            return WorldImportResult.Failure(WorldImportFailure.INVALID_UPDATE_SIGNATURE)
        }
        val target = customPlanetFile(context)
        val previous = readBytes(target)
        if (rejectsWorldUpdate(previous, info, bytes)) {
            return WorldImportResult.Failure(WorldImportFailure.INVALID_UPDATE_SIGNATURE)
        }
        if (!atomicWrite(target, bytes)) {
            return WorldImportResult.Failure(WorldImportFailure.STORAGE_ERROR)
        }
        val saved = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_CUSTOM_PLANET_SELECTED, true)
            .putString(KEY_CUSTOM_PLANET_SOURCE, sanitizeSourceName(sourceName))
            .commit()
        if (!saved) {
            restoreFile(target, previous)
            return WorldImportResult.Failure(WorldImportFailure.STORAGE_ERROR)
        }
        return WorldImportResult.Success(info)
    }

    fun useOfficialPlanet(context: Context): Boolean = context
        .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        .edit()
        .putBoolean(KEY_CUSTOM_PLANET_SELECTED, false)
        .commit()

    fun useCustomPlanet(context: Context): Boolean {
        val world = readWorldFile(customPlanetFile(context), WorldType.PLANET)
        if (world.info == null) return false
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_CUSTOM_PLANET_SELECTED, true)
            .commit()
    }

    fun deleteCustomPlanet(context: Context): Boolean {
        if (!useOfficialPlanet(context)) return false
        val file = customPlanetFile(context)
        val deleted = runCatching {
            AtomicFile(file).delete()
            !Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        }.getOrDefault(false)
        if (!deleted) return false
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_CUSTOM_PLANET_SOURCE)
            .commit()
        return true
    }

    fun importMoonOffline(
        context: Context,
        bytes: ByteArray,
        sourceName: String? = null,
    ): WorldImportResult {
        val info = inspect(bytes) ?: return invalidResult(bytes)
        if (info.type != WorldType.MOON) return WorldImportResult.Failure(WorldImportFailure.WRONG_TYPE)
        val target = moonFile(context, info.worldId)
        val current = readBytes(target)
        if (rejectsWorldUpdate(current, info, bytes)) {
            return WorldImportResult.Failure(WorldImportFailure.INVALID_UPDATE_SIGNATURE)
        }
        if (!atomicWrite(target, bytes)) return WorldImportResult.Failure(WorldImportFailure.STORAGE_ERROR)
        if (!MoonStore.addImportedWorld(context, info.worldId, sourceName)) {
            restoreFile(target, current)
            return WorldImportResult.Failure(WorldImportFailure.STORAGE_ERROR)
        }
        return WorldImportResult.Success(info)
    }

    fun removeMoonFileOffline(context: Context, worldId: String): Boolean {
        val normalized = normalizeWorldId(worldId) ?: return false
        val file = moonFile(context, normalized)
        val previous = readBytes(file)
        val removed = runCatching {
            AtomicFile(file).delete()
            !Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        }.getOrDefault(false)
        if (!removed) return false
        if (!MoonStore.removeImportedWorld(context, normalized)) {
            restoreFile(file, previous)
            return false
        }
        return true
    }

    fun readMoonBytes(context: Context, worldId: String): ByteArray? {
        val normalized = normalizeWorldId(worldId) ?: return null
        val file = moonFile(context, normalized)
        val bytes = readBytes(file) ?: return null
        val info = inspect(bytes) ?: return null
        return bytes.takeIf { info.type == WorldType.MOON && info.worldId == normalized }
    }

    fun readPlanetBytes(context: Context): ByteArray? {
        val file = if (customPlanetSelected(context)) customPlanetFile(context)
        else File(stateDirectory(context), "planet")
        val bytes = readBytes(file) ?: return null
        val info = inspect(bytes) ?: return null
        return bytes.takeIf { info.type == WorldType.PLANET }
    }

    fun stateDirectory(context: Context): File = File(context.filesDir, "zerotier")

    fun moonFile(context: Context, worldId: String): File = File(
        File(stateDirectory(context), "moons.d"),
        "${normalizeWorldId(worldId) ?: throw IllegalArgumentException("Invalid Moon world ID")}.moon",
    )

    fun inspect(bytes: ByteArray): WorldInfo? {
        if (bytes.isEmpty() || bytes.size > maxWorldBytes) return null
        return WorldInfo.parse(NativeCore.inspectWorld(bytes))
    }

    private fun customPlanetFile(context: Context): File = File(stateDirectory(context), "custom.planet")

    private fun sanitizeSourceName(value: String?): String = value
        ?.substringAfterLast('/')
        ?.substringAfterLast('\\')
        ?.filterNot { Character.isISOControl(it) }
        ?.trim()
        ?.take(120)
        ?.ifBlank { "Imported Planet file" }
        ?: "Imported Planet file"

    private fun rejectsWorldUpdate(current: ByteArray?, candidate: WorldInfo, bytes: ByteArray): Boolean {
        if (current == null || current.isEmpty()) return false
        val currentInfo = inspect(current) ?: return false
        return isWorldUpdateRejected(currentInfo, candidate, current.contentEquals(bytes)) {
            NativeCore.isWorldUpdateValid(current, bytes)
        }
    }

    private fun invalidResult(bytes: ByteArray): WorldImportResult = WorldImportResult.Failure(
        if (bytes.size > maxWorldBytes) WorldImportFailure.TOO_LARGE else WorldImportFailure.INVALID_WORLD,
    )

    private data class WorldRead(val info: WorldInfo?, val error: String?)

    private fun readWorldFile(file: File, expectedType: WorldType): WorldRead {
        if (!isRegularFileWithoutFollowingLinks(file)) return WorldRead(null, null)
        val bytes = readBytes(file) ?: return WorldRead(null, "read")
        val info = inspect(bytes) ?: return WorldRead(null, "invalid")
        if (info.type != expectedType) return WorldRead(null, "type")
        return WorldRead(info, null)
    }

    private fun readBytes(file: File): ByteArray? {
        if (!isRegularFileWithoutFollowingLinks(file)) return null
        val limit = maxWorldBytes
        return runCatching {
            FileInputStream(file).use { input ->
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
            }
        }.getOrNull()
    }

    private fun atomicWrite(file: File, bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > maxWorldBytes) return false
        if (Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            !isRegularFileWithoutFollowingLinks(file)
        ) return false
        return runCatching {
            file.parentFile?.mkdirs()
            val atomic = AtomicFile(file)
            val output = atomic.startWrite()
            try {
                output.write(bytes)
                output.fd.sync()
                atomic.finishWrite(output)
            } catch (exception: Exception) {
                atomic.failWrite(output)
                throw exception
            }
            true
        }.getOrDefault(false)
    }

    private fun restoreFile(file: File, bytes: ByteArray?) {
        if (bytes != null) {
            atomicWrite(file, bytes)
        } else {
            runCatching { AtomicFile(file).delete() }
        }
    }

    private fun isRegularFileWithoutFollowingLinks(file: File): Boolean = runCatching {
        Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
    }.getOrDefault(false)

    private val MOON_FILENAME = Regex("([0-9a-fA-F]{16})\\.moon")
}

internal fun isWorldUpdateRejected(
    current: WorldInfo,
    candidate: WorldInfo,
    contentsEqual: Boolean,
    coreValidatesUpdate: () -> Boolean,
): Boolean = current.worldId == candidate.worldId && !contentsEqual && !coreValidatesUpdate()

internal fun normalizeWorldId(value: String): String? {
    val normalized = value.trim().lowercase(Locale.ROOT)
    return normalized.takeIf {
        it.length == 16 && it != "0000000000000000" && it.all { ch -> ch.digitToIntOrNull(16) != null }
    }
}
