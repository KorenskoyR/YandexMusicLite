package com.korenskoy.yandexmusic.data.wave

import android.content.Context
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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

    @Suppress("UseKtx")
    fun load(accountKey: String): WaveTuning? {
        val raw = prefs.getString(keyFor(accountKey), null)
        return WaveTuning.fromStorageString(raw)
    }

    @Suppress("UseKtx", "ApplySharedPref")
    suspend fun save(accountKey: String, tuning: WaveTuning): Boolean = withContext(Dispatchers.IO) {
        prefs.edit().putString(keyFor(accountKey), tuning.toStorageString()).commit()
    }

    /** Migrates provisional `temp_*` key when the real Yandex UID arrives. */
    @Suppress("UseKtx", "ApplySharedPref")
    suspend fun migrateIfNeeded(fromKey: String, toKey: String) = withContext(Dispatchers.IO) {
        if (fromKey == toKey || fromKey.isBlank() || toKey.isBlank()) return@withContext
        val oldVal = prefs.getString(keyFor(fromKey), null) ?: return@withContext
        if (prefs.getString(keyFor(toKey), null) == null) {
            prefs.edit().putString(keyFor(toKey), oldVal).remove(keyFor(fromKey)).commit()
        } else {
            prefs.edit().remove(keyFor(fromKey)).commit()
        }
    }

    @Suppress("UseKtx", "ApplySharedPref")
    suspend fun clear(accountKey: String) = withContext(Dispatchers.IO) {
        prefs.edit().remove(keyFor(accountKey)).commit()
    }

    private fun keyFor(accountKey: String): String = KEY_PREFIX + accountKey.ifBlank { "default" }

    companion object {
        private const val PREFS_NAME = "wave_tuning_prefs"
        private const val KEY_PREFIX = "tuning_"
    }
}
