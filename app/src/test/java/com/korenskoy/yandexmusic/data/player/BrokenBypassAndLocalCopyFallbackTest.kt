package com.korenskoy.yandexmusic.data.player

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.ai.AiMarks
import com.korenskoy.yandexmusic.data.cache.PlaybackStateStore
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.censor.CensorBypassRepository
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.local.LocalMusicRepository
import com.korenskoy.yandexmusic.data.network.NetworkMonitor
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.data.repository.LibraryRepository
import com.korenskoy.yandexmusic.data.repository.RadioRepository
import com.korenskoy.yandexmusic.data.reserve.ProtectedCacheWindow
import com.korenskoy.yandexmusic.data.reserve.RoadReserve
import com.korenskoy.yandexmusic.data.wave.WaveHistoryStore
import com.korenskoy.yandexmusic.data.wave.WaveTuningStore
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import com.korenskoy.yandexmusic.domain.repository.PlaybackFailure
import com.korenskoy.yandexmusic.domain.repository.PlayerRepository
import com.korenskoy.yandexmusic.domain.repository.TrackEndSignal
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BrokenBypassAndLocalCopyFallbackTest {

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }
    private val account = UserAccount(
        uid = "61001",
        login = "driver",
        displayName = "Driver",
        token = "test-token",
        hasPlus = true,
        plusCheckedAt = System.currentTimeMillis()
    )
    private val controllers = mutableListOf<PlaybackController>()
    private val monitors = mutableListOf<NetworkMonitor>()

    private data class PlayCall(val trackId: String, val url: String, val positionMs: Long)

    @Before
    fun setUp() {
        File(context.filesDir, "playback_state.json").delete()
        File(context.filesDir, "tracks").deleteRecursively()
        File(context.cacheDir, "road_reserve").deleteRecursively()
        context.getSharedPreferences("wave_tuning_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("wave_history_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        setNetworkOnline(true)
    }

    @After
    fun tearDown() {
        controllers.forEach { runCatching { it.field<CoroutineScope>("scope").cancel() } }
        controllers.clear()
        monitors.forEach { m ->
            runCatching {
                val f = NetworkMonitor::class.java.getDeclaredField("scope").apply { isAccessible = true }
                (f.get(m) as CoroutineScope).cancel()
            }
        }
        monitors.clear()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun setNetworkOnline(online: Boolean) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadowCm = shadowOf(cm)
        val net = cm.activeNetwork ?: ShadowNetwork.newInstance(202)
        val caps = ShadowNetworkCapabilities.newInstance()
        if (online) {
            shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            shadowCm.setDefaultNetworkActive(true)
        }
        shadowCm.setNetworkCapabilities(net, caps)
        shadowCm.networkCallbacks.toList().forEach { cb ->
            if (online) cb.onAvailable(net) else cb.onLost(net)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private class Harness(
        val controller: PlaybackController,
        val player: RecordingPlayerRepository,
        val preload: TrackPreloadManager,
        val downloads: TrackDownloadManager,
        val bypass: CensorBypassRepository
    )

    private fun createHarness(
        bypassEnabled: Boolean = false,
        bypassIndexJson: String? = null
    ): Harness {
        val interceptor = Interceptor { chain ->
            val url = chain.request().url
            val (code, body) = when {
                url.encodedPath.endsWith("/download-info") -> 200 to """{"result":[
                    {"codec":"mp3","bitrateInKbps":192,"downloadInfoUrl":"https://storage.yandex.example/info"}
                ]}"""
                url.host == "storage.yandex.example" -> 200 to
                    "<download-info><host>s100vla.storage.yandex.net</host><path>/get-mp3/real/track.mp3</path><ts>1</ts><s>s</s></download-info>"
                else -> 404 to """{"error":{"name":"not-found","message":"missing"}}"""
            }
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val api = Retrofit.Builder()
            .baseUrl("https://api.music.yandex.net/")
            .client(client)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(YandexMusicApi::class.java)
        val auth = FakeAuthRepository(account)
        val player = RecordingPlayerRepository()
        val cache = PlaylistCacheManager(context, json)
        val downloads = TrackDownloadManager(context, client, lazyInit = false)
        val soundMode = SoundMode(flowOf(true), {}, { true })
        val monitor = NetworkMonitor(context).also { monitors += it }
        val bypass = CensorBypassRepository(null, null, json, MutableStateFlow(bypassEnabled), null, null).apply {
            if (bypassIndexJson != null) setIndexForTest(CensorBypassRepository.parseIndex(bypassIndexJson, json))
        }
        val preload = TrackPreloadManager(api, downloads, client, auth, soundMode, { monitor.isCurrentlyConnected() }, bypass)
        val radio = RadioRepository(context, auth)
        val stateStore = PlaybackStateStore(context, json)
        val settings = fakeSettings()
        val reserve = RoadReserve(context, client, json)
        val journal = PlaybackJournal(now = { 20_000L })
        val localMusic = LocalMusicRepository(context, { emptyList() }, null, { false }, observe = false)
        val aiMarks = AiMarks({ AiMarks.Answer.Credits(emptyList()) }, null)
        val focusBridge = AudioFocusBridge(context)
        val tuningStore = WaveTuningStore(context)
        val historyStore = WaveHistoryStore(context)
        val protectedWindow = ProtectedCacheWindow()
        val screen = ScreenInteractiveState(context)
        val library = LibraryRepository(api, auth, cache)
        val controller = PlaybackController(
            context, api, auth, player, downloads, preload, cache, radio, stateStore, settings,
            monitor, reserve, journal, localMusic, aiMarks, bypass, focusBridge, tuningStore,
            historyStore, protectedWindow, soundMode, screen, library
        ).also { controllers += it }
        return Harness(controller, player, preload, downloads, bypass)
    }

    private suspend fun awaitUntil(timeoutMs: Long = 3_000L, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return true
            delay(15)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return condition()
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> Any.field(name: String): T =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this) as T

    @Test
    fun disablingOriginalVersionsInvalidatesPreviouslyResolvedAudioAndMirrors() = runBlocking {
        val index = """{"tracks":{"777":"https://huggingface.co/datasets/naloz/YMliberty/resolve/main/tracks/777.mp3"}}"""
        val setup = createHarness(bypassEnabled = true, bypassIndexJson = index)
        assertTrue(awaitUntil { setup.controller.isSessionRestored.value && setup.controller.linkState.value == LinkState.GOOD })
        val old = requireNotNull(setup.preload.getOrFetchUrl("777")) { "Missing response from the local originals index" }
        assertTrue(CensorBypassRepository.isBypassUrl(old))
        val pending = setup.preload.field<Map<*, *>>("inFlightRequests")
        assertTrue("An immediate lookup cannot remain in flight", awaitUntil { pending.isEmpty() })
        (setup.bypass.enabled as MutableStateFlow<Boolean>).value = false
        assertTrue("Disabled original cannot be a warm URL", setup.preload.getResolvedUrl("777") == null)
        assertTrue("Disabled original cannot be a retry mirror", setup.preload.peekNextMirrorUrl("777", emptySet()) == null)
        val fallback = requireNotNull(setup.preload.getOrFetchUrl("777")) { "The old request blocked the ordinary stream" }
        assertFalse(CensorBypassRepository.isBypassUrl(fallback))
        assertTrue(fallback.contains("storage.yandex.net"))
        assertTrue(awaitUntil { pending.isEmpty() })
    }

    @Test
    fun brokenBypassUrlFallsBackToYandexStreamWithoutLoopingIntoBypass() = runBlocking {
        val libertyIndex = """
            {
              "tracks": {
                "777": "https://huggingface.co/datasets/naloz/YMliberty/resolve/main/tracks/777.mp3"
              }
            }
        """.trimIndent()
        val h = createHarness(bypassEnabled = true, bypassIndexJson = libertyIndex)
        assertTrue(awaitUntil { h.controller.isSessionRestored.value && h.controller.linkState.value == LinkState.GOOD })

        // Preload cached the bypass URL before playback started (the real-world trap).
        val preloaded = h.preload.getOrFetchUrl("777")
        assertTrue("Preloaded URL should initially be bypass URL", preloaded != null && CensorBypassRepository.isBypassUrl(preloaded))

        val track = TrackDetailsDto(id = JsonPrimitive("777"), title = "What's Left of Me")
        h.controller.playTrack("777", listOf(track), chosen = true)
        assertTrue(awaitUntil { h.player.playCalls.size == 1 })
        assertTrue(
            "Initial playback tries bypass URL",
            CensorBypassRepository.isBypassUrl(h.player.playCalls[0].url)
        )

        // Bypass mirror fails at 00:00 -> controller must fall back to real Yandex stream, NOT loop back into bypass.
        h.player.playbackErrorEvent.tryEmit(PlaybackFailure("777", 0L, "ERROR_CODE_IO_BAD_HTTP_STATUS", "huggingface.co"))
        assertTrue(
            "Expected fallback play call with real Yandex URL, got: ${h.player.playCalls}",
            awaitUntil {
                h.player.playCalls.size >= 2 &&
                    !CensorBypassRepository.isBypassUrl(h.player.playCalls.last().url) &&
                    h.player.playCalls.last().url.contains("storage.yandex.net")
            }
        )
    }

    @Test
    fun corruptedDownloadedFileOnlineFallsBackToOnlineStreamInsteadOfDyingAtZero() = runBlocking {
        val dir = File(context.filesDir, "tracks").apply { mkdirs() }
        File(dir, "888.mp3").writeBytes(ByteArray(32) { 0x00 })
        val h = createHarness(bypassEnabled = false)
        assertTrue(awaitUntil { h.controller.isSessionRestored.value && h.controller.linkState.value == LinkState.GOOD })
        assertTrue("Track 888 starts with local downloaded copy", h.preload.hasPlayableCopy("888"))

        val track = TrackDetailsDto(id = JsonPrimitive("888"), title = "Corrupted Local")
        h.controller.playTrack("888", listOf(track), chosen = true)
        assertTrue(awaitUntil { h.player.playCalls.size == 1 })
        assertTrue("First attempt plays local copy", h.player.playCalls[0].url.isEmpty())

        // Local file fails to parse/decode at 00:00 while online -> must fall back to online stream!
        h.player.playbackErrorEvent.tryEmit(PlaybackFailure("888", 0L, "ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED"))
        assertTrue(
            "Expected fallback to online Yandex stream URL, got: ${h.player.playCalls}",
            awaitUntil {
                h.player.playCalls.size >= 2 &&
                    h.player.playCalls.last().url.contains("storage.yandex.net")
            }
        )
        assertFalse("Broken local copy must be excluded from playable copy checks", h.preload.hasPlayableCopy("888"))
        assertTrue("Broken local copy must also be excluded from playableUri (used by PlayerRepositoryImpl)", h.preload.playableUri("888") == null)
        assertTrue("Broken local copy must also be excluded from playableCopy", h.preload.playableCopy("888") == null)
    }

    @Test
    fun preloadManagerAllowBypassFalseSkipsCachedAndLiveBypassUrl() = runBlocking {
        val libertyIndex = """
            {
              "tracks": {
                "777": "https://huggingface.co/datasets/naloz/YMliberty/resolve/main/tracks/777.mp3"
              }
            }
        """.trimIndent()
        val h = createHarness(bypassEnabled = true, bypassIndexJson = libertyIndex)
        assertTrue(awaitUntil { h.controller.isSessionRestored.value })

        val cachedBypass = h.preload.getOrFetchUrl("777")
        assertTrue("Default getOrFetchUrl uses bypass when enabled", cachedBypass != null && CensorBypassRepository.isBypassUrl(cachedBypass))

        val directYandex = h.preload.getOrFetchUrl("777", allowBypass = false)
        assertTrue("allowBypass=false must resolve real Yandex URL even if bypass was cached", directYandex != null && !CensorBypassRepository.isBypassUrl(directYandex))
        assertTrue("Expected Yandex CDN URL, got $directYandex", directYandex!!.contains("storage.yandex.net"))
    }

    @Test
    fun corruptedDownloadedFileOfflineKeepsNormalOfflineRecovery() = runBlocking {
        setNetworkOnline(false)
        val dir = File(context.filesDir, "tracks").apply { mkdirs() }
        File(dir, "889.mp3").writeBytes(ByteArray(32) { 0x00 })
        val h = createHarness(bypassEnabled = false)
        assertTrue(awaitUntil { h.controller.isSessionRestored.value && h.controller.linkState.value == LinkState.NONE })

        val track = TrackDetailsDto(id = JsonPrimitive("889"), title = "Offline Local")
        h.controller.playTrack("889", listOf(track), chosen = true)
        assertTrue(awaitUntil { h.player.playCalls.size == 1 })

        h.player.playbackErrorEvent.tryEmit(PlaybackFailure("889", 0L, "ERROR_CODE_IO_UNSPECIFIED"))
        delay(100)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Offline failure must not try to stream online", h.player.playCalls.none { it.url.contains("storage.yandex.net") })
        assertTrue("Offline failure must not mark local copy broken", h.preload.hasPlayableCopy("889"))
    }

    @Test
    fun brokenLocalCopyClearsWhenExplicitlyClearedOrTrackRemoved() = runBlocking {
        val dir = File(context.filesDir, "tracks").apply { mkdirs() }
        File(dir, "890.mp3").writeBytes(ByteArray(32) { 0x01 })
        val h = createHarness(bypassEnabled = false)
        assertTrue(awaitUntil { h.controller.isSessionRestored.value })
        assertTrue(h.preload.hasPlayableCopy("890"))

        h.preload.markLocalCopyBroken("890")
        assertFalse(h.preload.hasPlayableCopy("890"))

        h.preload.clearBrokenLocalCopy("890")
        assertTrue(h.preload.hasPlayableCopy("890"))

        h.preload.markLocalCopyBroken("890")
        assertFalse(h.preload.hasPlayableCopy("890"))
        h.downloads.removeTrack("890")
        assertFalse(h.preload.hasPlayableCopy("890"))

        // Re-adding the file after removal must become playable again (stale broken flag cleared on removal).
        File(dir, "890.mp3").writeBytes(ByteArray(32) { 0x02 })
        h.downloads.refresh()
        assertTrue(h.preload.hasPlayableCopy("890"))
    }

    private fun fakeSettings(): SettingsRepository = Proxy.newProxyInstance(
        SettingsRepository::class.java.classLoader,
        arrayOf(SettingsRepository::class.java)
    ) { _, method, _ ->
        when (method.name) {
            "getCrossfadeSeconds" -> MutableStateFlow(0)
            "getPreferredGenres" -> MutableStateFlow(emptySet<String>())
            "getShufflePinned", "getNormalizeVolume", "getSkipExplicit", "getSkipAi", "getSmoothPlayback" -> MutableStateFlow(false)
            "getRoadReserveMb" -> MutableStateFlow(0)
            "toString" -> "FakeSettings"
            "hashCode" -> 0
            "equals" -> false
            else -> if (Flow::class.java.isAssignableFrom(method.returnType)) MutableStateFlow<Any?>(null) else Unit
        }
    } as SettingsRepository

    private class FakeAuthRepository(initial: UserAccount) : AuthRepository {
        private val active = MutableStateFlow<UserAccount?>(initial)
        override fun getToken(): String? = active.value?.token
        override fun saveToken(token: String) = Unit
        override fun isAuthorized(): Flow<Boolean> = MutableStateFlow(active.value != null)
        override fun clearToken() { active.value = null }
        override fun getActiveAccount(): UserAccount? = active.value
        override fun getAllAccounts(): List<UserAccount> = listOfNotNull(active.value)
        override fun saveOrUpdateAccount(account: UserAccount) { active.value = account }
        override fun switchAccount(uid: String): Boolean = true
        override fun removeAccount(uid: String): UserAccount? = null
        override fun clearAllAccounts() { active.value = null }
        override val activeAccount: StateFlow<UserAccount?> = active
        override val allAccounts: StateFlow<List<UserAccount>> = MutableStateFlow(listOf(initial))
        override val defaultAccountUid: StateFlow<String?> = MutableStateFlow(initial.uid)
        override fun getDefaultAccountUid(): String? = active.value?.uid
        override fun setDefaultAccountUid(uid: String?) = Unit
    }

    private class RecordingPlayerRepository : PlayerRepository {
        val playCalls = CopyOnWriteArrayList<PlayCall>()
        override val currentTrackId = MutableStateFlow<String?>(null)
        override val isPlaying = MutableStateFlow(false)
        override val isBuffering = MutableStateFlow(false)
        override val soundingTrackId = MutableStateFlow<String?>(null)
        override val progress = MutableStateFlow(0L)
        override val trackEndedEvent = MutableSharedFlow<TrackEndSignal>(extraBufferCapacity = 4)
        override val prepareNextTrackEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        override val skipNextEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        override val skipPrevEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        override val playbackErrorEvent = MutableSharedFlow<PlaybackFailure>(extraBufferCapacity = 4)
        override var onSessionPlayerChanged: ((ExoPlayer) -> Unit)? = null
        override val activePlayerState: StateFlow<ExoPlayer> = MutableStateFlow(unimplemented())
        override fun playTrack(trackId: String, url: String, title: String?, artist: String?, coverUrl: String?, crossfade: Boolean, startPositionMs: Long, albumTitle: String?) {
            playCalls += PlayCall(trackId, url, startPositionMs)
            currentTrackId.value = trackId
            isPlaying.value = true
            progress.value = startPositionMs
        }
        override fun prepareNextTrack(trackId: String, url: String, title: String?, artist: String?, coverUrl: String?, albumTitle: String?) = Unit
        override fun setTrackGains(gains: Map<String, Float>) = Unit
        override fun dropStandby() = Unit
        override fun pause() { isPlaying.value = false }
        override fun fadeOutAndPause(durationMs: Long) { isPlaying.value = false }
        override fun resume(): Boolean = currentTrackId.value != null
        override fun seekTo(position: Long) { progress.value = position }
        override fun setDucked(ducked: Boolean) = Unit
        override fun setCrossfadeDuration(durationMs: Long) = Unit
        override fun triggerSkipNext() { skipNextEvent.tryEmit(Unit) }
        override fun triggerSkipPrev() { skipPrevEvent.tryEmit(Unit) }
        override fun stop() { isPlaying.value = false; currentTrackId.value = null; soundingTrackId.value = null }
        override fun release() = Unit
        override fun getPlayer(): Player = unimplemented()
    }

    companion object {
        private inline fun <reified T> unimplemented(): T = Proxy.newProxyInstance(
            T::class.java.classLoader,
            arrayOf(T::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "toString" -> "Unimplemented(${T::class.java.simpleName})"
                "hashCode" -> 0
                "equals" -> false
                else -> throw UnsupportedOperationException("${T::class.java.simpleName}.${method.name}")
            }
        } as T
    }
}
