package com.korenskoy.yandexmusic.data.podcast

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class PodcastOffline15Test {
    private val item = PodcastHistoryEntry(PodcastEpisode("Title", "https://cdn.example/a.mp3", "audio/mpeg",
        inlineChapters = listOf(PodcastChapter(0, "Intro")), guid = "sample", artworkUrl = "https://cdn.example/cover.png"),
        "https://publisher.example/rss", "Publisher")

    @Test fun metadataRoundTripsWithArtworkAndChapters() {
        val json = Json.encodeToString(PodcastHistoryEntry.serializer(), item)
        assertEquals(item, Json.decodeFromString(PodcastHistoryEntry.serializer(), json))
    }

    @Test fun identityDoesNotChangeWhenPublisherMovesMp3WithSameGuid() {
        assertEquals(PodcastDownloads.keyFor(item), PodcastDownloads.keyFor(item.copy(episode =
            item.episode.copy(audioUrl = "https://new.example/x.mp3"))))
        assertNotEquals(PodcastDownloads.keyFor(item), PodcastDownloads.keyFor(item.copy(feedUrl = "https://other.example/rss")))
    }

    @Test fun urlIsFallbackForItemsWithoutGuid() {
        val plain = item.copy(episode = item.episode.copy(guid = null))
        assertNotEquals(PodcastDownloads.keyFor(plain), PodcastDownloads.keyFor(plain.copy(episode =
            plain.episode.copy(audioUrl = "https://new.example/x.mp3"))))
        assertTrue(PodcastDownloads.keyFor(plain).matches(Regex("[0-9a-f]{64}")))
    }
}
