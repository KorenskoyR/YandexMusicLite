package com.korenskoy.yandexmusic.presentation.catalog

import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import com.korenskoy.yandexmusic.data.repository.LikedAlbumsRepository
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.download.OfflineDownloads
import com.korenskoy.yandexmusic.data.player.PlayRequests
import kotlinx.coroutines.flow.Flow
import com.korenskoy.yandexmusic.data.download.OfflineState
import com.korenskoy.yandexmusic.data.download.OfflineCollection
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.korenskoy.yandexmusic.data.dto.AlbumDto
import com.korenskoy.yandexmusic.data.dto.ArtistBriefDto
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.PlaybackController
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.data.repository.CatalogRepository
import com.korenskoy.yandexmusic.data.repository.LikedArtistsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** An artist or album page; [title] is shown while the page loads. */
sealed interface CatalogPage {
    val id: String
    val title: String

    data class Artist(override val id: String, override val title: String) : CatalogPage
    data class Album(override val id: String, override val title: String) : CatalogPage
}

data class CatalogPageState(
    val page: CatalogPage,
    val artist: ArtistBriefDto? = null,
    val album: AlbumDto? = null,
    val isLoading: Boolean = true,
    val failed: Boolean = false,
    val positionMs: Long? = null
)

/**
 * Artist and album pages, opened from search and the track menu. They stack: artist → album → artist…,
 * and Back returns through them.
 */
@HiltViewModel
class CatalogViewModel @Inject constructor(
    private val repository: CatalogRepository,
    private val playbackController: PlaybackController,
    private val playRequests: PlayRequests,
    private val offline: OfflineDownloads,
    private val likedAlbums: LikedAlbumsRepository,
    private val likedArtists: LikedArtistsRepository
) : ViewModel() {

    /** Albums in the collection, for the heart on an album page. */
    val likedAlbumIds: StateFlow<Set<String>> = likedAlbums.albums
        .map { list -> list.mapNotNullTo(mutableSetOf()) { it.idString } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** Artists in the collection, for the heart on an artist page (#12). */
    val likedArtistIds: StateFlow<Set<String>> = likedArtists.likedIds

    init {
        viewModelScope.launch {
            likedArtists.loadCached()
        }
    }

    private val _messages = MutableSharedFlow<Int>(extraBufferCapacity = 2)

    /** String resources to show in the snackbar. */
    val messages: SharedFlow<Int> = _messages

    /**
     * The heart on an album page: into the collection or out of it, at once on the screen and then on the
     * server, so the official app shows the same. A refusal puts the heart back and says so.
     */
    fun toggleAlbumLike(album: AlbumDto) {
        val id = album.idString ?: return
        viewModelScope.launch {
            try {
                likedAlbums.toggle(album)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("CatalogViewModel", "Album $id reaction failed", e)
                _messages.tryEmit(R.string.album_like_failed)
            }
        }
    }

    /** The heart on an artist page: adds or removes the artist from likes (#12). */
    fun toggleArtistLike(artist: ArtistDto) {
        val id = artist.idString ?: return
        viewModelScope.launch {
            try {
                if (!likedArtists.toggle(artist)) _messages.tryEmit(R.string.artist_like_failed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("CatalogViewModel", "Artist $id like toggle failed", e)
                _messages.tryEmit(R.string.artist_like_failed)
            }
        }
    }

    private val _stack = MutableStateFlow<List<CatalogPageState>>(emptyList())
    val stack: StateFlow<List<CatalogPageState>> = _stack.asStateFlow()
    private val loadJobs = mutableMapOf<CatalogPage, kotlinx.coroutines.Job>()

    fun openArtist(id: String, name: String) = open(CatalogPage.Artist(id, name))

    fun openAlbum(id: String, title: String) = open(CatalogPage.Album(id, title))

    private fun open(page: CatalogPage) {
        if (_stack.value.lastOrNull()?.page == page) return
        _stack.update { it + CatalogPageState(page) }
        load(page)
    }

    fun retry() {
        val top = _stack.value.lastOrNull() ?: return
        replace(top.page) { it.copy(isLoading = true, failed = false) }
        load(top.page)
    }

    fun back() {
        val popped = _stack.value.lastOrNull()?.page
        if (popped != null) loadJobs.remove(popped)?.cancel()
        _stack.update { it.dropLast(1) }
    }

    /** An album's download button. */
    fun offlineState(albumId: String): Flow<OfflineState> = offline.state(OfflineCollection.albumKey(albumId))

    /** Keeps the album on the device. */
    fun downloadAlbum(album: AlbumDto) {
        val id = album.idString ?: return
        if (album.tracks.isEmpty()) return
        viewModelScope.launch { offline.download(OfflineCollection(OfflineCollection.albumKey(id), album.title.orEmpty(), album.coverUri, album.tracks)) }
    }

    /** Stops the album's download or takes it off the device. */
    fun removeAlbumFromDevice(albumId: String) {
        viewModelScope.launch { offline.remove(OfflineCollection.albumKey(albumId)) }
    }

    fun closeAll() {
        loadJobs.values.forEach { it.cancel() }
        loadJobs.clear()
        _stack.value = emptyList()
    }

    /** Plays [tracks] from [trackId] (or the first one, shuffled if asked). */
    fun play(tracks: List<TrackDetailsDto>, trackId: String? = null, shuffle: Boolean = false) {
        if (tracks.isEmpty()) return
        playRequests.userStarted()
        if (shuffle && trackId == null) {
            playbackController.playShuffled(tracks, PlaylistSource.SEARCH)
            return
        }
        if (tracks.first().isSpoken) {
            playbackController.playSpoken(tracks, trackId)
            return
        }
        val start = trackId ?: tracks.first().idString
        playbackController.playTrack(start, tracks, PlaylistSource.SEARCH)
    }

    private fun load(page: CatalogPage) {
        loadJobs.remove(page)?.cancel()
        val job = viewModelScope.launch {
            try {
                when (page) {
                    is CatalogPage.Artist -> {
                        val artist = repository.artist(page.id)
                        replace(page) { it.copy(artist = artist, isLoading = false) }
                    }
                    is CatalogPage.Album -> {
                        val album = repository.album(page.id)
                        replace(page) { it.copy(album = album, isLoading = false) }
                        offline.sync(OfflineCollection.albumKey(page.id), album.title.orEmpty(), album.coverUri, album.tracks)
                        if (album.kind != com.korenskoy.yandexmusic.data.dto.AlbumKind.MUSIC) {
                            launch { playbackController.refreshSpoken(page.id, album.tracks) }
                            playbackController.resumePosition(album.tracks).collect { position ->
                                replace(page) { it.copy(positionMs = position) }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("CatalogViewModel", "Loading $page failed", e)
                replace(page) { it.copy(isLoading = false, failed = true) }
            }
        }
        loadJobs[page] = job
    }

    private fun replace(page: CatalogPage, change: (CatalogPageState) -> CatalogPageState) =
        _stack.update { list -> list.map { if (it.page == page) change(it) else it } }
}
