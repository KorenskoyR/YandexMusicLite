package com.korenskoy.yandexmusic.di

import android.os.SystemClock
import com.korenskoy.yandexmusic.data.player.AudioFocusBridge
import com.korenskoy.yandexmusic.data.player.AudioOutputs
import com.korenskoy.yandexmusic.data.player.AudioFlow
import com.korenskoy.yandexmusic.data.player.BoostConfig
import com.korenskoy.yandexmusic.data.player.LoudnessBoostProcessor
import com.korenskoy.yandexmusic.data.player.ReadThroughCacheDataSourceFactory
import com.korenskoy.yandexmusic.data.player.RewindMediaSource
import com.korenskoy.yandexmusic.data.player.FiniteMp3Extractors
import com.korenskoy.yandexmusic.data.reserve.ProtectedCacheWindow
import com.korenskoy.yandexmusic.data.reserve.RoadReserve
import androidx.media3.exoplayer.analytics.AnalyticsListener
import java.util.concurrent.atomic.AtomicReference
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.audio.AudioSink
import com.korenskoy.yandexmusic.data.player.eq.EqualizerProcessor
import com.korenskoy.yandexmusic.data.player.eq.EqSettings
import com.korenskoy.yandexmusic.data.player.AppEqualizer
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.runBlocking
import com.korenskoy.yandexmusic.data.player.LinkRenewal
import android.net.Uri
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.core.net.toUri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.korenskoy.yandexmusic.data.download.CardAwareDataSourceFactory
import com.korenskoy.yandexmusic.data.download.CardStorage
import com.korenskoy.yandexmusic.data.download.OfflineArtworkMode
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager
import com.korenskoy.yandexmusic.data.player.EncrawDataSourceFactory
import com.korenskoy.yandexmusic.data.player.PlaybackBuffering
import com.korenskoy.yandexmusic.data.player.PlaybackJournal
import com.korenskoy.yandexmusic.data.player.PlaybackWakeLockHelper
import com.korenskoy.yandexmusic.data.player.SystemEqualizer
import com.korenskoy.yandexmusic.data.repository.PlayerRepositoryImpl
import com.korenskoy.yandexmusic.domain.repository.PlayerRepository
import android.content.Context
import com.korenskoy.yandexmusic.data.player.Media3PlaybackFocus
import androidx.media3.common.C
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import okhttp3.OkHttpClient
import okhttp3.Request
import javax.inject.Singleton

@OptIn(UnstableApi::class)
@Module
@InstallIn(SingletonComponent::class)
object PlayerModule {

    /**
     * A station on HLS (Like FM, Авторадио) offers 128, 64 and 32 kbit/s: always the best, never the thin 32.
     * A new one for each player: a selector belongs to one player.
     */
    internal fun bestVariantSelector(context: Context) = DefaultTrackSelector(
        context,
        DefaultTrackSelector.Parameters.Builder(context).setForceHighestSupportedBitrate(true).build()
    )

    private fun createConfiguredExoPlayer(
        context: Context,
        audioSessionId: Int,
        streamClient: OkHttpClient,
        readThroughFactory: (androidx.media3.datasource.DataSource.Factory) -> androidx.media3.datasource.DataSource.Factory,
        card: CardStorage,
        renewal: Renewal,
        eq: () -> EqSettings,
        flow: AudioFlow,
        boostRef: AtomicReference<BoostConfig>
    ): ExoPlayer =
        createConfiguredExoPlayer(context, streamClient, readThroughFactory, card, renewal, eq, flow, boostRef).apply {
            if (audioSessionId > 0) setAudioSessionId(audioSessionId)
        }

    /** How a link that ran out mid-track is renewed, and who is told. */
    private class Renewal(val renew: (String) -> Uri?, val onRenewed: (String) -> Unit)

    private fun createConfiguredExoPlayer(
        context: Context,
        streamClient: OkHttpClient,
        readThroughFactory: (androidx.media3.datasource.DataSource.Factory) -> androidx.media3.datasource.DataSource.Factory,
        card: CardStorage,
        renewal: Renewal,
        eq: () -> EqSettings,
        flow: AudioFlow,
        boostRef: AtomicReference<BoostConfig>
    ): ExoPlayer {
        // Both engines share the Media3 focus session across track and source transitions.
        val audioAttributes = Media3PlaybackFocus.musicAttributes

        val audioSoftwareCodecSelector = MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            val decoders = MediaCodecSelector.DEFAULT.getDecoderInfos(
                mimeType, requiresSecureDecoder, requiresTunnelingDecoder
            )
            if (mimeType.startsWith("audio/")) {
                decoders.sortedByDescending {
                    it.name.startsWith("c2.android.") || it.name.startsWith("OMX.google.")
                }
            } else {
                decoders
            }
        }

