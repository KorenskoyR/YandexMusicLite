package com.korenskoy.yandexmusic.data.player

import android.util.Log
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.dto.RotorSessionNewRequest
import com.korenskoy.yandexmusic.data.dto.RotorSessionTracksRequest
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.data.wave.WaveHistoryStore
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** The tracks heard lately (most recent last), so the wave and the hits do not repeat them. */
internal class RecentlyPlayed(private val limit: Int) {
    private val entries = ArrayDeque<Pair<String, String?>>(limit.coerceAtLeast(0))
    private val idSet = HashSet<String>()
    private val realIdCounts = HashMap<String, Int>()
    private val lock = Any()

    operator fun contains(id: String): Boolean = synchronized(lock) { id in idSet || realIdCounts.containsKey(id) }

    fun containsTrack(track: TrackDetailsDto): Boolean = synchronized(lock) {
        if (track.idString in idSet || realIdCounts.containsKey(track.idString)) return@synchronized true
        val canonical = track.realId?.takeIf { it.isNotBlank() } ?: return@synchronized false
        canonical in idSet || realIdCounts.containsKey(canonical)
    }

    /**
     * Records [id] as the one heard last (heard before, it moves to the end: it is fresh again); returns the new
     * list to save, or null when nothing changed (radio, the last one already).
     */
    fun record(id: String, realId: String? = null): List<String>? = synchronized(lock) {
        if (id.isEmpty() || id.startsWith("radio_") || entries.lastOrNull()?.first == id) return@synchronized null
        val canonical = realId?.takeIf { it.isNotBlank() }
        val existingIdx = entries.indexOfFirst { it.first == id }
        val preservedReal = if (existingIdx >= 0) {
            val old = entries.removeAt(existingIdx)
            decrementReal(old.second)
            canonical ?: old.second
        } else {
            canonical
        }
        entries.addLast(id to preservedReal)
        idSet.add(id)
        if (preservedReal != null) realIdCounts[preservedReal] = (realIdCounts[preservedReal] ?: 0) + 1
        while (entries.size > limit && entries.isNotEmpty()) {
            val evicted = entries.removeFirst()
            idSet.remove(evicted.first)
            decrementReal(evicted.second)
        }
        entries.map { it.first }
    }

    private fun decrementReal(realId: String?) {
        if (realId == null) return
        val next = (realIdCounts[realId] ?: 0) - 1
        if (next <= 0) realIdCounts.remove(realId) else realIdCounts[realId] = next
    }

    /** How long ago [id] was heard, in tracks (0 — the last one); null — not lately. */
    fun age(id: String): Int? = synchronized(lock) {
        for (i in entries.lastIndex downTo 0) {
            val entry = entries[i]
            if (entry.first == id || entry.second == id) return@synchronized entries.size - 1 - i
        }
        null
    }

    fun ageTrack(track: TrackDetailsDto): Int? = synchronized(lock) {
        val canonical = track.realId?.takeIf { it.isNotBlank() }
        for (i in entries.lastIndex downTo 0) {
            val entry = entries[i]
            val matchesId = entry.first == track.idString || entry.second == track.idString
            val matchesReal = canonical != null && (entry.first == canonical || entry.second == canonical)
            if (matchesId || matchesReal) return@synchronized entries.size - 1 - i
        }
        null
    }

    fun snapshot(): List<String> = synchronized(lock) { entries.map { it.first } }

    fun restore(saved: List<String>) = synchronized(lock) {
        entries.clear()
        idSet.clear()
        realIdCounts.clear()
        for (id in saved.takeLast(limit.coerceAtLeast(0))) {
            if (id.isNotEmpty() && idSet.add(id)) entries.addLast(id to null)
        }
    }

    fun clear() = synchronized(lock) {
        entries.clear()
        idSet.clear()
        realIdCounts.clear()
    }
}

/**
 * "Моя волна": its own list of tracks (saved per account), the preview the wave page shows before the
 * wave is started, and fetching more of it. A fetch already running is joined, never repeated: every
 * caller gets told whether new tracks arrived. New tracks go to [onFresh] as well, so the play queue can
 * take them while the wave plays.
 */
