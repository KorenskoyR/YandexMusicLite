package com.korenskoy.yandexmusic.data.repository

import com.korenskoy.yandexmusic.data.dto.AlbumDto
import com.korenskoy.yandexmusic.data.dto.AlbumKind
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.PlaybackQueue
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.data.player.heartKeys
import com.korenskoy.yandexmusic.presentation.main.SearchFilter
import com.korenskoy.yandexmusic.presentation.main.availableFilters
import com.korenskoy.yandexmusic.presentation.main.libraryShelves
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpokenAudioTest {
    private val book = Json.decodeFromString<AlbumDto>(
        """{"id":12,"title":"Book","metaType":"podcast","type":"audiobook","coverUri":"cover/%%"}"""
    )
    private val podcast = Json.decodeFromString<AlbumDto>(
        """{"id":"13","title":"Show","metaType":"podcast","type":"podcast"}"""
    )
    private val music = Json.decodeFromString<AlbumDto>("""{"id":14,"title":"Music"}""")
    private val song = Json.decodeFromString<TrackDetailsDto>("""{"id":"12","albums":[{"id":14}]}""")

    @Test
    fun allResultsAreFilteredBySpecificTypeEvenWhenBooksUsePodcastMetaType() {
        assertEquals(AlbumKind.BOOK, book.kind)
        assertEquals(AlbumKind.PODCAST, podcast.kind)
        assertEquals(AlbumKind.MUSIC, music.kind)
        assertEquals(
            listOf(SearchFilter.ALL, SearchFilter.TRACKS, SearchFilter.ALBUMS, SearchFilter.PODCASTS, SearchFilter.BOOKS),
            availableFilters(listOf(song), emptyList(), listOf(book, podcast, music))
        )
        assertEquals(
            listOf(SearchFilter.ALL, SearchFilter.BOOKS),
            availableFilters(emptyList(), emptyList(), listOf(book))
        )
    }

    @Test
    fun chaptersHaveIndependentHeartsAcrossQueueSerializationAndMusicIdsCannotCollide() {
        val first = TrackDetailsDto(JsonPrimitive(7)).withSpokenParent(book)
        val second = Json.decodeFromString<TrackDetailsDto>(Json.encodeToString(first.copy(id = JsonPrimitive("8"))))
        assertEquals(book, second.spokenAlbum())
        assertEquals(book.coverUri, first.coverUri)
        val liked = heartKeys(emptySet(), listOf(book, music))
        assertEquals(setOf("album:12"), liked)
        assertFalse(first.likeKey in liked)
        assertFalse(second.likeKey in liked)
        val chapterHearts = heartKeys(emptySet(), emptyList(), listOf(first))
        assertTrue(first.likeKey in chapterHearts)
        assertEquals(book.likeKey, first.albumKey)
        assertFalse(second.likeKey in chapterHearts)
        assertFalse(book.likeKey in chapterHearts)
        assertFalse(first.idString in chapterHearts)
        assertFalse(first.withSpokenParent(book.copy(id = JsonPrimitive(15))).likeKey in chapterHearts)
        assertFalse(song.likeKey in liked)
        assertFalse(second.likeKey in heartKeys(setOf(song.idString), emptyList()))
        assertNull(song.spokenAlbum())
    }

    @Test
    fun parentAppearsOnceUntilLastFavoriteGoesAndNeverPretendsToBeLiked() {
        val first = TrackDetailsDto(JsonPrimitive(7)).withSpokenParent(book)
        val second = TrackDetailsDto(JsonPrimitive(8)).withSpokenParent(book)
        val episode = TrackDetailsDto(JsonPrimitive(9)).withSpokenParent(podcast)
        val parts = listOf(first, second, episode)
        val shelves = libraryShelves(listOf(music, podcast), parts)
        assertEquals(listOf(book), shelves[AlbumKind.BOOK])
        assertEquals(listOf(podcast), shelves[AlbumKind.PODCAST])
        assertEquals(listOf(music), shelves[AlbumKind.MUSIC])
        val hearts = heartKeys(emptySet(), listOf(podcast), parts)
        assertTrue(podcast.likeKey in hearts)
        assertFalse(book.likeKey in hearts)
        assertEquals(listOf(book), libraryShelves(emptyList(), listOf(second))[AlbumKind.BOOK])
        assertNull(libraryShelves(emptyList(), listOf(episode))[AlbumKind.BOOK])
        assertEquals(listOf(book), libraryShelves(listOf(book), emptyList())[AlbumKind.BOOK])
    }

    @Test
    fun episodeOutsideAlbumPageHasIndependentHeart() {
        val episode = Json.decodeFromString<TrackDetailsDto>(
            """{"id":"42","title":"Episode","type":"podcast-episode","albums":[{"id":"13","title":"Show"}]}"""
        )
        assertEquals(podcast, episode.spokenAlbum())
        assertFalse(episode.likeKey in heartKeys(emptySet(), listOf(podcast)))
    }

    @Test
    fun spokenPlaybackKeepsOrderAndFullEndingWithoutChangingMusicPreferences() {
        val chapter = TrackDetailsDto(JsonPrimitive(7))
        for (album in listOf(book, podcast)) {
            val spoken = chapter.withSpokenParent(album)
            assertEquals(0L, PlaybackQueue.crossfadeMs(12, spoken))
            assertFalse(PlaybackQueue.applyPinnedShuffle(PlaylistSource.SEARCH, spoken, pinned = true))
        }
        assertEquals(12000L, PlaybackQueue.crossfadeMs(12, song))
        assertTrue(PlaybackQueue.applyPinnedShuffle(PlaylistSource.SEARCH, song, pinned = true))
        assertFalse(PlaybackQueue.applyPinnedShuffle(PlaylistSource.SEARCH, song, pinned = false))
        assertFalse(PlaybackQueue.applyPinnedShuffle(PlaylistSource.VIBE, song, pinned = true))
    }
}
