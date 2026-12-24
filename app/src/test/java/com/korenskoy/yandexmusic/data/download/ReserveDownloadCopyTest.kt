package com.korenskoy.yandexmusic.data.download

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.StreamQuality
import com.korenskoy.yandexmusic.data.reserve.RoadReserve
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReserveDownloadCopyTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val client = OkHttpClient.Builder().addInterceptor { error("Unexpected network request") }.build()
    private val downloads = TrackDownloadManager(context, client)
    private val reserve = RoadReserve(context, client, Json)
    private val quality = StreamQuality("mp3", 192)
    private val audio = "ID3".toByteArray() + ByteArray(16_384)

    private suspend fun store(id: String): TrackDetailsDto {
        val track = TrackDetailsDto(JsonPrimitive(id), durationMs = 700, realId = id)
        val temp = File.createTempFile("audio", ".part", context.cacheDir)
        temp.writeBytes(audio)
        assertTrue(reserve.adopt(track, temp, quality))
        return track
    }

    @Test
    fun duplicateRequestsUseOneValidatedLocalCopyAndLeaveActiveSourceIntact() = runBlocking {
        val track = store("701")
        val id = track.idString
        val outcomes = List(3) {
            async { downloads.copyFromReserve(track, quality, reserve) { downloads.isDownloading(id) } }
        }.awaitAll()
        assertTrue(outcomes.all { it })
        assertFalse(downloads.isDownloading(id))
        assertEquals(quality, downloads.downloadedQuality(id))
        assertArrayEquals(audio, downloads.getLocalTrackFile(id)?.readBytes())
        assertArrayEquals(audio, reserve.fileOf(id)?.readBytes())
        assertEquals(setOf(id), downloads.downloadedTrackIds.value)
    }

    @Test
    fun rejectsMismatchedVersionsBrokenFilesAndChangedAccountBeforeCommit() = runBlocking {
        val track = store("702")
        assertFalse(downloads.copyFromReserve(track.copy(realId = "other"), quality, reserve) { true })
        assertFalse(downloads.copyFromReserve(track.copy(durationMs = 300), quality, reserve) { true })
        assertFalse(downloads.copyFromReserve(track, StreamQuality("mp3", 128), reserve) { true })
        var checks = 0
        assertFalse(downloads.copyFromReserve(track, quality, reserve) { ++checks == 1 })
        assertEquals(2, checks)
        val file = requireNotNull(reserve.fileOf(track.idString))
        file.writeBytes(ByteArray(audio.size))
        assertFalse(downloads.copyFromReserve(track, quality, reserve) { true })
        file.writeBytes(audio.copyOf(audio.size - 1))
        assertFalse(downloads.copyFromReserve(track, quality, reserve) { true })
        assertNull(downloads.getLocalTrackFile(track.idString))
    }
}
