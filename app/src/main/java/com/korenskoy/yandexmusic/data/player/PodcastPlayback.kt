package com.korenskoy.yandexmusic.data.player

import android.content.Context
import android.net.Uri
import androidx.media3.datasource.DefaultDataSource
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.korenskoy.yandexmusic.data.podcast.PodcastDownloads
import com.korenskoy.yandexmusic.data.podcast.PodcastFakeIp
import com.korenskoy.yandexmusic.data.podcast.RadioTVpnRoute
import com.korenskoy.yandexmusic.data.podcast.EpisodeHttpError
import com.korenskoy.yandexmusic.data.podcast.PodcastHistory
import com.korenskoy.yandexmusic.data.podcast.PodcastHistoryEntry
import com.korenskoy.yandexmusic.data.podcast.PodcastEpisode
import com.korenskoy.yandexmusic.data.podcast.isPodcastAudio
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import javax.inject.Inject
import javax.inject.Singleton

/** Main-thread, lazy second engine. The existing MusicService publishes only one player/session at a time. */
@Singleton
@OptIn(UnstableApi::class)
class PodcastPlayback @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val music: PlaybackController,
    private val audioFocus: AudioFocusBridge,
    private val downloads: PodcastDownloads
) {
    data class Snapshot(
        val episode: PodcastEpisode? = null,
        val feedTitle: String = "",
        val playing: Boolean = false,
        val buffering: Boolean = false,
        val error: String? = null,
        val durationMs: Long = 0,
        val speed: Float = 1f,
        val quality: String? = null,
        val mediaSizeBytes: Long? = null,
        val entry: PodcastHistoryEntry? = null,
        val offline: Boolean = false,
        val recovering: Boolean = false
    )

    private val activeNetworkSource = AtomicReference<EpisodeDataSource?>()
    // Owned by this media item, so a late reply from an old item cannot change the current size.
    private var activeSourceBytes = AtomicLong(-1L)

    private fun networkSources(length: AtomicLong) = podcastSources {
        EpisodeDataSource(radioVpn = { RadioTVpnRoute.onActiveVpn(context) }, onLength = length::set)
            .also(activeNetworkSource::set)
    }
    private val localSources by lazy { localPodcastSources(context) }
    private val timer = Handler(Looper.getMainLooper())
    private val forwardWatchdog = PodcastProgressWatchdog()
    private var watching = false
    private var forcedError: String? = null
    private fun canWatch(p: Player): Boolean =
        session.value === p && p.currentMediaItem?.mediaId == activeMediaId &&
            PodcastRecoveryRules.shouldWatch(p.playWhenReady, hasFailure(p),
                p.playbackState == Player.STATE_BUFFERING, p.playbackState == Player.STATE_READY, isSuppressed(p))

    private fun hasFailure(p: Player) = forcedError != null || p.playerError != null
    private fun isSuppressed(p: Player) = p.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE

    private val stall = object : Runnable {
        override fun run() {
            if (!watching) return
            val p = engine
            if (p == null || !canWatch(p)) { watch(false); return }
            when (forwardWatchdog.sample(SystemClock.elapsedRealtime(), p.currentPosition, p.playbackParameters.speed)) {
                PodcastProgressWatchdog.Decision.WAIT -> Unit
                PodcastProgressWatchdog.Decision.RETRY -> {
                    // Keep the deadline, but don't try to reclaim audio focus from another app.
                    if (!isSuppressed(p)) {
                        val entry = active
                        if (entry != null && !current.value.offline && downloads.fileFor(entry) != null) {
                            select(entry, siblings = null, startPlaying = true)
                            return
                        }
                        checkpoint(p, urgent = false)
                        cancelNetworkTransfer()
                        current.value = current.value.copy(playing = false, buffering = true, recovering = true, error = null)
                        // Stop keeps the current item and its position. Re-prepare without changing play intent.
                        p.stop()
                        p.prepare()
                    }
                }
                PodcastProgressWatchdog.Decision.STOP -> {
                    checkpoint(p)
                    forcedError = if (current.value.offline) "Не удалось продолжить чтение аудиофайла."
                        else "Поток не успевает загружаться. Позиция сохранена. Повторите воспроизведение."
                    cancelNetworkTransfer()
                    p.pause()
                    p.stop()
                    current.value = current.value.copy(playing = false, buffering = false, recovering = false, error = forcedError)
                    watch(false)
                    return
                }
            }
            if (watching) {
                timer.removeCallbacks(this)
                timer.postDelayed(this, 1_000L)
            }
        }
    }

    private fun cancelNetworkTransfer() { activeNetworkSource.getAndSet(null)?.cancelTransfer() }

    private fun watch(enabled: Boolean) {
        if (enabled == watching) return
        watching = enabled
        if (enabled) {
            timer.postDelayed(stall, 1_000L)
        } else {
            forwardWatchdog.resetWindow()
            timer.removeCallbacks(stall)
        }
    }

    private fun failure(error: PlaybackException): String = podcastPlaybackFailure(error, error.errorCodeName)

    private var engine: ExoPlayer? = null
    private val speedPreference = PodcastSpeedPreference(context)
    private val current = MutableStateFlow(Snapshot(speed = speedPreference.read()))
    val state = current.asStateFlow()
    private val session = MutableStateFlow<Player?>(null)
    val sessionPlayer = session.asStateFlow()

    private val saved by lazy { PodcastHistory(context) }
    val history get() = saved.entries
    private var active: PodcastHistoryEntry? = null
    private val queue = PodcastTransportQueue()
    private val neighbors = MutableStateFlow(PodcastTransportQueue.Neighbors())
    internal val transportNeighbors = neighbors.asStateFlow()
    private var serial = 0L
    private var activeMediaId = ""
    private var finished = false
    private var ticking = false
    private val checkpointTick = object : Runnable {
        override fun run() {
            ticking = false
            val p = engine ?: return
            if (p.isPlaying) {
                checkpoint(p, urgent = false)
                tick(true)
            }
        }
    }

    private fun tick(enabled: Boolean) {
        if (enabled == ticking) return
        ticking = enabled
        if (enabled) timer.postDelayed(checkpointTick, 5_000L) else timer.removeCallbacks(checkpointTick)
    }

    private fun checkpoint(p: Player, urgent: Boolean = true) {
        val item = active ?: return
        if (p.currentMediaItem?.mediaId != activeMediaId) return
        if (p.playbackState == Player.STATE_ENDED) finished = true
        saved.checkpoint(item, p.currentPosition, p.duration, finished, urgent)
    }

    // Only the visible Podcasts screen collects caption ticks. Captions need no background timer.
    val positions = flow {
        while (true) {
            emit(engine?.currentPosition?.coerceAtLeast(0L) ?: 0L)
            delay(if (current.value.playing) 180L else 350L)
        }
    }

    private fun player(): ExoPlayer = engine ?: ExoPlayer.Builder(context)
        .setLoadControl(podcastBuffer())
        .setSeekBackIncrementMs(PodcastTransportQueue.BACK_MS)
        .setSeekForwardIncrementMs(PodcastTransportQueue.FORWARD_MS)
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(),
            true
        )
        .setHandleAudioBecomingNoisy(true)
        .setWakeMode(C.WAKE_MODE_LOCAL)
        .build().also { player ->
            engine = player
            player.setPlaybackSpeed(speedPreference.read())
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
            player.addListener(object : Player.Listener {
                override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                    // Includes seeks from system transport controls, not just the Compose screen.
                    if (reason != Player.DISCONTINUITY_REASON_SEEK || newPosition.mediaItem?.mediaId != activeMediaId) return
                    val item = active ?: return
                    forwardWatchdog.resetWindow()
                    finished = false
                    saved.checkpoint(item, newPosition.positionMs, player.duration, false, urgent = true)
                }
                override fun onEvents(player: Player, events: Player.Events) {
                    val snapshot = current.value
                    val exo = engine ?: return
                    if (snapshot.episode == null || player.currentMediaItem?.mediaId != activeMediaId) return
                    tick(player.isPlaying)
                    if (events.containsAny(Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_IS_PLAYING_CHANGED,
                        Player.EVENT_PLAYBACK_STATE_CHANGED)) {
                        val userPaused = events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED) && !player.playWhenReady
                        checkpoint(player, urgent = userPaused || player.playbackState == Player.STATE_ENDED)
                    }
                    watch(canWatch(player))
                    // A transient placeholder timeline during rebuffering is not a new,
                    // unseekable episode. The mediaId guard above isolates the previously known duration.
                    val duration = player.duration.takeIf { player.isCurrentMediaItemSeekable && it > 0 }
                        ?: snapshot.durationMs.takeIf { player.playbackState == Player.STATE_BUFFERING } ?: 0L
                    val size = activeSourceBytes.get().takeIf { it > 0 } ?: snapshot.mediaSizeBytes
                    current.value = snapshot.copy(
                        playing = player.isPlaying,
                        buffering = player.playWhenReady && player.playbackState == Player.STATE_BUFFERING,
                        error = forcedError ?: player.playerError?.let(::failure),
                        recovering = snapshot.recovering && !player.isPlaying && player.playerError == null && forcedError == null,
                        durationMs = duration,
                        speed = player.playbackParameters.speed,
                        mediaSizeBytes = size,
                        quality = if (player.playbackState == Player.STATE_READY) exo.audioFormat?.let {
                            podcastAudioQuality(it, estimatePodcastBitrate(size, duration))
                        } ?: snapshot.quality else snapshot.quality
                    )
                }
            })
        }

    private fun beginPodcastHandover(): Boolean {
        if (audioFocus.isCallActive()) return false
        if (session.value == null) {
            music.pause(detail = "RSS-подкаст", silent = true)
            audioFocus.releaseFocusAndSessionNow()
        }
        return true
    }

    fun play(episode: PodcastEpisode, feedUrl: String, feedTitle: String, siblings: List<PodcastEpisode>? = null) {
        select(PodcastHistoryEntry(episode, feedUrl, feedTitle), siblings, startPlaying = true)
    }

    internal fun skipEpisode(delta: Int) {
        val p = session.value ?: return
        val target = queue.neighbor(delta) ?: return
        select(target, siblings = null, startPlaying = p.playWhenReady)
    }

    private fun select(selected: PodcastHistoryEntry, siblings: List<PodcastEpisode>?, startPlaying: Boolean) {
        val episode = selected.episode
        if (!episode.isPodcastAudio()) return
        val feedTitle = selected.feedTitle
        if (!beginPodcastHandover()) return
        val player = player()
        queue.select(selected, siblings)
        neighbors.value = queue.neighbors()
        val local = downloads.fileFor(selected)
        if (active?.matches(selected) == true && current.value.episode?.audioUrl == episode.audioUrl &&
            current.value.offline == (local != null) && !finished) {
            session.value = player
            if (startPlaying) resume(player) else player.pause()
            return
        }
        checkpoint(player)
        tick(false); watch(false); forcedError = null
        cancelNetworkTransfer()
        forwardWatchdog.newRequest()
        val entry = saved.begin(selected)
        active = entry
        activeMediaId = "rss:" + ++serial
        finished = false
        val length = AtomicLong(local?.length() ?: -1L)
        activeSourceBytes = length
        current.value = Snapshot(episode = episode, feedTitle = feedTitle, buffering = startPlaying, speed = player.playbackParameters.speed,
            entry = entry, offline = local != null, mediaSizeBytes = length.get().takeIf { it > 0 })
        val item = MediaItem.Builder()
                .setMediaId(activeMediaId)
                .setUri(local?.let(Uri::fromFile) ?: Uri.parse(episode.audioUrl))
                .setMimeType(episode.mimeType.takeIf { local == null })
                .setMediaMetadata(MediaMetadata.Builder().setTitle(episode.title).setArtist(feedTitle)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE).build())
                .build()
        player.setMediaSource((if (local != null) localSources else networkSources(length)).createMediaSource(item), entry.positionMs)
        // Let the system see the selected item, not an empty timeline or a previously played episode.
        session.value = player
        player.playWhenReady = startPlaying
        player.prepare()
        watch(canWatch(player))
    }

    fun toggle() {
        val player = engine ?: return
        if (session.value === player && player.playWhenReady &&
            player.playbackState != Player.STATE_ENDED && !hasFailure(player) && !isSuppressed(player)) {
            player.pause()
            checkpoint(player)
        } else playSelected(player)
    }

    internal fun playFromSession(expected: Player) {
        val player = engine ?: return
        // A queued command from a controller still attached to an obsolete engine must not take over music.
        if (session.value !== expected || player !== expected) return
        if (PodcastRecoveryRules.hasActiveRequest(player.playWhenReady, hasFailure(player),
                player.playbackState == Player.STATE_BUFFERING, player.playbackState == Player.STATE_READY,
                isSuppressed(player))) return
        playSelected(player)
    }

    internal fun prepareFromSession(expected: Player) {
        val player = engine ?: return
        // Media3 calls prepare before play on STATE_IDLE. Let the explicit Play reset recovery state first.
        if (session.value === expected && player === expected && !hasFailure(player)) player.prepare()
    }

    private fun playSelected(player: ExoPlayer) {
        val entry = active ?: return
        if (!current.value.offline && downloads.fileFor(entry) != null) {
            select(entry, siblings = null, startPlaying = true)
        } else if (beginPodcastHandover()) {
            session.value = player
            resume(player)
        }
    }

    private fun resume(player: ExoPlayer) {
        if (hasFailure(player)) cancelNetworkTransfer()
        forcedError = null
        forwardWatchdog.newRequest()
        current.value = current.value.copy(error = null, recovering = false, buffering = player.playbackState != Player.STATE_READY)
        if (finished || player.playbackState == Player.STATE_ENDED) {
            finished = false
            player.seekTo(0)
        }
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.play()
        watch(canWatch(player))
    }

    fun seek(ms: Long) {
        val player = engine ?: return
        if (player.isCurrentMediaItemSeekable) player.seekTo(ms.coerceIn(0L, player.duration.coerceAtLeast(0L)))
    }

    fun speed(value: Float) {
        if (speedPreference.set(value)) {
            engine?.setPlaybackSpeed(value)
            current.value = current.value.copy(speed = value)
        }
    }

    fun yieldToMusic() {
        if (session.value != null) {
            engine?.let { it.pause(); checkpoint(it) }
            session.value = null
            watch(false)
        }
    }

    fun release() {
        engine?.let { checkpoint(it) }
        tick(false); watch(false); forcedError = null
        cancelNetworkTransfer()
        active = null; finished = false
        session.value = null
        val old = engine
        engine = null
        old?.release()
        current.value = Snapshot(speed = speedPreference.read())
    }
}

