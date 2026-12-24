package com.korenskoy.yandexmusic.data.player

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.ai.AiMarks
import com.korenskoy.yandexmusic.data.cache.PlaybackSnapshot
import com.korenskoy.yandexmusic.data.cache.PlaybackStateStore
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.censor.CensorBypassRepository
import com.korenskoy.yandexmusic.data.dto.ResponseWrapper
import com.korenskoy.yandexmusic.data.dto.RotorSequenceItemDto
import com.korenskoy.yandexmusic.data.dto.RotorSessionNewRequest
import com.korenskoy.yandexmusic.data.dto.RotorSessionResponseDto
import com.korenskoy.yandexmusic.data.dto.RotorSettingsDto
import com.korenskoy.yandexmusic.data.dto.RotorStationInfoDto
import com.korenskoy.yandexmusic.data.dto.RotorStationTracksResponseDto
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
import com.korenskoy.yandexmusic.domain.model.WaveDiversity
import com.korenskoy.yandexmusic.domain.model.WaveLanguage
import com.korenskoy.yandexmusic.domain.model.WaveMood
import com.korenskoy.yandexmusic.domain.model.WaveStyle
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import com.korenskoy.yandexmusic.domain.repository.PlaybackFailure
import com.korenskoy.yandexmusic.domain.repository.PlayerRepository
import com.korenskoy.yandexmusic.domain.repository.TrackEndSignal
import com.korenskoy.yandexmusic.data.repository.TrackEndGate
import com.korenskoy.yandexmusic.domain.model.RepeatMode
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TrackWavePersistenceTest {

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }
    private val client = OkHttpClient.Builder().build()
    private val account = UserAccount(
        uid = "42001",
        login = "driver",
        displayName = "Driver",
        token = "test-token",
        hasPlus = true,
        plusCheckedAt = System.currentTimeMillis()
    )
    private val controllers = mutableListOf<PlaybackController>()
    private val monitors = mutableListOf<NetworkMonitor>()

    @Before
    fun setUp() {
        File(context.filesDir, "playback_state.json").delete()
        File(context.filesDir, "playback_state.json.tmp").delete()
        File(context.filesDir, "tracks").deleteRecursively()
        context.getSharedPreferences("wave_tuning_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("wave_history_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        setNetworkOnline(true)
    }

    @After
    fun tearDown() {
        for (c in controllers) {
            runCatching { c.controllerScope().cancel() }
        }
        controllers.clear()
        for (m in monitors) {
            runCatching {
                val f = NetworkMonitor::class.java.getDeclaredField("scope").apply { isAccessible = true }
                (f.get(m) as CoroutineScope).cancel()
            }
        }
        monitors.clear()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun pausedSeeksRestoreLatestPositionOfSecondOccurrence() = runBlocking {
        setNetworkOnline(false)
        val queue = listOf("101", "102", "101").map { track(it).copy(localUri = "file:///$it.wav", durationMs = 180_000) }
        val store = PlaybackStateStore(context, json)
        store.save(PlaybackSnapshot(account.folderName, PlaylistSource.DEVICE.name, queue, "101", 22_000L, currentIndex = 2))
        val first = createController()
        assertTrue(awaitUntil { first.isSessionRestored.value && first.progress.value == 22_000L })
        listOf(112_000L, 3_000L, 137_000L).forEach { first.seekTo(it) }
        assertTrue(awaitUntil { store.load()?.positionMs == 137_000L })
        first.controllerScope().cancel()
        val restored = createController()
        assertTrue(awaitUntil { restored.isSessionRestored.value && restored.progress.value == 137_000L })
        assertEquals(2, restored.currentIndex.value)
    }

    @Test
    fun finiteQueueResumesOfflineBeyondTheOldWindow() = runBlocking {
        setNetworkOnline(false)
        val queue = (1..260).map { track("$it").copy(localUri = "file:///$it.wav") }
        val first = createController()
        assertTrue(awaitUntil { first.isSessionRestored.value })
        first.playTrack("6", queue, PlaylistSource.DEVICE, startPositionMs = 88_677)
        val store = PlaybackStateStore(context, json)
        assertTrue(awaitUntil { store.load()?.currentTrackId == "6" })
        first.controllerScope().cancel()
        val second = createController()
        assertTrue(awaitUntil { second.isSessionRestored.value })
        assertEquals(260, second.currentPlaylist.value.size)
        assertEquals(5, second.currentIndex.value)
        assertEquals(255, second.currentPlaylist.value.size - second.currentIndex.value)
        assertEquals(queue, second.currentPlaylist.value)
        assertTrue(awaitUntil { second.progress.value == 88_677L })
        second.playNext()
        assertTrue(awaitUntil { second.currentTrack.value?.idString == "7" })
        setNetworkOnline(true)
        assertEquals(queue, second.currentPlaylist.value)
    }

    @Test
    fun duplicateEntryKeepsItsOwnIndexAcrossRestartAndNext() = runBlocking {
        val list = (0 until 260).map {
            val id = if (it == 5 || it == 205) "repeated" else it.toString()
            track(id).copy(title = "Part $it", localUri = "file:///$it.wav")
        }
        val first = createController()
        assertTrue(awaitUntil { first.isSessionRestored.value })
        first.playTrack("204", list, PlaylistSource.DEVICE)
        first.playNext()
        val store = PlaybackStateStore(context, json)
        assertTrue(awaitUntil { store.load()?.resolveIndex() == 205 })
        first.controllerScope().cancel()
        val second = createController()
        assertTrue(awaitUntil { second.isSessionRestored.value })
        assertEquals(205, second.currentIndex.value)
        assertEquals("Part 205", second.currentTrack.value?.title)
        second.playNext()
        assertEquals("206", second.currentTrack.value?.idString)
        second.playPrev()
        assertEquals(205, second.currentIndex.value)
    }

    @Test
    fun shuffledQueueKeepsEveryCopyAndRestoresOriginalOrder() = runBlocking {
        val list = (0 until 260).map {
            val id = if (it == 5 || it == 205) "repeated" else it.toString()
            track(id).copy(localUri = "file:///$id.wav")
        }
        val first = createController()
        assertTrue(awaitUntil { first.isSessionRestored.value })
        first.playTrack("repeated", list, PlaylistSource.DEVICE)
        first.toggleShuffle()
        val shuffled = first.currentPlaylist.value
        assertEquals(260, shuffled.size)
        val store = PlaybackStateStore(context, json)
        assertTrue(awaitUntil { store.load()?.shuffled == true })
        first.controllerScope().cancel()
        val second = createController()
        assertTrue(awaitUntil { second.isSessionRestored.value })
        assertEquals(shuffled, second.currentPlaylist.value)
        second.toggleShuffle()
        assertEquals(list, second.currentPlaylist.value)
        assertEquals(5, second.currentIndex.value)
    }

    @Test
    fun lastTrackWaitsForNaturalEndAndPausesOnce() = runBlocking {
        val player = FakePlayerRepository()
        val controller = createController(player = player)
        assertTrue(awaitUntil { controller.isSessionRestored.value })
        controller.playTrack("900", listOf(track("900").copy(localUri = "file:///900.wav")), PlaylistSource.SEARCH)
        assertTrue(awaitUntil { player.isPlaying.value })
        val gate = TrackEndGate()
        val stale = gate.offer("900", 2900) { true }
        gate.reset()
        player.trackEndedEvent.emit(gate.offer("900", 2500) { true })
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(player.isPlaying.value && !gate.handled)
        player.trackEndedEvent.emit(stale)
        player.trackEndedEvent.emit(gate.offer("900", 0) { true })
        player.trackEndedEvent.emit(gate.offer("900", 0) { true })
        assertTrue(awaitUntil { !player.isPlaying.value })
        assertEquals(1, player.pauses)
        assertTrue(gate.handled)
    }

    @Test
    fun switchingFromOffToAllWhileWaitingAllowsCrossfadeToFirstTrack() = runBlocking {
        val player = FakePlayerRepository()
        val controller = createController(player = player)
        assertTrue(awaitUntil { controller.isSessionRestored.value })
        val songs = listOf("901", "902").map { track(it).copy(localUri = "file:///$it.wav") }
        controller.playTrack("902", songs, PlaylistSource.SEARCH)
        assertTrue(awaitUntil { player.currentTrackId.value == "902" })
        val gate = TrackEndGate()
        player.trackEndedEvent.emit(gate.offer("902", 2900) { true })
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(!gate.handled && player.isPlaying.value)
        controller.setRepeatMode(RepeatMode.ALL)
        player.trackEndedEvent.emit(gate.offer("902", 2100) { true })
        assertTrue(awaitUntil { player.currentTrackId.value == "901" })
        assertTrue(gate.handled && player.isPlaying.value)
    }

    @Test
    fun sleepTimerConsumesOnlyRemainingTimeAndNeverAdvances() = runBlocking {
        val player = FakePlayerRepository()
        val controller = createController(player = player)
        assertTrue(awaitUntil { controller.isSessionRestored.value })
        val songs = listOf("903", "904").map { track(it).copy(localUri = "file:///$it.wav") }
        controller.playTrack("903", songs, PlaylistSource.SEARCH)
        assertTrue(awaitUntil { player.isPlaying.value })
        controller.setSleepAtEndOfTrack()
        val gate = TrackEndGate()
        player.trackEndedEvent.emit(gate.offer("903", 812) { true })
        assertTrue(awaitUntil { player.fadeMs != null })
        assertEquals(812L, player.fadeMs)
        player.trackEndedEvent.emit(gate.offer("903", 0) { true })
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("903", player.currentTrackId.value)
    }

    private fun track(id: String) = TrackDetailsDto(id = JsonPrimitive(id), title = "Track $id")

    private fun writeDownloadedTrack(id: String) {
        val dir = File(context.filesDir, "tracks").apply { mkdirs() }
        File(dir, "$id.mp3").writeBytes(ByteArray(32) { 1 })
    }

    private fun setNetworkOnline(online: Boolean): Network {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadowCm = shadowOf(cm)
        val net = cm.activeNetwork ?: ShadowNetwork.newInstance(100)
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
        val hasNet = cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        assertEquals("setNetworkOnline($online) activeNetwork=${cm.activeNetwork}", online, hasNet)
        return net
    }

    private fun createController(
        api: YandexMusicApi = FakeApi(),
        player: FakePlayerRepository = FakePlayerRepository(),
        auth: FakeAuthRepository = FakeAuthRepository(account),
        tuningStore: WaveTuningStore = WaveTuningStore(context)
    ): PlaybackController {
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
        val historyStore = WaveHistoryStore(context)
        val protectedWindow = ProtectedCacheWindow()
        val screen = ScreenInteractiveState(context)
        val library = LibraryRepository(api, auth, cache)
        return PlaybackController(
            context = context,
            api = api,
            authRepository = auth,
            playerRepository = player,
            downloadManager = downloads,
            preloadManager = preload,
            cacheManager = cache,
            radioRepository = radio,
            stateStore = stateStore,
            settingsRepository = settings,
            networkMonitor = monitor,
            reserve = reserve,
            journal = journal,
            localMusic = localMusic,
            aiMarks = aiMarks,
            censorBypass = bypass,
            audioFocusBridge = focusBridge,
            waveTuningStore = tuningStore,
            waveHistoryStore = historyStore,
            protectedWindow = protectedWindow,
            soundMode = soundMode,
            screenInteractive = screen,
            libraryRepository = library
        ).also { controllers += it }
    }

    private fun PlaybackController.controllerScope(): CoroutineScope {
        val f = PlaybackController::class.java.getDeclaredField("scope").apply { isAccessible = true }
        return f.get(this) as CoroutineScope
    }

    private fun PlaybackController.waveQueue(): WaveQueue {
        val f = PlaybackController::class.java.getDeclaredField("wave").apply { isAccessible = true }
        return f.get(this) as WaveQueue
    }

    private fun PlaybackController.diag(): String {
        val rp = PlaybackController::class.java.getDeclaredField("returnPoint").apply { isAccessible = true }.get(this)
        val nm = PlaybackController::class.java.getDeclaredField("networkMonitor").apply { isAccessible = true }.get(this) as NetworkMonitor
        val w = waveQueue()
        return "src=${currentSource.value} track=${currentTrack.value?.idString} seed=${waveSeed.value?.idString} " +
            "station=${w.station} tracks=${w.tracks.value.map { it.idString }} firstUnplayed=${w.firstUnplayed()?.idString} " +
            "rp=${rp != null} conn=${nm.isCurrentlyConnected()} flow=${nm.isConnectedFlow.value} link=${linkState.value}"
    }

    private suspend fun awaitUntil(timeoutMs: Long = 5_000L, condition: suspend () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return true
            delay(15)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return condition()
    }

    @Test
    fun startTrackWavePersistsSeedStationAndTuningAcrossFreshController() = runBlocking {
        val seed = track("101")
        writeDownloadedTrack("101")
        val myWaveTuning = WaveTuning(diversity = WaveDiversity.FAVORITE, mood = WaveMood.ACTIVE)
        val trackTuning = WaveTuning(
            diversity = WaveDiversity.DISCOVER,
            mood = WaveMood.CALM,
            language = WaveLanguage.RUSSIAN,
            style = WaveStyle.INDIE
        )
        WaveTuningStore(context).save(account.uid, myWaveTuning)

        val api = FakeApi(sessionTracks = listOf(track("102"), track("103")))
        val first = createController(api = api)
        assertTrue(awaitUntil { first.isSessionRestored.value })

        first.startTrackWave(seed)
        assertTrue(awaitUntil { first.waveSeed.value?.idString == "101" && first.waveQueue().station == "track:101" })

        first.setWaveTuning(trackTuning)
        assertTrue(awaitUntil { WaveTuningStore(context).load("${account.uid}__track_101") == trackTuning })

        first.persistNow()
        val stateStore = PlaybackStateStore(context, json)
        assertTrue(awaitUntil { stateStore.load()?.waveSeed?.idString == "101" })

        val second = createController(api = api)
        assertTrue(awaitUntil { second.isSessionRestored.value })

        assertEquals("101", second.waveSeed.value?.idString)
        assertEquals("track:101", second.waveQueue().station)
        assertEquals(trackTuning, second.waveTuning.value)
        assertEquals(myWaveTuning, WaveTuningStore(context).load(account.uid))
    }

    @Test
    fun loadWaveTuningForTrackWaveIsNotBlockedByMyWaveTuning() = runBlocking {
        val seed = track("301")
        writeDownloadedTrack("301")
        WaveTuningStore(context).save(account.uid, WaveTuning(diversity = WaveDiversity.POPULAR))
        val api = FakeApi(
            stationInfo = mapOf(
                "track:301" to RotorSettingsDto(diversity = "discover", moodEnergy = "sad", language = "russian")
            )
        )
        val controller = createController(api = api)
        assertTrue(awaitUntil { controller.isSessionRestored.value })

        controller.startTrackWave(seed)
        val expected = WaveTuning(diversity = WaveDiversity.DISCOVER, mood = WaveMood.SAD, language = WaveLanguage.RUSSIAN)
        assertTrue(
            "expected track wave tuning $expected, got ${controller.waveTuning.value}",
            awaitUntil { controller.waveTuning.value == expected }
        )
        assertTrue(
            "expected persisted track wave tuning $expected",
            awaitUntil { WaveTuningStore(context).load("${account.uid}__track_301") == expected }
        )
    }

    @Test
    fun coldStartOfflineFallsBackToOfflineMixAndReturnsToTrackWaveWhenOnline() = runBlocking {
        val seed = track("201")
        val next = track("202")
        val offlineTrack = track("900")
        writeDownloadedTrack("900")

        val stateStore = PlaybackStateStore(context, json)
        stateStore.save(
            PlaybackSnapshot(
                userFolder = account.folderName,
                source = PlaylistSource.VIBE.name,
                queue = listOf(seed, next),
                currentTrackId = seed.idString,
                positionMs = 15_000L,
                waveSeed = seed
            )
        )

        setNetworkOnline(false)
        val api = FakeApi(sessionTracks = listOf(track("203")))
        val controller = createController(api = api)
        assertTrue(awaitUntil { controller.isSessionRestored.value })
        assertTrue(awaitUntil { controller.linkState.value == LinkState.NONE })
        assertEquals("201", controller.waveSeed.value?.idString)
        assertEquals("track:201", controller.waveQueue().station)

        controller.updateLibrary(listOf(offlineTrack))
        controller.play()
        assertTrue(
            "expected offline mix LIBRARY playing 900, got source=${controller.currentSource.value} track=${controller.currentTrack.value?.idString}",
            awaitUntil { controller.currentSource.value == PlaylistSource.LIBRARY && controller.currentTrack.value?.idString == "900" }
        )

        // Network returns while offline mix is active; finishing/skipping triggers returnFromOfflineMix()
        setNetworkOnline(true)
        assertTrue(awaitUntil { controller.linkState.value == LinkState.GOOD })

        controller.playNext()
        val returned = awaitUntil { controller.currentSource.value == PlaylistSource.VIBE && controller.currentTrack.value?.idString == "202" }
        assertTrue("expected return to VIBE track:201 -> ${controller.diag()}", returned)
        assertEquals("201", controller.waveSeed.value?.idString)
        assertEquals("track:201", controller.waveQueue().station)
    }

    @Test
    fun returnFromOfflineMixPreservesTrackWaveWhenQueueEmptyAndFetchesMore() = runBlocking {
        val seed = track("211")
        val offlineTrack = track("901")
        writeDownloadedTrack("901")

        PlaybackStateStore(context, json).save(
            PlaybackSnapshot(
                userFolder = account.folderName,
                source = PlaylistSource.VIBE.name,
                queue = listOf(seed),
                currentTrackId = seed.idString,
                positionMs = 0L,
                waveSeed = seed
            )
        )
        setNetworkOnline(false)
        val requestedSeeds = CopyOnWriteArrayList<List<String>>()
        val api = FakeApi(
            onCreateSession = { req -> requestedSeeds.add(req.seeds) },
            sessionTracks = emptyList()
        )
        val controller = createController(api = api)
        assertTrue(awaitUntil { controller.isSessionRestored.value && controller.linkState.value == LinkState.NONE })
        controller.updateLibrary(listOf(offlineTrack))
        controller.play()
        assertTrue(awaitUntil { controller.currentSource.value == PlaylistSource.LIBRARY })

        // Simulate wave having drifted to MY_WAVE before returning
        controller.waveQueue().switchTo(WaveQueue.MY_WAVE, listOf(track("999")))
        setNetworkOnline(true)
        assertTrue(awaitUntil { controller.linkState.value == LinkState.GOOD })

        controller.playNext()
        val fetched = awaitUntil { requestedSeeds.any { it.contains("track:211") } }
        assertTrue("expected track:211 fetch, seeds=$requestedSeeds diag=${controller.diag()}", fetched)
        assertEquals("211", controller.waveSeed.value?.idString)
        assertEquals("track:211", controller.waveQueue().station)
    }

    @Test
    fun returnFromOfflineMixStillUsesMyWaveWhenWaveSeedIsNull() = runBlocking {
        val t1 = track("401")
        val t2 = track("402")
        val offlineTrack = track("902")
        writeDownloadedTrack("902")
        PlaylistCacheManager(context, json).saveWaveQueue(account.folderName, listOf(t2))
        PlaybackStateStore(context, json).save(
            PlaybackSnapshot(
                userFolder = account.folderName,
                source = PlaylistSource.VIBE.name,
                queue = listOf(t1, t2),
                currentTrackId = t1.idString,
                positionMs = 0L,
                waveSeed = null
            )
        )
        setNetworkOnline(false)
        val controller = createController(api = FakeApi(sessionTracks = listOf(track("403"))))
        assertTrue(awaitUntil { controller.isSessionRestored.value && controller.linkState.value == LinkState.NONE })
        controller.updateLibrary(listOf(offlineTrack))
        controller.play()
        assertTrue(awaitUntil { controller.currentSource.value == PlaylistSource.LIBRARY })

        setNetworkOnline(true)
        assertTrue(awaitUntil { controller.linkState.value == LinkState.GOOD })
        controller.playNext()
        val returnedMyWave = awaitUntil { controller.currentSource.value == PlaylistSource.VIBE }
        assertTrue("expected return to VIBE MY_WAVE -> ${controller.diag()}", returnedMyWave)
        assertNull(controller.waveSeed.value)
        assertEquals(WaveQueue.MY_WAVE, controller.waveQueue().station)
    }

    @Test
    fun playAndPrimeWavePreserveRestoredTrackWave() = runBlocking {
        val seed = track("501")
        writeDownloadedTrack("501")
        val myWaveTuning = WaveTuning(diversity = WaveDiversity.POPULAR)
        val trackTuning = WaveTuning(mood = WaveMood.FUN, style = WaveStyle.ROCK)
        val store = WaveTuningStore(context)
        store.save(account.uid, myWaveTuning)
        store.save("${account.uid}__track_501", trackTuning)
        PlaybackStateStore(context, json).save(
            PlaybackSnapshot(
                userFolder = account.folderName,
                source = PlaylistSource.VIBE.name,
                queue = listOf(seed),
                currentTrackId = seed.idString,
                positionMs = 5_000L,
                waveSeed = seed
            )
        )
        val controller = createController(api = FakeApi(sessionTracks = listOf(track("502"))))
        // Call primeWave immediately before session restore finishes
        controller.primeWave()
        assertTrue(awaitUntil { controller.isSessionRestored.value })
        delay(80)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("501", controller.waveSeed.value?.idString)
        assertEquals("track:501", controller.waveQueue().station)
        assertEquals(trackTuning, controller.waveTuning.value)

        // play() (used by PLAY_FROM_SETTINGS / CONTINUE) must keep waveSeed intact
        controller.play()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("501", controller.waveSeed.value?.idString)
        assertEquals("track:501", controller.waveQueue().station)
    }

    @Test
    fun legacyPlaybackSnapshotJsonWithoutOptionalFieldsDecodesCleanly() = runBlocking {
        val legacyJson = """
            {
              "userFolder": "${account.folderName}",
              "source": "VIBE",
              "queue": [{"id": "77", "title": "Old Track"}],
              "currentTrackId": "77",
              "positionMs": 1234
            }
        """.trimIndent()
        File(context.filesDir, "playback_state.json").writeText(legacyJson)
        val loaded = PlaybackStateStore(context, json).load()
        assertNotNull(loaded)
        assertEquals("77", loaded!!.currentTrackId)
        assertEquals(1234L, loaded.positionMs)
        assertNull(loaded.waveSeed)
        assertEquals(false, loaded.shuffled)
        assertNull(loaded.repeatMode)
        assertNull(loaded.originalOrderIds)
    }

    @Test
    fun mainScreenWaveSignalKeepsActiveTrackWaveContract() {
        val file = listOf(
            File("src/main/java/com/korenskoy/yandexmusic/presentation/main/MainScreen.kt"),
            File("app/src/main/java/com/korenskoy/yandexmusic/presentation/main/MainScreen.kt")
        ).first { it.exists() }.readText()
        assertTrue(
            "MainScreen waveSignal handler must check waveSeed before calling waveKnob",
            file.contains("waveSeed") && file.contains("PlaylistSource.VIBE") && !file.contains("viewModel.waveKnob(waveActive = false)")
        )
        assertTrue(
            "MainScreen waveSignal handler must not pause an already-playing track wave",
            file.contains("if (!(keepTrackWave && viewModel.isPlaying.value))")
        )
        assertEquals(
            WaveKnob.Action.TOGGLE,
            WaveKnob.press(waveActive = true, isPlaying = false, hasPlayed = false).action
        )
    }

    @Test
    fun waveTuningStoreClearAndMigrateIncludePerTrackKeys() = runBlocking {
        val store = WaveTuningStore(context)
        val baseTuning = WaveTuning(diversity = WaveDiversity.FAVORITE)
        val trackTuning1 = WaveTuning(mood = WaveMood.CALM, style = WaveStyle.INDIE)
        val trackTuning2 = WaveTuning(mood = WaveMood.ACTIVE, language = WaveLanguage.RUSSIAN)
        val otherAccountTuning = WaveTuning(diversity = WaveDiversity.DISCOVER)

        // 1. Migrate both base and per-track keys from temp_* to real UID, without touching other accounts.
        store.save("temp_1", baseTuning)
        store.save("temp_1__track_101", trackTuning1)
        store.save("temp_1__track_202", trackTuning2)
        store.save("other_user__track_101", otherAccountTuning)
        store.migrateIfNeeded("temp_1", "uid_42")

        assertNull(store.load("temp_1"))
        assertNull(store.load("temp_1__track_101"))
        assertNull(store.load("temp_1__track_202"))
        assertEquals(baseTuning, store.load("uid_42"))
        assertEquals(trackTuning1, store.load("uid_42__track_101"))
        assertEquals(trackTuning2, store.load("uid_42__track_202"))
        assertEquals(otherAccountTuning, store.load("other_user__track_101"))

        // 2. Migrate when only per-track key exists (no base key) and preserve existing destination track key.
        val existingDest = WaveTuning(mood = WaveMood.SAD)
        store.save("uid_99__track_501", existingDest)
        store.save("temp_2__track_501", trackTuning1)
        store.save("temp_2__track_502", trackTuning2)
        store.migrateIfNeeded("temp_2", "uid_99")
        assertNull(store.load("temp_2__track_501"))
        assertNull(store.load("temp_2__track_502"))
        assertEquals(existingDest, store.load("uid_99__track_501"))
        assertEquals(trackTuning2, store.load("uid_99__track_502"))

        // 3. Clear removes base and all per-track keys from both SharedPreferences and in-memory cache.
        store.clear("uid_42")
        assertNull(store.load("uid_42"))
        assertNull(store.load("uid_42__track_101"))
        assertNull(store.load("uid_42__track_202"))
        val prefs = context.getSharedPreferences("wave_tuning_prefs", Context.MODE_PRIVATE)
        assertTrue(prefs.all.keys.none { it == "tuning_uid_42" || it.startsWith("tuning_uid_42__") })
        assertEquals(otherAccountTuning, store.load("other_user__track_101"))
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

    private class FakePlayerRepository : PlayerRepository {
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
        override val activePlayerState: StateFlow<ExoPlayer> = MutableStateFlow(unimplemented())
        override fun playTrack(trackId: String, url: String, title: String?, artist: String?, coverUrl: String?, crossfade: Boolean, startPositionMs: Long, albumTitle: String?) {
            currentTrackId.value = trackId
            isPlaying.value = true
            soundingTrackId.value = trackId
            progress.value = startPositionMs
        }
        override fun prepareNextTrack(trackId: String, url: String, title: String?, artist: String?, coverUrl: String?, albumTitle: String?) = Unit
        override fun setTrackGains(gains: Map<String, Float>) = Unit
        override fun dropStandby() = Unit
        var pauses = 0
        override fun pause() { pauses++; isPlaying.value = false }
        var fadeMs: Long? = null
        override fun fadeOutAndPause(durationMs: Long) { fadeMs = durationMs; isPlaying.value = false }
        override fun resume(): Boolean = if (currentTrackId.value != null) { isPlaying.value = true; true } else false
        override fun seekTo(position: Long) { progress.value = position }
        override fun setDucked(ducked: Boolean) = Unit
        override fun setCrossfadeDuration(durationMs: Long) = Unit
        override fun triggerSkipNext() { skipNextEvent.tryEmit(Unit) }
        override fun triggerSkipPrev() { skipPrevEvent.tryEmit(Unit) }
        override fun stop() { isPlaying.value = false; currentTrackId.value = null; soundingTrackId.value = null }
        override fun release() = Unit
        override fun getPlayer(): Player = unimplemented()
    }

    private class FakeApi(
        private val stationInfo: Map<String, RotorSettingsDto> = emptyMap(),
        private val sessionTracks: List<TrackDetailsDto> = emptyList(),
        private val onCreateSession: (RotorSessionNewRequest) -> Unit = {}
    ) : YandexMusicApi by unimplemented() {
        override suspend fun getStationInfo(station: String): ResponseWrapper<List<RotorStationInfoDto>> =
            ResponseWrapper(result = listOfNotNull(stationInfo[station]?.let { RotorStationInfoDto(settings2 = it) }))

        override suspend fun setStationSettings(station: String, settings: JsonObject): ResponseWrapper<JsonElement> =
            ResponseWrapper(result = JsonNull)

        override suspend fun createRotorSession(body: RotorSessionNewRequest): ResponseWrapper<RotorSessionResponseDto> {
            onCreateSession(body)
            return ResponseWrapper(
                result = RotorSessionResponseDto(
                    radioSessionId = "session-1",
                    batchId = "batch-1",
                    sequence = sessionTracks.map { RotorSequenceItemDto(track = it) }
                )
            )
        }

        override suspend fun getStationTracks(station: String, queue: String?, settings2: Boolean): ResponseWrapper<RotorStationTracksResponseDto> =
            ResponseWrapper(
                result = RotorStationTracksResponseDto(
                    radioIsAvailable = true,
                    batchId = "batch-1",
                    sequence = sessionTracks.map { RotorSequenceItemDto(track = it) }
                )
            )

        override suspend fun sendStationFeedback(station: String, feedback: JsonObject, batchId: String?): ResponseWrapper<JsonElement> =
            ResponseWrapper(result = JsonNull)

        override suspend fun sendRotorSessionFeedback(
            sessionId: String,
            body: com.korenskoy.yandexmusic.data.dto.RotorSessionFeedbackRequest
        ): ResponseWrapper<JsonElement> = ResponseWrapper(result = JsonNull)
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
