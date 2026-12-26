package com.korenskoy.yandexmusic.data.repository

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ConcurrentHashMap
import android.util.Log
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.dto.UserPlaylistDto
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.domain.repository.AccountSession
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The user's own playlists (besides "Liked", which [LibraryRepository] handles) and other people's playlists
 * saved to the collection in the official app. The lists and each playlist's tracks are cached per account;
 * tracks are keyed by the playlist revision, so an unchanged playlist opens without network.
 */
@Singleton
class UserPlaylistsRepository @Inject constructor(
    private val api: YandexMusicApi,
    private val authRepository: AuthRepository,
    private val libraryRepository: LibraryRepository,
    private val cacheManager: PlaylistCacheManager
) {
    private val _playlists = MutableStateFlow<List<UserPlaylistDto>>(emptyList())
    val playlists: StateFlow<List<UserPlaylistDto>> = _playlists.asStateFlow()

    private val _saved = MutableStateFlow<List<UserPlaylistDto>>(emptyList())

    /** Other people's playlists saved to the collection: played and downloaded, never edited. */
    val saved: StateFlow<List<UserPlaylistDto>> = _saved.asStateFlow()

    /** Serializes server refreshes and edits, so a refresh never overwrites a list mid-edit. */
    private val mutex = Mutex()

    private val pendingMutex = Mutex()
    private val fetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlightTracks = ConcurrentHashMap<String, Deferred<List<TrackDetailsDto>>>()
    private val _pendingAdds = MutableStateFlow<List<PendingPlaylistAdd>>(emptyList())

    /** Tracks added to playlists without a connection, still to go to the server. */
    val pendingAdds: StateFlow<List<PendingPlaylistAdd>> = _pendingAdds.asStateFlow()
    private var loadedFolder: String? = null

    internal fun activeSession(): AccountSession? =
        libraryRepository.session()?.takeIf { it.folder == authRepository.getActiveAccount()?.folderName }

    internal fun canQueue(error: Exception): Boolean = error is IOException || (error is HttpException && retryLater(error))

    private fun session(): AccountSession = activeSession() ?: throw CancellationException("No active account")

    private suspend inline fun <T> edit(
        login: AccountSession = session(),
        action: (AccountSession) -> T
    ): T = mutex.withLock {
        login.checkCurrent()
        try {
            action(login)
        } finally {
            login.checkCurrent()
        }
    }

    suspend fun loadCached() {
        val login = libraryRepository.session() ?: return
        val folder = login.folder
        if (loadedFolder == folder) return
        val own = cacheManager.loadUserPlaylists(folder)
        val saved = cacheManager.loadSavedPlaylists(folder)
        val pending = loadPending(folder) ?: return
        if (!login.current() || loadedFolder == folder) return
        _playlists.value = own
        _saved.value = saved
        _pendingAdds.value = pending
        loadedFolder = folder
    }

    /**
     * Both lists from the server; one failing keeps its last copy and does not stop the other.
     * @return true when the user's own list was updated from the server.
     */
    suspend fun refresh(): Boolean = edit { login ->
        val folder = login.folder
        val own = try {
            val list = api.getUserPlaylists(login.uid, login).result.orEmpty()
                .filter { it.kindString.isNotEmpty() && it.kindString != LIKED_KIND }
            if (!login.current()) return false // account switched meanwhile
            if (list != _playlists.value || loadedFolder != folder) {
                _playlists.value = list
                cacheManager.saveUserPlaylists(folder, list)
            }
            loadedFolder = folder
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Playlists refresh failed", e)
            false
        }
        try {
            val saved = api.getLikedPlaylists(login.uid, login).result.orEmpty()
                .mapNotNull { it.playlist?.takeIf { p -> p.kindString.isNotEmpty() && p.ownerUid != null }?.copy(tracks = emptyList()) }
                .distinctBy { savedKey(it) }
            if (login.current() && saved != _saved.value) {
                _saved.value = saved
                cacheManager.saveSavedPlaylists(folder, saved)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Saved playlists not refreshed", e)
        }
        own
    }

    /** The playlist is the user's own: it can be renamed, reordered, deleted, added to. */
    fun isOwn(playlist: UserPlaylistDto): Boolean =
        playlist.ownerUid == null || _saved.value.none { it.ownerUid == playlist.ownerUid && it.kindString == playlist.kindString }

    /**
     * Where a playlist's tracks are cached: under its number for the user's own, as before; under the owner
     * and the number for a saved one, since numbers repeat from owner to owner.
     */
    private fun cacheKind(playlist: UserPlaylistDto): String =
        if (isOwn(playlist)) playlist.kindString else savedKey(playlist)

    /**
     * Tracks in playlist order. When the server fails, the copy saved last, even of an older revision;
     * throws only when nothing was ever saved for this playlist.
     */
    suspend fun tracks(playlist: UserPlaylistDto): List<TrackDetailsDto> {
        val origin = activeSession() ?: return emptyList()
        val kind = cacheKind(playlist)
        val cached = cacheManager.loadPlaylistTracks(origin.folder, kind, playlist.revision)
        origin.checkCurrent()
        if (cached.isNotEmpty()) return cached
        val owner = playlist.ownerUid ?: libraryRepository.resolveUid(origin)
        val login = if (playlist.ownerUid == null) origin.resolved(owner) else origin
        val folder = login.folder

        val key = "$folder|$kind"
        val existing = inFlightTracks[key]
        val deferred = existing ?: fetchScope.async {
            try {
                val full = api.getUserPlaylist(owner, playlist.kindString, login).result ?: return@async emptyList()
                login.checkCurrent()
                val tracks = resolveTracks(folder, full, kind)
                if (tracks.isNotEmpty()) cacheManager.savePlaylistTracks(folder, kind, full.revision, tracks)
                tracks
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val last = cacheManager.loadLastPlaylistTracks(folder, kind)
                if (last.isEmpty()) throw e
                Log.w(TAG, "Playlist $kind failed, showing the copy saved last", e)
                last
            } finally {
                inFlightTracks.remove(key)
            }
        }.let { created ->
            inFlightTracks.putIfAbsent(key, created)?.also { created.cancel() } ?: created
        }
        return deferred.await().also { login.checkCurrent() }
    }

    /** Track metadata of a playlist fetched with its track list: cached for that revision, else embedded + fetched. */
    private suspend fun resolveTracks(folder: String, full: UserPlaylistDto, kind: String = full.kindString): List<TrackDetailsDto> {
        cacheManager.loadPlaylistTracks(folder, kind, full.revision).takeIf { it.isNotEmpty() }?.let { return it }
        val ids = full.tracks.mapNotNull { it.trackId }.distinct()
        val embedded = full.tracks.mapNotNull { it.track }.associateBy { it.idString }
        val fetched = libraryRepository.fetchMetadata(ids.filter { it !in embedded }).associateBy { it.idString }
        return ids.mapNotNull { embedded[it] ?: fetched[it] }
    }

    // region Editing. Each call needs the network and throws on failure; the cache changes only on success.

    suspend fun create(title: String, login: AccountSession = session()): UserPlaylistDto = edit(login) {
        val created = api.createPlaylist(login.uid, title.trim(), session = login).result
            ?: error("Empty create response")
        if (login.current()) {
            publish(login, listOf(created.copy(tracks = emptyList())) + _playlists.value)
        }
        created
    }

    suspend fun rename(playlist: UserPlaylistDto, title: String): Unit = edit { login ->
        val folder = login.folder
        val kind = playlist.kindString
        val renamed = api.renamePlaylist(login.uid, kind, title.trim(), login).result
        if (!login.current()) return@edit
        val current = _playlists.value.firstOrNull { it.kindString == kind } ?: playlist
        val updated = current.copy(
            title = renamed?.title ?: title.trim(),
            revision = renamed?.revision?.takeIf { it > 0 } ?: current.revision
        )
        if (updated.revision != current.revision) {
            // Same tracks under the new revision, so the playlist still opens without network
            cacheManager.loadPlaylistTracks(folder, kind, current.revision).takeIf { it.isNotEmpty() }
                ?.let { cacheManager.savePlaylistTracks(folder, kind, updated.revision, it) }
        }
        replace(login, updated)
    }

    suspend fun delete(playlist: UserPlaylistDto): Unit = edit { login ->
        val folder = login.folder
        val kind = playlist.kindString
        api.deletePlaylist(login.uid, kind, login)
        if (!login.current()) return@edit
        publish(login, _playlists.value.filterNot { it.kindString == kind })
        cacheManager.deletePlaylistTracks(folder, kind)
    }

    /** Adds [track] to the top of [playlist], like the official app. */
    suspend fun addTrack(playlist: UserPlaylistDto, track: TrackDetailsDto, login: AccountSession = session()): AddTrackResult =
        insert(login, playlist.kindString, track)

    private suspend fun insert(login: AccountSession, kind: String, track: TrackDetailsDto): AddTrackResult = edit(login) {
        val folder = login.folder
        val uid = login.uid
        val fresh = api.getUserPlaylist(uid, kind, login).result ?: throw IOException("Missing playlist")
        login.checkCurrent()
        val wrongOwner = uid != "me" && fresh.ownerUid != null && fresh.ownerUid != uid
        if (fresh.kindString != kind || wrongOwner) {
            throw IOException("Unexpected playlist")
        }
        if (fresh.tracks.any { it.trackId == track.idString }) return@edit AddTrackResult.ALREADY_THERE
        if (fresh.trackCount > fresh.tracks.size || fresh.tracks.any { it.trackId == null }) {
            throw IOException("Incomplete playlist")
        }
        val albumId = track.albumId
            ?: libraryRepository.fetchMetadata(listOf(track.idString)).firstOrNull()?.albumId
            ?: throw IOException("Missing album metadata")
        val before = resolveTracks(folder, fresh)
        login.checkCurrent()
        val diff = PlaylistDiff.insert(0, track.idString, albumId)
        val response = api.changePlaylist(uid, kind, diff, fresh.revision, login)
        login.checkCurrent()
        if (response.error?.name == "wrong-revision") throw IOException("Playlist changed")
        if (response.error != null) throw PlaylistRefused()
        val changed = response.result ?: throw IOException("Missing playlist edit response")
        applyTrackChange(login, fresh, changed, listOf(track) + before)
        AddTrackResult.ADDED
    }

    suspend fun playlistsWith(trackId: String): Set<String> {
        val login = activeSession() ?: return emptySet()
        val folder = login.folder
        val saved = _playlists.value.filter { playlist ->
            cacheManager.loadPlaylistTracks(folder, playlist.kindString, playlist.revision).any { it.idString == trackId }
        }.map { it.kindString }
        if (!login.current()) return emptySet()
        return (saved + _pendingAdds.value.filter { it.trackId == trackId }.map { it.kind }).toSet()
    }

    /** Keeps [track] for [playlist] until the connection is back: [flushPendingAdds] sends it. */
    suspend fun queueAdd(
        playlist: UserPlaylistDto,
        track: TrackDetailsDto,
        login: AccountSession = session()
    ): Boolean = pendingMutex.withLock {
        if (!login.current()) return@withLock false
        val pending = loadPending(login.folder) ?: return@withLock false
        val queue = PendingPlaylistAdds.add(pending, PendingPlaylistAdd(playlist.kindString, track))
        savePending(login, queue)
    }

    private suspend fun savePending(login: AccountSession, queue: List<PendingPlaylistAdd>): Boolean {
        if (!cacheManager.savePendingPlaylistAdds(login.folder, queue.map(PendingPlaylistAdds::save), login::current)) return false
        if (!login.current()) return false
        _pendingAdds.value = queue
        return true
    }

    suspend fun flushPendingAdds(afterRefresh: Boolean = false) {
        val login = libraryRepository.session() ?: return
        pendingMutex.withLock {
            if (!login.current()) return
            val queue = loadPending(login.folder) ?: return
            if (queue.isEmpty()) return
            loadCached()
            if (_playlists.value.isEmpty() && !afterRefresh) return
            var left = queue
            for (add in queue) {
                if (!login.current()) break
                try {
                    // A partial local list says nothing about whether this playlist still exists.
                    insert(login, add.kind, add.track)
                } catch (_: IOException) {
                    break
                } catch (e: HttpException) {
                    if (retryLater(e)) continue
                } catch (e: CancellationException) {
                    // The network observer outlives a login. Only abandon this pass on a switch.
                    currentCoroutineContext().ensureActive()
                    if (login.current()) throw e
                    return
                } catch (_: PlaylistRefused) {
                    // Explicit application rejection. An ambiguous response is retried after a fresh read.
                    if (!login.current()) break
                } catch (_: IllegalArgumentException) {
                    break
                }
                left = left - add
                if (!savePending(login, left)) break
            }
        }
    }

    /** Null means unreadable. Never replace an unavailable queue with an empty list. */
    private suspend fun loadPending(folder: String): List<PendingPlaylistAdd>? = try {
        cacheManager.loadPendingPlaylistAdds(folder).map {
            PendingPlaylistAdds.parse(it) ?: throw IOException("Invalid playlist action")
        }
    } catch (_: IOException) {
        Log.w(TAG, "Saved playlist additions unavailable")
        null
    }

    suspend fun removeTrack(playlist: UserPlaylistDto, trackId: String): Unit = edit { login ->
        val folder = login.folder
        val uid = login.uid
        val kind = playlist.kindString
        val fresh = api.getUserPlaylist(uid, kind, login).result ?: error("Empty playlist response")
        val positions = fresh.tracks.indices.filter { fresh.tracks[it].trackId == trackId }
        val after = resolveTracks(folder, fresh).filterNot { it.idString == trackId }
        val changed = if (positions.isEmpty()) null // already gone on the server
        else api.changePlaylist(uid, kind, PlaylistDiff.delete(positions), fresh.revision, login).result
        if (login.current()) applyTrackChange(login, fresh, changed, after)
    }

    /**
     * Puts the playlist's tracks in [newOrder]. [shownOrder] is the order the user started from: if the
     * playlist changed elsewhere meanwhile, nothing is saved and [PlaylistChangedException] is thrown.
     */
    suspend fun reorder(playlist: UserPlaylistDto, shownOrder: List<String>, newOrder: List<String>): Unit = edit { login ->
        require(newOrder.sorted() == shownOrder.sorted()) { "A new order must keep the same tracks" }
        val folder = login.folder
        val uid = login.uid
        val kind = playlist.kindString
        val fresh = api.getUserPlaylist(uid, kind, login).result ?: error("Empty playlist response")
        val freshIds = fresh.tracks.mapNotNull { it.trackId }
        if (freshIds.distinct() != shownOrder) throw PlaylistChangedException()
        // A track added twice keeps its copies together
        val target = newOrder.flatMap { id -> List(freshIds.count { it == id }) { id } }
        val albums = fresh.tracks.associate { it.trackId to it.albumIdString }
        val missing = albums.filterValues { it == null }.keys.filterNotNull()
        val fetchedAlbums = if (missing.isEmpty()) emptyMap()
        else libraryRepository.fetchMetadata(missing).associate { it.idString to it.albumId }
        val diff = PlaylistDiff.reorder(freshIds, target) { id ->
            albums[id] ?: fetchedAlbums[id] ?: error("No album for track $id")
        }
        if (diff.isEmpty()) return@edit
        val byId = resolveTracks(folder, fresh).associateBy { it.idString }
        val changed = api.changePlaylist(uid, kind, diff, fresh.revision, login).result
        if (login.current()) applyTrackChange(login, fresh, changed, newOrder.mapNotNull { byId[it] })
    }

    suspend fun setPublic(playlist: UserPlaylistDto, public: Boolean): Unit = edit { login ->
        val folder = login.folder
        val kind = playlist.kindString
        val updated = api.setPlaylistVisibility(login.uid, kind, if (public) "public" else "private", login).result
        if (!login.current()) return@edit
        val current = _playlists.value.firstOrNull { it.kindString == kind } ?: playlist
        val revision = updated?.revision?.takeIf { it > 0 } ?: current.revision
        if (revision != current.revision) {
            cacheManager.loadPlaylistTracks(folder, kind, current.revision).takeIf { it.isNotEmpty() }
                ?.let { cacheManager.savePlaylistTracks(folder, kind, revision, it) }
        }
        replace(login, current.copy(visibility = if (public) "public" else "private", revision = revision))
    }

    /** Stores the edited track list under the new revision and updates the playlist entry. */
    private suspend fun applyTrackChange(login: AccountSession, fresh: UserPlaylistDto, changed: UserPlaylistDto?, tracks: List<TrackDetailsDto>) {
        val folder = login.folder
        val kind = fresh.kindString
        val revision = changed?.revision?.takeIf { it > 0 } ?: fresh.revision
        val current = _playlists.value.firstOrNull { it.kindString == kind } ?: fresh
        val updated = current.copy(
            revision = revision,
            trackCount = tracks.size,
            cover = changed?.cover ?: current.cover,
            tracks = emptyList()
        )
        if (tracks.isEmpty()) cacheManager.deletePlaylistTracks(folder, kind)
        else cacheManager.savePlaylistTracks(folder, kind, revision, tracks)
        replace(login, updated)
    }

    private suspend fun replace(login: AccountSession, playlist: UserPlaylistDto) {
        val list = _playlists.value
        val kind = playlist.kindString
        publish(login, if (list.any { it.kindString == kind }) list.map { if (it.kindString == kind) playlist else it } else listOf(playlist) + list)
    }

    private suspend fun publish(login: AccountSession, list: List<UserPlaylistDto>) {
        login.checkCurrent()
        val folder = login.folder
        _playlists.value = list
        loadedFolder = folder
        cacheManager.saveUserPlaylists(folder, list)
    }

    // endregion

    fun resetForAccountChange() {
        inFlightTracks.values.forEach { it.cancel() }
        inFlightTracks.clear()
        loadedFolder = null
        _playlists.value = emptyList()
        _saved.value = emptyList()
        _pendingAdds.value = emptyList()
    }

    private class PlaylistRefused : Exception()

    enum class AddTrackResult { ADDED, ALREADY_THERE }

    /** The playlist changed on another device while the user was editing it. */
    class PlaylistChangedException : Exception("Playlist changed elsewhere")

    companion object {
        internal fun retryLater(error: HttpException): Boolean = when (error.code()) {
            400 -> try {
                error.response()?.errorBody()?.use { it.string().contains("wrong-revision") } == true
            } catch (_: IOException) {
                true
            }
            403, 404, 410, 422 -> false
            else -> true
        }

        private const val TAG = "UserPlaylists"
        /** "Liked" is shown separately as the library itself. */
        private const val LIKED_KIND = "3"

        /** A saved playlist's own name: the owner and the number. */
        fun savedKey(playlist: UserPlaylistDto): String = "${playlist.ownerUid}:${playlist.kindString}"

        /** The same playlist: the same number of the same owner (an owner unknown in an old cache matches any). */
        fun sameAs(a: UserPlaylistDto, b: UserPlaylistDto): Boolean =
            a.kindString == b.kindString && (a.ownerUid == null || b.ownerUid == null || a.ownerUid == b.ownerUid)
    }
}
