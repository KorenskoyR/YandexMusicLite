package com.korenskoy.yandexmusic.data.wave

import android.content.Context
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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

    /** Migrates provisional `temp_*` key when the real Yandex UID arrives. */
    @Suppress("UseKtx", "ApplySharedPref")
    suspend fun migrateIfNeeded(fromKey: String, toKey: String) = withContext(Dispatchers.IO) {
        if (fromKey == toKey || fromKey.isBlank() || toKey.isBlank()) return@withContext
        writeMutex.withLock {
            val oldVal = prefs.getString(keyFor(fromKey), null) ?: return@withContext
            val existing = prefs.getString(keyFor(toKey), null)
            if (existing == null) {
                prefs.edit().putString(keyFor(toKey), oldVal).remove(keyFor(fromKey)).commit()
                cache[toKey] = WaveTuning.fromStorageString(oldVal) ?: NONE
            } else {
                prefs.edit().remove(keyFor(fromKey)).commit()
            }
            cache.remove(fromKey)
        }
    }

    @Suppress("UseKtx", "ApplySharedPref")
    suspend fun clear(accountKey: String) = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            prefs.edit().remove(keyFor(accountKey)).commit()
            cache[accountKey] = NONE
        }
    }

    private fun keyFor(accountKey: String): String = KEY_PREFIX + accountKey.ifBlank { "default" }

    companion object {
        private const val PREFS_NAME = "wave_tuning_prefs"
        private const val KEY_PREFIX = "tuning_"
        private val NONE = Any()
    }
}
