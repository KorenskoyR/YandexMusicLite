package com.korenskoy.yandexmusic.presentation.podcast

import android.content.Context
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.podcast.PublicPodcastFeed
import com.korenskoy.yandexmusic.data.podcast.PublicPodcastNetwork
import com.korenskoy.yandexmusic.data.podcast.publicPodcastSource
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.HiFiAlertDialog
import com.korenskoy.yandexmusic.presentation.hifi.HiFiDialogAction
import com.korenskoy.yandexmusic.presentation.hifi.HiFiType
import com.korenskoy.yandexmusic.presentation.hifi.hifiPress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun PublicPodcastDialog(onClose: () -> Unit, onBeforePlayback: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val playback = remember(context) { PublicPodcastPlayback(context) }
    var url by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var feed by remember { mutableStateOf<PublicPodcastFeed?>(null) }

    DisposableEffect(lifecycle, playback) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) playback.pause()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            playback.close()
        }
    }

    fun load() {
        val requested = url.trim()
        if (loading || !requested.startsWith("https://", ignoreCase = true)) return
        focus.clearFocus()
        playback.close()
        loading = true
        failed = false
        feed = null
        scope.launch {
            try {
                feed = PublicPodcastNetwork.load(requested)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            } finally {
                loading = false
            }
        }
    }

    val close = { playback.close(); onClose() }
    HiFiAlertDialog(
        onDismissRequest = close,
        title = stringResource(R.string.public_podcast_title),
        confirm = { HiFiDialogAction(stringResource(R.string.public_podcast_close), close) },
        content = {
            PublicPodcastBrowser(
                url, { url = it }, loading, failed, feed, playback.state, ::load,
                { audioUrl ->
                    if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        playback.toggle(audioUrl, onBeforePlayback)
                    }
                }
            )
        },
    )
}

internal enum class PublicPodcastPhase { PAUSED, CONNECTING, PLAYING, FAILED }

internal data class PublicPodcastStatus(
    val audioUrl: String,
    val phase: PublicPodcastPhase,
)

@Composable
internal fun PublicPodcastBrowser(
    url: String,
    onUrl: (String) -> Unit,
    loading: Boolean,
    failed: Boolean,
    feed: PublicPodcastFeed?,
    playback: PublicPodcastStatus?,
    onLoad: () -> Unit,
    onEpisode: (String) -> Unit,
) {
    val ink = HiFi.palette
    val canLoad = !loading && url.trim().startsWith("https://", ignoreCase = true)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = url,
            onValueChange = { onUrl(it.take(2048)) },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.public_podcast_rss_url)) },
            singleLine = true,
            enabled = !loading,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { if (canLoad) onLoad() }),
        )
        HiFiDialogAction(stringResource(R.string.public_podcast_load), onLoad, enabled = canLoad)
        if (loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(stringResource(R.string.public_podcast_loading), style = HiFiType.Caption)
        }
        if (failed) Text(stringResource(R.string.public_podcast_feed_error), color = ink.danger)
        if (feed != null) {
            Text(feed.title, style = HiFiType.RowTitle, color = ink.textPrimary)
            if (feed.episodes.isEmpty()) Text(stringResource(R.string.public_podcast_empty), style = HiFiType.Caption)
            feed.episodes.forEach { episode ->
                val phase = playback?.takeIf { it.audioUrl == episode.audioUrl }?.phase
                val active = phase == PublicPodcastPhase.PLAYING || phase == PublicPodcastPhase.CONNECTING
                val button = stringResource(if (active) R.string.public_podcast_pause else R.string.public_podcast_play)
                Row(
                    Modifier.fillMaxWidth().hifiPress({ onEpisode(episode.audioUrl) }, onClickLabel = button)
                        .heightIn(min = 48.dp).padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(episode.title, color = ink.textPrimary, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        when (phase) {
                            PublicPodcastPhase.CONNECTING -> Text(stringResource(R.string.public_podcast_connecting), style = HiFiType.Caption)
                            PublicPodcastPhase.FAILED -> Text(stringResource(R.string.public_podcast_playback_error), color = ink.danger, style = HiFiType.Caption)
                            else -> Unit
                        }
                    }
                    Icon(if (active) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, null, tint = ink.textSecondary)
                }
                HorizontalDivider(color = ink.hairline)
            }
        }
    }
}

/** Dialog-local and main-thread confined. Audio focus is managed by Media3; no session/service. */
@OptIn(UnstableApi::class)
private class PublicPodcastPlayback(private val context: Context) : Player.Listener {
    var state by mutableStateOf<PublicPodcastStatus?>(null)
        private set
    private var engine: ExoPlayer? = null

    fun toggle(audioUrl: String, onBeforePlayback: () -> Unit) {
        val selected = state
        val current = engine
        if (current != null && selected?.audioUrl == audioUrl &&
            (selected.phase == PublicPodcastPhase.PLAYING || selected.phase == PublicPodcastPhase.CONNECTING)
        ) {
            pause()
            return
        }
        try {
            val same = selected?.audioUrl == audioUrl
            val wasEnded = same && current?.playbackState == Player.STATE_ENDED
            val source = if (!same || selected?.phase == PublicPodcastPhase.FAILED || current == null) {
                publicPodcastSource(audioUrl)
            } else null
            val player = current ?: ExoPlayer.Builder(context)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true)
                .setHandleAudioBecomingNoisy(true)
                .build().also { engine = it; it.addListener(this) }

            onBeforePlayback()
            state = PublicPodcastStatus(audioUrl, PublicPodcastPhase.CONNECTING)
            if (source != null) player.setMediaSource(source)
            if (wasEnded) player.seekToDefaultPosition()
            if (source != null || player.playbackState == Player.STATE_IDLE) player.prepare()
            player.play()
        } catch (_: Exception) {
            release()
            state = PublicPodcastStatus(audioUrl, PublicPodcastPhase.FAILED)
        }
    }

    override fun onEvents(player: Player, events: Player.Events) {
        val event = state ?: return
        if (player !== engine) return
        val phase = when {
            player.playerError != null -> PublicPodcastPhase.FAILED
            player.isPlaying -> PublicPodcastPhase.PLAYING
            player.playWhenReady && player.playbackState == Player.STATE_BUFFERING -> PublicPodcastPhase.CONNECTING
            else -> PublicPodcastPhase.PAUSED
        }
        state = event.copy(phase = phase)
    }

    fun pause() {
        engine?.pause()
    }

    private fun release() {
        val player = engine ?: return
        engine = null
        player.removeListener(this)
        player.release()
    }

    fun close() {
        release()
        state = null
    }
}
