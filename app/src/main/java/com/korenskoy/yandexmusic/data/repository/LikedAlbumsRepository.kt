package com.korenskoy.yandexmusic.data.repository

import android.util.Log
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.dto.AlbumDto
import com.korenskoy.yandexmusic.data.dto.AlbumKind
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import kotlinx.serialization.SerializationException
import retrofit2.HttpException
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Albums in the user's collection: marked in the official app, or with the heart on an album page here.
 * A refresh first asks only for the ids (a few bytes an album); the albums themselves are fetched again only
 * when that list changed, so a refresh every few minutes costs next to nothing.
 */
@Singleton
class LikedAlbumsRepository @Inject constructor(
    private val api: YandexMusicApi,
    private val authRepository: AuthRepository,
    private val libraryRepository: LibraryRepository,
    private val cacheManager: PlaylistCacheManager
) {
    private val _albums = MutableStateFlow<List<AlbumDto>>(emptyList())

    /** Newest first, as in the official app; a heart pressed here shows at once. */
    val albums: StateFlow<List<AlbumDto>> = _albums.asStateFlow()

    /** What the server said last (with the hearts it confirmed); [albums] is this plus the unconfirmed ones. */
    private var server: List<AlbumDto> = emptyList()
    // A successful explicit book or podcast like may be absent from the music-only album feed.
    private var unlisted: List<AlbumDto> = emptyList()
    private val pending = ConcurrentHashMap<String, Pending>()
    private val mutex = Mutex()
    private var loadedFolder: String? = null

    private val activeFolder: String
        get() = authRepository.getActiveAccount()?.folderName ?: "default"

    /** Shows the cached list instantly; reloads only for a new account. */
    suspend fun loadCached() = mutex.withLock {
        val folder = activeFolder
        if (loadedFolder == folder) return@withLock
        val cached = cacheManager.loadLikedAlbums(folder)
        val local = cacheManager.unlistedSpokenAlbums(folder) ?: cached.filter { it.kind != AlbumKind.MUSIC }
        if (activeFolder != folder) return@withLock
        loadedFolder = folder
        unlisted = local
        server = (local + cached).distinctBy { it.idString }
        show()
    }

    /** @return true when the list changed. A failure keeps what is shown. */
    suspend fun refresh(): Boolean {
        loadCached()
        return refreshLoaded()
    }

    private suspend fun refreshLoaded(): Boolean = mutex.withLock {
        val folder = activeFolder
        try {
            val uid = libraryRepository.resolveUid()
            val ids = api.getLikedAlbums(uid, rich = false).result?.mapNotNull { it.idString } ?: return false
            if (activeFolder != folder) return false
            if (loadedFolder != folder) return false
            val remoteIds = ids.toHashSet()
            val localIds = unlisted.mapNotNullTo(hashSetOf()) { it.idString }
            val listed = server.filterNot { it.idString in localIds }
            if (!changed(ids, listed) && (ids.isEmpty() || cacheManager.hasAlbumKinds(folder))) return false
            val previous = server.associateBy { it.idString }
            val rich = if (ids.isEmpty()) emptyList() else api.getLikedAlbums(uid, rich = true).result ?: return false
            val details = rich.mapNotNull { it.album }.associateBy { it.idString }
            val fresh = ids.distinct().mapNotNull { id ->
                val old = previous[id]
                val item = details[id] ?: return@mapNotNull old
                if (old != null && old.kind != AlbumKind.MUSIC && item.kind == AlbumKind.MUSIC) old
                else item.copy(volumes = emptyList())
            }
            if (activeFolder != folder) return false
            // Once listed, subsequent removals from the account are authoritative.
            unlisted = unlisted.filterNot { it.idString in remoteIds }
            publish(folder, unlisted + fresh)
            cacheManager.markAlbumKindsCurrent(folder)
            true
        } catch (e: IOException) {
            notRefreshed(e)
        } catch (e: HttpException) {
            notRefreshed(e)
        } catch (e: SerializationException) {
            notRefreshed(e)
        }
    }

    private fun notRefreshed(e: Exception): Boolean {
        Log.w(TAG, "Albums not refreshed", e)
        return false
    }

    /** A cold-start notification can be the first UI to request a heart. */
    suspend fun toggle(album: AlbumDto) {
        val folder = activeFolder
        if (loadedFolder != folder) loadCached()
        if (activeFolder == folder) {
            setLiked(album, albums.value.none { it.idString == album.idString })
        }
    }

    /**
     * Adds [album] to the collection or takes it out. Shown at once; throws when the server refused, and the
     * screen goes back to what it was.
     */
    suspend fun setLiked(album: AlbumDto, liked: Boolean) {
        val id = album.idString ?: return
        val folder = activeFolder
        val bare = album.copy(volumes = emptyList())
        val change = Pending(bare, liked)
        if (pending.putIfAbsent(id, change) != null) return
        show()
        var confirmed = false
        try {
            val uid = libraryRepository.resolveUid()
            if (activeFolder != folder) return
            val response = if (liked) api.likeAlbum(uid, id) else api.unlikeAlbum(uid, id)
            if (response.error != null || response.result == null) throw IOException("Album reaction refused")
            mutex.withLock {
                if (activeFolder == folder && pending.remove(id, change)) {
                    confirmed = true
                    if (!liked) unlisted = unlisted.filterNot { it.idString == id }
                    else if (bare.kind != AlbumKind.MUSIC) {
                        unlisted = listOf(bare) + unlisted.filterNot { it.idString == id }
                    }
                    publish(folder, if (liked) listOf(bare) + server.filterNot { it.idString == id } else server.filterNot { it.idString == id })
                }
            }
        } finally {
            // Refused, failed or cancelled: the heart goes back, and the error reaches the caller
            if (!confirmed && pending.remove(id, change)) {
                show()
            }
        }
    }

    fun resetForAccountChange() {
        loadedFolder = null
        server = emptyList()
        unlisted = emptyList()
        pending.clear()
        _albums.value = emptyList()
    }

    private suspend fun publish(folder: String, list: List<AlbumDto>) {
        server = list
        loadedFolder = folder
        show()
        cacheManager.saveLikedAlbums(folder, list, unlisted)
    }

    private fun show() {
        _albums.value = overlay(server, pending.values.toList())
    }

    /** A heart pressed and not yet confirmed by the server. */
    class Pending(val album: AlbumDto, val liked: Boolean)

    companion object {
        private const val TAG = "LikedAlbums"

        /** The ids the server gave differ from the albums known: the albums are fetched again. Pure. */
        fun changed(serverIds: List<String>, known: List<AlbumDto>): Boolean = serverIds != known.mapNotNull { it.idString }

        /** The server's list with the unconfirmed hearts applied: a new one on top, a removed one gone. Pure. */
        fun overlay(server: List<AlbumDto>, pending: List<Pending>): List<AlbumDto> {
            if (pending.isEmpty()) return server
            val removed = pending.filter { !it.liked }.mapNotNullTo(mutableSetOf()) { it.album.idString }
            val added = pending.filter { it.liked }.map { it.album }
            val addedIds = added.mapNotNullTo(mutableSetOf()) { it.idString }
            return added + server.filter { it.idString !in removed && it.idString !in addedIds }
        }
    }
}
