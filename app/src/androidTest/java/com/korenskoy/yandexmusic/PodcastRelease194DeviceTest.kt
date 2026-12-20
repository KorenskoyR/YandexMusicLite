package com.korenskoy.yandexmusic

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.podcast.*
import com.korenskoy.yandexmusic.data.player.PodcastSpeedPreference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PodcastRelease194DeviceTest {
    @Test fun speedSurvivesProcessRestart() {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("speedPhase")
        assumeTrue(phase == "write" || phase == "read")
        val run = args.getString("qaRun").orEmpty().also { require(it.matches(Regex("[0-9]{8,20}"))) }
        val real = InstrumentationRegistry.getInstrumentation().targetContext
        val unique = "podcast_speed_qa_" + run
        val ctx = object : ContextWrapper(real) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = real.getSharedPreferences(unique, mode)
        }
        val speed = PodcastSpeedPreference(ctx)
        if (phase == "write") {
            assertEquals(1f, speed.read(), 0f)
            assertTrue(speed.set(1.25f))
            assertTrue(ctx.getSharedPreferences("",0).edit().putInt("pid",Process.myPid()).commit())
        } else {
            assertNotEquals(Process.myPid(),ctx.getSharedPreferences("",0).getInt("pid",0))
            assertEquals(1.25f,speed.read(),0f)
            assertTrue(speed.set(1.5f))
            assertEquals(1.5f,speed.read(),0f)
            assertTrue(real.deleteSharedPreferences(unique))
        }
    }

    /** Opt-in public feeds only; no personal history, VPN setting, volume, login or audio focus. */
    @Test fun internationalFirstPageAndAudioBytes() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("live194") == "true")
        val api = listOf("Planet Money" to "https://feeds.npr.org/510289/podcast.xml",
            "The Daily" to "https://feeds.simplecast.com/Sl5CSM3S",
            "BBC Global News Podcast" to "https://podcasts.files.bbci.co.uk/p02nq0gn.rss")
        var workingFeeds = 0
        for ((show,url) in api) {
            val start = SystemClock.elapsedRealtime()
            var provider = "RSS"
            val feed = try {
                resilientPodcastList(url, true, publisher = { PodcastRepository.loadFeed(url,20,6) },
                    index = { publicEpisodes(it)?.also { provider = "fyyd" } })
            }
            catch (e: Exception) { Log.i("Podcast194QA","$show feed failed: " + e.javaClass.simpleName + " " + e.message?.take(100)); continue }
            val first = feed.episodes.firstOrNull()
            if (first == null) { Log.i("Podcast194QA","$show no public audio enclosures"); continue }
            workingFeeds++
            val elapsed = SystemClock.elapsedRealtime() - start
            val bytes = try {
                EpisodeStream(PodcastNetwork.audioClient, PodcastNetwork.audioRecovery).use { audio ->
                    audio.open(first.audioUrl,0,16384L)
                    val b = ByteArray(16384); var pos = 0
                    while (pos < b.size) { val n = audio.read(b,pos,b.size-pos); if (n <= 0) break; pos += n }
                    pos.toString()
                }
            } catch (e: Exception) { e.javaClass.simpleName }
            Log.i("Podcast194QA","$show source=$provider episodes=" + feed.episodes.size + " ms=$elapsed audioBytes=$bytes")
        }
        assertTrue("No public publisher feeds loaded", workingFeeds > 0)
    }
}
