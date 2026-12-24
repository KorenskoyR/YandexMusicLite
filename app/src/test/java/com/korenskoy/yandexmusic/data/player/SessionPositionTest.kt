package com.korenskoy.yandexmusic.data.player

import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionPositionTest {
    private val track = TrackDetailsDto(id = JsonPrimitive("42"), durationMs = 120_000L)

    @Test
    fun finiteTrackOnlyOverridesItsOwnLiveFlagDuringPlayerSwaps() {
        assertTrue(track.isFiniteSessionItem("42"))
        assertFalse(track.isFiniteSessionItem("43"))
        assertFalse(track.isFiniteSessionItem(null))
        assertFalse(track.copy(id = JsonPrimitive("")).isFiniteSessionItem(""))
    }

    @Test
    fun radioIsLiveEvenWithStaleDurationOrMissingTransientFlag() {
        assertFalse(track.copy(isRadio = true).isFiniteSessionItem("42"))
        val restored = track.copy(id = JsonPrimitive("radio_42"))
        assertFalse(restored.isFiniteSessionItem("radio_42"))
    }

    @Test
    fun unknownDurationDoesNotOverrideThePlayer() {
        assertFalse(track.copy(durationMs = null).isFiniteSessionItem("42"))
        assertFalse(track.copy(durationMs = 0L).isFiniteSessionItem("42"))
        assertFalse(track.copy(durationMs = -1L).isFiniteSessionItem("42"))
    }
}
