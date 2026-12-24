package com.korenskoy.yandexmusic.data.download

import com.korenskoy.yandexmusic.data.dto.AlbumDto
import com.korenskoy.yandexmusic.data.dto.AlbumKind
import com.korenskoy.yandexmusic.data.dto.AlbumPositionDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.repository.withSpokenParent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpokenDownloadsTest {
    private val book = AlbumDto(JsonPrimitive(7), "Книга", trackCount = 8, type = "audiobook")
    private val show = AlbumDto(JsonPrimitive(8), "Шоу", type = "podcast")
    private val song = TrackDetailsDto(JsonPrimitive(1), "Музыка")
    private val one = TrackDetailsDto(JsonPrimitive(2), "Первая").withSpokenParent(book)
    private val two = TrackDetailsDto(JsonPrimitive(3), "Вторая").withSpokenParent(book)
    private val episode = TrackDetailsDto(JsonPrimitive(4), "Выпуск").withSpokenParent(show)
    private val album = OfflineCollection("album:7", "Книга", tracks = listOf(one, two))
    private val singles = OfflineCollection(OfflineCollection.SINGLES_KEY, "", tracks = listOf(two, episode, one))
    private val mixed = OfflineCollection("playlist:1:10", "Разное", tracks = listOf(episode, song, one, song))
    private val stored = listOf(singles, mixed, album)
    private val ready = setOf("1", "2", "3", "4")

    @Test
    fun musicQueueExcludesDownloadedChaptersAndEpisodesEverywhere() {
        assertEquals(listOf(song), OfflineRules.downloadedTracks(listOf(episode, song), stored, ready))
    }

    @Test
    fun duplicateMetadataAndMixedPlaylistsCannotLeakSpeechIntoMusicCards() {
        val oldEntry = TrackDetailsDto(one.id, "Старая запись")
        val music = OfflineRules.downloadedTracks(listOf(oldEntry, song), stored, ready)
        assertEquals(listOf(song), music)
        val cards = OfflineRules.musicCards(stored, music.map { it.idString }.toSet())
        assertEquals(listOf(mixed.copy(tracks = listOf(song))), cards)
        assertTrue(OfflineRules.musicCards(stored, emptySet()).isEmpty())
    }

    @Test
    fun onePerParentAfterRestartAndLastRemovalDropsOnlyThatParent() {
        val offline = Json.decodeFromString<List<OfflineCollection>>(Json.encodeToString(stored))
        val groups = OfflineRules.spokenDownloads(emptyList(), offline, ready)
        assertEquals(2, groups.size)
        val savedBook = groups.single { it.kind == AlbumKind.BOOK }
        assertEquals(listOf(one, two), savedBook.tracks)
        assertEquals(8, savedBook.total)
        assertEquals(listOf(episode), groups.single { it.kind == AlbumKind.PODCAST }.tracks)
        val remaining = OfflineRules.spokenDownloads(emptyList(), offline, setOf("3", "4"))
        assertEquals(listOf(two), remaining.single { it.kind == AlbumKind.BOOK }.tracks)
        assertEquals(AlbumKind.PODCAST, OfflineRules.spokenDownloads(emptyList(), offline, setOf("4")).single().kind)
        assertTrue(OfflineRules.spokenDownloads(emptyList(), offline, emptySet()).isEmpty())
        assertTrue(OfflineRules.spokenDownloads(emptyList(), emptyList(), ready).isEmpty())
    }

    @Test
    fun singlesFollowChapterPositionsAcrossVolumesEvenWhenDownloadedOutOfOrder() {
        val first = one.withSpokenParent(book, AlbumPositionDto(1, 5))
        val later = two.withSpokenParent(book, AlbumPositionDto(2, 1))
        val chosen = singles.copy(tracks = listOf(first, later))
        val saved = OfflineRules.spokenDownloads(emptyList(), listOf(chosen), ready).single()
        assertEquals(listOf(first, later), saved.tracks)
        assertEquals(8, saved.total)
        assertTrue(OfflineRules.spokenDownloads(emptyList(), listOf(chosen), setOf("1")).isEmpty())
    }
}
