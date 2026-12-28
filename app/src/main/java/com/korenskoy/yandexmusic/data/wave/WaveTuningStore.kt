package com.korenskoy.yandexmusic.data.wave

import android.content.Context
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Durable per-account persistence for My Wave tuning (`WaveTuning`) outside CacheDatabase.
 * Uses synchronous SharedPreferences.commit() on Dispatchers.IO so head units (e.g. Teyes CC3)
 * never lose tuning settings on sudden ACC power-off (#17).
 */
@Singleton
class WaveTuningStore @Inject constructor(
    @ApplicationContext context: Context
) {
    private val appContext = context.applicationContext
    private val prefs by lazy { appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private val cache = ConcurrentHashMap<String, Any>()
    private val writeMutex = Mutex()

    @Suppress("UseKtx")
    fun load(accountKey: String): WaveTuning? {
        cache[accountKey]?.let { return it as? WaveTuning }
        val parsed = WaveTuning.fromStorageString(prefs.getString(keyFor(accountKey), null))
        cache[accountKey] = parsed ?: NONE
        return parsed
    }

    /** Loads [accountKey]'s tuning off the main thread and populates the in-memory cache. */
    suspend fun loadAsync(accountKey: String): WaveTuning? = withContext(Dispatchers.IO) {
        load(accountKey)
    }

    @Suppress("UseKtx", "ApplySharedPref")
    suspend fun save(accountKey: String, tuning: WaveTuning): Boolean = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val ok = prefs.edit().putString(keyFor(accountKey), tuning.toStorageString()).commit()
            if (ok) cache[accountKey] = tuning
            ok
        }
    }

    /** A prepared favorite-only shelf exists even when the player has never started a track. */
    @Suppress("UseKtx", "ApplySharedPref")
    internal suspend fun saveShelfArtists(accountKey: String, owners: Map<String, String>) = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val key = keyFor(accountKey) + TRACK_KEY_SEPARATOR + "artists"
            val encoded = owners.takeIf { it.isNotEmpty() }?.let { Json.encodeToString(it) }
            if (prefs.getString(key, null) != encoded) prefs.edit().putString(key, encoded).commit()
        }
    }

    internal suspend fun shelfArtists(accountKey: String): Map<String, String> = withContext(Dispatchers.IO) {
        val key = keyFor(accountKey) + TRACK_KEY_SEPARATOR + "artists"
        val encoded = prefs.getString(key, null) ?: return@withContext emptyMap()
        runCatching { Json.decodeFromString<Map<String, String>>(encoded) }.getOrDefault(emptyMap())
    }

    /** Migrates provisional `temp_*` key and any per-track keys when the real Yandex UID arrives. */
    @Suppress("UseKtx", "ApplySharedPref")
    suspend fun migrateIfNeeded(fromKey: String, toKey: String) = withContext(Dispatchers.IO) {
        if (fromKey == toKey || fromKey.isBlank() || toKey.isBlank()) return@withContext
        writeMutex.withLock {
            val fromPrefKey = keyFor(fromKey)
            val toPrefKey = keyFor(toKey)
            val fromPrefPrefix = "$fromPrefKey$TRACK_KEY_SEPARATOR"
            val fromCachePrefix = "$fromKey$TRACK_KEY_SEPARATOR"
            val keysToMigrate = prefs.all.keys.filter { it == fromPrefKey || it.startsWith(fromPrefPrefix) }
            if (keysToMigrate.isNotEmpty()) {
                val editor = prefs.edit()
                val migratedCache = mutableListOf<Pair<String, Any>>()
                for (oldPrefKey in keysToMigrate) {
                    val suffix = oldPrefKey.removePrefix(fromPrefKey)
                    val newPrefKey = toPrefKey + suffix
                    val oldVal = prefs.getString(oldPrefKey, null)
                    if (oldVal != null && prefs.getString(newPrefKey, null) == null) {
                        editor.putString(newPrefKey, oldVal)
                        migratedCache += (toKey + suffix) to (WaveTuning.fromStorageString(oldVal) ?: NONE)
                    }
                    editor.remove(oldPrefKey)
                }
                if (editor.commit()) {
                    for ((newCacheKey, value) in migratedCache) {
                        cache[newCacheKey] = value
                    }
                }
            }
            cache.remove(fromKey)
            cache.keys.filter { it.startsWith(fromCachePrefix) }.forEach { cache.remove(it) }
        }
    }

    @Suppress("UseKtx", "ApplySharedPref")
    suspend fun clear(accountKey: String) = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val prefKey = keyFor(accountKey)
            val prefPrefix = "$prefKey$TRACK_KEY_SEPARATOR"
            val cachePrefix = "$accountKey$TRACK_KEY_SEPARATOR"
            val editor = prefs.edit().remove(prefKey)
            prefs.all.keys.filter { it.startsWith(prefPrefix) }.forEach { editor.remove(it) }
            editor.commit()
            cache[accountKey] = NONE
            cache.keys.filter { it.startsWith(cachePrefix) }.forEach { cache.remove(it) }
        }
    }

    private fun keyFor(accountKey: String): String = KEY_PREFIX + accountKey.ifBlank { "default" }

    companion object {
        private const val PREFS_NAME = "wave_tuning_prefs"
        private const val KEY_PREFIX = "tuning_"
        private const val TRACK_KEY_SEPARATOR = "__"
        private val NONE = Any()
    }
}
