package com.korenskoy.yandexmusic.data.repository

import com.korenskoy.yandexmusic.data.cache.PartHeart
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException
import java.io.IOException

/** Separate from music: chapter hearts neither start auto-download nor populate the music queue. */
internal class SpokenPartLikes(
    private val cache: PlaylistCacheManager,
    private val api: YandexMusicApi,
    private val activeFolder: () -> String,
    private val session: () -> com.korenskoy.yandexmusic.domain.repository.AccountSession?
) {
    private val mutex = Mutex()
    private val sending = Mutex()
    private val visible = MutableStateFlow<List<TrackDetailsDto>>(emptyList())
    val liked = visible.asStateFlow()
    private class State(val folder: String, val hearts: List<PartHeart>)
    @Volatile private var state: State? = null

    val known: List<TrackDetailsDto> get() = state?.hearts.orEmpty().map { it.track }
    val listed: List<TrackDetailsDto> get() = state?.hearts.orEmpty().filter { it.listed }.map { it.track }

    @Synchronized fun reset() {
        state = null
        visible.value = emptyList()
    }

    @Synchronized private fun publish(previous: State?, next: State) {
        if (state !== previous || next.folder != activeFolder()) return
        state = next
        visible.value = next.hearts.filter { it.liked }.map { it.track }
    }

    suspend fun load(folder: String, legacy: List<TrackDetailsDto>) = mutex.withLock {
        val previous = state
        if (previous?.folder == folder || folder != activeFolder()) return@withLock
        val saved = cache.loadPartHearts(folder) ?: return@withLock
        // Import only tracks explicitly present in an old track list. A saved album tells us nothing about parts.
        val all = (saved + legacy.map { PartHeart(it, liked = true, pending = false, listed = true) })
            .distinctBy { it.track.likeKey }
        cache.savePartHearts(folder, saved, all)
        publish(previous, State(folder, all))
    }

    private suspend fun save(previous: State, next: List<PartHeart>) {
        if (previous.folder != activeFolder() || state !== previous || next == previous.hearts) return
        check(cache.savePartHearts(previous.folder, previous.hearts, next))
        publish(previous, State(previous.folder, next))
    }

    /** A local heart that was never returned in likes/tracks survives a music-only refresh. */
    suspend fun merge(folder: String, remote: List<TrackDetailsDto>) = mutex.withLock {
        val previous = state?.takeIf { it.folder == folder } ?: return@withLock
        val byKey = remote.associateBy { it.likeKey }
        val kept = previous.hearts.mapNotNull { heart ->
            when {
                heart.pending -> heart
                heart.track.likeKey in byKey -> heart.copy(listed = true)
                heart.liked && !heart.listed -> heart
                else -> null
            }
        }
        val knownKeys = kept.mapTo(hashSetOf()) { it.track.likeKey }
        val new = remote.filterNot { it.likeKey in knownKeys }.map { PartHeart(it, true, false, true) }
        save(previous, new + kept)
    }

    /** Commit both the selection and the retry before touching the network. */
    suspend fun toggle(folder: String, track: TrackDetailsDto): Boolean {
        require(track.isSpoken && track.idString.isNotBlank())
        val selected = mutex.withLock {
            val previous = state?.takeIf { it.folder == folder && it.folder == activeFolder() } ?: return false
            val old = previous.hearts.firstOrNull { it.track.likeKey == track.likeKey }
            val change = PartHeart(track, liked = old?.liked != true, pending = true, listed = old?.listed == true)
            save(previous, listOf(change) + previous.hearts.filterNot { it === old })
            change
        }
        return flush(folder, selected)
    }

    /** Rapid toggles replace the pending object. A late reply cannot undo a more recent press. */
    suspend fun flush(folder: String, selected: PartHeart? = null): Boolean = sending.withLock {
        val pending = state?.takeIf { it.folder == folder }?.hearts.orEmpty().filter { it.pending }
        if (pending.isEmpty() || folder != activeFolder()) return@withLock true
        val login = session()?.takeIf { it.folder == folder } ?: return@withLock false
        val uid = login.uid
        var accepted = true
        for (change in pending.asReversed()) {
            if (!login.current() || state?.folder != folder) break
            if (state?.hearts?.none { it === change } != false) continue
            val refused = try {
                val id = change.track.idString
                val result = if (change.liked) api.likeTrack(uid, id, login) else api.unlikeTrack(uid, id, login)
                result.error != null || result.result == null
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpException) {
                if (LibraryRepository.isRetryableHttpCode(e.code())) break
                // Unsupported content may stay local. An authorization failure must never become a local success.
                e.code() !in setOf(400, 404, 405, 422)
            } catch (_: IOException) {
                break
            } catch (_: IllegalArgumentException) {
                // Includes malformed responses from kotlinx.serialization.
                true
            } catch (_: IllegalStateException) {
                true
            }
            if (!login.current()) return@withLock false
            mutex.withLock applyReply@{
                val previous = state?.takeIf { it.folder == folder } ?: return@applyReply
                if (previous.hearts.none { it === change }) return@applyReply
                if (refused && change === selected) accepted = false
                val liked = if (refused) change.listed else change.liked
                val update = change.copy(liked = liked, pending = false)
                save(previous, previous.hearts.mapNotNull {
                    if (it !== change) it else update.takeIf { it.liked || it.listed || !refused }
                })
            }
        }
        accepted
    }
}
