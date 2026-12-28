package com.korenskoy.yandexmusic.data.player

import com.korenskoy.yandexmusic.data.dto.RotorSessionNewRequest
import com.korenskoy.yandexmusic.di.NetworkModule
import com.korenskoy.yandexmusic.domain.model.WaveStyle
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class RotorWireTest {
    @Test fun explicitTrackRequestSurvivesProductionSerializationForEveryStyle() {
        val json = NetworkModule.provideJson()
        for (style in WaveStyle.entries) {
            val tuning = WaveTuning(style = style)
            val seeds = tuning.toRotorSeeds()
            val request = RotorSessionNewRequest(
                seeds = seeds, queue = emptyList(), includeTracksInResponse = true,
                child = tuning.isChildMode, allowExplicit = tuning.allowExplicit
            )
            val wire = json.encodeToJsonElement(request).jsonObject
            assertEquals(style.name, JsonPrimitive(true), wire["includeTracksInResponse"])
            assertEquals(JsonArray(seeds.map { JsonPrimitive(it) }), wire["seeds"])
        }
    }
}
