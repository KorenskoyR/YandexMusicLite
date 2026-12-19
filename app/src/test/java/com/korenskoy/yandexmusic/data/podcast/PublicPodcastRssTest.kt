package com.korenskoy.yandexmusic.data.podcast

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class PublicPodcastRssTest {
    private val document = "https://publisher.example/show/feed.rss".toHttpUrl()
    private fun parse(items: String) = PublicPodcastRss.parse(
        """<rss version="2.0"><channel><title>Передача &amp; гости</title>$items</channel></rss>""", document)

    @Test fun resolvesPublicRelativeAudioAndProvidesFallbackTitle() {
        val result = parse("""
            <item><title>Открытый выпуск</title><enclosure url="ep.mp3" type="audio/mpeg"/></item>
            <item><enclosure url="../record.m4a?token=abcd" type="application/octet-stream"/></item>
        """)
        assertEquals("Передача & гости", result.title)
        assertEquals(listOf(
            PublicPodcastEpisode("Открытый выпуск", "https://publisher.example/show/ep.mp3"),
            PublicPodcastEpisode("Без названия", "https://publisher.example/record.m4a?token=abcd")
        ), result.episodes)
    }

    @Test fun skipsPrivateOrNonAudioEnclosuresAndCanTryLaterValidEnclosure() {
        val result = parse("""
            <item><title>Audio</title>
                <enclosure url="http://publisher.example/f.mp3" type="audio/mpeg"/>
                <enclosure url="https://127.0.0.1/f.mp3" type="audio/mpeg"/>
                <enclosure url="https://user:secret@publisher.example/f.mp3" type="audio/mpeg"/>
                <enclosure url="/picture.jpg" type="image/jpeg"/>
                <enclosure url="/video.mp4" type="video/mp4"/>
                <enclosure url="/list.m3u8?x=3" type="audio/mpeg"/>
                <enclosure url="/list" type="audio/x-mpegurl"/>
                <enclosure url="/served" type="audio/mpeg; charset=UTF-8"/>
            </item>
        """)
        assertEquals(listOf(PublicPodcastEpisode("Audio", "https://publisher.example/served")), result.episodes)
    }

    @Test fun deduplicatesBothGuidAndAudioUrlWithoutTreatingGuidAsNetworkInput() {
        val result = parse("""
            <item><title>First</title><guid>opaque</guid><enclosure url="one.mp3"/></item>
            <item><title>Duplicate guid</title><guid>opaque</guid><enclosure url="two.mp3"/></item>
            <item><title>Duplicate URL</title><guid>distinct</guid><enclosure url="one.mp3"/></item>
            <item><title>New</title><guid>distinct</guid><enclosure url="three.mp3"/></item>
        """)
        assertEquals(listOf("First", "New"), result.episodes.map { it.title })
    }

    @Test fun ignoresNamespacedImitationsAndNestedAttachments() {
        val result = parse("""
            <item xmlns:x="https://another.example/ns">
                <x:title>Not RSS</x:title><description><enclosure url="/nested.mp3"/></description>
                <x:enclosure url="/fake.mp3"/><enclosure url="/audio.opus" type="audio/ogg"/>
            </item>
        """)
        assertEquals(listOf(PublicPodcastEpisode("Без названия", "https://publisher.example/audio.opus")), result.episodes)
    }

    @Test fun refusesMarkupDeclarationsWrongContainersAndPrivateBase() {
        assertThrows(IOException::class.java) {
            PublicPodcastRss.parse("<!DOCTYPE rss><rss><channel/></rss>", document)
        }
        assertThrows(IOException::class.java) { PublicPodcastRss.parse("<feed/>", document) }
        assertThrows(IOException::class.java) { PublicPodcastRss.parse("<rss/>", document) }
        assertThrows(IOException::class.java) {
            PublicPodcastRss.parse("<rss><channel/></rss>", "https://127.0.0.1/feed".toHttpUrl())
        }
    }

    @Test fun boundsDepthBytesAndNumberOfEpisodes() {
        assertThrows(IOException::class.java) { parse("<s>".repeat(60) + "</s>".repeat(60)) }
        assertThrows(IOException::class.java) { parse("А".repeat(PublicPodcastRss.MAX_BYTES / 2)) }
        assertEquals(200, parse((1..205).joinToString("") { """<item><enclosure url="$it.mp3"/></item>""" }).episodes.size)
    }
}