private fun causeChain(error: Throwable): Sequence<Throwable> = generateSequence(error) { it.cause }.take(12)

internal fun podcastPlaybackFailure(error: Throwable, errorName: String): String {
    val chain = causeChain(error).toList()
    if (chain.any { it is PodcastFakeIp }) return "Аудио: сеть вернула подменный DNS-адрес (Fake-IP). Попробуйте другую сеть."
    return when {
        chain.any { it is UnknownHostException } -> "Аудио: сеть не вернула публичный адрес сервера."
        chain.any { it is SocketTimeoutException } -> "Аудио: сервер не успел передать данные. Попробуйте другую сеть."
        chain.any { it is EpisodeHttpError && it.status == 403 } ->
            "Аудио: сервер отклонил запрос (HTTP 403). Попробуйте другой выпуск."
        else -> chain.filterIsInstance<IOException>().mapNotNull { it.message }.firstOrNull {
            it.matches(Regex("HTTP [0-9]{3}")) || it in setOf("Некорректный диапазон", "Сервер не поддержал продолжение с нужного байта",
                "Вместо аудио получен текст", "Издатель вернул не аудио", "Недопустимое перенаправление RSS", "Размер выпуска изменился", "Файл выпуска изменился")
        }?.let { "Сервер подкаста: " + it } ?: "Не удалось воспроизвести выпуск (" + errorName + ")."
    }
}

