package com.korenskoy.yandexmusic.presentation.podcast

import com.korenskoy.yandexmusic.data.podcast.PodcastDownload
import com.korenskoy.yandexmusic.data.podcast.PodcastEpisode
import com.korenskoy.yandexmusic.data.podcast.PodcastHistoryEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PodcastDownloadCaptionTest {
    private val mb = 1024L * 1024
    private val sample = PodcastHistoryEntry(
        PodcastEpisode("Выпуск", "https://publisher.example/episode.mp3", "audio/mpeg"),
        "https://publisher.example/feed.xml", "Передача"
    )

    @Test fun onlyPositiveEstimatesAppearBeforeTransfer() {
        assertNull(downloadCaption(null))
        assertNull(downloadCaption(null, 0L))
        assertEquals("Размер · ≈1,5 МБ", downloadCaption(null, mb + mb / 2))
    }

    @Test fun progressUsesObservedBytesAndTotalNotEnclosureEstimate() {
        val partial = PodcastDownload(sample, 3 * mb, 12 * mb)
        assertEquals("Загружается · 3 МБ / 12 МБ · 25%", downloadCaption(partial, 27 * mb))
        assertEquals("Загружается · 3 МБ / ?", downloadCaption(partial.copy(total = null), 27 * mb))
        assertEquals("Загружается · 3 МБ / ?", downloadCaption(partial.copy(total = mb)))
    }

    @Test fun completedCaptionShowsActualSavedSize() {
        val saved = PodcastDownload(sample, 29 * mb, ready = true)
        assertEquals("Офлайн · 29 МБ", downloadCaption(saved, 30 * mb))
        assertEquals("Офлайн", downloadCaption(saved.copy(bytes = 0L)))
    }
}