        // The app's own equalizer sits in the audio path of each player: every source, the crossfade too
        val renderersFactory = object : DefaultRenderersFactory(context) {
            @Suppress("DEPRECATION")
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean): AudioSink =
                DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
                    .setAudioOutputProvider(
                        flow.sourceAlignment.observe(
                            AudioTrackAudioOutputProvider.Builder(context)
                                .setAudioTrackBufferSizeProvider(audioTrackBufferSizeProvider())
                                .build()
                        )
                    )
                    .setAudioProcessors(
                        arrayOf(
                            LoudnessBoostProcessor(boostRef),
                            EqualizerProcessor(eq) { flow.fed(SystemClock.elapsedRealtime()) }
                        )
                    )
                    .build()
        }
            .setMediaCodecSelector(audioSoftwareCodecSelector)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)

        val encrawDataSourceFactory = EncrawDataSourceFactory(context, streamClient)
        // A link that ran out while the connection was broken is renewed inside ReadThrough so ReadThrough sees decrypted bytes
        val renewingFactory = LinkRenewal(encrawDataSourceFactory, renewal.renew, renewal.onRenewed)
        val cachedFactory = readThroughFactory(renewingFactory)
        // Encrypted tracks on the SD card are read through their own source; HTTP streams go through ReadThrough -> LinkRenewal -> Encraw
        val cardAware = CardAwareDataSourceFactory(cachedFactory, card)
        val progressive = DefaultMediaSourceFactory(cardAware, FiniteMp3Extractors())
            .setLoadErrorHandlingPolicy(PlaybackBuffering.PatientLoadErrors())
        val mediaSourceFactory = RewindMediaSource.Factory(progressive)

        return try {
            ExoPlayer.Builder(context, renderersFactory)
                .setTrackSelector(bestVariantSelector(context))
                .setMediaSourceFactory(mediaSourceFactory)
                .setLoadControl(PlaybackBuffering.loadControl())
                .setAudioAttributes(audioAttributes, /* handleAudioFocus= */ false)
                .setHandleAudioBecomingNoisy(true)
                // The processor and the Wi-Fi stay awake while the music plays: a sleeping Wi-Fi with the screen
                // off fills the buffer in jerks, and the music runs dry
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .build()
        } catch (e: Exception) {
            android.util.Log.w("PlayerModule", "ExoPlayer.Builder with WAKE_MODE_NETWORK failed, falling back", e)
            ExoPlayer.Builder(context, renderersFactory)
                .setTrackSelector(bestVariantSelector(context))
                .setMediaSourceFactory(mediaSourceFactory)
                .setLoadControl(PlaybackBuffering.loadControl())
                .setAudioAttributes(audioAttributes, /* handleAudioFocus= */ false)
                .setHandleAudioBecomingNoisy(true)
                .build()
        }
    }

    /**
     * A fresh link for a track of the service whose link ran out: the same way as for its start. Not for a station,
     * the user's own file or a FLAC stream (those keep the usual recovery).
     */
    private fun renewedLink(preloadManager: TrackPreloadManager, trackId: String): Uri? {
        if (trackId.startsWith("radio_") || trackId.startsWith("local_")) return null
        if (preloadManager.qualityOf(trackId)?.isLossless == true) return null
        return runBlocking {
            withTimeoutOrNull(RENEW_TIMEOUT_MS) {
                preloadManager.evictUrl(trackId)
                preloadManager.getOrFetchUrl(trackId)
            }
        }?.toUri()
    }

    internal const val AUDIO_TRACK_MIN_PCM_BUFFER_US = 300_000
    internal const val AUDIO_TRACK_MAX_PCM_BUFFER_US = 750_000
    internal const val AUDIO_TRACK_PCM_MULTIPLICATION_FACTOR = 2

    /** Balanced AudioTrack buffer prevents 4x PCM bloat and 349ms feed stalls on Xiaomi Android 16 + Bluetooth A2DP (#6). */
    @OptIn(UnstableApi::class)
    @Suppress("DEPRECATION")
    internal fun audioTrackBufferSizeProvider(): DefaultAudioTrackBufferSizeProvider =
        DefaultAudioTrackBufferSizeProvider.Builder()
            .setMinPcmBufferDurationUs(AUDIO_TRACK_MIN_PCM_BUFFER_US)
            .setMaxPcmBufferDurationUs(AUDIO_TRACK_MAX_PCM_BUFFER_US)
            .setPcmBufferMultiplicationFactor(AUDIO_TRACK_PCM_MULTIPLICATION_FACTOR)
            .build()

    private const val RENEW_TIMEOUT_MS = 15_000L

    @Provides
    @Singleton
    fun providePlayerRepository(
        @ApplicationContext context: Context,
        downloadManager: TrackDownloadManager,
        preloadManager: TrackPreloadManager,
        wakeLockHelper: PlaybackWakeLockHelper,
        equalizer: SystemEqualizer,
        appEqualizer: AppEqualizer,
        audioFocusBridge: AudioFocusBridge,
        card: CardStorage,
        reserve: RoadReserve,
        protectedWindow: ProtectedCacheWindow,
        journal: PlaybackJournal,
        @StreamClient streamClient: OkHttpClient
    ): PlayerRepository {
        val renewal = Renewal(
            renew = { trackId -> renewedLink(preloadManager, trackId) },
            onRenewed = { journal.record(PlaybackJournal.Kind.LINK_RENEWED) }
        )
        val eq = { appEqualizer.current }
        val flows = listOf(AudioFlow(), AudioFlow())
        val boostRefs = listOf(AtomicReference(BoostConfig()), AtomicReference(BoostConfig()))
        val readThroughWrap: (androidx.media3.datasource.DataSource.Factory) -> androidx.media3.datasource.DataSource.Factory = { upstream ->
            ReadThroughCacheDataSourceFactory(upstream, reserve, downloadManager, preloadManager, protectedWindow)
        }
        var repoRef: PlayerRepositoryImpl? = null
        fun analyticsListenerFor(playerProvider: () -> ExoPlayer) = object : AnalyticsListener {
            override fun onAudioSessionIdChanged(eventTime: AnalyticsListener.EventTime, audioSessionId: Int) {
                val repo = repoRef
                if (audioSessionId > 0 && (repo == null || repo.getActivePlayer() === playerProvider())) {
                    equalizer.updateSessionId(audioSessionId)
                }
            }

            override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) {
                val repo = repoRef
                if (repo != null && repo.getActivePlayer() === playerProvider()) {
                    audioFocusBridge.onAudioTrackInitialized()
                }
            }
        }
        val playerA = createConfiguredExoPlayer(context, equalizer.audioSessionId, streamClient, readThroughWrap, card, renewal, eq, flows[0], boostRefs[0])
        val playerB = createConfiguredExoPlayer(context, equalizer.audioSessionId, streamClient, readThroughWrap, card, renewal, eq, flows[1], boostRefs[1])
        playerA.addAnalyticsListener(analyticsListenerFor { playerA })
        playerB.addAnalyticsListener(analyticsListenerFor { playerB })
        return PlayerRepositoryImpl(
            playerA, playerB, preloadManager, wakeLockHelper, journal,
            readArtwork = { uri ->
                context.contentResolver.openInputStream(uri.toUri())?.use { input ->
                    val maxBytes = 256 * 1024
                    val buf = ByteArray(maxBytes + 1)
                    var total = 0
                    while (total < buf.size) {
                        val n = input.read(buf, total, buf.size - total)
                        if (n <= 0) break
                        total += n
                    }
                    if (total in 1..maxBytes) buf.copyOf(total) else null
                }
            },
            flows = flows,
            outputRoute = { AudioOutputs.current(context) },
            fetchArtwork = { coverUrl -> notificationArtwork(coverUrl, OfflineArtworkMode.imageClient()) },
            boostRefs = boostRefs
        ).also { repoRef = it }
    }

    /** A notification may start loading after the user has entered Downloads. The image dispatcher also cancels in-flight calls. */
    internal fun notificationArtwork(coverUrl: String, artworkClient: OkHttpClient): ByteArray? {
        if (OfflineArtworkMode.localOnly) return null
        return runCatching {
            val req = Request.Builder().url(coverUrl).build()
            artworkClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val maxBytes = 512L * 1024L
                val len = resp.body.contentLength()
                if (len > maxBytes) return@use null
                val src = resp.body.source()
                if (src.request(maxBytes + 1L) && src.buffer.size > maxBytes) return@use null
                val avail = src.buffer.size
                if (avail <= 0L || avail > maxBytes) return@use null
                src.buffer.readByteArray(avail)
            }
        }.getOrNull()
    }
}


