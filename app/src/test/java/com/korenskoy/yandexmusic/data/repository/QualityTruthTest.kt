package com.korenskoy.yandexmusic.data.repository

import com.korenskoy.yandexmusic.data.player.shouldRefreshSoundSource
import org.junit.Assert.*
import org.junit.Test

class QualityTruthTest {
    @Test fun unknownContainerAndPartialDataMustNotInventMp3() {
        for (m in listOf(null, "", "audio/mp4", "audio/ogg", "audio/raw", "application/octet-stream"))
            assertNull(resolveDetectedAudioFormat("1", m, 320000, -1, 7200000, 180000))
    }
    @Test fun detectedCodecDoesNotNeedAnInventedBitRate() {
        assertEquals("FLAC", resolveDetectedAudioFormat("1", "audio/flac", -1, -1)?.codec)
        val mp3 = resolveDetectedAudioFormat("1", "audio/mpeg", -1, -1)
        assertEquals("MP3", mp3?.codec)
        assertEquals(0, mp3?.bitrateKbps)
        assertEquals("AAC", resolveDetectedAudioFormat("2", "audio/mp4a-latm", 256000, -1)?.codec)
        assertEquals(320, resolveDetectedAudioFormat("2", "audio/mpeg", 320000, -1)?.bitrateKbps)
    }
    @Test fun modeChangeOnlyReresolvesEligibleSource() {
        assertTrue(shouldRefreshSoundSource(false, false, true))
        assertFalse(shouldRefreshSoundSource(false, false, false))
        assertTrue(shouldRefreshSoundSource(true, true, false))
        assertFalse(shouldRefreshSoundSource(true, false, true))
    }
}
