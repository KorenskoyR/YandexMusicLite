package com.korenskoy.yandexmusic.data.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi

/** Selected audio format, not a server offer or claim about the original recording. */
@OptIn(UnstableApi::class)
internal fun podcastAudioQuality(format: Format, estimatedBitrate: Int? = null): String? {
    val mime = format.sampleMimeType?.takeIf { it.startsWith("audio/") } ?: return null
    val codec = when (mime) {
        MimeTypes.AUDIO_MPEG -> "MP3"
        MimeTypes.AUDIO_AAC, "audio/aac" -> "AAC"
        MimeTypes.AUDIO_OPUS -> "Opus"
        MimeTypes.AUDIO_VORBIS -> "Vorbis"
        MimeTypes.AUDIO_FLAC -> "FLAC"
        MimeTypes.AUDIO_RAW -> "PCM"
        "audio/alac" -> "ALAC"
        "audio/ac3" -> "AC-3"
        "audio/eac3" -> "E-AC-3"
        else -> null // A container label or generic audio MIME is not a detected codec.
    }
    val pcmBits = when (format.pcmEncoding) {
        C.ENCODING_PCM_8BIT -> 8
        C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> 16
        C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 24
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN,
        C.ENCODING_PCM_FLOAT, C.ENCODING_PCM_FLOAT_BIG_ENDIAN -> 32
        C.ENCODING_PCM_DOUBLE, C.ENCODING_PCM_DOUBLE_BIG_ENDIAN -> 64
        else -> 0
    }
    val rate = format.sampleRate.takeIf { it > 0 }
    val pcmBitrate = if (mime == MimeTypes.AUDIO_RAW && rate != null && pcmBits > 0 && format.channelCount in 1..64)
        rate.toLong() * format.channelCount * pcmBits else null
    val bitrate = when {
        format.averageBitrate > 0 -> kbps(format.averageBitrate.toLong())
        pcmBitrate != null -> kbps(pcmBitrate)
        estimatedBitrate != null && estimatedBitrate > 0 -> "≈${kbps(estimatedBitrate.toLong())}"
        format.peakBitrate > 0 -> "${kbps(format.peakBitrate.toLong())} пик"
        else -> null
    }
    val sampleRate = rate?.let { hz ->
        if (hz < 1000) "$hz Гц"
        else {
            val fraction = (hz % 1000).toString().padStart(3, '0').trimEnd('0')
            val exact = if (fraction.isEmpty()) (hz / 1000).toString() else "${hz / 1000},$fraction"
            "$exact кГц"
        }
    }
    return listOfNotNull(codec, bitrate, sampleRate).takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

private fun kbps(bitsPerSecond: Long): String =
    if (bitsPerSecond < 1000L) "$bitsPerSecond бит/с" else "${(bitsPerSecond + 500L) / 1000L} кбит/с"
