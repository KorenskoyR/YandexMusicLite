package com.korenskoy.yandexmusic.data.repository

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import com.korenskoy.yandexmusic.domain.repository.DetectedAudioFormat
import com.korenskoy.yandexmusic.domain.repository.TrackBoost
import com.korenskoy.yandexmusic.data.player.BoostConfig
import java.util.concurrent.atomic.AtomicReference
import androidx.media3.exoplayer.audio.AudioSink
import com.korenskoy.yandexmusic.data.player.OutputWatch
import com.korenskoy.yandexmusic.data.player.AfterRest
import com.korenskoy.yandexmusic.data.player.AudioFlow
import com.korenskoy.yandexmusic.data.player.StopCause
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.common.util.UnstableApi
import androidx.annotation.OptIn
import com.korenskoy.yandexmusic.data.local.LocalArtProvider
import androidx.media3.common.PlaybackException
import com.korenskoy.yandexmusic.data.player.PlaybackJournal
import com.korenskoy.yandexmusic.data.player.FocusEvent
import com.korenskoy.yandexmusic.data.player.PlaybackWakeLockHelper
import androidx.core.net.toUri
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.Player
import androidx.media3.extractor.metadata.icy.IcyInfo
import androidx.media3.exoplayer.ExoPlayer
import com.korenskoy.yandexmusic.data.local.LocalRules
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager
import com.korenskoy.yandexmusic.domain.repository.PlaybackFailure
import com.korenskoy.yandexmusic.domain.repository.PlayerRepository
import com.korenskoy.yandexmusic.domain.repository.TrackEndSignal
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Dual-ExoPlayer engine. One player is active (audible), the other is a standby used for
 * preloading the next track and as the incoming side of a crossfade.
 *
 * All player access happens on the main thread.
 */
