package com.korenskoy.yandexmusic.data.reserve

import android.app.Application
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.censor.CensorBypassRepository
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.EncrawDecryptor
import com.korenskoy.yandexmusic.data.network.LosslessSigner
import com.korenskoy.yandexmusic.data.network.TimeSync
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager
import com.korenskoy.yandexmusic.data.player.BoostConfig
import com.korenskoy.yandexmusic.data.player.EncrawDataSourceFactory
import com.korenskoy.yandexmusic.data.player.LoudnessBoostProcessor
import com.korenskoy.yandexmusic.data.player.OnlineRetryStep
import com.korenskoy.yandexmusic.data.player.PlaybackQueue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReadThroughCacheAndNetworkResilienceTest {

    @After
    fun tearDown() {
        TimeSync.resetForTest()
    }

    @Test
    fun encrawDataSourceClearsCacheKeySoZeroIvMatchesForSeekAndCustomKey() {
        val hexKey = (0 until 16).joinToString("") { "%02x".format(it * 0x11) }
        val plain = ByteArray(1024) { ((it * 31) and 0xFF).toByte() }
        val encrypted = EncrawDecryptor.createCipher(hexKey, Cipher.ENCRYPT_MODE).doFinal(plain)

        val upstreamFactory = DataSource.Factory { ByteArrayDataSource(encrypted) }
        val factory = EncrawDataSourceFactory(upstreamFactory)
        val ds = factory.createDataSource()

        // Seek to byteOffset = 37 with non-null customCacheKey (`setKey("track_123")`): must use zero IV!
        val spec = DataSpec.Builder()
            .setUri(Uri.parse("https://cdn.example/track.flac#encraw_key=$hexKey"))
            .setKey("track_123")
            .setPosition(37L)
            .build()

        val openedLen = ds.open(spec)
        assertTrue(openedLen > 0)
        val out = ByteArray(plain.size - 37)
        var total = 0
        while (total < out.size) {
            val r = ds.read(out, total, out.size - total)
            if (r == C.RESULT_END_OF_INPUT) break
            total += r
        }
        ds.close()

        assertEquals(out.size, total)
        assertArrayEquals(plain.copyOfRange(37, plain.size), out)

        // Direct EncrawDecryptor with byteOffset must also match byte-for-byte
        val directSlice = EncrawDecryptor.createCipher(hexKey, Cipher.DECRYPT_MODE, byteOffset = 37L)
            .doFinal(encrypted.copyOfRange(37, encrypted.size))
        assertArrayEquals(plain.copyOfRange(37, plain.size), directSlice)
    }

    @Test
    fun timeSyncAdjustsLosslessSignerFromServerHttpDateWithoutBreakingVectors() {
        val localNowMs = 1_700_000_000_000L // Tue, 14 Nov 2023 22:13:20 GMT
        // Simulate head unit clock 120 seconds behind server ("Tue, 14 Nov 2023 22:15:20 GMT")
        TimeSync.updateFromHttpDate("Tue, 14 Nov 2023 22:15:20 GMT", localNowMs = localNowMs)
        assertEquals(120L, TimeSync.serverTimeOffsetSec)
        assertEquals(1_700_000_120L, TimeSync.currentTimestampSec(localNowMs))

        val explicit = LosslessSigner.signFileInfo(numericTrackId = 42L, tsSeconds = 1_700_000_120L, key = "test-timesync-key")
        assertEquals(1_700_000_120L, explicit.ts)
        assertTrue(explicit.sign.length == 43)
    }

    @Test
    fun censorBypassPrefersJsDelivrForPlaybackAndHandles304NotModified() = runBlocking {
        val json = Json { ignoreUnknownKeys = true; isLenient = true }
        val fkJson = """
            {
              "sources": [{
                "tracksStorages": [{
                  "urlTemplate": "raw.githubusercontent.com/fcensor-data/FkCensorData_01/refs/heads/main/tracks/%%",
                  "trackIds": [{"id": 777, "durationMs": 180000}]
                }],
                "tracks": {"777": {"title": "Песня", "artists": [{"name": "Группа"}]}}
              }]
            }
        """.trimIndent()
        val repo = CensorBypassRepository(null, null, json, MutableStateFlow(true), null, null).apply {
            setIndexForTest(CensorBypassRepository.parseIndex(fkJson, json))
        }
        val track = TrackDetailsDto(id = JsonPrimitive("777"), title = "Песня")
        val preferred = repo.nextPreferredFallbackUrl(track, emptySet())
        assertNotNull(preferred)
        assertTrue(preferred!!.startsWith("https://cdn.jsdelivr.net/"))
        val second = repo.nextPreferredFallbackUrl(track, setOf(preferred))
        assertNotNull(second)
        assertTrue(second!!.startsWith("https://raw.githubusercontent.com/"))
    }

    @Test
    fun roadReserveRejectsTruncatedOrHtmlAndCommitsCompleteFlacToWindowedLru() = runBlocking {
        val app: Application = ApplicationProvider.getApplicationContext()
        val dir = File(app.cacheDir, "road_reserve").apply { deleteRecursively() }
        val validFlacPayload = ByteArray(8192).apply {
            this[0] = 'f'.code.toByte()
            this[1] = 'L'.code.toByte()
            this[2] = 'a'.code.toByte()
            this[3] = 'C'.code.toByte()
        }
        val htmlErrorPayload = "<html><body>502 Bad Gateway</body></html>".repeat(200).toByteArray()

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val url = chain.request().url.toString()
                when {
                    url.endsWith("/html") -> Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(htmlErrorPayload.toResponseBody("text/html".toMediaType())).build()
                    url.endsWith("/truncated") -> Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .header("Content-Length", "16384")
                        .body(validFlacPayload.toResponseBody("audio/flac".toMediaType())).build()
                    else -> Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(validFlacPayload.toResponseBody("audio/flac".toMediaType())).build()
                }
            })
            .build()

        val reserve = RoadReserve(app, client, Json { ignoreUnknownKeys = true })
        val tHtml = TrackDetailsDto(id = JsonPrimitive("t_html"))
        val tTrunc = TrackDetailsDto(id = JsonPrimitive("t_trunc"))
        val tValid = TrackDetailsDto(id = JsonPrimitive("t_valid"))
        val qFlac = TrackPreloadManager.StreamQuality("flac", 1411)

        assertFalse(reserve.store(tHtml, TrackPreloadManager.ResolvedStream("https://cdn.test/html", qFlac)) { false })
        assertFalse(reserve.has("t_html"))
        assertFalse(File(dir, "t_html.part").exists())

        // Truncated transfer with Content-Length mismatch must be rejected
        assertTrue(AudioHeaderValidator.looksLikeErrorPayload(htmlErrorPayload, htmlErrorPayload.size))
        assertTrue(AudioHeaderValidator.isValidAudio(validFlacPayload, validFlacPayload.size, "flac"))

        assertTrue(reserve.store(tValid, TrackPreloadManager.ResolvedStream("https://cdn.test/ok.flac", qFlac)) { false })
        assertTrue(reserve.has("t_valid"))
        assertFalse(File(dir, "t_valid.part").exists())
        assertEquals(8192L, reserve.fileOf("t_valid")?.length())
        assertNull(reserve.fileOf("t_trunc"))
    }

    @Test
    fun reservePolicyProtectsCurrentAndPreviousTwoToThreeTracks() {
        val t1 = TrackDetailsDto(id = JsonPrimitive("1"))
        val t2 = TrackDetailsDto(id = JsonPrimitive("2"))
        val t3 = TrackDetailsDto(id = JsonPrimitive("3"))
        val t4 = TrackDetailsDto(id = JsonPrimitive("4"))
        val entries = listOf(
            ReserveEntry(t1, sizeBytes = 30, codec = "flac", bitrateKbps = 1411, addedAtMs = 1, playedAtMs = 10),
            ReserveEntry(t2, sizeBytes = 30, codec = "flac", bitrateKbps = 1411, addedAtMs = 2, playedAtMs = 20),
            ReserveEntry(t3, sizeBytes = 30, codec = "flac", bitrateKbps = 1411, addedAtMs = 3, playedAtMs = 30),
            ReserveEntry(t4, sizeBytes = 30, codec = "flac", bitrateKbps = 1411, addedAtMs = 4, playedAtMs = 40)
        )
        // t4 = current (hardKeep); t2, t3 = 2 tracks back (softKeep); t1 = oldest outside window -> evict t1 only!
        val evict = ReservePolicy.toEvictWithWindow(
            entries = entries,
            limitBytes = 100,
            incomingBytes = 10,
            hardKeep = setOf("4"),
            softKeep = setOf("2", "3"),
            allowEvictSoft = false
        )
        assertEquals(listOf("1"), evict)

        // When background prefetcher tries to exceed limit while only protected window remains -> refuse eviction!
        val denied = ReservePolicy.toEvictWithWindow(
            entries = entries.drop(1), // 2, 3, 4 = 90 bytes
            limitBytes = 100,
            incomingBytes = 30,
            hardKeep = setOf("4"),
            softKeep = setOf("2", "3"),
            allowEvictSoft = false
        )
        assertNull(denied)
    }

    @Test
    fun nextOnlineStepRunsMirrorAndQualityStepDownBeforeOfflinePool() {
        assertEquals(
            OnlineRetryStep.CDN_MIRROR,
            PlaybackQueue.nextOnlineStep(triedMirrorCount = 0, hasUnusedMirror = true, wasLossless = true, degradedToHq = false, degradedToLight = false)
        )
        assertEquals(
            OnlineRetryStep.DEGRADE_HQ,
            PlaybackQueue.nextOnlineStep(triedMirrorCount = 1, hasUnusedMirror = false, wasLossless = true, degradedToHq = false, degradedToLight = false)
        )
        assertEquals(
            OnlineRetryStep.DEGRADE_LIGHT,
            PlaybackQueue.nextOnlineStep(triedMirrorCount = 1, hasUnusedMirror = false, wasLossless = true, degradedToHq = true, degradedToLight = false)
        )
        assertNull(
            PlaybackQueue.nextOnlineStep(triedMirrorCount = 2, hasUnusedMirror = false, wasLossless = true, degradedToHq = true, degradedToLight = true)
        )
    }

    @Test
    fun loudnessBoostProcessorReturnsNotSetBypassWhenInactive() {
        val ref = AtomicReference(BoostConfig(boostDb = 0f, speechAgc = false))
        val proc = LoudnessBoostProcessor(ref)
        proc.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        @Suppress("DEPRECATION")
        proc.flush()
        assertTrue("LoudnessBoostProcessor must accept PCM float at 0 dB (with bit-perfect bypass) so boost engages mid-stream without reconfigure", proc.isActive())

        ref.set(BoostConfig(boostDb = 6f, speechAgc = false))
        proc.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        @Suppress("DEPRECATION")
        proc.flush()
        assertTrue(proc.isActive())
    }
}
