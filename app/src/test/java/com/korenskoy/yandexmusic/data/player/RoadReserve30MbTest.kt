package com.korenskoy.yandexmusic.data.player

import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.reserve.ReserveEntry
import com.korenskoy.yandexmusic.data.reserve.ReservePolicy
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TDD reproduction for 30 MB road reserve option (#1) and safe handling of tracks larger than limit. */
class RoadReserve30MbTest {

    @Test
    fun roadReserveSizesInclude30MbOption() {
        assertEquals(listOf(0, 30, 100, 300, 500, 1024), SettingsRepository.ROAD_RESERVE_SIZES_MB)
        assertTrue(30 in SettingsRepository.ROAD_RESERVE_SIZES_MB)
    }

    @Test
    fun trackLargerThan30MbLimitDoesNotEvictExistingCache() {
        val limit30Mb = 30L * 1024L * 1024L
        val existing = listOf(
            ReserveEntry(
                track = TrackDetailsDto(id = JsonPrimitive("t1")),
                sizeBytes = 8L * 1024L * 1024L,
                codec = "mp3",
                bitrateKbps = 192,
                addedAtMs = 1L
            )
        )
        val hugeFlacBytes = 45L * 1024L * 1024L
        assertNull(
            "A 45 MB FLAC track must return null instead of evicting existing cache when limit is 30 MB",
            ReservePolicy.toEvict(existing, limitBytes = limit30Mb, incomingBytes = hugeFlacBytes, keep = emptySet())
        )
    }
}