class PlayerRepositoryImpl(
    private val playerA: ExoPlayer,
    private val playerB: ExoPlayer,
    private val preloadManager: TrackPreloadManager,
    private val wakeLockHelper: PlaybackWakeLockHelper,
    private val journal: PlaybackJournal = PlaybackJournal(),
    /** Reads a cover of the user's own music (this app's own address) as a picture. */
    private val readArtwork: (String) -> ByteArray? = { null },
    /** When each player last handed sound on to the output (A, B); empty — not watched. */
    private val flows: List<AudioFlow> = emptyList(),
    /** Where the sound goes now, for the journal. */
    private val outputRoute: () -> String = { "" },
    /** Optional unauthenticated artwork fetcher for remote cover URLs (used by OEM head units that don't fetch artworkUri). */
    private val fetchArtwork: suspend (String) -> ByteArray? = { null },
    /** Per-player DSP loudness boost + speech AGC slots ahead of the equalizer. */
    private val boostRefs: List<AtomicReference<BoostConfig>> = emptyList(),
    /** Tracks device sleep across pauses so a stale zero-volume player reopens its AudioTrack on return. */
    private val afterRest: AfterRest = AfterRest()
) : PlayerRepository {

    private val mediaItems by lazy { TrackMediaItemFactory(scope, readArtwork, fetchArtwork) }

    // The output that stops taking sound and the position that jumps back: what the journal could not see
    private val outputMonitor = OutputMonitor(flows, outputRoute, journal)
    /** Wall-clock (elapsedRealtime) when each player last transitioned into active audible playback. */
    private val playbackStartedAtMs = longArrayOf(0L, 0L)

    private val _currentTrackId = MutableStateFlow<String?>(null)
    override val currentTrackId: StateFlow<String?> = _currentTrackId.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    override val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _isBuffering = MutableStateFlow(false)
    override val isBuffering: StateFlow<Boolean> = _isBuffering.asStateFlow()

    private val _soundingTrackId = MutableStateFlow<String?>(null)
    override val soundingTrackId: StateFlow<String?> = _soundingTrackId.asStateFlow()

    private val _progress = MutableStateFlow(0L)
    override val progress: StateFlow<Long> = _progress.asStateFlow()

    // Buffered so that events are never dropped while the collector is busy.
    private val _trackEndedEvent = MutableSharedFlow<TrackEndSignal>(extraBufferCapacity = EVENT_BUFFER)
    override val trackEndedEvent: Flow<TrackEndSignal> = _trackEndedEvent.asSharedFlow()

    private val _prepareNextTrackEvent = MutableSharedFlow<Unit>(extraBufferCapacity = EVENT_BUFFER)
    override val prepareNextTrackEvent: Flow<Unit> = _prepareNextTrackEvent.asSharedFlow()

    private val _skipNextEvent = MutableSharedFlow<Unit>(extraBufferCapacity = EVENT_BUFFER)
    override val skipNextEvent: Flow<Unit> = _skipNextEvent.asSharedFlow()

    private val _skipPrevEvent = MutableSharedFlow<Unit>(extraBufferCapacity = EVENT_BUFFER)
    override val skipPrevEvent: Flow<Unit> = _skipPrevEvent.asSharedFlow()

    private val _playbackErrorEvent = MutableSharedFlow<PlaybackFailure>(extraBufferCapacity = EVENT_BUFFER)
    override val playbackErrorEvent: Flow<PlaybackFailure> = _playbackErrorEvent.asSharedFlow()

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "Unhandled player coroutine error", e)
        }
    )

    // Dual-Player ping-pong: 0 -> playerA, 1 -> playerB
    private var activePlayerIndex = 0

    private val activePlayer: ExoPlayer
        get() = if (activePlayerIndex == 0) playerA else playerB

    internal fun getActivePlayer(): ExoPlayer = activePlayer

    private val standbyPlayer: ExoPlayer
        get() = if (activePlayerIndex == 0) playerB else playerA

    private val _pausedHandoffs = MutableSharedFlow<ExoPlayer>(
        extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val pausedHandoffs = _pausedHandoffs.asSharedFlow()

    private val _activePlayerState = MutableStateFlow<ExoPlayer>(playerA)
    override val activePlayerState: StateFlow<ExoPlayer> = _activePlayerState.asStateFlow()
    override var onSessionPlayerChanged: ((ExoPlayer) -> Unit)? = null

    private fun publishActivePlayer() {
        if (_activePlayerState.value !== activePlayer) journal.focusTrace.note(FocusEvent.SWITCH, activePlayerIndex)
        _activePlayerState.value = activePlayer
        onSessionPlayerChanged?.invoke(activePlayer)
    }


    private val _detectedAudioFormat = MutableStateFlow<DetectedAudioFormat?>(null)
    override val detectedAudioFormat: StateFlow<DetectedAudioFormat?> = _detectedAudioFormat.asStateFlow()

    private val _radioNowPlaying = MutableStateFlow<String?>(null)
    override val radioNowPlaying: StateFlow<String?> = _radioNowPlaying.asStateFlow()

    /** Player fading out during a crossfade; null when no crossfade is running. */
    private var outgoingPlayer: ExoPlayer? = null

    /**
     * The incoming track of a crossfade is held silent until it has enough to sound without a stop; it still
     * counts as playing, so nothing on the screen flickers to "paused" meanwhile.
     */
    @Volatile
    private var awaitingIncoming = false
    override val isAwaitingIncoming: Boolean get() = awaitingIncoming

    @Volatile
    private var bufferedAhead = Long.MAX_VALUE
    override val bufferedAheadMs: Long get() = bufferedAhead
    private var crossfadeJob: Job? = null
    private var playJob: Job? = null
    private var prepareJob: Job? = null
    private var switchJob: Job? = null
    private var preloadedTrackId: String? = null

    // Volume requested by the crossfade, before ducking is applied.
    private val logicalVolume = floatArrayOf(1f, 1f)
    private var duckFactor = 1f
    override val activeSlot: Int get() = activePlayerIndex
    override val duckMultiplier: Float get() = duckFactor
    override val audioFeedAgeMs: Long
        get() {
            val last = flows.getOrNull(activePlayerIndex)?.lastFedAtMs ?: return -1
            return if (last > 0) (SystemClock.elapsedRealtime() - last).coerceAtLeast(0L) else -1
        }
    @Volatile
    private var trackGains: Map<String, Float> = emptyMap()
    @Volatile
    private var trackBoosts: Map<String, TrackBoost> = emptyMap()

    private fun gainOf(player: ExoPlayer): Float = player.currentMediaItem?.mediaId?.let { trackGains[it] } ?: 1f

    private val isCrossfading: Boolean
        get() = crossfadeJob?.isActive == true

    private fun ensureActiveLogicalVolumeFull(player: ExoPlayer = activePlayer) {
        if (isCrossfading || outgoingPlayer != null || awaitingIncoming) return
        val idx = indexOf(player)
        logicalVolume[idx] = 1f
        applyVolume(player)
    }

    /** The volume the player should have now: crossfade position × ducking × the track's normalization. */
    private fun applyVolume(player: ExoPlayer) {
        val idx = indexOf(player)
        player.volume = (logicalVolume[idx] * duckFactor * gainOf(player)).coerceIn(0f, 1f)
        val boost = player.currentMediaItem?.mediaId?.let { trackBoosts[it] }
        boostRefs.getOrNull(idx)?.set(boost?.let { BoostConfig(it.boostDb, it.speechAgc) } ?: BoostConfig())
    }

    override fun setTrackGains(gains: Map<String, Float>) {
        trackGains = gains
        scope.launch {
            applyVolume(playerA)
            applyVolume(playerB)
        }
    }

    override fun setTrackBoosts(boosts: Map<String, TrackBoost>) {
        trackBoosts = boosts
        scope.launch {
            applyVolume(playerA)
            applyVolume(playerB)
        }
    }
    private var crossfadeDurationMs = CROSSFADE_DURATION_MS

    private var lastSeekTimestamp = 0L

    /** Asked to go to another second, and not ready there yet: a wait the listener asked for, not a stop. */
    private var waitingAfterSeek = false
    override val waitsAfterSeek: Boolean get() = waitingAfterSeek
    private var pendingSeekPosition = -1L
    private var hasEmittedPrepareForCurrent = false
    private val trackEnd = TrackEndGate()

    init {
        setupPlayerListener(playerA, 0)
        setupPlayerListener(playerB, 1)

        scope.launch {
            var lastWakeRefreshAt = SystemClock.elapsedRealtime()
            while (isActive) {
                val currentP = activePlayer
                // The track that plays now, or the one a crossfade waits for: never the previous one, loaded to
                // its end long ago — the cache would take the line from the new track at its start
                if (currentP.isPlaying || awaitingIncoming) bufferedAhead = aheadOf(currentP)
                if (currentP.isPlaying) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastWakeRefreshAt >= WAKE_LOCK_REFRESH_MS) {
                        lastWakeRefreshAt = now
                        val renewal = wakeLockHelper.renewPlaybackLock()
                        journal.record(PlaybackJournal.Kind.SERVICE, detail = "playbackWakeLock=${renewal.name}")
                    }
                    journal.addPlayed(PROGRESS_INTERVAL_MS)
                    updateProgress(currentP, now)
                    checkTransitionTriggers(currentP)
                    outputMonitor.tick(currentP, indexOf(currentP), outgoingPlayer != null || awaitingIncoming)
                    delay(PROGRESS_INTERVAL_MS)
                } else {
                    outputMonitor.flushAndReset(currentP)
                    delay(IDLE_INTERVAL_MS)
                }
            }
        }
    }

    override val inTransition: Boolean get() = outgoingPlayer != null || awaitingIncoming || switchingSource

    override val currentStreamHost: String? get() = streamHostOf(activePlayer)

    private fun updateProgress(player: ExoPlayer, now: Long) {
        val position = player.currentPosition
        journal.focusTrace.position(activePlayerIndex, position, now)
        if (SystemClock.elapsedRealtime() - lastSeekTimestamp < 600L && pendingSeekPosition >= 0L) {
            // Ignore stale positions reported right after a seek until the player catches up.
            if (abs(position - pendingSeekPosition) < 400L) {
                pendingSeekPosition = -1L
                _progress.value = position
            }
        } else {
            pendingSeekPosition = -1L
            _progress.value = position
        }
    }

    private fun checkTransitionTriggers(player: ExoPlayer) {
        if (outgoingPlayer != null) return
        val (shouldPrepare, shouldEmitEnd) = evaluateTransitionTriggers(
            player, crossfadeDurationMs, hasEmittedPrepareForCurrent, trackEnd.handled
        )
        if (shouldPrepare) {
            hasEmittedPrepareForCurrent = true
            _prepareNextTrackEvent.tryEmit(Unit)
        }
        if (shouldEmitEnd) offerEnd(player, (player.duration - player.currentPosition).coerceAtLeast(1L))
    }

    override fun endBeforePause(): TrackEndSignal? {
        val player = activePlayer
        val id = player.currentMediaItem?.mediaId ?: return null
        if (trackEnd.handled || !player.playWhenReady || player.playbackState != Player.STATE_ENDED) return null
        // Compete with the original offer in the same generation. A seek or replay invalidates both.
        return trackEnd.offer(id, 0L) {
            val valid = player === activePlayer && !player.playWhenReady && player.playbackState == Player.STATE_ENDED
            if (valid) wakeLockHelper.acquireTransitionLock(30_000L)
            valid
        }
    }

    private fun offerEnd(player: ExoPlayer, remainingMs: Long) {
        val id = player.currentMediaItem?.mediaId ?: return
        if (trackEnd.handled) return
        _trackEndedEvent.tryEmit(trackEnd.offer(id, remainingMs) {
            val valid = player === activePlayer && player.playWhenReady &&
                (if (remainingMs > 0) player.isPlaying else player.playbackState == Player.STATE_ENDED)
            if (valid) wakeLockHelper.acquireTransitionLock(30_000L)
            valid
        })
    }

    @OptIn(UnstableApi::class)
    private fun setupPlayerListener(player: ExoPlayer, playerIdx: Int) {
        // The device did not keep up with the sound (a busy processor, not the link)
        player.addAnalyticsListener(
            buildPlayerAnalyticsListener(
                player = player,
                isActive = { player === activePlayer },
                isAudiblePlayer = { player === activePlayer || player === outgoingPlayer },
                isStandby = { player === standbyPlayer && player !== outgoingPlayer },
                startedAtProvider = { playbackStartedAtMs[playerIdx] },
                currentTrackIdProvider = { _currentTrackId.value },
                detectedFormatProvider = { _detectedAudioFormat.value },
                onUnderrun = { title, bufferMs, feedMs ->
                    journal.recordUnderrun(title, bufferSizeMs = bufferMs, elapsedSinceLastFeedMs = feedMs)
                },
                onAudioError = { kind, err ->
                    journal.record(
                        PlaybackJournal.Kind.NON_FATAL,
                        title = player.mediaMetadata.title?.toString(),
                        detail = "$kind: ${err.javaClass.simpleName}: ${err.message}"
                    )
                },
                onStandbyOutputOpened = outputMonitor::markStandbyOpened,
                onDetectedFormat = { _detectedAudioFormat.value = it }
            )
        )
        player.addListener(
            buildPlayerEventListener(
                player = player,
                playerIdx = playerIdx,
                isActive = { playerIdx == activePlayerIndex },
                isOutgoing = { player === outgoingPlayer },
                isAwaitingIncoming = { awaitingIncoming },
                hasEmittedTrackEnded = { trackEnd.handled },
                onMediaTransition = {
                    if (playerIdx == activePlayerIndex) {
                        journal.focusTrace.note(FocusEvent.TRACK)
                        outputMonitor.flushAndReset(player)
                        _radioNowPlaying.value = null
                    }
                    applyVolume(player)
                    wakeLockHelper.refreshPlaybackLock()
                },
                onPlayingStateChanged = { isPlaying ->
                    if (isPlaying) {
                        if (playbackStartedAtMs[playerIdx] == 0L) playbackStartedAtMs[playerIdx] = SystemClock.elapsedRealtime()
                    } else {
                        playbackStartedAtMs[playerIdx] = 0L
                        if (playerIdx == activePlayerIndex) afterRest.onPaused()
                    }
                    refreshPlaybackState()
                    if (isPlaying && playerIdx == activePlayerIndex) {
                        journal.focusTrace.note(FocusEvent.PLAYING, playerIdx)
                        val wasZeroVolume = player.volume <= 0f
                        val restedMs = afterRest.staleFor()
                        afterRest.onPlaying()
                        val steadyPlayback = !isCrossfading && outgoingPlayer == null && !awaitingIncoming
                        if (steadyPlayback) ensureActiveLogicalVolumeFull(player)
                        val logical = logicalVolume[playerIdx]
                        val duck = duckFactor
                        journal.onPlaying(
                            player.mediaMetadata.title?.toString(),
                            volumeDetailProvider = { journal.formatVolumeSnapshot(logical, duck) }
                        )
                        if (wasZeroVolume && restedMs != null && steadyPlayback) {
                            reopenAfterRestIfLoaded(player, restedMs)
                        }
                    }
                    if (isPlaying && playerIdx == activePlayerIndex && outgoingPlayer == null) wakeLockHelper.releaseTransitionLock()
                },
                onRefreshState = {
                    refreshPlaybackState()
                    if (playerIdx == activePlayerIndex && journal.focusTrace.active()) {
                        when (player.playbackState) {
                            Player.STATE_BUFFERING -> journal.focusTrace.note(FocusEvent.BUFFER)
                            Player.STATE_READY -> journal.focusTrace.note(FocusEvent.READY)
                            Player.STATE_IDLE -> journal.focusTrace.note(FocusEvent.IDLE)
                            Player.STATE_ENDED -> journal.focusTrace.note(FocusEvent.ENDED)
                        }
                    }
                },
                onPaused = { title, outputGone -> journal.onPaused(title, outputGone = outputGone) },
                onClearWaitingSeek = { waitingAfterSeek = false },
                onTrackEnded = { offerEnd(player, 0L) },
                onEvictUrl = { preloadManager.evictUrl(it) },
                onOutgoingError = {
                    player.stop()
                    player.clearMediaItems()
                    outgoingPlayer = null
                    setVolume(activePlayer, 1f)
                },
                onActiveError = { error ->
                    journal.focusTrace.note(FocusEvent.ERROR, error.errorCode)
                    val failedId = _currentTrackId.value ?: player.currentMediaItem?.mediaId ?: return@buildPlayerEventListener
                    wakeLockHelper.releaseTransitionLock()
                    _playbackErrorEvent.tryEmit(
                        PlaybackFailure(failedId, player.currentPosition.coerceAtLeast(0L), error.errorCodeName, streamHostOf(player))
                    )
                },
                onStandbyError = {
                    if (preloadedTrackId == player.currentMediaItem?.mediaId) preloadedTrackId = null
                    player.stop()
                    player.clearMediaItems()
                },
                onActiveDiscontinuity = { isSeek, posMs ->
                    journal.focusTrace.note(FocusEvent.DISCONTINUITY)
                    outputMonitor.flushAndReset(player)
                    if (isSeek) {
                        pendingSeekPosition = -1L
                        _progress.value = posMs
                        if (player.playbackState == Player.STATE_READY) waitingAfterSeek = false
                    }
                },
                onSuppressionChanged = { reason -> recordSuppression(journal, player.mediaMetadata.title?.toString(), reason) },
                onIcyTitle = { rawTitle ->
                    val cleaned = LocalRules.fixEncoding(rawTitle).trim().takeIf { it.isNotEmpty() }
                    _radioNowPlaying.value = cleaned
                }
            )
        )
    }

    private fun refreshPlaybackState() {
        val p = activePlayer
        val wantsToPlay = (p.playWhenReady || awaitingIncoming) &&
            p.playerError == null &&
            p.mediaItemCount > 0 &&
            p.playbackState != Player.STATE_ENDED
        _isPlaying.value = wantsToPlay
        wakeLockHelper.setPlaying(wantsToPlay)
        // Kept on the device: the app closed while this is on was closed by Android
        journal.setPlaying(wantsToPlay)
        // Only a real STATE_BUFFERING counts as loading: a paused-but-wants-to-play limbo (focus loss) is not a
        // spinner, otherwise the indicator sticks when playback is interrupted mid-start.
        val outgoing = outgoingPlayer
        val tailSounds = awaitingIncoming && outgoing != null && outgoing.isPlaying
        _isBuffering.value = wantsToPlay && !tailSounds && p.playbackState == Player.STATE_BUFFERING
        _soundingTrackId.value = when {
            outgoing != null && outgoing.isPlaying && (awaitingIncoming || !p.isPlaying) -> outgoing.currentMediaItem?.mediaId
            p.isPlaying -> p.currentMediaItem?.mediaId
            else -> null
        }
    }

    override fun getPlayer(): Player = activePlayer

    private suspend fun resolvePlayUri(trackId: String, url: String): String? {
        // The user's own music: the file itself, never a link of the service
        if (trackId.startsWith("local_")) return url.takeIf { it.isNotBlank() }
        // The Downloads queue already selected this document off the main thread. A detached
        // USB drive must surface as a read error, never a request to find a replacement stream.
        if (url.startsWith("content:") || url.startsWith("file:")) {
            return url.takeIf { preloadManager.acceptsLocalLocation(trackId, it) }
        }
        if (com.korenskoy.yandexmusic.data.censor.CensorBypassRepository.isBypassUrl(url)) return url
        val local = withContext(Dispatchers.IO) { preloadManager.selectedPlayableUri(trackId) }
        if (local != null) return local
        preloadManager.selectedPlaybackUrl(trackId, url)?.let { return it }
        // No link was asked for because the track counted as downloaded, and its copy is gone (the card or the
        // flash drive was taken out): it plays from the network instead of failing
        return if (trackId.startsWith("radio_")) null else preloadManager.playbackLocation(trackId, allowBypass = true)
    }

    override fun prepareNextTrack(trackId: String, url: String, title: String?, artist: String?, coverUrl: String?, albumTitle: String?) {
        if (preloadedTrackId == trackId || outgoingPlayer != null || switchingSource) return
        journal.focusTrace.note(FocusEvent.PREPARE)
        prepareJob?.cancel()
        prepareJob = scope.launch {
            val playUri = resolvePlayUri(trackId, url) ?: return@launch
            // State may have changed while the URL was resolving.
            if (outgoingPlayer != null || switchingSource || _currentTrackId.value == trackId) return@launch

            val standby = standbyPlayer
            standby.stop()
            setVolume(standby, 0f)
            standby.playWhenReady = false
            standby.setMediaItem(mediaItems.build(trackId, playUri, title, artist, coverUrl, albumTitle), 0L)
            applyVolume(standby)
            standby.prepare()
            preloadedTrackId = trackId
            Log.d(TAG, "Preloaded warm standby player with trackId = $trackId")
        }
    }

    override fun dropStandby() {
        prepareJob?.cancel()
        prepareJob = null
        scope.launch {
            if (outgoingPlayer != null || switchingSource) return@launch
            preloadedTrackId = null
            hasEmittedPrepareForCurrent = false
            standbyPlayer.stop()
            standbyPlayer.clearMediaItems()
        }
    }

    override fun playTrack(
        trackId: String,
        url: String,
        title: String?,
        artist: String?,
        coverUrl: String?,
        crossfade: Boolean,
        startPositionMs: Long,
        albumTitle: String?
    ) {
        playJob?.cancel()
        prepareJob?.cancel()
        prepareJob = null
        switchJob?.cancel()
        switchJob = null
        fadeJob?.cancel()
        fadeJob = null
        if (!crossfade) ensureActiveLogicalVolumeFull()
        playJob = scope.launch {
            val playUri = resolvePlayUri(trackId, url)
            if (playUri == null) {
                Log.w(TAG, "playUri is blank for track $trackId")
                _playbackErrorEvent.tryEmit(PlaybackFailure(trackId, startPositionMs, "EMPTY_URL"))
                return@launch
            }
            startTransition(mediaItems.build(trackId, playUri, title, artist, coverUrl, albumTitle), crossfade, startPositionMs)
        }
    }

    /** Switches the audible track on the main thread. */
    private suspend fun startTransition(item: MediaItem, crossfade: Boolean, startPositionMs: Long) {
        val trackId = item.mediaId
        // A crossfade that is still running (rapid skipping): fade its outgoing side out quickly instead of
        // cutting it, and keep the current track's volume to fade from.
        fadeOutRunningCrossfade()

        hasEmittedPrepareForCurrent = false
        trackEnd.reset()
        pendingSeekPosition = -1L
        lastSeekTimestamp = 0L
        waitingAfterSeek = false
        _currentTrackId.value = trackId
        _detectedAudioFormat.value = null
        _progress.value = startPositionMs
        // Nothing of the new track is in hand yet: the cache waits until it has its own buffer
        bufferedAhead = 0L

        val current = activePlayer
        val incoming = standbyPlayer
        // An end reported while this slot was on standby was intentionally ignored. Setting
        // playWhenReady on that ended item would neither start playback nor deliver a new end.
        val reusePreloaded = preloadedTrackId == trackId &&
            incoming.currentMediaItem?.mediaId == trackId &&
            incoming.currentMediaItem?.localConfiguration?.uri == item.localConfiguration?.uri &&
            incoming.playerError == null &&
            incoming.playbackState != Player.STATE_IDLE && incoming.playbackState != Player.STATE_ENDED
        preloadedTrackId = null

        if (reusePreloaded) {
            if (startPositionMs > 0L) incoming.seekTo(startPositionMs)
        } else {
            incoming.stop()
            incoming.setMediaItem(item, startPositionMs)
            applyVolume(incoming)
            incoming.prepare()
        }

        val isCurrentAudible = current.isPlaying && current.playerError == null
        activePlayerIndex = 1 - activePlayerIndex
        playbackStartedAtMs[activePlayerIndex] = 0L

        if (crossfade && isCurrentAudible && crossfadeDurationMs > 0L) {
            wakeLockHelper.acquireTransitionLock(30_000L)
            outgoingPlayer = current
            setVolume(incoming, 0f)
            // Silent and still until it can sound without a stop; the outgoing track plays its tail meanwhile
            awaitingIncoming = true
            incoming.playWhenReady = false
            publishActivePlayer()
            crossfadeJob = scope.launch { runCrossfade(current, incoming) }
        } else {
            // No overlap. Publish a ready or buffering item before clearing the previous timeline.
            setVolume(current, 0f)
            setVolume(incoming, 1f)
            incoming.playWhenReady = true
            publishActivePlayer()
            current.stop()
            current.clearMediaItems()
            setVolume(current, 1f)
        }
        refreshPlaybackState()
    }

    /**
     * Keeps [outgoing] audible while [incoming] gets ready: ready to play, and with a few seconds in hand or all
     * of it loaded. Then blends them with an equal-power curve (cos² + sin² = 1) so the loudness stays even.
     * When the next track came too late and the previous one has already ended, it fades in quickly instead:
     * no silence, no slow quiet start.
     */
    private suspend fun runCrossfade(outgoing: ExoPlayer, incoming: ExoPlayer) {
        try {
            val waitStart = SystemClock.elapsedRealtime()
            while (incoming.playbackState != Player.STATE_READY) {
                if (incoming.playerError != null) {
                    return // reported by the listener
                }
                if (SystemClock.elapsedRealtime() - waitStart > INCOMING_READY_TIMEOUT_MS) {
                    incoming.playWhenReady = true
                    val id = incoming.currentMediaItem?.mediaId ?: return
                    Log.w(TAG, "Incoming track $id did not start in time")
                    _playbackErrorEvent.tryEmit(PlaybackFailure(id, 0L, "READY_TIMEOUT"))
                    return
                }
                delay(WAIT_STEP_MS)
            }
            // A little more in hand while the previous track still has its tail to play
            fun shortOfSound() = incoming.isLoading && incoming.totalBufferedDuration < CROSSFADE_HEADROOM_MS
            while (outgoing.isPlaying && shortOfSound() && SystemClock.elapsedRealtime() - waitStart < INCOMING_READY_TIMEOUT_MS) {
                delay(WAIT_STEP_MS)
            }

            val late = !outgoing.isPlaying
            awaitingIncoming = false
            incoming.playWhenReady = true
            refreshPlaybackState()
            journal.record(if (late) PlaybackJournal.Kind.CROSSFADE_LATE else PlaybackJournal.Kind.CROSSFADE, incoming.mediaMetadata.title?.toString())

            if (late) {
                fadePlayerVolume(incoming, from = 0f, to = 1f, durationMs = LATE_FADE_IN_MS, ::setVolume)
            } else {
                equalPowerFade(outgoing, incoming, logicalVolume[indexOf(outgoing)], crossfadeDurationMs, ::setVolume)
            }
        } finally {
            awaitingIncoming = false
            if (outgoingPlayer === outgoing) {
                outgoingPlayer = null
                outgoing.stop()
                outgoing.clearMediaItems()
                setVolume(outgoing, 1f)
            }
            setVolume(incoming, 1f)
            wakeLockHelper.releaseTransitionLock()
        }
    }

    /**
     * The playing track goes on from another source — its copy in the cache or a light stream — at the same
     * second, with a [SOURCE_SWITCH_FADE_MS] crossfade, so the change is not heard. Nothing happens when the
     * track changed meanwhile or the new source does not get ready in time: the old one plays on.
     */
    override fun switchSource(
        trackId: String, url: String, title: String?, artist: String?, coverUrl: String?, albumTitle: String?,
        onReady: () -> Boolean
    ) {
        if (switchingSource) return
        switchingSource = true
        switchJob?.cancel()
        switchJob = scope.launch {
            val alignment = flows.getOrNull(activePlayerIndex)?.sourceAlignment
            alignment?.start()
            try {
                switchTo(trackId, url, title, artist, coverUrl, albumTitle, onReady)
            } finally {
                alignment?.stop()
                switchingSource = false
            }
        }
    }

    /** The standby player is busy with a source switch: the next track waits for it. */
    private var switchingSource = false

    // The playing position can stay unchanged for several polls while audio keeps moving.
    // Wait for a fresh sample, then prepare a point the old source will reach during the seek.
    // Never extrapolate when paused, rebuffering or close to the end of the buffered audio.
    @OptIn(UnstableApi::class)
    private suspend fun alignSource(
        current: ExoPlayer,
        incoming: ExoPlayer,
        stillWanted: () -> Boolean,
        awaitReady: suspend () -> Boolean
    ): Boolean {
        val previous = current.currentPosition
        val alignment = flows.getOrNull(indexOf(current))?.sourceAlignment
        val until = SystemClock.elapsedRealtime() + SOURCE_SAMPLE_TIMEOUT_MS
        // Position can advance before the audio thread confirms the output clock.
        // Never delay an urgent fallback just to obtain a second sample.
        fun pending(): Boolean {
            if (alignment?.pending() != true || current.playbackParameters.speed != 1f || current.skipSilenceEnabled) return false
            return aheadOf(current) > SOURCE_SAMPLE_TIMEOUT_MS + SOURCE_SEEK_LEAD_MS + SOURCE_SWITCH_FADE_MS
        }
        while (current.isPlaying && aheadOf(current) > SOURCE_SWITCH_FADE_MS) {
            if (current.currentPosition != previous && !pending()) break
            if (SystemClock.elapsedRealtime() >= until) break
            if (!stillWanted()) return false
            delay(SOURCE_SAMPLE_STEP_MS)
        }
        val position = current.currentPosition
        val speed = current.playbackParameters.speed
        val lead = (SOURCE_SEEK_LEAD_MS * speed).toLong()
        val advancing = current.isPlaying && position > previous &&
            aheadOf(current) > lead + SOURCE_SWITCH_FADE_MS &&
            current.duration > position + lead + SOURCE_SWITCH_FADE_MS
        fun offsetNow(): Long {
            if (!current.isPlaying || current.playbackParameters.speed != 1f || current.skipSilenceEnabled) return 0L
            return alignment?.offset(SystemClock.elapsedRealtime()) ?: 0L
        }
        fun usableOffset(): Long {
            if (!advancing) return 0L
            val remaining = minOf(aheadOf(current), current.duration - current.currentPosition)
            return offsetNow().takeIf { remaining > it + lead + SOURCE_SWITCH_FADE_MS } ?: 0L
        }
        var offset = usableOffset()
        val target = if (advancing) position + lead + offset else position
        val deadline = SystemClock.elapsedRealtime() + SOURCE_SEEK_LEAD_MS
        incoming.seekTo(target)
        if (!awaitReady()) return false
        if (advancing) {
            delay((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            if (!stillWanted()) return false
        }
        // The confirmation may have arrived during the seek. Include it in the final
        // position check, but never replace a previously confirmed gap with zero.
        if (advancing && offset == 0L) {
            // A single large gap is only a warning. Allow one more sampling interval
            // while the first source is safe, or keep it if the reading stays ambiguous.
            val confirmUntil = deadline + SOURCE_SAMPLE_TIMEOUT_MS
            while (current.isPlaying && pending() && alignment?.confirming() == true) {
                if (!stillWanted() || SystemClock.elapsedRealtime() >= confirmUntil) return false
                delay(SOURCE_SAMPLE_STEP_MS)
            }
            offset = usableOffset()
        }
        // A slow seek or an interruption can invalidate the target. Recheck once, then keep
        // the old source if the replacement still cannot catch up.
        fun aligned() = offset == 0L || abs(offsetNow() - offset) <= SOURCE_MAX_LAG_MS
        if (!aligned()) return false
        val now = current.currentPosition + offset
        fun interrupted() = now != target && (!current.isPlaying || current.playbackParameters.speed != speed)
        if (now > target + SOURCE_MAX_LAG_MS || interrupted()) {
            incoming.seekTo(now)
            if (!awaitReady() || current.currentPosition + offset > now + SOURCE_MAX_LAG_MS) return false
        }
        return stillWanted() && aligned()
    }

    @OptIn(UnstableApi::class)
    private suspend fun switchTo(
        trackId: String, url: String, title: String?, artist: String?, coverUrl: String?, albumTitle: String?,
        onReady: () -> Boolean
    ) {
        if (_currentTrackId.value != trackId || outgoingPlayer != null) return
        val playUri = resolvePlayUri(trackId, url) ?: return
        // Re-check after suspending URL resolution: track or crossfade state may have changed.
        if (_currentTrackId.value != trackId || outgoingPlayer != null) return
        val current = activePlayer
        val incoming = standbyPlayer
        var handedOff = false
        try {
            preloadedTrackId = null
            incoming.stop()
            setVolume(incoming, 0f)
            incoming.playWhenReady = false
            val item = mediaItems.build(trackId, playUri, title, artist, coverUrl, albumTitle)
            if (_currentTrackId.value != trackId || activePlayer !== current || outgoingPlayer != null) return
            incoming.setMediaItem(item, current.currentPosition)
            applyVolume(incoming)
            incoming.prepare()
            fun stillWanted() = _currentTrackId.value == trackId && activePlayer === current && outgoingPlayer == null && incoming.playerError == null
            suspend fun awaitReady(): Boolean {
                val start = SystemClock.elapsedRealtime()
                while (incoming.playbackState != Player.STATE_READY) {
                    if (!stillWanted() || SystemClock.elapsedRealtime() - start > INCOMING_READY_TIMEOUT_MS) return false
                    delay(WAIT_STEP_MS)
                }
                return stillWanted()
            }
            if (!awaitReady()) return
            if (!alignSource(current, incoming, ::stillWanted, ::awaitReady)) return
            if (current.playbackState == Player.STATE_ENDED || !onReady()) return

            val playing = current.playWhenReady
            activePlayerIndex = 1 - activePlayerIndex
            playbackStartedAtMs[activePlayerIndex] = 0L
            if (playing) {
                outgoingPlayer = current
                incoming.playWhenReady = true
            }
            publishActivePlayer()
            // Observers resolve the source from the active item when the new format arrives.
            _detectedAudioFormat.value = incoming.audioFormat?.let { format ->
                resolveDetectedAudioFormat(trackId, format.sampleMimeType, format.bitrate, format.averageBitrate)
            }
            handedOff = true
            // The standby slot went to the switch: the next track is prepared again
            hasEmittedPrepareForCurrent = false
            if (!playing) {
                current.stop()
                current.clearMediaItems()
                setVolume(current, 1f)
                setVolume(incoming, 1f)
                refreshPlaybackState()
                return
            }
            refreshPlaybackState()
            crossfadeJob = scope.launch {
                try {
                    equalPowerFade(current, incoming, logicalVolume[indexOf(current)], SOURCE_SWITCH_FADE_MS, ::setVolume)
                } finally {
                    if (outgoingPlayer === current) {
                        outgoingPlayer = null
                        current.stop()
                        current.clearMediaItems()
                        setVolume(current, 1f)
                    }
                    setVolume(incoming, 1f)
                }
            }
        } finally {
            if (!handedOff && activePlayer !== incoming) {
                incoming.stop()
                incoming.clearMediaItems()
                setVolume(incoming, 1f)
            }
        }
    }

    /**
     * The outgoing player occupies the standby slot the next track needs, so it must be released first.
     * A [QUICK_FADE_MS] fade avoids an audible click; it is stopped even if this request is superseded.
     */
    private suspend fun fadeOutRunningCrossfade() {
        val out = outgoingPlayer ?: return
        crossfadeJob?.cancel()
        crossfadeJob = null
        awaitingIncoming = false
        try {
            val startVolume = logicalVolume[indexOf(out)]
            for (step in 1..QUICK_FADE_STEPS) {
                setVolume(out, startVolume * (1f - step.toFloat() / QUICK_FADE_STEPS))
                delay(QUICK_FADE_MS / QUICK_FADE_STEPS)
            }
        } finally {
            if (outgoingPlayer === out) {
                out.stop()
                out.clearMediaItems()
                setVolume(out, 1f)
                outgoingPlayer = null
            }
        }
    }

    /** Ends a running crossfade immediately: the outgoing track is silenced, at most one track stays audible. */
    private fun finishCrossfadeNow(restoreActiveVolume: Boolean, startAwaitingIncoming: Boolean = false) {
        // On Main.immediate cancel can clear awaitingIncoming in the fade's finally block.
        val pausedWhileWaiting = awaitingIncoming && !startAwaitingIncoming && !activePlayer.playWhenReady
        crossfadeJob?.cancel()
        crossfadeJob = null
        if (awaitingIncoming) {
            awaitingIncoming = false
            if (startAwaitingIncoming) activePlayer.playWhenReady = true
        }
        if (pausedWhileWaiting) _pausedHandoffs.tryEmit(activePlayer)
        outgoingPlayer?.let { out ->
            out.stop()
            out.clearMediaItems()
            setVolume(out, 1f)
        }
        outgoingPlayer = null
        wakeLockHelper.releaseTransitionLock()
        if (restoreActiveVolume) setVolume(activePlayer, 1f)
    }

    /** A pending URI lookup or outgoing fade must not hand off to another player after a pause. */
    private fun cancelPendingPlay() {
        switchJob?.cancel()
        switchJob = null
        playJob?.cancel()
        playJob = null
    }

    override fun pause() {
        cancelPendingPlay()
        fadeJob?.cancel()
        fadeJob = null
        outputMonitor.flushAndReset(activePlayer)
        finishCrossfadeNow(restoreActiveVolume = true)
        activePlayer.pause()
        refreshPlaybackState()
    }

    override fun pauseImmediatelySilent() {
        cancelPendingPlay()
        fadeJob?.cancel()
        fadeJob = null
        outputMonitor.flushAndReset(activePlayer)
        logicalVolume[0] = 0f
        logicalVolume[1] = 0f
        playerA.volume = 0f
        playerB.volume = 0f
        finishCrossfadeNow(restoreActiveVolume = false)
        activePlayer.pause()
        refreshPlaybackState()
    }

    private var fadeJob: Job? = null

    override fun fadeOutAndPause(durationMs: Long) {
        cancelPendingPlay()
        fadeJob?.cancel()
        fadeJob = scope.launch {
            val outgoing = outgoingPlayer
            val outStart = outgoing?.let { logicalVolume[indexOf(it)] } ?: 0f
            val current = activePlayer
            val start = logicalVolume[indexOf(current)]
            val steps = (durationMs / FADE_STEP_MS).toInt().coerceAtLeast(1)
            var completed = false
            try {
                if (durationMs > 0L) stepFadeVolumes(start, outgoing, outStart, steps)
                completed = true
            } finally {
                if (completed) {
                    journal.expectPause(StopCause.SLEEP_TIMER)
                    outputMonitor.flushAndReset(activePlayer)
                    finishCrossfadeNow(restoreActiveVolume = false)
                    val target = activePlayer
                    target.pause()
                    setVolume(target, 1f)
                    refreshPlaybackState()
                }
            }
        }
    }

    private suspend fun stepFadeVolumes(start: Float, outgoing: ExoPlayer?, outStart: Float, steps: Int) {
        for (step in 1..steps) {
            val factor = 1f - step.toFloat() / steps
            setVolume(activePlayer, start * factor)
            if (outgoing != null && outgoingPlayer === outgoing) setVolume(outgoing, outStart * factor)
            delay(FADE_STEP_MS)
        }
    }

    override fun cancelFadeAndRestoreVolume() {
        val hadFade = fadeJob?.isActive == true
        fadeJob?.cancel()
        fadeJob = null
        if (hadFade) setVolume(activePlayer, 1f)
    }

    override fun resume(): Boolean {
        fadeJob?.cancel()
        fadeJob = null
        val player = activePlayer
        ensureActiveLogicalVolumeFull(player)
        if (player.mediaItemCount == 0) return false
        if (player.playerError != null || player.playbackState == Player.STATE_IDLE) {
            // The stream is dead (e.g. the signed URL expired during a long pause): let the controller re-resolve it.
            val trackId = _currentTrackId.value ?: return false
            _playbackErrorEvent.tryEmit(PlaybackFailure(trackId, player.currentPosition.coerceAtLeast(0L), "RESUME_IDLE"))
            return true
        }
        if (player.playbackState == Player.STATE_ENDED) {
            triggerSkipNext()
            return true
        }
        setVolume(player, 1f)
        player.play()
        refreshPlaybackState()
        return true
    }

    override fun stop() = stopPlayers(keepRadioItem = false)

    override fun stopForRadioPause() = stopPlayers(keepRadioItem = true)

    private fun stopPlayers(keepRadioItem: Boolean) {
        playJob?.cancel()
        prepareJob?.cancel()
        prepareJob = null
        switchJob?.cancel()
        switchJob = null
        fadeJob?.cancel()
        fadeJob = null
        outputMonitor.flushAndReset(activePlayer)
        finishCrossfadeNow(restoreActiveVolume = true)
        for (p in listOf(playerA, playerB)) {
            // An empty timeline removes the Media3 notification and can end the foreground
            // service mid-call. Stop both decoders and let Media3 manage its normal idle timeout.
            val keepItem = keepRadioItem && p === activePlayer
            if (keepItem) p.playWhenReady = false
            p.stop()
            if (!keepItem) p.clearMediaItems()
            setVolume(p, 1f)
        }
        playbackStartedAtMs[0] = 0L
        playbackStartedAtMs[1] = 0L
        preloadedTrackId = null
        hasEmittedPrepareForCurrent = false
        trackEnd.reset()
        wakeLockHelper.release()
        _currentTrackId.value = null
        _detectedAudioFormat.value = null
        _radioNowPlaying.value = null
        _progress.value = 0L
        refreshPlaybackState()
    }

    override fun release() {
        scope.cancel()
        crossfadeJob?.cancel()
        playJob?.cancel()
        prepareJob?.cancel()
        switchJob?.cancel()
        fadeJob?.cancel()
        wakeLockHelper.release()
        playerA.release()
        playerB.release()
    }

    override fun seekTo(position: Long) = seek(position, null)

    override fun seekOnCopy(position: Long, uri: String): Boolean {
        val item = activePlayer.currentMediaItem ?: return false
        if (item.mediaId != _currentTrackId.value || switchingSource || outgoingPlayer != null) return false
        // A copy may have a different bitrate or container. Discard the old extractor's
        // byte offsets. Replacing the item in place preserves playWhenReady and metadata.
        seek(position, item.buildUpon().setUri(uri).build())
        return true
    }

    private fun seek(position: Long, replacement: MediaItem?) {
        switchJob?.cancel()
        switchJob = null
        fadeJob?.cancel()
        fadeJob = null
        finishCrossfadeNow(restoreActiveVolume = true, startAwaitingIncoming = true)
        val p = activePlayer
        lastSeekTimestamp = SystemClock.elapsedRealtime()
        pendingSeekPosition = position
        waitingAfterSeek = true
        _progress.value = position
        trackEnd.reset()
        if (replacement == null) {
            p.seekTo(position)
        } else {
            _detectedAudioFormat.value = null
            bufferedAhead = 0L
            hasEmittedPrepareForCurrent = false
            p.setMediaItem(replacement, position)
            p.prepare()
        }
        val duration = p.duration
        if (duration > 0L && duration - position > PREPARE_STANDBY_THRESHOLD_MS) hasEmittedPrepareForCurrent = false
    }

    override fun setDucked(ducked: Boolean) {
        duckFactor = if (ducked) DUCK_VOLUME else 1f
        applyVolume(playerA)
        applyVolume(playerB)
    }

    override fun setCrossfadeDuration(durationMs: Long) {
        crossfadeDurationMs = durationMs.coerceAtLeast(0L)
    }

    private fun reopenAfterRestIfLoaded(player: ExoPlayer, restedMs: Long) {
        val trackId = _currentTrackId.value ?: player.currentMediaItem?.mediaId ?: return
        val positionMs = player.currentPosition.coerceAtLeast(0L)
        journal.record(PlaybackJournal.Kind.REOPENED_AFTER_REST, title = player.mediaMetadata.title?.toString(), valueMs = restedMs)
        _playbackErrorEvent.tryEmit(
            PlaybackFailure(trackId, positionMs, com.korenskoy.yandexmusic.data.player.PlaybackController.STALE_AFTER_REST, streamHostOf(player))
        )
    }

    private fun indexOf(player: ExoPlayer) = if (player === playerA) 0 else 1

    private fun setVolume(player: ExoPlayer, volume: Float) {
        logicalVolume[indexOf(player)] = volume
        applyVolume(player)
    }

    override fun triggerSkipNext() {
        _skipNextEvent.tryEmit(Unit)
    }

    override fun triggerSkipPrev() {
        _skipPrevEvent.tryEmit(Unit)
    }

    companion object {
        const val CROSSFADE_DURATION_MS = 3000L
        const val PREPARE_STANDBY_THRESHOLD_MS = 18_000L
        const val PREPARE_LOCAL_STANDBY_THRESHOLD_MS = 15_000L
        /** The next track has this much in hand, or all of it, before a crossfade starts. */
        const val CROSSFADE_HEADROOM_MS = 5_000L
        /** A next track that came late fades in this fast after the previous one ended. */
        const val LATE_FADE_IN_MS = 300L
        /** Going on from the copy or a light stream: short enough to be unheard, long enough not to click. */
        const val SOURCE_SWITCH_FADE_MS = 400L
        private const val SOURCE_SAMPLE_TIMEOUT_MS = 300L
        private const val SOURCE_SAMPLE_STEP_MS = 10L
        private const val SOURCE_SEEK_LEAD_MS = 140L
        private const val SOURCE_MAX_LAG_MS = 80L
        const val CROSSFADE_STEP_MS = 20L
        const val INCOMING_READY_TIMEOUT_MS = 8_000L
        const val DUCK_VOLUME = 0.2f
        const val QUICK_FADE_MS = 150L
        internal const val UNDERRUN_GRACE_MS = 1_500L

        /** Transient sink underruns right after playback starts/resumes are normal buffer fill, not CPU starvation. */
        internal fun shouldReportUnderrun(nowMs: Long, startedAtMs: Long, graceMs: Long = UNDERRUN_GRACE_MS): Boolean =
            startedAtMs > 0L && (nowMs - startedAtMs) >= graceMs

        internal fun detectAudioFormat(
            trackId: String,
            mimeType: String?,
            bitrateBps: Int,
            averageBitrateBps: Int,
            bytesLoaded: Long = -1L,
            durationMs: Long = -1L
        ): DetectedAudioFormat? = resolveDetectedAudioFormat(
            trackId, mimeType, bitrateBps, averageBitrateBps, bytesLoaded, durationMs
        )
    }
}

private const val TAG = "PlayerRepositoryImpl"
private const val WAIT_STEP_MS = 20L
private const val FADE_STEP_MS = 50L
private const val QUICK_FADE_STEPS = 6
private const val PROGRESS_INTERVAL_MS = 100L
private const val END_DRAIN_MS = 2_000L
private const val NEXT_TRACK_NEAR_MS = 10_000L
private const val IDLE_INTERVAL_MS = 500L
private const val WAKE_LOCK_REFRESH_MS = 10 * 60_000L
private const val EVENT_BUFFER = 16

private suspend fun alongTheClock(durationMs: Long, step: (Double) -> Unit) {
    val start = SystemClock.elapsedRealtime()
    while (true) {
        val part = ((SystemClock.elapsedRealtime() - start).toDouble() / durationMs).coerceAtMost(1.0)
        step(part)
        if (part >= 1.0) return
        delay(PlayerRepositoryImpl.CROSSFADE_STEP_MS)
    }
}

private suspend fun equalPowerFade(
    outgoing: ExoPlayer,
    incoming: ExoPlayer,
    outStartVolume: Float,
    durationMs: Long,
    setVolume: (ExoPlayer, Float) -> Unit
) {
    alongTheClock(durationMs) { part ->
        val angle = part * (PI / 2.0)
        setVolume(outgoing, (outStartVolume * cos(angle)).toFloat().coerceIn(0f, 1f))
        setVolume(incoming, sin(angle).toFloat().coerceIn(0f, 1f))
    }
}

private suspend fun fadePlayerVolume(
    player: ExoPlayer,
    from: Float,
    to: Float,
    durationMs: Long,
    setVolume: (ExoPlayer, Float) -> Unit
) {
    alongTheClock(durationMs) { part -> setVolume(player, (from + (to - from) * part).toFloat()) }
}

private fun aheadOf(player: ExoPlayer): Long {
    val loadedToTheEnd = player.duration > 0 && player.bufferedPosition >= player.duration - 500
    return if (loadedToTheEnd) Long.MAX_VALUE else player.totalBufferedDuration
}

private fun streamHostOf(player: ExoPlayer): String? {
    val uri = player.currentMediaItem?.localConfiguration?.uri ?: return null
    return uri.host?.takeIf { uri.scheme == "http" || uri.scheme == "https" }
}

private fun evaluateTransitionTriggers(
    player: ExoPlayer,
    crossfadeDurationMs: Long,
    preparedAlready: Boolean,
    endedAlready: Boolean
): Pair<Boolean, Boolean> {
    val duration = player.duration
    val position = player.currentPosition
    if (duration <= 8_000L || position <= 0L) return false to false
    val remaining = duration - position
    val scheme = player.currentMediaItem?.localConfiguration?.uri?.scheme
    val isLocalSource = scheme == "file" || scheme == "content"
    val prepareThreshold = if (isLocalSource) {
        PlayerRepositoryImpl.PREPARE_LOCAL_STANDBY_THRESHOLD_MS
    } else {
        PlayerRepositoryImpl.PREPARE_STANDBY_THRESHOLD_MS
    }
    val shouldPrepare = remaining <= prepareThreshold && !preparedAlready
    val shouldEmitEnd = crossfadeDurationMs > 0L && remaining in 1L..crossfadeDurationMs && !endedAlready
    return shouldPrepare to shouldEmitEnd
}

private class OutputMonitor(
    private val flows: List<AudioFlow>,
    private val outputRoute: () -> String,
    private val journal: PlaybackJournal
) {
    private val watch = OutputWatch()
    private var watchedPlayer: ExoPlayer? = null
    private var standbyOutputOpenedAt = 0L

    fun flushAndReset(player: ExoPlayer?) {
        val finding = watch.flush(SystemClock.elapsedRealtime())
        if (finding != null) {
            val title = (player ?: watchedPlayer)?.mediaMetadata?.title?.toString()
            val route = runCatching(outputRoute).getOrDefault("")
            journal.record(PlaybackJournal.Kind.OUTPUT_STALL, title, valueMs = finding.durationMs, detail = route)
        }
    }

    fun markStandbyOpened() {
        standbyOutputOpenedAt = SystemClock.elapsedRealtime()
    }

    fun tick(player: ExoPlayer, playerIdx: Int, inCrossfade: Boolean) {
        val flow = flows.getOrNull(playerIdx) ?: return
        if (player !== watchedPlayer || inCrossfade) {
            watchedPlayer = player
            watch.reset()
            return
        }
        val nearEnd = player.duration > 0 && player.duration - player.currentPosition < END_DRAIN_MS
        val playing = player.isPlaying && player.playbackState == Player.STATE_READY && !nearEnd
        val finding = watch.tick(SystemClock.elapsedRealtime(), playing, flow.lastFedAtMs, player.currentPosition) ?: return
        val title = player.mediaMetadata.title?.toString()
        val route = runCatching(outputRoute).getOrDefault("")
        when (finding) {
            is OutputWatch.Finding.OutputStall -> {
                val sinceNext = finding.startedAtMs - standbyOutputOpenedAt
                val detail = if (standbyOutputOpenedAt > 0 && sinceNext in 0..NEXT_TRACK_NEAR_MS) {
                    "$route · ${sinceNext / 100 / 10.0} с после подготовки следующего трека"
                } else {
                    route
                }
                journal.record(PlaybackJournal.Kind.OUTPUT_STALL, title, valueMs = finding.durationMs, detail = detail)
            }
            is OutputWatch.Finding.PositionBack -> journal.record(PlaybackJournal.Kind.POSITION_BACK, title, valueMs = finding.byMs, detail = route)
        }
    }
}

private val STANDARD_BITRATES_KBPS = listOf(64, 96, 128, 160, 192, 224, 256, 320)

/**
 * Resolves codec from the audio sample format. Bytes and duration can only estimate bitrate.
 * Snaps near-standard VBR/CBR values (e.g. 319 kbps -> 320 kbps) for crisp UI chips.
 */
internal fun resolveDetectedAudioFormat(
    trackId: String,
    mimeType: String?,
    bitrateBps: Int,
    averageBitrateBps: Int,
    bytesLoaded: Long = -1L,
    durationMs: Long = -1L
): DetectedAudioFormat? {
    val codec = when {
        mimeType.isNullOrBlank() -> return null
        mimeType.contains("mpeg", ignoreCase = true) || mimeType.contains("mp3", ignoreCase = true) -> "MP3"
        mimeType.contains("flac", ignoreCase = true) -> "FLAC"
        mimeType.contains("mp4a", ignoreCase = true) || mimeType.contains("aac", ignoreCase = true) -> "AAC"
        mimeType.contains("opus", ignoreCase = true) -> "OPUS"
        mimeType.contains("vorbis", ignoreCase = true) || mimeType.contains("ogg", ignoreCase = true) -> "OGG"
        else -> mimeType.substringAfter('/').uppercase().take(6).ifBlank { "AUDIO" }
    }
    val rawKbps = when {
        averageBitrateBps > 0 -> (averageBitrateBps + 500) / 1000
        bitrateBps > 0 -> (bitrateBps + 500) / 1000
        bytesLoaded > 0L && durationMs > 5_000L -> ((bytesLoaded * 8L) / durationMs).toInt()
        else -> 0
    }
    if (rawKbps <= 0) return if (codec == "FLAC") DetectedAudioFormat(trackId, codec, 0) else null
    val nearest = STANDARD_BITRATES_KBPS.minByOrNull { abs(it - rawKbps) }
    val snapped = if (nearest != null && abs(nearest - rawKbps) <= 12) nearest else rawKbps
    return DetectedAudioFormat(trackId, codec, snapped)
}

@OptIn(UnstableApi::class)
private fun buildPlayerAnalyticsListener(
    player: ExoPlayer,
    isActive: () -> Boolean,
    isAudiblePlayer: () -> Boolean,
    isStandby: () -> Boolean,
    startedAtProvider: () -> Long,
    currentTrackIdProvider: () -> String?,
    detectedFormatProvider: () -> DetectedAudioFormat?,
    onUnderrun: (title: String?, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) -> Unit,
    onAudioError: (kind: String, error: Exception) -> Unit,
    onStandbyOutputOpened: () -> Unit,
    onDetectedFormat: (DetectedAudioFormat) -> Unit
): AnalyticsListener = object : AnalyticsListener {
    override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) {
        android.os.Trace.beginSection("YML.audioAdvancing")
        android.os.Trace.endSection()
    }

    override fun onAudioUnderrun(
        eventTime: AnalyticsListener.EventTime,
        bufferSize: Int,
        bufferSizeMs: Long,
        elapsedSinceLastFeedMs: Long
    ) {
        if (isAudiblePlayer() && PlayerRepositoryImpl.shouldReportUnderrun(SystemClock.elapsedRealtime(), startedAtProvider())) {
            onUnderrun(player.mediaMetadata.title?.toString(), bufferSizeMs, elapsedSinceLastFeedMs)
        }
    }

    override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
        if (isAudiblePlayer()) {
            Log.w(TAG, "AudioSink error", audioSinkError)
            onAudioError("AudioSink", audioSinkError)
        }
    }

    override fun onAudioCodecError(eventTime: AnalyticsListener.EventTime, audioCodecError: Exception) {
        if (isAudiblePlayer()) {
            Log.w(TAG, "AudioCodec error", audioCodecError)
            onAudioError("AudioCodec", audioCodecError)
        }
    }

    override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) {
        if (isStandby()) onStandbyOutputOpened()
    }

    override fun onAudioInputFormatChanged(
        eventTime: AnalyticsListener.EventTime,
        format: Format,
        decoderReuseEvaluation: DecoderReuseEvaluation?
    ) {
        if (!isActive()) return
        val trackId = player.currentMediaItem?.mediaId ?: currentTrackIdProvider() ?: return
        resolveDetectedAudioFormat(
            trackId = trackId,
            mimeType = format.sampleMimeType,
            bitrateBps = format.bitrate,
            averageBitrateBps = format.averageBitrate
        )?.let(onDetectedFormat)
    }

    override fun onLoadCompleted(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData
    ) {
        if (!isActive()) return
        if (detectedFormatProvider()?.trackId == player.currentMediaItem?.mediaId) return
        val trackId = player.currentMediaItem?.mediaId ?: currentTrackIdProvider() ?: return
        val fmt = player.audioFormat ?: mediaLoadData.trackFormat ?: return
        resolveDetectedAudioFormat(
            trackId = trackId,
            mimeType = fmt.sampleMimeType,
            bitrateBps = fmt.bitrate,
            averageBitrateBps = fmt.averageBitrate,
            // A seek can complete a short range. Its length is not the size of the track.
            bytesLoaded = if (loadEventInfo.dataSpec.position == 0L && loadEventInfo.dataSpec.length == C.LENGTH_UNSET.toLong()) {
                loadEventInfo.bytesLoaded
            } else -1L,
            durationMs = player.duration
        )?.let(onDetectedFormat)
    }
}

