package com.korenskoy.yandexmusic.data.player

import android.util.Log
import com.korenskoy.yandexmusic.data.download.DownloadStorage
import com.korenskoy.yandexmusic.data.download.OfflineCollections
import com.korenskoy.yandexmusic.data.download.OfflineRules
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.korenskoy.yandexmusic.utils.CoverSize
import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.korenskoy.yandexmusic.BuildConfig
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.repository.LibraryRepository
import com.korenskoy.yandexmusic.data.repository.RadioRepository
import com.korenskoy.yandexmusic.data.repository.UserPlaylistsRepository
import com.korenskoy.yandexmusic.data.local.LocalMusicRepository
import com.korenskoy.yandexmusic.data.local.LocalRules
import com.korenskoy.yandexmusic.data.local.LocalSource
import com.korenskoy.yandexmusic.utils.toCoverUrl
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Browse tree for Android Auto, Android Automotive and other media browsers:
 * My Wave, Liked, Downloaded and Radio. Playback requests go to [PlaybackController],
 * so the car gets the same queue, crossfade and offline handling as the app.
 */
@Singleton
class MediaLibraryTree @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val libraryRepository: LibraryRepository,
    private val radioRepository: RadioRepository,
    private val downloadManager: TrackDownloadManager,
    private val playbackController: PlaybackController,
    private val voiceSearch: VoiceSearch,
    private val playlistsRepository: UserPlaylistsRepository,
    private val offlineCollections: OfflineCollections,
    private val downloadStorage: DownloadStorage,
    private val localMusic: LocalMusicRepository
) {
    fun root(id: String = ROOT_ID): MediaItem = folder(id, context.getString(R.string.app_name), MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
        .withExtras(Bundle().apply {
            putBoolean(CONTENT_STYLE_SUPPORTED, true)
            putBoolean(CarCatalogue.SUPPORTS_SEARCH, true)
            putInt(CONTENT_STYLE_BROWSABLE_HINT, CONTENT_STYLE_LIST)
            putInt(CONTENT_STYLE_PLAYABLE_HINT, CONTENT_STYLE_LIST)
        })

    private suspend fun localLibrary(): LocalMusicRepository.Library =
        withTimeoutOrNull(LOCAL_SCAN_TIMEOUT_MS) { localMusic.current() } ?: localMusic.library.value

    private fun wave() = playable(
        WAVE_ID, context.getString(R.string.auto_my_wave), context.getString(R.string.auto_my_wave_subtitle),
        artwork = resourceUri(R.drawable.ic_notification), mediaType = MediaMetadata.MEDIA_TYPE_RADIO_STATION
    )

    private fun section(id: String): MediaItem {
        val (title, icon) = when (id) {
            CarCatalogue.HOME, CarCatalogue.ALL -> R.string.auto_home to R.drawable.ic_auto_home
            CarCatalogue.COLLECTION, CarCatalogue.MUSIC -> R.string.auto_music to R.drawable.ic_auto_music
            CarCatalogue.OFFLINE -> R.string.auto_offline to R.drawable.ic_auto_offline
            CarCatalogue.SOURCES -> R.string.auto_sources to R.drawable.ic_auto_offline
            else -> R.string.auto_radio to R.drawable.ic_auto_radio
        }
        val type = if (id == RADIO_ID) MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS else MediaMetadata.MEDIA_TYPE_FOLDER_MIXED
        val node = folder(id, context.getString(title), type).withArtwork(resourceUri(icon).toString())
        return if (id != RADIO_ID) node else node.withExtras(Bundle().apply { putInt(CONTENT_STYLE_PLAYABLE_HINT, CONTENT_STYLE_GRID) })
    }

    private fun collection() = listOf(
        folder(LIKED_ID, context.getString(R.string.auto_liked), MediaMetadata.MEDIA_TYPE_PLAYLIST),
        folder(PLAYLISTS_ID, context.getString(R.string.auto_playlists), MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS)
    )

    private fun offline(catalogue: Boolean) = buildList {
        if (catalogue || playbackController.downloadsAvailable()) add(folder(DOWNLOADED_APP_ID, context.getString(R.string.auto_downloaded_in_app), MediaMetadata.MEDIA_TYPE_PLAYLIST))
        add(folder(LOCAL_ID, context.getString(R.string.local_title), MediaMetadata.MEDIA_TYPE_FOLDER_MIXED))
    }

    private suspend fun recent(): MediaItem? {
        val saved = playbackController.prepareResumption(startPlayback = false)?.first ?: return null
        return playable(
            CarCatalogue.RESUME, context.getString(R.string.settings_start_music_continue),
            saved.mediaMetadata.title?.toString().orEmpty(), saved.mediaMetadata.artworkUri,
            saved.mediaMetadata.mediaType ?: MediaMetadata.MEDIA_TYPE_MUSIC
        )
    }

    private suspend fun home(catalogue: Boolean) =
        listOfNotNull(wave().takeIf { catalogue }, recent(), queueFolder())

    // The playback engine owns mutable Wave exclusions on the media thread. Building MediaItems remains on IO.
    private suspend fun visibleQueue(limit: Int) = withContext(Dispatchers.Main.immediate) {
        playbackController.visibleQueue(limit)
    }

    private suspend fun queueFolder(): MediaItem? {
        val active = playbackController.currentTrack.value ?: return null
        if (active.isRadio || !playbackController.canPlay(active) || visibleQueue(2).size < 2) return null
        return folder(CarCatalogue.QUEUE, context.getString(R.string.player_queue_title), MediaMetadata.MEDIA_TYPE_PLAYLIST)
    }

    /** The engine owns the queue. Never replace its stream with a browser's metadata-only media items. */
    internal suspend fun queue(): Search? {
        val login = libraryRepository.session() ?: return null
        val revision = playbackController.playbackRequestRevision
        val playlist = playbackController.currentPlaylist.value
        val active = playbackController.currentTrack.value ?: return null
        if (active.isRadio || !playbackController.canPlay(active)) return null
        val visible = visibleQueue(playlist.size.coerceAtLeast(1)).distinctBy { it.idString }
        val prefix = CarCatalogue.queueId(revision, "")
        val items = visible.map { track ->
            if (track.isLocal) playable(
                prefix + track.idString, track.title.orEmpty(), track.artists.joinToString(", ") { it.name.orEmpty() },
                artwork = null, mediaType = MediaMetadata.MEDIA_TYPE_MUSIC
            ) else trackItem(prefix, track)
        }
        fun current(): Boolean = login.current() && playbackController.currentPlaybackAllowed() &&
            revision == playbackController.playbackRequestRevision && playbackController.currentPlaylist.value === playlist &&
            playbackController.currentTrack.value?.idString == active.idString
        return Search(items, ::current) { id ->
            val selected = id.removePrefix(prefix)
            val chosen = playbackController.visibleQueue(playlist.size.coerceAtLeast(1)).firstOrNull { it.idString == selected }
            if (chosen != null && current() && playbackController.canPlay(chosen)) {
                if (chosen.idString == active.idString) playbackController.play()
                else playbackController.playSelection(selected, playlist)
            }
        }
    }

    /** A suspended scanner, playlist load or query must not outlive the account that requested it. */
    suspend fun children(parentId: String): List<MediaItem>? {
        if (!playbackController.activatedProfile()) return null
        val login = libraryRepository.session() ?: return null
        val catalogue = playbackController.catalogueAvailable()
        val downloads = playbackController.downloadsAvailable()
        val entries = browse(parentId, catalogue)
        if (downloads != playbackController.downloadsAvailable()) return null
        if (!login.current() || !playbackController.activatedProfile() || catalogue != playbackController.catalogueAvailable()) return null
        return entries
    }

    private suspend fun browse(parentId: String, catalogue: Boolean): List<MediaItem>? {
        CarCatalogue.limit(parentId)?.let { limit -> return CarCatalogue.tabs(limit, catalogue).map(::section) }
        when (parentId) {
            CarCatalogue.ALL -> return home(catalogue) + (if (catalogue) collection() else emptyList()) + offline(catalogue) + section(RADIO_ID)
            CarCatalogue.HOME, CarCatalogue.SUGGESTED -> return home(catalogue)
            CarCatalogue.RECENT -> return listOfNotNull(recent())
            CarCatalogue.COLLECTION -> return if (catalogue) home(true) + collection() else null
            CarCatalogue.MUSIC -> return collection().takeIf { catalogue }
            CarCatalogue.SOURCES -> return offline(catalogue) + section(RADIO_ID)
            CarCatalogue.OFFLINE -> return offline(catalogue)
        }
        val local = parentId == LOCAL_ID || parentId.startsWith(LOCAL_FOLDER_PREFIX)
        val saved = (parentId == DOWNLOADED_ID || parentId == DOWNLOADED_APP_ID) && playbackController.downloadsAvailable()
        val offlineSource = local || saved || parentId == RADIO_ID
        if (!catalogue && !offlineSource) {
            return if (parentId == ROOT_ID) offline(false) + section(RADIO_ID) else null
        }
        if (parentId == LIKED_ID || parentId == DOWNLOADED_ID || parentId == DOWNLOADED_APP_ID) libraryRepository.loadCached()
        if (parentId == PLAYLISTS_ID) playlistsRepository.loadCached()
        if (parentId.startsWith(PLAYLIST_PREFIX)) {
            val kind = parentId.removePrefix(PLAYLIST_PREFIX)
            return playlistTracks(kind)?.map { trackItem("$PLAYLIST_TRACK_PREFIX$kind/", it) }
        }
        if (parentId.startsWith(LOCAL_FOLDER_PREFIX)) {
            val key = Uri.decode(parentId.removePrefix(LOCAL_FOLDER_PREFIX))
            return deviceQueue(key)?.map { localItem(key, it) }
        }
        return when (parentId) {
            ROOT_ID -> listOf(
                wave(),
                folder(LIKED_ID, context.getString(R.string.auto_liked), MediaMetadata.MEDIA_TYPE_PLAYLIST),
                folder(DOWNLOADED_ID, context.getString(R.string.auto_downloaded), MediaMetadata.MEDIA_TYPE_PLAYLIST),
                folder(PLAYLISTS_ID, context.getString(R.string.auto_playlists), MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS),
                folder(RADIO_ID, context.getString(R.string.auto_radio), MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS)
                    .withExtras(Bundle().apply { putInt(CONTENT_STYLE_PLAYABLE_HINT, CONTENT_STYLE_GRID) })
            )
            LIKED_ID -> libraryRepository.likedTracks.value.map { trackItem(LIKED_PREFIX, it) }
            // With music on the device: what the app downloaded and the device's own, side by side
            DOWNLOADED_ID -> if (localLibrary().tracks.isEmpty()) {
                downloaded().map { trackItem(DOWNLOADED_PREFIX, it) }
            } else offline(catalogue)
            DOWNLOADED_APP_ID -> downloaded().map { trackItem(DOWNLOADED_PREFIX, it) }
            // The device's folders, as on the drive; with one folder, its tracks at once
            LOCAL_ID -> {
                val folders = LocalRules.folders(localLibrary().tracks)
                if (folders.size > 1) {
                    folders.map { f ->
                        folder(LOCAL_FOLDER_PREFIX + Uri.encode(f.key), f.name ?: sourceLabel(f.source), MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    }
                } else {
                    deviceQueue(ALL_DEVICE)?.map { localItem(ALL_DEVICE, it) }
                }
            }
            PLAYLISTS_ID -> {
                val own = playlistsRepository.playlists.value.map { playlist ->
                    folder(PLAYLIST_PREFIX + playlist.kindString, playlist.title.orEmpty(), MediaMetadata.MEDIA_TYPE_PLAYLIST)
                        .withArtwork(playlist.coverUri.toCoverUrl(CoverSize.Medium))
                }
                val saved = playlistsRepository.saved.value.map { playlist ->
                    folder(PLAYLIST_PREFIX + SAVED_PLAYLIST_TAG + UserPlaylistsRepository.savedKey(playlist), playlist.title.orEmpty(), MediaMetadata.MEDIA_TYPE_PLAYLIST)
                        .withArtwork(playlist.coverUri.toCoverUrl(CoverSize.Medium))
                }
                own + saved
            }
            RADIO_ID -> radioRepository.getBuiltinStations().map(::stationItem)
            else -> null
        }
    }

    internal fun more(parent: String, offset: Int): MediaItem =
        folder(CarCatalogue.more(parent, offset), context.getString(R.string.auto_more), MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)

    internal fun message(id: Int) = context.getString(id)

    suspend fun item(mediaId: String): MediaItem? {
        if (mediaId == ROOT_ID || CarCatalogue.limit(mediaId) != null) return root(mediaId)
        if (!playbackController.activatedProfile()) return null
        if (mediaId == CarCatalogue.RESUME) return children(CarCatalogue.RECENT)?.firstOrNull()
        if (mediaId == CarCatalogue.QUEUE) return queueFolder()
        if (mediaId in (1..4).flatMap { CarCatalogue.tabs(it, playbackController.catalogueAvailable()) }) return section(mediaId)
        if (mediaId == DOWNLOADED_APP_ID || mediaId == LOCAL_ID) return offline(playbackController.catalogueAvailable()).firstOrNull { it.mediaId == mediaId }
        val parent = when {
            mediaId.startsWith(PLAYLIST_TRACK_PREFIX) ->
                PLAYLIST_PREFIX + mediaId.removePrefix(PLAYLIST_TRACK_PREFIX).substringBefore('/')
            mediaId.startsWith(PLAYLIST_PREFIX) -> PLAYLISTS_ID
            mediaId.startsWith(LIKED_PREFIX) -> LIKED_ID
            mediaId.startsWith(DOWNLOADED_PREFIX) -> if (localLibrary().tracks.isEmpty()) DOWNLOADED_ID else DOWNLOADED_APP_ID
            mediaId.startsWith(LOCAL_TRACK_PREFIX) -> mediaId.removePrefix(LOCAL_TRACK_PREFIX).substringBefore('|').let { key ->
                if (key == Uri.encode(ALL_DEVICE)) LOCAL_ID else LOCAL_FOLDER_PREFIX + key
            }
            mediaId.startsWith(LOCAL_FOLDER_PREFIX) -> LOCAL_ID
            mediaId.startsWith(RADIO_PREFIX) -> RADIO_ID
            else -> ROOT_ID
        }
        return children(parent)?.firstOrNull { it.mediaId == mediaId }
    }

    /**
     * Resolves a browse item, or a voice [searchQuery] when [mediaId] is empty, into the action that
     * starts it. The caller runs the action on the following play command, after media3 has moved the
     * service to the foreground (Android 15 denies audio focus otherwise).
     * @return null for an id this tree does not know.
     */
    suspend fun startAction(mediaId: String, searchQuery: String? = null): (() -> Unit)? {
        val login = libraryRepository.session() ?: return null
        if (!playbackController.activatedProfile()) return null
        val current = playbackController.currentTrack.value
        val explicit = searchQuery?.trim()?.takeIf { it.isNotEmpty() }
        val selection = when {
            mediaId.isEmpty() && explicit != null -> search(explicit)?.let { it.action(it.items.firstOrNull()?.mediaId) }
            mediaId.isEmpty() || mediaId == CarCatalogue.RESUME -> {
                // A blank assistant request may resume, but a stale Continue button never starts a different source.
                val resumable = playbackController.prepareResumption(startPlayback = false)
                val saved = playbackController.currentTrack.value
                if (resumable != null && saved != null) {
                    guarded(playbackController.canPlay(saved)) {
                        if (playbackController.currentTrack.value?.idString == saved.idString && playbackController.canPlay(saved)) {
                            playbackController.play()
                        }
                    }
                } else if (mediaId.isEmpty()) guarded(false) { playbackController.playMyVibe() } else null
            }
            mediaId.startsWith(LOCAL_TRACK_PREFIX) -> {
                val parts = mediaId.removePrefix(LOCAL_TRACK_PREFIX).split('|', limit = 2)
                if (parts.size < 2) return null
                val queue = deviceQueue(Uri.decode(parts[0])).orEmpty()
                val track = queue.firstOrNull { it.idString == parts[1] && it.isLocal } ?: return null
                guarded(true) { if (playbackController.canPlay(track)) playbackController.playOnDevice(track.idString, queue) }
            }
            mediaId.startsWith(RADIO_PREFIX) -> radioRepository.getBuiltinStations()
                .firstOrNull { it.id == mediaId.removePrefix(RADIO_PREFIX) }
                ?.let { station -> guarded(true) { playbackController.playRadioStation(station) } }
            mediaId.startsWith(DOWNLOADED_PREFIX) && playbackController.downloadsAvailable() -> {
                libraryRepository.loadCached()
                queueAction(mediaId.removePrefix(DOWNLOADED_PREFIX), downloaded(), libraryRepository.likedTracks.value, PlaylistSource.DOWNLOADS)
            }
            !playbackController.catalogueAvailable() -> null
            mediaId == WAVE_ID -> guarded(false) { playbackController.playMyVibe() }
            else -> {
                libraryRepository.loadCached()
                val liked = libraryRepository.likedTracks.value
                when {
                    mediaId.startsWith(LIKED_PREFIX) -> queueAction(mediaId.removePrefix(LIKED_PREFIX), liked, liked)
                    mediaId.startsWith(PLAYLIST_TRACK_PREFIX) -> {
                        val parts = mediaId.removePrefix(PLAYLIST_TRACK_PREFIX).split('/', limit = 2)
                        if (parts.size < 2) return null
                        queueAction(parts[1], playlistTracks(parts[0]).orEmpty(), liked)
                    }
                    else -> null
                }
            }
        } ?: return null
        if (!login.current() || current != null && current.idString != playbackController.currentTrack.value?.idString) return null
        return { if (login.current()) selection() }
    }

    /** Browser searches return an immutable, account-bound queue. Never parse app control commands here. */
    internal class Search(
        val items: List<MediaItem>,
        val current: () -> Boolean,
        private val play: (String) -> Unit
    ) {
        fun action(id: String?): (() -> Unit)? {
            if (id == null || !current() || items.none { it.mediaId == id }) return null
            return { if (current()) play(id) }
        }
    }

    internal fun artwork(packageName: String): CarArtworkLease? {
        val login = libraryRepository.session() ?: return null
        if (!playbackController.catalogueAvailable()) return null
        return CarArtworkLease.create(context, packageName) { login.current() && playbackController.catalogueAvailable() }
    }

    private fun guarded(independent: Boolean, block: () -> Unit): (() -> Unit)? {
        val login = libraryRepository.session() ?: return null
        fun allowed() = login.current() && playbackController.activatedProfile() && (independent || playbackController.catalogueAvailable())
        if (!allowed()) return null
        return { if (allowed()) block() }
    }

    internal suspend fun search(query: String): Search? {
        if (!playbackController.activatedProfile() || query.isBlank() || query.length > 512) return null
        val login = libraryRepository.session() ?: return null
        val catalogue = playbackController.catalogueAvailable()
        val pick = try {
            voiceSearch.pick(query, allowCatalogue = catalogue)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
            return null
        }
        if (!login.current() || !playbackController.activatedProfile()) return null
        fun current() = login.current() && playbackController.activatedProfile() && when (pick) {
            is VoiceSearch.Pick.Station -> true
            is VoiceSearch.Pick.Offline -> pick.target != VoicePhrase.Offline.DOWNLOADED || playbackController.downloadsAvailable()
            else -> playbackController.catalogueAvailable()
        }
        if (!current()) return null
        val result = when (pick) {
            is VoiceSearch.Pick.Station -> {
                val item = stationItem(pick.station)
                Search(listOf(item), ::current) { playbackController.playRadioStation(pick.station) }
            }
            is VoiceSearch.Pick.Tracks -> {
                val tracks = pick.tracks.distinctBy { it.idString }
                Search(tracks.map { trackItem(SEARCH_PREFIX, it) }, ::current) {
                    playbackController.playTrack(it.removePrefix(SEARCH_PREFIX), tracks, PlaylistSource.SEARCH)
                }
            }
            is VoiceSearch.Pick.Offline -> {
                if (pick.target == VoicePhrase.Offline.DOWNLOADED) {
                    libraryRepository.loadCached()
                    val tracks = downloaded()
                    Search(tracks.map { trackItem(DOWNLOADED_PREFIX, it) }, ::current) {
                        playbackController.playTrack(it.removePrefix(DOWNLOADED_PREFIX), tracks, PlaylistSource.DOWNLOADS)
                    }
                } else {
                    val only = when (pick.target) {
                        VoicePhrase.Offline.PHONE -> LocalSource.PHONE
                        VoicePhrase.Offline.SD -> LocalSource.SD
                        VoicePhrase.Offline.FLASH -> LocalSource.FLASH
                        else -> null
                    }
                    val tracks = localLibrary().tracks.filter { only == null || it.source == only }
                    val queue = localMusic.toDtos(LocalRules.folders(tracks).flatMap { it.tracks })
                    // This search is scoped to the requested volume. A normal device browse id would silently
                    // broaden that choice to every drive, including after this controller starts a new query.
                    val prefix = "${SEARCH_PREFIX}device/${pick.target.name}/"
                    val items = queue.map { localItem(ALL_DEVICE, it).buildUpon().setMediaId(prefix + it.idString).build() }
                    Search(items, ::current) {
                        playbackController.playOnDevice(it.removePrefix(prefix), queue)
                    }
                }
            }
            is VoiceSearch.Pick.Wave -> Search(listOf(wave()), ::current) { playbackController.playMyVibe() }
            is VoiceSearch.Pick.Liked -> {
                libraryRepository.loadCached()
                val tracks = libraryRepository.likedTracks.value
                Search(tracks.map { trackItem(LIKED_PREFIX, it) }, ::current) {
                    playbackController.playTrack(it.removePrefix(LIKED_PREFIX), tracks, PlaylistSource.LIBRARY)
                }
            }
            is VoiceSearch.Pick.Nothing -> Search(emptyList(), ::current) { }
        }
        return result.takeIf { current() }
    }

    private fun stationItem(station: com.korenskoy.yandexmusic.domain.model.RadioStation): MediaItem = playable(
        RADIO_PREFIX + station.id, station.name, station.frequency,
        artwork = station.iconRes?.let { resourceUri(it) } ?: station.logoUrl.takeIf { it.isNotEmpty() }?.let(Uri::parse),
        mediaType = MediaMetadata.MEDIA_TYPE_RADIO_STATION
    )

    /** The device's music in folder order: all of it ([ALL_DEVICE]) or one folder; null for a folder that is gone. */
    private suspend fun deviceQueue(folderKey: String): List<TrackDetailsDto>? {
        val folders = LocalRules.folders(localLibrary().tracks)
        val tracks = if (folderKey == ALL_DEVICE) folders.flatMap { it.tracks } else folders.firstOrNull { it.key == folderKey }?.tracks ?: return null
        return localMusic.toDtos(tracks)
    }

    /** A file of the device's music; its cover is the app's own and stays in the app, so the list shows none. */
    private fun localItem(folderKey: String, track: TrackDetailsDto): MediaItem = playable(
        LOCAL_TRACK_PREFIX + Uri.encode(folderKey) + "|" + track.idString,
        track.title.orEmpty(),
        track.artists.joinToString(", ") { it.name.orEmpty() },
        artwork = null,
        mediaType = MediaMetadata.MEDIA_TYPE_MUSIC
    )

    private fun sourceLabel(source: LocalSource): String = context.getString(
        when (source) {
            LocalSource.PHONE -> R.string.local_source_phone
            LocalSource.SD -> R.string.local_source_sd
            LocalSource.FLASH -> R.string.local_source_flash
        }
    )

    private fun queueAction(
        trackId: String,
        playlist: List<TrackDetailsDto>,
        liked: List<TrackDetailsDto>,
        source: PlaylistSource = PlaylistSource.LIBRARY
    ): (() -> Unit)? {
        if (playlist.none { it.idString == trackId }) return null
        return guarded(source == PlaylistSource.DOWNLOADS) {
            playbackController.updateLibrary(liked)
            playbackController.playTrack(trackId, playlist, source)
        }
    }

    /** Tracks of a playlist (cached per revision); null for an unknown playlist or a failed load. */
    private suspend fun playlistTracks(kind: String): List<TrackDetailsDto>? {
        playlistsRepository.loadCached()
        val playlist = if (kind.startsWith(SAVED_PLAYLIST_TAG)) {
            val savedKey = kind.removePrefix(SAVED_PLAYLIST_TAG)
            playlistsRepository.saved.value.firstOrNull { UserPlaylistsRepository.savedKey(it) == savedKey }
        } else {
            playlistsRepository.playlists.value.firstOrNull { it.kindString == kind }
        } ?: return null
        return try {
            playlistsRepository.tracks(playlist)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            Log.w("MediaLibraryTree", "Playlist $kind failed to load", e)
            null
        }
    }

    /** Everything on the device, as "Скачанные" in the app: liked tracks, then the kept playlists' and albums'. */
    private suspend fun downloaded(): List<TrackDetailsDto> {
        offlineCollections.ensureLoaded()
        if (downloadManager.downloadedTrackIds.value.isEmpty()) {
            downloadStorage.refresh()
            downloadManager.refresh()
        }
        return OfflineRules.downloadedTracks(
            libraryRepository.likedTracks.value, offlineCollections.all.value, downloadManager.downloadedTrackIds.value
        )
    }

    private fun trackItem(prefix: String, track: TrackDetailsDto): MediaItem = playable(
        prefix + track.idString,
        track.title.orEmpty(),
        track.artists.joinToString(", ") { it.name.orEmpty() },
        artwork = track.coverUri.toCoverUrl(CoverSize.Medium)?.let(Uri::parse),
        mediaType = MediaMetadata.MEDIA_TYPE_MUSIC
    )

    private fun folder(id: String, title: String, mediaType: Int): MediaItem = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(mediaType)
                .build()
        )
        .build()

    private fun playable(id: String, title: String, subtitle: String, artwork: Uri?, mediaType: Int): MediaItem =
        MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(subtitle)
                    .setArtworkUri(artwork)
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(mediaType)
                    .build()
            )
            .build()

    private fun MediaItem.withArtwork(url: String?): MediaItem =
        if (url == null) this else buildUpon().setMediaMetadata(mediaMetadata.buildUpon().setArtworkUri(url.toUri()).build()).build()

    private fun MediaItem.withExtras(extras: Bundle): MediaItem =
        buildUpon().setMediaMetadata(mediaMetadata.buildUpon().setExtras(extras).build()).build()

    private fun resourceUri(resId: Int): Uri = "android.resource://${BuildConfig.APPLICATION_ID}/$resId".toUri()

    companion object {
        const val ROOT_ID = "root"
        const val WAVE_ID = "wave"
        const val LIKED_ID = "liked"
        const val DOWNLOADED_ID = "downloaded"
        const val DOWNLOADED_APP_ID = "downloaded_app"
        const val LOCAL_ID = "device"
        private const val LOCAL_FOLDER_PREFIX = "devfolder/"
        private const val LOCAL_TRACK_PREFIX = "devtrack/"
        /** The key of "all the device's music" in a track's id. */
        private const val ALL_DEVICE = "*"
        const val RADIO_ID = "radio"
        const val PLAYLISTS_ID = "playlists"
        private const val PLAYLIST_PREFIX = "playlist/"
        private const val PLAYLIST_TRACK_PREFIX = "pltrack/"
        private const val SAVED_PLAYLIST_TAG = "s:"
        private const val LOCAL_SCAN_TIMEOUT_MS = 4_000L
        private const val SEARCH_PREFIX = "search/"
        private const val LIKED_PREFIX = "liked/"
        internal const val DOWNLOADED_PREFIX = "downloaded/"
        private const val RADIO_PREFIX = "radio/"

        // Content style keys understood by Android Auto and Automotive OS
        private const val CONTENT_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"
        private const val CONTENT_STYLE_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        private const val CONTENT_STYLE_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        private const val CONTENT_STYLE_LIST = 1
        private const val CONTENT_STYLE_GRID = 2
    }
}
