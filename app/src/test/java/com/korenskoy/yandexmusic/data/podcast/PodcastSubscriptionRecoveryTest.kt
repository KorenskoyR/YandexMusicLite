package com.korenskoy.yandexmusic.data.podcast

import com.korenskoy.yandexmusic.presentation.podcast.PodcastSubscription
import com.korenskoy.yandexmusic.presentation.podcast.localSubscriptionFeed
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PodcastSubscriptionRecoveryTest {
    @get:Rule val tmp = TemporaryFolder()
    private val feed = PodcastFeed("Public fixture", RadioTOfficial.RSS, listOf(
        PodcastEpisode("One", "https://publisher.example/one.mp3", "audio/mpeg", guid = "episode-1")
    ))

    @Test fun eitherOfficialAliasReadsSameCacheWithoutRekeyingProgressOrLeakingPrivateFeeds() = runBlocking {
        val dir = tmp.newFolder()
        PodcastFeedCache(dir).put(feed)
        val cache = PodcastFeedCache(dir) // fresh process
        val alias = cache.read(RadioTOfficial.FEEDBURNER_RSS)!!
        assertEquals(RadioTOfficial.FEEDBURNER_RSS, alias.url)
        assertEquals(feed.episodes, alias.episodes)
        cache.put(alias.copy(title = "Updated"))
        assertEquals("Updated", cache.read(RadioTOfficial.RSS)?.title)
        assertNull(cache.read(RadioTOfficial.RSS + "?private=foo"))
        assertNull(cache.read("https://publisher.example/unrelated.rss"))
    }

    @Test fun deviceOnlyShelfKeepsPlayableRowsAndIgnoresUnrelatedRecords() {
        val sub = PodcastSubscription(feed.url, feed.title)
        val episode = PodcastHistoryEntry(feed.episodes.single(), sub.url, sub.title, positionMs = 62_000)
        val untrusted = episode.copy(feedUrl = "https://other.example/feed")
        val keep = localSubscriptionFeed(sub, listOf(untrusted, episode, episode))!!
        assertEquals(sub.url, keep.url)
        assertEquals(listOf(episode.episode), keep.episodes)
        assertNull(localSubscriptionFeed(sub, listOf(untrusted)))
        assertFalse(keep.hasMore)
    }
}
