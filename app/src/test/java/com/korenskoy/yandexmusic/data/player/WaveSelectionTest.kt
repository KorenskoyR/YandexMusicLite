package com.korenskoy.yandexmusic.data.player

import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class WaveSelectionTest {
    private fun song(id: String, vararg artists: String) = TrackDetailsDto(
        id = JsonPrimitive(id),
        artists = artists.map { ArtistDto(id = JsonPrimitive(it), name = "Same name") }
    )

    @Test
    fun freshnessOutranksOriginWithoutImmediateRepeatsOrDuplicateReleases() {
        val reserved = listOf(song("old"), song("fresh"), song("copy").copy(realId = "current"))
        val downloads = listOf(song("older"), song("new"), song("fresh2").copy(realId = "fresh"))
        val ages = mapOf("old" to 3, "older" to 45)
        for (i in 0..15) {
            val mix = WaveSelection.offline(reserved, downloads, song("current"), Random(i)) { ages[it.idString] }
            assertEquals(listOf("fresh", "new", "older", "old"), mix.map { it.idString })
        }
    }

    @Test
    fun advanceAndManualInsertionDuringRefreshAreResolvedAgainstLiveQueue() {
        val songs = listOf("past", "current", "next", "other", "auto").map { song(it) }
        val retained = WaveSelection.retained(songs, 1, setOf("next", "other"))
        assertEquals(listOf("past", "current", "next", "other"), retained.map { it.idString })
        assertEquals(emptyList<TrackDetailsDto>(), WaveSelection.retained(songs, -1, emptySet()))
    }

    @Test
    fun duetAndDifferentReleasesAreUniqueAndUnrelatedCreditsAreNeverPlayed() {
        val duet = song("duet", "a", "b")
        val cards = mapOf(
            "a" to listOf(duet, song("wrong", "c"), song("blocked", "a").copy(available = false)),
            "b" to listOf(duet, song("copy", "b").copy(realId = "duet"), song("ignored", "b"))
        )
        for (i in 1..40) {
            val choices = ArtistRounds.choose(cards, setOf("ignored"), null, 20, Random(i)) { null }
            assertEquals(1, choices.size)
            assertTrue(choices.first().song.idString in setOf("duet", "copy"))
        }
    }

    @Test
    fun fairRoundsAcrossHundredArtistsAndUnevenCatalogs() {
        val cards = (1..110).associate { id ->
            "$id" to (1..(if (id == 1) 30 else 1)).map { song("$id-$it", "$id") }
        }
        val choices = ArtistRounds.choose(cards, emptySet(), "1", 150, Random(5)) { null }
        assertEquals(139, choices.size)
        assertEquals(110, choices.take(110).map { it.artistId }.toSet().size)
        assertTrue(choices.first().artistId != "1")
        assertEquals(1, choices.count { it.artistId == "2" })
    }

    @Test
    fun freshTracksPrecedeLeastRecentHeardSongs() {
        val cards = mapOf("a" to listOf(song("yesterday", "a"), song("today", "a"), song("new", "a")))
        val choices = ArtistRounds.choose(cards, emptySet(), null, 5, Random(42)) {
            mapOf("today" to 0, "yesterday" to 30)[it.idString]
        }
        assertEquals(listOf("new", "yesterday", "today"), choices.map { it.song.idString })
    }
}
