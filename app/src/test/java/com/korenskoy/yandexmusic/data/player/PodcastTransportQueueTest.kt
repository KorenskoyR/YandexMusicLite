package com.korenskoy.yandexmusic.data.player

import com.korenskoy.yandexmusic.data.podcast.PodcastEpisode
import com.korenskoy.yandexmusic.data.podcast.PodcastHistoryEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PodcastTransportQueueTest {
    private fun ep(id: String, path: String = id) = PodcastEpisode(id, "https://example.com/$path.mp3", "audio/mpeg", guid = id)
    private fun item(e: PodcastEpisode, feed: String = "show-a") = PodcastHistoryEntry(e, feed, feed)
    private val first = ep("newest")
    private val middle = ep("middle")
    private val last = ep("oldest")
    private val queue = PodcastTransportQueue()

    @Test fun neighborsFollowVisibleOrderAndDoNotWrap() {
        queue.select(item(first), listOf(first, middle, middle, last))
        assertEquals(PodcastTransportQueue.Neighbors(false, true), queue.neighbors())
        queue.select(queue.neighbor(1)!!, null)
        assertEquals(first, queue.neighbor(-1)!!.episode)
        assertEquals(last, queue.neighbor(1)!!.episode)
        queue.select(queue.neighbor(1)!!, null)
        assertEquals(PodcastTransportQueue.Neighbors(true, false), queue.neighbors())
        assertNull(queue.neighbor(2))
    }

    @Test fun newShowOrUnknownEntryCannotInheritPreviousNeighbors() {
        queue.select(item(first), listOf(first, middle))
        queue.select(item(first, "show-b"), null)
        assertEquals(PodcastTransportQueue.Neighbors(), queue.neighbors())
        queue.select(item(last), listOf(first, middle))
        assertEquals(PodcastTransportQueue.Neighbors(), queue.neighbors())
    }

    @Test fun selectingAnUpdatedEnclosureKeepsThePublishedOrderByGuid() {
        queue.select(item(ep("middle", "new-cdn-url")), listOf(first, middle, last))
        assertEquals(PodcastTransportQueue.Neighbors(true, true), queue.neighbors())
        assertEquals(first, queue.neighbor(-1)!!.episode)
        assertEquals(last, queue.neighbor(1)!!.episode)
    }
}
