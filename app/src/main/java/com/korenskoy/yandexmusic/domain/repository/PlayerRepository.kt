package com.korenskoy.yandexmusic.domain.repository

import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

/** Codec and bitrate observed by the player for the active stream. */
data class DetectedAudioFormat(
    val trackId: String,
    val codec: String,
    val bitrateKbps: Int
)

/** Per-track positive boost and speech AGC configuration for quiet radio stations. */
data class TrackBoost(
    val boostDb: Float,
    val speechAgc: Boolean = false
)

/** Playback failure of the active track; [positionMs] lets the controller retry from the same place. */
data class PlaybackFailure(
    val trackId: String,
    val positionMs: Long,
    val reason: String,
    /** The server the failed stream came from (null for a file or a copy): checked when the service still answers. */
    val streamHost: String? = null
)

/**
 * An offer to start a crossfade (positive remaining time) or a natural end (zero).
 * The controller accepts on the player thread, after consulting the latest queue.
 * Ignoring an offer leaves the natural end armed.
 */
class TrackEndSignal(val trackId: String, val remainingMs: Long, val accept: () -> Boolean)

interface PlayerRepository {
    val currentTrackId: StateFlow<String?>
    /** True while the user intends playback (playWhenReady), including buffering — drives the Play/Pause icon. */
    val isPlaying: StateFlow<Boolean>
    /** True while playback is requested but audio is not yet rendering. */
    val isBuffering: StateFlow<Boolean>
    /** The track one actually hears now: during a crossfade's wait still the previous one; null in silence. */
    val soundingTrackId: StateFlow<String?>
    val progress: StateFlow<Long>
    val trackEndedEvent: Flow<TrackEndSignal>
    /** Main thread. Capture an outstanding natural end for a pause that can later be resumed. */
    fun endBeforePause(): TrackEndSignal? = null
    val prepareNextTrackEvent: Flow<Unit>
    val skipNextEvent: Flow<Unit>
    val skipPrevEvent: Flow<Unit>
    val playbackErrorEvent: Flow<PlaybackFailure>
    val activePlayerState: StateFlow<ExoPlayer>
    val activeSlot: Int get() = 0
    val duckMultiplier: Float get() = 1f
    /** Milliseconds since the active processor received a buffer, or -1 when unavailable. */
    val audioFeedAgeMs: Long get() = -1
    /** Main thread only. The session must detach from the old player before it is stopped. */
    var onSessionPlayerChanged: ((ExoPlayer) -> Unit)?
    /** A silent incoming slot was paused without a native playWhenReady change. */
    val pausedHandoffs: Flow<ExoPlayer> get() = emptyFlow()
    val detectedAudioFormat: StateFlow<DetectedAudioFormat?> get() = MutableStateFlow(null)
    /** Live ICY stream title decoded from radio metadata (null when absent or playing non-radio). */
    val radioNowPlaying: StateFlow<String?> get() = MutableStateFlow(null)
    /** True while a crossfade's incoming player is buffered silently before taking over. */
    val isAwaitingIncoming: Boolean get() = false

    /**
     * Starts [trackId]. With [crossfade] the currently audible track keeps playing until the new one
     * is ready, then both are blended over [com.korenskoy.yandexmusic.data.repository.PlayerRepositoryImpl.CROSSFADE_DURATION_MS].
     */
    fun playTrack(
        trackId: String,
        url: String,
        title: String?,
        artist: String?,
        coverUrl: String?,
        crossfade: Boolean = true,
        startPositionMs: Long = 0L,
        albumTitle: String? = null
    )
    fun prepareNextTrack(trackId: String, url: String, title: String?, artist: String?, coverUrl: String?, albumTitle: String? = null)

    /**
     * The playing track goes on from another source (its copy in the cache, a light stream) at the same
     * second, with a short crossfade. [onReady] runs on Main just before committing the switch.
     * Returning false keeps the existing player and discards the prepared source.
     */
    fun switchSource(
        trackId: String, url: String, title: String?, artist: String?, coverUrl: String?, albumTitle: String? = null,
        onReady: () -> Boolean = { true }
    ) = Unit

    /** Music in hand ahead of the playing position; as good as unlimited when unknown. */
    val bufferedAheadMs: Long get() = Long.MAX_VALUE

    /** The server the playing track streams from; null for a file, a copy or nothing. */
    val currentStreamHost: String? get() = null

    /** Waiting after a seek: the listener asked for it, it is no stop of the music. */
    val waitsAfterSeek: Boolean get() = false

    /** A track change (a crossfade, its wait) or a source switch is under way: the line belongs to it. */
    val inTransition: Boolean get() = false
    /** Volume multipliers by track id (1 = unchanged), for normalization; a track not listed plays as is. */
    fun setTrackGains(gains: Map<String, Float>)
    /** Per-track positive DSP boost (dB) and speech AGC; a track not listed stays in bit-perfect bypass. */
    fun setTrackBoosts(boosts: Map<String, TrackBoost>) = Unit

    /** Forgets the warmed-up next track: what it was prepared with no longer holds. */
    fun dropStandby()
    fun pause()
    /** Mutes audio output immediately (< 10ms) and pauses without crossfade restore (voice assistant / call focus). */
    fun pauseImmediatelySilent() = pause()
    /** Lowers the volume to silence over [durationMs], then pauses (sleep timer). */
    fun fadeOutAndPause(durationMs: Long)
    /** Cancels an active sleep-timer fade-out and restores the active player's volume to full. */
    fun cancelFadeAndRestoreVolume() = Unit
    /** Resumes the loaded item. Returns false when nothing is loaded and the caller must start the track itself. */
    fun resume(): Boolean
    fun seekTo(position: Long)
    /** Reopen the same item on a complete local copy, keeping the queue and play/pause intent. */
    fun seekOnCopy(position: Long, uri: String): Boolean = false
    fun setDucked(ducked: Boolean)
    /** 0 disables crossfading: tracks switch immediately and play to their natural end. */
    fun setCrossfadeDuration(durationMs: Long)
    fun triggerSkipNext()
    fun triggerSkipPrev()
    fun stop()
    /** Close the radio socket but keep the paused station in the media session. */
    fun stopForRadioPause() = stop()
    fun release()
    fun getPlayer(): Player
}
