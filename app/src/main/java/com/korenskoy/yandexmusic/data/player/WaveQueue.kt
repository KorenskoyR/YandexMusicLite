package com.korenskoy.yandexmusic.data.player

import android.util.Log
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.dto.RotorSessionNewRequest
import com.korenskoy.yandexmusic.data.dto.RotorSessionTracksRequest
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager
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
    private val ids = ArrayDeque<String>(limit)
    private val realIds = HashSet<String>()

    operator fun contains(id: String): Boolean = id in ids || id in realIds

    fun containsTrack(track: TrackDetailsDto): Boolean {
        if (track.idString in ids) return true
        val canonical = track.realId?.takeIf { it.isNotBlank() } ?: return false
        return canonical in ids || canonical in realIds
    }

    /**
     * Records [id] as the one heard last (heard before, it moves to the end: it is fresh again); returns the new
     * list to save, or null when nothing changed (radio, the last one already).
     */
    fun record(id: String, realId: String? = null): List<String>? {
        if (id.isEmpty() || id.startsWith("radio_") || ids.lastOrNull() == id) return null
        ids.remove(id)
        ids.addLast(id)
        if (!realId.isNullOrBlank()) realIds.add(realId)
        if (ids.size > limit) ids.removeFirst()
        return ids.toList()
    }

    /** How long ago [id] was heard, in tracks (0 — the last one); null — not lately. */
    fun age(id: String): Int? = ids.lastIndexOf(id).takeIf { it >= 0 }?.let { ids.size - 1 - it }

    fun ageTrack(track: TrackDetailsDto): Int? {
        age(track.idString)?.let { return it }
        val canonical = track.realId?.takeIf { it.isNotBlank() } ?: return null
        return age(canonical)
    }

    fun snapshot(): List<String> = ids.toList()

    fun restore(saved: List<String>) {
        ids.clear()
        ids.addAll(saved.takeLast(limit))
    }

    fun clear() {
        ids.clear()
        realIds.clear()
    }
}

/**
 * "Моя волна": its own list of tracks (saved per account), the preview the wave page shows before the
 * wave is started, and fetching more of it. A fetch already running is joined, never repeated: every
 * caller can wait for new tracks. New tracks go to [onFresh] as well, so the play queue can take them
 * while the wave plays.
 */
