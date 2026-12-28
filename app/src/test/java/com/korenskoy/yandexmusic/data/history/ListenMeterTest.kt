package com.korenskoy.yandexmusic.data.history

import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ListenMeterTest {
    @Test fun thresholdIsInclusiveAndRecordedOncePerPlay() {
        val m = ListenMeter()
        assertFalse(m.sample(0, 0, 240000, true))
        assertFalse(m.sample(119999, 119999, 240000, true))
        assertTrue(m.sample(120000, 120000, 240000, true))
        m.discontinuity()
        assertFalse(m.sample(0, 121000, 240000, true))
        assertFalse(m.sample(122400, 243400, 240000, true))
    }

    @Test fun seekPauseBufferingAndUnknownDurationCannotManufactureAListen() {
        val m = ListenMeter()
        assertFalse(m.sample(0, 0, 0, true))
        assertFalse(m.sample(10000, 10000, 0, true))
        assertFalse(m.sample(0, 11000, 10001, true))
        assertFalse(m.sample(6000, 11100, 10001, true))
        assertFalse(m.sample(9000, 14100, 10001, false))
        m.discontinuity()
        assertFalse(m.sample(0, 16100, 10001, true))
        assertFalse(m.sample(5000, 21100, 10001, true))
        assertTrue(m.sample(5001, 21101, 10001, true))
    }

    @Test fun eventsContainNeitherLocalUrisNorTemporaryUrls() {
        val dto = TrackDetailsDto(id = JsonPrimitive("local_123"), title = "A",
            localUri = "content://private/file", coverUri = "https://avatars.yandex.net/example?sample=1")
        val event = ListenEvent.from("1", dto, "LOCAL", 1)
        assertNull(event.cover)
        assertNull(event.track().localUri)
        assertTrue(event.track().isLocal)
        assertNull(ListenEvent.from("1", dto.copy(localUri = null, id = JsonPrimitive("123")), "VIBE", 2).cover)
    }
}
