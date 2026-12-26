package com.korenskoy.yandexmusic.data.player

import com.korenskoy.yandexmusic.data.download.OfflineDownloads
import com.korenskoy.yandexmusic.data.reserve.RoadReserve
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import android.util.Log
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.launchIn
import com.korenskoy.yandexmusic.data.download.DownloadScheduler
import com.korenskoy.yandexmusic.data.dto.AlbumDto
import com.korenskoy.yandexmusic.data.dto.AlbumKind
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.repository.LibraryRepository
import com.korenskoy.yandexmusic.data.repository.LikedAlbumsRepository
import com.korenskoy.yandexmusic.data.repository.RadioRepository
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Like and dislike, the same from every place that offers them: the app's screens and the player in
 * the notification shade, on the lock screen and in the car. For a station the heart is "favourite".
 * Process-wide, so the notification's buttons work while no screen of the app is open.
 */
@Singleton
class TrackReactions @Inject constructor(
    private val libraryRepository: LibraryRepository,
    private val likedAlbums: LikedAlbumsRepository,
    private val radioRepository: RadioRepository,
    private val playbackController: PlaybackController,
    private val downloadScheduler: DownloadScheduler,
    private val settingsRepository: SettingsRepository,
    private val offline: OfflineDownloads,
    private val reserve: RoadReserve
) {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "Unhandled reaction error", e)
        }
    )

    init {
        // What was liked and disliked without a connection goes out as soon as there is one
        playbackController.linkState
            .onEach { if (it == LinkState.GOOD) flushPendingReactions() }
            .launchIn(scope)
    }

    /** UI hearts only. Collection downloads and sync continue to use plain music track ids. */
    val likedTrackIds: StateFlow<Set<String>> = combine(libraryRepository.likedIds, likedAlbums.albums, libraryRepository.likedParts, ::heartKeys)
        .stateIn(scope, SharingStarted.Eagerly, heartKeys(libraryRepository.likedIds.value, likedAlbums.albums.value, libraryRepository.likedParts.value))
    private val _albumLikeFailed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val albumLikeFailed = _albumLikeFailed.asSharedFlow()
    val favoriteStationIds: StateFlow<Set<String>> = radioRepository.favoriteStationIds
        .stateIn(scope, SharingStarted.Eagerly, emptySet())

    /** Whether the heart of [track] is filled: a liked track, or a favourite station. */
    fun isLiked(track: TrackDetailsDto): Boolean =
        if (track.isRadio) stationId(track) in favoriteStationIds.value else track.likeKey in likedTrackIds.value

    /** The heart: like / unlike a track (a new like is downloaded when auto-download is on), favourite a station. */
    fun toggleLike(track: TrackDetailsDto) {
        if (track.isLocal) return
        if (track.isRadio) {
            scope.launch { radioRepository.toggleFavorite(stationId(track)) }
            return
        }
        if (track.isSpoken) {
            scope.launch { togglePart(track) }
            return
        }
        val trackId = track.idString
        val like = trackId !in libraryRepository.likedIds.value
        val login = libraryRepository.session() ?: return
        libraryRepository.setLiked(track, like) { ok ->
            if (!ok || !login.current()) return@setLiked
            if (like) playbackController.onTrackLiked(track)
            scope.launch {
                // A track of a kept playlist stays on the device without the like
                if (!login.current()) return@launch
                if (!like) offline.afterUnlike(trackId, login)
                else if (settingsRepository.autoDownloadLikedTracks.first() && login.current() && trackId in libraryRepository.likedIds.value) downloadScheduler.downloadTrack(trackId)
            }
        }
    }

    private suspend fun togglePart(track: TrackDetailsDto) {
        try {
            if (!libraryRepository.togglePart(track)) _albumLikeFailed.tryEmit(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Spoken part reaction failed", e)
            _albumLikeFailed.tryEmit(Unit)
        }
    }

    /** "Не нравится": the track leaves the wave and the next one plays; a station leaves the favourites. */
    fun dislike(track: TrackDetailsDto) {
        if (track.isLocal) return
        if (track.isRadio) {
            scope.launch { radioRepository.removeFavorite(stationId(track)) }
            return
        }
        val login = libraryRepository.session() ?: return
        libraryRepository.dislike(track) { accepted ->
            if (accepted && login.current()) scope.launch {
                if (!login.current()) return@launch
                reserve.remove(track.idString)
                if (login.current()) offline.afterUnlike(track.idString, login)
            }
        }
        playbackController.onTrackDisliked(track.idString)
    }

    private suspend fun flushPendingReactions() {
        try {
            withContext(Dispatchers.IO) { libraryRepository.flushPendingReactions() }
        } catch (_: CancellationException) {
            // A stale login cancels its own delivery, not the long-lived link observer.
            currentCoroutineContext().ensureActive()
        } catch (e: Exception) {
            Log.w(TAG, "Saved reactions stay for the next time", e)
        }
    }

    private fun stationId(track: TrackDetailsDto) = track.idString.removePrefix("radio_")

    private companion object {
        const val TAG = "TrackReactions"
    }
}

internal fun heartKeys(tracks: Set<String>, albums: List<AlbumDto>, parts: List<TrackDetailsDto> = emptyList()): Set<String> {
    val spoken = albums.filter { it.kind != AlbumKind.MUSIC }.mapNotNull { it.likeKey } + parts.map { it.likeKey }
    return if (spoken.isEmpty()) tracks else tracks + spoken
}
