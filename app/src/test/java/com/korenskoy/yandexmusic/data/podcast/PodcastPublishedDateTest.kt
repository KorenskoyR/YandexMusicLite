package com.korenskoy.yandexmusic.data.podcast

import org.junit.Assert.*
import org.junit.Test

class PodcastPublishedDateTest {
    @Test fun usesPublisherCalendarDateAcrossJsonAndRss() {
        assertEquals("2026-12-12", PodcastPublishedDate.iso("2026-12-12T23:59:59-11:00"))
        assertEquals("2026-12-12", PodcastPublishedDate.rss("Sat, 12 Dec 2026 23:59:59 -1100"))
        assertEquals("12.12.2026", PodcastPublishedDate.label("2026-12-12"))
        assertNull(PodcastPublishedDate.iso("2026-02-29"))
        assertEquals("2028-02-29", PodcastPublishedDate.rss("29 Feb 2028 01:15:00 GMT"))
        assertNull(PodcastPublishedDate.rss("today"))
    }
}
