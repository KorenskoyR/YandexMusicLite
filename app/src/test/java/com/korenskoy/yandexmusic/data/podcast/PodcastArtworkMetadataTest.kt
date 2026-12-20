package com.korenskoy.yandexmusic.data.podcast

import org.junit.Assert.*
import org.junit.Test

class PodcastArtworkMetadataTest {
    private val feed = "https://publisher.example/show/feed.rss"
    private val ns = "http://www.itunes.com/dtds/podcast-1.0.dtd"

    @Test fun resolvesPublisherChannelAndEpisodeArtAndDoesNotConfuseTitles() {
        val rss = """<rss xmlns:i="$ns"><channel><title>Передача</title>
            <image><url>generic.png</url><title>Игнорируется</title></image>
            <item><title>Выпуск</title><i:image href="/episode.jpg"/><enclosure url="ep.mp3"/></item>
            <i:image href="cover.webp"/></channel></rss>"""
        val result = PodcastXml.parse(rss,feed)
        assertEquals("Передача",result.title)
        assertEquals("https://publisher.example/show/cover.webp",result.artworkUrl)
        assertEquals("https://publisher.example/episode.jpg",result.episodes.single().artworkUrl)
    }

    @Test fun rssStandardFallbackRejectsPrivateAndFakeItunesNamespaces() {
        val rss = """<rss xmlns:i="$ns" xmlns:x="https://invalid.example"><channel><title>Real</title>
            <image><url>../generic.jpg</url></image><i:image href="http://publisher.example/bad.jpg"/>
            <x:image href="https://publisher.example/ignored.jpg"/>
            <item><title>Good</title><i:image href="https://127.0.0.1/image.jpg"/><enclosure url="ep.mp3"/></item>
            </channel></rss>"""
        val result = PodcastXml.parse(rss,feed)
        assertEquals("https://publisher.example/generic.jpg",result.artworkUrl)
        assertNull(result.episodes.single().artworkUrl)
    }

    @Test fun directoryUsesPublicAppleArtworkAndNoLookalikeDomain() {
        fun art(large:String,small:String): String? {
            val row = """{"kind":"podcast","collectionName":"Show","feedUrl":"$feed",
                "collectionViewUrl":"https://podcasts.apple.com/ru/podcast/show/id123",
                "artworkUrl600":"$large","artworkUrl100":"$small"}"""
            return PodcastDirectory.parse("""{"results":[$row]}""").single().artworkUrl
        }
        val hires = "https://is1-ssl.mzstatic.com/show/600.jpg"
        val small = "https://is2-ssl.mzstatic.com/show/100.jpg"
        assertEquals(hires,art(hires,small))
        assertEquals(small,art("https://localhost/no",small))
        assertNull(art("https://is2.mzstatic.com.other.example/x","http://is2.mzstatic.com/y"))
    }

    @Test fun dimensionsAndMemoryAreBoundedBeforeRealDecode() {
        assertNull(PodcastArtwork.sample(0,512,512))
        assertNull(PodcastArtwork.sample(10000,10000,512))
        assertNull(PodcastArtwork.sample(20000,1,512))
        assertEquals(8,PodcastArtwork.sample(3000,3000,512))
        assertEquals(1,PodcastArtwork.sample(512,512,512))
    }
}
