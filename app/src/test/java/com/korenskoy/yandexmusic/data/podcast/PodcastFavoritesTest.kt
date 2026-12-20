package com.korenskoy.yandexmusic.data.podcast

import android.app.Application
import android.content.ContextWrapper
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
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
class PodcastFavoritesTest {
    @get:Rule val folder = TemporaryFolder()
    private val context by lazy { object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getNoBackupFilesDir(): File = folder.root
    } }
    private val file get() = File(folder.root, "rss-favorites-v1.json")
    private val episode = PodcastEpisode(
        title = "Выпуск",
        audioUrl = "https://cdn.example/episode.mp3",
        mimeType = "audio/mpeg",
        transcriptUrl = "https://cdn.example/episode.vtt",
        transcriptType = "text/vtt",
        artworkUrl = "https://cdn.example/cover.png",
        guid = "publisher-42",
        inlineChapters = listOf(PodcastChapter(0, "Вступление"))
    )
    private val bookmark = PodcastHistoryEntry(episode, "https://publisher.example/rss", "Подкаст")

    @Test fun reloadRetainsArtworkAndAudioButNotListeningState(): Unit = runBlocking {
        val favorites = PodcastFavorites(context, this)
        assertEquals(PodcastFavorites.Result.Added,
            favorites.toggle(bookmark.copy(positionMs = 3210, durationMs = 5432, completed = true)))
        assertEquals(bookmark, PodcastFavorites(context, this).entries.first { it.isNotEmpty() }.single())
    }

    @Test fun guidMatchesOnlyWithinFeedAndKeepsNewestFirst(): Unit = runBlocking {
        val favorites = PodcastFavorites(context, this)
        val other = bookmark.copy(feedUrl = "https://other.example/rss")
        assertEquals(PodcastFavorites.Result.Added, favorites.toggle(bookmark))
        assertEquals(PodcastFavorites.Result.Added, favorites.toggle(other))
        assertEquals(listOf(other, bookmark), favorites.entries.value)
        val refreshed = bookmark.copy(episode = episode.copy(audioUrl = "https://othercdn.example/episode.mp3"))
        assertEquals(PodcastFavorites.Result.Removed, favorites.toggle(refreshed))
        assertEquals(listOf(other), PodcastFavorites(context, this).entries.first { it.isNotEmpty() })
    }

    @Test fun guidlessEpisodesUseCanonicalAudioFieldAndConcurrentTogglesDoNotLoseItems(): Unit = runBlocking {
        val favorites = PodcastFavorites(context, this)
        val first = bookmark.copy(episode = episode.copy(guid = null))
        val second = bookmark.copy(episode = episode.copy(guid = null, audioUrl = "https://cdn.example/second.mp3"))
        val a = async { favorites.toggle(first) }
        val b = async { favorites.toggle(second) }
        assertEquals(PodcastFavorites.Result.Added, a.await())
        assertEquals(PodcastFavorites.Result.Added, b.await())
        assertEquals(setOf(first, second), favorites.entries.value.toSet())
        assertEquals(PodcastFavorites.Result.Removed,
            favorites.toggle(first.copy(episode = first.episode.copy(title = "Changed"))))
        assertEquals(listOf(second), favorites.entries.value)
    }

    @Test fun stageWriteFailurePreservesDiskAndPublishedList(): Unit = runBlocking {
        val favorites = PodcastFavorites(context, this)
        assertEquals(PodcastFavorites.Result.Added, favorites.toggle(bookmark))
        val workingCopy = File(folder.root, file.name + ".pending")
        assertTrue(workingCopy.mkdir())
        assertEquals(PodcastFavorites.Result.StorageError, favorites.toggle(bookmark))
        assertEquals(listOf(bookmark), favorites.entries.value)
        assertEquals(listOf(bookmark), Json.decodeFromString<List<PodcastHistoryEntry>>(file.readText()))
    }

    @Test fun unreadableStoreIsNeverOverwrittenByEmptyList(): Unit = runBlocking {
        val broken = "{"
        file.writeText(broken)
        val favorites = PodcastFavorites(context, this)
        assertEquals(PodcastFavorites.Result.StorageError, favorites.toggle(bookmark))
        assertEquals(broken, file.readText())
    }

    @Test fun capDoesNotEvictAndStillAllowsRemoval(): Unit = runBlocking {
        val existing = List(200) { n -> bookmark.copy(episode = episode.copy(guid = "e-$n")) }
        file.writeText(Json.encodeToString(existing))
        val favorites = PodcastFavorites(context, this)
        assertEquals(PodcastFavorites.Result.Limit, favorites.toggle(bookmark))
        assertEquals(existing, favorites.entries.value)
        assertEquals(PodcastFavorites.Result.Removed, favorites.toggle(existing.first()))
        assertEquals(PodcastFavorites.Result.Added, favorites.toggle(bookmark))
        assertEquals(bookmark, favorites.entries.value.first())
    }
}
