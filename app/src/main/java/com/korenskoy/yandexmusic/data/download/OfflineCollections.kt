package com.korenskoy.yandexmusic.data.download

import android.content.Context
import android.util.Log
import com.korenskoy.yandexmusic.data.dto.AlbumKind
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.dto.UserPlaylistDto
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A playlist or an album kept on the device: its tracks are downloaded, and new ones follow. The tracks
 * themselves are kept here too, so the list shows and plays without a connection. Single tracks downloaded
 * one by one ("Скачать" in the player or a track's menu) are one more such set, [SINGLES_KEY]: the same rules
 * of keeping, moving and cleaning apply to them.
 */
@Serializable
data class OfflineCollection(
    /** "playlist:<owner>:<kind>", "album:<id>" or [SINGLES_KEY]. */
    val key: String,
    val title: String,
    val coverUri: String? = null,
    val tracks: List<TrackDetailsDto> = emptyList()
) {
    val trackIds: List<String> get() = tracks.map { it.idString }
    val isAlbum: Boolean get() = key.startsWith(ALBUM)

    /** The tracks downloaded one by one: listed among the downloads, never as a playlist of its own. */
    val isSingles: Boolean get() = key == SINGLES_KEY

    /** The album's id, or the playlist's kind. */
    val itemId: String get() = key.substringAfterLast(':')

    companion object {
        private const val PLAYLIST = "playlist:"
        private const val ALBUM = "album:"
        const val SINGLES_KEY = "tracks:singles"

        fun keyOf(playlist: UserPlaylistDto) = "$PLAYLIST${playlist.ownerUid ?: "me"}:${playlist.kindString}"
        fun albumKey(albumId: String) = "$ALBUM$albumId"
    }
}

/** One track on the device: not there, on its way (or waiting for a connection), there. */
enum class TrackOfflineState { NONE, DOWNLOADING, DONE }

/** What "Убрать с устройства" did, so the screen can say why a track stays. */
enum class RemoveOutcome { REMOVED, KEPT_BY_COLLECTION, KEPT_BY_AUTO_DOWNLOAD }

/** What a playlist's download button shows. */
sealed interface OfflineState {
    data object None : OfflineState

    /** [done] of [total] are on the device; [currentTrackId] is being fetched now. */
    data class Downloading(val done: Int, val total: Int, val currentTrackId: String?) : OfflineState

    /** Not fetching: [done] of [total] are on the device (fewer when some can't be fetched now), [bytes] they take. */
    data class Done(val done: Int, val total: Int, val bytes: Long) : OfflineState {
        val complete: Boolean get() = done >= total
    }
}

/** Only playable parts go into [tracks]. The catalogue total is unknown for some older singles. */
data class SpokenDownload(
    val key: String,
    val title: String,
    val kind: AlbumKind,
    val tracks: List<TrackDetailsDto>,
    val total: Int?
)

/** The rules of what stays on the device, kept pure so they are tested without Android. */
object OfflineRules {

    /** Tracks of [collection] not on the device yet, each once. */
    fun missing(collection: OfflineCollection, downloaded: Set<String>): List<TrackDetailsDto> =
        collection.tracks.filter { !it.isRadio && it.idString !in downloaded }.distinctBy { it.idString }

    /**
     * "Убрать с устройства" for one track: its file goes unless a kept playlist or album holds it, or liked
     * tracks are downloaded by themselves (it would only come back).
     */
    fun removeOutcome(inKeptCollection: Boolean, liked: Boolean, autoDownloadLiked: Boolean): RemoveOutcome = when {
        inKeptCollection -> RemoveOutcome.KEPT_BY_COLLECTION
        liked && autoDownloadLiked -> RemoveOutcome.KEPT_BY_AUTO_DOWNLOAD
        else -> RemoveOutcome.REMOVED
    }

    /** One track's place on the device, for the player's download button and a track's menu. */
    fun trackState(
        trackId: String,
        onDevice: Set<String>,
        singles: OfflineCollection?,
        singlesRunning: Boolean = true
    ): TrackOfflineState = when {
        trackId in onDevice -> TrackOfflineState.DONE
        singlesRunning && singles != null && trackId in singles.trackIds -> TrackOfflineState.DOWNLOADING
        else -> TrackOfflineState.NONE
    }

    /** A downloaded track stays while it is liked or in any kept playlist or album. */
    fun kept(collections: List<OfflineCollection>, liked: Set<String>): Set<String> =
        liked + collections.flatMap { it.trackIds }

    /** Of [candidates], the files that nothing keeps any more. */
    fun toDelete(candidates: Collection<String>, stillKept: Set<String>): List<String> =
        candidates.filter { it !in stillKept }.distinct()

    /** A typed copy in any collection wins over legacy metadata for the same id. */
    fun downloadedTracks(liked: List<TrackDetailsDto>, collections: List<OfflineCollection>, downloaded: Set<String>): List<TrackDetailsDto> {
        if (downloaded.isEmpty()) return emptyList()
        val entries = (liked.asSequence() + collections.asSequence().flatMap { it.tracks })
            .filter { it.idString in downloaded }
        val spoken = entries.filter { it.isSpoken }.map { it.idString }.toHashSet()
        val covers by lazy(LazyThreadSafetyMode.NONE) { albumCovers(collections) }
        return entries.filterNot { it.isLocal || it.isRadio || it.idString in spoken }.distinctBy { it.idString }
            .map { if (it.coverUri.isNullOrBlank()) it.withAlbumCover(covers[it.idString]) else it }.toList()
    }

    private fun albumCovers(collections: List<OfflineCollection>): Map<String, String> = buildMap {
        for (album in collections) {
            val cover = album.coverUri?.takeIf { album.isAlbum } ?: continue
            album.tracks.forEach { putIfAbsent(it.idString, cover) }
        }
    }

    /** A card's custom playlist picture is never a song's image. Preserve the metadata and the list order. */
    private fun TrackDetailsDto.withAlbumCover(parent: String?): TrackDetailsDto {
        if (!coverUri.isNullOrBlank()) return this
        val source = albums.firstNotNullOfOrNull { it.coverUri?.takeIf(String::isNotBlank) } ?: parent
        return if (OfflineCover.from(source) != null) copy(coverUri = source) else this
    }

    fun musicCards(collections: List<OfflineCollection>, musicIds: Set<String>): List<OfflineCollection> =
        collections.filterNot { it.isSingles }.mapNotNull { collection ->
            val music = collection.tracks.filter { it.idString in musicIds && !it.isSpoken }.distinctBy { it.idString }
            val cover = collection.coverUri.takeIf { collection.isAlbum }
            if (music.isEmpty()) null else collection.copy(tracks = music.map { it.withAlbumCover(cover) })
        }

    /** Derive shelves from the active account's saved metadata and actual downloads only. */
    fun spokenDownloads(
        liked: List<TrackDetailsDto>,
        collections: List<OfflineCollection>,
        downloaded: Set<String>
    ): List<SpokenDownload> {
        if (downloaded.isEmpty()) return emptyList()
        val albums = collections.filter { it.isAlbum }.associateBy { it.key }
        // A kept album already has the service's order. Singles are stored newest first.
        val entries = collections.sortedBy { if (it.isAlbum) 0 else if (it.isSingles) 2 else 1 }
            .asSequence().flatMap { if (it.isSingles) it.tracks.asReversed() else it.tracks } + liked.asSequence()
        return entries.filter { it.idString in downloaded && it.isSpoken && !it.isLocal && !it.isRadio }
            .distinctBy { it.idString }
            .groupBy { it.albumKey ?: it.likeKey }
            .map { (key, parts) ->
                val parent = albums[key]
                val first = parts.first()
                val ordered = if (parent != null) parts else parts.sortedWith(
                    compareBy({ it.albums.firstOrNull()?.trackPosition?.volume ?: Int.MAX_VALUE },
                        { it.albums.firstOrNull()?.trackPosition?.index ?: Int.MAX_VALUE })
                )
                val declared = parts.mapNotNull { it.albums.firstOrNull()?.trackCount }.maxOrNull()
                val total = maxOf(declared ?: 0, parent?.trackIds?.distinct()?.size ?: 0)
                SpokenDownload(
                    key = key,
                    title = parent?.title ?: first.albums.firstOrNull()?.title ?: first.title.orEmpty(),
                    kind = first.spokenKind,
                    tracks = ordered.map { it.withAlbumCover(parent?.coverUri) },
                    total = total.takeIf { it >= parts.size }
                )
            }
    }

    /** The button's state: nothing kept, still fetching (running work), or done. */
    fun stateOf(collection: OfflineCollection?, running: Boolean, currentTrackId: String?, downloaded: Set<String>, bytes: Long): OfflineState {
        collection ?: return OfflineState.None
        val ids = collection.trackIds.distinct()
        val done = ids.count { it in downloaded }
        return if (running && done < ids.size) OfflineState.Downloading(done, ids.size, currentTrackId) else OfflineState.Done(done, ids.size, bytes)
    }
}

/** The kept playlists and albums, isolated per account folder and loaded lazily off the main thread. */
@Singleton
class OfflineCollections private constructor(
    private val baseDir: File?,
    private val fixedFile: File?,
    private val folderProvider: () -> String?,
    lazyLoad: Boolean
) {
    constructor(file: File) : this(baseDir = null, fixedFile = file, folderProvider = { null }, lazyLoad = false)

    constructor(context: Context) : this(baseDir = context.filesDir, fixedFile = null, folderProvider = { null }, lazyLoad = false)

    @Inject
    constructor(
        @ApplicationContext context: Context,
        authRepository: AuthRepository
    ) : this(
        baseDir = context.filesDir,
        fixedFile = null,
        folderProvider = { authRepository.getActiveAccount()?.folderName?.takeIf { it.isNotBlank() } },
        lazyLoad = true
    )

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val serializer = ListSerializer(OfflineCollection.serializer())
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var loadedFile: File? = null

    private val _all = MutableStateFlow(if (lazyLoad) emptyList() else readFile(resolveCurrentFile()))
    val all: StateFlow<List<OfflineCollection>> = _all.asStateFlow()

    init {
        if (lazyLoad) {
            scope.launch { ensureLoaded() }
        } else {
            loadedFile = resolveCurrentFile()
        }
    }

    private fun resolveCurrentFile(): File {
        fixedFile?.let { return it }
        val dir = requireNotNull(baseDir)
        val folder = folderProvider()
        return fileForFolder(dir, folder)
    }

    private fun fileForFolder(dir: File, folder: String?): File =
        if (folder.isNullOrBlank()) File(dir, LEGACY_FILE) else File(dir, "$FILE_PREFIX$folder$FILE_SUFFIX")

    suspend fun ensureLoaded() = mutex.withLock {
        val target = resolveCurrentFile()
        if (loadedFile == target) return@withLock
        val loaded = withContext(Dispatchers.IO) {
            migrateLegacyIfNeeded(target)
            readFile(target)
        }
        _all.value = loaded
        loadedFile = target
    }

    /** Reloads the list for the currently active account after switching or signing in. */
    suspend fun reload() = mutex.withLock {
        loadedFile = null
        val target = resolveCurrentFile()
        val loaded = withContext(Dispatchers.IO) {
            migrateLegacyIfNeeded(target)
            readFile(target)
        }
        _all.value = loaded
        loadedFile = target
    }

    /** Deletes the persisted kept-collections file for [folder] when that account signs out. */
    suspend fun clearForFolder(folder: String?) = mutex.withLock {
        val dir = baseDir ?: return@withLock
        if (folder.isNullOrBlank()) return@withLock
        val target = fileForFolder(dir, folder)
        withContext(Dispatchers.IO) {
            target.delete()
            File(target.path + ".tmp").delete()
        }
        if (loadedFile == target) {
            loadedFile = null
            _all.value = emptyList()
        }
    }

    /** Track IDs kept in offline collections by any saved account other than [excludedFolder]. */
    fun allKeptTrackIdsExcept(excludedFolder: String?): Set<String> {
        val dir = baseDir ?: return emptySet()
        val excludedName = if (excludedFolder.isNullOrBlank()) LEGACY_FILE else "$FILE_PREFIX$excludedFolder$FILE_SUFFIX"
        val result = mutableSetOf<String>()
        dir.listFiles { f -> isOtherCollectionFile(f, excludedName) }
            .orEmpty().forEach { other ->
                readFile(other).forEach { col -> result.addAll(col.trackIds) }
            }
        return result
    }

    private fun isOtherCollectionFile(file: File, excludedName: String): Boolean {
        if (!file.isFile) return false
        // readFile recovers a pending write only when no non-empty primary survives.
        val name = file.name.removeSuffix(".tmp")
        if (name == excludedName || (file.name != name && File(file.parentFile, name).length() > 0L)) return false
        return name == LEGACY_FILE || (name.startsWith(FILE_PREFIX) && name.endsWith(FILE_SUFFIX))
    }

    /** Hold the same lock as collection edits through the final file check. */
    internal suspend fun <T> withOwners(folder: String, action: suspend (Set<String>, Set<String>) -> T): T =
        mutex.withLock {
            ensureLoadedLocked()
            val others = withContext(Dispatchers.IO) {
                val dir = baseDir ?: return@withContext emptySet<String>()
                val excluded = fileForFolder(dir, folder).name
                val owners = dir.listFiles() ?: throw java.io.IOException("Cannot read offline owners")
                owners.filter { isOtherCollectionFile(it, excluded) }.flatMapTo(mutableSetOf()) { file ->
                    json.decodeFromString(serializer, file.readText()).flatMap { it.trackIds }
                }
            }
            action(keptTrackIds(), others)
        }

    fun get(key: String): OfflineCollection? = _all.value.firstOrNull { it.key == key }

    /** Read another saved profile during an upgrade without changing the active library or claiming legacy data. */
    internal suspend fun artworkCollections(folder: String): List<OfflineCollection> = mutex.withLock {
        val target = fileForFolder(baseDir ?: return@withLock _all.value, folder)
        // A failed legacy decode may have exposed an empty UI list. Verify it before pruning permanent files.
        if (target == loadedFile && _all.value.isNotEmpty()) return@withLock _all.value
        withContext(Dispatchers.IO) {
            val source = target.takeIf { it.length() > 0L }
                ?: File(target.path + ".tmp").takeIf { it.length() > 0L }
            if (source == null) emptyList() else json.decodeFromString(serializer, source.readText())
        }
    }

    /** Every track some kept playlist or album holds. */
    internal fun keepsForCurrentProfile(id: String): Boolean {
        val target = resolveCurrentFile()
        return loadedFile == target && _all.value.any { group -> group.tracks.any { it.idString == id } }
    }

    fun keptTrackIds(): Set<String> = _all.value.flatMapTo(mutableSetOf()) { it.trackIds }

    /** Adds the collection, or replaces the one with the same key (keeping its place). */
    suspend fun save(collection: OfflineCollection, current: () -> Boolean = { true }) = mutex.withLock {
        if (!current()) throw kotlinx.coroutines.CancellationException("Account changed")
        val target = ensureLoadedLocked()
        if (!current()) throw kotlinx.coroutines.CancellationException("Account changed")
        val now = _all.value
        val next = if (now.any { it.key == collection.key }) now.map { if (it.key == collection.key) collection else it } else now + collection
        writeLocked(target, next)
    }

    suspend fun remove(key: String, current: () -> Boolean = { true }): OfflineCollection? = mutex.withLock {
        if (!current()) throw kotlinx.coroutines.CancellationException("Account changed")
        val target = ensureLoadedLocked()
        if (!current()) throw kotlinx.coroutines.CancellationException("Account changed")
        val removed = get(key) ?: return@withLock null
        writeLocked(target, _all.value.filter { it.key != key })
        removed
    }

    suspend fun clear(current: () -> Boolean = { true }) = mutex.withLock {
        if (!current()) throw kotlinx.coroutines.CancellationException("Account changed")
        val target = ensureLoadedLocked()
        if (!current()) throw kotlinx.coroutines.CancellationException("Account changed")
        writeLocked(target, emptyList())
    }

    private suspend fun ensureLoadedLocked(): File {
        val target = resolveCurrentFile()
        if (loadedFile != target) {
            val loaded = withContext(Dispatchers.IO) {
                migrateLegacyIfNeeded(target)
                readFile(target)
            }
            loadedFile = target
            _all.value = loaded
        }
        return target
    }

    private fun migrateLegacyIfNeeded(target: File) {
        val dir = baseDir ?: return
        if (target.name == LEGACY_FILE || target.exists()) return
        val legacy = File(dir, LEGACY_FILE)
        if (!legacy.exists() || legacy.length() == 0L) return
        if (!legacy.renameTo(target)) {
            runCatching {
                legacy.copyTo(target, overwrite = false)
                legacy.delete()
            }
        }
    }

    private suspend fun writeLocked(target: File, list: List<OfflineCollection>) {
        _all.value = list
        loadedFile = target
        withContext(Dispatchers.IO) {
            runCatching {
                target.parentFile?.mkdirs()
                val tmp = File(target.path + ".tmp")
                val encoded = json.encodeToString(serializer, list).toByteArray(Charsets.UTF_8)
                FileOutputStream(tmp).use { fos ->
                    fos.write(encoded)
                    fos.flush()
                    fos.fd.sync()
                }
                if (!tmp.renameTo(target)) {
                    target.delete()
                    if (!tmp.renameTo(target)) {
                        tmp.copyTo(target, overwrite = true)
                        tmp.delete()
                    }
                }
            }.onFailure { Log.w(TAG, "Kept playlists not saved", it) }
        }
    }

    private fun readFile(target: File): List<OfflineCollection> = runCatching {
        val tmp = File(target.path + ".tmp")
        val source = when {
            target.exists() && target.length() > 0L -> target
            tmp.exists() && tmp.length() > 0L -> tmp.also { it.renameTo(target) }.takeIf { it.exists() } ?: target
            else -> return@runCatching emptyList()
        }
        if (source.exists()) json.decodeFromString(serializer, source.readText()) else emptyList()
    }.onFailure { Log.w(TAG, "Kept playlists not read", it) }.getOrDefault(emptyList())

    private companion object {
        const val TAG = "OfflineCollections"
        const val LEGACY_FILE = "offline_collections.json"
        const val FILE_PREFIX = "offline_collections_"
        const val FILE_SUFFIX = ".json"
    }
}
