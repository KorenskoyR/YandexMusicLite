package com.korenskoy.yandexmusic.data.cache

import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import com.korenskoy.yandexmusic.data.dto.AlbumDto
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.dto.UserPlaylistDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Offline copy of the user's lists — likes, playlists, the wave queue, history — and the shared charts,
 * in Room ([CacheDatabase]). Each track's metadata is stored once; a list is rewritten in a single
 * transaction. Lists are per account folder, so accounts never see each other's data.
 *
 * Until 1.6 this was JSON files under `cacheDir/playlists`; they are imported once and removed.
 */
@Singleton
class PlaylistCacheManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val json: Json
) {
    private val database by lazy { CacheDatabase.get(context) }
    private val legacyRoot = File(context.cacheDir, "playlists")
    private val importMutex = Mutex()
    @Volatile
    private var legacyImported = false

    fun sanitizeUserFolder(name: String): String {
        val sanitized = name.replace(Regex("[^a-zA-Z0-9а-яА-Я_-]"), "_").trim('_')
        return sanitized.ifBlank { "default" }.take(50)
    }

    // --- Per-user lists ---

    suspend fun saveLikedTracks(userFolder: String, tracks: List<TrackDetailsDto>) =
        saveList(sanitizeUserFolder(userFolder), LIKED, tracks)

    suspend fun addLikedTrack(userFolder: String, track: TrackDetailsDto): Boolean {
        val owner = sanitizeUserFolder(userFolder)
        return io {
            dao().prependTrackToList(owner, LIKED, TrackEntity(track.idString, json.encodeToString(track)))
        } == true
    }

    suspend fun removeLikedTrack(userFolder: String, trackId: String) {
        val owner = sanitizeUserFolder(userFolder)
        io { dao().deleteTrackFromList(owner, LIKED, trackId) }
    }

    suspend fun loadLikedTracks(userFolder: String): List<TrackDetailsDto> =
        loadList(sanitizeUserFolder(userFolder), LIKED)

    /** Unknown ownership must stop physical deletion, even if a normal cache read could return empty. */
    internal suspend fun retainedLikes(folder: String): List<String> =
        readIdsOrThrow(folder, LIKED)

    /** One row per chapter/episode, so an unrelated playlist cannot replace its parent metadata. */
    internal suspend fun loadPartHearts(folder: String): List<PartHeart>? = io {
        dao().partHearts(sanitizeUserFolder(folder)).mapNotNull { row ->
            try {
                json.decodeFromString<PartHeart>(row.value).takeIf {
                    it.track.isSpoken && it.track.idString.isNotBlank() && it.track.likeKey == row.key
                }
            } catch (_: IllegalArgumentException) {
                Log.w(TAG, "Skipping damaged saved part")
                null
            }
        }
    }

    internal suspend fun savePartHearts(folder: String, before: List<PartHeart>, after: List<PartHeart>): Boolean {
        val owner = sanitizeUserFolder(folder)
        val old = before.associateBy { it.track.likeKey }
        val next = after.associateBy { it.track.likeKey }
        val changed = after.filter { old[it.track.likeKey] != it }
        val removed = old.keys - next.keys
        if (changed.isEmpty() && removed.isEmpty()) return true
        return io {
            database.withTransaction {
                removed.forEach { dao().deleteValue(owner, it) }
                changed.asReversed().forEach { heart ->
                    val key = heart.track.likeKey
                    if (heart.liked && old[key]?.liked == false) dao().deleteValue(owner, key)
                    dao().putValue(ValueEntity(owner, key, json.encodeToString(heart)))
                }
                true
            }
        } == true
    }

    /** Server revision of the likes list the cached tracks correspond to (incremental sync). */
    suspend fun saveLikesRevision(userFolder: String, revision: Int) =
        putValue(sanitizeUserFolder(userFolder), LIKES_REVISION, revision.toString())

    /** Whether the liked tracks' details were fetched with loudness and the explicit mark. */
    suspend fun likesMetaIsCurrent(userFolder: String): Boolean =
        getValue(sanitizeUserFolder(userFolder), LIKES_META) == LIKES_META_VERSION

    suspend fun markLikesMetaCurrent(userFolder: String) =
        putValue(sanitizeUserFolder(userFolder), LIKES_META, LIKES_META_VERSION)

    suspend fun loadLikesRevision(userFolder: String): Int? =
        getValue(sanitizeUserFolder(userFolder), LIKES_REVISION)?.toIntOrNull()

    suspend fun saveUserPlaylists(userFolder: String, playlists: List<UserPlaylistDto>) {
        val owner = sanitizeUserFolder(userFolder)
        io { dao().putValue(ValueEntity(owner, USER_PLAYLISTS, json.encodeToString(playlists))) }
    }

    suspend fun loadUserPlaylists(userFolder: String): List<UserPlaylistDto> =
        io {
            dao().getValue(sanitizeUserFolder(userFolder), USER_PLAYLISTS)
                ?.let { runCatching { json.decodeFromString<List<UserPlaylistDto>>(it) }.getOrNull() }
        }.orEmpty()

    /** Other people's playlists saved to the collection. */
    suspend fun saveSavedPlaylists(userFolder: String, playlists: List<UserPlaylistDto>) {
        val owner = sanitizeUserFolder(userFolder)
        io { dao().putValue(ValueEntity(owner, SAVED_PLAYLISTS, json.encodeToString(playlists))) }
    }

    suspend fun loadSavedPlaylists(userFolder: String): List<UserPlaylistDto> =
        io {
            dao().getValue(sanitizeUserFolder(userFolder), SAVED_PLAYLISTS)
                ?.let { runCatching { json.decodeFromString<List<UserPlaylistDto>>(it) }.getOrNull() }
        }.orEmpty()

    /** Albums in the collection, without their tracks. */
    suspend fun saveLikedAlbums(userFolder: String, albums: List<AlbumDto>, unlisted: List<AlbumDto> = emptyList()) {
        val owner = sanitizeUserFolder(userFolder)
        io {
            database.withTransaction {
                dao().putValue(ValueEntity(owner, LIKED_ALBUMS, json.encodeToString(albums)))
                dao().putValue(ValueEntity(owner, LOCAL_SPOKEN_ALBUMS, json.encodeToString(unlisted)))
            }
        }
    }

    /** Null denotes an older index which did not distinguish local hearts from server listings. */
    internal suspend fun unlistedSpokenAlbums(userFolder: String): List<AlbumDto>? = io {
        dao().getValue(sanitizeUserFolder(userFolder), LOCAL_SPOKEN_ALBUMS)
            ?.let { runCatching { json.decodeFromString<List<AlbumDto>>(it) }.getOrNull() }
    }

    suspend fun loadLikedAlbums(userFolder: String): List<AlbumDto> =
        io {
            dao().getValue(sanitizeUserFolder(userFolder), LIKED_ALBUMS)
                ?.let { runCatching { json.decodeFromString<List<AlbumDto>>(it) }.getOrNull() }
        }.orEmpty()

    /** Pre-1.17.6 album lists have no type, even if the server still reports the same ids. */
    suspend fun hasAlbumKinds(userFolder: String) =
        getValue(sanitizeUserFolder(userFolder), ALBUM_KINDS) != null

    suspend fun markAlbumKindsCurrent(userFolder: String) =
        putValue(sanitizeUserFolder(userFolder), ALBUM_KINDS, "1")

    /** Liked artists in the user's collection. */
    suspend fun saveLikedArtists(userFolder: String, artists: List<ArtistDto>) {
        val owner = sanitizeUserFolder(userFolder)
        io { dao().putValue(ValueEntity(owner, LIKED_ARTISTS, json.encodeToString(artists))) }
    }

    suspend fun loadLikedArtists(userFolder: String): List<ArtistDto> =
        io {
            dao().getValue(sanitizeUserFolder(userFolder), LIKED_ARTISTS)
                ?.let { runCatching { json.decodeFromString<List<ArtistDto>>(it) }.getOrNull() }
        }.orEmpty()

    /** Tracks of one playlist, stored with the revision they belong to; an older revision is replaced. */
    suspend fun savePlaylistTracks(userFolder: String, kind: String, revision: Int, tracks: List<TrackDetailsDto>) {
        val owner = sanitizeUserFolder(userFolder)
        io {
            database.withTransaction {
                replaceList(owner, playlistList(kind), tracks)
                dao().putValue(ValueEntity(owner, playlistRevisionKey(kind), revision.toString()))
            }
        }
    }

    /** Empty when nothing is cached for exactly this revision. */
    suspend fun loadPlaylistTracks(userFolder: String, kind: String, revision: Int): List<TrackDetailsDto> {
        val owner = sanitizeUserFolder(userFolder)
        if (getValue(owner, playlistRevisionKey(kind)) != revision.toString()) return emptyList()
        return loadList(owner, playlistList(kind))
    }

    /** What was saved for this playlist last, whatever its revision: better than nothing when the server fails. */
    suspend fun loadLastPlaylistTracks(userFolder: String, kind: String): List<TrackDetailsDto> =
        loadList(sanitizeUserFolder(userFolder), playlistList(kind))

    /** Drops every cached revision of a deleted playlist. */
    suspend fun deletePlaylistTracks(userFolder: String, kind: String) {
        val owner = sanitizeUserFolder(userFolder)
        io {
            database.withTransaction {
                dao().deleteList(owner, playlistList(kind))
                dao().deleteValue(owner, playlistRevisionKey(kind))
                dao().deleteOrphanTracks()
            }
        }
    }

    suspend fun saveWaveQueue(userFolder: String, tracks: List<TrackDetailsDto>) =
        saveList(sanitizeUserFolder(userFolder), WAVE, tracks)

    suspend fun loadWaveQueue(userFolder: String): List<TrackDetailsDto> =
        loadList(sanitizeUserFolder(userFolder), WAVE)

    /** Listening history: ids only, the tracks themselves need not be cached. */
    suspend fun saveRecentTrackIds(userFolder: String, trackIds: List<String>) {
        val owner = sanitizeUserFolder(userFolder)
        io {
            database.withTransaction {
                dao().deleteList(owner, RECENT)
                dao().insertItems(trackIds.mapIndexed { i, id -> ListItemEntity(owner, RECENT, i, id) })
            }
        }
    }

    suspend fun loadRecentTrackIds(userFolder: String): List<String> =
        io { dao().loadIds(sanitizeUserFolder(userFolder), RECENT) }.orEmpty()

    /** Never turn a failed read into an empty queue that the next edit would overwrite. */
    private suspend fun readIdsOrThrow(folder: String, list: String): List<String> =
        io { dao().loadIds(sanitizeUserFolder(folder), list) }
            ?: throw java.io.IOException("Pending actions unavailable")

    private suspend fun replacePending(owner: String, list: String, values: List<String>) {
        dao().deleteList(owner, list)
        dao().insertItems(values.mapIndexed { i, saved -> ListItemEntity(owner, list, i, saved) })
    }

    /** Persist the local selection and its delivery together, including replacement of an older action. */
    internal suspend fun saveReaction(
        folder: String,
        track: TrackDetailsDto,
        liked: Boolean,
        pending: List<String>,
        current: () -> Boolean
    ): Boolean = io {
        val owner = sanitizeUserFolder(folder)
        database.withTransaction {
            if (!current()) return@withTransaction false
            replacePending(owner, PENDING_REACTIONS, pending)
            if (liked) {
                check(dao().prependTrackToList(owner, LIKED, TrackEntity(track.idString, json.encodeToString(track))))
            } else {
                dao().deleteTrackFromList(owner, LIKED, track.idString)
            }
            true
        }
    } == true

    suspend fun savePendingReactions(
        userFolder: String,
        reactions: List<String>,
        current: () -> Boolean = { true }
    ): Boolean = io {
        database.withTransaction {
            if (!current()) return@withTransaction false
            replacePending(sanitizeUserFolder(userFolder), PENDING_REACTIONS, reactions)
            true
        }
    } == true

    suspend fun loadPendingReactions(userFolder: String): List<String> = readIdsOrThrow(userFolder, PENDING_REACTIONS)

    suspend fun savePendingPlaylistAdds(
        userFolder: String,
        adds: List<String>,
        current: () -> Boolean = { true }
    ): Boolean = io {
        database.withTransaction {
            if (!current()) return@withTransaction false
            replacePending(sanitizeUserFolder(userFolder), PENDING_PLAYLIST_ADDS, adds)
            true
        }
    } == true

    suspend fun loadPendingPlaylistAdds(userFolder: String): List<String> = readIdsOrThrow(userFolder, PENDING_PLAYLIST_ADDS)

    suspend fun clearUserCache(userFolder: String, preservePartHearts: Boolean = false): Boolean {
        val owner = sanitizeUserFolder(userFolder)
        return io {
            if (preservePartHearts) database.withTransaction {
                dao().deleteCachedItems(owner, listOf(PENDING_REACTIONS, PENDING_PLAYLIST_ADDS))
                dao().deleteCachedValues(owner)
                dao().deleteOrphanTracks()
            } else dao().deleteOwner(owner)
            File(legacyRoot, owner).deleteRecursively()
        } ?: false
    }

    suspend fun clearAllUserCaches(): Boolean = io {
        dao().deleteAll()
        legacyRoot.deleteRecursively()
    } ?: false

    // --- Lists shared by all accounts (Weekly Hits, Trends, Popular) ---

    suspend fun saveWeeklyHits(tracks: List<TrackDetailsDto>) = saveList(CacheDatabase.SHARED, WEEKLY_HITS, tracks)
    suspend fun loadWeeklyHits(): List<TrackDetailsDto> = loadList(CacheDatabase.SHARED, WEEKLY_HITS)

    suspend fun saveTrendTracks(tracks: List<TrackDetailsDto>) = saveList(CacheDatabase.SHARED, TRENDS, tracks)
    suspend fun loadTrendTracks(): List<TrackDetailsDto> = loadList(CacheDatabase.SHARED, TRENDS)

    suspend fun savePopularTracks(tracks: List<TrackDetailsDto>) = saveList(CacheDatabase.SHARED, POPULAR, tracks)
    suspend fun loadPopularTracks(): List<TrackDetailsDto> = loadList(CacheDatabase.SHARED, POPULAR)

    suspend fun saveTopChart(tracks: List<TrackDetailsDto>) = saveList(CacheDatabase.SHARED, TOP_CHART, tracks)
    suspend fun loadTopChart(): List<TrackDetailsDto> = loadList(CacheDatabase.SHARED, TOP_CHART)

    suspend fun saveChartsUpdatedAt(timestampMs: Long) = putValue(CacheDatabase.SHARED, CHARTS_UPDATED_AT, timestampMs.toString())
    suspend fun loadChartsUpdatedAt(): Long? = getValue(CacheDatabase.SHARED, CHARTS_UPDATED_AT)?.toLongOrNull()

    // --- Helpers ---

    private suspend fun saveList(owner: String, list: String, tracks: List<TrackDetailsDto>) {
        io { replaceList(owner, list, tracks) }
    }

    private suspend fun replaceList(owner: String, list: String, tracks: List<TrackDetailsDto>) {
        val entities = tracks.distinctBy { it.idString }.map { TrackEntity(it.idString, json.encodeToString(it)) }
        dao().replaceList(owner, list, entities, tracks.map { it.idString })
    }

    private suspend fun loadList(owner: String, list: String): List<TrackDetailsDto> = io {
        dao().loadTracks(owner, list).mapNotNull { runCatching { json.decodeFromString<TrackDetailsDto>(it) }.getOrNull() }
    }.orEmpty()

    private suspend fun putValue(owner: String, key: String, value: String) {
        io { dao().putValue(ValueEntity(owner, key, value)) }
    }

    private suspend fun getValue(owner: String, key: String): String? = io { dao().getValue(owner, key) }

    private fun dao() = database.dao()

    /** On the IO dispatcher, after the one-time import; a storage error is logged, never thrown. */
    private suspend fun <T> io(block: suspend () -> T): T? = withContext(Dispatchers.IO) {
        try {
            importLegacyFiles()
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Cache operation failed", e)
            null
        }
    }

    // --- One-time import of the JSON files written before 1.6 ---

    private suspend fun importLegacyFiles() {
        if (legacyImported) return
        importMutex.withLock {
            if (legacyImported) return
            if (legacyRoot.exists()) {
                legacyRoot.listFiles { f -> f.isDirectory }?.forEach { dir ->
                    runCatching { importFolder(dir) }.onFailure { Log.w(TAG, "Legacy import of ${dir.name} failed", it) }
                }
                legacyRoot.deleteRecursively()
            }
            legacyImported = true
        }
    }

    private suspend fun importFolder(dir: File) {
        fun read(name: String) = File(dir, name).takeIf { it.isFile }?.readText()
        fun tracks(text: String?) = text?.let { runCatching { json.decodeFromString<List<TrackDetailsDto>>(it) }.getOrNull() }

        if (dir.name == "shared") {
            tracks(read("weekly_hits.json"))?.let { replaceList(CacheDatabase.SHARED, WEEKLY_HITS, it) }
            tracks(read("trend_tracks.json"))?.let { replaceList(CacheDatabase.SHARED, TRENDS, it) }
            tracks(read("popular_tracks.json"))?.let { replaceList(CacheDatabase.SHARED, POPULAR, it) }
            return
        }
        val owner = sanitizeUserFolder(dir.name)
        tracks(read("liked_tracks.json"))?.let { replaceList(owner, LIKED, it) }
        read("likes_revision.txt")?.trim()?.toIntOrNull()?.let { dao().putValue(ValueEntity(owner, LIKES_REVISION, it.toString())) }
        read("user_playlists.json")?.let { dao().putValue(ValueEntity(owner, USER_PLAYLISTS, it)) }
        tracks(read("wave_queue.json"))?.let { replaceList(owner, WAVE, it) }
        read("recent_track_ids.json")
            ?.let { runCatching { json.decodeFromString<List<String>>(it) }.getOrNull() }
            ?.let { ids -> dao().insertItems(ids.mapIndexed { i, id -> ListItemEntity(owner, RECENT, i, id) }) }
        dir.listFiles()?.forEach { file ->
            val match = LEGACY_PLAYLIST.matchEntire(file.name) ?: return@forEach
            val (kind, revision) = match.destructured
            tracks(file.readText())?.let {
                replaceList(owner, playlistList(kind), it)
                dao().putValue(ValueEntity(owner, playlistRevisionKey(kind), revision))
            }
        }
    }

    private companion object {
        const val TAG = "PlaylistCache"
        const val LIKED = "liked"
        const val WAVE = "wave"
        const val RECENT = "recent"
        const val PENDING_REACTIONS = "pending_reactions"
        const val PENDING_PLAYLIST_ADDS = "pending_playlist_adds"
        const val WEEKLY_HITS = "weekly_hits"
        const val TRENDS = "trends"
        const val POPULAR = "popular"
        const val TOP_CHART = "top_chart"
        const val CHARTS_UPDATED_AT = "charts_updated_at"
        const val LIKES_REVISION = "likes_revision"
        const val USER_PLAYLISTS = "user_playlists"
        const val SAVED_PLAYLISTS = "saved_playlists"
        const val LIKED_ALBUMS = "liked_albums"
        const val LOCAL_SPOKEN_ALBUMS = "local_spoken_albums"
        const val ALBUM_KINDS = "album_kinds"
        const val LIKED_ARTISTS = "liked_artists"
        val LEGACY_PLAYLIST = Regex("""playlist_(.+)_(\d+)\.json""")

        fun playlistList(kind: String) = "playlist:$kind"
        /** ":m2" since 1.12: tracks saved before then lack loudness and the explicit mark, so they are fetched again. */
        fun playlistRevisionKey(kind: String) = "playlist_revision:$kind:m2"
        const val LIKES_META = "likes_meta"
        const val LIKES_META_VERSION = "2"
    }
}