internal fun podcastDeniedByPublisher(error: Throwable): Boolean =
    causeChain(error).any { it is EpisodeHttpError && when (it.status) { 401, 403, 404, 410 -> true; else -> false } }

@OptIn(UnstableApi::class)
internal fun podcastSources(factory: androidx.media3.datasource.DataSource.Factory): ProgressiveMediaSource.Factory =
    ProgressiveMediaSource.Factory(factory).setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy(1) {
        override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
            if (podcastDeniedByPublisher(info.exception)) C.TIME_UNSET else super.getRetryDelayMsFor(info)
    })

@OptIn(UnstableApi::class)
internal fun localPodcastSources(context: Context) = podcastSources(DefaultDataSource.Factory(context))

@OptIn(UnstableApi::class)
internal fun podcastBuffer(): DefaultLoadControl = DefaultLoadControl.Builder()
    .setBufferDurationsMsForStreaming(10_000, 55_000, 1_000, 2_500).build()

/** Overall average over the real media representation; includes container overhead, not connection speed. */
internal fun estimatePodcastBitrate(fileBytes: Long?, durationMs: Long): Int? {
    if (fileBytes == null || fileBytes !in 1..1_099_511_627_776L || durationMs !in 1_000L..691_200_000L) return null
    return ((fileBytes * 8_000L + durationMs / 2L) / durationMs).takeIf { it in 8_000L..100_000_000L }?.toInt()
}
