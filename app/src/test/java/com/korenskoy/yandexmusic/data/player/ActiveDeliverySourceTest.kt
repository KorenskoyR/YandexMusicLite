package com.korenskoy.yandexmusic.data.player

import androidx.media3.common.MediaItem
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ActiveDeliverySourceTest {
    private val track = TrackDetailsDto(id = JsonPrimitive("42"))
    private val reserve = File("/cache/road_reserve")

    private fun item(url: String, id: String = "42") = MediaItem.Builder().setMediaId(id).setUri(url).build()

    @Test fun anOpenFlacRemainsADownloadUntilThePlayerActuallyChangesSource() {
        val flac = item("file:///files/tracks/42.flac")
        // A different URL may be ready for the next start without replacing the open file.
        val next = item("https://example.invalid/42.mp3")
        assertEquals(DeliverySource.DOWNLOAD, track.activeDeliverySource(flac, reserve))
        assertEquals(DeliverySource.STREAM, track.activeDeliverySource(next, reserve))
    }

    @Test fun filesOnDifferentVolumesAreNotConfusedWithTheReserve() {
        assertEquals(DeliverySource.CACHE, track.activeDeliverySource(item("file:///cache/road_reserve/42.5.audio"), reserve))
        assertEquals(DeliverySource.DOWNLOAD, track.activeDeliverySource(item("file:///cache/road_reserve2/42.mp3"), reserve))
        val usb = item("content://documents/42")
        assertEquals(DeliverySource.DOWNLOAD, track.activeDeliverySource(usb, reserve))
        assertEquals(DeliverySource.LOCAL, track.copy(localUri = "content://documents/42").activeDeliverySource(usb, reserve))
        assertEquals(DeliverySource.RADIO, track.copy(isRadio = true).activeDeliverySource(item("https://example.invalid"), reserve))
    }

    @Test fun restoredQueueAndOutgoingSongCannotMasqueradeAsTheActiveItem() {
        assertEquals(DeliverySource.UNKNOWN, track.activeDeliverySource(null, reserve))
        assertEquals(DeliverySource.UNKNOWN, track.activeDeliverySource(item("file:///files/41.flac", "41"), reserve))
        assertEquals(DeliverySource.UNKNOWN, track.activeDeliverySource(MediaItem.Builder().setMediaId("42").build(), reserve))
    }
}