private fun buildPlayerEventListener(
    player: ExoPlayer,
    playerIdx: Int,
    isActive: () -> Boolean,
    isOutgoing: () -> Boolean,
    isAwaitingIncoming: () -> Boolean,
    hasEmittedTrackEnded: () -> Boolean,
    onMediaTransition: () -> Unit,
    onPlayingStateChanged: (Boolean) -> Unit,
    onRefreshState: () -> Unit,
    onPaused: (title: String?, outputGone: Boolean) -> Unit,
    onClearWaitingSeek: () -> Unit,
    onTrackEnded: () -> Unit,
    onEvictUrl: (String) -> Unit,
    onOutgoingError: () -> Unit,
    onActiveError: (PlaybackException) -> Unit,
    onStandbyError: () -> Unit,
    onActiveDiscontinuity: (isSeek: Boolean, posMs: Long) -> Unit,
    onSuppressionChanged: (Int) -> Unit = {},
    onIcyTitle: (String) -> Unit = {}
): Player.Listener = object : Player.Listener {
    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = onMediaTransition()

    override fun onIsPlayingChanged(isPlaying: Boolean) = onPlayingStateChanged(isPlaying)

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        onRefreshState()
        val paused = !playWhenReady && isActive() && !isAwaitingIncoming() && player.mediaItemCount > 0 &&
            player.playbackState != Player.STATE_IDLE && player.playbackState != Player.STATE_ENDED
        if (paused) {
            onPaused(player.mediaMetadata.title?.toString(), reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_READY && isActive()) onClearWaitingSeek()
        onRefreshState()
        if (playbackState == Player.STATE_ENDED && isActive() && !isOutgoing()) {
            Log.d("PlayerRepositoryImpl", "Player[$playerIdx] reached STATE_ENDED, crossfadeRequested=${hasEmittedTrackEnded()}")
            onTrackEnded()
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        Log.e("PlayerRepositoryImpl", "ExoPlayer error on player[$playerIdx]: ${error.errorCodeName}", error)
        if (!isActive()) {
            player.currentMediaItem?.mediaId?.let(onEvictUrl)
        }
        when {
            isOutgoing() -> onOutgoingError()
            isActive() -> onActiveError(error)
            else -> onStandbyError()
        }
        onRefreshState()
    }

    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (isActive()) {
            onActiveDiscontinuity(reason == Player.DISCONTINUITY_REASON_SEEK, newPosition.positionMs)
        }
    }

    override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
        if (isActive() && playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
            onSuppressionChanged(playbackSuppressionReason)
        }
    }

    @OptIn(UnstableApi::class)
    override fun onMetadata(metadata: Metadata) {
        if (!isActive()) return
        for (i in 0 until metadata.length()) {
            val title = (metadata[i] as? IcyInfo)?.title
            if (!title.isNullOrBlank()) {
                onIcyTitle(title)
                break
            }
        }
    }
}

