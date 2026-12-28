package com.korenskoy.yandexmusic.data.player

import android.util.Log
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.dto.RotorSessionNewRequest
import com.korenskoy.yandexmusic.data.dto.RotorSessionTracksRequest
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.data.wave.WaveHistoryStore
import com.korenskoy.yandexmusic.data.wave.WaveTuningStore
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import com.korenskoy.yandexmusic.domain.model.WaveStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val shelfStore: WaveTuningStore? = null,
    private val accountKeyProvider: () -> String = userFolder,
    private val preferredGenresProvider: () -> Set<String> = { emptySet() },
    private val favorites: FavoriteArtistSongs? = null,
    private val favoriteEligible: (String) -> Boolean = { true },
    private val explicitAllowed: () -> Boolean = { true },
    private val activeQueue: () -> List<TrackDetailsDto> = { emptyList() },
    private val onFresh: (List<TrackDetailsDto>) -> Unit
) {
    private val stateLock = Any()
    private val saving = Mutex()
    private val artistOwners = mutableMapOf<String, String>()

    fun artistOf(trackId: String): String? = artistOwners[trackId]
    fun invalidateDislikes() { favorites?.invalidateDislikes() }
    fun artistSnapshot(): Map<String, String> = artistOwners.toMap()
    fun restoreOwners(owners: Map<String, String>) { artistOwners.putAll(owners) }
    fun resetForAccount() {
        switchTo(MY_WAVE)
        batches.clear()
        batchSessions.clear()
        artistOwners.clear()
        favorites?.reset()
    }

    private class Session(var id: String?)

    /** A pending page owns its session. Fetching/validating it cannot invalidate the audible queue. */
    data class Candidate(
        val generation: Int,
        val account: String,
        val tuning: WaveTuning,
        val gathered: Gathered,
        val session: String?,
        val artists: Map<String, String> = emptyMap(),
        val problem: FavoriteArtistSongs.Problem? = null,
        val from: String = MY_WAVE
    )
    private val _tracks = MutableStateFlow<List<TrackDetailsDto>>(emptyList())
    val tracks: StateFlow<List<TrackDetailsDto>> = _tracks.asStateFlow()

    private val _isFetching = MutableStateFlow(false)
    val isFetching: StateFlow<Boolean> = _isFetching.asStateFlow()

    private val eligibilityVersion = MutableStateFlow(0L)

    fun revalidate() { eligibilityVersion.value++ }

    /** Re-evaluate the preview when a credit, content setting or artist heart changes. */
    val preview: StateFlow<List<TrackDetailsDto>> = combine(_tracks, eligibilityVersion) { list, _ ->
        val tuning = tuningProvider()
        val eligible = list.filter { accepts(it, tuning) }
        eligible.filterNot(::isHeardRecently).ifEmpty { eligible }.take(PREVIEW_SIZE)
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val pending = mutableListOf<(Boolean) -> Unit>()

    /** The station the wave comes from: My Wave, or a wave by one track. */
    @Volatile
    var station: String = MY_WAVE
        private set

    /** Bumped on every switch: a batch fetched for the station before is thrown away. */
    @Volatile
    private var generation = 0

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

    fun firstUnplayed(): TrackDetailsDto? {
        val tuning = tuningProvider()
        val eligible = _tracks.value.filter { accepts(it, tuning) }
        return eligible.firstOrNull { !isHeardRecently(it) }
            ?: eligible.firstOrNull { tuning.favoriteArtistsOnly && recent.ageTrack(it) != 0 }
    }

    private fun accepts(track: TrackDetailsDto, tuning: WaveTuning) =
        keep(track) && !(tuning.isChildMode && track.isExplicit) &&
            (!tuning.favoriteArtistsOnly || artistOwners[track.idString]?.let(favoriteEligible) == true)

    fun remove(trackId: String) {
        _tracks.value = _tracks.value.filterNot { it.idString == trackId }
    }

    fun clear() {
        _tracks.value = emptyList()
    }

    /** The saved wave of an account, without what was just heard, unless the wave is already loaded. */
    fun restore(saved: List<TrackDetailsDto>) {
        if (saved.isNotEmpty() && _tracks.value.isEmpty()) {
            val tuning = tuningProvider()
            val sanitized = saved.filter { accepts(it, tuning) }
            _tracks.value = sanitized.filterNot(::isHeardRecently).ifEmpty { sanitized }
        }
    }

    /** A manual refresh uses a new session and excludes the automatic songs it is replacing. */
    suspend fun prepare(
        tuning: WaveTuning,
        excluded: Set<String>,
        refresh: Boolean,
        from: String = station
    ): Candidate {
        val revision = generation
        val account = accountKeyProvider()
        val snapshot = _tracks.value
        val session = Session(if (refresh) null else activeSessionId)
        val ages = historyStore?.ageLookup(account)
        val age: (TrackDetailsDto) -> Int? = { recent.ageTrack(it) ?: ages?.invoke(it) }
        val empty = Gathered(emptyList(), emptyMap(), 0, 0)
        if (tuning.favoriteArtistsOnly) {
            // Popular songs have no server-side child classification. Never silently relax that restriction.
            if (tuning.isChildMode) {
                return Candidate(revision, account, tuning, empty, null, problem = FavoriteArtistSongs.Problem.CHILD_MODE)
            }
            val last = activeQueue().lastOrNull()?.let { artistOwners[it.idString] }
            val result = favorites?.next(excluded, last, age, refresh, keep)
                ?: FavoriteArtistSongs.Result(problem = FavoriteArtistSongs.Problem.NETWORK)
            val tracks = result.picks.map { it.song }
            return Candidate(
                revision, account, tuning, Gathered(tracks, emptyMap(), tracks.size, tracks.count { age(it) != null }),
                null, result.picks.associate { it.song.idString to it.artistId }, result.problem, from
            )
        }
        val genres = preferredGenresProvider()
        val previous = if (refresh) null else snapshot.lastOrNull()?.idString
        val gathered = gatherTracks(previous, excluded, age) { queue ->
            if (generation == revision && accountKeyProvider() == account) {
                ask(from, queue, tuning, genres, account, session)
            } else null
        }
        return Candidate(revision, account, tuning, gathered, session.id, from = from)
    }

    fun current(candidate: Candidate): Boolean =
        candidate.generation == generation && candidate.account == accountKeyProvider()

    /** Swap only after a viable first song is known. Old fetch callbacks observe the already committed queue. */
    fun replace(candidate: Candidate, tracks: List<TrackDetailsDto>, publish: () -> Unit): Boolean {
        val waiting = synchronized(stateLock) {
            if (!current(candidate) || tracks.isEmpty()) return false
            generation++
            station = candidate.from
            fetchingGeneration = -1
            startedGeneration = -1
            _isFetching.value = false
            rememberBatch(candidate, tracks)
            _tracks.value = tracks.take(MAX_TRACKS)
            pending.toList().also { pending.clear() }
        }
        publish()
        revalidate()
        waiting.forEach { it(true) }
        return true
    }

    private fun rememberBatch(candidate: Candidate, fresh: List<TrackDetailsDto>) {
        activeSessionId = candidate.session
        for (track in fresh) {
            val id = track.idString
            val artist = candidate.artists[id]
            if (artist != null) artistOwners[id] = artist else artistOwners.remove(id)
            batches.remove(id)
            batchSessions.remove(id)
            candidate.gathered.batches[id]?.let { batches[id] = it }
            candidate.gathered.sessions[id]?.let { batchSessions[id] = it }
        }
        if (artistOwners.size > BATCHES_KEPT) {
            val keepIds = (_tracks.value + activeQueue() + fresh).mapTo(hashSetOf()) { it.idString }
            artistOwners.keys.retainAll(keepIds)
        }
    }

    suspend fun saveCurrent() {
        val revision = generation
        val folder = userFolder()
        saving.withLock {
            if (revision == generation && userFolder() == folder && station == MY_WAVE) {
                val account = accountKeyProvider()
                val shelf = _tracks.value
                val owners = if (tuningProvider().favoriteArtistsOnly) {
                    shelf.mapNotNull { track -> artistOwners[track.idString]?.let { track.idString to it } }.toMap()
                } else emptyMap()
                cacheManager.saveWaveQueue(folder, shelf)
                if (revision == generation && account == accountKeyProvider()) shelfStore?.saveShelfArtists(account, owners)
            }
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
                if (fetchingFor != generation) return@launch
                val queued = (_tracks.value + activeQueue()).identitySet()
                val candidate = prepare(tuningProvider(), queued, refresh = false)
                val fresh = commitGathered(candidate) ?: return@launch
                if (fresh.isNotEmpty()) {
                    hasNew = true
                    onGathered(candidate.gathered.offered, candidate.gathered.heard)
                    onFresh(fresh)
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
            // A published page can be consumed before its disk write finishes. A refill at
            // that point needs the next page and must not join the already delivered one.
            if (hasNew && station == MY_WAVE && fetchingFor == generation) saveCurrent()
        }
    }

    private fun commitGathered(candidate: Candidate): List<TrackDetailsDto>? = synchronized(stateLock) {
        if (!current(candidate) || candidate.tuning != tuningProvider()) return@synchronized null
        val tuning = candidate.tuning
        val nowTracks = _tracks.value
        val nowIds = (nowTracks + activeQueue()).identitySet()
        val rawFresh = candidate.gathered.tracks.filter { track ->
            keep(track) && !(tuning.isChildMode && track.isExplicit) &&
                (!tuning.favoriteArtistsOnly || candidate.artists[track.idString]?.let(favoriteEligible) == true) &&
                nowIds.acceptOnce(track)
        }
        val fresh = if (tuning.favoriteArtistsOnly) rawFresh else spreadArtists(rawFresh, nowTracks.lastOrNull()?.let(::primaryArtist))
        rememberBatch(candidate, fresh)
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
        session: Session
    ): Answer? {
        val trackFilter: (TrackDetailsDto) -> Boolean = { track ->
            keep(track) && !(tuning.isChildMode && track.isExplicit)
        }
        val sessionAnswer = askRotorSession(from, queue, tuning, preferredGenres, accountKey, session, trackFilter)
        if (sessionAnswer != null && sessionAnswer.tracks.isNotEmpty()) return sessionAnswer
        // The station endpoint has no style or child parameters. A generic result is not a successful change.
        if (tuning.style != WaveStyle.ANY || tuning.isChildMode) return sessionAnswer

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
        session: Session,
        trackFilter: (TrackDetailsDto) -> Boolean
    ): Answer? = try {
        withContext(Dispatchers.IO) {
            val contextQueue = buildSessionQueue(queue, accountKey)
            val existingId = session.id
            val response = if (existingId == null) {
                createSessionWithFallback(from, tuning, preferredGenres, contextQueue)
            } else {
                val tracksResp = api.getRotorSessionTracks(existingId, RotorSessionTracksRequest(contextQueue)).result
                if (tracksResp == null || tracksResp.unknownSession || tracksResp.terminated) {
                    session.id = null
                    createSessionWithFallback(from, tuning, preferredGenres, contextQueue)
                } else {
                    tracksResp
                }
            } ?: return@withContext null
            if (response.unknownSession || response.terminated) return@withContext null
            val sid = response.radioSessionId?.takeIf { it.isNotBlank() } ?: session.id
            if (sid == null && (tuning.style != WaveStyle.ANY || tuning.isChildMode)) return@withContext null
            session.id = sid
            val tracks = response.sequence.mapNotNull { it.track }.filter(trackFilter)
            Answer(tracks, response.batchId, sid)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Rotor session request failed", e)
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
        fun request(seeds: List<String>) = RotorSessionNewRequest(
            seeds = seeds,
            queue = contextQueue,
            includeTracksInResponse = true,
            child = tuning.isChildMode,
            allowExplicit = tuning.allowExplicit && explicitAllowed()
        )
        if (seedsWithGenres != baseSeeds) {
            val genreResp = try {
                api.createRotorSession(request(seedsWithGenres)).result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Rotor session with preferred genres failed, retrying base seeds", e)
                null
            }
            if (genreResp != null && genreResp.sequence.isNotEmpty()) return genreResp
        }
        return api.createRotorSession(request(baseSeeds)).result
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
            val seen = queued.toMutableSet()
            return candidates.filter { track -> heardAge(track) == null && seen.acceptOnce(track) }
        }

        private fun selectFallbackTracks(
            offered: Collection<TrackDetailsDto>,
            queued: Set<String>,
            heardAge: (TrackDetailsDto) -> Int?
        ): List<TrackDetailsDto> {
            val seen = queued.toMutableSet()
            return offered
                .sortedByDescending { heardAge(it) ?: Int.MAX_VALUE }
                .filter { seen.acceptOnce(it) }
                .take(FALLBACK_TAKE)
        }
    }
}
