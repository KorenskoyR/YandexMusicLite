package com.korenskoy.yandexmusic.data.repository

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import android.util.Log
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.dto.TracksResponseDto
import com.korenskoy.yandexmusic.data.network.TimeSync
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import retrofit2.HttpException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import com.korenskoy.yandexmusic.domain.repository.AccountSession
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The user's library (liked tracks) and the catalog charts, shared by all screens.
 *
 * Every load is single-flight: concurrent callers join the request already running instead of starting
 * another one, so app start produces one sync instead of the 2-4 duplicated loads it used to.
 * Likes are synced incrementally: one light request for the liked IDs and the revision; metadata is
 * fetched only for tracks that are not cached yet.
 */
@Singleton
class LibraryRepository @Inject constructor(
    private val api: YandexMusicApi,
    private val authRepository: AuthRepository,
    private val cacheManager: PlaylistCacheManager,
    private val json: Json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }
) {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.e(TAG, "Library job failed", e) }
    )

    private val _likedTracks = MutableStateFlow<List<TrackDetailsDto>>(emptyList())
    val likedTracks: StateFlow<List<TrackDetailsDto>> = _likedTracks.asStateFlow()
    private val parts = SpokenPartLikes(cacheManager, api, { activeFolder }, ::session)
    val likedParts: StateFlow<List<TrackDetailsDto>> = parts.liked

    private val _likedIds = MutableStateFlow<Set<String>>(emptySet())
    val likedIds: StateFlow<Set<String>> = _likedIds.asStateFlow()

    private val _isSyncingLikes = MutableStateFlow(false)
    val isSyncingLikes: StateFlow<Boolean> = _isSyncingLikes.asStateFlow()
    private val _likesSyncFailed = MutableStateFlow(false)
    /** The last sync of the likes failed (no network, server error); cleared by the next successful one. */
    val likesSyncFailed: StateFlow<Boolean> = _likesSyncFailed.asStateFlow()

    private val _weeklyHits = MutableStateFlow<List<TrackDetailsDto>>(emptyList())
    val weeklyHits: StateFlow<List<TrackDetailsDto>> = _weeklyHits.asStateFlow()

    private val _topChart = MutableStateFlow<List<TrackDetailsDto>>(emptyList())
    val topChart: StateFlow<List<TrackDetailsDto>> = _topChart.asStateFlow()

    private val _trendTracks = MutableStateFlow<List<TrackDetailsDto>>(emptyList())
    val trendTracks: StateFlow<List<TrackDetailsDto>> = _trendTracks.asStateFlow()

    private val _popularTracks = MutableStateFlow<List<TrackDetailsDto>>(emptyList())
    val popularTracks: StateFlow<List<TrackDetailsDto>> = _popularTracks.asStateFlow()

    private val likesMutex = Mutex()
    private val cacheLoadMutex = Mutex()
    @Volatile private var generation = Any()

    internal fun session(): AccountSession? {
        val expected = generation
        return AccountSession.capture(authRepository) { expected === generation }
    }

    private val likeMutationMutex = Mutex()
    private val changes = java.util.concurrent.ConcurrentHashMap<String, PendingReaction>()
    private val mutations = java.util.concurrent.atomic.AtomicLong()
    private val pendingMutex = Mutex()
    private var likesSync: Deferred<Boolean>? = null
    private var chartsLoad: Deferred<Unit>? = null
    private var chartsLoadedThisSession = false
    @Volatile private var loadedFolder: String? = null

    internal fun isLikedInFolder(folder: String, id: String): Boolean =
        loadedFolder == folder && id in _likedIds.value

    private var hitsPage = 1
    private var trendsPage = 1
    private val loadingMoreHits = AtomicBoolean(false)
    private val loadingMoreTrends = AtomicBoolean(false)

    private val activeFolder: String
        get() = authRepository.getActiveAccount()?.folderName ?: "default"

    /** Shows cached data instantly (no network). Safe to call repeatedly; reloads only for a new account. */
    suspend fun loadCached() = cacheLoadMutex.withLock {
        val snapshot = generation
        val before = mutations.get()
        val folder = activeFolder
        if (loadedFolder == folder) return@withLock
        val cached = cacheManager.loadLikedTracks(folder)
        val (spoken, music) = cached.partition { it.isSpoken }
        parts.load(folder, spoken)
        if (activeFolder != folder || generation !== snapshot || mutations.get() != before) return@withLock
        _likedTracks.value = music
        _likedIds.value = music.mapTo(hashSetOf()) { it.idString }
        loadedFolder = folder
        if (_weeklyHits.value.isEmpty()) _weeklyHits.value = cacheManager.loadWeeklyHits()
        if (_topChart.value.isEmpty()) _topChart.value = cacheManager.loadTopChart()
        if (_trendTracks.value.isEmpty()) _trendTracks.value = cacheManager.loadTrendTracks()
        if (_popularTracks.value.isEmpty()) _popularTracks.value = cacheManager.loadPopularTracks()
    }

    suspend fun togglePart(track: TrackDetailsDto): Boolean {
        val login = session() ?: return false
        loadCached()
        return login.current() && parts.toggle(login.folder, track) && login.current()
    }

    /**
     * Brings the likes up to date. Joins a sync already in progress.
     * @return true when the liked list changed.
     */
    suspend fun syncLikes(): Boolean {
        val login = session() ?: return false
        val running = likesMutex.withLock {
            if (!login.current()) return false
            likesSync?.takeIf { it.isActive } ?: scope.async { doSyncLikes(login) }.also { likesSync = it }
        }
        return running.await()
    }

    private suspend fun fetchLikes(uid: String, revision: Int?, login: AccountSession): TracksResponseDto? {
        // Keep the large initial sync streaming. Only conditional replies can be a status string.
        if (revision == null) {
            val response = api.getLikedTracks(uid, richTracks = false, session = login)
            if (response.error != null) throw IOException("Likes request refused")
            return response.result
        }
        val response = api.getLikedTracksRaw(uid, richTracks = false, ifModifiedSinceRevision = revision, session = login)
        if (response.error != null) throw IOException("Likes refresh refused")
        return decodeLikesRefresh(response.result)
    }

    private fun decodeLikesRefresh(result: JsonElement?): TracksResponseDto? =
        when (result) {
            null -> null
            is JsonObject -> json.decodeFromJsonElement(TracksResponseDto.serializer(), result)
            is JsonPrimitive -> {
                if (!result.isString || result.content != "no-updates") throw IOException("Unexpected likes status")
                Log.d(TAG, "Likes unchanged (no-updates)")
                null
            }
            else -> throw IOException("Unexpected likes result")
        }

    private suspend fun fetchLikesWithAlias(uid: String, revision: Int?, login: AccountSession): TracksResponseDto? =
        try {
            fetchLikes(uid, revision, login)
        } catch (e: HttpException) {
            // Retry a missing user alias only. Never mask a denial or a server error.
            if (uid == "me" || e.code() != 404 || !login.current()) throw e
            fetchLikes("me", revision, login)
        }

    private suspend fun doSyncLikes(login: AccountSession): Boolean {
        if (!login.current()) return false
        _isSyncingLikes.value = true
        try {
            loadCached()
            // First what was done without a connection, or the sync would take it back
            login.checkCurrent()
            flushPendingReactions(login)
            val snapshot = mutations.get()
            val folder = login.folder
            if (!login.current() || changes.isNotEmpty() || pending(login).isNotEmpty()) return false
            val uid = login.uid
            val metaCurrent = cacheManager.likesMetaIsCurrent(folder)
            val cachedRevision = cacheManager.loadLikesRevision(folder)
            val known = _likedTracks.value + parts.listed
            val ifModifiedSince = if (metaCurrent && known.isNotEmpty()) cachedRevision else null
            val result = try {
                fetchLikesWithAlias(uid, ifModifiedSince, login)
            } catch (e: HttpException) {
                if (ifModifiedSince == null || e.code() != 304) throw e
                Log.d(TAG, "Likes unchanged (HTTP 304)")
                null
            }
            if (!login.current()) return false
            if (result == null) {
                if (ifModifiedSince != null) _likesSyncFailed.value = false
                return false
            }
            _likesSyncFailed.value = false
            val revision = result.library?.revision ?: result.revision
            var ids = result.allTracks.map { it.idString }.filter { it.isNotEmpty() }.distinct()
            if (ifModifiedSince != null && revision == ifModifiedSince && ids.isEmpty()) {
                Log.d(TAG, "Likes unchanged via if-modified-since-revision ($ifModifiedSince)")
                return false
            }

            // Likes unchanged since the last sync and everything is cached: nothing else to do
            val revisionMatches = metaCurrent && revision != null && revision == cachedRevision
            val idsMatch = known.size == ids.size && ids.toSet() == known.mapTo(hashSetOf()) { it.idString }
            if (revisionMatches && idsMatch) {
                Log.d(TAG, "Likes unchanged (revision $revision), ${ids.size} tracks")
                return false
            }

            if (ids.isEmpty()) {
                // Some accounts expose likes only through the "Liked" playlist (kind 3)
                ids = runCatching { extractTrackIds(api.getPlaylistRaw(uid, "3", login).result) }.getOrDefault(emptyList())
            }

            // A failed refresh keeps what was cached: never fewer details than before
            val previousById = (_likedTracks.value + parts.known).associateBy { it.idString }
            val cachedById = if (metaCurrent) previousById else parts.known.associateBy { it.idString }
            val embedded = result.allTracks.mapNotNull { it.track }.associateBy { it.idString }
            val missing = ids.filter { it !in cachedById && it !in embedded }
            val fetched = fetchMetadata(missing).associateBy { it.idString }
            Log.d(TAG, "Likes changed (revision $revision): ${ids.size} tracks, metadata fetched for ${missing.size}")

            // Keep the server's order (most recent like first)
            val (spoken, tracks) = ids.map { id ->
                cachedById[id] ?: embedded[id] ?: fetched[id] ?: previousById[id]
                    ?: TrackDetailsDto(id = JsonPrimitive(id))
            }.partition { it.isSpoken }
            if (!login.current() || mutations.get() != snapshot) return false
            parts.merge(folder, spoken)
            return pendingMutex.withLock {
                if (!login.current() || mutations.get() != snapshot) return@withLock false
                _likedTracks.value = tracks
                _likedIds.value = tracks.mapTo(hashSetOf()) { it.idString }
                cacheManager.saveLikedTracks(folder, tracks)
                if (!login.current() || mutations.get() != snapshot) return@withLock false
                revision?.let { cacheManager.saveLikesRevision(folder, it) }
                if (!metaCurrent && fetched.size >= missing.size / 2) cacheManager.markLikesMetaCurrent(folder)
                true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Likes sync failed", e)
            if (login.current()) _likesSyncFailed.value = true
            return false
        } finally {
            if (login.current()) _isSyncingLikes.value = false
        }
    }

    internal suspend fun fetchMetadata(ids: List<String>): List<TrackDetailsDto> {
        val out = mutableListOf<TrackDetailsDto>()
        for (chunk in ids.chunked(METADATA_CHUNK)) {
            val meta = runCatching { api.getTracksMetadata(chunk).result.orEmpty() }.getOrDefault(emptyList())
                .ifEmpty { runCatching { api.getTracksMetadataQuery(chunk.joinToString(",")).result.orEmpty() }.getOrDefault(emptyList()) }
            out += meta
        }
        return out
    }

    /**
     * The account UID needed by the likes endpoints. Taken from the saved account; asks the server only
     * once for an account that was saved before its UID was known.
     */
    internal suspend fun resolveUid(login: AccountSession? = session()): String {
        login?.checkCurrent()
        val account = authRepository.getActiveAccount()
        account?.takeIf { it.hasRealUid }?.let { return it.uid }
        val expectedUid = account?.uid
        val expectedToken = account?.token.orEmpty()
        val status = try {
            api.getAccountStatus(login).result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "resolveUid failed: ${e.message}")
            null
        } ?: return "me"
        val uid = status.uidString.takeIf { it.isNotEmpty() } ?: return "me"
        if (expectedUid != null && expectedToken.isNotEmpty() && UserAccount.isRealUid(uid)) {
            val avatar = status.avatarUrl ?: runCatching { api.getYandexLoginInfo(login).avatarUrl }.getOrNull()
            val nowMs = TimeSync.currentTimeMillis()
            val plusRes = status.resolvePlusStatus(nowMs)
            login?.checkCurrent()
            authRepository.updateAccountIfPresent(expectedUid, expectedToken) { cur ->
                cur.copy(
                    uid = uid,
                    login = status.account?.login?.ifBlank { cur.login } ?: cur.login,
                    displayName = status.displayUserName.ifBlank { cur.displayName },
                    avatarUrl = avatar ?: cur.avatarUrl,
                    hasPlus = if (plusRes.known) plusRes.hasPlus else cur.hasPlus,
                    plusCheckedAt = if (plusRes.known) nowMs else cur.plusCheckedAt,
                    plusExpiresAt = if (plusRes.known) plusRes.expiresAtMs else cur.plusExpiresAt
                )
            }
        }
        return uid
    }

    fun setLiked(track: TrackDetailsDto, liked: Boolean, onDone: (Boolean) -> Unit = {}) {
        mutate(track, if (liked) PendingReaction.Kind.LIKE else PendingReaction.Kind.UNLIKE, onDone)
    }

    fun dislike(track: TrackDetailsDto, onDone: (Boolean) -> Unit = {}) =
        mutate(track, PendingReaction.Kind.DISLIKE, onDone)

    /** Undo never implies a like. The server must actually show this dislike for the same account. */
    internal suspend fun removeDislike(track: TrackDetailsDto): Boolean {
        if (track.isRadio || track.isLocal || track.isSpoken) return false
        val id = track.idString.takeIf { it.isNotBlank() } ?: return false
        val login = session() ?: return false
        return try {
            likeMutationMutex.withLock {
                fun current() = login.current() && !changes.containsKey(id)
                if (!current() || pendingMutex.withLock { pending(login).any { it.trackId == id } }) return@withLock false
                val response = api.getReactionState(login.uid, "dislikes", login)
                val state = response.result?.takeIf { response.error == null } ?: return@withLock false
                val owner = (state.library?.uid ?: state.uid) as? JsonPrimitive
                if (owner != null && owner.contentOrNull != login.uid) return@withLock false
                if (!current() || state.allTracks.none { it.idString == id }) return@withLock false
                val removed = api.removeDislikeTrack(login.uid, id, login)
                current() && removed.result != null && removed.error == null
            }
        } catch (_: IOException) {
            false
        } catch (_: HttpException) {
            false
        } catch (_: kotlinx.serialization.SerializationException) {
            false
        }
    }

    /** Record taps in order before waiting for the network. A later tap may replace an in-flight one. */
    private fun mutate(track: TrackDetailsDto, kind: PendingReaction.Kind, onDone: (Boolean) -> Unit) {
        val login = session() ?: return onDone(false)
        val id = track.idString
        val change = PendingReaction(id, kind)
        val index = _likedTracks.value.indexOfFirst { it.idString == id }
        val previous = _likedTracks.value.getOrNull(index)
        val liked = kind == PendingReaction.Kind.LIKE
        changes[id] = change
        mutations.incrementAndGet()
        applyLikeDelta(track, liked, index)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var accepted = false
            var replaced: PendingReaction? = null
            try {
                val saved = pendingMutex.withLock {
                    if (!login.current()) return@withLock false
                    val queue = pending(login)
                    replaced = queue.firstOrNull { it.trackId == id }
                    cacheManager.saveReaction(login.folder, track, liked,
                        PendingReactions.add(queue, change).map { it.saved }, login::current)
                }
                if (saved) {
                    accepted = likeMutationMutex.withLock {
                        if (!login.current() || changes[id] !== change) return@withLock false
                        val result = ReactionDelivery(api, login).send(change, previouslyLiked = previous != null)
                        pendingMutex.withLock {
                            if (login.current() && changes[id] === change && result != Delivery.RETRY) {
                                val rest = pending(login).filterNot { it.trackId == id }.map { it.saved }
                                if (result == Delivery.REFUSED) {
                                    val restored = rest + listOfNotNull(replaced?.saved)
                                    cacheManager.saveReaction(login.folder, previous ?: track, previous != null, restored, login::current)
                                } else {
                                    cacheManager.savePendingReactions(login.folder, rest, login::current)
                                }
                            }
                        }
                        result != Delivery.REFUSED
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                Log.w(TAG, "Cannot read pending reactions")
            } finally {
                var latest = false
                changes.compute(id) { _, value ->
                    latest = value === change && login.current()
                    if (latest) null else value
                }
                if (latest && !accepted) applyLikeDelta(previous ?: track, previous != null, index)
                onDone(latest && accepted)
            }
        }
    }

    private fun applyLikeDelta(track: TrackDetailsDto, liked: Boolean, restoreIndex: Int) {
        val id = track.idString
        val currentIds = _likedIds.value
        val currentTracks = _likedTracks.value.filterNot { it.idString == id }.toMutableList()
        if (liked) {
            val insertAt = if (restoreIndex in 0..currentTracks.size) restoreIndex else 0
            currentTracks.add(insertAt, track)
            _likedIds.value = currentIds + id
        } else {
            _likedIds.value = currentIds - id
        }
        _likedTracks.value = currentTracks
    }

    private suspend fun pending(login: AccountSession): List<PendingReaction> =
        cacheManager.loadPendingReactions(login.folder).map { PendingReactions.parse(it) ?: throw IOException("Invalid reaction") }

    suspend fun flushPendingReactions() {
        val login = session() ?: return
        flushPendingReactions(login)
    }

    private suspend fun flushPendingReactions(login: AccountSession) {
        parts.flush(login.folder)
        likeMutationMutex.withLock {
            if (!login.current()) return
            val queued = pendingMutex.withLock { pending(login) }
            val delivery = ReactionDelivery(api, login)
            for (change in queued) {
                if (!login.current()) return
                if (changes.containsKey(change.trackId)) continue
                if (delivery.send(change, retry = true) == Delivery.RETRY) break
                pendingMutex.withLock acknowledge@{
                    if (!login.current() || changes.containsKey(change.trackId)) return@acknowledge
                    val rest = pending(login).filterNot { it == change }.map { it.saved }
                    if (!cacheManager.savePendingReactions(login.folder, rest, login::current)) return
                }
            }
        }
    }

    /** Charts for the search screen. Loaded once per app session unless [force]d (pull to refresh). */
    suspend fun refreshCharts(force: Boolean = false) {
        if (!force) {
            if (chartsLoadedThisSession) return
            val hasCached = _weeklyHits.value.isNotEmpty() || _trendTracks.value.isNotEmpty() || _topChart.value.isNotEmpty()
            val updatedAt = if (hasCached) cacheManager.loadChartsUpdatedAt() else null
            if (updatedAt != null && (System.currentTimeMillis() - updatedAt) in 0L..CHARTS_TTL_MS) {
                chartsLoadedThisSession = true
                return
            }
        }
        val running = likesMutex.withLock {
            chartsLoad?.takeIf { it.isActive } ?: scope.async { doRefreshCharts() }.also { chartsLoad = it }
        }
        running.await()
    }

    private suspend fun doRefreshCharts() = supervisorScope {
        val chartDeferred = async { fetchTopChart() }
        val hits = listOf("чарт", "топ 100").map { q -> async { searchTracks(q, 0) } }.flatMap { it.await() }.distinctBy { it.idString }
        val trends = listOf("новинки", "премьеры").map { q -> async { searchTracks(q, 0) } }.flatMap { it.await() }.distinctBy { it.idString }
        val chart = chartDeferred.await()
        if (hits.isNotEmpty()) {
            _weeklyHits.value = hits
            cacheManager.saveWeeklyHits(hits)
        }
        if (chart.isNotEmpty()) {
            _topChart.value = chart
            cacheManager.saveTopChart(chart)
        }
        if (trends.isNotEmpty()) {
            _trendTracks.value = trends
            cacheManager.saveTrendTracks(trends)
        }
        val popular = trends.ifEmpty { hits }
        if (popular.isNotEmpty()) {
            _popularTracks.value = popular
            cacheManager.savePopularTracks(popular)
        }
        hitsPage = 1
        trendsPage = 1
        chartsLoadedThisSession = hits.isNotEmpty() || trends.isNotEmpty() || chart.isNotEmpty()
        if (chartsLoadedThisSession) cacheManager.saveChartsUpdatedAt(System.currentTimeMillis())
    }

    private suspend fun fetchTopChart(): List<TrackDetailsDto> = runCatching {
        api.getChart().result?.chart?.tracks.orEmpty()
            .mapNotNull { it.track }
            .distinctBy { it.idString }
    }.getOrDefault(emptyList())

    private suspend fun searchTracks(query: String, page: Int): List<TrackDetailsDto> =
        runCatching { api.search(query, type = "track", page = page).result?.tracks?.results.orEmpty() }.getOrDefault(emptyList())

    fun loadMoreHits() = loadMore(loadingMoreHits, HITS_QUERIES, { ++hitsPage }) { more ->
        _weeklyHits.value = (_weeklyHits.value + more).distinctBy { it.idString }
    }

    fun loadMoreTrends() = loadMore(loadingMoreTrends, TRENDS_QUERIES, { ++trendsPage }) { more ->
        val combined = (_trendTracks.value + more).distinctBy { it.idString }
        _trendTracks.value = combined
        _popularTracks.value = combined
    }

    private fun loadMore(
        gate: AtomicBoolean,
        queries: List<String>,
        nextPage: () -> Int,
        append: (List<TrackDetailsDto>) -> Unit
    ) {
        // Hits and trends have their own gate, so one paging does not block the other.
        if (!gate.compareAndSet(false, true)) return
        val page = nextPage()
        scope.launch {
            try {
                val more = searchTracks(queries[page % queries.size], page / queries.size)
                if (more.isNotEmpty()) append(more)
            } finally {
                gate.set(false)
            }
        }
    }

    /** Account switch, logout or "clear cache": forget in-memory state of the previous account. */
    fun resetForAccountChange() {
        generation = Any()
        changes.clear()
        mutations.incrementAndGet()
        _isSyncingLikes.value = false
        _likesSyncFailed.value = false
        likesSync?.cancel()
        likesSync = null
        loadedFolder = null
        parts.reset()
        _likedTracks.value = emptyList()
        _likedIds.value = emptySet()
    }

    private fun extractTrackIds(element: JsonElement?): List<String> {
        if (element == null) return emptyList()
        val ids = mutableListOf<String>()
        fun search(el: JsonElement) {
            when (el) {
                is JsonObject -> {
                    val trackObj = el["track"]
                    if (trackObj is JsonObject) {
                        (trackObj["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }?.let { ids += it }
                    }
                    val directId = (el["id"] ?: el["trackId"]) as? JsonPrimitive
                    val directValue = directId?.contentOrNull.orEmpty()
                    if (isDirectTrackId(el, directValue)) ids += directValue
                    el.values.forEach { search(it) }
                }
                is JsonArray -> el.forEach { search(it) }
                else -> Unit
            }
        }
        search(element)
        return ids.distinct()
    }

    private fun isDirectTrackId(el: JsonObject, value: String): Boolean {
        if (value.length <= 2) return false
        val hasTrackMeta = el.containsKey("albumId") || el.containsKey("timestamp")
        return hasTrackMeta && value.all { it.isDigit() || it == ':' || it == '-' }
    }

    internal companion object {
        private const val TAG = "LibraryRepository"
        private const val METADATA_CHUNK = 100
        private const val CHARTS_TTL_MS = 6L * 3_600_000L
        private val HITS_QUERIES = listOf("чарт", "топ 100", "главные хиты", "суперхиты")
        private val TRENDS_QUERIES = listOf("новинки", "в тренде", "горячие новинки", "премьеры")

        fun isRetryableHttpCode(code: Int): Boolean = code == 429 || code in 500..599
        fun isRetryableReactionError(error: Throwable): Boolean =
            error is IOException || (error is HttpException && isRetryableHttpCode(error.code()))
    }
}
