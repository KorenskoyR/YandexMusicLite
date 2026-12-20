package com.korenskoy.yandexmusic.data.repository

import com.korenskoy.yandexmusic.domain.repository.*
import org.junit.Assert.*
import org.junit.Test

class MusicStreamBadgeTest {
    private fun flac(avg: Int = -1, peak: Int = -1, container: String? = null) =
        resolveDetectedAudioFormat("1", "audio/flac", peak, avg, containerMimeType = container)!!
    @Test fun cacheUsesDetectedRateAndPreservesContainer() {
        assertEquals("FLAC-MP4 · 936 кбит/с · из кэша", musicStreamBadge("1", flac(935800, 1411000, "audio/mp4"),
            MusicBadgeSource("1", "flac-mp4", 1411, MusicSourceKind.CACHE)))
    }
    @Test fun sourceMustBelongToThisTrackAndCodec() {
        assertEquals("FLAC", musicStreamBadge("1", flac(), MusicBadgeSource("old", "flac-mp4", 1411, MusicSourceKind.CACHE)))
        assertNull(musicStreamBadge("2", flac(), null))
        assertEquals("FLAC", musicStreamBadge("1", flac(), MusicBadgeSource("1", "mp3", 320)))
        assertEquals("FLAC", musicStreamBadge("1", flac(container = "audio/flac"), MusicBadgeSource("1", "flac-mp4")))
    }
    @Test fun differentiateReportedPeakFileAverageAndMissingRate() {
        assertEquals("FLAC · до 1411 кбит/с", musicStreamBadge("1", flac(peak = 1411000), null))
        assertEquals("FLAC-MP4 · 1411 кбит/с (заявл.)", musicStreamBadge("1", flac(), MusicBadgeSource("1","flac-mp4",1411)))
        assertEquals("FLAC-MP4 · из кэша", musicStreamBadge("1", null, MusicBadgeSource("1","flac-mp4", kind=MusicSourceKind.CACHE)))
        val avg = musicFileAverageKbps(20_000_000, 200_000)
        assertEquals(800, avg)
        assertNull(musicFileAverageKbps(2000, -1))
        assertEquals("FLAC · ≈800 кбит/с", musicStreamBadge("1", flac().copy(bitrateKbps=avg!!, rateKind=MusicRateKind.FILE_AVERAGE), null))
    }
}
