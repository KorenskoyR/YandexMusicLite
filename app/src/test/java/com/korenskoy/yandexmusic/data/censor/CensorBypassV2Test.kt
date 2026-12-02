package com.korenskoy.yandexmusic.data.censor

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager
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
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CensorBypassV2Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun toJsDelivrMirrorConvertsBothRawFormatsPreservingVersionQuery() {
        assertEquals(
            "https://cdn.jsdelivr.net/gh/fcensor-data/FkCensorData_01@main/tracks/1001?v=42",
            CensorBypassRepository.toJsDelivrMirror("https://raw.githubusercontent.com/fcensor-data/FkCensorData_01/refs/heads/main/tracks/1001?v=42")
        )
        assertEquals(
            "https://cdn.jsdelivr.net/gh/seuyh/FckCensorDataAdditional@main/list_v2.json",
            CensorBypassRepository.toJsDelivrMirror("https://raw.githubusercontent.com/seuyh/FckCensorDataAdditional/main/list_v2.json")
        )
        assertNull(CensorBypassRepository.toJsDelivrMirror("https://huggingface.co/datasets/naloz/YMliberty/resolve/main/tracks/1.mp3"))
    }

    @Test
    fun isBypassUrlRecognizesAllThreeReposAndJsDelivrMirrors() {
        assertTrue(CensorBypassRepository.isBypassUrl("https://raw.githubusercontent.com/fcensor-data/FkCensorData_01/refs/heads/main/tracks/1"))
        assertTrue(CensorBypassRepository.isBypassUrl("https://cdn.jsdelivr.net/gh/fcensor-data/FkCensorData_01@main/tracks/1"))
        assertTrue(CensorBypassRepository.isBypassUrl("https://raw.githubusercontent.com/seuyh/FckCensorDataAdditional/main/tracks/2"))
        assertTrue(CensorBypassRepository.isBypassUrl("https://cdn.jsdelivr.net/gh/seuyh/FckCensorDataAdditional@main/tracks/2"))
        assertTrue(CensorBypassRepository.isBypassUrl("https://huggingface.co/datasets/naloz/YMliberty/resolve/main/tracks/3.mp3"))
        assertFalse(CensorBypassRepository.isBypassUrl("https://s123vla.storage.yandex.net/get-mp3/abc/file.mp3"))
    }

    @Test
    fun parsesAndMergesAllThreeSourcesWithVersionAndFallbackMirrors() {
        val fkJson = """
            {
              "sources": [{
                "tracksStorages": [{
                  "urlTemplate": "raw.githubusercontent.com/fcensor-data/FkCensorData_01/refs/heads/main/tracks/%%",
                  "trackIds": [
                    {"id": 111, "durationMs": 180000, "v": 1795001},
                    222
                  ]
                }],
                "tracks": {
                  "111": {
                    "title": "Мой Трек",
                    "artists": [{"name": "Артист ё"}],
                    "__fckCensor": {"lyrics": "raw.githubusercontent.com/fcensor-data/FkCensorData/refs/heads/main/lyrics/111.lrc?v=9"}
                  }
                }
              }]
            }
        """.trimIndent()
        val addJson = """
            {
              "sources": [{
                "tracksStorages": [{
                  "urlTemplate": "raw.githubusercontent.com/seuyh/FckCensorDataAdditional/main/tracks/%%",
                  "trackIds": [333]
                }]
              }]
            }
        """.trimIndent()
        val libertyJson = """
            {
              "tracks": {
                "111": "https://huggingface.co/datasets/naloz/YMliberty/resolve/main/tracks/111.mp3",
                "444": "https://huggingface.co/datasets/naloz/YMliberty/resolve/main/tracks/444.mp3"
              }
            }
        """.trimIndent()

        val merged = CensorBypassRepository.mergeIndices(
            listOf(
                CensorBypassRepository.parseIndex(fkJson, json),
                CensorBypassRepository.parseIndex(addJson, json),
                CensorBypassRepository.parseIndex(libertyJson, json)
            )
        )

        assertEquals(4, merged.audioUrls.size)
        val urls111 = merged.allAudioUrls.getValue("111")
        assertEquals(
            "https://raw.githubusercontent.com/fcensor-data/FkCensorData_01/refs/heads/main/tracks/111?v=1795001",
            urls111[0]
        )
        assertTrue(urls111.contains("https://cdn.jsdelivr.net/gh/fcensor-data/FkCensorData_01@main/tracks/111?v=1795001"))
        assertTrue(urls111.contains("https://huggingface.co/datasets/naloz/YMliberty/resolve/main/tracks/111.mp3"))
        assertEquals("https://huggingface.co/datasets/naloz/YMliberty/resolve/main/tracks/444.mp3", merged.audioUrls["444"])
    }

    @Test
    fun threeTierMatchingSupportsRealIdAndMetadataWithVersionAndDurationGuards() {
        val fkJson = """
            {
              "sources": [{
                "tracksStorages": [{
                  "urlTemplate": "raw.githubusercontent.com/fcensor-data/FkCensorData_01/refs/heads/main/tracks/%%",
                  "trackIds": [{"id": 1001, "durationMs": 200000}]
                }],
                "tracks": {
                  "1001": {
                    "title": "Мёртвые Звёзды",
                    "artists": [{"name": "Группа"}]
                  }
                }
              }]
            }
        """.trimIndent()
        val repo = CensorBypassRepository(null, null, json, MutableStateFlow(true), null, null).apply {
            setIndexForTest(CensorBypassRepository.parseIndex(fkJson, json))
        }

        // Tier 1: direct idString match even when Yandex says available = false
        val tier1 = TrackDetailsDto(id = JsonPrimitive("1001"), title = "Мёртвые Звёзды", available = false)
        assertNotNull(repo.audioUrlFor(tier1))

        // Tier 2: realId matches when album/deluxe reissue has another idString
        val tier2 = TrackDetailsDto(id = JsonPrimitive("99999"), realId = "1001", title = "Другое")
        assertEquals(
            "https://raw.githubusercontent.com/fcensor-data/FkCensorData_01/refs/heads/main/tracks/1001",
            repo.audioUrlFor(tier2)
        )

        // Tier 3: normalized (artist, title) with ё/е normalization and duration within ±6000ms
        val tier3Ok = TrackDetailsDto(
            id = JsonPrimitive("88888"),
            title = "Мертвые звезды (feat. Гость)",
            artists = listOf(ArtistDto(id = JsonPrimitive("1"), name = "Группа")),
            durationMs = 204_500L
        )
        assertNotNull(repo.audioUrlFor(tier3Ok))

        // Duration guard: > 6000ms difference must NOT match
        val tier3BadDur = tier3Ok.copy(durationMs = 215_000L)
        assertNull(repo.audioUrlFor(tier3BadDur))

        // Version marker guard: Remix / Live / Slowed must NOT falsely match studio original
        val tier3Remix = tier3Ok.copy(title = "Мертвые звезды (Remix)", durationMs = 200_000L)
        val tier3Slowed = tier3Ok.copy(title = "Мертвые звезды (Slowed)", durationMs = 200_000L)
        assertNull(repo.audioUrlFor(tier3Remix))
        assertNull(repo.audioUrlFor(tier3Slowed))

        // Fallback URL progression: primary raw -> jsDelivr mirror
        val first = repo.nextFallbackUrl(tier1, emptySet())!!
        val second = repo.nextFallbackUrl(tier1, setOf(first))!!
        assertTrue(first.startsWith("https://raw.githubusercontent.com/"))
        assertTrue(second.startsWith("https://cdn.jsdelivr.net/"))
        assertNull(repo.nextFallbackUrl(tier1, setOf(first, second)))
    }

    @Test
    fun refreshNowFallsBackToJsDelivrWhenRawGitHubFailsAndPreloadResolvesBypassForDownload() = runBlocking {
        val rawUrl = "https://raw.githubusercontent.com/fcensor-data/FkCensorData/main/list_v2.json"
        val mirrorUrl = CensorBypassRepository.toJsDelivrMirror(rawUrl)!!
        val sampleBody = """
            {
              "sources": [{
                "tracksStorages": [{
                  "urlTemplate": "raw.githubusercontent.com/fcensor-data/FkCensorData_01/refs/heads/main/tracks/%%",
                  "trackIds": [{"id": 555, "durationMs": 150000, "v": 7}]
                }],
                "tracks": {"555": {"title": "Песня", "artists": [{"name": "Певец"}]}}
              }]
            }
        """.trimIndent()
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val url = chain.request().url.toString()
                if (url == mirrorUrl) {
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(sampleBody.toResponseBody("application/json".toMediaType())).build()
                } else {
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(503).message("Blocked")
                        .body("".toResponseBody("text/plain".toMediaType())).build()
                }
            })
            .build()
        val tempFile = File.createTempFile("censor_v2_idx", ".json").apply { deleteOnExit() }
        val repo = CensorBypassRepository(
            context = null,
            okHttpClient = client,
            json = json,
            enabled = MutableStateFlow(true),
            diskCacheFile = tempFile,
            lyricsCacheDir = null,
            indexSources = listOf(rawUrl)
        )

        assertTrue(repo.refreshNow())
        assertEquals(1, repo.trackCount.value)

        // PreloadManager.resolveForDownload must prioritize bypass URL without hitting Yandex API
        val apiCalls = AtomicInteger(0)
        val api = Proxy.newProxyInstance(
            YandexMusicApi::class.java.classLoader,
            arrayOf(YandexMusicApi::class.java)
        ) { _, _, _ ->
            apiCalls.incrementAndGet()
            error("Yandex API must not be called when bypass stream is found")
        } as YandexMusicApi
        val auth = object : AuthRepository {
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

        val downloads = TrackDownloadManager(context, client)
        val preload = TrackPreloadManager(api, downloads, client, auth, SoundMode(flowOf(false), {}, { true }), { true }, repo)

        val deluxed = TrackDetailsDto(id = JsonPrimitive("90001"), realId = "555", available = false)
        val resolved = preload.resolveForDownload(deluxed.idString, deluxed)
        assertNotNull(resolved)
        assertEquals(
            "https://raw.githubusercontent.com/fcensor-data/FkCensorData_01/refs/heads/main/tracks/555?v=7",
            resolved!!.url
        )
        assertTrue(resolved.fallbackUrls.any { it.contains("cdn.jsdelivr.net") })
        assertEquals(0, apiCalls.get())
    }
}
