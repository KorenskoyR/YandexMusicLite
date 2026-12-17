package com.korenskoy.yandexmusic.data.wave

import android.content.Context
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persistent 3rd-tier listening history for wave deduplication (id + canonical realId + primary artist).
 * Survives app restarts, head-unit ACC sleep and `clearWaveKeepHistory()`.
 */
@Singleton
class WaveHistoryStore @Inject constructor(
    @ApplicationContext context: Context
) {
    internal data class Entry(
        val id: String,
        val realId: String?,
        val artist: String?,
        val atMs: Long
    )

    private val appContext = context.applicationContext
    private val prefs by lazy { appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private val cache = HashMap<String, List<Entry>>()

    @Synchronized
    fun isRecentlyPlayed(accountKey: String, track: TrackDetailsDto, nowMs: Long = System.currentTimeMillis()): Boolean {
        val id = track.idString
        val realId = track.realId?.takeIf { it.isNotBlank() }
        val entries = loadActiveEntries(accountKey, nowMs)
        return entries.any { entry ->
            entry.id == id || (realId != null && (entry.realId == realId || entry.id == realId))
        }
    }

    @Synchronized
    fun isIdRecentlyPlayed(accountKey: String, id: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val entries = loadActiveEntries(accountKey, nowMs)
        return entries.any { it.id == id || it.realId == id }
    }

    @Synchronized
    fun recentQueueIds(accountKey: String, limit: Int = 20, nowMs: Long = System.currentTimeMillis()): List<String> =
        loadActiveEntries(accountKey, nowMs).takeLast(limit).map { it.id }

    @Suppress("UseKtx", "ApplySharedPref")
    suspend fun record(
        accountKey: String,
        id: String,
        realId: String?,
        artist: String?,
        atMs: Long = System.currentTimeMillis()
    ) = withContext(Dispatchers.IO) {
        if (id.isBlank() || id.startsWith("radio_") || id.startsWith("local_")) return@withContext
        val updated = synchronized(this@WaveHistoryStore) {
            val active = loadActiveEntries(accountKey, atMs)
                .filterNot { it.id == id }
                .toMutableList()
            active.add(Entry(id, realId?.takeIf { it.isNotBlank() }, artist?.takeIf { it.isNotBlank() }, atMs))
            val trimmed = active.takeLast(MAX_ENTRIES)
            cache[accountKey] = trimmed
            serialize(trimmed)
        }
        prefs.edit().putString(keyFor(accountKey), updated).commit()
    }

    @Suppress("UseKtx", "ApplySharedPref")
    suspend fun clear(accountKey: String) = withContext(Dispatchers.IO) {
        synchronized(this@WaveHistoryStore) { cache.remove(accountKey) }
        prefs.edit().remove(keyFor(accountKey)).commit()
    }

    /** Moves provisional `temp_*` history to resolved [toKey] when the real UID arrives. */
    @Suppress("UseKtx", "ApplySharedPref")
    suspend fun migrateIfNeeded(fromKey: String, toKey: String) = withContext(Dispatchers.IO) {
        if (fromKey == toKey || fromKey.isBlank() || toKey.isBlank()) return@withContext
        val oldRaw = prefs.getString(keyFor(fromKey), null) ?: return@withContext
        val existing = prefs.getString(keyFor(toKey), null)
        if (existing.isNullOrBlank()) {
            prefs.edit().putString(keyFor(toKey), oldRaw).remove(keyFor(fromKey)).commit()
            synchronized(this@WaveHistoryStore) {
                cache.remove(fromKey)?.let { cache[toKey] = it }
            }
        } else {
            prefs.edit().remove(keyFor(fromKey)).commit()
            synchronized(this@WaveHistoryStore) { cache.remove(fromKey) }
        }
    }

    private fun loadActiveEntries(accountKey: String, nowMs: Long): List<Entry> {
        val rawList = cache[accountKey] ?: deserialize(prefs.getString(keyFor(accountKey), null).orEmpty())
        val active = rawList.filter { nowMs - it.atMs <= TTL_MS }.takeLast(MAX_ENTRIES)
        cache[accountKey] = active
        return active
    }

    private fun serialize(entries: List<Entry>): String = entries.joinToString("\n") { entry ->
        val safeReal = entry.realId.orEmpty().replace('\t', ' ').replace('\n', ' ')
        val safeArtist = entry.artist.orEmpty().replace('\t', ' ').replace('\n', ' ')
        "${entry.id}\t$safeReal\t$safeArtist\t${entry.atMs}"
    }

    private fun deserialize(raw: String): List<Entry> {
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size < 4) return@mapNotNull null
            val id = parts[0].takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val atMs = parts[3].toLongOrNull() ?: return@mapNotNull null
            Entry(
                id = id,
                realId = parts[1].takeIf { it.isNotBlank() },
                artist = parts[2].takeIf { it.isNotBlank() },
                atMs = atMs
            )
        }.toList()
    }

    private fun keyFor(accountKey: String): String = KEY_PREFIX + accountKey.ifBlank { "default" }

    companion object {
        private const val PREFS_NAME = "wave_history_prefs"
        private const val KEY_PREFIX = "history_"
        const val TTL_MS = 72L * 60 * 60 * 1000L
        const val MAX_ENTRIES = 500
    }
}
