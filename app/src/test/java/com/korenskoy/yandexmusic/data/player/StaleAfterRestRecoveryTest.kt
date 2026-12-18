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
import com.korenskoy.yandexmusic.data.reserve.ReserveEntry
import com.korenskoy.yandexmusic.data.reserve.RoadReserve
import com.korenskoy.yandexmusic.data.wave.WaveHistoryStore
import com.korenskoy.yandexmusic.data.wave.WaveTuningStore
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import com.korenskoy.yandexmusic.domain.repository.PlaybackFailure
import com.korenskoy.yandexmusic.domain.repository.PlayerRepository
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
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class StaleAfterRestRecoveryTest {

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }
    private val client = OkHttpClient.Builder().build()
    private val account = UserAccount(
        uid = "51001",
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
        val net = cm.activeNetwork ?: ShadowNetwork.newInstance(101)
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
        val reserve: RoadReserve,
        val journal: PlaybackJournal,
        val resolveCalls: AtomicInteger
    )

    private fun createHarness(): Harness {
        val resolveCalls = AtomicInteger(0)
        val api = Proxy.newProxyInstance(
            YandexMusicApi::class.java.classLoader,
            arrayOf(YandexMusicApi::class.java)
        ) { _, method, _ ->
            if ((method.name.contains("DownloadInfo") || method.name.contains("FileInfo")) &&
                method.parameterTypes.lastOrNull() == Continuation::class.java
            ) {
                resolveCalls.incrementAndGet()
                return@newProxyInstance COROUTINE_SUSPENDED
            }
            when (method.name) {
                "toString" -> "FakeApi"
                "hashCode" -> 0
                "equals" -> false
                else -> if (method.parameterTypes.lastOrNull() == Continuation::class.java) {
                    COROUTINE_SUSPENDED
                } else {
                    null
                }
            }
        } as YandexMusicApi
        val auth = FakeAuthRepository(account)
        val player = RecordingPlayerRepository()
        val cache = PlaylistCacheManager(context, json)
        val downloads = TrackDownloadManager(context, client, lazyInit = false)
        val soundMode = SoundMode(flowOf(false), {}, { true })
        val monitor = NetworkMonitor(context).also { monitors += it }
        val bypass = CensorBypassRepository(null, null, json, MutableStateFlow(false), null, null)
        val preload = TrackPreloadManager(api, downloads, client, auth, soundMode, { monitor.isCurrentlyConnected() }, bypass)
        val radio = RadioRepository(context, auth)
        val stateStore = PlaybackStateStore(context, json)
        val settings = fakeSettings()
        val reserve = RoadReserve(context, client, json)
        val journal = PlaybackJournal(now = { 10_000L })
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
        return Harness(controller, player, preload, reserve, journal, resolveCalls)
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

    private fun Any.setField(name: String, value: Any?) {
        javaClass.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
    }

    private fun setCurrentQueue(controller: PlaybackController, queue: List<TrackDetailsDto>, current: TrackDetailsDto) {
        controller.field<MutableStateFlow<List<TrackDetailsDto>>>("_currentPlaylist").value = queue
        controller.field<MutableStateFlow<TrackDetailsDto?>>("_currentTrack").value = current
    }

    private fun seedReserveCopy(reserve: RoadReserve, track: TrackDetailsDto): File {
        val place = reserve.field<Any>("place")
        val fileFor = RoadReserve::class.java.declaredMethods.first { it.name == "fileFor" && it.parameterCount == 2 }
            .apply { isAccessible = true }
        val file = fileFor.invoke(reserve, track.idString, place) as File
        file.parentFile?.mkdirs()
        file.writeBytes(ByteArray(64) { 7 })
        val entry = ReserveEntry(track, file.length(), "mp3", 192, System.currentTimeMillis())
        reserve.field<MutableStateFlow<Map<String, ReserveEntry>>>("_entries").value = mapOf(track.idString to entry)
        assertNotNull(reserve.fileOf(track.idString))
        return file
    }

    @Test
    fun localTrackIsReopenedInsteadOfSkipped() = runBlocking {
        val h = createHarness()
        assertTrue(awaitUntil { h.controller.isSessionRestored.value })
        val local1 = TrackDetailsDto(id = JsonPrimitive("local_1"), title = "Local 1", localUri = "file:///local_1.mp3")
        val local2 = TrackDetailsDto(id = JsonPrimitive("local_2"), title = "Local 2", localUri = "file:///local_2.mp3")
        setCurrentQueue(h.controller, listOf(local1, local2), local1)

        h.player.playbackErrorEvent.tryEmit(PlaybackFailure("local_1", 23_000L, PlaybackController.STALE_AFTER_REST))
        assertTrue(awaitUntil { h.player.playCalls.any { it.trackId == "local_1" && it.positionMs == 23_000L } })

        assertEquals("local_1", h.controller.currentTrack.value?.idString)
        assertEquals(0, h.controller.field<Int>("consecutiveFailedTracks"))
        assertTrue(h.journal.state.value.events.none { it.kind == PlaybackJournal.Kind.ERROR })
    }

    @Test
    fun reserveCopyIsReopenedWithoutDeletingFromReserve() = runBlocking {
        val h = createHarness()
        assertTrue(awaitUntil { h.controller.isSessionRestored.value })
        val track = TrackDetailsDto(id = JsonPrimitive("res_1"), title = "Cached")
        val next = TrackDetailsDto(id = JsonPrimitive("res_2"), title = "Next")
        val file = seedReserveCopy(h.reserve, track)
        setCurrentQueue(h.controller, listOf(track, next), track)
        h.controller.setField("playingCopyId", "res_1")

        h.player.playbackErrorEvent.tryEmit(PlaybackFailure("res_1", 17_000L, PlaybackController.STALE_AFTER_REST))
        assertTrue(awaitUntil { h.player.playCalls.any { it.trackId == "res_1" && it.positionMs == 17_000L } })

        assertTrue("Healthy reserve copy must remain in reserve", h.reserve.has("res_1"))
        assertTrue("Reserve file must stay on disk", file.isFile)
        assertEquals("res_1", h.controller.currentTrack.value?.idString)
        assertTrue(h.journal.state.value.events.none { it.kind == PlaybackJournal.Kind.ERROR })
    }

    @Test
    fun onlineStreamEvictsUrlAndReResolvesWithoutDegradingOrLoggingError() = runBlocking {
        val h = createHarness()
        assertTrue(awaitUntil { h.controller.isSessionRestored.value && h.controller.linkState.value == LinkState.GOOD })
        val track = TrackDetailsDto(id = JsonPrimitive("online_1"), title = "Lossless")
        h.preload.selectMirrorUrl("online_1", "https://cdn.example/expired.flac")
        assertNotNull(h.preload.getResolvedUrl("online_1"))
        setCurrentQueue(h.controller, listOf(track), track)

        h.player.playbackErrorEvent.tryEmit(PlaybackFailure("online_1", 41_000L, PlaybackController.STALE_AFTER_REST, "cdn.example"))
        assertTrue(awaitUntil { h.preload.getResolvedUrl("online_1") == null && h.resolveCalls.get() > 0 })

        assertTrue(h.controller.field<Map<String, *>>("failedStreamUrls").isEmpty())
        assertTrue(h.controller.field<Set<*>>("degradedToHqIds").isEmpty())
        assertTrue(h.controller.field<Set<*>>("degradedToLightIds").isEmpty())
        assertTrue(h.controller.field<Map<String, *>>("failedBypassUrls").isEmpty())
        assertTrue(h.controller.field<Set<*>>("failedBypassTrackIds").isEmpty())
        assertNull(h.controller.field<String?>("retriedTrackId"))
        assertEquals("online_1", h.controller.currentTrack.value?.idString)
        assertTrue(h.journal.state.value.events.none { it.kind == PlaybackJournal.Kind.ERROR })
    }

    @Test
    fun offlineStreamWithoutLocalCopyDoesNotSkipOrLogError() = runBlocking {
        setNetworkOnline(false)
        val h = createHarness()
        assertTrue(awaitUntil { h.controller.isSessionRestored.value && h.controller.linkState.value == LinkState.NONE })
        val track = TrackDetailsDto(id = JsonPrimitive("off_1"), title = "Online Only")
        val nextLocal = TrackDetailsDto(id = JsonPrimitive("local_next"), title = "Local", localUri = "file:///next.mp3")
        setCurrentQueue(h.controller, listOf(track, nextLocal), track)

        h.player.playbackErrorEvent.tryEmit(PlaybackFailure("off_1", 12_000L, PlaybackController.STALE_AFTER_REST))
        delay(80)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("off_1", h.controller.currentTrack.value?.idString)
        assertTrue(h.player.playCalls.isEmpty())
        assertTrue(h.journal.state.value.events.none { it.kind == PlaybackJournal.Kind.ERROR })
    }

    @Test
    fun radioReopensImmediatelyWithoutDelayOrError() = runBlocking {
        val h = createHarness()
        assertTrue(awaitUntil { h.controller.isSessionRestored.value && h.controller.linkState.value == LinkState.GOOD })
        val radioTrack = TrackDetailsDto(id = JsonPrimitive("radio_detskoe_radio"), title = "Detskoe Radio", isRadio = true)
        setCurrentQueue(h.controller, listOf(radioTrack), radioTrack)

        h.player.playbackErrorEvent.tryEmit(PlaybackFailure("radio_detskoe_radio", 5_000L, PlaybackController.STALE_AFTER_REST))
        assertTrue(awaitUntil { h.player.playCalls.any { it.trackId == "radio_detskoe_radio" && it.positionMs == 0L } })

        assertEquals(0, h.controller.field<Int>("radioRetryCount"))
        assertTrue(h.journal.state.value.events.none { it.kind == PlaybackJournal.Kind.ERROR })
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
        override val trackEndedEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        override val prepareNextTrackEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        override val skipNextEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        override val skipPrevEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        override val playbackErrorEvent = MutableSharedFlow<PlaybackFailure>(extraBufferCapacity = 4)
        override val activePlayerState: StateFlow<ExoPlayer> = MutableStateFlow(unimplemented())
        override fun playTrack(trackId: String, url: String, title: String?, artist: String?, coverUrl: String?, crossfade: Boolean, startPositionMs: Long, albumTitle: String?) {
            playCalls += PlayCall(trackId, url, startPositionMs)
            currentTrackId.value = trackId
            isPlaying.value = true
            soundingTrackId.value = trackId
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
