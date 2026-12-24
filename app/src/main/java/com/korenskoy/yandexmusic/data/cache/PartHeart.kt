package com.korenskoy.yandexmusic.data.cache

import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import kotlinx.serialization.Serializable

/** Some accounts accept a chapter heart but omit it from the music feed. Keep it until observed there. */
@Serializable
internal data class PartHeart(
    val track: TrackDetailsDto,
    val liked: Boolean,
    val pending: Boolean,
    val listed: Boolean
)
