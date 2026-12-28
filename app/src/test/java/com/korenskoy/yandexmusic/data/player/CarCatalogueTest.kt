package com.korenskoy.yandexmusic.data.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarCatalogueTest {
    @Test
    fun rootLimitBelongsToEachBrowserAndCannotBeSpoofedByATrackId() {
        val ids = (1..4).map(CarCatalogue::root)
        assertEquals(4, ids.distinct().size)
        for ((i, root) in ids.withIndex()) assertEquals(i + 1, CarCatalogue.limit(root))
        assertEquals(ids.first(), CarCatalogue.root(0))
        assertEquals(ids.last(), CarCatalogue.root(Int.MAX_VALUE))
        listOf("root", "car/root/-1", "car/root/04", "car/root/5", "car/root/4/liked", "car/root/").forEach {
            assertNull(CarCatalogue.limit(it))
        }
    }

    @Test
    fun expiredProfilesOnlyGetDeviceAndRadioSources() {
        for (limit in 1..4) {
            val tabs = CarCatalogue.tabs(limit, catalogue = true)
            assertEquals(limit, tabs.distinct().size)
            assertEquals(limit, tabs.size)
            val restricted = CarCatalogue.tabs(limit, catalogue = false)
            assertTrue(restricted.size in 1..limit)
            assertEquals(
                if (limit == 1) listOf(CarCatalogue.ALL) else listOf(CarCatalogue.OFFLINE, CarCatalogue.RADIO),
                restricted
            )
        }
    }

    @Test
    fun pageBoundariesAndOversizedArgumentsNeverOverflowOrSkipTheTail() {
        val pages = (0..5).flatMap { CarCatalogue.page(801, it, 200, 200) }
        assertEquals((0..800).toList(), pages)
        assertEquals(0..199, CarCatalogue.page(500, 0, Int.MAX_VALUE, 200))
        assertTrue(CarCatalogue.page(0, -1, 0, 200).isEmpty())
        assertTrue(CarCatalogue.page(1, Int.MAX_VALUE, Int.MAX_VALUE, 200).isEmpty())
        assertEquals(5..9, CarCatalogue.page(10, 1, 5, 200))
    }

    @Test
    fun queueRowsAreStableWithinTheSamePlaybackAndExpireOnAChange() {
        val original = CarCatalogue.queueId(5L, "track-7")
        assertEquals(original, CarCatalogue.queueId(5L, "track-7"))
        assertTrue(original != CarCatalogue.queueId(6L, "track-7"))
        assertTrue(original != CarCatalogue.queueId(5L, "track-8"))
        assertTrue(original.startsWith(CarCatalogue.QUEUE_TRACK))
        assertTrue(original != CarCatalogue.QUEUE)
    }

    @Test
    fun malformedContinuationLinksAreNotFollowed() {
        assertEquals(0, CarCatalogue.offset("liked"))
        assertEquals(199, CarCatalogue.offset(CarCatalogue.more("playlist/s:34:2", 199)))
        listOf("more/-1/liked", "more/2/", "more/1/more/1/liked", "more/01/liked", "more/0/root", "more/222222222222/a").forEach {
            assertNull(CarCatalogue.offset(it))
        }
    }

    @Test
    fun artworkRecognizesOnlyPublicCatalogueCoversAtTheExpectedSize() {
        val original = "https://avatars.yandex.net/get-music-content/123/abc.456/400x400"
        assertTrue(CarArtworkRule.publicCover(original))
        listOf(
            "file:///data/example.jpg", "content://localart/a", "https://avatars.yandex.net.evil.example/get-music-content/1/x/400x400",
            original.replace("get-music-content", "get-music-user-playlist"),
            original.replace("abc.456", ".."), "$original?token=redacted", "$original#x", original.replace("https", "http")
        ).forEach { org.junit.Assert.assertFalse(CarArtworkRule.publicCover(it)) }
    }
}
