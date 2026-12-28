package com.korenskoy.yandexmusic.data.repository

import android.util.Log
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.GenreDto
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import retrofit2.HttpException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Liked artists in the user's collection (#12, #14): supports single artist heart toggles
 * on the artist page and batch sync from the taste refinement settings page.
 */
@Singleton
class LikedArtistsRepository @Inject constructor(
    private val api: YandexMusicApi,
    private val authRepository: AuthRepository,
    private val libraryRepository: LibraryRepository,
    private val cacheManager: PlaylistCacheManager,
    private val json: Json
) {
    private val _artists = MutableStateFlow<List<ArtistDto>>(emptyList())
    val artists: StateFlow<List<ArtistDto>> = _artists.asStateFlow()

    private val _likedIds = MutableStateFlow<Set<String>>(emptySet())
    val likedIds: StateFlow<Set<String>> = _likedIds.asStateFlow()

    private var server: List<ArtistDto> = emptyList()
    private val pending = ConcurrentHashMap<String, Pending>()
    private val mutex = Mutex()
    private var loadedFolder: String? = null

    private val activeFolder: String
        get() = authRepository.getActiveAccount()?.folderName ?: "default"

    suspend fun loadCached() = mutex.withLock {
        val folder = activeFolder
        if (loadedFolder == folder) return@withLock
        val login = libraryRepository.session()
        val saved = cacheManager.loadLikedArtists(folder)
        if (activeFolder != folder || login?.current() == false) return@withLock
        server = saved
        loadedFolder = folder
        show()
    }

    suspend fun refresh(): Boolean = mutex.withLock {
        val folder = activeFolder
        try {
            val login = libraryRepository.session() ?: return@withLock false
            val uid = libraryRepository.resolveUid(login)
            val response = api.getLikedArtistsRaw(uid, withTimestamps = true)
            if (response.error != null) return@withLock false
            val fresh = parseLikedArtists(response.result) ?: return@withLock false
            if (activeFolder != folder || !login.current()) return@withLock false
            if (loadedFolder == folder && fresh == server) return@withLock true
            publish(folder, fresh)
            true
        } catch (e: IOException) {
            notRefreshed(e)
        } catch (e: HttpException) {
            notRefreshed(e)
        } catch (e: SerializationException) {
            notRefreshed(e)
        }
    }

    suspend fun setLiked(artist: ArtistDto, liked: Boolean): Boolean {
        val id = artist.idString ?: return false
        val folder = activeFolder
        pending[id] = Pending(artist, liked)
        show()
        var confirmed = false
        try {
            val uid = libraryRepository.resolveUid()
            if (liked) api.likeArtists(uid, id) else api.unlikeArtists(uid, id)
            confirmed = true
            mutex.withLock {
                pending.remove(id)
                if (activeFolder == folder) {
                    val next = if (liked) {
                        listOf(artist) + server.filterNot { it.idString == id }
                    } else {
                        server.filterNot { it.idString == id }
                    }
                    publish(folder, next)
                }
            }
            return true
        } catch (e: IOException) {
            Log.w(TAG, "Artist like failed", e)
            return false
        } catch (e: HttpException) {
            Log.w(TAG, "Artist like HTTP failed", e)
            return false
        } finally {
            if (!confirmed) {
                pending.remove(id)
                show()
            }
        }
    }

    suspend fun toggle(artist: ArtistDto): Boolean {
        val id = artist.idString ?: return false
        val targetLiked = id !in _likedIds.value
        return setLiked(artist, targetLiked)
    }

    /** Batch-syncs added and removed artists from the taste refinement page. */
    suspend fun syncBatch(toAdd: List<ArtistDto>, toRemoveIds: Set<String>): Boolean = mutex.withLock {
        val folder = activeFolder
        val uid = runCatching { libraryRepository.resolveUid() }.getOrNull() ?: return@withLock false
        val addIds = toAdd.mapNotNull { it.idString }.distinct()
        val removeIds = toRemoveIds.filter { it.isNotBlank() }.distinct()
        if (addIds.isEmpty() && removeIds.isEmpty()) return@withLock true
        return@withLock runCatching {
            if (addIds.isNotEmpty()) api.likeArtists(uid, addIds.joinToString(","))
            if (removeIds.isNotEmpty()) api.unlikeArtists(uid, removeIds.joinToString(","))
            val updated = (toAdd + server.filter { it.idString !in removeIds && it.idString !in addIds })
                .filter { it.idString != null }
                .distinctBy { it.idString }
            if (activeFolder == folder) publish(folder, updated)
            true
        }.getOrElse { error ->
            if (error is kotlinx.coroutines.CancellationException) throw error
            Log.w(TAG, "Batch artist sync failed", error)
            false
        }
    }

    suspend fun getGenres(): List<GenreDto> =
        runCatching { api.getGenres().result.orEmpty() }.getOrDefault(emptyList())

    suspend fun getSimilarArtists(artistId: String): List<ArtistDto> =
        runCatching { api.getSimilarArtists(artistId).result?.similarArtists.orEmpty() }.getOrDefault(emptyList())

    fun resetForAccountChange() {
        loadedFolder = null
        server = emptyList()
        pending.clear()
        _artists.value = emptyList()
        _likedIds.value = emptySet()
    }

    // Only a valid empty array means the last heart was removed. A failed or partial
    // response must never replace a usable collection with a shorter one.
    private fun parseLikedArtists(element: JsonElement?): List<ArtistDto>? {
        val array = element as? JsonArray ?: return null
        return array.map { item ->
            val obj = item as? JsonObject ?: return null
            val artist = json.decodeFromJsonElement(ArtistDto.serializer(), obj["artist"] ?: obj)
            if (artist.idString.isNullOrBlank()) return null
            artist
        }.distinctBy { it.idString }
    }

    private suspend fun publish(folder: String, list: List<ArtistDto>) {
        server = list
        loadedFolder = folder
        show()
        cacheManager.saveLikedArtists(folder, list)
    }

    private fun show() {
        val merged = overlay(server, pending.values.toList())
        _artists.value = merged
        _likedIds.value = merged.mapNotNullTo(mutableSetOf()) { it.idString }
    }

    private fun notRefreshed(e: Exception): Boolean {
        Log.w(TAG, "Liked artists not refreshed", e)
        return false
    }

    data class Pending(val artist: ArtistDto, val liked: Boolean)

    companion object {
        private const val TAG = "LikedArtists"

        fun overlay(server: List<ArtistDto>, pending: List<Pending>): List<ArtistDto> {
            if (pending.isEmpty()) return server
            val removed = pending.filter { !it.liked }.mapNotNullTo(mutableSetOf()) { it.artist.idString }
            val added = pending.filter { it.liked }.map { it.artist }
            val addedIds = added.mapNotNullTo(mutableSetOf()) { it.idString }
            return added + server.filter { it.idString !in removed && it.idString !in addedIds }
        }
    }
}
