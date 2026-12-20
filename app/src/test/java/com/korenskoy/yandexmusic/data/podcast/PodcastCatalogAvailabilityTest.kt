package com.korenskoy.yandexmusic.data.podcast

import org.junit.Assert.*
import org.junit.Test

class PodcastCatalogAvailabilityTest {
    @Test fun finitePagesDeduplicateShowsAndStop() {
        fun show(feed: String) = PodcastDirectoryShow(feed, "author", feed, "")
        val radio = show(RadioTOfficial.RSS)
        val rows = (1..5).map { show("https://publisher.test/podcast/$it.rss") }
        val queue = PodcastCatalogQueue(listOf(radio, show(RadioTOfficial.FEEDBURNER_RSS)) + rows + rows)
        assertEquals(4, queue.takePage().size)
        assertTrue(queue.hasMore)
        assertEquals(rows.takeLast(2), queue.takePage())
        assertFalse(queue.hasMore)
        assertTrue(queue.takePage().isEmpty())
    }

    @Test fun proofExpiresAndCannotCrossDefaultNetworks() {
        val episode = PodcastEpisode("Episode", "https://publisher.test/sample.mp3", "audio/mpeg")
        val proof = PodcastCatalogProof(episode, null, 7L, 1000L)
        assertTrue(proof.isFresh(7L, 1000L + PROOF_AGE_MS - 1L))
        assertFalse(proof.isFresh(7L, 1000L + PROOF_AGE_MS))
        assertFalse(proof.isFresh(8L, 1001L))
        assertFalse(proof.isFresh(null, 1001L))
    }

    @Test fun detectsAudioButNeverHtmlRedirectOrInvalidRange() {
        assertTrue(PodcastAudioPrefix.acceptsHeaders(206, "bytes 0-15/12345", "audio/mpeg"))
        assertTrue(PodcastAudioPrefix.acceptsHeaders(200, null, "audio/flac"))
        assertFalse(PodcastAudioPrefix.acceptsHeaders(206, "bytes 8-15/12345", "audio/mpeg"))
        assertFalse(PodcastAudioPrefix.acceptsHeaders(302, null, "audio/mpeg"))
        assertFalse(PodcastAudioPrefix.acceptsHeaders(403, null, "audio/mpeg"))
        assertFalse(PodcastAudioPrefix.acceptsHeaders(200, null, "text/html"))
        assertFalse(PodcastAudioPrefix.acceptsHeaders(206, "bytes 0-63/12345", "video/mp4"))
        for (prefix in listOf("ID3", "fLaC", "OggS00000000OpusHead", "RIFF0000WAVE", "0000ftypM4A ")) {
            val bytes = prefix.toByteArray()
            assertTrue(prefix, PodcastAudioPrefix.looksLikeAudio(bytes, bytes.size))
        }
        assertFalse(PodcastAudioPrefix.looksLikeAudio("<html>Not audio".toByteArray(), 15))
        assertFalse(PodcastAudioPrefix.looksLikeAudio("0000ftypisom".toByteArray(), 12))
    }
}
