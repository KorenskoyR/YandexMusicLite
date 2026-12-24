package com.korenskoy.yandexmusic.presentation

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.runtime.mutableStateOf
import com.korenskoy.yandexmusic.data.download.OfflineCollection
import com.korenskoy.yandexmusic.data.dto.AlbumDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.repository.withSpokenParent
import com.korenskoy.yandexmusic.data.player.heartKeys
import com.korenskoy.yandexmusic.presentation.catalog.CatalogActions
import com.korenskoy.yandexmusic.presentation.catalog.CatalogPage
import com.korenskoy.yandexmusic.presentation.catalog.CatalogPageScreen
import com.korenskoy.yandexmusic.presentation.catalog.CatalogPageState
import com.korenskoy.yandexmusic.presentation.main.LibraryScreen
import com.korenskoy.yandexmusic.presentation.main.SearchScreen
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SpokenScreensTest {
    @get:Rule val compose = createComposeRule()

    private val book = AlbumDto(id = JsonPrimitive(1), title = "Том первый", type = "audiobook", metaType = "podcast")
    private val podcast = AlbumDto(id = JsonPrimitive(2), title = "Истории", type = "podcast")
    private val music = AlbumDto(id = JsonPrimitive(3), title = "Концерт")
    private val collection = listOf(music, book, podcast)
    private var opened: AlbumDto? = null

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-xhdpi")
    fun tabletSearchFiltersAndOpensSpokenResultsIndependently() {
        var liked: AlbumDto? = null
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                SearchScreen(
                    query = "Тест", onQueryChange = {}, results = emptyList(),
                    weeklyHits = emptyList(), trendTracks = emptyList(), isSearching = false,
                    currentTrackId = null, isPlaying = false, likedTrackIds = emptySet(),
                    onTrackClick = { _, _ -> }, onToggleLike = {}, albums = collection,
                    onAlbumClick = { opened = it }, onToggleAlbumLike = { liked = it }
                )
            }
        }
        compose.onNode(hasText("Книги") and hasClickAction()).performClick()
        compose.onNodeWithContentDescription("Сохранить в «Моей музыке»").performClick()
        assertEquals(book, liked)
        assertNull(opened)
        openOnly(book)
        compose.onNode(hasText("Подкасты") and hasClickAction()).performClick()
        openOnly(podcast)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-xhdpi")
    fun wholeBookAndIndividualChapterHeartsRemainIndependentOnTablet() {
        val chapters = (1..3).map { TrackDetailsDto(JsonPrimitive(it), "Глава $it").withSpokenParent(book) }
        val album = book.copy(volumes = listOf(chapters))
        val wholeLiked = mutableStateOf(false)
        val favorites = mutableStateOf(emptyList<TrackDetailsDto>())
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                CatalogPageScreen(
                    state = CatalogPageState(CatalogPage.Album("1", "Том первый"), album = album, isLoading = false),
                    currentTrackId = null, isPlaying = false, contentBottom = 0.dp, albumLiked = wholeLiked.value,
                    likedTrackIds = heartKeys(emptySet(), if (wholeLiked.value) listOf(album) else emptyList(), favorites.value),
                    actions = CatalogActions(
                        onBack = {}, onRetry = {}, onOpenArtist = { _, _ -> }, onOpenAlbum = { _, _ -> },
                        onPlay = { _, _, _ -> }, onToggleAlbumLike = { wholeLiked.value = !wholeLiked.value },
                        onToggleLike = { favorites.value = if (it in favorites.value) favorites.value - it else favorites.value + it }
                    )
                )
            }
        }
        compose.onNodeWithContentDescription("Добавить всю книгу в любимые").performClick()
        compose.onAllNodesWithContentDescription("Добавить главу в любимые").assertCountEquals(3)[1].performClick()
        assertEquals(listOf(chapters[1]), favorites.value)
        compose.onAllNodesWithContentDescription("Добавить главу в любимые").assertCountEquals(2)
        compose.onNodeWithContentDescription("Убрать всю книгу из любимых").performClick()
        compose.onNodeWithContentDescription("Убрать главу из любимых").assertIsDisplayed().performClick()
        compose.onAllNodesWithContentDescription("Добавить главу в любимые").assertCountEquals(3)
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-port-xxhdpi")
    fun downloadedBookNeedsNoHeartAndQueuesOnlyFinishedChapters() {
        val whole = book.copy(trackCount = 8)
        val parts = (1..8).map { TrackDetailsDto(JsonPrimitive(it), "Глава $it").withSpokenParent(whole) }
        val stored = OfflineCollection("album:1", "Том первый", tracks = parts)
        var selected: Pair<String, List<TrackDetailsDto>>? = null
        compose.setContent {
            YandexMusicTheme(darkTheme = true) {
                LibraryScreen(
                    tracks = emptyList(), isLoading = false, currentTrackId = null, isPlaying = false,
                    likedTrackIds = emptySet(), downloadedTrackIds = setOf("1", "3"), downloadProgress = null,
                    onTrackClick = {}, onPlayAllClick = {}, onShuffleClick = {}, onDownloadAllClick = {},
                    onCancelDownload = {}, onToggleLike = {}, offlineCollections = listOf(stored),
                    onPlayDownloadedGroup = { id, tracks -> selected = id to tracks }
                )
            }
        }
        compose.onNode(hasText("Скачанные") and hasText("0")).assertIsDisplayed()
        compose.onNodeWithText("Книги").performClick()
        compose.onNodeWithText("Пока нет избранных книг").assertIsDisplayed()
        compose.onNode(hasText("Скачанные книги") and hasText("1")).performClick()
        compose.onNodeWithText("Скачано глав · 2 из 8").assertIsDisplayed()
        compose.onNodeWithText("Глава 2").assertDoesNotExist()
        compose.onNodeWithText("Глава 3").performClick()
        assertEquals("3" to listOf(parts[0], parts[2]), selected)
        compose.onNodeWithContentDescription("Назад").performClick()
        compose.onNodeWithText("Мои книги").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w1024dp-h720dp-land-mdpi")
    fun favoritePartsShowParentsWithoutAlbumHeartsAndPlayOnlyTheirOwnCategory() {
        val chapter = TrackDetailsDto(JsonPrimitive(101), "Отдельная глава").withSpokenParent(book)
        val episode = TrackDetailsDto(JsonPrimitive(102), "Отдельный выпуск").withSpokenParent(podcast)
        val favorites = mutableStateOf(listOf(episode, chapter))
        var selected: Pair<String, List<TrackDetailsDto>>? = null
        compose.setContent {
            YandexMusicTheme(darkTheme = false) {
                LibraryScreen(
                    tracks = emptyList(), isLoading = false, currentTrackId = null, isPlaying = false,
                    likedTrackIds = favorites.value.map { it.likeKey }.toSet(), likedParts = favorites.value,
                    downloadedTrackIds = emptySet(), downloadProgress = null,
                    onTrackClick = {}, onPlayAllClick = {}, onShuffleClick = {}, onDownloadAllClick = {},
                    onCancelDownload = {}, onToggleLike = { favorites.value -= it },
                    onPlayDownloadedGroup = { id, tracks -> selected = id to tracks }
                )
            }
        }
        compose.onNode(hasText("Книги") and hasText("1")).performClick()
        compose.onNodeWithText("Том первый").assertIsDisplayed()
        compose.onNode(hasText("Скачанные книги") and hasText("0")).assertIsDisplayed()
        compose.onNode(hasText("Любимые главы") and hasText("1")).performClick()
        compose.onNodeWithText("Отдельный выпуск").assertDoesNotExist()
        compose.onNodeWithText("Отдельная глава").performClick()
        assertEquals("101" to listOf(chapter), selected)
        compose.onNodeWithContentDescription("Убрать главу из любимых").performClick()
        compose.onNodeWithText("Пока нет любимых глав").assertIsDisplayed()
        compose.onNodeWithContentDescription("Назад").performClick()
        compose.onNodeWithText("Том первый").assertDoesNotExist()
        compose.onNode(hasText("Любимые главы") and hasText("0")).assertIsDisplayed()
        compose.onNodeWithContentDescription("Назад").performClick()
        compose.onNode(hasText("Подкасты") and hasText("1")).performClick()
        compose.onNode(hasText("Любимые выпуски") and hasText("1")).performClick()
        compose.onNodeWithText("Отдельный выпуск").performClick()
        assertEquals("102" to listOf(episode), selected)
    }

    @Test
    @Config(qualifiers = "w1024dp-h520dp-land-mdpi")
    fun carLibraryCanOpenEmptyDownloadsAndReturnToPodcasts() {
        compose.setContent {
            YandexMusicTheme(darkTheme = false) {
                LibraryScreen(
                    tracks = emptyList(), isLoading = false, currentTrackId = null, isPlaying = false,
                    likedTrackIds = emptySet(), downloadedTrackIds = emptySet(), downloadProgress = null,
                    onTrackClick = {}, onPlayAllClick = {}, onShuffleClick = {}, onDownloadAllClick = {},
                    onCancelDownload = {}, onToggleLike = {}, carModalMode = true
                )
            }
        }
        compose.onNodeWithText("Подкасты").assertIsDisplayed().performClick()
        compose.onNode(hasText("Скачанные подкасты") and hasText("0")).assertIsDisplayed().performClick()
        compose.onNodeWithText("Скачанных подкастов пока нет").assertIsDisplayed()
        compose.onNodeWithContentDescription("Назад").performClick()
        compose.onNodeWithText("Мои подкасты").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-port-xxhdpi")
    fun librarySeparatesEachTypeAndReturnsToSameSections() {
        compose.setContent {
            YandexMusicTheme(darkTheme = false) {
                LibraryScreen(
                    tracks = emptyList(), isLoading = false, currentTrackId = null, isPlaying = false,
                    likedTrackIds = emptySet(), downloadedTrackIds = emptySet(), downloadProgress = null,
                    onTrackClick = {}, onPlayAllClick = {}, onShuffleClick = {}, onDownloadAllClick = {},
                    onCancelDownload = {}, onToggleLike = {}, albums = collection, onOpenAlbum = { opened = it }
                )
            }
        }
        for ((section, item) in listOf("Альбомы" to music, "Подкасты" to podcast, "Книги" to book)) {
            compose.onNodeWithText(section).assertIsDisplayed().performClick()
            openOnly(item)
            compose.onNodeWithContentDescription("Назад").performClick()
        }
    }

    private fun openOnly(item: AlbumDto) {
        for (other in collection - item) compose.onNodeWithText(requireNotNull(other.title)).assertDoesNotExist()
        compose.onNodeWithText(requireNotNull(item.title)).assertIsDisplayed().performClick()
        assertEquals(item, opened)
    }
}
