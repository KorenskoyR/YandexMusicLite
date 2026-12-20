package com.korenskoy.yandexmusic.data.podcast

import android.app.Application
import android.content.ContextWrapper
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class PodcastHistoryTest {
    @get:Rule val folder = TemporaryFolder()
    private val context by lazy { object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getNoBackupFilesDir(): File = folder.root
    } }
    private val ep = PodcastEpisode("Эпизод", "https://cdn.example/ep.mp3", "audio/mpeg",
        "https://cdn.example/themes", "https://cdn.example/subs", "text/vtt", listOf(PodcastChapter(2000, "Тема")), "author-guid", "https://cdn.example/cover.png")
    private val sample = PodcastHistoryEntry(ep, "https://publisher.example/rss", "Программа")

    @Test fun reopenWithoutLifecycleOrSubscriptionRestoresFullEpisodeAndLastSeek() {
        PodcastHistory(context).use { running ->
            running.begin(sample)
            running.checkpoint(sample, 5000, 90000, ended = false, urgent = false)
            running.checkpoint(sample, 27123, 90000, ended = false, urgent = true)
            // Reopen the real database *before* close/release or any other lifecycle callback.
            PodcastHistory(context).use { reopened ->
                assertEquals(sample.copy(positionMs=27123, durationMs=90000), reopened.entries.value.single())
                assertEquals(27123L, reopened.begin(sample).positionMs)
            }
        }
    }

    @Test fun actualEndClearsContinueAndReplayStartsOver() {
        PodcastHistory(context).use { h ->
            h.begin(sample)
            h.checkpoint(sample, 89999, 90000, ended = false, urgent = true)
            assertFalse(h.entries.value.single().completed)
            h.checkpoint(sample, 90000, 90000, ended = true, urgent = true)
        }
        PodcastHistory(context).use { h ->
            assertTrue(h.entries.value.single().completed)
            assertEquals(0L, h.begin(sample).positionMs)
            h.checkpoint(sample, 1100, 90000, ended = false, urgent = true)
        }
        PodcastHistory(context).use { h ->
            assertEquals(sample.copy(positionMs=1100, durationMs=90000), h.entries.value.single())
        }
    }

    @Test fun guidSurvivesEnclosureChangeButNeverCrossesFeedsAndLateWritesCannotOverwrite() {
        val other = sample.copy(feedUrl = "https://other.example/rss")
        val revised = sample.copy(episode = ep.copy(audioUrl = "https://new.example/ep.mp3"))
        PodcastHistory(context).use { h ->
            h.begin(sample)
            h.checkpoint(sample, 12345, 60000, false, true)
            assertEquals(0L, h.begin(other).positionMs)
            h.checkpoint(sample, 99999, 100000, true, true) // late callback for old item
            assertEquals(12345L, h.begin(revised).positionMs)
        }
        PodcastHistory(context).use { h ->
            assertEquals(listOf(revised.copy(positionMs=12345, durationMs=60000), other), h.entries.value)
        }
    }

    @Test fun absentGuidFallsBackToAudioUrlAndKeepsBackwardsSeek() {
        val original = sample.copy(episode=ep.copy(guid=null))
        val other = original.copy(episode=original.episode.copy(audioUrl="https://cdn.example/other.mp3"))
        PodcastHistory(context).use { h ->
            h.begin(original)
            h.checkpoint(original, 10000, 60000, false, true)
            h.checkpoint(original, 900, -1, false, true)
            assertEquals(0L, h.begin(other).positionMs)
        }
        PodcastHistory(context).use { h ->
            assertEquals(900L, h.begin(original).positionMs)
            assertEquals(60000L, h.entries.value.first().durationMs)
        }
    }
}
