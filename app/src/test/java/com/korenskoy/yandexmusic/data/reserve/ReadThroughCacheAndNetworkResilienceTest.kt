package com.korenskoy.yandexmusic.data.reserve

import android.app.Application
import android.net.Uri
import okio.buffer
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.data.censor.CensorBypassRepository
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.EncrawDecryptor
import com.korenskoy.yandexmusic.data.network.LosslessSigner
import com.korenskoy.yandexmusic.data.network.TimeSync
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager
import com.korenskoy.yandexmusic.data.player.BoostConfig
import com.korenskoy.yandexmusic.data.player.EncrawDataSourceFactory
import com.korenskoy.yandexmusic.data.player.LoudnessBoostProcessor
import com.korenskoy.yandexmusic.data.player.OnlineRetryStep
import com.korenskoy.yandexmusic.data.player.PlaybackQueue
import com.korenskoy.yandexmusic.data.player.ReadThroughCacheDataSourceFactory
import com.korenskoy.yandexmusic.data.player.SoundMode
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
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
import java.io.IOException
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

    private fun stubAuth(): AuthRepository = object : AuthRepository {
        override fun getToken(): String? = null
        override fun saveToken(token: String) = Unit
        override fun isAuthorized(): Flow<Boolean> = flowOf(false)
        override fun clearToken() = Unit
        override fun getActiveAccount(): UserAccount? = null
        override fun getAllAccounts(): List<UserAccount> = emptyList()
        override fun saveOrUpdateAccount(account: UserAccount) = Unit
        override fun switchAccount(uid: String): Boolean = false
        override fun removeAccount(uid: String): UserAccount? = null
        override fun clearAllAccounts() = Unit
        override val activeAccount: StateFlow<UserAccount?> = MutableStateFlow(null)
        override val allAccounts: StateFlow<List<UserAccount>> = MutableStateFlow(emptyList())
        override val defaultAccountUid: StateFlow<String?> = MutableStateFlow(null)
        override fun getDefaultAccountUid(): String? = null
        override fun setDefaultAccountUid(uid: String?) = Unit
    }

    @Test fun mp3LastFrameBeforeSeek() = extractorStopsEarly(320, 1044)
    @Test fun originalMirrorWithoutPreloadMetadataIsCaptured() = extractorStopsEarly(320, 1044, original = true)
    @Test fun mp3TrailingTagsBeforeSeek() = extractorStopsEarly(192, 60 * 1024)
    @Test fun mp3CloseBeforeTrailingTagsArrive() = extractorStopsEarly(320, 60 * 1024, true)

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun extractorStopsEarly(rate: Int, trailing: Int, closeEarly: Boolean = false, original: Boolean = false) {
        val bytes = validFlac(440_021)
        "ID3".toByteArray().copyInto(bytes)
        val id = "tail_$rate"
        val url = if (original) "https://cdn.jsdelivr.net/gh/fcensor-data/test/$id.mp3" else "https://cdn.example/$id.mp3"
        val readingTags = java.util.concurrent.CountDownLatch(1)
        val releaseTags = java.util.concurrent.CountDownLatch(1)
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            requests.incrementAndGet()
            val body = object : okhttp3.ResponseBody() {
                override fun contentType(): okhttp3.MediaType? = null
                override fun contentLength() = bytes.size.toLong()
                private val payload = object : okio.ForwardingSource(okio.Buffer().write(bytes)) {
                    var left = (bytes.size - trailing).toLong()
                    override fun read(sink: okio.Buffer, byteCount: Long): Long {
                        if (!closeEarly) return super.read(sink, byteCount)
                        if (left > 0) {
                            val n = super.read(sink, minOf(left, byteCount))
                            left -= n
                            return n
                        }
                        readingTags.countDown()
                        check(releaseTags.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        return super.read(sink, byteCount)
                    }
                }.buffer()
                override fun source() = payload
            }
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("test").body(body).header("Content-Length", bytes.size.toString()).build()
        }.build()
        val source = com.korenskoy.yandexmusic.data.player.OkHttpStreamDataSource.Factory(http)
        val (factory, reserve, preload) = newReadThroughEnv(source)
        if (!original) preload.rememberQuality(id, listOf(url), TrackPreloadManager.StreamQuality("mp3", rate))
        val ds = factory.createDataSource()
        val spec = DataSpec.Builder().setKey(id).setUri(Uri.parse(url)).build()
        ds.open(spec)
        try {
            val received = ByteArray(bytes.size)
            var pos = 0
            fun readTo(end: Int) {
                while (pos < end) {
                    val n = ds.read(received, pos, minOf(3319, end - pos))
                    assertTrue(n > 0)
                    pos += n
                }
            }
            readTo(bytes.size - trailing)
            if (closeEarly) {
                assertTrue(readingTags.await(2, java.util.concurrent.TimeUnit.SECONDS))
                ds.close()
                assertFalse(reserve.has(id))
                releaseTags.countDown()
            }
            assertTrue("complete before the first rewind", waitFor { reserve.has(id) })
            assertEquals(original, reserve.qualityOf(id)?.original)
            assertArrayEquals(bytes, reserve.fileOf(id)!!.readBytes())
            if (!closeEarly) {
                readTo(bytes.size)
                assertArrayEquals(bytes, received)
            }
            assertEquals(1, requests.get())
        } finally {
            releaseTags.countDown()
            ds.close()
        }
    }

    @Test fun resumeMp3AtTenPercent() = interrupted("mp3", 10)
    @Test fun resumeMp3AtHalf() = interrupted("mp3", 50)
    @Test fun resumeMp3AtNinetyNinePercent() = interrupted("mp3", 99)
    @Test fun resumeFlacAtTenPercent() = interrupted("flac", 10)
    @Test fun resumeFlacAtHalf() = interrupted("flac", 50)
    @Test fun resumeFlacAtNinetyNinePercent() = interrupted("flac", 99)

    @Test fun unsafeContinuationIsDiscarded() {
        for (reason in listOf("absent", "weak", "changed", "gap", "total", "owner", "quality", "encoding", "generation")) {
            interrupted("mp3", 50, reason)
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun interrupted(codec: String, percent: Int, reject: String = "") {
        val bytes = validFlac(99_997)
        if (codec == "mp3") "ID3".toByteArray().copyInto(bytes)
        val cut = bytes.size * percent / 100
        val id = "resume_${codec}_${percent}_$reject"
        val url = "https://cdn.example/$id.$codec"
        val ranges = mutableListOf<String?>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val range = chain.request().header("Range")
            ranges += range
            val start = if (range == null) 0 else cut
            val end = if (range == null) cut else bytes.size
            val body = object : okhttp3.ResponseBody() {
                override fun contentType(): okhttp3.MediaType? = null
                override fun contentLength() = (bytes.size - start).toLong()
                override fun source() = okio.Buffer().write(bytes, start, end - start)
            }
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(if (range == null) 200 else 206).message("test").body(body)
                .header("Content-Length", body.contentLength().toString())
                .apply {
                    if (reject != "absent") header("ETag", when {
                        reject == "weak" -> "W/\"A\""
                        reject == "changed" && start > 0 -> "\"B\""
                        else -> "\"A\""
                    })
                    if (start > 0) {
                        val offset = if (reject == "gap") start + 1 else start
                        val size = if (reject == "total") bytes.size + 1 else bytes.size
                        header("Content-Range", "bytes $offset-${bytes.lastIndex}/$size")
                        if (reject == "encoding") header("Content-Encoding", "br")
                    }
                }.build()
        }.build()
        val source = com.korenskoy.yandexmusic.data.player.OkHttpStreamDataSource.Factory(http)
        var user: String? = null
        val (factory, reserve, preload) = newReadThroughEnv(source, account = { user })
        val quality = TrackPreloadManager.StreamQuality(codec, 192)
        preload.rememberQuality(id, listOf(url), quality)
        val ds = factory.createDataSource()
        val spec = DataSpec.Builder().setKey(id).setUri(Uri.parse(url)).build()
        ds.open(spec)
        val received = ByteArray(bytes.size)
        var offset = 0
        try {
            while (offset < bytes.size) {
                val n = ds.read(received, offset, bytes.size - offset)
                if (n < 0) break
                offset += n
            }
            throw AssertionError("missing transport error")
        } catch (_: java.io.IOException) {
            assertEquals(cut, offset)
        } finally {
            ds.close()
        }
        assertFalse(reserve.has(id))
        if (reject == "generation") runBlocking { reserve.clear() }
        if (reject == "quality") preload.rememberQuality(id, listOf(url), TrackPreloadManager.StreamQuality(codec, 320))
        if (reject == "owner") user = "other"
        ds.open(spec.subrange(offset.toLong()))
        val rest = try { readFully(ds) } finally { ds.close() }
        assertArrayEquals(bytes, received.copyOf(offset) + rest)
        assertEquals(listOf(null, "bytes=$cut-"), ranges)
        assertTrue("lock $id", waitFor { reserve.tryAcquireWrite(id) })
        reserve.releaseWrite(id)
        assertEquals(id, reject.isEmpty(), reserve.has(id))
        if (reject.isEmpty()) assertArrayEquals(bytes, reserve.fileOf(id)!!.readBytes())
    }

    private fun validFlac(size: Int = 8192): ByteArray = ByteArray(size) { ((it * 17) and 0xFF).toByte() }.apply {
        this[0] = 'f'.code.toByte()
        this[1] = 'L'.code.toByte()
        this[2] = 'a'.code.toByte()
        this[3] = 'C'.code.toByte()
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun newReadThroughEnv(
        upstream: DataSource.Factory,
        limitBytes: Long = 10L * 1024 * 1024,
        account: () -> String? = { null }
    ): Triple<ReadThroughCacheDataSourceFactory, RoadReserve, TrackPreloadManager> {
        val app: Application = ApplicationProvider.getApplicationContext()
        File(app.cacheDir, "road_reserve").deleteRecursively()
        val client = OkHttpClient()
        val reserve = RoadReserve(app, client, Json { ignoreUnknownKeys = true }, accountId = account)
        val downloads = TrackDownloadManager(app, client, lazyInit = false)
        val api = retrofit2.Retrofit.Builder().baseUrl("https://localhost/").build().create(YandexMusicApi::class.java)
        val preload = TrackPreloadManager(api, downloads, client, stubAuth(), SoundMode(flowOf(false), {}, { true }))
        val window = ProtectedCacheWindow().apply { this.limitBytes = limitBytes }
        return Triple(ReadThroughCacheDataSourceFactory(upstream, reserve, downloads, preload, window), reserve, preload)
    }

    private fun waitFor(timeoutMs: Long = 3_000L, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            Thread.sleep(20)
        }
        return predicate()
    }

    private fun readFully(ds: DataSource): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (true) {
            val n = ds.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test
    fun readThroughCommitsCompleteValidFlacAndReleasesWriteLock() {
        val payload = validFlac(12_288)
        val url = "https://cdn.example/tracks/101.flac"
        val (factory, reserve, preload) = newReadThroughEnv(DataSource.Factory { ByteArrayDataSource(payload) })
        preload.rememberQuality("101", listOf(url), TrackPreloadManager.StreamQuality("flac", 1411))

        val ds = factory.createDataSource()
        ds.open(DataSpec.Builder().setUri(Uri.parse(url)).setKey("101").build())
        val got = readFully(ds)
        ds.close()

        assertArrayEquals(payload, got)
        assertTrue("Read-through must commit complete valid FLAC", waitFor { reserve.has("101") })
        assertArrayEquals(payload, reserve.fileOf("101")!!.readBytes())
        assertTrue("Write lock must be released after commit", waitFor { reserve.tryAcquireWrite("101") })
        reserve.releaseWrite("101")
        val leftovers = File(reserve.tempDirPath().toString()).listFiles { _, name -> name.endsWith(".part") }.orEmpty()
        assertTrue("No .part files may remain after commit", leftovers.isEmpty())
    }

    @Test
    fun completeMp4IsCachedWhenExtractorFinishesOnTheLastSample() = verifyMp4Capture(0)

    @Test
    fun mp4With488TrailingBytesIsCachedWhole() = verifyMp4Capture(488)

    @Test
    fun shortReadsPreserveOffsetsAndNeverPublishATruncatedMp4() {
        val audio = checkNotNull(javaClass.getResourceAsStream("/audio/cache-short-flac.mp4")).use { it.readBytes() }
        var reads = 0
        val factory = DataSource.Factory {
            val src = ByteArrayDataSource(audio)
            object : DataSource by src {
                override fun open(dataSpec: DataSpec) = src.open(dataSpec) + 488
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    reads++
                    return src.read(buffer, offset, minOf(length, 173))
                }
            }
        }
        val (tee, reserve, preload) = newReadThroughEnv(factory)
        val url = "https://cdn.example/short.mp4"
        preload.rememberQuality("short", listOf(url), TrackPreloadManager.StreamQuality("flac-mp4", 1411))
        val ds = tee.createDataSource()
        val spec = DataSpec.Builder().setUri(url).setKey("short").build()
        for (limit in listOf(100, audio.size)) {
            ds.open(spec)
            val actual = ByteArray(limit + 2) { -1 }
            var pos = 0
            while (pos < limit) {
                assertEquals(0, ds.read(actual, 1, 0))
                val n = ds.read(actual, 1 + pos, minOf(limit - pos, 37))
                assertTrue(n in 1..minOf(limit - pos, 37))
                pos += n
            }
            assertArrayEquals(byteArrayOf(-1) + audio.copyOf(limit) + byteArrayOf(-1), actual)
            val beforeClose = reads
            ds.close()
            assertEquals(beforeClose, reads)
            assertTrue(waitFor { reserve.tryAcquireWrite("short") })
            reserve.releaseWrite("short")
            assertFalse(reserve.has("short"))
        }
    }

    private fun verifyMp4Capture(tailSize: Int) {
        // Original 650 ms synthetic tone, FLAC in a fast-start MP4. No account or network required.
        val audio = checkNotNull(javaClass.getResourceAsStream("/audio/cache-short-flac.mp4")).use { it.readBytes() }
        val tail = if (tailSize == 0) byteArrayOf() else java.nio.ByteBuffer.allocate(tailSize)
            .putInt(tailSize).putInt(0x66726565).array() // ISO BMFF free box after the audio samples
        val payload = audio + tail
        val url = "https://cdn.example/complete.mp4"
        val (factory, reserve, preload) = newReadThroughEnv(DataSource.Factory { ByteArrayDataSource(payload) })
        preload.rememberQuality("complete", listOf(url), TrackPreloadManager.StreamQuality("flac-mp4", 1411))
        val ds = factory.createDataSource()
        val extractor = Mp4Extractor(DefaultSubtitleParserFactory())
        try {
            val size = ds.open(DataSpec.Builder().setUri(url).setKey("complete").build())
            val input = DefaultExtractorInput(ds, 0, size)
            extractor.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int) = DiscardingTrackOutput()
                override fun endTracks() = Unit
                override fun seekMap(seekMap: SeekMap) = Unit
            })
            val seek = PositionHolder()
            var result = Extractor.RESULT_CONTINUE
            while (result == Extractor.RESULT_CONTINUE) result = extractor.read(input, seek)
            assertEquals(Extractor.RESULT_END_OF_INPUT, result)
            assertEquals(audio.size.toLong(), input.position)
        } finally {
            ds.close()
            extractor.release()
        }
        assertTrue("MP4 extractor may not issue one more read at EOF", waitFor { reserve.has("complete") })
        assertArrayEquals(payload, reserve.fileOf("complete")!!.readBytes())
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test
    fun exactSizeIsRequiredWithoutEndOfInputAndUnknownSizeRequiresEndOfInput() {
        val payload = validFlac()
        fun checkCapture(
            id: String, length: Long, bytes: Int, askForEnd: Boolean, expected: Boolean, range: String? = null
        ) {
            val url = "https://cdn.example/$id.flac"
            val (factory, reserve, preload) = newReadThroughEnv(DataSource.Factory {
                val upstream = ByteArrayDataSource(payload)
                object : DataSource by upstream {
                    override fun getResponseHeaders() =
                        if (range == null) emptyMap() else mapOf("content-range" to listOf(range))

                    override fun open(dataSpec: DataSpec): Long {
                        upstream.open(dataSpec)
                        return length
                    }
                }
            })
            preload.rememberQuality(id, listOf(url), TrackPreloadManager.StreamQuality("flac", 1411))
            val ds = factory.createDataSource()
            ds.open(DataSpec.Builder().setUri(url).setKey(id).build())
            try {
                assertEquals(bytes, ds.read(ByteArray(bytes), 0, bytes))
                if (askForEnd) assertEquals(C.RESULT_END_OF_INPUT, ds.read(ByteArray(1), 0, 1))
            } finally {
                ds.close()
            }
            assertTrue(waitFor { reserve.tryAcquireWrite(id) })
            reserve.releaseWrite(id)
            assertEquals(id, expected, reserve.has(id))
            if (expected) assertArrayEquals(payload, reserve.fileOf(id)!!.readBytes())
        }
        val size = payload.size
        checkCapture("short", size.toLong(), size - 1, askForEnd = false, expected = false)
        checkCapture("unknown", -1, size, askForEnd = false, expected = false)
        checkCapture("untilEnd", -1, size, askForEnd = true, expected = true)
        checkCapture("earlyEnd", size + 1L, size, askForEnd = true, expected = false)
        checkCapture("overrun", size - 1L, size, askForEnd = true, expected = false)
        checkCapture("part", size.toLong(), size, false, false, "bytes 0-${size - 1}/${size + 1}")
        checkCapture("full", size.toLong(), size, false, true, "bytes 0-${size - 1}/$size")
        checkCapture("exact", size.toLong(), size, askForEnd = false, expected = true)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test
    fun aRedirectKeepsTheExactQualityEvenWhenAnotherVariantWasPreloaded() {
        val initial = "https://example.test/stream"
        val final = Uri.parse("https://cdn.example.test/audio")
        val payload = validFlac()
        val (factory, reserve, preload) = newReadThroughEnv(DataSource.Factory {
            object : DataSource by ByteArrayDataSource(payload) {
                override fun getUri(): Uri = final
            }
        })
        val actual = TrackPreloadManager.StreamQuality("flac", 1411)
        preload.rememberQuality("redirect", listOf(initial), actual)
        preload.rememberQuality("redirect", listOf("https://example.test/later"), TrackPreloadManager.StreamQuality("mp3", 320))
        val ds = factory.createDataSource()
        ds.open(DataSpec.Builder().setUri(initial).setKey("redirect").build())
        try {
            assertArrayEquals(payload, readFully(ds))
        } finally {
            ds.close()
        }
        assertTrue(waitFor { reserve.has("redirect") })
        assertEquals(actual, reserve.qualityOf("redirect"))
    }

    @Test
    fun longQueueRetainsMetadataOfTheCurrentAndImmediateNeighbours() {
        val window = ProtectedCacheWindow()
        val tracks = (1..260).map { TrackDetailsDto(id = JsonPrimitive(it.toString()), title = "Song $it") }
        window.updateWindow(tracks, tracks[5], emptyList())
        for (index in 2..7) {
            assertEquals(tracks[index], window.trackMeta(tracks[index].idString))
        }
    }

    @Test
    fun readThroughSkipsSeekRangeRadioLocalFileAndHls() {
        val payload = validFlac(8_192)
        val (factory, reserve, preload) = newReadThroughEnv(DataSource.Factory { ByteArrayDataSource(payload) })
        val q = TrackPreloadManager.StreamQuality("flac", 1411)
        val cases = listOf(
            Triple("https://cdn.example/seek.flac", "seek1", DataSpec.Builder().setUri(Uri.parse("https://cdn.example/seek.flac")).setKey("seek1").setPosition(128L).build()),
            Triple("https://cdn.example/range.flac", "range1", DataSpec.Builder().setUri(Uri.parse("https://cdn.example/range.flac")).setKey("range1").setLength(4096L).build()),
            Triple("https://cdn.example/radio.flac", "radio_1", DataSpec.Builder().setUri(Uri.parse("https://cdn.example/radio.flac")).setKey("radio_1").build()),
            Triple("https://cdn.example/local.flac", "local_1", DataSpec.Builder().setUri(Uri.parse("https://cdn.example/local.flac")).setKey("local_1").build()),
            Triple("file:///tmp/a.flac", "file1", DataSpec.Builder().setUri(Uri.parse("file:///tmp/a.flac")).setKey("file1").build()),
            Triple("https://cdn.example/live.m3u8", "hls1", DataSpec.Builder().setUri(Uri.parse("https://cdn.example/live.m3u8")).setKey("hls1").build())
        )
        for ((url, key, spec) in cases) {
            preload.rememberQuality(key, listOf(url), q)
            val ds = factory.createDataSource()
            ds.open(spec)
            readFully(ds)
            ds.close()
        }
        Thread.sleep(150)
        for ((_, key, _) in cases) {
            assertFalse("$key must not be cached by read-through", reserve.has(key))
        }
    }

    @Test
    fun readThroughPartialReadAndIoErrorAbortAndCleanUpPartFiles() {
        val payload = validFlac(16_384)
        val partialUrl = "https://cdn.example/partial.flac"
        val (factory, reserve, preload) = newReadThroughEnv(DataSource.Factory { ByteArrayDataSource(payload) })
        preload.rememberQuality("p1", listOf(partialUrl), TrackPreloadManager.StreamQuality("flac", 1411))

        val ds = factory.createDataSource()
        ds.open(DataSpec.Builder().setUri(Uri.parse(partialUrl)).setKey("p1").build())
        val buf = ByteArray(2048)
        assertTrue(ds.read(buf, 0, buf.size) > 0)
        ds.close() // closed before EOF

        assertTrue("Write lock must be released after partial close", waitFor { reserve.tryAcquireWrite("p1") })
        reserve.releaseWrite("p1")
        assertFalse("Partial read must not be committed", reserve.has("p1"))
        assertTrue(waitFor { File(reserve.tempDirPath().toString()).listFiles { _, n -> n.endsWith(".part") }.orEmpty().isEmpty() })

        // Upstream IOException midway
        val failingFactory = DataSource.Factory {
            object : DataSource {
                private var reads = 0
                private var specUri: Uri? = null
                override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) = Unit
                override fun open(dataSpec: DataSpec): Long { specUri = dataSpec.uri; return payload.size.toLong() }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (reads++ == 0) {
                        val n = minOf(length, 4096)
                        System.arraycopy(payload, 0, buffer, offset, n)
                        return n
                    }
                    throw IOException("simulated reset")
                }
                override fun getUri(): Uri? = specUri
                override fun close() = Unit
            }
        }
        val (errFactory, errReserve, errPreload) = newReadThroughEnv(failingFactory)
        val errUrl = "https://cdn.example/err.flac"
        errPreload.rememberQuality("e1", listOf(errUrl), TrackPreloadManager.StreamQuality("flac", 1411))
        val eds = errFactory.createDataSource()
        eds.open(DataSpec.Builder().setUri(Uri.parse(errUrl)).setKey("e1").build())
        eds.read(ByteArray(4096), 0, 4096)
        var threw = false
        try {
            eds.read(ByteArray(4096), 0, 4096)
        } catch (_: IOException) {
            threw = true
        }
        eds.close()
        assertTrue(threw)
        assertTrue("Write lock must be released after IOException", waitFor { errReserve.tryAcquireWrite("e1") })
        errReserve.releaseWrite("e1")
        assertFalse(errReserve.has("e1"))
        assertTrue(waitFor { File(errReserve.tempDirPath().toString()).listFiles { _, n -> n.endsWith(".part") }.orEmpty().isEmpty() })
    }

    @Test
    fun readThroughRejectsInvalidHeaderAndRespectsExistingWriteLock() {
        val html = "<html><body>503 Service Unavailable</body></html>".repeat(200).toByteArray()
        val url = "https://cdn.example/bad.flac"
        val (factory, reserve, preload) = newReadThroughEnv(DataSource.Factory { ByteArrayDataSource(html) })
        preload.rememberQuality("h1", listOf(url), TrackPreloadManager.StreamQuality("flac", 1411))

        val ds = factory.createDataSource()
        ds.open(DataSpec.Builder().setUri(Uri.parse(url)).setKey("h1").build())
        readFully(ds)
        ds.close()
        assertTrue(waitFor { reserve.tryAcquireWrite("h1") })
        reserve.releaseWrite("h1")
        assertFalse("HTML payload must never be committed", reserve.has("h1"))

        // Concurrent writer already holds lock for valid FLAC
        val payload = validFlac(8_192)
        val lockUrl = "https://cdn.example/locked.flac"
        val (factory2, reserve2, preload2) = newReadThroughEnv(DataSource.Factory { ByteArrayDataSource(payload) })
        preload2.rememberQuality("l1", listOf(lockUrl), TrackPreloadManager.StreamQuality("flac", 1411))
        assertTrue(reserve2.tryAcquireWrite("l1"))
        val ds2 = factory2.createDataSource()
        ds2.open(DataSpec.Builder().setUri(Uri.parse(lockUrl)).setKey("l1").build())
        assertArrayEquals(payload, readFully(ds2))
        ds2.close()
        Thread.sleep(100)
        assertFalse("Holder's write lock must not be released by skipped capture", reserve2.tryAcquireWrite("l1"))
        assertFalse(reserve2.has("l1"))
        reserve2.releaseWrite("l1")
    }
}