private fun recordSuppression(journal: PlaybackJournal, title: String?, reason: Int) {
    journal.record(PlaybackJournal.Kind.SUPPRESSED, title, count = reason, detail = suppressionReasonName(reason))
}

private fun suppressionReasonName(reason: Int): String = when (reason) {
    Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS -> "TRANSIENT_AUDIO_FOCUS_LOSS"
    Player.PLAYBACK_SUPPRESSION_REASON_UNSUITABLE_AUDIO_ROUTE -> "UNSUITABLE_AUDIO_ROUTE"
    Player.PLAYBACK_SUPPRESSION_REASON_UNSUITABLE_AUDIO_OUTPUT -> "UNSUITABLE_AUDIO_OUTPUT"
    else -> "REASON_$reason"
}

private class TrackMediaItemFactory(
    private val scope: CoroutineScope,
    private val readArtwork: (String) -> ByteArray?,
    private val fetchArtwork: suspend (String) -> ByteArray?
) {
    private val artworkCache = LruCache<String, ByteArray>(24)
    private val inFlightArtwork = ConcurrentHashMap.newKeySet<String>()

    @OptIn(UnstableApi::class)
    suspend fun build(
        trackId: String,
        uri: String,
        title: String?,
        artist: String?,
        coverUrl: String?,
        albumTitle: String? = null
    ): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(title ?: "Unknown Track")
            .setDisplayTitle(title ?: "Unknown Track")
            .setArtist(artist ?: "Unknown Artist")
        if (!albumTitle.isNullOrBlank()) metadata.setAlbumTitle(albumTitle)
        // The cover of the user's own file is this app's alone: the system panel would fail to open its address
        // (and Android 11's SystemUI falls over on it), so it goes as the picture itself
        if (LocalArtProvider.isOurs(coverUrl)) {
            localArtwork(coverUrl)?.let { metadata.setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER) }
        } else {
            metadata.setArtworkUri(coverUrl?.toUri())
            if (coverUrl != null && (coverUrl.startsWith("https://") || coverUrl.startsWith("http://"))) {
                remoteArtwork(coverUrl)?.let { metadata.setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER) }
            }
        }
        val mediaMetadata = metadata.build()
        return MediaItem.Builder()
            .setMediaId(trackId)
            // The key of its downloads: a link that runs out mid-track is renewed for this track (LinkRenewal)
            .setCustomCacheKey(trackId)
            .setUri(uri)
            .setMediaMetadata(mediaMetadata)
            .build()
    }

    private suspend fun localArtwork(coverUrl: String?): ByteArray? = withContext(Dispatchers.IO) {
        runCatching { coverUrl?.let(readArtwork) }.getOrNull()
    }

    private fun remoteArtwork(coverUrl: String): ByteArray? {
        artworkCache.get(coverUrl)?.let { return it }
        if (!inFlightArtwork.add(coverUrl)) return null
        // Never block playback start on network I/O; warm artwork asynchronously for notification/next transition.
        scope.launch(Dispatchers.IO) {
            try {
                runCatching { fetchArtwork(coverUrl) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let {
                    artworkCache.put(coverUrl, it)
                }
            } finally {
                inFlightArtwork.remove(coverUrl)
            }
        }
        return null
    }
}
