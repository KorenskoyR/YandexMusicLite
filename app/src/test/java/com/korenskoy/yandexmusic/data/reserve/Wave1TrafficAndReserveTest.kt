package com.korenskoy.yandexmusic.data.reserve

import android.app.Application
import com.korenskoy.yandexmusic.data.censor.CensorBypassRepository
import com.korenskoy.yandexmusic.data.download.AutoDownloadBaseline
import com.korenskoy.yandexmusic.data.dto.DownloadInfoResponseDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.StreamVariants
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.ResolvedStream
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.StreamQuality
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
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
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * TDD regression tests for Wave 1 (Block 1A — traffic leaks & reserve integrity).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class Wave1TrafficAndReserveTest {

    private val app: Application = RuntimeEnvironment.getApplication()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true }

    @Test
    fun audioHeaderValidatorRejectsBareId3AsFlac() {
        val mp3WithId3 = ByteArray(16).apply {
            this[0] = 'I'.code.toByte()
            this[1] = 'D'.code.toByte()
            this[2] = '3'.code.toByte()
        }
        assertFalse("Bare ID3 (MP3) must not pass validation when codecHint is flac", AudioHeaderValidator.isValidAudio(mp3WithId3, 16, "flac"))
        assertTrue(AudioHeaderValidator.isValidAudio(mp3WithId3, 16, "mp3"))
    }

    @Test
    fun roadReserveRejectsTinyInvalidPayloadAndChecksSizeBeforeReading() = runBlocking {
        val tiny = "audio".toByteArray()
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(tiny.toResponseBody("audio/mpeg".toMediaType()))
                    .build()
            })
            .build()
        val reserve = RoadReserve(app, client, json)
        reserve.clear()
        val ok = reserve.store(TrackDetailsDto(id = JsonPrimitive("tiny1")), ResolvedStream("https://cdn.test/tiny", StreamQuality("mp3", 192))) { false }
        assertFalse("RoadReserve must reject payloads smaller than MIN_REAL_AUDIO_BYTES", ok)
        assertFalse(reserve.has("tiny1"))
    }

    @Test
    fun censorBypassPreservesOtherSourcesOnPartial304() = runBlocking {
        val url1 = "https://example.invalid/s1.json"
        val url2 = "https://example.invalid/s2.json"
        val body1 = """{"tracks":{"1":"https://huggingface.co/datasets/naloz/YMliberty/resolve/main/tracks/1.mp3"}}"""
        val body2v1 = """{"tracks":{"2":"https://huggingface.co/datasets/naloz/YMliberty/resolve/main/tracks/2.mp3"}}"""
        val body2v2 = """{"tracks":{"2":"https://huggingface.co/datasets/naloz/YMliberty/resolve/main/tracks/2b.mp3","3":"https://huggingface.co/datasets/naloz/YMliberty/resolve/main/tracks/3.mp3"}}"""
        val round = AtomicInteger(1)
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val u = chain.request().url.toString()
                when {
                    u == url1 && round.get() == 1 -> Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .header("ETag", "\"e1\"").body(body1.toResponseBody("application/json".toMediaType())).build()
                    u == url1 -> Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(304).message("Not Modified")
                        .body("".toResponseBody("application/json".toMediaType())).build()
                    u == url2 && round.get() == 1 -> Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .header("ETag", "\"e2\"").body(body2v1.toResponseBody("application/json".toMediaType())).build()
                    else -> Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .header("ETag", "\"e3\"").body(body2v2.toResponseBody("application/json".toMediaType())).build()
                }
            })
            .build()
        val cacheFile = File(app.cacheDir, "censor_partial_304_${System.nanoTime()}.json")
        val repo = CensorBypassRepository(app, client, json, MutableStateFlow(true), cacheFile, null, listOf(url1, url2))
        assertTrue(repo.refreshNow())
        assertEquals(2, repo.trackCount.value)

        round.set(2)
        assertTrue(repo.refreshNow())
        assertEquals("Source 1 must NOT be wiped when returning 304 while source 2 updates", 3, repo.trackCount.value)
        assertNotNull(repo.audioUrlFor("1"))
        assertNotNull(repo.audioUrlFor("3"))
    }

    @Test
    fun streamVariantsTreatsTwoLosslessQualitiesAsEqualAndSortsFallbackByBitrate() {
        assertFalse(StreamVariants.isBetter(StreamQuality("flac", 1411), StreamQuality("flac-mp4", 900)))
        assertFalse(StreamVariants.isBetter(StreamQuality("flac-mp4", 1411), StreamQuality("flac", 900)))
        val fallback = StreamVariants.ranked(
            listOf(
                DownloadInfoResponseDto(codec = "opus", bitrateInKbps = 64, gain = false, downloadInfoUrl = "u/64"),
                DownloadInfoResponseDto(codec = "opus", bitrateInKbps = 256, gain = false, downloadInfoUrl = "u/256"),
                DownloadInfoResponseDto(codec = "opus", bitrateInKbps = 128, gain = false, downloadInfoUrl = "u/128")
            )
        )
        assertEquals(256, fallback.single().bitrateInKbps)
    }

    @Test
    fun autoDownloadBaselineTreatsTruncatedZeroByteFileAsNull() {
        val f = File(app.filesDir, "auto_download_baseline.txt")
        f.writeBytes(ByteArray(0))
        assertNull("0-byte corrupted baseline must return null, not emptySet()", AutoDownloadBaseline(app).get())
    }

    @Test
    fun trackPreloadManagerReusesCachedUrlFor192KbpsAndClearsQualitiesOnClearCache() = runBlocking {
        val calls = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val url = chain.request().url
                calls.incrementAndGet()
                val body = when {
                    url.encodedPath.endsWith("/download-info") ->
                        """{"result":[{"codec":"mp3","bitrateInKbps":192,"downloadInfoUrl":"https://storage.example/info"}]}"""
                    else -> "<download-info><host>h.example</host><path>/p</path><ts>1</ts><s>s</s></download-info>"
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            })
            .build()
        val api = Retrofit.Builder()
            .baseUrl("https://api.music.yandex.net/")
            .client(client)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(YandexMusicApi::class.java)
        val noAuth = object : AuthRepository {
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
        val downloads = TrackDownloadManager(app, client)
        val mgr = TrackPreloadManager(api, downloads, client, noAuth, SoundMode(flowOf(true), {}, { true }))
        val u1 = mgr.getOrFetchUrl("505")
        val afterFirst = calls.get()
        val u2 = mgr.getOrFetchUrl("505")
        assertEquals(u1, u2)
        assertEquals("192 kbps URL must be reused from cache within TTL", afterFirst, calls.get())
        assertNotNull(mgr.qualityOf("505"))
        mgr.clearCache()
        assertNull("clearCache() must also clear qualities map", mgr.qualityOf("505"))
    }
}
