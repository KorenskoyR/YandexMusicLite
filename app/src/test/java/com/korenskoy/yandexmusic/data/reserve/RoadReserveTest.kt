package com.korenskoy.yandexmusic.data.reserve

import android.app.Application
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.ResolvedStream
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.StreamQuality
import com.korenskoy.yandexmusic.data.download.CardStorage
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The reserve on disk: what is saved plays, survives a restart, and a failed download leaves nothing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RoadReserveTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val json = Json { ignoreUnknownKeys = true }

    private val sampleAudio = "ID3" + "a".repeat(4093) // 4096 bytes valid MP3/ID3 fixture

    private fun client(code: Int = 200, body: String = sampleAudio) = OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("x")
                .body(body.toResponseBody("audio/mpeg".toMediaType()))
                .build()
        })
        .build()

    private fun track(id: String) = TrackDetailsDto(id = JsonPrimitive(id), title = "Track $id")
    private val stream = ResolvedStream("https://example.invalid/a.mp3", StreamQuality("mp3", 192))

    @Test
    fun aSwitchHidesPreviousFilesBeforeAsyncClearAndRejectsLateWriters() = runBlocking {
        var account = "one"
        val reserve = RoadReserve(app, client(), json, accountId = { account })
        reserve.clear()
        assertTrue(reserve.store(track("1"), stream) { false })
        val before = reserve.ownerTag()
        account = "two"
        assertFalse(reserve.has("1"))
        assertNull(reserve.fileOf("1"))
        val tmp = File(reserve.tempDirFor(), "2.part").apply { writeText(sampleAudio) }
        assertFalse(reserve.adopt(track("2"), tmp, stream.quality, owner = before))
        assertFalse(tmp.exists())
    }

    @Test
    fun clearDefersOnlyOpenAudioAndCannotRemoveANewerCopyOfThatId() = runBlocking {
        val reserve = RoadReserve(app, client(), json)
        reserve.clear()
        assertTrue(reserve.store(track("1"), stream) { false })
        assertTrue(reserve.store(track("2"), stream) { false })
        val playing = requireNotNull(reserve.fileOf("1"))
        val upcoming = requireNotNull(reserve.fileOf("2"))
        val generation = reserve.generation

        assertTrue(reserve.clearForPlayback("1"))
        assertTrue(reserve.clearForPlayback("1"))
        assertTrue(playing.exists())
        assertFalse(upcoming.exists())
        assertFalse(reserve.has("1"))
        assertEquals(0L, reserve.usedBytes.value)
        val late = File(reserve.tempDirFor(), "3.part").apply { writeText(sampleAudio) }
        assertFalse(reserve.adopt(track("3"), late, stream.quality, generation = generation))

        assertTrue(reserve.store(track("1"), stream) { false })
        val fresh = requireNotNull(reserve.fileOf("1"))
        assertFalse(playing == fresh)
        assertTrue(reserve.releaseRetired("1"))
        assertTrue(playing.exists())
        assertTrue(reserve.releaseRetired("2"))
        assertFalse(playing.exists())
        assertTrue(fresh.exists())
        assertTrue(reserve.has("1"))
    }

    @Test
    fun aSavedTrackIsThereWithItsQuality() = runBlocking {
        val reserve = RoadReserve(app, client(), json)
        reserve.clear()

        assertTrue(reserve.store(track("1"), stream) { false })

        assertTrue(reserve.has("1"))
        assertEquals(sampleAudio, reserve.fileOf("1")?.readText())
        assertEquals(StreamQuality("mp3", 192), reserve.qualityOf("1"))
        assertEquals(sampleAudio.length.toLong(), reserve.usedBytes.value)
    }

    @Test
    fun aRefusedDownloadLeavesNothing() = runBlocking {
        val reserve = RoadReserve(app, client(code = 403), json)
        reserve.clear()

        assertFalse(reserve.store(track("1"), stream) { false })

        assertFalse(reserve.has("1"))
        assertNull(reserve.fileOf("1"))
        assertEquals(0L, reserve.usedBytes.value)
    }

    @Test
    fun theReserveSurvivesARestart() = runBlocking {
        val first = RoadReserve(app, client(), json)
        first.clear()
        first.store(track("1"), stream) { false }

        val second = RoadReserve(app, client(), json)
        withTimeout(5_000) { while (!second.has("1")) delay(10) }

        assertNotNull(second.fileOf("1"))
        assertEquals("Track 1", second.entries.value["1"]?.track?.title)
    }

    @Test
    fun makingRoomRemovesTheFile() = runBlocking {
        val reserve = RoadReserve(app, client(), json)
        reserve.clear()
        reserve.store(track("1"), stream) { false }
        val file = reserve.fileOf("1")!!

        assertTrue(reserve.makeRoom(limitBytes = 4096, incomingBytes = 4096, keep = emptySet()))

        assertFalse(file.exists())
        assertFalse(reserve.has("1"))
    }

    @Test
    fun whatIsAboutToPlayIsNotRemovedForTheNext() = runBlocking {
        val reserve = RoadReserve(app, client(), json)
        reserve.clear()
        reserve.store(track("1"), stream) { false }

        assertFalse(reserve.makeRoom(limitBytes = 4096, incomingBytes = 4096, keep = setOf("1")))
        assertTrue(reserve.has("1"))
    }

    @Test
    fun clearingEmptiesIt() = runBlocking {
        val reserve = RoadReserve(app, client(), json)
        reserve.store(track("1"), stream) { false }

        reserve.clear()

        assertFalse(reserve.has("1"))
        assertEquals(0L, reserve.usedBytes.value)
    }

    private val key = ByteArray(32) { it.toByte() }

    @Test
    fun onTheDriveTheTrackLiesEncryptedAndReadsBack() = runBlocking {
        val driveDir = File(app.filesDir, "drive_reserve").apply { deleteRecursively() }
        val cardAudio = "ID3-audio-on-the-card-" + "x".repeat(4096)
        val reserve = RoadReserve(app, client(body = cardAudio), json, MutableStateFlow(true)) { ReservePlace(driveDir, key) }
        reserve.clear()

        assertTrue(reserve.store(track("1"), stream) { false })

        val file = reserve.fileOf("1")!!
        assertEquals(driveDir, file.parentFile)
        // "<id>.enc": the player reads it through the downloads' decryption
        assertEquals(CardStorage.EXTENSION, file.extension)
        assertFalse(file.readBytes().decodeToString().contains("audio-on-the-card"))
        assertEquals(cardAudio, CardStorage.decryptingStream(key, file).use { it.readBytes().decodeToString() })
        assertTrue(reserve.onDrive)
    }

    @Test
    fun movingToTheDriveStartsAfreshAndLeavesNothingBehind() = runBlocking {
        val driveDir = File(app.filesDir, "drive_reserve2").apply { deleteRecursively() }
        val wanted = MutableStateFlow(false)
        val reserve = RoadReserve(app, client(), json, wanted) { ReservePlace(driveDir, key) }
        reserve.clear()
        reserve.store(track("1"), stream) { false }
        val inMemory = reserve.fileOf("1")!!

        wanted.value = true
        withTimeout(5_000) { while (!reserve.onDrive) delay(10) }

        assertFalse(inMemory.exists())
        assertFalse(reserve.has("1"))
        assertEquals(0L, reserve.usedBytes.value)
    }

    @Test
    fun noDriveThereKeepsItInMemory() = runBlocking {
        val reserve = RoadReserve(app, client(), json, MutableStateFlow(true)) { null }
        reserve.clear()

        assertTrue(reserve.store(track("1"), stream) { false })

        assertFalse(reserve.onDrive)
        assertEquals(sampleAudio, reserve.fileOf("1")?.readText())
    }
}