internal class WaveQueue(
    private val api: YandexMusicApi,
    private val cacheManager: PlaylistCacheManager,
    private val preloadManager: TrackPreloadManager,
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
    private val onFresh: (List<TrackDetailsDto>) -> Unit
) {
    private val _tracks = MutableStateFlow<List<TrackDetailsDto>>(emptyList())
    val tracks: StateFlow<List<TrackDetailsDto>> = _tracks.asStateFlow()

    private val _isFetching = MutableStateFlow(false)
    val isFetching: StateFlow<Boolean> = _isFetching.asStateFlow()

    /** What the wave will play when it is started: its saved list without what was just heard. */
    val preview: StateFlow<List<TrackDetailsDto>> = _tracks
        .map { list -> list.filterNot(::isHeardRecently).ifEmpty { list }.take(PREVIEW_SIZE) }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val pending = mutableListOf<(Boolean) -> Unit>()

    // Each switch creates a fresh station, even if the name is unchanged.
    private class Station(val name: String) {
        @Volatile
        var sessionId: String? = null
        var started = false
        var playbackGeneration = 0
    }

    private var currentStation = Station(MY_WAVE)

    /** The station the wave comes from: My Wave, or a wave by one track. */
    val station: String get() = currentStation.name

    /** Active Rotor Session ID for `rotor/session/new` -> `/tracks` -> `/feedback`. */
    val activeSessionId: String? get() = currentStation.sessionId

    fun resetSession() {
        currentStation.sessionId = null
    }

    /** Starts over on [newStation] with [start] as the list (My Wave's saved list, or nothing). */
    fun switchTo(newStation: String, start: List<TrackDetailsDto> = emptyList()) {
        val waiting = pending.toList()
        pending.clear()
        currentStation = Station(newStation)
        _isFetching.value = false
        _tracks.value = start
        // Release callers suspending on the old fetch.
        waiting.forEach { it(false) }
    }

    /** The station's answer each track came in: its feedback names it. The latest few hundred are kept. */
    private val batches = object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > BATCHES_KEPT
    }

    fun batchOf(trackId: String): String? = batches[trackId]

    /** True once for each start of the station: the first track the wave plays tells the service it started. */
    fun takeStart(): Boolean {
        if (currentStation.started) return false
        currentStation.started = true
        return true
    }

    /** The music went elsewhere: coming back to the wave starts the station again. */
    fun leave() {
        currentStation.started = false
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
        currentStation.playbackGeneration++
    }

    /** Runs [onFetched] while the request still belongs to the current playback station. */
    fun fetchMore(onFetched: (() -> Unit)? = null) {
        val requestedStation = currentStation
        val requestedGeneration = requestedStation.playbackGeneration
        val callback = onFetched?.let { action ->
            { _: Boolean ->
                if (requestedStation === currentStation && requestedGeneration == requestedStation.playbackGeneration) action()
            }
        }
        fetchBatch(callback)
    }

    private fun fetchBatch(onFetched: ((Boolean) -> Unit)?) {
        if (isOffline()) {
            onFetched?.invoke(false)
            return
        }
        onFetched?.let { pending += it }
        if (_isFetching.value) return // the running fetch will call it back
        val fetchingFor = currentStation
        _isFetching.value = true
        scope.launch {
            var hasNew = false
            try {
                val queued = _tracks.value.map { it.idString }.toSet()
                val tuning = tuningProvider()
                val accountKey = accountKeyProvider()
                val nowMs = System.currentTimeMillis()
                val heardAgeLookup: (String) -> Int? = { trackId ->
                    recent.age(trackId) ?: if (historyStore?.isIdRecentlyPlayed(accountKey, trackId, nowMs) == true) 0 else null
                }
                val gathered = gather(_tracks.value.lastOrNull()?.idString, queued, heardAgeLookup) { queue ->
                    if (fetchingFor === currentStation) ask(fetchingFor, queue, tuning, accountKey) else null
                }
                // The station changed meanwhile: these tracks belong to the old one
                if (fetchingFor !== currentStation) return@launch
                batches.putAll(gathered.batches)
                onGathered(gathered.offered, gathered.heard)
                // Tracks that came in meanwhile (a restore) and canonical realId duplicates are filtered out
                val nowTracks = _tracks.value
                val nowIds = nowTracks.map { it.idString }.toSet()
                val nowRealIds = nowTracks.mapNotNull { it.realId?.takeIf { r -> r.isNotBlank() } }.toSet()
                val rawFresh = gathered.tracks.filter { track ->
                    track.idString !in nowIds &&
                        (track.realId.isNullOrBlank() || track.realId !in nowRealIds) &&
                        !(tuning.isChildMode && track.isExplicit)
                }
                val lastArtist = nowTracks.lastOrNull()?.let(::primaryArtist)
                val fresh = spreadArtists(rawFresh, lastArtist)
                if (fresh.isNotEmpty()) {
                    _tracks.value = nowTracks + fresh
                    hasNew = true
                    onFresh(fresh)
                    // Only My Wave is kept between launches; a wave by a track is not
                    if (station == MY_WAVE) cacheManager.saveWaveQueue(userFolder(), _tracks.value)
                    preloadManager.preloadTracks(fresh.take(5).map { it.idString })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error fetching more of the wave", e)
            } finally {
                // An old station's fetch neither ends a newer one nor answers its callers
                if (fetchingFor === currentStation) {
                    _isFetching.value = false
                    val callbacks = pending.toList()
                    pending.clear()
                    callbacks.forEach { it(hasNew) }
                }
            }
        }
    }

    /** True when new tracks were added; false also releases callers when the station changes. */
    suspend fun fetchMoreAwait(): Boolean = suspendCancellableCoroutine { cont ->
        fetchBatch { added -> if (cont.isActive) cont.resumeWith(Result.success(added)) }
    }

    /**
     * Fetches tracks via Yandex Rotor Sessions API (`rotor/session/new` & `rotor/session/{id}/tracks`) with
     * automatic transparent re-creation on `unknownSession`/`terminated`, falling back safely to legacy GET
     * `rotor/station/{station}/tracks` when needed.
     */
    private suspend fun ask(
        from: Station,
        queue: String?,
        tuning: WaveTuning,
        accountKey: String
    ): Answer? {
        val trackFilter: (TrackDetailsDto) -> Boolean = { track ->
            keep(track) && !(tuning.isChildMode && track.isExplicit)
        }
        val sessionAnswer = try {
            withContext(Dispatchers.IO) {
                val contextQueue = buildSessionQueue(queue, accountKey)
                val existingId = from.sessionId
                val response = if (existingId == null || queue == null) {
                    api.createRotorSession(
                        RotorSessionNewRequest(
                            seeds = tuning.toRotorSeeds(from.name),
                            queue = contextQueue,
                            child = tuning.isChildMode,
                            allowExplicit = tuning.allowExplicit
                        )
                    ).result
                } else {
                    val tracksResp = api.getRotorSessionTracks(existingId, RotorSessionTracksRequest(contextQueue)).result
                    if (tracksResp == null || tracksResp.unknownSession || tracksResp.terminated) {
                        from.sessionId = null
                        api.createRotorSession(
                            RotorSessionNewRequest(
                                seeds = tuning.toRotorSeeds(from.name),
                                queue = contextQueue,
                                child = tuning.isChildMode,
                                allowExplicit = tuning.allowExplicit
                            )
                        ).result
                    } else {
                        tracksResp
                    }
                }
                if (response != null) {
                    response.radioSessionId?.takeIf { it.isNotBlank() }?.let { from.sessionId = it }
                    val tracks = response.sequence.mapNotNull { it.track }.filter(trackFilter)
                    Answer(tracks, response.batchId)
                } else {
                    null
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Rotor session request failed, falling back to legacy station endpoint", e)
            null
        }
        if (sessionAnswer != null) return sessionAnswer

        return try {
            withContext(Dispatchers.IO) { api.getStationTracks(from.name, queue = queue) }.result?.let { answer ->
                Answer(answer.sequence.mapNotNull { it.track }.filter(trackFilter), answer.batchId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Wave request failed", e)
            null
        }
    }

    private fun buildSessionQueue(lastQueued: String?, accountKey: String): List<String> {
        val currentIds = _tracks.value.takeLast(10).map { it.idString }
        val historyIds = historyStore?.recentQueueIds(accountKey, 10).orEmpty()
        return (listOfNotNull(lastQueued) + currentIds + historyIds).distinct().takeLast(20)
    }

    /** One answer of the station: its tracks (the unwanted ones left out) and the batch they came in. */
    internal data class Answer(val tracks: List<TrackDetailsDto>, val batchId: String?)

    /** What a fetch brought: the tracks to add, the batch each offered track came in, the offered and heard counts. */
    internal data class Gathered(val tracks: List<TrackDetailsDto>, val batches: Map<String, String>, val offered: Int, val heard: Int)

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
        ): Gathered {
            val offered = LinkedHashMap<String, TrackDetailsDto>()
            val batches = HashMap<String, String>()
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
                }
                fresh = answer?.tracks.orEmpty().filter { it.idString !in queued && heardAge(it.idString) == null }.distinctBy { it.idString }
                // Once more from the end of this answer, then from the station's start
                next = if (step == 0) answer?.tracks?.lastOrNull()?.idString else null
                step++
            }
            val tracks = fresh.ifEmpty {
                offered.values.filter { it.idString !in queued }
                    .sortedByDescending { heardAge(it.idString) ?: Int.MAX_VALUE }
                    .take(FALLBACK_TAKE)
            }
            return Gathered(tracks, batches, offered.size, offered.keys.count { heardAge(it) != null })
        }
    }
}
