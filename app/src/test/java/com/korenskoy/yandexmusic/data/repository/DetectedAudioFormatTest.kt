package com.korenskoy.yandexmusic.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DetectedAudioFormatTest {
    @Test
    fun bytesAndDurationAloneCannotIdentifyTheCodec() {
        for (missing in listOf(null, "", "  ")) {
            assertNull(resolveDetectedAudioFormat("cached", missing, -1, -1, 45_715_000L, 224_920L))
        }
    }

    @Test
    fun flacDoesNotNeedAnEstimatedBitrate() {
        assertEquals("FLAC", resolveDetectedAudioFormat("cached", "audio/flac", -1, -1)?.codec)
    }

    @Test
    fun knownMpegKeepsItsBitrateEstimate() {
        val result = resolveDetectedAudioFormat("radio", "audio/mpeg", -1, -1, 2_400_000, 60_000)
        assertEquals("MP3", result?.codec)
        assertEquals(320, result?.bitrateKbps)
    }
}
