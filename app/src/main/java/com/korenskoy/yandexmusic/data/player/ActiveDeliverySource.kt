package com.korenskoy.yandexmusic.data.player

import androidx.media3.common.MediaItem
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import java.io.File

/** The decoder can keep reading an open download after a route or sound-mode change.
 * Decisions about what may be opened next must not change the current source label. */
internal fun TrackDetailsDto.activeDeliverySource(item: MediaItem?, reserveDir: File): DeliverySource {
    if (item == null || item.mediaId != idString) return DeliverySource.UNKNOWN
    val uri = item.localConfiguration?.uri ?: return DeliverySource.UNKNOWN
    if (isRadio) return DeliverySource.RADIO
    if (isLocal) return DeliverySource.LOCAL
    return when (uri.scheme) {
        "file" -> {
            val path = uri.path ?: return DeliverySource.UNKNOWN
            if (File(path).parentFile == reserveDir) DeliverySource.CACHE else DeliverySource.DOWNLOAD
        }
        "content" -> DeliverySource.DOWNLOAD
        "http", "https" -> DeliverySource.STREAM
        else -> DeliverySource.UNKNOWN
    }
}
