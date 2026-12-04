package nova.lunavane

import android.content.Context
import android.util.Base64

internal data class MoonSeed(val worldId: String, val seed: String)

internal data class MoonStoreResult(val entries: List<MoonSeed>, val persisted: Boolean)

internal fun mergeMoonSeed(entries: List<MoonSeed>, entry: MoonSeed): List<MoonSeed> =
    (entries.filterNot { it == entry } + entry)
        .sortedWith(compareBy(MoonSeed::worldId, MoonSeed::seed))

internal object MoonStore {
    private const val PREFERENCES = "nova"
    private const val KEY_MOON_SEEDS = "moonSeeds"
    private const val KEY_IMPORTED_MOON_IDS = "importedMoonWorldIds"
    private const val KEY_IMPORTED_MOON_SOURCES = "importedMoonSources"

    fun read(context: Context): List<MoonSeed> = context
        .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        .getStringSet(KEY_MOON_SEEDS, emptySet())
        .orEmpty()
        .mapNotNull { value ->
            val parts = value.split(':', limit = 2)
            if (parts.size != 2) return@mapNotNull null
            val worldId = parts[0].lowercase()
            val seed = parts[1].lowercase()
            if (worldId.length != 16 || seed.length != 10 ||
                worldId.toULongOrNull(16) == null || seed.toULongOrNull(16) == null ||
                worldId.all { it.digitToIntOrNull(16) != null }.not() ||
                seed.all { it.digitToIntOrNull(16) != null }.not()
            ) {
                return@mapNotNull null
            }
            MoonSeed(worldId, seed)
        }
        .sortedWith(compareBy(MoonSeed::worldId, MoonSeed::seed))

    fun save(context: Context, entries: List<MoonSeed>): Boolean {
        val values = entries.map { "${it.worldId}:${it.seed}" }.toSet()
        val imported = readImportedWorldIds(context)
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(KEY_MOON_SEEDS, values)
            .putStringSet(KEY_IMPORTED_MOON_IDS, imported)
            .commit()
    }

    fun readImportedWorldIds(context: Context): Set<String> = context
        .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        .getStringSet(KEY_IMPORTED_MOON_IDS, emptySet())
        .orEmpty()
        .mapNotNull(::normalizeWorldId)
        .toSet()

    fun readImportedSources(context: Context): Map<String, String> {
        val values = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getStringSet(KEY_IMPORTED_MOON_SOURCES, emptySet()).orEmpty()
        return readSourceMap(values)
    }

    internal fun stage(
        editor: android.content.SharedPreferences.Editor,
        entries: List<MoonSeed>,
        importedWorldIds: Set<String>,
        importedSources: Map<String, String>,
    ) {
        val normalizedEntries = entries.mapNotNull { entry ->
            val worldId = normalizeWorldId(entry.worldId) ?: return@mapNotNull null
            val seed = entry.seed.lowercase()
            if (seed.length != 10 || seed.any { it.digitToIntOrNull(16) == null }) return@mapNotNull null
            "$worldId:$seed"
        }.toSet()
        val normalizedIds = importedWorldIds.mapNotNull(::normalizeWorldId).toSet()
        val normalizedSources = importedSources.mapNotNull { (rawId, source) ->
            normalizeWorldId(rawId)?.let { it to sanitizeSourceName(source) }
        }.toMap().filterKeys { it in normalizedIds }
        editor.putStringSet(KEY_MOON_SEEDS, normalizedEntries)
        editor.putStringSet(KEY_IMPORTED_MOON_IDS, normalizedIds)
        editor.putStringSet(KEY_IMPORTED_MOON_SOURCES, encodeSourceMap(normalizedSources))
    }

    fun addImportedWorld(context: Context, worldId: String, sourceName: String? = null): Boolean {
        val normalized = normalizeWorldId(worldId) ?: return false
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val current = preferences.getStringSet(KEY_IMPORTED_MOON_IDS, emptySet()).orEmpty()
        val sources = readSourceMap(preferences.getStringSet(KEY_IMPORTED_MOON_SOURCES, emptySet()).orEmpty())
        val cleanName = sourceName?.let(::sanitizeSourceName)
        val selectedName = cleanName ?: sources[normalized] ?: "Imported Moon file"
        val updatedSources = sources + (normalized to selectedName)
        return preferences.edit()
            .putStringSet(KEY_IMPORTED_MOON_IDS, current + normalized)
            .putStringSet(KEY_IMPORTED_MOON_SOURCES, encodeSourceMap(updatedSources))
            .commit()
    }

    fun readImportedSource(context: Context, worldId: String): String? {
        val normalized = normalizeWorldId(worldId) ?: return null
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        return readSourceMap(preferences.getStringSet(KEY_IMPORTED_MOON_SOURCES, emptySet()).orEmpty())[normalized]
    }

    fun removeImportedWorld(context: Context, worldId: String): Boolean {
        val normalized = normalizeWorldId(worldId) ?: return false
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val current = preferences.getStringSet(KEY_IMPORTED_MOON_IDS, emptySet()).orEmpty()
        val sources = readSourceMap(preferences.getStringSet(KEY_IMPORTED_MOON_SOURCES, emptySet()).orEmpty()) - normalized
        return preferences.edit()
            .putStringSet(KEY_IMPORTED_MOON_IDS, current - normalized)
            .putStringSet(KEY_IMPORTED_MOON_SOURCES, encodeSourceMap(sources))
            .commit()
    }

    private fun readSourceMap(values: Set<String>): Map<String, String> = values.mapNotNull { value ->
        val separator = value.indexOf(':')
        if (separator <= 0) return@mapNotNull null
        val worldId = normalizeWorldId(value.substring(0, separator)) ?: return@mapNotNull null
        val source = runCatching {
            Base64.decode(value.substring(separator + 1), Base64.DEFAULT).toString(Charsets.UTF_8)
        }.getOrNull()?.let(::sanitizeSourceName) ?: return@mapNotNull null
        worldId to source
    }.toMap()

    private fun encodeSourceMap(values: Map<String, String>): Set<String> = values.map { (id, source) ->
        "$id:${Base64.encodeToString(source.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)}"
    }.toSet()

    private fun sanitizeSourceName(value: String): String = value
        .filterNot(Char::isISOControl)
        .trim()
        .take(120)
        .ifBlank { "Imported Moon file" }

    fun upsert(context: Context, entry: MoonSeed): MoonStoreResult {
        val entries = mergeMoonSeed(read(context), entry)
        return MoonStoreResult(entries, save(context, entries))
    }

    fun remove(context: Context, worldId: String): MoonStoreResult {
        val normalized = normalizeWorldId(worldId) ?: return MoonStoreResult(read(context), false)
        val entries = read(context).filterNot { it.worldId == normalized }
        val imported = readImportedWorldIds(context) - normalized
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val sources = readSourceMap(preferences.getStringSet(KEY_IMPORTED_MOON_SOURCES, emptySet()).orEmpty()) - normalized
        val values = entries.map { "${it.worldId}:${it.seed}" }.toSet()
        val persisted = preferences.edit()
            .putStringSet(KEY_MOON_SEEDS, values)
            .putStringSet(KEY_IMPORTED_MOON_IDS, imported)
            .putStringSet(KEY_IMPORTED_MOON_SOURCES, encodeSourceMap(sources))
            .commit()
        return MoonStoreResult(entries, persisted)
    }
}
