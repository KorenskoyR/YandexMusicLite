package com.korenskoy.yandexmusic.domain.repository

internal enum class MusicSourceKind(val label: String?) {
    STREAM(null), CACHE("из кэша"), OFFLINE("офлайн"), LIGHT("облегчённый")
}

enum class MusicRateKind { REPORTED, PEAK, FILE_AVERAGE }

internal data class MusicBadgeSource(
    val trackId: String,
    val codec: String? = null,
    // A value actually supplied for this variant. Not a fallback such as CD PCM's 1411.
    val declaredKbps: Int? = null,
    val kind: MusicSourceKind = MusicSourceKind.STREAM,
    val otherLabel: String? = null
) {
    fun description(): String? = if (codec?.startsWith("flac", true) == true) {
        listOfNotNull(codec.uppercase(), declaredKbps?.takeIf { it > 0 }?.let { "$it кбит/с (заявл.)" }, kind.label)
            .joinToString(" · ")
    } else otherLabel ?: kind.label
}

internal fun musicStreamBadge(id: String?, detected: DetectedAudioFormat?, requested: MusicBadgeSource?): String? {
    val source = requested?.takeIf { it.trackId == id }
    val fmt = detected?.takeIf { it.trackId == id } ?: return source?.description()
    val flac = fmt.codec == "FLAC"
    val compatible = source?.takeIf { it.codec?.substringBefore('-').equals(fmt.codec, true) }
    val variant = when {
        !flac -> fmt.codec
        fmt.container != null -> if (fmt.container == "MP4") "FLAC-MP4" else "FLAC"
        compatible?.codec.equals("flac-mp4", true) -> "FLAC-MP4"
        else -> "FLAC"
    }
    val rate = when {
        fmt.bitrateKbps > 0 -> when (fmt.rateKind) {
            MusicRateKind.FILE_AVERAGE -> "≈${fmt.bitrateKbps} кбит/с"
            MusicRateKind.PEAK -> "до ${fmt.bitrateKbps} кбит/с"
            MusicRateKind.REPORTED -> "${fmt.bitrateKbps} кбит/с"
        }
        flac -> compatible?.declaredKbps?.takeIf { it > 0 }?.let { "$it кбит/с (заявл.)" }
        else -> null
    }
    return listOfNotNull(variant, rate, source?.kind?.label).joinToString(" · ")
}

/** Average for an entire encoded file, including container overhead; never a range or PCM output. */
internal fun musicFileAverageKbps(totalBytes: Long, durationMs: Long): Int? {
    if (totalBytes <= 0 || durationMs <= 0) return null
    val rate = totalBytes.toDouble() * 8.0 / durationMs
    return if (rate >= 0.5 && rate < Int.MAX_VALUE) (rate + 0.5).toInt() else null
}
