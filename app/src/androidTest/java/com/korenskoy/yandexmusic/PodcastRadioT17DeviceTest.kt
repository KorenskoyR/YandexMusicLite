package com.korenskoy.yandexmusic

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.podcast.PodcastRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PodcastRadioT17DeviceTest {
    @Test fun appleDirectoryFeedIdStillOpensRadioT1042(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveRadioTFeed") == "true")
        val key = "https://feeds.feedburner.com/Radio-t"
        val feed = PodcastRepository.loadFeed(key)
        assertEquals(key, feed.url) // Keep saved subscriptions, position and downloads under the same key.
        val episode = feed.episodes.single { it.audioUrl == "https://cdn.radio-t.com/rt_podcast1042.mp3" }
        assertEquals("https://radio-t.com/p/2026/12/12//podcast-1042/", episode.guid)
        android.util.Log.i("PodcastRadioT17QA", "metadata=${if (feed.fromPublisherApi) "publisher-api" else "publisher-rss"} episodes=${feed.episodes.size}")
        Unit
    }
}
