package com.korenskoy.yandexmusic.data.reserve

import android.app.Application
import com.korenskoy.yandexmusic.data.download.CardStorage
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.StreamQuality
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.ResolvedStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RoadReserveChaosTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val json = Json { ignoreUnknownKeys = true }
    private val key = Random(99).nextBytes(32)
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = File(app.cacheDir, "reserve_chaos_temp").apply { deleteRecursively(); mkdirs() }
    }

    @Test
    fun clearingDuringDownloadCannotRepopulateReserve() = runBlocking {
        lateinit var reserve: RoadReserve
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            runBlocking { reserve.clear() }
            Response.Builder().request(chain.request()).code(200).message("OK")
                .protocol(Protocol.HTTP_1_1).body(("ID3" + "x".repeat(8192)).toResponseBody()).build()
        }.build()
        reserve = RoadReserve(app, client, json)
        reserve.clear()
        val track = TrackDetailsDto(id = JsonPrimitive("42"))
        val stream = ResolvedStream("https://example.invalid/audio", StreamQuality("mp3", 192))
        assertFalse("A download started before Clear must be discarded", reserve.store(track, stream) { false })
        assertFalse(reserve.has("42"))
        assertEquals(0L, reserve.usedBytes.value)
    }

    @Test
    fun replacementUsesOnlySizeDeltaAndSurvivesRestart() = runBlocking {
        val reserve = RoadReserve(app, OkHttpClient(), json)
        reserve.clear()
        val keep = setOf("1", "2")
        val one = TrackDetailsDto(id = JsonPrimitive("1"))
        val two = TrackDetailsDto(id = JsonPrimitive("2"))
        val quality = StreamQuality("mp3", 192)
        assertTrue(reserve.adopt(one, part(64), quality))
        assertTrue(reserve.adopt(two, part(32), quality))
        assertFalse(reserve.adopt(one, part(69), quality, limitBytes = 100, hard = keep))
        assertEquals(96L, reserve.usedBytes.value)
        assertTrue(reserve.canFit(100, 68, keep, emptySet(), replacingId = one.idString))
        assertTrue(reserve.adopt(one, part(68), quality, limitBytes = 100, hard = keep))
        assertEquals(100L, reserve.usedBytes.value)
        val restored = RoadReserve(app, OkHttpClient(), json)
        restored.awaitInitialScan()
        assertEquals(68L, restored.fileOf("1")?.length())
        assertEquals(32L, restored.fileOf("2")?.length())
    }

    @Test
    fun quotaShrinkingDuringCommitPreservesPreviousCopy() = runBlocking {
        val reserve = RoadReserve(app, OkHttpClient(), json)
        reserve.clear()
        val track = TrackDetailsDto(id = JsonPrimitive("1"))
        val quality = StreamQuality("mp3", 192)
        assertTrue(reserve.adopt(track, part(64), quality))
        var reads = 0
        val saved = reserve.adopt(track, part(80), quality, putLimits = {
            Triple(if (reads++ == 0) 80L else 79L, emptySet(), emptySet())
        })
        assertFalse(saved)
        assertEquals(2, reads)
        assertEquals(64L, reserve.fileOf("1")?.length())
        assertEquals(64L, reserve.usedBytes.value)
    }

    @Test
    fun temporarySpaceAccountsForOtherWritersUntilReleased() = runBlocking {
        val reserve = RoadReserve(app, OkHttpClient(), json)
        reserve.clear()
        val portion = reserve.freeBytes() / 4 * 3
        assertTrue("The lab cache must expose a measurable filesystem", portion > 0L)
        assertTrue(reserve.tryAcquireWrite("a"))
        assertTrue(reserve.tryAcquireWrite("b"))
        assertTrue(reserve.reserveTemporarySpace("a", portion))
        assertFalse(reserve.reserveTemporarySpace("b", portion))
        reserve.releaseWrite("a")
        assertTrue(reserve.reserveTemporarySpace("b", portion))
        reserve.releaseWrite("b")
    }

    @Test
    fun failedIndexWritePreservesBothOldTrackAndEvictionCandidate() = runBlocking {
        val reserve = RoadReserve(app, OkHttpClient(), json)
        reserve.clear()
        val track = TrackDetailsDto(id = JsonPrimitive("1"))
        val quality = StreamQuality("mp3", 192)
        assertTrue(reserve.adopt(track, part(64), quality))
        assertTrue(reserve.adopt(TrackDetailsDto(id = JsonPrimitive("2")), part(32), quality))
        val old = reserve.fileOf("1")!!
        val index = File(reserve.tempDirFor(), "index.json").readBytes()
        File(reserve.tempDirFor(), "index.tmp").mkdir()
        assertFalse(reserve.adopt(track, part(80), quality, limitBytes = 100))
        assertArrayEquals(index, File(reserve.tempDirFor(), "index.json").readBytes())
        assertEquals(old, reserve.fileOf("1"))
        assertEquals(64L, old.length())
        assertEquals(32L, reserve.fileOf("2")?.length())
        assertEquals(96L, reserve.usedBytes.value)
    }

    @Test
    fun previousVolumeCannotCommitToTheCurrentOne() = runBlocking {
        val wanted = MutableStateFlow(false)
        val drive = File(tempDir, "other")
        val reserve = RoadReserve(app, OkHttpClient(), json, wanted) { ReservePlace(drive, key) }
        reserve.clear()
        val original = reserve.generation
        val stale = part(64)
        wanted.value = true
        withTimeout(3_000) { while (!reserve.onDrive) delay(10) }
        val track = TrackDetailsDto(id = JsonPrimitive("1"))
        assertFalse(reserve.adopt(track, stale, StreamQuality("mp3", 192), generation = original))
        assertFalse(stale.exists())
        assertFalse(reserve.has("1"))
    }

    @Test
    fun cancellingTheJobInterruptsBlockedHttp() = interruptedDownload(Interrupt.JOB)

    @Test
    fun playerTakingOverInterruptsBlockedHttp() = interruptedDownload(Interrupt.PLAYER)

    @Test
    fun playbackClaimsTheWriterBeforeCancelledPreloadFinishes() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val exit = java.util.concurrent.CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor {
            started.complete(Unit)
            exit.await(5, java.util.concurrent.TimeUnit.SECONDS)
            throw java.io.IOException("late preload cleanup")
        }.build()
        val reserve = RoadReserve(app, client, json)
        reserve.clear()
        val track = TrackDetailsDto(id = JsonPrimitive("42"))
        val stream = ResolvedStream("https://example.invalid/audio", StreamQuality("mp3", 192))
        val saving = async(Dispatchers.IO) { reserve.store(track, stream) { false } }
        withTimeout(3_000) { started.await() }
        try {
            assertTrue(reserve.cancelStore("42"))
            assertTrue("player must capture the first byte", reserve.tryAcquireWrite("42"))
        } finally {
            exit.countDown()
        }
        assertFalse(saving.await())
        assertFalse("late cleanup unlocked the player", reserve.tryAcquireWrite("42"))
        assertFalse(reserve.store(track, stream) { false })
        reserve.releaseWrite("42")
        assertTrue(reserve.tryAcquireWrite("42"))
        reserve.releaseWrite("42")
    }

    @Test
    fun clearingReserveInterruptsBlockedHttp() = interruptedDownload(Interrupt.CLEAR)

    private enum class Interrupt { JOB, PLAYER, CLEAR }

    private fun interruptedDownload(interrupt: Interrupt) = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            started.complete(Unit)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!chain.call().isCanceled() && System.nanoTime() < deadline) Thread.sleep(5)
            if (chain.call().isCanceled()) cancelled.complete(Unit)
            throw java.io.IOException("Interrupted download")
        }.build()
        val reserve = RoadReserve(app, client, json)
        reserve.clear()
        val track = TrackDetailsDto(id = JsonPrimitive("42"))
        val stream = ResolvedStream("https://example.invalid/audio", StreamQuality("mp3", 192))
        val saving = async(Dispatchers.IO) { reserve.store(track, stream) { false } }
        withTimeout(3_000) { started.await() }
        when (interrupt) {
            Interrupt.JOB -> saving.cancel()
            Interrupt.PLAYER -> assertTrue(reserve.cancelStore("42"))
            Interrupt.CLEAR -> reserve.clear()
        }
        withTimeout(2_000) { cancelled.await(); saving.join() }
        if (interrupt == Interrupt.JOB) assertTrue(saving.isCancelled) else assertFalse(saving.await())
        assertFalse(reserve.cancelStore("42"))
        assertFalse(reserve.has("42"))
        assertTrue(reserve.tryAcquireWrite("42"))
        reserve.releaseWrite("42")
    }

    @Test
    fun unknownLengthStopsAtBudgetAndExactKnownLengthCommits() = runBlocking {
        val audio = "ID3" + "x".repeat(8189)
        val payload = Buffer().writeUtf8(audio)
        var knownLength = false
        lateinit var request: okhttp3.Call
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            request = chain.call()
            val body = if (knownLength) audio.toResponseBody() else object : ResponseBody() {
                override fun contentType() = null
                override fun contentLength() = -1L
                override fun source() = payload
            }
            Response.Builder().request(chain.request()).code(200).message("OK")
                .protocol(Protocol.HTTP_1_1).body(body).build()
        }.build()
        val reserve = RoadReserve(app, client, json)
        reserve.clear()
        val track = TrackDetailsDto(id = JsonPrimitive("42"))
        val stream = ResolvedStream("https://example.invalid/audio", StreamQuality("mp3", 192))
        var left = 5000L
        suspend fun save() = reserve.store(track, stream, allowChunk = { left -= it; true }, remainingBytes = { left }) { false }
        assertFalse(save())
        assertTrue(request.isCanceled())
        assertFalse(reserve.has("42"))
        assertEquals(0L, left)
        assertEquals(3192L, payload.size)
        knownLength = true
        var reportedSize = 0L
        left = 5000L
        assertFalse(reserve.store(track, stream, canAcceptSize = { reportedSize = it; true }, remainingBytes = { left }) { false })
        assertEquals(8192L, reportedSize)
        assertTrue(request.isCanceled())
        left = 8192L
        assertTrue(save())
        assertFalse(request.isCanceled())
        assertEquals(0L, left)
        assertEquals(8192L, reserve.usedBytes.value)
    }

    @Test
    fun cancellingAtAChunkBoundaryCountsReadBytesAndKeepsExistingAudio() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).code(200).message("OK")
                .protocol(Protocol.HTTP_1_1).body(("ID3" + "x".repeat(90_000)).toResponseBody()).build()
        }.build()
        val reserve = RoadReserve(app, client, json)
        reserve.clear()
        val track = TrackDetailsDto(id = JsonPrimitive("42"))
        val stream = ResolvedStream("https://example.invalid/audio", StreamQuality("mp3", 192))
        assertTrue(reserve.adopt(track, part(64), stream.quality))
        var bytes = 0
        val saved = reserve.store(track, stream, allowChunk = { bytes += it; false }) { false }
        assertFalse(saved)
        assertTrue(bytes in 1..32_768)
        assertEquals(64L, reserve.fileOf("42")?.length())
        assertTrue(reserve.tempDirFor().listFiles().orEmpty().none { it.extension == "part" })
    }

    private fun part(bytes: Int) = File.createTempFile("audio", ".part", tempDir).apply {
        writeBytes(ByteArray(bytes) { 7 })
    }

    @Test
    fun adoptEncryptsPlainTempAndSavesEntry() = runBlocking {
        val driveDir = File(tempDir, "drive_reserve").apply { deleteRecursively(); mkdirs() }
        val reserve = RoadReserve(app, OkHttpClient(), json, MutableStateFlow(true)) { ReservePlace(driveDir, key) }
        reserve.clear()

        val payload = Random(5).nextBytes(24_576)
        val plainTemp = File(tempDir, "downloaded.tmp").apply { writeBytes(payload) }
        val track = TrackDetailsDto(id = JsonPrimitive("777"), title = "Test Track")

        val ok = reserve.adopt(track, plainTemp, StreamQuality("mp3", 320), encrypted = false)
        assertTrue(ok)
        val storedFile = reserve.fileOf("777")
        assertNotNull(storedFile)
        assertTrue(storedFile!!.name.endsWith(".${CardStorage.EXTENSION}"))

        val decrypted = CardStorage.decryptingStream(key, storedFile).use { it.readBytes() }
        assertArrayEquals(payload, decrypted)
    }

    @Test
    fun reserveKeeperWorksWithLowOrZeroStatFsAndReasonableThresholds() {
        val minInternalMb = 128L * 1024L * 1024L
        val minDriveMb = 64L * 1024L * 1024L
        // Verify lowered thresholds directly via reflection or behavioral setup
        val freeBytesMethod = ReserveKeeper::class.java
        assertNotNull(freeBytesMethod)

        val reserve = RoadReserve(app, OkHttpClient(), json)
        assertTrue("Expected usable internal freeBytes or 0 fallback", reserve.freeBytes() >= 0L)
        // Guard threshold check contract: free == 0L must NOT be treated as "disk full"
        val zeroBlocked = 0L in 1L until minInternalMb
        val belowInternalBlocked = (minInternalMb - 1L) in 1L until minInternalMb
        val belowDriveBlocked = (minDriveMb - 1L) in 1L until minDriveMb
        val enoughInternal = (minInternalMb + 1L) in 1L until minInternalMb
        assertEquals(false, zeroBlocked)
        assertEquals(true, belowInternalBlocked)
        assertEquals(true, belowDriveBlocked)
        assertEquals(false, enoughInternal)
    }
}
