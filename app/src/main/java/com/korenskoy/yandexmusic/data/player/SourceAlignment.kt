package com.korenskoy.yandexmusic.data.player

import android.media.AudioDeviceInfo
import android.media.AudioTrack
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutput
import androidx.media3.exoplayer.audio.ForwardingAudioOutput
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider
import kotlin.math.abs

/**
 * Two copies of the same song must meet at the mixer. Some outputs keep returning
 * stale presentation timestamps while consuming PCM normally. Observe that gap
 * only during preparation. Media3 keeps its clock, volume and focus unchanged.
 */
internal class SourceAlignment {
    @Volatile
    private var request: Check? = null

    fun start() {
        request = Check()
    }

    fun stop() {
        request = null
    }

    fun offset(now: Long): Long = request?.offset(now) ?: 0L

    fun pending(): Boolean = request?.pending == true

    fun confirming(): Boolean = request?.confirming == true

    // The playback thread writes the readings. The application thread only
    // consumes the last confirmed pair, never the underlying AudioTrack.
    internal class Check {
        private data class Reading(val at: Long, val head: Long, val lag: Long, val output: Any)

        private var previous: Reading? = null

        // No reading yet and a single credible gap both need a bounded wait. A normal
        // or ineligible output should proceed as soon as its first reading arrives.
        private enum class Awaiting { FIRST, SECOND, NONE }

        @Volatile
        private var awaiting = Awaiting.FIRST

        val pending: Boolean get() = awaiting != Awaiting.NONE
        val confirming: Boolean get() = awaiting == Awaiting.SECOND

        @Volatile
        private var confirmed: Reading? = null

        fun accept(time: Long, headMs: Long, reportedMs: Long, output: Any) {
            val lag = headMs - reportedMs
            if (lag !in MIN_OFFSET_MS..MAX_OFFSET_MS || reportedMs < 0L) {
                reset()
                return
            }
            val old = previous
            if (old != null && time - old.at in 0 until MIN_INTERVAL_MS && old.output === output) return
            val next = Reading(time, headMs, lag, output)
            confirmed = next.takeIf { old != null && old.coherentWith(it) }
            previous = next
            awaiting = if (confirmed == null) Awaiting.SECOND else Awaiting.NONE
        }

        private fun Reading.coherentWith(next: Reading): Boolean {
            val duration = next.at - at
            val consumed = next.head - head
            return output === next.output && duration in MIN_INTERVAL_MS..MAX_INTERVAL_MS &&
                consumed > 0 && consumed > next.lag - lag &&
                abs(consumed - duration) <= TOLERANCE_MS && abs(next.lag - lag) <= TOLERANCE_MS
        }

        fun offset(now: Long): Long = confirmed?.takeIf { now - it.at in 0L..MAX_AGE_MS }?.lag ?: 0L

        fun reset() {
            previous = null
            confirmed = null
            awaiting = Awaiting.NONE
        }
    }

    @OptIn(UnstableApi::class)
    fun observe(provider: AudioOutputProvider): AudioOutputProvider =
        object : ForwardingAudioOutputProvider(provider) {
            override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
                val output = super.getAudioOutput(config)
                if (config.isOffload || config.isTunneling) return output
                if (!Util.isEncodingLinearPcm(config.encoding) || output !is AudioTrackAudioOutput) return output
                return object : ForwardingAudioOutput(output) {
                    private val token = Any()

                    override fun getPositionUs(): Long {
                        val position = super.getPositionUs()
                        request?.sample(output.audioTrack, position, token)
                        return position
                    }
                }
            }
        }

    private fun Check.sample(track: AudioTrack, positionUs: Long, token: Any) {
        try {
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING || track.underrunCount != 0 ||
                track.routedDevice?.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            ) {
                reset()
                return
            }
            val frames = track.playbackHeadPosition.toLong()
            val rate = track.sampleRate
            if (rate <= 0 || frames < 0 || positionUs < 0) return reset()
            accept(SystemClock.elapsedRealtime(), frames * 1000 / rate, positionUs / 1000, token)
        } catch (_: IllegalStateException) {
            reset()
        }
    }

    private companion object {
        // Ignore normal output latency and implausible differences. Media3 can
        // read its clock in bursts when rendering audio without video.
        const val MIN_OFFSET_MS = 700L
        const val MAX_OFFSET_MS = 4_500L
        const val MIN_INTERVAL_MS = 55L
        const val MAX_INTERVAL_MS = 600L
        const val MAX_AGE_MS = 400L
        const val TOLERANCE_MS = 55L
    }
}
