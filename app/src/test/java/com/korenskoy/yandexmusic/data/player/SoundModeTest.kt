package com.korenskoy.yandexmusic.data.player

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.download.CardStorage
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.data.repository.SettingsRepositoryImpl
import com.korenskoy.yandexmusic.data.settings.SettingsStoreRule
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Compatible sound: only the ordinary request goes out, and a saved FLAC file does not count as a copy to play. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SoundModeTest {
    @get:Rule val preferences = SettingsStoreRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }
    private val requested = mutableListOf<String>()
    private var customOffers: String? = null
    private var onMetadata: ((String) -> Unit)? = null
    private var onOffers: (() -> Unit)? = null

    private val server = Interceptor { chain ->
        val url = chain.request().url
        requested += url.encodedPath
        if (url.host == "storage.example") onMetadata?.invoke(url.encodedPath)
        if (url.encodedPath.endsWith("/download-info")) onOffers?.invoke()
        val body = when {
            url.encodedPath.endsWith("/download-info") -> customOffers ?: """{"result":[
                {"codec":"mp3","bitrateInKbps":192,"downloadInfoUrl":"https://storage.example/info"},
                {"codec":"mp3","bitrateInKbps":48,"preview":true,"downloadInfoUrl":"https://storage.example/preview"},
                {"codec":"mp3","bitrateInKbps":96,"downloadInfoUrl":"https://storage.example/low"},
                {"codec":"aac","bitrateInKbps":96,"downloadInfoUrl":"https://storage.example/aac"},
                {"codec":"mp3","bitrateInKbps":0,"downloadInfoUrl":"https://storage.example/unknown"}
            ]}"""
            url.host == "storage.example" -> "<download-info><host>h.example</host><path>/p</path><ts>1</ts><s>s</s></download-info>"
            else -> """{"error":{"name":"unexpected","message":""}}"""
        }
        val ok = url.encodedPath.endsWith("/download-info") || url.host == "storage.example"
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(if (ok) 200 else 404)
            .message("")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }

    private val client = OkHttpClient.Builder().addInterceptor(server).build()
    private val api = Retrofit.Builder()
        .baseUrl("https://api.music.yandex.net/")
        .client(client)
        .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
        .build()
        .create(YandexMusicApi::class.java)

    private fun mode(choice: Boolean?, decoder: Boolean = true) = SoundMode(flowOf(choice), {}, { decoder })

    private fun manager(mode: SoundMode, downloads: TrackDownloadManager = TrackDownloadManager(context, client)) =
        TrackPreloadManager(api, downloads, client, NoAuth, mode)

    /** Wait for the mode to load: [SoundMode.compatible] is the main thread's quick answer. */
    private suspend fun SoundMode.loaded(value: Boolean) = apply { withTimeout(2_000) { compatible.first { it == value } } }

    private fun saved(trackId: String, quality: String?): TrackDownloadManager {
        val dir = File(context.filesDir, "tracks").apply { mkdirs() }
        File(dir, "$trackId.mp3").writeBytes(ByteArray(16))
        File(dir, "$trackId.quality").apply { if (quality != null) writeText(quality) else delete() }
        return TrackDownloadManager(context, client) // indexes the folder as it starts
    }

    private suspend fun codecSettings(excludeAac: Boolean): SettingsRepositoryImpl {
        preferences.store.edit {
            it.clear()
            it[booleanPreferencesKey("u_default__compatible_sound")] = true
            it[booleanPreferencesKey("u_default__exclude_aac")] = excludeAac
        }
        return SettingsRepositoryImpl(preferences.store)
    }

    @Test
    fun codecFiltersExcludeAacFromEveryQualityDownloadAndFallback() = runBlocking {
        customOffers = """{"result":[
            {"codec":"aac","bitrateInKbps":192,"downloadInfoUrl":"https://storage.example/aac"},
            {"codec":"AAC","bitrateInKbps":64,"downloadInfoUrl":"https://storage.example/aac-low"},
            {"codec":"mp3","bitrateInKbps":192,"downloadInfoUrl":"https://storage.example/info"},
            {"codec":"mp3","bitrateInKbps":96,"downloadInfoUrl":"https://storage.example/low"},
            {"codec":"mp3","bitrateInKbps":320,"preview":true,"downloadInfoUrl":"https://storage.example/preview"}
        ]}"""
        val settings = codecSettings(excludeAac = true)
        val mode = SoundMode(settings, preferences.scope).loaded(true)
        val mgr = manager(mode)
        for (quality in SoundQuality.entries) {
            settings.setSoundQuality(quality)
            withTimeout(2_000) { mode.quality.first { it == quality } }
            val id = "target_${quality.name}"
            val expected = if (quality == SoundQuality.ECONOMY) 96 else 192
            val url = requireNotNull(mgr.getOrFetchUrl(id))
            assertEquals(TrackPreloadManager.StreamQuality("mp3", expected), mgr.qualityForUrl(url))
            assertEquals("mp3", mgr.resolveForDownload(id)?.quality?.codec)
            assertEquals("mp3", mgr.resolveForCache(id)?.quality?.codec)
            assertEquals("mp3", mgr.resolveOrdinaryStream(id)?.quality?.codec)
            assertEquals("mp3", mgr.resolveLightStream(id, 96)?.quality?.codec)
            if (quality == SoundQuality.AUTO) assertEquals("mp3", mgr.compressedForReserve(id)?.quality?.codec)
        }
        assertTrue(requested.toString(), requested.none { it.startsWith("/aac") || it == "/preview" })
    }

    @Test
    fun codecFiltersNeverReviveARejectedWarmUrlOrMirror() = runBlocking {
        val settings = codecSettings(excludeAac = false)
        settings.setSoundQuality(SoundQuality.ECONOMY)
        val mode = SoundMode(settings, preferences.scope).loaded(true)
        withTimeout(2_000) { mode.quality.first { it == SoundQuality.ECONOMY } }
        val mgr = manager(mode)
        val old = requireNotNull(mgr.getOrFetchUrl("cached"))
        assertEquals("aac", mgr.qualityForUrl(old)?.codec)
        assertEquals(old, mgr.peekNextMirrorUrl("cached", emptySet()))
        settings.setExcludeAac(true)
        withTimeout(2_000) { mode.codecs.first { it.excludeAac } }
        assertNull(mgr.getResolvedUrl("cached"))
        assertNull(mgr.peekNextMirrorUrl("cached", emptySet()))
        mgr.selectMirrorUrl("cached", old)
        assertNull(mgr.playbackUrl("cached", old))
        assertNull(mgr.selectedPlaybackUrl("cached", old))
        assertEquals("mp3", mgr.resolveForCache("cached")?.quality?.codec)
    }

    @Test
    fun lateAacUrlCannotOverwriteNewMp3ResolutionOrMirrors() = runBlocking {
        val settings = codecSettings(excludeAac = false)
        settings.setSoundQuality(SoundQuality.ECONOMY)
        val mode = SoundMode(settings, preferences.scope).loaded(true)
        withTimeout(2_000) { mode.quality.first { it == SoundQuality.ECONOMY } }
        val preload = manager(mode)
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        onMetadata = {
            if (it == "/aac") {
                started.complete(Unit)
                check(release.await(8, TimeUnit.SECONDS))
            }
        }
        val pending = async { preload.getOrFetchUrl("stale") }
        val fresh = try {
            withTimeout(3_000) { started.await() }
            settings.setExcludeAac(true)
            withTimeout(2_000) { mode.codecs.first { it.excludeAac } }
            withTimeout(3_000) { requireNotNull(preload.getOrFetchUrl("stale")) }
        } finally {
            release.countDown()
        }
        assertNull(pending.await())
        assertEquals("mp3", preload.qualityForUrl(fresh)?.codec)
        assertEquals(fresh, preload.getResolvedUrl("stale"))
        assertEquals(fresh, preload.peekNextMirrorUrl("stale", emptySet()))
        assertFalse(preload.allowsDownload(TrackPreloadManager.StreamQuality("aac-mp4", 256)))
    }

    @Test
    fun selectedPolicyAppliesToAacDocumentsBeforeTheQuickFlowLoads() = runBlocking {
        val settings = codecSettings(excludeAac = true)
        settings.setCompatibleSound(false)
        val mode = SoundMode(settings, preferences.scope)
        val downloads = saved("910", "AAC-MP4:256")
        val preload = TrackPreloadManager(api, downloads, client, NoAuth, mode, { false })
        assertNull(preload.selectedPlayableUri("910"))
        withTimeout(2_000) { mode.codecs.first { it.excludeAac } }
        assertTrue(preload.incompatibleCopy("910"))
        assertFalse(preload.hasPlayableCopy("910"))
        assertNull(preload.getOrFetchUrl("910"))
        assertTrue(requested.isEmpty())
        settings.setExcludeAac(false)
        assertNotNull(preload.selectedPlayableUri("910"))
    }

    @Test
    fun codecFiltersExcludeIncompatibleSavedCopyOfflineWithoutDeletingIt() = runBlocking {
        val downloads = saved("901", "flac:1411")
        val preload = TrackPreloadManager(api, downloads, client, NoAuth, mode(true).loaded(true), { false })
        assertFalse(preload.hasPlayableCopy("901"))
        assertNull(preload.playableCopy("901"))
        assertNull(preload.playableUri("901"))
        assertNotNull(downloads.getLocalTrackFile("901"))
        assertEquals("flac", downloads.downloadedQuality("901")?.codec)
    }

    @Test
    fun coldStartMustWaitForTheCodecIndexBeforeTreatingAFileAsLegacyMp3() = runBlocking {
        val directory = File(context.filesDir, "tracks").apply { mkdirs() }
        val file = File(directory, "cold.mp3").apply { writeBytes(ByteArray(16)) }
        File(directory, "cold.quality").writeText("flac:1411")
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val card = CardStorage(context, flowOf(false), { null }, {
            started.complete(Unit)
            check(release.await(8, TimeUnit.SECONDS))
            null
        })
        val pref = MutableStateFlow<Boolean?>(true)
        val mode = SoundMode(pref, { pref.value = it }, { true }).loaded(true)
        val downloads = TrackDownloadManager(context, client, card = card, lazyInit = true)
        val preload = manager(mode, downloads)
        val pending = try {
            withTimeout(3_000) { started.await() }
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { preload.selectedPlayableUri("cold") }
            cancelled.cancel()
            cancelled.join()
            assertNull(preload.selectedPlayableUri("radio_live"))
            assertNull(preload.selectedPlayableUri("local_own"))
            async(start = CoroutineStart.UNDISPATCHED) { preload.selectedPlayableUri("cold") }
                .also { assertFalse("A path exists but its codec has not been read", it.isCompleted) }
        } finally {
            release.countDown()
        }
        assertNull(withTimeout(3_000) { pending.await() })
        assertTrue(preload.incompatibleCopy("cold"))
        withTimeout(2_000) { mode.choose(false) }
        assertNotNull(preload.selectedPlayableUri("cold"))
        withTimeout(2_000) { mode.choose(true) }
        assertNull(preload.selectedPlayableUri("cold"))
        assertTrue(file.isFile)
        assertTrue(requested.isEmpty())
    }

    @Test
    fun networkLostBeforeCheckingAlternativesDoesNotProveAFormatConflict() = runBlocking {
        val settings = codecSettings(excludeAac = true)
        settings.setSoundQuality(SoundQuality.ECONOMY)
        val online = java.util.concurrent.atomic.AtomicBoolean(true)
        customOffers = """{"result":[
            {"codec":"aac","bitrateInKbps":96,"downloadInfoUrl":"https://storage.example/aac"}
        ]}"""
        onOffers = { online.set(false) }
        val preload = TrackPreloadManager(api, TrackDownloadManager(context, client), client, NoAuth, SoundMode(settings, preferences.scope).loaded(true), online::get)
        assertNull(preload.getOrFetchUrl("network-lost"))
        assertFalse(preload.noCompatibleStream("network-lost"))
        online.set(true)
        var retries = 0
        assertNull(preload.resolveForDownload("network-lost", onTemporaryFailure = { retries++ }))
        assertEquals(1, retries)
        assertTrue(requested.all { it.endsWith("/download-info") })
    }

    @Test
    fun failedAlternativeCannotBeCountedAsAConfirmedExclusion() {
        val failures = listOf(java.io.IOException("read")) + listOf(408, 429, 503).map {
            retrofit2.HttpException(retrofit2.Response.error<Unit>(it, "".toResponseBody()))
        }
        for (error in failures) {
            val attempt = TrackPreloadManager.CatalogueAttempt(StreamTarget.BEST, playback = true)
            attempt.failed(error)
            assertEquals(error, runCatching { attempt.requireComplete(online = true) }.exceptionOrNull())
        }
        val missing = TrackPreloadManager.CatalogueAttempt(StreamTarget.BEST, playback = true)
        missing.failed(retrofit2.HttpException(retrofit2.Response.error<Unit>(404, "".toResponseBody())))
        missing.requireComplete(online = true)
    }

    @Test
    fun codecFiltersRejectOnlyDisabledFullVersionsWithoutUsingAPreview() = runBlocking {
        customOffers = """{"result":[
            {"codec":"aac","bitrateInKbps":192,"downloadInfoUrl":"https://storage.example/aac"},
            {"codec":"mp3","bitrateInKbps":192,"preview":true,"downloadInfoUrl":"https://storage.example/preview"}
        ]}"""
        val mgr = manager(SoundMode(codecSettings(excludeAac = true)).loaded(true))
        assertNull(mgr.getOrFetchUrl("excluded"))
        assertTrue(mgr.noCompatibleStream("excluded"))
        assertNull(mgr.resolveForDownload("excluded"))
        assertNull(mgr.resolveOrdinaryStream("excluded"))
        customOffers = """{"result":[{"codec":"mp3","bitrateInKbps":96,"preview":true}]}"""
        assertNull(mgr.getOrFetchUrl("excluded"))
        assertFalse(mgr.noCompatibleStream("excluded"))
        assertTrue(requested.all { it.endsWith("/download-info") })
    }

    @Test
    fun codecFiltersNeverPassUnknownCodecsIntoOrdinaryReserve() = runBlocking {
        customOffers = """{"result":[
            {"codec":"unrecognized","bitrateInKbps":320,"downloadInfoUrl":"https://storage.example/unknown"}
        ]}"""
        val mgr = manager(mode(true).loaded(true))
        assertNull(mgr.resolveOrdinaryStream("unknown"))
        assertEquals(listOf("/tracks/unknown/download-info"), requested)
    }

    @Test
    fun aChoiceWinsOverTheDevice() = runBlocking {
        assertTrue(mode(true, decoder = true).isCompatible())
        assertFalse(mode(false, decoder = false).isCompatible())
    }

    @Test
    fun withNoChoiceOnlyADeviceWithoutADecoderIsCompatible() = runBlocking {
        assertFalse(mode(null, decoder = true).isCompatible())
        assertTrue(mode(null, decoder = false).isCompatible())
    }

    @Test
    fun aDeviceChecksItsDecodersOnce() = runBlocking {
        var checks = 0
        val mode = SoundMode(flowOf(null), {}) { checks++; true }
        repeat(3) { mode.isCompatible() }
        assertEquals(1, checks)
    }

    @Test
    fun choosingWaitsUntilTheQuickAnswerAgrees() = runBlocking {
        val saved = MutableStateFlow<Boolean?>(false)
        val mode = SoundMode(saved, { saved.value = it }, { true })
        mode.loaded(false)

        withTimeout(2_000) { mode.choose(true) }

        assertTrue(mode.compatible.value)
    }

    @Test
    fun lightStreamChosenForWeakNetworkWinsOverThePreloadedHighRate() = runBlocking {
        val mgr = manager(mode(true).loaded(true))
        mgr.seedForTest("42", "high", TrackPreloadManager.StreamQuality("mp3", 320))
        assertEquals("high", mgr.playbackUrl("42", ""))
        assertEquals("light", mgr.playbackUrl("42", "light"))
    }

    @Test
    fun economySelectsLowestFullRateForStreamCacheAndDownload() = runBlocking {
        val economy = MutableStateFlow(true)
        val mode = SoundMode(flowOf(true), {}, economy) { true }
        val mgr = manager(mode)
        withTimeout(2000) { mode.economy.first { it } }
        assertTrue(mgr.getOrFetchUrl("18") != null)
        assertEquals(96, mgr.qualityOf("18")?.bitrateKbps)
        assertEquals(96, mgr.resolveForCache("18")?.quality?.bitrateKbps)
        assertEquals(96, mgr.resolveForDownload("19")?.quality?.bitrateKbps)
        assertEquals(96, mgr.resolveLightStream("20", 192)?.quality?.bitrateKbps)
        assertEquals(3, requested.count { it == "/aac" })
        economy.value = false
        withTimeout(2000) { mode.economy.first { !it } }
        assertTrue(mgr.getResolvedUrl("18") == null)
        assertTrue(mgr.getOrFetchUrl("18") != null)
        assertEquals(192, mgr.qualityOf("18")?.bitrateKbps)
    }

    @Test
    fun compatibleDownloadsTakeOnlyTheOrdinaryStream() = runBlocking {
        val stream = manager(mode(true)).resolveForDownload("1")

        assertNotNull(stream)
        assertEquals("mp3", stream!!.quality.codec)
        assertEquals(192, stream.quality.bitrateKbps)
        assertEquals(listOf("/tracks/1/download-info", "/info"), requested)
    }

    @Test
    fun compatiblePlaybackTakesOnlyTheOrdinaryStream() = runBlocking {
        val manager = manager(mode(true))

        assertNotNull(manager.getOrFetchUrl("2"))

        assertEquals(192, manager.qualityOf("2")?.bitrateKbps)
        assertEquals(listOf("/tracks/2/download-info", "/info"), requested)
    }

    @Test
    fun inCompatibleSoundASavedFlacIsNotACopyToPlay() = runBlocking {
        val downloads = saved("10", "flac:1411")
        val manager = manager(mode(true).loaded(true), downloads)

        assertFalse(manager.hasPlayableCopy("10"))
        assertNull(manager.playableCopy("10"))
        assertNotNull("so the stream is fetched instead", manager.getOrFetchUrl("10"))
    }

    @Test
    fun aSavedMp3PlaysInCompatibleSound() = runBlocking {
        val downloads = saved("11", "mp3:192")
        val manager = manager(mode(true).loaded(true), downloads)

        assertTrue(manager.hasPlayableCopy("11"))
        assertNotNull(manager.playableCopy("11"))
    }

    @Test
    fun aFileFromBeforeQualitiesWereSavedPlaysInCompatibleSound() = runBlocking {
        val downloads = saved("12", null)
        val manager = manager(mode(true).loaded(true), downloads)

        assertTrue(manager.hasPlayableCopy("12"))
    }

    @Test
    fun outsideCompatibleSoundASavedFlacStaysACopy() = runBlocking {
        val downloads = saved("13", "flac:1411")
        val manager = manager(mode(false).loaded(false), downloads)

        assertTrue(manager.hasPlayableCopy("13"))
        assertNotNull(manager.playableCopy("13"))
    }

    private object NoAuth : AuthRepository {
        override val activeAccount = MutableStateFlow<UserAccount?>(null)
        override val allAccounts = MutableStateFlow(emptyList<UserAccount>())
        override val defaultAccountUid = MutableStateFlow<String?>(null)
        override fun getActiveAccount(): UserAccount? = null
        override fun getAllAccounts(): List<UserAccount> = emptyList()
        override fun getToken(): String? = null
        override fun isAuthorized() = flowOf(false)
        override fun getDefaultAccountUid(): String? = null
        override fun saveToken(token: String) = Unit
        override fun clearToken() = Unit
        override fun saveOrUpdateAccount(account: UserAccount) = Unit
        override fun switchAccount(uid: String) = false
        override fun removeAccount(uid: String): UserAccount? = null
        override fun clearAllAccounts() = Unit
        override fun setDefaultAccountUid(uid: String?) = Unit
    }
}
