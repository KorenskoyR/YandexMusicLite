package com.korenskoy.yandexmusic

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.podcast.PodcastArtwork
import com.korenskoy.yandexmusic.data.podcast.RadioTOfficial
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PodcastRadioTArtworkDeviceTest {
    @Test fun bundledPublisherArtLoadsAsThreeDifferentImages(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val names = context.assets.list("radio-t").orEmpty().toSet()
        assertTrue(names.containsAll(listOf("cover.png", "rt1041.jpg", "rt1042.jpg")))
        val urls = listOf(RadioTOfficial.SERIES_ART,
            "https://radio-t.com/images/radio-t/rt1041.jpg","https://radio-t.com/images/radio-t/rt1042.jpg")
        val images = urls.map { url ->
            val image = checkNotNull(PodcastArtwork.load(context, url, 512))
            assertTrue(image.width in 64..512 && image.height in 64..512)
            image
        }
        assertFalse(images[0].sameAs(images[1]))
        assertFalse(images[0].sameAs(images[2]))
        assertFalse(images[1].sameAs(images[2]))
    }
}
