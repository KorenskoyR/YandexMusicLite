package com.korenskoy.yandexmusic.data.podcast

import org.junit.Assert.*
import org.junit.Test

class PodcastAudioPolicyTest {
    @Test fun videoAndAmbiguousMp4AreNotPodcastEpisodes() {
        val url = "https://publisher.example/episode.mp4"
        assertFalse(PodcastAudioPolicy.admits(url, "video/mp4"))
        assertFalse(PodcastAudioPolicy.admits(url, null))
        assertFalse(PodcastAudioPolicy.admits(url, "application/octet-stream"))
        assertTrue(PodcastAudioPolicy.admits(url, "audio/mp4"))
        assertTrue(PodcastAudioPolicy.admits("https://publisher.example/episode.mp3", null))
        assertFalse(PodcastAudioPolicy.admits("https://127.0.0.1/episode.mp3", "audio/mpeg"))
    }

    @Test fun mixedRssDisplaysAudioOnlyAndAllowsExplicitAudioMp4() {
        val xml = """<rss version="2.0"><channel><title>Publisher</title>
            <item><title>Video</title><enclosure type="video/mp4" url="https://publisher.example/video.mp4"/></item>
            <item><title>Unknown MP4</title><enclosure url="https://publisher.example/unknown.mp4"/></item>
            <item><title>Audio</title><enclosure type="audio/mp4" url="https://publisher.example/audio.mp4"/></item>
            </channel></rss>"""
        val page = PodcastXml.parse(xml, "https://publisher.example/feed.rss")
        assertEquals(listOf("Audio"), page.episodes.map { it.title })
    }

    @Test fun rejectsVideoMimeAndMislabeledHtmlWhenTransportOpens() {
        assertFalse(PodcastAudioPolicy.acceptsStreamType("video/mp4"))
        assertFalse(PodcastAudioPolicy.acceptsStreamType("text/html; charset=utf-8"))
        assertTrue(PodcastAudioPolicy.acceptsStreamType("audio/mp4"))
        assertTrue(PodcastAudioPolicy.startsWithDocument(" <!doctype html>".toByteArray()))
        assertFalse(PodcastAudioPolicy.startsWithDocument("ID3sample".toByteArray()))
    }
}
