package com.korenskoy.yandexmusic.data.podcast

import org.junit.Assert.*
import org.junit.Test

class PodcastPersonalRankingTest {
    private val now = 1_798_000_000_000L
    private val first = PodcastPersonalShow("Science", "https://science.example/rss")
    private val second = PodcastPersonalShow("Culture", "https://culture.example/rss", "https://culture.example/cover.jpg")

    @Test fun noGlobalColdStartAndBootstrapDoesNotFabricateFrequency() {
        assertNull(choosePodcastPersonalShow(emptyList(), emptyList(), now))
        val invalid = first.copy(feedUrl = "https://127.0.0.1/feed")
        assertEquals(second, choosePodcastPersonalShow(emptyList(), listOf(invalid, second.copy(frequent = true), first), now))
    }

    @Test fun choicesStayWithinIndependentProfilesAndSearchCarryMoreWeight() {
        val left = recordPodcastVisit(emptyList(), first, fromSearch = false, now = now)
        val right = recordPodcastVisit(emptyList(), second, fromSearch = false, now = now)
        assertEquals(first, choosePodcastPersonalShow(left, emptyList(), now))
        assertEquals(second, choosePodcastPersonalShow(right, emptyList(), now))
        val leftAfterSearch = recordPodcastVisit(left, second, fromSearch = true, now = now)
        assertEquals(second, choosePodcastPersonalShow(leftAfterSearch, emptyList(), now))
        assertEquals(1, left.single().openings)
    }

    @Test fun oldSignalsFadeWithoutChangingTheStoredHistory() {
        val old = recordPodcastVisit(emptyList(), first, fromSearch = true, now = now)
        val later = now + 42L * 24 * 60 * 60 * 1000
        val stats = recordPodcastVisit(old, second, fromSearch = false, now = later)
        assertEquals(second, choosePodcastPersonalShow(stats, emptyList(), later))
        assertEquals(3.0, old.single().score, 1e-8)
    }

    @Test fun onlyExactAliasesDeduplicateAndUseKnownLocalMetadata() {
        val alias = PodcastPersonalShow("Радио-Т", "https://feeds.feedburner.com/Radio-t")
        val canonical = alias.copy(feedUrl = RadioTOfficial.RSS, artworkUrl = RadioTOfficial.SERIES_ART)
        val initial = recordPodcastVisit(emptyList(), alias, fromSearch = false, now = now)
        val same = recordPodcastVisit(initial, canonical, fromSearch = false, now = now + 8_000L)
        assertEquals(1, same.single().openings)
        assertEquals(alias.feedUrl, same.single().feedUrl)
        assertEquals(alias.copy(artworkUrl = canonical.artworkUrl), choosePodcastPersonalShow(same, listOf(alias), now))
        val two = recordPodcastVisit(same, canonical, fromSearch = false, now = now + 30_000L)
        assertTrue(checkNotNull(choosePodcastPersonalShow(two, listOf(canonical), now + 30_000L)).frequent)
        assertNotEquals(podcastIdentity(alias.feedUrl), podcastIdentity(alias.feedUrl + "?mirror=1"))
        assertNotEquals(podcastIdentity(first.feedUrl), podcastIdentity(first.feedUrl + "?different=1"))
    }

    @Test fun legacyDuplicateAliasesDoNotManufactureASecondVisit() {
        val canonical = PodcastVisit("Радио-Т", RadioTOfficial.RSS, score = 1.0, openings = 1, lastOpenedMs = now)
        val alias = canonical.copy(feedUrl = "https://feeds.feedburner.com/Radio-t", artworkUrl = RadioTOfficial.SERIES_ART)
        val candidate = choosePodcastPersonalShow(listOf(canonical, alias), emptyList(), now)
        assertEquals(RadioTOfficial.SERIES_ART, candidate?.artworkUrl)
        assertFalse(checkNotNull(candidate).frequent)
    }

    @Test fun rejectsLocalAndOversizedWeightsAndBoundsLegitimateAggregates() {
        val invalid = PodcastVisit("Invalid", "https://127.0.0.1/feed", score = 9.0, openings = 3, lastOpenedMs = now)
        val nonFinite = invalid.copy(feedUrl = first.feedUrl, score = Double.NaN)
        var stats = listOf(invalid, nonFinite)
        repeat(75) { n ->
            stats = recordPodcastVisit(stats, first.copy(feedUrl = "https://show$n.example/rss"), false, now + n * 1000L)
        }
        assertEquals(64, stats.size)
        assertEquals("https://show74.example/rss", stats.first().feedUrl)
        assertTrue(stats.none { it.title == "Invalid" })
        val extreme = stats.first().copy(score = 9999.0, openings = Int.MAX_VALUE)
        val adjusted = recordPodcastVisit(listOf(extreme), first.copy(feedUrl = extreme.feedUrl), true, now + 100_000L).single()
        assertTrue(adjusted.score in 1.0..64.0)
        assertTrue(adjusted.openings in 2..4096)
    }
}
