package com.korenskoy.yandexmusic.data.player

import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.upstream.Allocator

/**
 * Keep the beginning of a progressive MP3 until the first refill. Media3 otherwise releases played
 * samples and reopens the network source even on a short rewind, also interrupting its disk writer.
 * The existing allocator cap still applies. Never reserve a minute of high-bitrate lossless audio.
 */
@UnstableApi
internal class RewindMediaSource private constructor(source: MediaSource) : WrappingMediaSource(source) {
    class Factory(private val source: MediaSource.Factory) : MediaSource.Factory by source {
        override fun createMediaSource(mediaItem: MediaItem): MediaSource {
            val child = source.createMediaSource(mediaItem)
            val config = mediaItem.localConfiguration ?: return child
            val key = config.customCacheKey ?: return child
            val music = !key.startsWith("radio_") && !key.startsWith("local_")
            val progressive = !config.uri.path.orEmpty().endsWith(".m3u8", ignoreCase = true)
            return if (music && progressive && config.uri.scheme in listOf("https", "http")) {
                RewindMediaSource(child)
            } else child
        }
    }

    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
        Period(super.createPeriod(id, allocator, startPositionUs))

    override fun releasePeriod(mediaPeriod: MediaPeriod) = super.releasePeriod((mediaPeriod as Period).child)

    private class Period(val child: MediaPeriod) : MediaPeriod by child, MediaPeriod.Callback {
        private lateinit var listener: MediaPeriod.Callback
        private var keepStart = false

        override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
            listener = callback
            child.prepare(this, positionUs)
        }

        override fun onPrepared(mediaPeriod: MediaPeriod) {
            val groups = child.trackGroups
            keepStart = groups.length == 1 && groups[0].length == 1 &&
                groups[0].getFormat(0).sampleMimeType == MimeTypes.AUDIO_MPEG
            listener.onPrepared(this)
        }

        override fun onContinueLoadingRequested(source: MediaPeriod) {
            listener.onContinueLoadingRequested(this)
        }

        override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) {
            if (!keepStart || positionUs >= KEEP_START_US) child.discardBuffer(positionUs, toKeyframe)
        }
    }

    private companion object {
        const val KEEP_START_US = (PlaybackBuffering.AHEAD_MAX_MS - PlaybackBuffering.AHEAD_MIN_MS) * 1000L
    }
}
