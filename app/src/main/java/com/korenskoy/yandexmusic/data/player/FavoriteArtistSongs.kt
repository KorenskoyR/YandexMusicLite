package com.korenskoy.yandexmusic.data.player

import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.data.repository.LibraryRepository
import com.korenskoy.yandexmusic.data.repository.LikedArtistsRepository
import com.korenskoy.yandexmusic.data.repository.PendingReaction
import com.korenskoy.yandexmusic.data.repository.PendingReactions
import com.korenskoy.yandexmusic.domain.repository.AccountSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import retrofit2.HttpException

/** Builds a local recommendation page. Never mixes popular tracks with a Rotor batch. */
internal class FavoriteArtistSongs(
    private val api: YandexMusicApi,
    private val artists: LikedArtistsRepository,
    private val library: LibraryRepository,
    private val cache: PlaylistCacheManager
) {
    enum class Problem { NO_ARTISTS, NO_SONGS, NETWORK, CHILD_MODE }

    data class Result(
        val picks: List<ArtistRounds.Pick> = emptyList(),
        val problem: Problem? = null
    )

    private data class Card(val tracks: List<TrackDetailsDto>, val fetchedAt: Long)
    private val cards = object : LinkedHashMap<String, Card>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Card>?) = size > CARD_LIMIT
    }
    private val lock = Mutex()
    private val remaining = ArrayDeque<String>()
    private var dislikes: Set<String> = emptySet()
    private var readAt = 0L
    private var owner: AccountSession? = null

    fun invalidateDislikes() { readAt = 0L }

    /** All mutable state belongs to the main coroutine. Network requests run in Retrofit's own dispatcher. */
    fun reset() {
        owner = null
        cards.clear()
        remaining.clear()
        dislikes = emptySet()
        readAt = 0L
    }

    suspend fun next(
        excluded: Set<String>,
        lastArtist: String?,
        age: (TrackDetailsDto) -> Int?,
        freshStart: Boolean,
        keep: (TrackDetailsDto) -> Boolean
    ): Result = lock.withLock {
        val login = library.session() ?: return@withLock Result(problem = Problem.NETWORK)
        if (owner?.current() != true) {
            reset()
            owner = login
        }
        artists.loadCached()
        login.checkCurrent()
        if (freshStart || artists.likedIds.value.isEmpty()) {
            val updated = artists.refresh()
            login.checkCurrent()
            if (!updated) return@withLock Result(problem = Problem.NETWORK)
        }
        val allowed = artists.likedIds.value
        if (allowed.isEmpty()) return@withLock Result(problem = Problem.NO_ARTISTS)
        val now = android.os.SystemClock.elapsedRealtime()
        if (freshStart || readAt == 0L || now - readAt > MAX_AGE_MS) {
            val result = api.getReactionState(login.uid, "dislikes", login)
            login.checkCurrent()
            val state = result.result?.takeIf { result.error == null } ?: return@withLock Result(problem = Problem.NETWORK)
            val actual = state.library?.uid ?: state.uid
            if (actual != null && login.uid != "me" && actual.toString().trim('"') != login.uid) {
                return@withLock Result(problem = Problem.NETWORK)
            }
            dislikes = state.allTracks.mapTo(hashSetOf()) { it.idString }
            readAt = now
        }
        val pending = cache.loadPendingReactions(login.folder).mapNotNull(PendingReactions::parse)
        login.checkCurrent()
        val rejected = dislikes + pending.filter { it.kind == PendingReaction.Kind.DISLIKE }.map { it.trackId }
        if (freshStart) remaining.clear()
        remaining.removeAll { it !in allowed }
        if (remaining.isEmpty()) remaining.addAll(allowed.shuffled())
        val choices = linkedMapOf<String, List<TrackDetailsDto>>()
        var failed = false
        // Grow the pool in bounded groups. A large collection never waits for every artist at startup.
        do {
            val group = List(minOf(PARALLEL, remaining.size)) { remaining.removeFirst() }
            val answers = coroutineScope { group.map { id -> async { id to popular(id, login, now) } }.awaitAll() }
            login.checkCurrent()
            for ((id, card) in answers) {
                if (card == null) {
                    failed = true
                    continue
                }
                if (id !in artists.likedIds.value) continue
                val songs = card.filter { !it.matchesAny(rejected) && !it.matchesAny(excluded) && keep(it) }
                if (songs.isNotEmpty()) choices[id] = songs
            }
        } while (remaining.isNotEmpty() && choices.size < ARTISTS_PER_PAGE)
        val limit = if (allowed.size <= ARTISTS_PER_PAGE && remaining.isEmpty()) SONGS_PER_PAGE else choices.size
        val picks = ArtistRounds.choose(choices, excluded, lastArtist, limit, heardAge = age)
            .filter { it.artistId in artists.likedIds.value && keep(it.song) }
        when {
            picks.isNotEmpty() -> Result(picks)
            failed -> Result(problem = Problem.NETWORK)
            else -> Result(problem = Problem.NO_SONGS)
        }
    }

    private suspend fun popular(id: String, login: AccountSession, now: Long): List<TrackDetailsDto>? {
        cards[id]?.takeIf { now - it.fetchedAt < MAX_AGE_MS }?.let { return it.tracks }
        return try {
            login.checkCurrent()
            val result = api.getArtistBriefInfo(id)
            login.checkCurrent()
            val profile = result.result?.takeIf { result.error == null } ?: return null
            if (profile.artist?.idString?.let { it != id } == true) return null
            val songs = profile.popularTracks
            cards[id] = Card(songs, now)
            songs
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            null
        } catch (_: HttpException) {
            null
        }
    }

    private companion object {
        const val PARALLEL = 4
        const val ARTISTS_PER_PAGE = 8
        const val SONGS_PER_PAGE = 24
        const val CARD_LIMIT = 128
        const val MAX_AGE_MS = 10 * 60_000L
    }
}
