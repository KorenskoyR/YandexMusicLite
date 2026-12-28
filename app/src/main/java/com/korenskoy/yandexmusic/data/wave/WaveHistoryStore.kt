package com.korenskoy.yandexmusic.data.wave

import android.content.Context
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persistent 3rd-tier listening history for wave deduplication (id + canonical realId + primary artist).
 * Survives app restarts, head-unit ACC sleep and `clearWaveKeepHistory()`.
 * Callers on the main thread read an O(1) in-memory index after [preload]; disk writes are serialized on IO.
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

    private class CachedHistory(
        val entries: List<Entry>,
        val activeIds: Set<String>,
        val nextExpiryAtMs: Long
    )

    private val appContext = context.applicationContext
    private val prefs by lazy { appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private val cache = ConcurrentHashMap<String, CachedHistory>()
    private val writeMutex = Mutex()
    private val stateLock = Any()

    /** Loads and indexes [accountKey]'s history on [Dispatchers.IO] so later lookups avoid disk I/O on Main. */
    suspend fun preload(accountKey: String, nowMs: Long = System.currentTimeMillis()) = withContext(Dispatchers.IO) {
        val raw = prefs.getString(keyFor(accountKey), null).orEmpty()
        synchronized(stateLock) {
            if (!cache.containsKey(accountKey)) {
                cache[accountKey] = buildCached(deserialize(raw), nowMs)
            }
        }
    }

    fun isRecentlyPlayed(accountKey: String, track: TrackDetailsDto, nowMs: Long = System.currentTimeMillis()): Boolean {
        val ids = activeSnapshot(accountKey, nowMs).activeIds
        if (track.idString in ids) return true
        val realId = track.realId?.takeIf { it.isNotBlank() } ?: return false
        return realId in ids
    }

    fun isIdRecentlyPlayed(accountKey: String, id: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        id in activeSnapshot(accountKey, nowMs).activeIds

    /** Relative order is stable across a restart, including alternate releases identified by realId. */
    fun ageLookup(accountKey: String, nowMs: Long = System.currentTimeMillis()): (TrackDetailsDto) -> Int? {
        val entries = activeSnapshot(accountKey, nowMs).entries
        val age = HashMap<String, Int>(entries.size)
        entries.forEachIndexed { index, entry ->
            age[entry.id] = entries.lastIndex - index
            entry.realId?.let { age[it] = entries.lastIndex - index }
        }
        return { track -> listOfNotNull(age[track.idString], track.realId?.let(age::get)).minOrNull() }
    }

    fun recentQueueIds(accountKey: String, limit: Int = 20, nowMs: Long = System.currentTimeMillis()): List<String> =
        activeSnapshot(accountKey, nowMs).entries.takeLast(limit).map { it.id }

    @Suppress("UseKtx", "ApplySharedPref")
    suspend fun record(
        accountKey: String,
        id: String,
        realId: String?,
        artist: String?,
        atMs: Long = System.currentTimeMillis()
    ) = withContext(Dispatchers.IO) {
        if (id.isBlank() || id.startsWith("radio_") || id.startsWith("local_")) return@withContext
        writeMutex.withLock {
            preload(accountKey, atMs)
            val updated = synchronized(stateLock) {
                val active = activeSnapshotLocked(accountKey, atMs).entries
                    .filterNot { it.id == id }
                    .toMutableList()
                active.add(Entry(id, realId?.takeIf { it.isNotBlank() }, artist?.takeIf { it.isNotBlank() }, atMs))
                val next = buildCached(active, atMs)
                cache[accountKey] = next
                serialize(next.entries)
            }
            prefs.edit().putString(keyFor(accountKey), updated).commit()
        }
    }

    @Suppress("UseKtx", "ApplySharedPref")
    suspend fun clear(accountKey: String) = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            synchronized(stateLock) { cache[accountKey] = EMPTY_CACHED }
            prefs.edit().remove(keyFor(accountKey)).commit()
        }
    }

    /** Moves provisional `temp_*` history to resolved [toKey] when the real UID arrives. */
    @Suppress("UseKtx", "ApplySharedPref")
    suspend fun migrateIfNeeded(fromKey: String, toKey: String) = withContext(Dispatchers.IO) {
        if (fromKey == toKey || fromKey.isBlank() || toKey.isBlank()) return@withContext
        writeMutex.withLock {
            val oldRaw = prefs.getString(keyFor(fromKey), null) ?: return@withContext
            val existing = prefs.getString(keyFor(toKey), null)
            if (existing.isNullOrBlank()) {
                prefs.edit().putString(keyFor(toKey), oldRaw).remove(keyFor(fromKey)).commit()
                val migrated = buildCached(deserialize(oldRaw), System.currentTimeMillis())
                synchronized(stateLock) {
                    val moved = cache.remove(fromKey) ?: migrated
                    cache[toKey] = moved
                }
            } else {
                prefs.edit().remove(keyFor(fromKey)).commit()
                synchronized(stateLock) { cache.remove(fromKey) }
            }
        }
    }

    private fun activeSnapshot(accountKey: String, nowMs: Long): CachedHistory {
        val hit = cache[accountKey]
        if (hit != null && nowMs < hit.nextExpiryAtMs) return hit
        return synchronized(stateLock) { activeSnapshotLocked(accountKey, nowMs) }
    }

    private fun activeSnapshotLocked(accountKey: String, nowMs: Long): CachedHistory {
        val existing = cache[accountKey]
        if (existing != null) {
            if (nowMs < existing.nextExpiryAtMs) return existing
            val pruned = buildCached(existing.entries, nowMs)
            cache[accountKey] = pruned
            return pruned
        }
        val raw = deserialize(prefs.getString(keyFor(accountKey), null).orEmpty())
        val built = buildCached(raw, nowMs)
        cache[accountKey] = built
        return built
    }

    private fun buildCached(raw: List<Entry>, nowMs: Long): CachedHistory {
        val active = raw.filter { nowMs - it.atMs <= TTL_MS }.takeLast(MAX_ENTRIES)
        if (active.isEmpty()) return EMPTY_CACHED
        val ids = HashSet<String>(active.size * 2)
        var earliestExpiry = Long.MAX_VALUE
        for (entry in active) {
            ids.add(entry.id)
            entry.realId?.let(ids::add)
            val expiresAt = entry.atMs + TTL_MS + 1L
            if (expiresAt > 0L && expiresAt < earliestExpiry) earliestExpiry = expiresAt
        }
        return CachedHistory(active, ids, earliestExpiry)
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
        private val EMPTY_CACHED = CachedHistory(emptyList(), emptySet(), Long.MAX_VALUE)
    }
}
