package com.korenskoy.yandexmusic.data.player

import android.util.Log
import com.korenskoy.yandexmusic.BuildConfig
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.StreamQuality

/** Opt-in R8 experiment. No persistent identifiers, URLs, response headers or account data. */
internal class TransferProbe private constructor(private val label: String) {
    @Volatile private var received = 0L
    @Volatile private var written = 0L

    fun received(count: Int) {
        received += count
        if (received % REPORT_STEP < count) event("progress")
    }

    fun wrote(count: Int) {
        written += count
    }

    fun opened(length: Long, quality: StreamQuality?) {
        val codec = when (quality?.codec?.lowercase()) {
            "mp3", "aac", "flac", "he-aac" -> quality.codec.lowercase()
            else -> "other"
        }
        event("length=$length format=$codec rate=${quality?.bitrateKbps}")
    }

    fun event(state: String) {
        Log.i("YmlTransfer", "$label $state read=$received written=$written")
    }

    companion object {
        private const val REPORT_STEP = 1024 * 1024
        private val tracks = mutableMapOf<String, Int>()
        private var sequence = 0

        fun prefetchState(reason: String) {
            if (BuildConfig.QA_TRACE) Log.i("YmlTransfer", "prefetch state=$reason")
        }

        fun start(key: String, purpose: String, position: Long, length: Long): TransferProbe? {
            if (!BuildConfig.QA_TRACE) return null
            return synchronized(tracks) {
                val slot = tracks.getOrPut(key) { tracks.size + 1 }
                TransferProbe("n=${++sequence} slot=$slot $purpose").also {
                    it.event("from=$position requested=$length")
                }
            }
        }
    }
}
