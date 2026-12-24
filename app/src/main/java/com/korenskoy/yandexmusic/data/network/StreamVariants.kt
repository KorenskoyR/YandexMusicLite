package com.korenskoy.yandexmusic.data.network

import com.korenskoy.yandexmusic.data.dto.DownloadInfoResponseDto

/**
 * Which of the streams `download-info` offers to play: the best first. A higher bitrate wins; at the
 * same bitrate AAC goes first (it sounds better than MP3 at an equal rate). Previews (30-second
 * fragments) are never chosen while a full track is offered.
 */
object StreamVariants {

    /** Codecs ExoPlayer plays from these links, by preference at an equal bitrate. */
    private val SUPPORTED = listOf("aac", "mp3")

    fun ranked(offered: List<DownloadInfoResponseDto>): List<DownloadInfoResponseDto> {
        val full = offered.filter { !it.preview && it.codec.lowercase() in SUPPORTED }
        val ranked = full.sortedWith(
            compareByDescending<DownloadInfoResponseDto> { it.bitrateInKbps }.thenBy { SUPPORTED.indexOf(it.codec.lowercase()) }
        )
        return ranked.ifEmpty {
            offered.filter { !it.preview }.ifEmpty { offered }
                .sortedByDescending { it.bitrateInKbps }
                .take(1)
        }
    }

    /** Only full streams with a known rate. The stable sort keeps AAC first at equal rates. */
    fun economical(offered: List<DownloadInfoResponseDto>): List<DownloadInfoResponseDto> =
        ranked(offered).filter { !it.preview && it.codec.lowercase() in SUPPORTED && it.bitrateInKbps > 0 }
            .sortedBy { it.bitrateInKbps }

    fun balanced(offered: List<DownloadInfoResponseDto>, ceiling: Int = 192): List<DownloadInfoResponseDto> {
        val full = economical(offered)
        return full.filter { it.bitrateInKbps <= ceiling }.sortedByDescending { it.bitrateInKbps } +
            full.filter { it.bitrateInKbps > ceiling }
    }

    /** True when [candidate] is a better stream than [current] (what a downloaded file has). */
    fun isBetter(candidate: TrackPreloadManager.StreamQuality, current: TrackPreloadManager.StreamQuality): Boolean =
        when {
            candidate.isLossless && current.isLossless -> false
            candidate.isLossless -> true
            current.isLossless -> false
            else -> candidate.bitrateKbps > current.bitrateKbps ||
                (candidate.bitrateKbps == current.bitrateKbps && rank(candidate.codec) < rank(current.codec))
        }

    /** "AAC 192 · MP3 192 · MP3 128" — what the server offered, best first. */
    fun describe(offered: List<DownloadInfoResponseDto>): String =
        offered.sortedWith(compareByDescending<DownloadInfoResponseDto> { it.bitrateInKbps }.thenBy { rank(it.codec) })
            .joinToString(" · ") { "${it.codec.uppercase()} ${it.bitrateInKbps}" + if (it.preview) " (фрагмент)" else "" }

    private val CODEC_PREFERENCE = listOf("flac", "flac-mp4", "aac", "mp3")
    private fun rank(codec: String) = CODEC_PREFERENCE.indexOf(codec.lowercase()).let { if (it < 0) CODEC_PREFERENCE.size else it }
}
