package com.korenskoy.yandexmusic.data.download

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.censor.CensorBypassRepository
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.LosslessSigner
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.data.player.SoundMode
import com.korenskoy.yandexmusic.data.repository.LibraryRepository
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SinglesDownloadRecoveryTest {

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }
    private val client = OkHttpClient.Builder().build()

    private fun track(id: String, title: String = "Track $id") =
        TrackDetailsDto(id = JsonPrimitive(id), title = title)

    private fun validMp3Bytes(): ByteArray = ByteArray(128).apply {
        this[0] = 'I'.code.toByte()
        this[1] = 'D'.code.toByte()
        this[2] = '3'.code.toByte()
    }

    @Before
    fun setUp() {
        File(context.filesDir, "tracks").deleteRecursively()
        File(context.filesDir, "offline_collections.json").delete()
        if (!WorkManager.isInitialized()) {
            val exec = Executors.newSingleThreadExecutor()
            WorkManager.initialize(
                context,
                Configuration.Builder()
                    .setExecutor(exec)
                    .setTaskExecutor(exec)
                    .build()
            )
        }
        WorkManager.getInstance(context).cancelAllWork().result.get()
        WorkManager.getInstance(context).pruneWork().result.get()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun offlineRulesTrackStateRespectsSinglesRunningFlag() {
        val singles = OfflineCollection(
            key = OfflineCollection.SINGLES_KEY,
            title = "Отдельные треки",
            tracks = listOf(track("100500", "What's Left of Me"))
        )

        assertEquals(
            TrackOfflineState.NONE,
            OfflineRules.trackState("100500", onDevice = emptySet(), singles = singles, singlesRunning = false)
        )
        assertEquals(
            TrackOfflineState.DOWNLOADING,
            OfflineRules.trackState("100500", onDevice = emptySet(), singles = singles, singlesRunning = true)
        )
        assertEquals(
            TrackOfflineState.DOWNLOADING,
            OfflineRules.trackState("100500", onDevice = emptySet(), singles = singles)
        )
        assertEquals(
            TrackOfflineState.DONE,
            OfflineRules.trackState("100500", onDevice = setOf("100500"), singles = singles, singlesRunning = false)
        )
    }

    @Test
    fun stuckTrackInSinglesWithNoActiveWorkerReportsNoneAndUpdatesWhenEnqueuedOrDownloaded() = runBlocking {
        val collectionsFile = File(context.filesDir, "test_singles_${System.nanoTime()}.json")
        val collections = OfflineCollections(collectionsFile)
        val nickLachey = track("100500", "What's Left of Me")
        collections.save(
            OfflineCollection(
                key = OfflineCollection.SINGLES_KEY,
                title = "Отдельные треки",
                tracks = listOf(nickLachey)
            )
        )
        val downloads = TrackDownloadManager(context, client, lazyInit = false)
        val offline = createOfflineDownloads(collections, downloads)

        // Worker is not running/enqueued/blocked: track stuck in tracks:singles must report NONE.
        assertEquals(
            TrackOfflineState.NONE,
            withTimeout(3_000L) { offline.trackState("100500").first() }
        )

        // Explicitly tapping "Скачать" re-enqueues without duplicating the track -> reports DOWNLOADING.
        offline.downloadTrack(nickLachey)
        assertEquals(listOf("100500"), collections.get(OfflineCollection.SINGLES_KEY)?.trackIds)
        val enqueuedInfos = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(DownloadJobs.name("777", OfflineDownloads.workName(OfflineCollection.SINGLES_KEY)))
            .get()
        assertTrue(enqueuedInfos.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING })
        assertEquals(
            TrackOfflineState.DOWNLOADING,
            withTimeout(3_000L) { offline.trackState("100500").first { it == TrackOfflineState.DOWNLOADING } }
        )

        // Cancelling/removing cleans tracks:singles cleanly even when the file was never saved on disk.
        val outcome = offline.removeTrackFromDevice("100500")
        assertEquals(RemoveOutcome.REMOVED, outcome)
        assertNull(collections.get(OfflineCollection.SINGLES_KEY))
        assertEquals(
            TrackOfflineState.NONE,
            withTimeout(3_000L) { offline.trackState("100500").first { it == TrackOfflineState.NONE } }
        )

        // Once the file is on disk, trackState reports DONE even with no active worker.
        File(context.filesDir, "tracks").apply { mkdirs() }.let { File(it, "100500.mp3").writeBytes(validMp3Bytes()) }
        downloads.refresh()
        assertEquals(
            TrackOfflineState.DONE,
            withTimeout(3_000L) { offline.trackState("100500").first { it == TrackOfflineState.DONE } }
        )
    }

    @Test
    fun collectionDownloadWorkerPrunesPermanentlyFailedSingleWhenOnline() = runBlocking {
        val http = mockHttpClient { url ->
            when {
                url.contains("/tracks/200/download-info") -> 200 to """{"result":[
                    {"codec":"mp3","bitrateInKbps":192,"downloadInfoUrl":"https://storage.example/info200","preview":false}
                ]}"""
                url == "https://storage.example/info200" -> 200 to
                    "<download-info><host>cdn.example</host><path>/ok200.mp3</path><ts>1</ts><s>s</s></download-info>"
                url.contains("cdn.example") -> 200 to null
                else -> 404 to """{"error":{"name":"not-found","message":"unavailable"}}"""
            }
        }
        val downloads = TrackDownloadManager(context, http, lazyInit = false)
        val preload = createPreloadManager(http, downloads, compatible = true)

        // Case 1: Only dead track in tracks:singles while online -> pruned, SINGLES_KEY removed, error reported.
        val collections1 = OfflineCollections(File(context.filesDir, "singles_dead_${System.nanoTime()}.json"))
        collections1.save(OfflineCollection(OfflineCollection.SINGLES_KEY, "Отдельные треки", tracks = listOf(track("100"))))
        val deadResult = CollectionDownloadWorker.executeDownload(
            key = OfflineCollection.SINGLES_KEY,
            collections = collections1,
            downloads = downloads,
            preload = preload,
            runAttemptCount = 0,
            isStopped = { false },
            isOnline = { true },
            noSpaceError = { "no space" },
            unavailableError = { n -> "unavailable:$n" }
        )
        assertEquals(ListenableWorker.Result.failure(), deadResult)
        assertNull("Dead single must be pruned and empty SINGLES_KEY removed", collections1.get(OfflineCollection.SINGLES_KEY))
        assertEquals("unavailable:1", downloads.lastError.value)

        // Case 2: Mixed [dead, ok] in tracks:singles while online -> ok saved, dead pruned, returns success.
        val collections2 = OfflineCollections(File(context.filesDir, "singles_mixed_${System.nanoTime()}.json"))
        collections2.save(
            OfflineCollection(OfflineCollection.SINGLES_KEY, "Отдельные треки", tracks = listOf(track("100"), track("200")))
        )
        val mixedResult = CollectionDownloadWorker.executeDownload(
            key = OfflineCollection.SINGLES_KEY,
            collections = collections2,
            downloads = downloads,
            preload = preload,
            runAttemptCount = 0,
            isStopped = { false },
            isOnline = { true },
            noSpaceError = { "no space" },
            unavailableError = { n -> "unavailable:$n" }
        )
        assertEquals(ListenableWorker.Result.success(), mixedResult)
        assertTrue("Track 200 must be downloaded on disk", downloads.isTrackDownloaded("200"))
        assertEquals(listOf("200"), collections2.get(OfflineCollection.SINGLES_KEY)?.trackIds)
    }

    @Test
    fun serviceFailureOnConnectedHotspotKeepsTheRequestForRetry() = runBlocking {
        var requests = 0
        val http = mockHttpClient { requests++; 503 to """{"error":{"name":"offline"}}""" }
        val downloads = TrackDownloadManager(context, http, lazyInit = false)
        val preload = createPreloadManager(http, downloads, compatible = true)
        val collections = OfflineCollections(File(context.filesDir, "hotspot_${System.nanoTime()}.json"))
        val key = OfflineCollection.SINGLES_KEY
        collections.save(OfflineCollection(key, "Отдельные треки", tracks = listOf(track("305"))))
        val result = CollectionDownloadWorker.executeDownload(
            key, collections, downloads, preload, 0, { false }, { true }, { "no space" }, { "unavailable" }
        )
        assertEquals(ListenableWorker.Result.retry(), result)
        assertEquals(listOf("305"), collections.get(key)?.trackIds)
        assertEquals(1, requests)
        assertNull(downloads.lastError.value)
    }

    @Test
    fun collectionDownloadWorkerRetriesWithoutPruningSingleWhenOfflineUntilExhausted() = runBlocking {
        val http = mockHttpClient { 503 to """{"error":{"name":"offline"}}""" }
        val downloads = TrackDownloadManager(context, http, lazyInit = false)
        val preload = createPreloadManager(http, downloads, compatible = true)
        val collections = OfflineCollections(File(context.filesDir, "singles_offline_${System.nanoTime()}.json"))
        collections.save(OfflineCollection(OfflineCollection.SINGLES_KEY, "Отдельные треки", tracks = listOf(track("301"))))

        val retryResult = CollectionDownloadWorker.executeDownload(
            key = OfflineCollection.SINGLES_KEY,
            collections = collections,
            downloads = downloads,
            preload = preload,
            runAttemptCount = 0,
            isStopped = { false },
            isOnline = { false },
            noSpaceError = { "no space" },
            unavailableError = { n -> "unavailable:$n" }
        )
        assertEquals(ListenableWorker.Result.retry(), retryResult)
        assertEquals("Offline single must remain queued for retry", listOf("301"), collections.get(OfflineCollection.SINGLES_KEY)?.trackIds)

        val exhaustedResult = CollectionDownloadWorker.executeDownload(
            key = OfflineCollection.SINGLES_KEY,
            collections = collections,
            downloads = downloads,
            preload = preload,
            runAttemptCount = CollectionDownloadWorker.MAX_RETRY_ATTEMPTS,
            isStopped = { false },
            isOnline = { false },
            noSpaceError = { "no space" },
            unavailableError = { n -> "unavailable:$n" }
        )
        assertEquals(ListenableWorker.Result.failure(), exhaustedResult)
        assertEquals(
            "Offline exhausted single must remain intact without pruning",
            listOf("301"),
            collections.get(OfflineCollection.SINGLES_KEY)?.trackIds
        )
        assertNull("Offline exhausted single must not report catalog-unavailable error", downloads.lastError.value)
    }

    @Test
    fun previewOnlyTrackIsNotResolvedForReserveOrDownload() = runBlocking {
        val requestedPreview = AtomicBoolean()
        val http = mockHttpClient { url ->
            when {
                url.contains("/tracks/403/download-info") -> 200 to
                    """{"result":[{"codec":"mp3","bitrateInKbps":192,"downloadInfoUrl":"https://storage.example/preview403","preview":true}]}"""
                url == "https://storage.example/preview403" -> {
                    requestedPreview.set(true)
                    200 to "<download-info><host>cdn.example</host><path>/preview403.mp3</path><ts>1</ts><s>s</s></download-info>"
                }
                else -> 404 to """{"error":{"name":"not-found"}}"""
            }
        }
        val downloads = TrackDownloadManager(context, http, lazyInit = false)
        val preload = createPreloadManager(http, downloads, compatible = false)
        assertNull(preload.resolveOrdinaryStream("403", track("403")))
        assertNull(preload.resolveForDownload("403", track("403")))
        assertFalse("Preview URL requested", requestedPreview.get())
    }

    @Test
    fun collectionDownloadWorkerUsesResolveForDownloadForHqAndFallsBackFromDeadBypass() = runBlocking {
        val hasHqSigningKeys = LosslessSigner.HQ_STRATEGIES.any { it.key.isNotBlank() }
        val http = mockHttpClient { url ->
            when {
                // get-file-info HQ returns valid 320 kbps stream for track 401 when signing keys are configured
                url.contains("/get-file-info") && url.contains("quality=hq") && url.contains("trackId=401") -> 200 to
                    """{"result":{"downloadInfo":{"trackId":"401","quality":"hq","codec":"mp3","bitrate":320,"urls":["https://cdn.example/hq401.mp3"],"preview":false}}}"""
                url.contains("/tracks/401/download-info") -> 200 to
                    """{"result":[{"codec":"mp3","bitrateInKbps":192,"downloadInfoUrl":"https://storage.example/info401","preview":false}]}"""
                url == "https://storage.example/info401" -> 200 to
                    "<download-info><host>cdn.example</host><path>/fallback401.mp3</path><ts>1</ts><s>s</s></download-info>"
                // Dead bypass mirror for track 402
                url.contains("huggingface.co/datasets/naloz/YMliberty") -> 404 to "not found"
                // Official download-info works for track 402
                url.contains("/tracks/402/download-info") -> 200 to
                    """{"result":[{"codec":"mp3","bitrateInKbps":192,"downloadInfoUrl":"https://storage.example/info402","preview":false}]}"""
                url == "https://storage.example/info402" -> 200 to
                    "<download-info><host>cdn.example</host><path>/official402.mp3</path><ts>1</ts><s>s</s></download-info>"
                url.contains("cdn.example") -> 200 to null
                else -> 404 to """{"error":{"name":"not-found"}}"""
            }
        }
        val libertyIndex = """
            {"tracks": {"402": "https://huggingface.co/datasets/naloz/YMliberty/resolve/main/tracks/402.mp3"}}
        """.trimIndent()
        val bypass = CensorBypassRepository(null, null, json, MutableStateFlow(true), null, null).apply {
            setIndexForTest(CensorBypassRepository.parseIndex(libertyIndex, json))
        }
        val downloads = TrackDownloadManager(context, http, lazyInit = false)
        val preload = createPreloadManager(http, downloads, compatible = false, bypass = bypass)
        assertEquals(192, preload.resolveOrdinaryStream("401", track("401"))?.quality?.bitrateKbps)

        val collections = OfflineCollections(File(context.filesDir, "singles_hq_${System.nanoTime()}.json"))
        collections.save(
            OfflineCollection(OfflineCollection.SINGLES_KEY, "Отдельные треки", tracks = listOf(track("401"), track("402")))
        )
        val result = CollectionDownloadWorker.executeDownload(
            key = OfflineCollection.SINGLES_KEY,
            collections = collections,
            downloads = downloads,
            preload = preload,
            runAttemptCount = 0,
            isStopped = { false },
            isOnline = { true },
            noSpaceError = { "no space" },
            unavailableError = { n -> "unavailable:$n" }
        )
        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue("Track 401 must download via resolveForDownload", downloads.isTrackDownloaded("401"))
        val expectedBitrate = if (hasHqSigningKeys) 320 else 192
        assertEquals(expectedBitrate, downloads.downloadedQuality("401")?.bitrateKbps)
        assertTrue("Track 402 must fall back from dead bypass to official stream", downloads.isTrackDownloaded("402"))
    }

    @Test
    fun collectionDownloadWorkerDoesNotPrunePlaylistTracksWhenOneFailsOnline() = runBlocking {
        val http = mockHttpClient { url ->
            when {
                url.contains("/tracks/502/download-info") -> 200 to """{"result":[
                    {"codec":"mp3","bitrateInKbps":192,"downloadInfoUrl":"https://storage.example/info502","preview":false}
                ]}"""
                url == "https://storage.example/info502" -> 200 to
                    "<download-info><host>cdn.example</host><path>/ok502.mp3</path><ts>1</ts><s>s</s></download-info>"
                url.contains("cdn.example") -> 200 to null
                else -> 404 to """{"error":{"name":"not-found"}}"""
            }
        }
        val downloads = TrackDownloadManager(context, http, lazyInit = false)
        val preload = createPreloadManager(http, downloads, compatible = true)
        val collections = OfflineCollections(File(context.filesDir, "playlist_${System.nanoTime()}.json"))
        val playlistKey = "playlist:me:77"
        collections.save(OfflineCollection(playlistKey, "В дорогу", tracks = listOf(track("501"), track("502"))))

        val result = CollectionDownloadWorker.executeDownload(
            key = playlistKey,
            collections = collections,
            downloads = downloads,
            preload = preload,
            runAttemptCount = 0,
            isStopped = { false },
            isOnline = { true },
            noSpaceError = { "no space" },
            unavailableError = { n -> "unavailable:$n" }
        )
        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue(downloads.isTrackDownloaded("502"))
        assertFalse(downloads.isTrackDownloaded("501"))
        assertEquals(
            "Kept playlist must retain its full tracklist even when one track is unavailable",
            listOf("501", "502"),
            collections.get(playlistKey)?.trackIds
        )
    }

    private fun mockHttpClient(responder: (String) -> Pair<Int, String?>): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val url = chain.request().url.toString()
                val (code, textBody) = responder(url)
                val body = if (textBody != null) {
                    textBody.toResponseBody("application/json".toMediaType())
                } else {
                    validMp3Bytes().toResponseBody("audio/mpeg".toMediaType())
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("")
                    .body(body)
                    .build()
            })
            .build()

    private fun createPreloadManager(
        http: OkHttpClient,
        downloads: TrackDownloadManager,
        compatible: Boolean,
        bypass: CensorBypassRepository? = null
    ): TrackPreloadManager {
        val api = Retrofit.Builder()
            .baseUrl("https://api.music.yandex.net/")
            .client(http)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(YandexMusicApi::class.java)
        return TrackPreloadManager(
            api = api,
            downloadManager = downloads,
            okHttpClient = http,
            authRepository = FakeAuthRepository(),
            soundMode = SoundMode(flowOf(compatible), {}, { true }),
            isOnline = { true },
            censorBypass = bypass
        )
    }

    private fun createOfflineDownloads(
        collections: OfflineCollections,
        downloads: TrackDownloadManager
    ): OfflineDownloads {
        val account = UserAccount(uid = "777", login = "single", token = "test")
        val auth = object : AuthRepository by FakeAuthRepository() {
            override val activeAccount = MutableStateFlow<UserAccount?>(account)
            override fun getActiveAccount() = account
            override fun getToken() = account.token
        }
        val api = Proxy.newProxyInstance(
            YandexMusicApi::class.java.classLoader,
            arrayOf(YandexMusicApi::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "toString" -> "FakeApi"
                "hashCode" -> 0
                "equals" -> false
                else -> null
            }
        } as YandexMusicApi
        val cache = PlaylistCacheManager(context, json)
        val library = LibraryRepository(api, auth, cache)
        val settings = Proxy.newProxyInstance(
            SettingsRepository::class.java.classLoader,
            arrayOf(SettingsRepository::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getAutoDownloadLikedTracks" -> MutableStateFlow(false)
                "toString" -> "FakeSettings"
                "hashCode" -> 0
                "equals" -> false
                else -> if (Flow::class.java.isAssignableFrom(method.returnType)) MutableStateFlow<Any?>(null) else Unit
            }
        } as SettingsRepository
        val baseline = AutoDownloadBaseline(context)
        return OfflineDownloads(context, collections, downloads, library, settings, baseline, auth, cache)
    }

    private class FakeAuthRepository : AuthRepository {
        override val activeAccount: StateFlow<UserAccount?> = MutableStateFlow(null)
        override val allAccounts: StateFlow<List<UserAccount>> = MutableStateFlow(emptyList())
        override val defaultAccountUid: StateFlow<String?> = MutableStateFlow(null)
        override fun getToken(): String? = null
        override fun saveToken(token: String) = Unit
        override fun isAuthorized(): Flow<Boolean> = MutableStateFlow(false)
        override fun clearToken() = Unit
        override fun getActiveAccount(): UserAccount? = null
        override fun getAllAccounts(): List<UserAccount> = emptyList()
        override fun saveOrUpdateAccount(account: UserAccount) = Unit
        override fun switchAccount(uid: String): Boolean = false
        override fun removeAccount(uid: String): UserAccount? = null
        override fun clearAllAccounts() = Unit
        override fun getDefaultAccountUid(): String? = null
        override fun setDefaultAccountUid(uid: String?) = Unit
    }
}
