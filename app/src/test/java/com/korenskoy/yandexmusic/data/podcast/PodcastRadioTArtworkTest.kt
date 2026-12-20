package com.korenskoy.yandexmusic.data.podcast

import org.junit.Assert.*
import org.junit.Test

class PodcastRadioTArtworkTest {
    @Test fun onlyExactPublisherArtworkMapsToBundledEpisodeOrSeries() {
        fun path(url: String) = PodcastArtwork.packagedName(PodcastNetwork.checked(url))
        assertEquals("cover.png", path(RadioTOfficial.SERIES_ART))
        assertEquals("rt1042.jpg", path("https://radio-t.com/images/radio-t/rt1042.jpg"))
        assertEquals("rt1041.jpg", path("https://radio-t.com/images/radio-t/rt1041.jpg"))
        assertNull(path("https://radio-t.com.evil.example/images/radio-t/rt1042.jpg"))
        assertNull(path("https://radio-t.com/images/radio-t/rt1042.jpg?different=1"))
        assertNull(path("https://radio-t.com/images/radio-t/%72t1042.jpg"))
    }

    @Test fun radioTBoundsAcceptExactSequenceAndFinalShortChunkOnly() {
        assertEquals(PodcastArtwork.Bounds(8192,80989), PodcastArtwork.range("bytes 0-8191/80989", 0,8191,null))
        assertEquals(PodcastArtwork.Bounds(7261,80989), PodcastArtwork.range("bytes 73728-80988/80989",73728,81919,80989))
        assertNull(PodcastArtwork.range("bytes 8193-16383/80989",8192,16383,80989))
        assertNull(PodcastArtwork.range("bytes 8192-16383/80990",8192,16383,80989))
        assertNull(PodcastArtwork.range("bytes 8192-16384/80989",8192,16383,80989))
        assertNull(PodcastArtwork.range("bytes 0-8191/400000",0,8191,null))
        assertNull(PodcastArtwork.range("bytes 0-8191/*",0,8191,null))
    }

    @Test fun compactMetadataKeepsDifferentOfficialArtPerEpisodeAndRealSeriesCover() {
        val entries = (1042 downTo 1041).joinToString(",") { n ->
            """{"url":"https://radio-t.com/p/2026/12/12/podcast-$n/","title":"Радио-Т $n",
                  "image":"https://radio-t.com/images/radio-t/rt$n.jpg","audio_url":"https://cdn.radio-t.com/rt_podcast$n.mp3"}"""
        }
        val channel = RadioTOfficial.parse("[$entries]", RadioTOfficial.RSS)
        assertEquals(RadioTOfficial.SERIES_ART, channel.artworkUrl)
        assertEquals(listOf("https://radio-t.com/images/radio-t/rt1042.jpg","https://radio-t.com/images/radio-t/rt1041.jpg"),
            channel.episodes.map { it.artworkUrl })
    }
}