internal class WaveQueue(
    private val api: YandexMusicApi,
    private val cacheManager: PlaylistCacheManager,
    private val scope: CoroutineScope,
    private val recent: RecentlyPlayed,
    private val isOffline: () -> Boolean,
    private val userFolder: () -> String,
    /** Tracks the user does not want in the wave (explicit, when asked) never join it. */
    private val keep: (TrackDetailsDto) -> Boolean = { true },
    /** After a fetch: how many tracks the station offered and how many of them were heard lately (the journal). */
    private val onGathered: (offered: Int, heard: Int) -> Unit = { _, _ -> },
    private val tuningProvider: () -> WaveTuning = { WaveTuning() },
    private val historyStore: WaveHistoryStore? = null,
    private val accountKeyProvider: () -> String = userFolder,
    private val preferredGenresProvider: () -> Set<String> = { emptySet() },
    private val onFresh: (List<TrackDetailsDto>) -> Unit
) {
    private val stateLock = Any()
    private val _tracks = MutableStateFlow<List<TrackDetailsDto>>(emptyList())
    val tracks: StateFlow<List<TrackDetailsDto>> = _tracks.asStateFlow()

    private val _isFetching = MutableStateFlow(false)
    val isFetching: StateFlow<Boolean> = _isFetching.asStateFlow()

    /** What the wave will play when it is started: its saved list without what was just heard. */
    val preview: StateFlow<List<TrackDetailsDto>> = _tracks
        .map { list -> list.filterNot(::isHeardRecently).ifEmpty { list }.take(PREVIEW_SIZE) }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val pending = mutableListOf<(Boolean) -> Unit>()

    /** The station the wave comes from: My Wave, or a wave by one track. */
    @Volatile
    var station: String = MY_WAVE
        private set

    /** Bumped on every switch: a batch fetched for the station before is thrown away. */
    @Volatile
    private var generation = 0
    private var playbackGeneration = 0

    /** Active Rotor Session ID for `rotor/session/new` -> `/tracks` -> `/feedback`. */
    @Volatile
    var activeSessionId: String? = null
        private set

    fun resetSession() {
        synchronized(stateLock) { activeSessionId = null }
    }

    /** Starts over on [newStation] with [start] as the list (My Wave's saved list, or nothing). */
    fun switchTo(newStation: String, start: List<TrackDetailsDto> = emptyList()) {
        val waiting = synchronized(stateLock) {
            generation++
            station = newStation
            activeSessionId = null
            startedGeneration = -1
            _isFetching.value = false
            fetchingGeneration = -1
            _tracks.value = start.takeLast(MAX_TRACKS)
            val copy = pending.toList()
            pending.clear()
            copy
        }
        // Whoever waited for the old station's batch gets "nothing new" now rather than never
        waiting.forEach { it(false) }
    }

    /** The generation a running fetch belongs to; a fetch for an older one does not hold back a new one. */
    private var fetchingGeneration = -1

    /** The station's answer each track came in: its feedback names it. The latest few hundred are kept. */
    private val batches = object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > BATCHES_KEPT
    }

    private val batchSessions = object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > BATCHES_KEPT
    }

    fun batchOf(trackId: String): String? = synchronized(stateLock) { batches[trackId] }

    fun sessionIdOf(trackId: String): String? = synchronized(stateLock) { batchSessions[trackId] }

    /** The generation the service was told the station started for. */
    private var startedGeneration = -1

    /** True once for each start of the station: the first track the wave plays tells the service it started. */
    fun takeStart(): Boolean = synchronized(stateLock) {
        if (startedGeneration == generation) return@synchronized false
        startedGeneration = generation
        true
    }

    /** The music went elsewhere: coming back to the wave starts the station again. */
    fun leave() = synchronized(stateLock) {
        startedGeneration = -1
    }

    /**
     * The first track not heard lately; null when every track of the wave was heard. The wave never starts over
     * from its first track: that played the same few tracks in a circle when no more came (a network that lets the
     * service's address through but not its streams).
     */
    private fun isHeardRecently(track: TrackDetailsDto): Boolean =
        recent.containsTrack(track) || (historyStore?.isRecentlyPlayed(accountKeyProvider(), track) == true)

    fun firstUnplayed(): TrackDetailsDto? = _tracks.value.firstOrNull { !isHeardRecently(it) }

    fun remove(trackId: String) {
        _tracks.value = _tracks.value.filterNot { it.idString == trackId }
    }

    fun clear() {
        _tracks.value = emptyList()
    }

    /** The saved wave of an account, without what was just heard, unless the wave is already loaded. */
    fun restore(saved: List<TrackDetailsDto>) {
        if (saved.isNotEmpty() && _tracks.value.isEmpty()) {
            val sanitized = filterCachedTracks(saved, tuningProvider())
            _tracks.value = sanitized.filterNot(::isHeardRecently).ifEmpty { sanitized }
        }
    }

    /** Drop playback actions waiting for this station while the replacement station is loading. */
    fun invalidatePlaybackCallbacks() {
        synchronized(stateLock) { playbackGeneration++ }
    }

    fun fetchMoreForPlayback(onFetched: () -> Unit) {
        val (requestedStation, requestedPlayback) = synchronized(stateLock) { generation to playbackGeneration }
        fetchMore {
            val stillCurrent = synchronized(stateLock) {
                generation == requestedStation && playbackGeneration == requestedPlayback
            }
            if (stillCurrent) onFetched()
        }
    }

    /** Fetches more of the wave; [onFetched] learns whether new tracks were added. */
    fun fetchMore(onFetched: ((Boolean) -> Unit)? = null) {
        if (isOffline()) {
            onFetched?.invoke(false)
            return
        }
        val fetchingFor = synchronized(stateLock) {
            onFetched?.let { pending += it }
            if (_isFetching.value && fetchingGeneration == generation) return // the running fetch will call it back
            _isFetching.value = true
            generation.also { fetchingGeneration = it }
        }
        scope.launch {
            var hasNew = false
            try {
                val from = station
                val snapshot = _tracks.value
                val queued = snapshot.map { it.idString }.toSet()
                val tuning = tuningProvider()
                val preferredGenres = preferredGenresProvider()
                val accountKey = accountKeyProvider()
                val nowMs = System.currentTimeMillis()
                val heardAgeLookup: (TrackDetailsDto) -> Int? = { track ->
                    recent.ageTrack(track) ?: if (historyStore?.isRecentlyPlayed(accountKey, track, nowMs) == true) 0 else null
                }
                val gathered = gatherTracks(snapshot.lastOrNull()?.idString, queued, heardAgeLookup) { queue ->
                    ask(from, queue, tuning, preferredGenres, accountKey, fetchingFor)
                }
                val fresh = commitGathered(fetchingFor, tuning, gathered) ?: return@launch
                if (fresh.isNotEmpty()) {
                    hasNew = true
                    onGathered(gathered.offered, gathered.heard)
                    onFresh(fresh)
                    // Only My Wave is kept between launches; a wave by a track is not
                    if (station == MY_WAVE && fetchingFor == generation) {
                        cacheManager.saveWaveQueue(userFolder(), _tracks.value)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error fetching more of the wave", e)
            } finally {
                val callbacks = synchronized(stateLock) {
                    if (fetchingFor != generation) return@synchronized emptyList()
                    _isFetching.value = false
                    val copy = pending.toList()
                    pending.clear()
                    copy
                }
                callbacks.forEach { it(hasNew) }
            }
        }
    }

    private fun commitGathered(fetchingFor: Int, tuning: WaveTuning, gathered: Gathered): List<TrackDetailsDto>? = synchronized(stateLock) {
        if (fetchingFor != generation) return@synchronized null
        batches.putAll(gathered.batches)
        batchSessions.putAll(gathered.sessions)
        val nowTracks = _tracks.value
        val nowIds = nowTracks.mapTo(HashSet()) { it.idString }
        val nowRealIds = nowTracks.mapNotNullTo(HashSet()) { it.realId?.takeIf(String::isNotBlank) }
        val rawFresh = gathered.tracks.filter { track ->
            val real = track.realId?.takeIf(String::isNotBlank)
            val dup = track.idString in nowIds || (real != null && real in nowRealIds)
            !dup && !(tuning.isChildMode && track.isExplicit)
        }
        val fresh = spreadArtists(rawFresh, nowTracks.lastOrNull()?.let(::primaryArtist))
        if (fresh.isNotEmpty()) _tracks.value = trimTracks(nowTracks + fresh)
        fresh
    }

    private fun trimTracks(combined: List<TrackDetailsDto>): List<TrackDetailsDto> {
        if (combined.size <= MAX_TRACKS) return combined
        val overflow = combined.size - MAX_TRACKS
        var dropped = 0
        val pruned = ArrayList<TrackDetailsDto>(combined.size)
        for (track in combined) {
            if (dropped < overflow && isHeardRecently(track)) {
                dropped++
            } else {
                pruned.add(track)
            }
        }
        return if (pruned.size > MAX_TRACKS) pruned.takeLast(MAX_TRACKS) else pruned
    }

    /** [fetchMore] as a suspend call: true when new tracks were added. */
    suspend fun fetchMoreAwait(): Boolean = suspendCancellableCoroutine { cont ->
        val cb: (Boolean) -> Unit = { added -> if (cont.isActive) cont.resumeWith(Result.success(added)) }
        cont.invokeOnCancellation { synchronized(stateLock) { pending.remove(cb) } }
        fetchMore(cb)
    }

    /**
     * Fetches tracks via Yandex Rotor Sessions API (`rotor/session/new` & `rotor/session/{id}/tracks`) with
     * automatic transparent re-creation on `unknownSession`/`terminated`, safe fallback from `preferredGenres`
     * to base `user:onyourwave` seeds, and fallback to legacy GET `rotor/station/{station}/tracks` when empty.
     */
    private suspend fun ask(
        from: String,
        queue: String?,
        tuning: WaveTuning,
        preferredGenres: Set<String>,
        accountKey: String,
        fetchingFor: Int
    ): Answer? {
        val trackFilter: (TrackDetailsDto) -> Boolean = { track ->
            keep(track) && !(tuning.isChildMode && track.isExplicit)
        }
        val sessionAnswer = askRotorSession(from, queue, tuning, preferredGenres, accountKey, fetchingFor, trackFilter)
        if (sessionAnswer != null && sessionAnswer.tracks.isNotEmpty()) return sessionAnswer

        return try {
            withContext(Dispatchers.IO) { api.getStationTracks(from, queue = queue) }.result?.let { answer ->
                Answer(answer.sequence.mapNotNull { it.track }.filter(trackFilter), answer.batchId, sessionId = null)
            } ?: sessionAnswer
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Wave request failed", e)
            sessionAnswer
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun askRotorSession(
        from: String,
        queue: String?,
        tuning: WaveTuning,
        preferredGenres: Set<String>,
        accountKey: String,
        fetchingFor: Int,
        trackFilter: (TrackDetailsDto) -> Boolean
    ): Answer? = try {
        withContext(Dispatchers.IO) {
            val contextQueue = buildSessionQueue(queue, accountKey)
            val existingId = synchronized(stateLock) {
                if (fetchingFor != generation) return@withContext null
                activeSessionId
            }
            val response = if (existingId == null) {
                createSessionWithFallback(from, tuning, preferredGenres, contextQueue)
            } else {
                val tracksResp = api.getRotorSessionTracks(existingId, RotorSessionTracksRequest(contextQueue)).result
                if (tracksResp == null || tracksResp.unknownSession || tracksResp.terminated) {
                    synchronized(stateLock) { if (fetchingFor == generation) activeSessionId = null }
                    createSessionWithFallback(from, tuning, preferredGenres, contextQueue)
                } else {
                    tracksResp
                }
            } ?: return@withContext null
            val sid = response.radioSessionId?.takeIf { it.isNotBlank() }
                ?: synchronized(stateLock) { activeSessionId }
            if (!sid.isNullOrBlank()) {
                synchronized(stateLock) { if (fetchingFor == generation) activeSessionId = sid }
            }
            val tracks = response.sequence.mapNotNull { it.track }.filter(trackFilter)
            Answer(tracks, response.batchId, sid)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Rotor session request failed, falling back to legacy station endpoint", e)
        null
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun createSessionWithFallback(
        from: String,
        tuning: WaveTuning,
        preferredGenres: Set<String>,
        contextQueue: List<String>
    ): com.korenskoy.yandexmusic.data.dto.RotorSessionResponseDto? {
        val baseSeeds = tuning.toRotorSeeds(from)
        val seedsWithGenres = tuning.toRotorSeeds(from, preferredGenres)
        if (seedsWithGenres != baseSeeds) {
            val genreResp = try {
                api.createRotorSession(RotorSessionNewRequest(seedsWithGenres, contextQueue, tuning.isChildMode, tuning.allowExplicit)).result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Rotor session with preferred genres failed, retrying base seeds", e)
                null
            }
            if (genreResp != null && genreResp.sequence.isNotEmpty()) return genreResp
        }
        return api.createRotorSession(RotorSessionNewRequest(baseSeeds, contextQueue, tuning.isChildMode, tuning.allowExplicit)).result
    }

    private fun buildSessionQueue(lastQueued: String?, accountKey: String): List<String> {
        val currentIds = _tracks.value.takeLast(10).map { it.idString }
        val historyIds = historyStore?.recentQueueIds(accountKey, 10).orEmpty()
        return buildSessionQueueIds(historyIds, currentIds, lastQueued)
    }

    /** One answer of the station: its tracks (the unwanted ones left out), batch, and session ID. */
    internal data class Answer(val tracks: List<TrackDetailsDto>, val batchId: String?, val sessionId: String? = null)

    /** What a fetch brought: the tracks to add, batch/session maps per track, and offered/heard counts. */
    internal data class Gathered(
        val tracks: List<TrackDetailsDto>,
        val batches: Map<String, String>,
        val offered: Int,
        val heard: Int,
        val sessions: Map<String, String> = emptyMap()
    )

    companion object {
        /** The first of [tracks] not [heard] lately; null when all were: never the first one again. Pure. */
        internal fun firstUnheard(tracks: List<TrackDetailsDto>, heard: (String) -> Boolean): TrackDetailsDto? =
            tracks.firstOrNull { !heard(it.idString) }

        private const val TAG = "WaveQueue"
        const val MY_WAVE = "user:onyourwave"

        fun trackStation(trackId: String) = "track:$trackId"

        fun filterCachedTracks(tracks: List<TrackDetailsDto>, tuning: WaveTuning): List<TrackDetailsDto> =
            if (tuning.isChildMode) tracks.filterNot { it.isExplicit } else tracks

        /** The "from" the service expects with feedback for [station]. */
        fun feedbackFrom(station: String) = "radio-" + station.replace(':', '-')
        const val PREVIEW_SIZE = 10

        /** At most this many requests make one fetch. */
        const val MAX_ASKS = 3

        /** Only tracks heard lately on offer: this many of them, the ones heard longest ago, so the wave goes on. */
        const val FALLBACK_TAKE = 8

        private const val BATCHES_KEPT = 500
        private const val MAX_TRACKS = 100

        /** Orders session context queue chronologically (history -> current -> lastQueued), preserving uniqueness. */
        internal fun buildSessionQueueIds(historyIds: List<String>, currentIds: List<String>, lastQueued: String?): List<String> =
            (historyIds + currentIds + listOfNotNull(lastQueued)).distinct().takeLast(20)

        fun primaryArtist(track: TrackDetailsDto): String? =
            track.artists.firstOrNull()?.name?.trim()?.lowercase()?.takeIf { it.isNotBlank() }

        /** Reorders [tracks] greedily so consecutive tracks do not share the same primary artist when avoidable. */
        fun spreadArtists(tracks: List<TrackDetailsDto>, lastArtist: String?): List<TrackDetailsDto> {
            if (tracks.size <= 1) return tracks
            val remaining = tracks.toMutableList()
            val result = ArrayList<TrackDetailsDto>(tracks.size)
            var prevArtist = lastArtist?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
            while (remaining.isNotEmpty()) {
                val pickIdx = if (prevArtist == null) 0 else remaining.indexOfFirst { primaryArtist(it) != prevArtist }
                val chosen = remaining.removeAt(if (pickIdx >= 0) pickIdx else 0)
                result.add(chosen)
                prevArtist = primaryArtist(chosen)
            }
            return result
        }

        /**
         * One fetch, apart from the network ([ask] is one request; a null queue asks from the station's start).
         * It goes on from [lastQueued]; when all it offers is queued or was heard lately, it goes on once more from
         * the end of that answer, then asks from the start. Only when every answer is made of such tracks do the ones
         * heard longest ago come, a few. ([heardAge]: how long ago a track was heard, in tracks; null — not lately.)
         * Pure; unit-tested.
         */
        suspend fun gather(
            lastQueued: String?,
            queued: Set<String>,
            heardAge: (String) -> Int?,
            ask: suspend (queue: String?) -> Answer?
        ): Gathered = gatherTracks(lastQueued, queued, { track -> heardAge(track.idString) }, ask)

        /** Same as [gather], matching heard history and deduplication by canonical [TrackDetailsDto.realId] too. */
        suspend fun gatherTracks(
            lastQueued: String?,
            queued: Set<String>,
            heardAge: (TrackDetailsDto) -> Int?,
            ask: suspend (queue: String?) -> Answer?
        ): Gathered {
            val offered = LinkedHashMap<String, TrackDetailsDto>()
            val batches = HashMap<String, String>()
            val sessions = HashMap<String, String>()
            var next = lastQueued
            var askedFromStart = false
            var fresh = emptyList<TrackDetailsDto>()
            var step = 0
            // Asking from the start twice would bring the same answer
            fun canAsk() = step < MAX_ASKS && (next != null || !askedFromStart)
            while (fresh.isEmpty() && canAsk()) {
                val queue = next
                if (queue == null) askedFromStart = true
                val answer = ask(queue)
                answer?.tracks?.forEach { track ->
                    offered.putIfAbsent(track.idString, track)
                    answer.batchId?.let { batches.putIfAbsent(track.idString, it) }
                    answer.sessionId?.let { sessions.putIfAbsent(track.idString, it) }
                }
                fresh = selectFreshTracks(answer?.tracks.orEmpty(), queued, heardAge)
                // Once more from the end of this answer, then from the station's start
                next = if (step == 0) answer?.tracks?.lastOrNull()?.idString else null
                step++
            }
            val tracks = fresh.ifEmpty {
                selectFallbackTracks(offered.values, queued, heardAge)
            }
            return Gathered(tracks, batches, offered.size, offered.values.count { heardAge(it) != null }, sessions)
        }

        private fun selectFreshTracks(
            candidates: List<TrackDetailsDto>,
            queued: Set<String>,
            heardAge: (TrackDetailsDto) -> Int?
        ): List<TrackDetailsDto> {
            val seenIds = HashSet<String>()
            val seenReal = HashSet<String>()
            return candidates.filter { track ->
                val real = track.realId?.takeIf(String::isNotBlank)
                val unseen = seenIds.add(track.idString) && (real == null || seenReal.add(real))
                val notQueued = track.idString !in queued && (real == null || real !in queued)
                unseen && notQueued && heardAge(track) == null
            }
        }

        private fun selectFallbackTracks(
            offered: Collection<TrackDetailsDto>,
            queued: Set<String>,
            heardAge: (TrackDetailsDto) -> Int?
        ): List<TrackDetailsDto> {
            val seenReal = HashSet<String>()
            return offered
                .filter { track ->
                    val real = track.realId?.takeIf(String::isNotBlank)
                    val notQueued = track.idString !in queued && (real == null || real !in queued)
                    notQueued && (real == null || seenReal.add(real))
                }
                .sortedByDescending { heardAge(it) ?: Int.MAX_VALUE }
                .take(FALLBACK_TAKE)
        }
    }
}
