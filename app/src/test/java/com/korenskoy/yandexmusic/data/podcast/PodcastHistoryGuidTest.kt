package com.korenskoy.yandexmusic.data.podcast

import org.junit.Assert.*
import org.junit.Test

class PodcastHistoryGuidTest {
    @Test fun onlyDirectAuthorGuidIsIdentityAndOversizeIdsAreNotSilentlyTruncated() {
        val items = listOf(
            "<guid isPermaLink='false'>  opaque:id/1 </guid>" to "a",
            "<guid>opaque:id/1</guid>" to "a2",
            "<description><guid>not an id</guid></description><x:guid>wrong NS</x:guid>" to "b",
            "<guid>" + "z".repeat(2200) + "</guid>" to "c")
        val rss = "<rss xmlns:x='https://other.example'><channel>" + items.joinToString("") { (guid, name) ->
            "<item><title>$name</title>$guid<enclosure url='$name.mp3'/></item>"
        } + "</channel></rss>"
        val episodes = PodcastXml.parse(rss, "https://publisher.example/rss").episodes
        assertEquals(listOf("a","b","c"), episodes.map { it.title })
        assertEquals(listOf("opaque:id/1",null,null), episodes.map { it.guid })
    }
}
