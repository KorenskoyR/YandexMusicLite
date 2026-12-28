package com.korenskoy.yandexmusic.data.repository

import android.util.Log
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.dto.AlbumDto
import com.korenskoy.yandexmusic.data.dto.AlbumKind
import com.korenskoy.yandexmusic.data.history.SpokenShelf
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.domain.repository.AccountSession
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
    private val cacheManager: PlaylistCacheManager,
    internal val listeningSync: com.korenskoy.yandexmusic.data.history.ListeningSync? = null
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

    private fun AccountSession.ownsFolder() = current() && folder == activeFolder

    /** Shows the cached list instantly; reloads only for a new account. */
    suspend fun loadCached() = mutex.withLock {
        val folder = activeFolder
        if (loadedFolder == folder) return@withLock
        val login = libraryRepository.session()
        val cached = cacheManager.loadLikedAlbums(folder)
        val local = cacheManager.unlistedSpokenAlbums(folder) ?: cached.filter { it.kind != AlbumKind.MUSIC }
        if (activeFolder != folder || login?.current() == false) return@withLock
        loadedFolder = folder
        unlisted = local
        server = (local + cached).distinctBy { it.idString }
        show()
    }

    /** @return true when the list changed. A failure keeps what is shown. */
    suspend fun refresh(): Boolean {
        val login = libraryRepository.session() ?: return false
        loadCached()
        return refreshLoaded(login)
    }

    private suspend fun refreshLoaded(login: AccountSession): Boolean = mutex.withLock {
        if (!login.current()) return false
        try {
            val uid = libraryRepository.resolveUid(login)
            val owner = login.resolved(uid)
            val folder = owner.folder
            if (loadedFolder != folder || !owner.ownsFolder()) return false
            val light = api.getLikedAlbums(uid, rich = false, session = owner)
            if (light.error != null || !owner.ownsFolder()) return false
            val ids = light.result?.map { it.idString?.takeIf(String::isNotBlank) ?: return false }?.distinct()
                ?: return false
            val remoteIds = ids.toHashSet()
            val localIds = unlisted.mapNotNullTo(hashSetOf()) { it.idString }
            val listed = server.filterNot { it.idString in localIds }
            val shelf = listeningSync?.shelf(uid)
            if (!owner.ownsFolder() || loadedFolder != folder) return false
            val fetchDetails = changed(ids, listed) || (ids.isNotEmpty() && !cacheManager.hasAlbumKinds(folder))
            val details = if (fetchDetails && ids.isNotEmpty()) {
                val rich = api.getLikedAlbums(uid, rich = true, session = owner)
                if (rich.error != null) return false
                rich.result?.mapNotNull { it.album }?.associateBy { it.idString } ?: return false
            } else {
                emptyMap()
            }
            if (!owner.ownsFolder() || loadedFolder != folder) return false
            val previous = server.associateBy { it.idString }
            // An ID can be in both responses. Keep the album feed's order, but use the shelf
            // to classify that row even when rich=true omitted its details or was not needed.
            val fromShelf = shelf?.albums.orEmpty().associateBy { it.idString }
            val fresh = ids.mapNotNull { id ->
                combineAlbum(details[id], fromShelf[id], previous[id])
            }
            val extras = additionalSpokenAlbums(shelf, remoteIds)
            if (!fetchDetails && extras == unlisted && fresh == listed) return false
            unlisted = extras
            publish(folder, unlisted + fresh)
            if (fetchDetails && owner.ownsFolder()) cacheManager.markAlbumKindsCurrent(folder)
            true
        } catch (e: IOException) {
            notRefreshed(e)
        } catch (e: HttpException) {
            notRefreshed(e)
        } catch (e: SerializationException) {
            notRefreshed(e)
        }
    }

    private fun additionalSpokenAlbums(shelf: SpokenShelf?, listedIds: Set<String>): List<AlbumDto> {
        // A book or podcast may move from both feeds to the shelf alone. An unavailable
        // shelf is not confirmation of a remote unlike. A complete one is authoritative.
        val known = when {
            listeningSync == null -> unlisted
            shelf?.complete == true -> shelf.albums
            else -> shelf?.albums.orEmpty() + server.filter { it.kind != AlbumKind.MUSIC }
        }
        return known.filterNot { it.idString in listedIds }.distinctBy { it.idString }
    }

    private fun combineAlbum(rich: AlbumDto?, shelf: AlbumDto?, previous: AlbumDto?): AlbumDto? {
        val item = rich ?: previous ?: return shelf
        if (shelf != null && (item.kind == AlbumKind.MUSIC || shelf.kind == AlbumKind.BOOK)) {
            return item.copy(
                title = item.title ?: shelf.title,
                coverUri = item.coverUri ?: shelf.coverUri,
                artists = item.artists.ifEmpty { shelf.artists },
                type = shelf.type, metaType = shelf.metaType, volumes = emptyList()
            )
        }
        if (item.kind == AlbumKind.MUSIC && previous != null && previous.kind != AlbumKind.MUSIC) return previous
        return item.copy(volumes = emptyList())
    }

    private fun notRefreshed(e: Exception): Boolean {
        Log.w(TAG, "Albums not refreshed", e)
        return false
    }

    /** A cold-start notification can be the first UI to request a heart. */
    suspend fun toggle(album: AlbumDto) {
        val login = libraryRepository.session() ?: throw IOException("No account for an album reaction")
        if (loadedFolder != login.folder) loadCached()
        login.checkCurrent()
        setLiked(album, albums.value.none { it.idString == album.idString }, login)
    }

    /**
     * Adds [album] to the collection or takes it out. Shown at once; throws when the server refused, and the
     * screen goes back to what it was.
     */
    suspend fun setLiked(album: AlbumDto, liked: Boolean) {
        val login = libraryRepository.session() ?: throw IOException("No account for an album reaction")
        setLiked(album, liked, login)
    }

    private suspend fun setLiked(album: AlbumDto, liked: Boolean, login: AccountSession) {
        val id = album.idString ?: return
        val folder = login.folder
        val bare = album.copy(volumes = emptyList())
        val change = Pending(bare, liked)
        if (pending.putIfAbsent(id, change) != null) return
        show()
        var confirmed = false
        try {
            val uid = libraryRepository.resolveUid(login)
            val owner = login.resolved(uid)
            if (owner.folder != folder || !owner.ownsFolder()) return
            val response = if (liked) api.likeAlbum(uid, id, owner) else api.unlikeAlbum(uid, id, owner)
            if (response.error != null || response.result.refused()) throw IOException("Album reaction refused")
            mutex.withLock {
                owner.checkCurrent()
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

    private fun JsonElement?.refused(): Boolean = when (this) {
        null, JsonNull -> true
        is JsonPrimitive -> content.isBlank() || content == "false"
        is JsonObject -> get("error")?.let { it != JsonNull } == true || (get("success") as? JsonPrimitive)?.content == "false"
        else -> false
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
