package com.korenskoy.yandexmusic.data.podcast

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Optional Mac network check using the production episode-list and audio resolver.
 * Run with PODCAST_195_LIVE=1; never uses personal feeds, auth, Android device or DNS changes. */
class LivePodcastNetwork195Test {
    @Test fun publicInternationalSourcesAndAudio() = runBlocking {
        assumeTrue(System.getenv("PODCAST_195_LIVE") == "1")
        val shows = listOf("Planet Money" to "https://feeds.npr.org/510289/podcast.xml",
            "The Daily" to "https://feeds.simplecast.com/Sl5CSM3S",
            "BBC Global News Podcast" to "https://podcasts.files.bbci.co.uk/p02nq0gn.rss")
        var bbcOk = false
        for ((name,url) in shows) {
            var provider = "RSS"
            val start = System.nanoTime()
            val feed = try { resilientPodcastList(url,true, { PodcastRepository.loadFeed(url,20,6) },
                 { publicEpisodes(it)?.also { provider = "fyyd" } }) }
            catch (e: Exception) { println("$name feed failed: " + e.javaClass.simpleName + " " + e.message?.take(100)); continue }
            val first = feed.episodes.firstOrNull()
            if (first == null) { println("$name no audio enclosures"); continue }
            val elapsed = (System.nanoTime()-start) / 1_000_000
            var got = 0
            try {
                EpisodeStream(PodcastNetwork.audioClient, PodcastNetwork.audioRecovery).use { audio ->
                    audio.open(first.audioUrl,0,16_384)
                    val b = ByteArray(16_384)
                    while (got < b.size) { val n = audio.read(b,got,b.size-got); if (n <= 0) break; got += n }
                }
            } catch (e: Exception) { println("$name audio failed: " + e.javaClass.simpleName) }
            println("$name source=$provider episodes=" + feed.episodes.size + " ms=$elapsed audioBytes=$got")
            if (name.startsWith("BBC") && got == 16384) bbcOk = true
        }
        assertTrue("BBC must supply a real audio prefix through production HTTPS redirect handling", bbcOk)
    }
}
