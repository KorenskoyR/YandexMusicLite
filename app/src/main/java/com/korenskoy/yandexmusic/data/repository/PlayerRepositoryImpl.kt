package com.korenskoy.yandexmusic.data.repository

import androidx.media3.exoplayer.audio.AudioSink
import com.korenskoy.yandexmusic.data.player.OutputWatch
import com.korenskoy.yandexmusic.data.player.AudioFlow
import com.korenskoy.yandexmusic.data.player.StopCause
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.common.util.UnstableApi
import androidx.annotation.OptIn
import com.korenskoy.yandexmusic.data.local.LocalArtProvider
import androidx.media3.common.PlaybackException
import com.korenskoy.yandexmusic.data.player.PlaybackJournal
import com.korenskoy.yandexmusic.data.player.PlaybackWakeLockHelper
import androidx.core.net.toUri
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager
import com.korenskoy.yandexmusic.domain.repository.PlaybackFailure
import com.korenskoy.yandexmusic.domain.repository.PlayerRepository
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
    private val downloadManager: TrackDownloadManager,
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
    private val fetchArtwork: suspend (String) -> ByteArray? = { null }
) : PlayerRepository {

    private val artworkCache = LruCache<String, ByteArray>(24)

    // The output that stops taking sound and the position that jumps back: what the journal could not see
    private val outputWatch = OutputWatch()
    private var watchedPlayer: ExoPlayer? = null
    /** When the standby player opened its own audio output, preparing the next track. */
    private var standbyOutputOpenedAt = 0L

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
    private val _trackEndedEvent = MutableSharedFlow<Unit>(extraBufferCapacity = EVENT_BUFFER)
    override val trackEndedEvent: Flow<Unit> = _trackEndedEvent.asSharedFlow()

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

    private val standbyPlayer: ExoPlayer
        get() = if (activePlayerIndex == 0) playerB else playerA

    private val _activePlayerState = MutableStateFlow<ExoPlayer>(playerA)
    override val activePlayerState: StateFlow<ExoPlayer> = _activePlayerState.asStateFlow()

    /** Player fading out during a crossfade; null when no crossfade is running. */
    private var outgoingPlayer: ExoPlayer? = null

    /**
     * The incoming track of a crossfade is held silent until it has enough to sound without a stop; it still
     * counts as playing, so nothing on the screen flickers to "paused" meanwhile.
     */
    private var awaitingIncoming = false

    @Volatile
    private var bufferedAhead = Long.MAX_VALUE
    override val bufferedAheadMs: Long get() = bufferedAhead
    private var crossfadeJob: Job? = null
    private var playJob: Job? = null
    private var preloadedTrackId: String? = null

    // Volume requested by the crossfade, before ducking is applied.
    private val logicalVolume = floatArrayOf(1f, 1f)
    private var duckFactor = 1f
    @Volatile
    private var trackGains: Map<String, Float> = emptyMap()

    private fun gainOf(player: ExoPlayer): Float = player.currentMediaItem?.mediaId?.let { trackGains[it] } ?: 1f

    /** The volume the player should have now: crossfade position × ducking × the track's normalization. */
    private fun applyVolume(player: ExoPlayer) {
        player.volume = (logicalVolume[indexOf(player)] * duckFactor * gainOf(player)).coerceIn(0f, 1f)
    }

    override fun setTrackGains(gains: Map<String, Float>) {
        scope.launch {
            trackGains = gains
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
    private var hasEmittedTrackEndedForCurrent = false

    init {
        setupPlayerListener(playerA, 0)
        setupPlayerListener(playerB, 1)

        scope.launch {
            while (isActive) {
                val currentP = activePlayer
                // The track that plays now, or the one a crossfade waits for: never the previous one, loaded to
                // its end long ago — the cache would take the line from the new track at its start
                if (currentP.isPlaying || awaitingIncoming) bufferedAhead = aheadOf(currentP)
                if (currentP.isPlaying) {
                    journal.addPlayed(PROGRESS_INTERVAL_MS)
                    updateProgress(currentP)
                    checkTransitionTriggers(currentP)
                    watchOutput(currentP)
                    delay(PROGRESS_INTERVAL_MS)
                } else {
                    outputWatch.reset()
                    delay(IDLE_INTERVAL_MS)
                }
            }
        }
    }

    /**
     * The playing track's output, checked as it plays (a crossfade and the last seconds of a track, which drain what
     * the output already holds, are left out): silence while the timer counts on, and a jump back, go to the journal
     * with the route of the sound and how long after the next track opened its own output.
     */
    private fun watchOutput(player: ExoPlayer) {
        val flow = flows.getOrNull(indexOf(player)) ?: return
        if (player !== watchedPlayer || outgoingPlayer != null || awaitingIncoming) {
            watchedPlayer = player
            outputWatch.reset()
            return
        }
        val nearEnd = player.duration > 0 && player.duration - player.currentPosition < END_DRAIN_MS
        val playing = player.isPlaying && player.playbackState == Player.STATE_READY && !nearEnd
        val finding = outputWatch.tick(SystemClock.elapsedRealtime(), playing, flow.lastFedAtMs, player.currentPosition) ?: return
        val title = player.mediaMetadata.title?.toString()
        val route = runCatching(outputRoute).getOrDefault("")
        when (finding) {
            is OutputWatch.Finding.OutputStall -> {
                val sinceNext = finding.startedAtMs - standbyOutputOpenedAt
                val detail = if (standbyOutputOpenedAt > 0 && sinceNext in 0..NEXT_TRACK_NEAR_MS) "$route · ${sinceNext / 100 / 10.0} с после подготовки следующего трека" else route
                journal.record(PlaybackJournal.Kind.OUTPUT_STALL, title, valueMs = finding.durationMs, detail = detail)
            }
            is OutputWatch.Finding.PositionBack -> journal.record(PlaybackJournal.Kind.POSITION_BACK, title, valueMs = finding.byMs, detail = route)
        }
    }

    /** All of a track loaded counts as plenty: its end is no reason to hold back. */
    private fun aheadOf(player: ExoPlayer): Long {
        val loadedToTheEnd = player.duration > 0 && player.bufferedPosition >= player.duration - 500
        return if (loadedToTheEnd) Long.MAX_VALUE else player.totalBufferedDuration
    }

    override val inTransition: Boolean get() = outgoingPlayer != null || awaitingIncoming || switchingSource

    override val currentStreamHost: String? get() = streamHostOf(activePlayer)

    /** The network server of what [player] plays; null for a file or a copy on the device. */
    private fun streamHostOf(player: ExoPlayer): String? {
        val uri = player.currentMediaItem?.localConfiguration?.uri ?: return null
        return uri.host?.takeIf { uri.scheme == "http" || uri.scheme == "https" }
    }

    private fun updateProgress(player: ExoPlayer) {
        val position = player.currentPosition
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
        val duration = player.duration
        val position = player.currentPosition
        if (duration <= 8_000L || position <= 0L || outgoingPlayer != null) return
        val remaining = duration - position

        val scheme = player.currentMediaItem?.localConfiguration?.uri?.scheme
        val isLocalSource = scheme == "file" || scheme == "content"
        val prepareThreshold = if (isLocalSource) PREPARE_LOCAL_STANDBY_THRESHOLD_MS else PREPARE_STANDBY_THRESHOLD_MS
        // 1. Online streams warm up a minute ahead; local/downloaded tracks warm up only 25s before track end.
        if (remaining <= prepareThreshold && !hasEmittedPrepareForCurrent) {
            hasEmittedPrepareForCurrent = true
            _prepareNextTrackEvent.tryEmit(Unit)
        }

        // 2. Early trigger so the crossfade overlaps the last seconds of the track
        if (crossfadeDurationMs > 0L && remaining in 1L..crossfadeDurationMs && !hasEmittedTrackEndedForCurrent) {
            hasEmittedTrackEndedForCurrent = true
            wakeLockHelper.acquireTransitionLock(30_000L)
            _trackEndedEvent.tryEmit(Unit)
        }
    }

    @OptIn(UnstableApi::class)
    private fun setupPlayerListener(player: ExoPlayer, playerIdx: Int) {
        // The device did not keep up with the sound (a busy processor, not the link)
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime, bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
                if (player === activePlayer || player === outgoingPlayer) journal.recordUnderrun(player.mediaMetadata.title?.toString())
            }

            // The next track, prepared ahead, opens an output of its own while the current one plays
            override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) {
                if (player === standbyPlayer && player !== outgoingPlayer) standbyOutputOpenedAt = SystemClock.elapsedRealtime()
            }
        })
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // A new track brings its own normalization
                applyVolume(player)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                refreshPlaybackState()
                // The music sounds (again): a pause it did not ask for is over, and the journal tells how long
                if (isPlaying && playerIdx == activePlayerIndex) journal.onPlaying(player.mediaMetadata.title?.toString())
                if (isPlaying && playerIdx == activePlayerIndex && outgoingPlayer == null) {
                    wakeLockHelper.releaseTransitionLock()
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                refreshPlaybackState()
                // Every pause of the playing track goes to the journal with its cause; the silent wait of a
                // crossfade's next track is not a pause
                val paused = !playWhenReady && playerIdx == activePlayerIndex && !awaitingIncoming && player.mediaItemCount > 0 &&
                    player.playbackState != Player.STATE_IDLE && player.playbackState != Player.STATE_ENDED
                if (paused) {
                    journal.onPaused(
                        player.mediaMetadata.title?.toString(),
                        outputGone = reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY
                    )
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY && playerIdx == activePlayerIndex) waitingAfterSeek = false
                refreshPlaybackState()
                if (playbackState == Player.STATE_ENDED && playerIdx == activePlayerIndex && outgoingPlayer == null) {
                    Log.d(TAG, "Player[$playerIdx] reached STATE_ENDED, crossfadeRequested=$hasEmittedTrackEndedForCurrent")
                    // When the early crossfade trigger already fired, the controller is advancing — don't skip twice.
                    if (!hasEmittedTrackEndedForCurrent) {
                        hasEmittedTrackEndedForCurrent = true
                        wakeLockHelper.acquireTransitionLock(30_000L)
                        _trackEndedEvent.tryEmit(Unit)
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "ExoPlayer error on player[$playerIdx]: ${error.errorCodeName}", error)
                player.currentMediaItem?.mediaId?.let { preloadManager.evictUrl(it) }
                when {
                    player === outgoingPlayer -> {
                        // The fading-out track broke; just drop it.
                        player.stop()
                        player.clearMediaItems()
                        outgoingPlayer = null
                        setVolume(activePlayer, 1f)
                    }
                    playerIdx == activePlayerIndex -> {
                        val failedId = _currentTrackId.value ?: player.currentMediaItem?.mediaId ?: return
                        wakeLockHelper.releaseTransitionLock()
                        _playbackErrorEvent.tryEmit(
                            PlaybackFailure(failedId, player.currentPosition.coerceAtLeast(0L), error.errorCodeName, streamHostOf(player))
                        )
                    }
                    else -> {
                        // A preloaded standby went stale — never hand it to a transition.
                        if (preloadedTrackId == player.currentMediaItem?.mediaId) preloadedTrackId = null
                        player.stop()
                        player.clearMediaItems()
                    }
                }
                refreshPlaybackState()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                // A seek or a new track: the position jumps on purpose
                if (playerIdx == activePlayerIndex) outputWatch.reset()
                if (reason == Player.DISCONTINUITY_REASON_SEEK && playerIdx == activePlayerIndex) {
                    pendingSeekPosition = -1L
                    _progress.value = newPosition.positionMs
                }
            }
        })
    }

    private fun refreshPlaybackState() {
        val p = activePlayer
        val wantsToPlay = (p.playWhenReady || awaitingIncoming) &&
            p.playerError == null &&
            p.mediaItemCount > 0 &&
            p.playbackState != Player.STATE_ENDED
        _isPlaying.value = wantsToPlay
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
        if (com.korenskoy.yandexmusic.data.censor.CensorBypassRepository.isBypassUrl(url)) return url
        val local = withContext(Dispatchers.IO) { preloadManager.playableUri(trackId) }
        if (local != null) return local
        // A copy from the road reserve was chosen on purpose: a resolved stream must not replace it
        if (url.startsWith("file:")) return url
        (preloadManager.getResolvedUrl(trackId) ?: url).takeIf { it.isNotBlank() }?.let { return it }
        // No link was asked for because the track counted as downloaded, and its copy is gone (the card or the
        // flash drive was taken out): it plays from the network instead of failing
        return if (trackId.startsWith("radio_")) null else preloadManager.getOrFetchUrl(trackId)
    }

    @OptIn(UnstableApi::class)
    private suspend fun buildMediaItem(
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

    private suspend fun remoteArtwork(coverUrl: String): ByteArray? {
        artworkCache.get(coverUrl)?.let { return it }
        val loaded = withTimeoutOrNull(350L) {
            withContext(Dispatchers.IO) { runCatching { fetchArtwork(coverUrl) }.getOrNull() }
        }
        if (loaded != null && loaded.isNotEmpty()) {
            artworkCache.put(coverUrl, loaded)
            return loaded
        }
        // Warm up the artwork cache asynchronously for upcoming transitions without delaying playback start.
        scope.launch(Dispatchers.IO) {
            runCatching { fetchArtwork(coverUrl) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let {
                artworkCache.put(coverUrl, it)
            }
        }
        return null
    }

    override fun prepareNextTrack(trackId: String, url: String, title: String?, artist: String?, coverUrl: String?, albumTitle: String?) {
        if (preloadedTrackId == trackId || outgoingPlayer != null || switchingSource) return
        scope.launch {
            val playUri = resolvePlayUri(trackId, url) ?: return@launch
            // State may have changed while the URL was resolving.
            if (outgoingPlayer != null || switchingSource || _currentTrackId.value == trackId) return@launch

            val standby = standbyPlayer
            standby.stop()
            setVolume(standby, 0f)
            standby.playWhenReady = false
            standby.setMediaItem(buildMediaItem(trackId, playUri, title, artist, coverUrl, albumTitle), 0L)
            standby.prepare()
            preloadedTrackId = trackId
            Log.d(TAG, "Preloaded warm standby player with trackId = $trackId")
        }
    }

    override fun dropStandby() {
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
        playJob = scope.launch {
            val playUri = resolvePlayUri(trackId, url)
            if (playUri == null) {
                Log.w(TAG, "playUri is blank for track $trackId")
                _playbackErrorEvent.tryEmit(PlaybackFailure(trackId, startPositionMs, "EMPTY_URL"))
                return@launch
            }
            startTransition(buildMediaItem(trackId, playUri, title, artist, coverUrl, albumTitle), crossfade, startPositionMs)
        }
    }

    /** Switches the audible track on the main thread. */
    private suspend fun startTransition(item: MediaItem, crossfade: Boolean, startPositionMs: Long) {
        val trackId = item.mediaId
        // A crossfade that is still running (rapid skipping): fade its outgoing side out quickly instead of
        // cutting it, and keep the current track's volume to fade from.
        fadeOutRunningCrossfade()

        hasEmittedPrepareForCurrent = false
        hasEmittedTrackEndedForCurrent = false
        pendingSeekPosition = -1L
        lastSeekTimestamp = 0L
        waitingAfterSeek = false
        _currentTrackId.value = trackId
        _progress.value = startPositionMs
        // Nothing of the new track is in hand yet: the cache waits until it has its own buffer
        bufferedAhead = 0L

        val current = activePlayer
        val incoming = standbyPlayer
        val reusePreloaded = preloadedTrackId == trackId &&
            incoming.currentMediaItem?.mediaId == trackId &&
            incoming.playerError == null &&
            incoming.playbackState != Player.STATE_IDLE
        preloadedTrackId = null

        if (reusePreloaded) {
            if (startPositionMs > 0L) incoming.seekTo(startPositionMs)
        } else {
            incoming.stop()
            incoming.setMediaItem(item, startPositionMs)
            incoming.prepare()
        }

        val isCurrentAudible = current.isPlaying && current.playerError == null
        activePlayerIndex = 1 - activePlayerIndex
        _activePlayerState.value = incoming

        if (crossfade && isCurrentAudible && crossfadeDurationMs > 0L) {
            wakeLockHelper.acquireTransitionLock(30_000L)
            outgoingPlayer = current
            setVolume(incoming, 0f)
            // Silent and still until it can sound without a stop; the outgoing track plays its tail meanwhile
            awaitingIncoming = true
            incoming.playWhenReady = false
            crossfadeJob = scope.launch { runCrossfade(current, incoming) }
        } else {
            current.stop()
            current.clearMediaItems()
            setVolume(current, 1f)
            setVolume(incoming, 1f)
            incoming.playWhenReady = true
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
        val waitStart = SystemClock.elapsedRealtime()
        while (incoming.playbackState != Player.STATE_READY) {
            if (incoming.playerError != null) {
                awaitingIncoming = false
                return // reported by the listener
            }
            if (SystemClock.elapsedRealtime() - waitStart > INCOMING_READY_TIMEOUT_MS) {
                awaitingIncoming = false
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
            fade(incoming, from = 0f, to = 1f, durationMs = LATE_FADE_IN_MS)
        } else {
            equalPowerFade(outgoing, incoming, crossfadeDurationMs)
        }

        outgoingPlayer = null
        outgoing.stop()
        outgoing.clearMediaItems()
        setVolume(outgoing, 1f)
        setVolume(incoming, 1f)
        wakeLockHelper.releaseTransitionLock()
    }

    /** [outgoing] down and [incoming] up over [durationMs], a step every [CROSSFADE_STEP_MS]: smooth to the ear. */
    private suspend fun equalPowerFade(outgoing: ExoPlayer, incoming: ExoPlayer, durationMs: Long) {
        val outStartVolume = logicalVolume[indexOf(outgoing)]
        alongTheClock(durationMs) { part ->
            val angle = part * (PI / 2.0)
            setVolume(outgoing, (outStartVolume * cos(angle)).toFloat().coerceIn(0f, 1f))
            setVolume(incoming, sin(angle).toFloat().coerceIn(0f, 1f))
        }
    }

    private suspend fun fade(player: ExoPlayer, from: Float, to: Float, durationMs: Long) {
        alongTheClock(durationMs) { part -> setVolume(player, (from + (to - from) * part).toFloat()) }
    }

    /**
     * Calls [step] with how far along [durationMs] the clock is (0..1], about every [CROSSFADE_STEP_MS], and
     * once more at the end. Paced by the clock, not by counting steps: a busy main thread makes the steps
     * coarser, never the fade longer.
     */
    private suspend fun alongTheClock(durationMs: Long, step: (Double) -> Unit) {
        val start = SystemClock.elapsedRealtime()
        while (true) {
            val part = ((SystemClock.elapsedRealtime() - start).toDouble() / durationMs).coerceAtMost(1.0)
            step(part)
            if (part >= 1.0) return
            delay(CROSSFADE_STEP_MS)
        }
    }

    /**
     * The playing track goes on from another source — its copy in the cache or a light stream — at the same
     * second, with a [SOURCE_SWITCH_FADE_MS] crossfade, so the change is not heard. Nothing happens when the
     * track changed meanwhile or the new source does not get ready in time: the old one plays on.
     */
    override fun switchSource(trackId: String, url: String, title: String?, artist: String?, coverUrl: String?, albumTitle: String?) {
        if (switchingSource) return
        switchingSource = true
        scope.launch {
            try {
                switchTo(trackId, url, title, artist, coverUrl, albumTitle)
            } finally {
                switchingSource = false
            }
        }
    }

    /** The standby player is busy with a source switch: the next track waits for it. */
    private var switchingSource = false

    private suspend fun switchTo(trackId: String, url: String, title: String?, artist: String?, coverUrl: String?, albumTitle: String?) {
        run {
            if (_currentTrackId.value != trackId || outgoingPlayer != null) return@run
            val playUri = resolvePlayUri(trackId, url) ?: return@run
            val current = activePlayer
            val incoming = standbyPlayer
            preloadedTrackId = null
            incoming.stop()
            setVolume(incoming, 0f)
            incoming.playWhenReady = false
            incoming.setMediaItem(buildMediaItem(trackId, playUri, title, artist, coverUrl, albumTitle), current.currentPosition)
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
            if (!awaitReady()) {
                if (activePlayer !== incoming) {
                    incoming.stop()
                    incoming.clearMediaItems()
                    setVolume(incoming, 1f)
                }
                return@run
            }
            // The old source moved on while the new one got ready: the same second as it now
            incoming.seekTo(current.currentPosition)
            if (!awaitReady()) return@run

            val playing = current.playWhenReady
            activePlayerIndex = 1 - activePlayerIndex
            _activePlayerState.value = incoming
            // The standby slot went to the switch: the next track is prepared again
            hasEmittedPrepareForCurrent = false
            if (!playing) {
                current.stop()
                current.clearMediaItems()
                setVolume(current, 1f)
                setVolume(incoming, 1f)
                refreshPlaybackState()
                return@run
            }
            outgoingPlayer = current
            incoming.playWhenReady = true
            refreshPlaybackState()
            crossfadeJob = scope.launch {
                equalPowerFade(current, incoming, SOURCE_SWITCH_FADE_MS)
                outgoingPlayer = null
                current.stop()
                current.clearMediaItems()
                setVolume(current, 1f)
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
    private fun finishCrossfadeNow(restoreActiveVolume: Boolean) {
        crossfadeJob?.cancel()
        crossfadeJob = null
        // An incoming track held silent for its crossfade plays now (a pause right after stops it again)
        if (awaitingIncoming) {
            awaitingIncoming = false
            activePlayer.playWhenReady = true
        }
        outgoingPlayer?.let { out ->
            out.stop()
            out.clearMediaItems()
            setVolume(out, 1f)
        }
        outgoingPlayer = null
        if (restoreActiveVolume) setVolume(activePlayer, 1f)
    }

    override fun pause() {
        fadeJob?.cancel()
        finishCrossfadeNow(restoreActiveVolume = true)
        activePlayer.pause()
        refreshPlaybackState()
    }

    private var fadeJob: Job? = null

    override fun fadeOutAndPause(durationMs: Long) {
        fadeJob?.cancel()
        fadeJob = scope.launch {
            finishCrossfadeNow(restoreActiveVolume = false)
            val player = activePlayer
            val start = logicalVolume[indexOf(player)]
            val steps = (durationMs / FADE_STEP_MS).toInt().coerceAtLeast(1)
            for (step in 1..steps) {
                setVolume(player, start * (1f - step.toFloat() / steps))
                delay(FADE_STEP_MS)
            }
            journal.expectPause(StopCause.SLEEP_TIMER)
            player.pause()
            setVolume(player, 1f)
            refreshPlaybackState()
        }
    }

    override fun resume(): Boolean {
        val player = activePlayer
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

    override fun stop() {
        playJob?.cancel()
        finishCrossfadeNow(restoreActiveVolume = true)
        for (p in listOf(playerA, playerB)) {
            p.stop()
            p.clearMediaItems()
            setVolume(p, 1f)
        }
        preloadedTrackId = null
        hasEmittedPrepareForCurrent = false
        hasEmittedTrackEndedForCurrent = false
        wakeLockHelper.releaseTransitionLock()
        _currentTrackId.value = null
        _progress.value = 0L
        refreshPlaybackState()
    }

    override fun release() {
        scope.cancel()
        crossfadeJob?.cancel()
        playJob?.cancel()
        wakeLockHelper.releaseTransitionLock()
        playerA.release()
        playerB.release()
    }

    override fun seekTo(position: Long) {
        finishCrossfadeNow(restoreActiveVolume = true)
        val p = activePlayer
        lastSeekTimestamp = SystemClock.elapsedRealtime()
        pendingSeekPosition = position
        waitingAfterSeek = true
        _progress.value = position
        p.seekTo(position)
        // Seeking back out of the crossfade window must allow the triggers to fire again.
        val duration = p.duration
        if (duration > 0L && duration - position > crossfadeDurationMs) hasEmittedTrackEndedForCurrent = false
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
        private const val TAG = "PlayerRepositoryImpl"
        const val CROSSFADE_DURATION_MS = 3000L
        const val PREPARE_STANDBY_THRESHOLD_MS = 60_000L
        const val PREPARE_LOCAL_STANDBY_THRESHOLD_MS = 25_000L
        /** The next track has this much in hand, or all of it, before a crossfade starts. */
        const val CROSSFADE_HEADROOM_MS = 5_000L
        /** A next track that came late fades in this fast after the previous one ended. */
        const val LATE_FADE_IN_MS = 300L
        /** Going on from the copy or a light stream: short enough to be unheard, long enough not to click. */
        const val SOURCE_SWITCH_FADE_MS = 400L
        const val CROSSFADE_STEP_MS = 20L
        private const val WAIT_STEP_MS = 20L
        const val INCOMING_READY_TIMEOUT_MS = 8_000L
        const val DUCK_VOLUME = 0.2f
        const val QUICK_FADE_MS = 150L
        private const val FADE_STEP_MS = 50L
        private const val QUICK_FADE_STEPS = 6
        private const val PROGRESS_INTERVAL_MS = 100L
        /** The last seconds of a track: the output plays what it holds, nothing new is handed to it. */
        private const val END_DRAIN_MS = 2_000L
        /** A silence this soon after the next track opened its output is told with it. */
        private const val NEXT_TRACK_NEAR_MS = 10_000L
        private const val IDLE_INTERVAL_MS = 500L
        private const val EVENT_BUFFER = 16
    }
}
