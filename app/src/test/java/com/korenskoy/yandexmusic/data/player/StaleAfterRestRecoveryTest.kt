package com.korenskoy.yandexmusic.data.player

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.ai.AiMarks
import com.korenskoy.yandexmusic.data.cache.PlaybackStateStore
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.censor.CensorBypassRepository
import com.korenskoy.yandexmusic.data.dto.TrackAlbumDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.history.ListeningDatabase
import com.korenskoy.yandexmusic.data.history.ListeningStore
import com.korenskoy.yandexmusic.data.history.ListeningSync
import com.korenskoy.yandexmusic.data.history.SpokenPoint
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
import com.korenskoy.yandexmusic.data.start.DeviceWake
import com.korenskoy.yandexmusic.data.wave.WaveHistoryStore
import com.korenskoy.yandexmusic.data.wave.WaveTuningStore
import com.korenskoy.yandexmusic.domain.model.RepeatMode
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import com.korenskoy.yandexmusic.domain.repository.PlaybackFailure
import com.korenskoy.yandexmusic.domain.repository.CodecPreferences
import com.korenskoy.yandexmusic.domain.repository.PlayerRepository
import com.korenskoy.yandexmusic.domain.repository.TrackEndSignal
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import org.junit.After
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
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
    private var replayScheduler: TestCoroutineScheduler? = null
    private var bookmarkDatabase: ListeningDatabase? = null
    private var previousStore: ListeningStore? = null
    private val storeField by lazy {
        ListeningStore::class.java.getDeclaredField("instance").apply { isAccessible = true }
    }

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

    @OptIn(ExperimentalCoroutinesApi::class)
    @After
    fun tearDown() {
        try {
            releaseControllers()
        } finally {
            if (replayScheduler != null) Dispatchers.resetMain()
            bookmarkDatabase?.let { db ->
                storeField.set(null, previousStore)
                db.close()
            }
        }
    }

    private fun releaseControllers() {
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

    private fun createHarness(
        reserveLocation: Flow<Boolean> = flowOf(false),
        reserveMb: Int = 0,
        progress: (() -> String)? = null,
        pendingStream: AtomicReference<Continuation<*>?>? = null,
        codecs: Flow<CodecPreferences> = flowOf(CodecPreferences(false)),
        smoothPlayback: Boolean = false
    ): Harness {
        val resolveCalls = AtomicInteger(0)
        val api = Proxy.newProxyInstance(
            YandexMusicApi::class.java.classLoader,
            arrayOf(YandexMusicApi::class.java)
        ) { _, method, args ->
            if ((method.name.contains("DownloadInfo") || method.name.contains("FileInfo")) &&
                method.parameterTypes.lastOrNull() == Continuation::class.java
            ) {
                pendingStream?.set(args.last() as Continuation<*>)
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
        val soundMode = SoundMode(flowOf(false), {}, { true }, flowOf(SoundQuality.EXCELLENT), codecs)
        val monitor = NetworkMonitor(context).also { monitors += it }
        val bypass = CensorBypassRepository(null, null, json, MutableStateFlow(false), null, null)
        val preload = TrackPreloadManager(api, downloads, client, auth, soundMode, { monitor.isCurrentlyConnected() }, bypass)
        val radio = RadioRepository(context, auth)
        val stateStore = PlaybackStateStore(context, json)
        val settings = fakeSettings(reserveMb, smoothPlayback)
        val reserve = RoadReserve(context, client, json, reserveLocation)
        val journal = PlaybackJournal(now = { 10_000L })
        val localMusic = LocalMusicRepository(context, { emptyList() }, null, { false }, observe = false)
        val aiMarks = AiMarks({ AiMarks.Answer.Credits(emptyList()) }, null)
        val focusBridge = AudioFocusBridge(context)
        val tuningStore = WaveTuningStore(context)
        val historyStore = WaveHistoryStore(context)
        val protectedWindow = ProtectedCacheWindow()
        val screen = ScreenInteractiveState(context)
        val library = LibraryRepository(api, auth, cache)
        val sync = progress?.let { reply ->
            val mediaType = "application/json".toMediaType()
            val retrofit = Retrofit.Builder().baseUrl("https://example.test/").client(
                client.newBuilder().addInterceptor { chain ->
                    check(chain.request().url.encodedPath == "/streams/progress/sync")
                    okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200).message("OK").body(reply().toResponseBody(mediaType)).build()
                }.build()
            ).addConverterFactory(json.asConverterFactory(mediaType)).build()
            ListeningSync(retrofit, auth, context)
        }
        val controller = PlaybackController(
            context, api, auth, player, downloads, preload, cache, radio, stateStore, settings,
            monitor, reserve, journal, localMusic, aiMarks, bypass, focusBridge, tuningStore,
            historyStore, protectedWindow, soundMode, screen, library, spokenSync = sync
        ).also { controllers += it }
        return Harness(controller, player, preload, reserve, journal, resolveCalls)
    }

    private suspend fun awaitUntil(timeoutMs: Long = 3_000L, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            replayScheduler?.runCurrent()
            if (condition()) return true
            delay(15)
        }
        shadowOf(Looper.getMainLooper()).idle()
        replayScheduler?.runCurrent()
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

    private fun savedTrack(id: String, onDisk: Boolean): TrackDetailsDto {
        if (onDisk) {
            val folder = File(context.filesDir, "tracks").apply { mkdirs() }
            File(folder, "$id.mp3").writeBytes(ByteArray(64) { 7 })
        }
        return TrackDetailsDto(id = JsonPrimitive(id), title = "Song $id")
    }

    @Test
    fun ordinaryPlaybackNoticesLocalFileThatAppearsAfterIndexSnapshot() = runBlocking {
        val h = createHarness()
        assertTrue(awaitUntil { h.controller.isSessionRestored.value })
        val track = savedTrack("41", true)
        assertFalse(h.preload.hasPlayableCopy("41"))
        h.controller.playTrack("41", listOf(track), PlaylistSource.LIBRARY)
        assertTrue(awaitUntil { h.player.playCalls.isNotEmpty() })
        assertEquals(0, h.resolveCalls.get())
        assertEquals("41", h.player.playCalls.single().trackId)
        assertTrue(h.player.playCalls.single().url.startsWith("file:"))
    }

    @Test
    fun downloadedFormatChangesLeaveEveryFileInPlaceAndNeverSwitchToTheNetwork() = runBlocking {
        val queue = listOf(savedTrack("41", true), savedTrack("42", true), savedTrack("43", true))
        File(context.filesDir, "tracks/41.quality").writeText("aac:192")
        File(context.filesDir, "tracks/42.quality").writeText("flac:1411")
        File(context.filesDir, "tracks/43.quality").writeText("mp3:192")
        val choices = MutableStateFlow(CodecPreferences(false, true))
        val h = createHarness(codecs = choices)
        assertTrue(awaitUntil { h.controller.isSessionRestored.value && h.preload.incompatibleCopy("41") })
        h.controller.playTrack("41", queue, PlaylistSource.DOWNLOADS)
        assertTrue(awaitUntil { h.player.isPlaying.value && h.player.currentTrackId.value == "42" })
        choices.value = CodecPreferences(true, true)
        assertTrue(awaitUntil { h.player.isPlaying.value && h.player.currentTrackId.value == "43" })
        choices.value = CodecPreferences(true, false)
        assertTrue(awaitUntil { !h.preload.incompatibleCopy("41") })
        h.controller.playTrack("41", queue, PlaylistSource.DOWNLOADS)
        assertTrue(awaitUntil { h.player.isPlaying.value && h.player.currentTrackId.value == "41" })
        assertEquals(listOf("42", "43", "41"), h.player.playCalls.map { it.trackId })
        assertTrue(queue.all { File(context.filesDir, "tracks/${it.idString}.mp3").isFile })
        assertEquals(0, h.resolveCalls.get())
    }

    @Test
    fun downloadsQueueNeverResolvesAMissingTrackOverWifi() = runBlocking {
        val missing = savedTrack("41", false)
        val ready = savedTrack("42", true)
        val h = createHarness()
        assertTrue(awaitUntil { h.controller.isSessionRestored.value })
        h.controller.playTrack("41", listOf(missing, ready), PlaylistSource.DOWNLOADS)
        assertTrue(awaitUntil { h.resolveCalls.get() > 0 || h.player.playCalls.isNotEmpty() })
        assertEquals(0, h.resolveCalls.get())
        assertEquals(listOf("42"), h.player.playCalls.map { it.trackId })
        assertTrue(h.player.playCalls.single().url.startsWith("file:"))
    }

    @Test
    fun downloadsQueueNeverSubstitutesTheRoadReserve() = runBlocking {
        val missing = savedTrack("41", false)
        val ready = savedTrack("42", true)
        val h = createHarness(reserveMb = 100)
        assertTrue(awaitUntil { h.controller.isSessionRestored.value })
        h.reserve.awaitInitialScan()
        seedReserveCopy(h.reserve, missing)
        h.controller.playTrack("41", listOf(missing, ready), PlaylistSource.DOWNLOADS)
        assertTrue(awaitUntil { h.resolveCalls.get() > 0 || h.player.playCalls.isNotEmpty() })
        assertEquals(listOf("42"), h.player.playCalls.map { it.trackId })
        assertEquals(0, h.resolveCalls.get())
    }

    @Test
    fun downloadsQueueSkipsBrokenCopyAndStopsAtTheLastMissingItem() = runBlocking {
        val queue = listOf(savedTrack("41", true), savedTrack("42", true), savedTrack("43", false))
        val h = createHarness()
        assertTrue(awaitUntil { h.controller.isSessionRestored.value })
        h.controller.playTrack("41", queue, PlaylistSource.DOWNLOADS)
        assertTrue(awaitUntil { h.player.playCalls.size == 1 })
        h.player.playbackErrorEvent.emit(PlaybackFailure("41", 100L, "ERROR_CODE_IO_UNSPECIFIED"))
        assertTrue(awaitUntil { h.resolveCalls.get() > 0 || h.player.playCalls.size >= 2 })
        assertEquals(0, h.resolveCalls.get())
        assertEquals(listOf("41", "42"), h.player.playCalls.map { it.trackId })
        h.controller.playNext(isAuto = true)
        assertTrue(awaitUntil { !h.player.isPlaying.value && !h.controller.isStarting.value })
        assertEquals(0, h.resolveCalls.get())
        assertFalse(h.controller.field<Boolean>("waitingForConnection"))
        assertTrue(File(context.filesDir, "tracks/41.mp3").isFile)
    }

    @Test
    fun downloadsQueueRestoresItsSourceAndDoesNotResolveAbsentFilesOnResume() = runBlocking {
        val tracks = listOf(savedTrack("41", true), savedTrack("42", true))
        val first = createHarness()
        assertTrue(awaitUntil { first.controller.isSessionRestored.value })
        first.controller.playTrack("41", tracks, PlaylistSource.DOWNLOADS)
        assertTrue(awaitUntil { first.player.isPlaying.value })
        first.controller.persistNow()
        assertTrue(awaitUntil { File(context.filesDir, "playback_state.json").isFile })
        releaseControllers()
        assertTrue(File(context.filesDir, "tracks/41.mp3").delete())
        val next = createHarness()
        assertTrue(awaitUntil { next.controller.isSessionRestored.value })
        assertEquals("DOWNLOADS", next.controller.currentSource.value.name)
        next.controller.play()
        assertTrue(awaitUntil { next.player.playCalls.isNotEmpty() })
        assertEquals("42", next.player.playCalls.single().trackId)
        assertEquals(0, next.resolveCalls.get())
    }

    @Test
    fun downloadsQueueExhaustionSurvivesRepeatAndCanReturnToStreaming() = runBlocking {
        val missing = (1..1000).map { savedTrack(it.toString(), false) }
        val h = createHarness()
        assertTrue(awaitUntil { h.controller.isSessionRestored.value })
        h.controller.field<MutableStateFlow<com.korenskoy.yandexmusic.domain.model.RepeatMode>>("_repeatMode").value =
            com.korenskoy.yandexmusic.domain.model.RepeatMode.ALL
        h.controller.playTrack("1", missing, PlaylistSource.DOWNLOADS)
        assertTrue(awaitUntil { h.resolveCalls.get() > 0 || !h.controller.isStarting.value })
        assertEquals(0, h.resolveCalls.get())
        assertTrue(h.player.playCalls.isEmpty())
        assertFalse(h.controller.field<Boolean>("waitingForConnection"))
        h.controller.playTrack("1", missing, PlaylistSource.LIBRARY)
        assertTrue(awaitUntil { h.resolveCalls.get() > 0 })
    }

    @Test
    fun deliveryPopupReportsPlayingSourceAndContiguousCopiesWithoutResolvingAudio() = runBlocking {
        val h = createHarness(reserveMb = 100)
        h.reserve.awaitInitialScan()
        val queue = (1..4).map { TrackDetailsDto(id = JsonPrimitive(it)) }
        setCurrentQueue(h.controller, queue, queue.first())
        h.player.currentTrackId.value = "1"
        h.player.item = MediaItem.Builder().setMediaId("1").setUri("https://example.invalid/track").build()
        seedReserveCopy(h.reserve, queue[1])
        val first = h.controller.deliverySnapshot()
        assertEquals(DeliverySource.STREAM, first.source)
        assertEquals(1, first.readyTracks)
        val copy = File(h.reserve.tempDirPath(), "1.mp3")
        h.player.item = MediaItem.Builder().setMediaId("1").setUri(android.net.Uri.fromFile(copy)).build()
        setCurrentQueue(h.controller, listOf(queue[0], queue[2], queue[1]), queue.first())
        val second = h.controller.deliverySnapshot()
        assertEquals(DeliverySource.CACHE, second.source)
        assertEquals(0, second.readyTracks)
        h.player.item = MediaItem.Builder().setMediaId("1").setUri("file:///downloads/1.flac").build()
        assertEquals(DeliverySource.DOWNLOAD, h.controller.deliverySnapshot().source)
        h.player.item = null
        assertEquals(DeliverySource.UNKNOWN, h.controller.deliverySnapshot().source)
        assertEquals(0, h.resolveCalls.get())
    }

    private fun chapter(id: String) = TrackDetailsDto(
        id = JsonPrimitive(id), title = "Part $id", durationMs = 120000,
        albums = listOf(TrackAlbumDto(id = JsonPrimitive("21"), type = "audiobook"))
    )

    private suspend fun spokenQueue(reply: () -> String): Harness {
        // A previous Robolectric application may leave its paused looper holding
        // the singleton store's write lock. Give each bookmark case its own Room database.
        previousStore = storeField.get(null) as ListeningStore?
        val db = Room.inMemoryDatabaseBuilder(context, ListeningDatabase::class.java).build()
        bookmarkDatabase = db
        storeField.set(null, ListeningStore(db.listening()))
        val folder = File(context.filesDir, "tracks").apply { mkdirs() }
        for (id in listOf("51", "52")) File(folder, "$id.mp3").writeBytes(ByteArray(64) { 7 })
        val h = createHarness(progress = reply)
        assertTrue(awaitUntil { h.controller.isSessionRestored.value })
        // Room continuations from a preceding playback can still be queued on the paused
        // Robolectric main looper. Pump it while seeding, just as when waiting for playback.
        kotlinx.coroutines.coroutineScope {
            val seed = async {
                h.controller.listening.clear(account.uid, true)
                h.controller.listening.save(SpokenPoint(account.uid, "51", "21", 7500, 120000, 10, false, false)) { true }
            }
            assertTrue("Bookmark setup did not finish", awaitUntil { seed.isCompleted })
            seed.await()
        }
        return h
    }

    private val otherDevice = """{"result":{"trackStreams":[
        {"trackId":51,"positionSec":2.5,"trackLengthSec":120,"finished":false,"timestamp":"2024-01-01T00:00:00Z"},
        {"trackId":52,"positionSec":11.25,"trackLengthSec":120,"finished":false,"timestamp":"2024-01-01T00:00:01Z"}
    ]}}"""

    @Test
    fun spokenStartWithoutOpeningAlbumUsesLatestRemoteChapter() = runBlocking {
        val h = spokenQueue { otherDevice }
        h.controller.playSpoken(listOf(chapter("51"), chapter("52")))
        assertTrue(awaitUntil { h.player.playCalls.isNotEmpty() })
        assertEquals("52", h.player.playCalls.single().trackId)
        assertEquals(11250L, h.player.playCalls.single().positionMs)
    }

    private val finishedFirst = """{"result":{"trackStreams":[
        {"trackId":51,"positionSec":120,"trackLengthSec":120,"finished":true,"timestamp":"2024-01-01T00:00:02Z"}
    ]}}"""

    @Test
    fun finishedFirstChapterOnAnotherDeviceStartsTheNextFromZero() = runBlocking {
        val h = spokenQueue { finishedFirst }
        h.controller.playSpoken(listOf(chapter("51"), chapter("52")))
        assertTrue(awaitUntil { h.player.playCalls.isNotEmpty() })
        assertEquals("52", h.player.playCalls.single().trackId)
        assertEquals(0L, h.player.playCalls.single().positionMs)
    }

    @Test
    fun completedBookDoesNotRestartAtAnOlderStaleMinute() = runBlocking {
        val h = spokenQueue { finishedFirst.replace(":51,", ":52,") }
        h.controller.playSpoken(listOf(chapter("51"), chapter("52")))
        assertTrue(awaitUntil { h.player.playCalls.isNotEmpty() })
        assertEquals("51", h.player.playCalls.single().trackId)
        assertEquals(0L, h.player.playCalls.single().positionMs)
    }

    @Test
    fun explicitReplayOfACompletedChapterNeverAdvances() = runBlocking {
        val h = spokenQueue { finishedFirst }
        h.controller.playSpoken(listOf(chapter("51"), chapter("52")), "51")
        assertTrue(awaitUntil { h.player.playCalls.isNotEmpty() })
        assertEquals("51", h.player.playCalls.single().trackId)
        assertEquals(0L, h.player.playCalls.single().positionMs)
    }

    @Test
    fun finishedPodcastDoesNotHideAnotherHalfHeardEpisode() = runBlocking {
        val h = spokenQueue { finishedFirst.replace(":51,", ":52,") }
        val parent = TrackAlbumDto(id = JsonPrimitive("21"), type = "podcast")
        h.controller.playSpoken(listOf("51", "52").map { chapter(it).copy(albums = listOf(parent)) })
        assertTrue(awaitUntil { h.player.playCalls.isNotEmpty() })
        assertEquals("51", h.player.playCalls.single().trackId)
        assertEquals(7500L, h.player.playCalls.single().positionMs)
    }

    @Test
    fun explicitChapterHonoursRewindFromAnotherDevice() = runBlocking {
        val h = spokenQueue { otherDevice }
        h.controller.playSpoken(listOf(chapter("51"), chapter("52")), "51")
        assertTrue(awaitUntil { h.player.playCalls.isNotEmpty() })
        assertEquals("51", h.player.playCalls.single().trackId)
        assertEquals(2500L, h.player.playCalls.single().positionMs)
    }

    @Test
    fun downloadsUseLocalBookmarksEvenWithWifiAndNeverRequestTheRemoteChapter() = runBlocking {
        val requests = AtomicInteger()
        val h = spokenQueue { requests.incrementAndGet(); otherDevice }
        val chapters = listOf(chapter("51"), chapter("52"))
        h.controller.playSelection("51", chapters, PlaylistSource.DOWNLOADS)
        assertTrue(awaitUntil { h.player.playCalls.isNotEmpty() })
        assertEquals(7500L, h.player.playCalls.single().positionMs)
        assertEquals(PlaylistSource.DOWNLOADS, h.controller.currentSource.value)
        assertEquals(0, requests.get())
        assertEquals(0, h.resolveCalls.get())
        h.controller.playSelection("52", chapters)
        assertTrue(awaitUntil { h.player.playCalls.size == 2 })
        assertEquals(0L, h.player.playCalls.last().positionMs)
        h.controller.syncSpokenOutsideDownloads()
        assertEquals(PlaylistSource.DOWNLOADS, h.controller.currentSource.value)
        assertEquals(0, requests.get())
        assertEquals(0, h.resolveCalls.get())
    }

    @Test
    fun offlineSpokenStartUsesLocalPositionWithoutNetwork() = runBlocking {
        setNetworkOnline(false)
        val requests = AtomicInteger()
        val h = spokenQueue { requests.incrementAndGet(); otherDevice }
        h.controller.playSpoken(listOf(chapter("51"), chapter("52")))
        assertTrue(awaitUntil { h.player.playCalls.isNotEmpty() })
        assertEquals(7500L, h.player.playCalls.single().positionMs)
        assertEquals(0, requests.get())
    }

    @Test
    fun lossDuringRemoteBookmarkReadInvalidatesTheStart() = runBlocking {
        val gate = java.util.concurrent.CountDownLatch(1)
        val entered = CompletableDeferred<Unit>()
        val h = spokenQueue {
            entered.complete(Unit)
            check(gate.await(5, java.util.concurrent.TimeUnit.SECONDS))
            otherDevice
        }
        h.controller.playSpoken(listOf(chapter("51"), chapter("52")))
        try {
            assertTrue(awaitUntil { entered.isCompleted })
            assertTrue(h.controller.hasPendingStartForFocusLoss())
            h.controller.pauseForFocus(StopCause.FOCUS_LOST, silent = true)
        } finally {
            gate.countDown()
        }
        assertTrue(awaitUntil { h.controller.field<Job>("spokenStart").isCompleted })
        assertFalse(h.controller.hasPendingStartForFocusLoss())
        assertTrue(h.player.playCalls.isEmpty())
    }

    @Test
    fun manualPauseDuringSpokenRefreshCancelsTheLateStart() = runBlocking {
        val gate = java.util.concurrent.CountDownLatch(1)
        val entered = CompletableDeferred<Unit>()
        val h = spokenQueue {
            entered.complete(Unit)
            check(gate.await(5, java.util.concurrent.TimeUnit.SECONDS))
            otherDevice
        }
        h.controller.playSpoken(listOf(chapter("51"), chapter("52")))
        try {
            assertTrue(awaitUntil { entered.isCompleted })
            h.controller.pause()
        } finally {
            gate.countDown()
        }
        assertTrue(awaitUntil { h.controller.field<Job>("spokenStart").isCompleted })
        assertTrue(h.player.playCalls.isEmpty())
        assertFalse(h.player.isPlaying.value)
    }

    @Test
    fun aNewSpokenSelectionWinsOverTheFirstPendingClick() = runBlocking {
        val h = spokenQueue { otherDevice }
        val parts = listOf(chapter("51"), chapter("52"))
        h.controller.playSpoken(parts, "51")
        h.controller.playSpoken(parts, "52")
        assertTrue(awaitUntil { h.player.playCalls.isNotEmpty() })
        assertEquals("52", h.player.playCalls.single().trackId)
        assertEquals(11250L, h.player.playCalls.single().positionMs)
    }

    private suspend fun coldQueueWithPendingCache(gate: CompletableDeferred<Unit>): Harness {
        setNetworkOnline(false)
        val current = TrackDetailsDto(id = JsonPrimitive("42"), title = "Restored")
        val next = TrackDetailsDto(id = JsonPrimitive("51"), title = "Downloaded")
        val folder = File(context.cacheDir, "road_reserve").apply { mkdirs() }
        File(folder, "42.audio").writeBytes(ByteArray(64) { 7 })
        val entry = ReserveEntry(current, 64L, "mp3", 192, System.currentTimeMillis())
        File(folder, "index.json").writeText(json.encodeToString(listOf(entry)))
        val downloads = File(context.filesDir, "tracks").apply { mkdirs() }
        File(downloads, "51.mp3").writeBytes(ByteArray(64) { 7 })
        val h = createHarness(flow { gate.await(); emit(false) }, reserveMb = 100)
        assertTrue(awaitUntil { h.controller.isSessionRestored.value && h.controller.linkState.value == LinkState.NONE })
        setCurrentQueue(h.controller, listOf(current, next), current)
        h.controller.seekTo(48_000L)
        return h
    }

    @Test
    fun directPlayWaitsForTheRestoredTrackInsteadOfSkippingToADownload() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val h = coldQueueWithPendingCache(gate)
        h.controller.togglePlayPause()
        h.controller.play()
        shadowOf(Looper.getMainLooper()).idle()
        gate.complete(Unit)
        assertTrue(awaitUntil { h.player.playCalls.isNotEmpty() })
        assertEquals(listOf("42"), h.player.playCalls.map { it.trackId })
        assertEquals(48_000L, h.player.playCalls.single().positionMs)
        assertEquals(0, h.resolveCalls.get())
    }

    @Test
    fun mediaSessionResumptionCannotUndoNewerPauseDuringIndexScan() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val h = coldQueueWithPendingCache(gate)
        val resumption = async(start = CoroutineStart.UNDISPATCHED) {
            h.controller.prepareResumption(startPlayback = true)
        }
        assertFalse(resumption.isCompleted)
        h.controller.pause(StopCause.USER_DEVICE)
        gate.complete(Unit)
        assertTrue(awaitUntil { h.reserve.has("42") })
        assertNull(resumption.await())
        assertTrue(h.player.playCalls.isEmpty())
        assertEquals(48_000L, savedPosition(h))
    }

    @Test
    fun pausingDuringOfflineScanCancelsThePendingPlay() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val h = coldQueueWithPendingCache(gate)
        h.controller.play()
        h.controller.pause()
        gate.complete(Unit)
        assertTrue(awaitUntil { h.reserve.has("42") })
        assertTrue(h.player.playCalls.isEmpty())
        assertEquals("42", h.controller.currentTrack.value?.idString)
        assertEquals(48_000L, savedPosition(h))
    }

    @Test
    fun choosingAnotherTrackDuringOfflineScanWins() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val h = coldQueueWithPendingCache(gate)
        h.controller.play()
        h.controller.playNext()
        assertTrue(awaitUntil { h.player.playCalls.isNotEmpty() })
        gate.complete(Unit)
        assertTrue(awaitUntil { h.reserve.has("42") })
        assertEquals(listOf("51"), h.player.playCalls.map { it.trackId })
    }

    @Test
    fun seekDuringOfflineScanUsesLatestPosition() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val h = coldQueueWithPendingCache(gate)
        h.controller.play()
        h.controller.seekTo(12_000L)
        gate.complete(Unit)
        assertTrue(awaitUntil { h.player.playCalls.isNotEmpty() })
        assertEquals(12_000L, h.player.playCalls.single().positionMs)
        assertEquals("42", h.player.playCalls.single().trackId)
    }

    @Test
    fun coldOfflineRestoreWaitsForLocalIndexBeforeDeclaringTrackUnavailable() = runBlocking {
        setNetworkOnline(false)
        val track = TrackDetailsDto(id = JsonPrimitive("42"), title = "Offline")
        val folder = File(context.cacheDir, "road_reserve").apply { mkdirs() }
        val audio = File(folder, "42.audio").apply { writeBytes(ByteArray(64) { 7 }) }
        val entry = ReserveEntry(track, 64L, "mp3", 192, System.currentTimeMillis())
        File(folder, "index.json").writeText(json.encodeToString(listOf(entry)))
        val gate = CompletableDeferred<Unit>()
        // A zero quota intentionally clears the reserve when the mount finishes.
        val h = createHarness(flow { gate.await(); emit(false) }, reserveMb = 100)
        assertTrue("No restored offline session", awaitUntil {
            h.controller.isSessionRestored.value && h.controller.linkState.value == LinkState.NONE
        })
        setCurrentQueue(h.controller, listOf(track), track)
        val localAvailable = async(start = CoroutineStart.UNDISPATCHED) {
            h.controller.awaitRestoredSession()
            h.reserve.has(track.idString)
        }
        gate.complete(Unit)
        assertTrue("The first offline Play must see audio indexed after the queue", localAvailable.await())
        assertNotNull(h.reserve.fileOf(track.idString))
        assertTrue("Plus must be active", !h.controller.isPlusBlocked())
        assertTrue("No ongoing call", h.controller.field<AudioFocusBridge>("audioFocusBridge").ensureFocusBeforePlay())
        h.controller.play()
        val expected = PlayCall(track.idString, android.net.Uri.fromFile(audio).toString(), 0L)
        val started = awaitUntil { expected in h.player.playCalls }
        assertTrue(
            "calls=${h.player.playCalls.size}, file=${h.reserve.fileOf(track.idString) != null}, " +
                "current=${h.controller.currentTrack.value?.idString}, starting=${h.controller.isStarting.value}, " +
                "revision=${h.controller.playbackRequestRevision}, link=${h.controller.linkState.value}",
            started
        )
        assertEquals(0, h.resolveCalls.get())
    }

    @Test
    fun coldOfflineRestoreKeepsAnAlreadyIndexedDownloadUsableWhileReserveMounts() = runBlocking {
        setNetworkOnline(false)
        val track = TrackDetailsDto(id = JsonPrimitive("51"), title = "Downloaded")
        val folder = File(context.filesDir, "tracks").apply { mkdirs() }
        File(folder, "51.mp3").writeBytes(ByteArray(64) { 7 })
        val gate = CompletableDeferred<Unit>()
        val h = createHarness(flow { gate.await(); emit(false) })
        assertTrue(awaitUntil { h.controller.isSessionRestored.value })
        setCurrentQueue(h.controller, listOf(track), track)
        val ready = async(start = CoroutineStart.UNDISPATCHED) { h.controller.awaitRestoredSession() }
        val alreadyAvailable = ready.isCompleted
        gate.complete(Unit)
        ready.await()
        assertTrue("A separate slow reserve should not delay an indexed download", alreadyAvailable)
        assertTrue(h.preload.hasPlayableCopy(track.idString))
    }

    private suspend fun finiteQueueAt(position: Long, type: String? = null): Harness {
        val h = createHarness()
        assertTrue(awaitUntil { h.controller.isSessionRestored.value })
        val track = TrackDetailsDto(
            id = JsonPrimitive("local_last"), title = "Last", localUri = "file:///last.mp3", durationMs = 30_000, type = type
        )
        setCurrentQueue(h.controller, listOf(track), track)
        h.player.currentTrackId.value = track.idString
        h.player.progress.value = position
        h.player.isPlaying.value = true
        assertTrue(awaitUntil { h.controller.progress.value == position })
        return h
    }

    private suspend fun savedPosition(h: Harness): Long? = kotlinx.coroutines.coroutineScope {
        val read = async { h.controller.field<PlaybackStateStore>("stateStore").load() }
        assertTrue("session writer did not finish", awaitUntil { read.isCompleted })
        read.await()?.positionMs
    }

    private suspend fun finishQueue(h: Harness) {
        h.player.trackEndedEvent.emit(TrackEndSignal("local_last", 0L) { true })
        assertTrue("natural stop", awaitUntil { !h.player.isPlaying.value })
        assertEquals(30_000L, h.player.progress.value)
        assertTrue(h.player.playCalls.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun offlineStreamWithReserve(smoothPlayback: Boolean = true): Harness {
        val dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        replayScheduler = dispatcher.scheduler
        val h = createHarness(reserveMb = 100, smoothPlayback = smoothPlayback)
        h.reserve.awaitInitialScan()
        assertTrue(awaitUntil { h.controller.isSessionRestored.value })
        val track = TrackDetailsDto(id = JsonPrimitive("42"), title = "Stream", durationMs = 180_000)
        setCurrentQueue(h.controller, listOf(track), track)
        seedReserveCopy(h.reserve, track)
        h.controller.setField("streamingTrackId", "42")
        h.player.currentTrackId.value = "42"
        h.player.soundingTrackId.value = "42"
        h.player.progress.value = 25_000L
        h.player.playWhenReady = true
        h.player.isPlaying.value = true
        setNetworkOnline(false)
        return h
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun lostNetworkHonoursManualQualityWithSmoothingDisabled() = runBlocking {
        val h = offlineStreamWithReserve(smoothPlayback = false)
        h.player.bufferedAheadMs = 5_000L
        val scheduler = checkNotNull(replayScheduler)
        scheduler.advanceTimeBy(1_100)
        scheduler.runCurrent()
        assertTrue(h.player.sourceSwitches.isEmpty())
        assertEquals("42", h.controller.field<String?>("streamingTrackId"))
    }

    @Test
    fun lostNetworkSwitchesToTheCopyBeforeTheBufferRunsOut() = runBlocking {
        val h = offlineStreamWithReserve()
        h.player.bufferedAheadMs = 5_000L
        assertTrue("The last five seconds are still playing", awaitUntil { h.player.sourceSwitches.isNotEmpty() })
        assertTrue(h.player.sourceSwitches.single().startsWith("file:"))
        assertTrue(h.player.playCalls.isEmpty())
        assertFalse(h.player.isBuffering.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun lostNetworkLeavesCompleteAndDistantBuffersAlone() = runBlocking {
        val h = offlineStreamWithReserve()
        val scheduler = checkNotNull(replayScheduler)
        for (ahead in listOf(Long.MAX_VALUE, 8_001L, 0L)) {
            h.player.bufferedAheadMs = ahead
            scheduler.advanceTimeBy(1_100)
            scheduler.runCurrent()
            assertTrue("Unexpected switch with $ahead ms left", h.player.sourceSwitches.isEmpty())
        }
        h.player.bufferedAheadMs = 8_000L
        scheduler.advanceTimeBy(1_100)
        assertTrue(awaitUntil { h.player.sourceSwitches.size == 1 })
    }

    @Test
    fun lostNetworkRechecksTheSourceWhenTheCopyIsReady() = runBlocking {
        val h = offlineStreamWithReserve()
        h.player.bufferedAheadMs = 4_000L
        h.player.deferSourceSwitch = true
        assertTrue(awaitUntil { h.player.pendingSwitch != null })
        val commit = checkNotNull(h.player.pendingSwitch)
        assertEquals("42", h.controller.field<String?>("streamingTrackId"))
        assertNull(h.controller.field<String?>("playingCopyId"))
        setNetworkOnline(true)
        assertTrue(h.controller.field<NetworkMonitor>("networkMonitor").isCurrentlyConnected())
        assertFalse("The network returned while the file was opening", commit())
        setNetworkOnline(false)
        h.player.pause()
        assertFalse("Pause during preparation must win", commit())
        assertEquals("42", h.controller.field<String?>("streamingTrackId"))
        assertNull(h.controller.field<String?>("playingCopyId"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun finishedStreamWithCopy(): Harness {
        val dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        replayScheduler = dispatcher.scheduler
        val h = createHarness(reserveMb = 100)
        h.reserve.awaitInitialScan()
        assertTrue(awaitUntil { h.controller.isSessionRestored.value })
        val track = TrackDetailsDto(id = JsonPrimitive("42"), title = "Finished", durationMs = 30_000)
        setCurrentQueue(h.controller, listOf(track), track)
        seedReserveCopy(h.reserve, track)
        h.controller.setField("streamingTrackId", "42")
        h.player.item = MediaItem.Builder().setMediaId("42").setUri("https://example.invalid/audio").build()
        h.player.currentTrackId.value = "42"
        h.player.progress.value = 30_000L
        h.player.isPlaying.value = true
        assertTrue(awaitUntil { h.controller.progress.value == 30_000L })
        h.player.trackEndedEvent.emit(TrackEndSignal("42", 0L) { true })
        assertTrue(awaitUntil { !h.player.isPlaying.value })
        return h
    }

    private suspend fun Harness.duringReplay(action: () -> Unit) {
        controller.play()
        val seek = checkNotNull(controller.field<Job?>("replaySeek"))
        assertTrue("Replay must still be pending", seek.isActive)
        action()
        assertTrue("Replay did not finish", awaitUntil { seek.isCompleted })
        assertFalse(seek.isCancelled)
        assertNull(controller.field<Job?>("replaySeek"))
    }

    @Test
    fun pauseDuringReplayCancelsOnlyTheResume() = runBlocking {
        val h = finishedStreamWithCopy()
        h.duringReplay { h.controller.pause() }
        assertEquals(0, h.player.resumes)
        assertEquals(0L, h.player.progress.value)
    }

    @Test
    fun addingNextTrackDuringReplayDoesNotLosePlayOrPersistTheEnd() = runBlocking {
        val h = finishedStreamWithCopy()
        h.duringReplay {
            h.controller.enqueueNext(TrackDetailsDto(id = JsonPrimitive("52"), title = "Added"))
        }
        assertEquals(0L, h.player.progress.value)
        assertEquals(1, h.player.resumes)
        assertEquals("42", h.controller.currentTrack.value?.idString)
        assertEquals(0L, savedPosition(h))
    }

    @Test
    fun completedQueueRestartsOnlyOnExplicitPlay() = runBlocking {
        val h = finiteQueueAt(30_000L)
        finishQueue(h)
        h.controller.play()
        assertEquals(0L, h.player.progress.value)
    }

    @Test
    fun completedQueueSurvivesLateSaveAndColdRestore() = runBlocking {
        val h = finiteQueueAt(30_000L)
        finishQueue(h)
        h.controller.persistNow()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0L, savedPosition(h))
        h.controller.field<CoroutineScope>("scope").cancel()
        val cold = createHarness()
        assertTrue(awaitUntil { cold.controller.isSessionRestored.value })
        assertEquals("local_last", cold.controller.currentTrack.value?.idString)
        assertTrue(cold.player.playCalls.isEmpty())
        cold.controller.play()
        assertTrue(awaitUntil { cold.player.playCalls.any { it.trackId == "local_last" && it.positionMs == 0L } })
    }

    @Test
    fun mediaButtonAtEndHoldsTheQueueAndRepeatsOnlyWhenRequested() = runBlocking {
        for (one in listOf(false, true)) {
            val h = finiteQueueAt(30_000L)
            h.controller.field<MutableStateFlow<PlaylistSource>>("_currentSource").value = PlaylistSource.DEVICE
            h.controller.setRepeatMode(if (one) RepeatMode.ONE else RepeatMode.OFF)
            h.player.isPlaying.value = false
            h.player.playWhenReady = true
            val end = h.player.endGate.offer("local_last", 0L) { h.player.playWhenReady }
            assertTrue(h.controller.hasPendingNaturalEnd())
            h.controller.pauseFromMediaButton("media_button", silent = false)
            assertFalse(h.controller.hasPendingNaturalEnd())
            assertFalse(end.accept())
            assertTrue(h.player.playCalls.isEmpty())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(if (one) 0L else 30_000L, savedPosition(h))
            h.controller.setRepeatMode(if (one) RepeatMode.OFF else RepeatMode.ONE)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(if (one) 30_000L else 0L, savedPosition(h))
            h.controller.seekTo(7_000L)
            h.controller.play()
            assertEquals(7_000L, h.player.progress.value)
            h.controller.setField("waitingForConnection", true)
            assertTrue(h.controller.hasPendingStartForFocusLoss())
            assertFalse(h.controller.hasPendingNaturalEnd())
        }
    }

    @Test
    fun permanentLossInvalidatesTheQueuedEndAndNetworkRecovery() = runBlocking {
        val h = finiteQueueAt(30_000L)
        h.player.isPlaying.value = false
        h.player.playWhenReady = true
        val end = com.korenskoy.yandexmusic.data.repository.TrackEndGate()
            .offer("local_last", 0L) { h.player.activePlayerState.value.playWhenReady }
        assertTrue(h.controller.hasPendingStartForFocusLoss())
        h.controller.pauseForFocus(StopCause.FOCUS_LOST, silent = true)
        assertFalse(end.accept())
        assertFalse(h.controller.hasPendingStartForFocusLoss())
        h.controller.setField("waitingForConnection", true)
        h.controller.setField("waitingForNext", true)
        assertTrue(h.controller.hasPendingStartForFocusLoss())
        h.controller.pauseForFocus(StopCause.FOCUS_LOST, silent = true)
        assertFalse(h.controller.waitingForNetwork)
        assertFalse(h.controller.field<Boolean>("waitingForNext"))
        assertFalse(h.controller.hasPendingStartForFocusLoss())
    }

    @Test
    fun lastMillisecondAndRejectedEndPreserveThePause() = runBlocking {
        val h = finiteQueueAt(29_999L)
        h.player.trackEndedEvent.emit(TrackEndSignal("local_last", 1L) { error("early end") })
        h.player.trackEndedEvent.emit(TrackEndSignal("local_last", 0L) { false })
        shadowOf(Looper.getMainLooper()).idle()
        h.controller.pause()
        assertEquals(29_999L, savedPosition(h))
        h.controller.play()
        assertEquals(29_999L, h.player.progress.value)
    }

    @Test
    fun spokenCompletionDoesNotChangeBookmarks() = runBlocking {
        for (type in listOf("podcast-episode", "audiobook")) {
            val h = finiteQueueAt(30_000L, type)
            h.controller.field<MutableStateFlow<PlaylistSource>>("_currentSource").value = PlaylistSource.LIBRARY
            finishQueue(h)
            assertEquals(30_000L, savedPosition(h))
            h.controller.field<CoroutineScope>("scope").cancel()
        }
    }

    @Test
    fun repeatedIdAtEndKeepsItsOccurrenceAndRestartsAtZero() = runBlocking {
        val h = finiteQueueAt(30_000L)
        val track = requireNotNull(h.controller.currentTrack.value)
        h.controller.playTrack(track.idString, listOf(track, track), PlaylistSource.DEVICE, queueIndex = 1)
        assertTrue(awaitUntil { h.player.playCalls.isNotEmpty() })
        h.player.progress.value = 30_000L
        h.player.trackEndedEvent.emit(TrackEndSignal(track.idString, 0L) { true })
        assertTrue(awaitUntil { !h.player.isPlaying.value })
        assertEquals(0L, savedPosition(h))
        assertEquals(1, h.controller.field<PlaybackStateStore>("stateStore").load()?.currentIndex)
    }

    @Test
    fun seekAfterNaturalStopSupersedesRestart() = runBlocking {
        val h = finiteQueueAt(30_000L)
        finishQueue(h)
        h.controller.seekTo(18_000L)
        h.controller.play()
        assertEquals(18_000L, h.player.progress.value)
    }

    private fun mediaTrack() = TrackDetailsDto(
        id = JsonPrimitive("local_77"), title = "Device", durationMs = 30_000,
        localUri = "content://media/external_primary/audio/media/77"
    )

    @Test
    fun deniedMediaAccessKeepsQueueAndPositionUntilExplicitPlay() = runBlocking {
        shadowOf(context).denyPermissions(LocalMusicRepository.PERMISSION)
        val h = createHarness()
        assertTrue(awaitUntil { h.controller.isSessionRestored.value })
        val track = mediaTrack()
        val next = TrackDetailsDto(id = JsonPrimitive("local_next"), localUri = "file:///next.mp3")
        setCurrentQueue(h.controller, listOf(track, next), track)
        h.controller.field<MutableStateFlow<Long>>("restoredPositionMs").value = 6_374L
        repeat(2) {
            h.controller.play()
            assertTrue(awaitUntil { !h.controller.isStarting.value || h.player.playCalls.isNotEmpty() })
            assertTrue("No decoder start for inaccessible audio", h.player.playCalls.isEmpty())
            assertFalse(h.controller.isPlaying.value)
            assertEquals(track.idString, h.controller.currentTrack.value?.idString)
        }
        h.controller.persistNow()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(6_374L, savedPosition(h))
        h.controller.field<CoroutineScope>("scope").cancel()
        val cold = createHarness()
        assertTrue(awaitUntil { cold.controller.isSessionRestored.value && cold.controller.progress.value == 6_374L })
        assertEquals(listOf(track.idString, next.idString), cold.controller.currentPlaylist.value.map { it.idString })
        shadowOf(context).grantPermissions(LocalMusicRepository.PERMISSION)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(cold.player.playCalls.isEmpty())
        cold.controller.play()
        assertTrue(awaitUntil { cold.player.playCalls.isNotEmpty() })
        assertEquals(PlayCall(track.idString, track.localUri!!, 6_374L), cold.player.playCalls.single())
    }

    @Test
    fun mediaPermissionLostDuringOpenDoesNotSkipIntoAnotherSource() = runBlocking {
        shadowOf(context).grantPermissions(LocalMusicRepository.PERMISSION)
        val h = createHarness()
        assertTrue(awaitUntil { h.controller.isSessionRestored.value })
        val track = mediaTrack()
        val other = TrackDetailsDto(id = JsonPrimitive("42"))
        setCurrentQueue(h.controller, listOf(track, other), track)
        h.controller.field<MutableStateFlow<Long>>("restoredPositionMs").value = 6_374L
        h.controller.play()
        assertTrue(awaitUntil { h.player.playCalls.size == 1 })
        shadowOf(context).denyPermissions(LocalMusicRepository.PERMISSION)
        h.player.progress.value = 0L
        h.player.playbackErrorEvent.emit(PlaybackFailure(track.idString, 0L, "ERROR_CODE_IO_UNSPECIFIED"))
        assertTrue(awaitUntil { h.player.currentTrackId.value == null || h.controller.currentTrack.value != track })
        assertEquals(track.idString, h.controller.currentTrack.value?.idString)
        assertTrue(awaitUntil { !h.controller.isPlaying.value && h.controller.progress.value == 6_374L })
        assertEquals(6_374L, savedPosition(h))
        assertEquals(0, h.resolveCalls.get())
    }

    @Test
    fun missingFileWithLibraryAccessStillAdvancesToTheNextTrack() = runBlocking {
        shadowOf(context).grantPermissions(LocalMusicRepository.PERMISSION)
        val h = createHarness()
        assertTrue(awaitUntil { h.controller.isSessionRestored.value })
        val track = mediaTrack()
        val next = TrackDetailsDto(id = JsonPrimitive("42"))
        setCurrentQueue(h.controller, listOf(track, next), track)
        h.controller.play()
        assertTrue(awaitUntil { h.player.playCalls.size == 1 })
        h.player.playbackErrorEvent.emit(PlaybackFailure(track.idString, 0L, "ERROR_CODE_IO_FILE_NOT_FOUND"))
        assertTrue(awaitUntil { h.controller.currentTrack.value?.idString == next.idString })
    }

    @Test
    fun mediaAccessCheckCannotStopANewerDocumentSelection() = runBlocking {
        shadowOf(context).denyPermissions(LocalMusicRepository.PERMISSION)
        val h = createHarness()
        assertTrue(awaitUntil { h.controller.isSessionRestored.value })
        val track = mediaTrack()
        val document = TrackDetailsDto(
            id = JsonPrimitive("local_doc"), title = "Folder", localUri = "content://com.android.externalstorage.documents/document/primary%3AMusic"
        )
        val queue = listOf(track, document)
        setCurrentQueue(h.controller, queue, track)
        h.controller.play()
        h.controller.playTrack(document.idString, queue, crossfade = false)
        assertTrue(awaitUntil { h.player.currentTrackId.value == document.idString })
        h.player.playbackErrorEvent.emit(PlaybackFailure(track.idString, 0L, "ERROR_CODE_IO_UNSPECIFIED"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(document.idString, h.controller.currentTrack.value?.idString)
        assertEquals(document.idString, h.player.currentTrackId.value)
        assertTrue(h.player.isPlaying.value)
    }

    @Test
    fun deniedMediaCheckHonoursASeekToZeroWhileOpening() = runBlocking {
        shadowOf(context).denyPermissions(LocalMusicRepository.PERMISSION)
        val h = createHarness()
        assertTrue(awaitUntil { h.controller.isSessionRestored.value })
        val track = mediaTrack()
        setCurrentQueue(h.controller, listOf(track), track)
        h.controller.field<MutableStateFlow<Long>>("restoredPositionMs").value = 6_374L
        h.controller.play()
        h.controller.seekTo(0L)
        assertTrue(awaitUntil { !h.controller.isStarting.value })
        assertTrue(h.player.playCalls.isEmpty())
        assertEquals(0L, savedPosition(h))
    }

    @Test
    fun revokedMediaAccessDoesNotUndoAnExplicitSeekToZero() = runBlocking {
        shadowOf(context).grantPermissions(LocalMusicRepository.PERMISSION)
        val h = createHarness()
        assertTrue(awaitUntil { h.controller.isSessionRestored.value })
        val track = mediaTrack()
        setCurrentQueue(h.controller, listOf(track), track)
        h.controller.field<MutableStateFlow<Long>>("restoredPositionMs").value = 6_374L
        h.controller.play()
        assertTrue(awaitUntil { h.player.currentTrackId.value == track.idString })
        h.controller.seekTo(0L)
        shadowOf(context).denyPermissions(LocalMusicRepository.PERMISSION)
        h.player.playbackErrorEvent.emit(PlaybackFailure(track.idString, 0L, "ERROR_CODE_IO_NO_PERMISSION"))
        assertTrue(awaitUntil { h.player.currentTrackId.value == null })
        assertEquals(0L, savedPosition(h))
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

    private fun playbackFocus(h: Harness) = FocusPolicy(object : FocusPolicy.Actions {
        override fun request() = android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        override fun abandon() = Unit
        override fun wantsToPlay() = h.controller.hasPlaybackIntent()
        override fun hasPendingStart() = h.controller.hasPendingStartForFocusLoss()
        override fun pause(cause: StopCause) {
            h.controller.pauseForFocus(cause, silent = true)
        }
        override fun resume() = h.controller.play()
        override fun duck(on: Boolean) = Unit
    })

    private suspend fun mutedAtNaturalEnd(last: Boolean = false): Harness {
        val h = finiteQueueAt(30_000L)
        val first = requireNotNull(h.controller.currentTrack.value)
        if (!last) {
            val next = first.copy(id = JsonPrimitive("local_next"), localUri = "file:///next.mp3")
            val third = first.copy(id = JsonPrimitive("local_third"), localUri = "file:///third.mp3")
            setCurrentQueue(h.controller, listOf(first, next, third), first)
        }
        h.player.isPlaying.value = false
        h.player.playWhenReady = true
        val end = h.player.endGate.offer(first.idString, 0L) { h.player.playWhenReady }
        h.controller.onMediaMute(true)
        h.player.trackEndedEvent.emit(end)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(h.player.playCalls.isEmpty())
        return h
    }

    @Test
    fun muteBeforeQueuedEndContinuesExactlyOnceOnUnmute() = runBlocking {
        val h = mutedAtNaturalEnd()
        h.controller.onMediaMute(true)
        h.controller.onMediaMute(false)
        h.controller.onMediaMute(false)
        assertTrue(awaitUntil { h.player.playCalls.isNotEmpty() })
        assertEquals(listOf("local_next"), h.player.playCalls.map { it.trackId })
        assertEquals(0, h.player.resumes)
    }

    @Test
    fun muteBeforeLastEndDoesNotWrapAnExhaustedQueue() = runBlocking {
        val h = mutedAtNaturalEnd(last = true)
        h.controller.onMediaMute(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0L, savedPosition(h))
        assertTrue(h.player.playCalls.isEmpty())
        assertEquals(0, h.player.resumes)
    }

    @Test
    fun manualPauseWhileMutedAtEndCancelsTheNextTrack() = runBlocking {
        val h = mutedAtNaturalEnd()
        h.controller.pause()
        h.controller.onMediaMute(false)
        assertTrue(h.player.playCalls.isEmpty())
        assertEquals(0, h.player.resumes)
    }

    @Test
    fun seekOnTheSameItemInvalidatesMutedEnd() = runBlocking {
        val h = mutedAtNaturalEnd()
        h.player.endGate.reset()
        h.controller.seekTo(500L)
        h.controller.onMediaMute(false)
        assertTrue(h.player.playCalls.isEmpty())
        assertEquals(0, h.player.resumes)
    }

    @Test
    fun slowFallbackRetainsTheExistingFocusListenerUntilCancelled() = runBlocking {
        val (h, request) = waitingForStream()
        val release = h.controller.field<CoroutineScope>("scope").launch {
            h.controller.awaitPendingPlayback()
        }
        shadowOf(Looper.getMainLooper()).idleFor(900, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertFalse("Focus was released during fallback", release.isCompleted)
        h.controller.pause()
        finishLateRequest(h, request)
        assertTrue(awaitUntil { release.isCompleted })
    }

    private suspend fun waitingForStream(hq: Boolean = false): Pair<Harness, Continuation<*>> {
        val pending = AtomicReference<Continuation<*>?>()
        val h = createHarness(pendingStream = pending)
        assertTrue(awaitUntil { h.controller.isSessionRestored.value && h.controller.linkState.value == LinkState.GOOD })
        val track = TrackDetailsDto(id = JsonPrimitive("2345"), title = "Stream")
        setCurrentQueue(h.controller, listOf(track), track)
        h.player.currentTrackId.value = track.idString
        h.player.progress.value = 41_000L
        if (hq) {
            h.preload.field<MutableMap<String, TrackPreloadManager.StreamQuality>>("qualities")[track.idString] =
                TrackPreloadManager.StreamQuality("flac", 900)
        }
        h.player.playbackErrorEvent.emit(PlaybackFailure(track.idString, 41_000L, "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED"))
        assertTrue("No fallback request", awaitUntil { pending.get() != null })
        val attempts = if (hq) "degradedToHqIds" else "degradedToLightIds"
        assertTrue(track.idString in h.controller.field<Set<String>>(attempts))
        return h to requireNotNull(pending.get())
    }

    private suspend fun finishLateRequest(h: Harness, request: Continuation<*>) {
        val pending = h.controller.field<Job>("currentPlayJob")
        request.resumeWith(Result.failure(java.io.IOException("late stream response")))
        assertTrue(awaitUntil { pending.isCompleted })
        assertEquals("Stale response retried playback", 1, h.resolveCalls.get())
        assertTrue(h.player.playCalls.isEmpty())
        assertFalse(h.controller.hasPlaybackIntent())
    }

    @Test
    fun permanentLossDuringLightStreamLookupPreventsAnyFurtherRetry() = runBlocking {
        val (h, request) = waitingForStream()
        val policy = playbackFocus(h)
        assertTrue(policy.requestBeforePlay())
        policy.onFocusChange(android.media.AudioManager.AUDIOFOCUS_LOSS)
        finishLateRequest(h, request)
        assertFalse(policy.resumeOnGain)
    }

    @Test
    fun muteDuringHqLookupCancelsItAndUnmutesOnce() = runBlocking {
        val (h, request) = waitingForStream(hq = true)
        h.controller.onMediaMute(true)
        finishLateRequest(h, request)
        h.controller.onMediaMute(false)
        h.controller.onMediaMute(false)
        assertEquals(1, h.player.resumes)
    }

    @Test
    fun temporaryLossDuringStreamLookupWaitsForGain() = runBlocking {
        val (h, request) = waitingForStream()
        val policy = playbackFocus(h)
        assertTrue(policy.requestBeforePlay())
        policy.onFocusChange(android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        finishLateRequest(h, request)
        assertTrue(policy.resumeOnGain)
        assertEquals(0, h.player.resumes)
        policy.onFocusChange(android.media.AudioManager.AUDIOFOCUS_GAIN)
        policy.onFocusChange(android.media.AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(1, h.player.resumes)
    }

    @Test
    fun headUnitSleepCancelsStreamLookupEvenWhenAwakeBeforeReply() = runBlocking {
        val (h, request) = waitingForStream()
        sleepAndWake(h)
        finishLateRequest(h, request)
    }

    private suspend fun stoppedRadio(): Harness {
        val h = createHarness()
        assertTrue(awaitUntil { h.controller.isSessionRestored.value && h.controller.linkState.value == LinkState.GOOD })
        val track = TrackDetailsDto(id = JsonPrimitive("radio_detskoe_radio"), title = "Detskoe Radio", isRadio = true)
        setCurrentQueue(h.controller, listOf(track), track)
        h.player.currentTrackId.value = track.idString
        return h
    }

    private suspend fun radioWaitingToReconnect(): Harness {
        val h = stoppedRadio()
        val track = requireNotNull(h.controller.currentTrack.value)
        h.player.playbackErrorEvent.emit(PlaybackFailure(track.idString, 5_000L, "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED"))
        assertTrue(awaitUntil { h.controller.field<Job?>("radioRetryJob")?.isActive == true })
        return h
    }

    @Test
    fun radioEndOfInputReconnectsToTheSameStationButNextStillChangesIt() = runBlocking {
        val h = stoppedRadio()
        val station = requireNotNull(h.controller.currentTrack.value)
        h.player.trackEndedEvent.emit(TrackEndSignal(station.idString, 0L) { true })
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(station.idString, h.controller.currentTrack.value?.idString)
        assertTrue(h.controller.radioReconnectPending)
        shadowOf(Looper.getMainLooper()).idleFor(2, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals(listOf(station.idString), h.player.playCalls.map { it.trackId })
        h.controller.playNext()
        assertTrue(awaitUntil { h.controller.currentTrack.value?.idString != station.idString })
    }

    @Test
    fun radioCannotBorrowAnExtraSongRetryAfterItsLastAttempt() = runBlocking {
        val h = stoppedRadio()
        h.controller.setField("radioRetryCount", PlaybackQueue.MAX_RADIO_RETRIES)
        val station = requireNotNull(h.controller.currentTrack.value)
        h.player.playbackErrorEvent.emit(PlaybackFailure(station.idString, 0L, "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED"))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(h.controller.radioReconnectPending)
        assertNull(h.player.currentTrackId.value)
        assertEquals(station.idString, h.controller.currentTrack.value?.idString)
        assertFalse(h.controller.waitingForNetwork)
        h.controller.play()
        assertTrue(awaitUntil { h.player.playCalls.size == 1 })
    }

    @Test
    fun radioOfflineFailureWaitsForConnectivityWithoutHoldingARetry() = runBlocking {
        val h = stoppedRadio()
        val station = requireNotNull(h.controller.currentTrack.value)
        setNetworkOnline(false)
        shadowOf(Looper.getMainLooper()).idle()
        h.player.playbackErrorEvent.emit(PlaybackFailure(station.idString, 0L, "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED"))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(h.controller.radioReconnectPending)
        assertTrue(h.controller.waitingForNetwork)
        shadowOf(Looper.getMainLooper()).idleFor(15, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue(h.player.playCalls.isEmpty())
        setNetworkOnline(true)
        assertTrue(awaitUntil { h.player.playCalls.size == 1 })
        assertEquals(station.idString, h.player.playCalls.single().trackId)
    }

    @Test
    fun radioRetryDoesNotRestartARecoveredBufferingPlayer() = runBlocking {
        val h = stoppedRadio()
        val station = requireNotNull(h.controller.currentTrack.value)
        h.player.isPlaying.value = true
        h.player.isBuffering.value = true
        h.player.playbackErrorEvent.emit(PlaybackFailure(station.idString, 0L, "BUFFERING_TIMEOUT"))
        assertTrue(awaitUntil { h.controller.radioReconnectPending })
        h.player.isBuffering.value = false
        h.player.soundingTrackId.value = station.idString
        shadowOf(Looper.getMainLooper()).idleFor(2, java.util.concurrent.TimeUnit.SECONDS)
        assertFalse(h.controller.radioReconnectPending)
        assertTrue("An already audible station restarted", h.player.playCalls.isEmpty())
    }

    @Test
    fun radioRetryLosesNetworkDuringBackoffThenListenerCancels() = runBlocking {
        val h = radioWaitingToReconnect()
        setNetworkOnline(false)
        shadowOf(Looper.getMainLooper()).idleFor(2, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue(h.player.playCalls.isEmpty())
        assertTrue(h.controller.waitingForNetwork)
        h.controller.pause()
        setNetworkOnline(true)
        shadowOf(Looper.getMainLooper()).idleFor(5, java.util.concurrent.TimeUnit.SECONDS)
        assertFalse(h.controller.waitingForNetwork)
        assertTrue(h.player.playCalls.isEmpty())
    }

    @Test
    fun radioBriefBurstsCannotResetTheRetryLimit() = runBlocking {
        val h = stoppedRadio()
        val station = requireNotNull(h.controller.currentTrack.value)
        repeat(PlaybackQueue.MAX_RADIO_RETRIES + 1) {
            h.player.isPlaying.value = false
            h.player.soundingTrackId.value = null
            h.player.playbackErrorEvent.emit(PlaybackFailure(station.idString, 0L, "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED"))
            shadowOf(Looper.getMainLooper()).idleFor(7, java.util.concurrent.TimeUnit.SECONDS)
        }
        assertFalse(h.controller.radioReconnectPending)
        assertEquals(PlaybackQueue.MAX_RADIO_RETRIES, h.player.playCalls.size)
    }

    @Test
    fun radioTransientLossAfterEofReopensTheStationOnlyAfterGain() = runBlocking {
        val h = stoppedRadio()
        val station = requireNotNull(h.controller.currentTrack.value)
        val policy = playbackFocus(h)
        assertTrue(policy.requestBeforePlay())
        h.player.trackEndedEvent.emit(TrackEndSignal(station.idString, 0L) { true })
        shadowOf(Looper.getMainLooper()).idle()
        policy.onFocusChange(android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        shadowOf(Looper.getMainLooper()).idleFor(3, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue(h.player.playCalls.isEmpty())
        policy.onFocusChange(android.media.AudioManager.AUDIOFOCUS_GAIN)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(station.idString), h.player.playCalls.map { it.trackId })
    }

    @Test
    fun radioDuplicateFailureCannotReplaceAnExistingReconnect() = runBlocking {
        val h = radioWaitingToReconnect()
        val station = requireNotNull(h.controller.currentTrack.value)
        shadowOf(Looper.getMainLooper()).idleFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        h.player.playbackErrorEvent.emit(PlaybackFailure(station.idString, 0L, "BUFFERING_TIMEOUT"))
        shadowOf(Looper.getMainLooper()).idleFor(1_200, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertEquals(listOf(station.idString), h.player.playCalls.map { it.trackId })
        assertFalse(h.controller.radioReconnectPending)
    }

    @Test
    fun radioStopRejectsLateFailureUntilPlay() = runBlocking {
        val h = stoppedRadio()
        val station = requireNotNull(h.controller.currentTrack.value)
        h.controller.setField("radioRetryCount", PlaybackQueue.MAX_RADIO_RETRIES)
        repeat(2) {
            h.player.playbackErrorEvent.emit(PlaybackFailure(station.idString, 0L, "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED"))
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertFalse(h.controller.radioReconnectPending)
        assertTrue(h.player.playCalls.isEmpty())
        h.controller.play()
        assertTrue(awaitUntil { h.player.playCalls.size == 1 })
    }

    @Test
    fun radioStableProgressRestoresTheRetryBudget() = runBlocking {
        val h = radioWaitingToReconnect()
        shadowOf(Looper.getMainLooper()).idleFor(2, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals(1, h.controller.field<Int>("radioRetryCount"))
        repeat(16) {
            h.player.progress.value += 1_000L
            shadowOf(Looper.getMainLooper()).idleFor(1, java.util.concurrent.TimeUnit.SECONDS)
        }
        assertEquals(0, h.controller.field<Int>("radioRetryCount"))
        assertEquals(1, h.player.playCalls.size)
    }

    @Test
    fun radioRetryAndLateEndCannotOverrideANewSource() = runBlocking {
        val h = radioWaitingToReconnect()
        val station = requireNotNull(h.controller.currentTrack.value)
        val local = TrackDetailsDto(id = JsonPrimitive("local_next"), title = "Next", localUri = "file:///next.mp3")
        h.controller.playTrack(local.idString, listOf(local), PlaylistSource.LIBRARY)
        h.player.trackEndedEvent.emit(TrackEndSignal(station.idString, 0L) { error("Stale station EOF") })
        h.player.playbackErrorEvent.emit(PlaybackFailure(station.idString, 0L, "BUFFERING_TIMEOUT"))
        shadowOf(Looper.getMainLooper()).idleFor(3, java.util.concurrent.TimeUnit.SECONDS)
        assertFalse(h.controller.radioReconnectPending)
        assertEquals(local.idString, h.controller.currentTrack.value?.idString)
        assertEquals(listOf(local.idString), h.player.playCalls.map { it.trackId })
    }

    private suspend fun waitingRadio(): Harness {
        val h = stoppedRadio()
        val station = requireNotNull(h.controller.currentTrack.value)
        setNetworkOnline(false)
        shadowOf(Looper.getMainLooper()).idle()
        h.player.playbackErrorEvent.emit(PlaybackFailure(station.idString, 0L, "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED"))
        assertTrue(awaitUntil { h.controller.waitingForNetwork })
        return h
    }

    @Test
    fun radioNetworkReturnDuringCallKeepsOnePendingStartUntilTheRouteIsFree() = runBlocking {
        val h = waitingRadio()
        val bridge = h.controller.field<AudioFocusBridge>("audioFocusBridge")
        var call = true
        var requests = 0
        bridge.attach({ requests++; true }, {}, {}, { call })
        setNetworkOnline(true)
        assertTrue(awaitUntil { h.controller.linkState.value == LinkState.GOOD })
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("The network callback consumed the request during a call", h.controller.waitingForNetwork)
        assertEquals(0, requests)
        assertTrue(h.player.playCalls.isEmpty())
        call = false
        repeat(2) { h.controller.resumeIfConnected() }
        assertTrue(awaitUntil { h.player.playCalls.size == 1 })
        assertEquals(1, requests)
        assertFalse(h.controller.waitingForNetwork)
    }

    @Test
    fun radioNetworkReturnAfterServiceDetachCannotPlayWithoutFocus() = runBlocking {
        val h = waitingRadio()
        val bridge = h.controller.field<AudioFocusBridge>("audioFocusBridge")
        bridge.attach({ true }, {}, {})
        bridge.detach()
        setNetworkOnline(true)
        assertTrue(awaitUntil { h.controller.linkState.value == LinkState.GOOD })
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("No service was left to acquire audio focus", h.player.playCalls.isEmpty())
        assertFalse(h.controller.waitingForNetwork)
        bridge.attach({ true }, {}, {})
        h.controller.play()
        assertTrue(awaitUntil { h.player.playCalls.size == 1 })
    }

    @Test
    fun radioNetworkCallEndAfterManualPauseDoesNotStart() = runBlocking {
        val h = waitingRadio()
        val bridge = h.controller.field<AudioFocusBridge>("audioFocusBridge")
        var call = true
        bridge.attach({ true }, {}, {}, { call })
        setNetworkOnline(true)
        assertTrue(awaitUntil { h.controller.linkState.value == LinkState.GOOD })
        h.controller.pause()
        call = false
        h.controller.resumeIfConnected()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(h.player.playCalls.isEmpty())
        assertFalse(h.controller.waitingForNetwork)
    }

    @Test
    fun radioNetworkWaitCannotOutliveServiceEvenAfterReattachment() = runBlocking {
        val h = waitingRadio()
        assertEquals(1, h.player.radioStops)
        h.controller.onPlaybackServiceStopping()
        assertFalse(h.controller.waitingForNetwork)
        val bridge = h.controller.field<AudioFocusBridge>("audioFocusBridge")
        bridge.detach()
        bridge.attach({ true }, {}, {})
        setNetworkOnline(true)
        assertTrue(awaitUntil { h.controller.linkState.value == LinkState.GOOD })
        assertTrue(h.player.playCalls.isEmpty())
        h.controller.play()
        assertTrue(awaitUntil { h.player.playCalls.size == 1 })
    }

    @Test
    fun radioServiceStoppingSilencesPlaybackAndCancelsAnyRetry() = runBlocking {
        val h = radioWaitingToReconnect()
        h.player.isPlaying.value = true
        h.controller.onPlaybackServiceStopping()
        assertFalse(h.player.isPlaying.value)
        assertFalse(h.controller.radioReconnectPending)
        shadowOf(Looper.getMainLooper()).idleFor(8, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue(h.player.playCalls.isEmpty())
        assertEquals(1, h.player.radioStops)
    }

    @Test
    fun radioNetworkReturnDoesNotTakeSoundBackFromAnotherPlayer() = runBlocking {
        val h = stoppedRadio()
        val station = requireNotNull(h.controller.currentTrack.value)
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        setNetworkOnline(false)
        shadowOf(Looper.getMainLooper()).idle()
        h.player.playbackErrorEvent.emit(PlaybackFailure(station.idString, 0L, "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED"))
        assertTrue(awaitUntil { h.controller.waitingForNetwork })
        shadowOf(audio).setIsMusicActive(true)
        try {
            setNetworkOnline(true)
            assertTrue(awaitUntil { h.controller.linkState.value == LinkState.GOOD })
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(h.controller.waitingForNetwork)
            assertTrue("Automatic reconnect took over the other player", h.player.playCalls.isEmpty())
            h.controller.play()
            assertTrue(awaitUntil { h.player.playCalls.size == 1 })
        } finally {
            shadowOf(audio).setIsMusicActive(false)
        }
    }

    private fun sleepAndWake(h: Harness) {
        val bridge = h.controller.field<AudioFocusBridge>("audioFocusBridge")
        val wake = DeviceWake(context, { h.controller }, fakeSettings(0), bridge, { 5_000L }) { _, _ ->
            error("A short sleep should not trigger automatic startup")
        }
        wake.dispatchForTest(Intent("com.dudu.acc.off"))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(bridge.headUnitAsleep)
        wake.dispatchForTest(Intent(Intent.ACTION_SCREEN_ON))
        assertFalse(bridge.headUnitAsleep)
    }

    @Test
    fun lateRadioFailureCannotUndoALongLivedPause() = runBlocking {
        val h = radioWaitingToReconnect()
        h.controller.pause()
        assertFalse(h.controller.radioReconnectPending)
        val track = requireNotNull(h.controller.currentTrack.value)
        h.player.playbackErrorEvent.emit(PlaybackFailure(track.idString, 0L, "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED"))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("Paused station rearmed a retry", h.controller.radioReconnectPending)
        h.controller.play()
        h.player.playbackErrorEvent.emit(PlaybackFailure(track.idString, 0L, "RESUME_IDLE"))
        assertTrue(awaitUntil { h.controller.radioReconnectPending })
    }

    @Test
    fun phoneScreenOffDoesNotCancelBackgroundRadioRetry() = runBlocking {
        val h = radioWaitingToReconnect()
        val bridge = h.controller.field<AudioFocusBridge>("audioFocusBridge")
        val wake = DeviceWake(context, { h.controller }, fakeSettings(0), bridge, { 5_000L }) { _, _ ->
            error("Screen off is not a startup signal")
        }
        wake.dispatchForTest(Intent(Intent.ACTION_SCREEN_OFF))
        shadowOf(Looper.getMainLooper()).idleFor(2, java.util.concurrent.TimeUnit.SECONDS)
        assertFalse(bridge.headUnitAsleep)
        assertEquals(listOf("radio_detskoe_radio"), h.player.playCalls.map { it.trackId })
    }

    @Test
    fun radioReconnectCannotStartUnderMuteAndUnmutesOnce() = runBlocking {
        val h = radioWaitingToReconnect()
        h.controller.onMediaMute(true)
        shadowOf(Looper.getMainLooper()).idleFor(2, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue("Radio reopened while muted", h.player.playCalls.isEmpty())
        assertFalse(h.controller.radioReconnectPending)
        h.controller.onMediaMute(false)
        h.controller.onMediaMute(false)
        assertEquals(1, h.player.resumes + h.player.playCalls.size)
    }

    @Test
    fun shortHeadUnitSleepCancelsRadioRetry() = runBlocking {
        val h = radioWaitingToReconnect()
        sleepAndWake(h)
        shadowOf(Looper.getMainLooper()).idleFor(2, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue("Old radio retry survived ignition off/on", h.player.playCalls.isEmpty())
        assertFalse(h.controller.hasPendingStartForFocusLoss())
    }

    private suspend fun waitingForNetwork(next: Boolean): Harness {
        val h = finiteQueueAt(5_000L)
        val track = requireNotNull(h.controller.currentTrack.value)
        val upcoming = TrackDetailsDto(id = JsonPrimitive("local_next"), title = "Next", localUri = "file:///next.mp3")
        setCurrentQueue(h.controller, listOf(track, upcoming), track)
        h.player.isPlaying.value = false
        h.controller.field<MutableStateFlow<LinkState>>("_linkState").value = LinkState.WEAK
        shadowOf(Looper.getMainLooper()).idle()
        h.controller.setField("waitingForConnection", true)
        h.controller.setField("waitingForNext", next)
        return h
    }

    private fun reconnect(h: Harness) {
        h.controller.field<MutableStateFlow<LinkState>>("_linkState").value = LinkState.GOOD
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun unmuteAfterReconnectionAdvancesToWaitingTrackExactlyOnce() = runBlocking {
        val h = waitingForNetwork(next = true)
        h.controller.onMediaMute(true)
        reconnect(h)
        assertTrue(h.player.playCalls.isEmpty())
        assertEquals(0, h.player.resumes)
        h.controller.onMediaMute(false)
        h.controller.onMediaMute(false)
        assertTrue("Lost the pending next track", awaitUntil { h.player.playCalls.isNotEmpty() })
        assertEquals(listOf("local_next"), h.player.playCalls.map { it.trackId })
        assertEquals(0, h.player.resumes)
    }

    @Test
    fun unmuteBeforeReconnectionPreservesTheWaitForThisItem() = runBlocking {
        val h = waitingForNetwork(next = false)
        h.controller.onMediaMute(true)
        h.controller.onMediaMute(false)
        assertTrue(h.controller.waitingForNetwork)
        assertEquals(0, h.player.resumes)
        reconnect(h)
        assertEquals(1, h.player.resumes)
        assertTrue(h.player.playCalls.isEmpty())
    }

    @Test
    fun explicitPauseWhileMutedCancelsNetworkReturn() = runBlocking {
        val h = waitingForNetwork(next = true)
        h.controller.onMediaMute(true)
        h.controller.pause()
        reconnect(h)
        h.controller.onMediaMute(false)
        assertFalse(h.controller.waitingForNetwork)
        assertTrue(h.player.playCalls.isEmpty())
        assertEquals(0, h.player.resumes)
    }

    @Test
    fun shortHeadUnitSleepCancelsOfflineReturn() = runBlocking {
        val h = waitingForNetwork(next = true)
        sleepAndWake(h)
        assertFalse("Network recovery survived ignition off/on", h.controller.waitingForNetwork)
        assertFalse(h.controller.field<Boolean>("waitingForNext"))
    }

    @Test
    fun unmuteAfterHeadUnitSleepDoesNotWakeTheOldSession() = runBlocking {
        val h = finiteQueueAt(5_000L)
        h.player.isPlaying.value = true
        h.controller.onMediaMute(true)
        assertFalse(h.player.isPlaying.value)
        val starts = h.player.resumes + h.player.playCalls.size
        sleepAndWake(h)
        h.controller.onMediaMute(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Unmute restarted a session after ignition off", starts, h.player.resumes + h.player.playCalls.size)
    }

    @Test
    fun radioReconnectCannotTakeBackSoundAfterPermanentLoss() = runBlocking {
        val h = radioWaitingToReconnect()
        val policy = playbackFocus(h)
        assertTrue(policy.requestBeforePlay())
        policy.onFocusChange(android.media.AudioManager.AUDIOFOCUS_LOSS)
        shadowOf(Looper.getMainLooper()).idleFor(2, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue("The failed station restarted after permanent loss", h.player.playCalls.isEmpty())
        assertFalse(h.controller.hasPendingStartForFocusLoss())
    }

    @Test
    fun radioReconnectStillRunsOnceWithoutAnInterruption() = runBlocking {
        val h = radioWaitingToReconnect()
        shadowOf(Looper.getMainLooper()).idleFor(2, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals(listOf("radio_detskoe_radio"), h.player.playCalls.map { it.trackId })
        assertFalse(h.controller.hasPendingStartForFocusLoss())
    }

    @Test
    fun radioReconnectIsNotAnIdleGapAndAUserPauseReleasesIt() = runBlocking {
        val h = radioWaitingToReconnect()
        val release = h.controller.field<CoroutineScope>("scope").launch {
            h.controller.awaitPendingPlayback()
        }
        shadowOf(Looper.getMainLooper()).idleFor(900, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertFalse(release.isCompleted)
        assertTrue(h.controller.radioReconnectPending)
        h.controller.pause()
        shadowOf(Looper.getMainLooper()).idleFor(8, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue(release.isCompleted)
        assertFalse(h.controller.radioReconnectPending)
        assertTrue(h.player.playCalls.isEmpty())
    }

    @Test
    fun radioReconnectExplicitPlayConsumesTheRetryOnce() = runBlocking {
        val h = radioWaitingToReconnect()
        shadowOf(Looper.getMainLooper()).idleFor(900, java.util.concurrent.TimeUnit.MILLISECONDS)
        h.controller.play()
        assertTrue(awaitUntil { h.player.playCalls.size == 1 })
        assertFalse(h.controller.radioReconnectPending)
        shadowOf(Looper.getMainLooper()).idleFor(8, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals(1, h.player.playCalls.size)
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

    private fun fakeSettings(reserveMb: Int, smoothPlayback: Boolean = false): SettingsRepository = Proxy.newProxyInstance(
        SettingsRepository::class.java.classLoader,
        arrayOf(SettingsRepository::class.java)
    ) { _, method, _ ->
        when (method.name) {
            "getCrossfadeSeconds" -> MutableStateFlow(0)
            "getPreferredGenres" -> MutableStateFlow(emptySet<String>())
            "getShufflePinned", "getNormalizeVolume", "getSkipExplicit", "getSkipAi" -> MutableStateFlow(false)
            "getSmoothPlayback" -> MutableStateFlow(smoothPlayback)
            "getRoadReserveMb" -> MutableStateFlow(reserveMb)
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
        val endGate = com.korenskoy.yandexmusic.data.repository.TrackEndGate()
        override fun endBeforePause(): TrackEndSignal? {
            val id = currentTrackId.value ?: return null
            if (!playWhenReady || endGate.handled) return null
            return endGate.offer(id, 0L) { !playWhenReady }
        }
        var playWhenReady = false
        override val activePlayerState: StateFlow<ExoPlayer> = MutableStateFlow(unimplemented(ready = { playWhenReady }))
        override fun playTrack(trackId: String, url: String, title: String?, artist: String?, coverUrl: String?, crossfade: Boolean, startPositionMs: Long, albumTitle: String?) {
            playCalls += PlayCall(trackId, url, startPositionMs)
            currentTrackId.value = trackId
            isPlaying.value = true
            soundingTrackId.value = trackId
            progress.value = startPositionMs
        }
        override var bufferedAheadMs = Long.MAX_VALUE
        val sourceSwitches = CopyOnWriteArrayList<String>()
        var deferSourceSwitch = false
        var pendingSwitch: (() -> Boolean)? = null
        override fun switchSource(
            trackId: String, url: String, title: String?, artist: String?, coverUrl: String?, albumTitle: String?,
            onReady: () -> Boolean
        ) {
            if (deferSourceSwitch) pendingSwitch = onReady else if (onReady()) sourceSwitches += url
        }
        override fun prepareNextTrack(trackId: String, url: String, title: String?, artist: String?, coverUrl: String?, albumTitle: String?) = Unit
        override fun setTrackGains(gains: Map<String, Float>) = Unit
        override fun dropStandby() = Unit
        override fun pause() {
            playWhenReady = false
            isPlaying.value = false
        }
        override fun fadeOutAndPause(durationMs: Long) { isPlaying.value = false }
        var resumes = 0
        override fun resume(): Boolean {
            resumes++
            return currentTrackId.value != null
        }
        override fun seekTo(position: Long) { progress.value = position }
        override fun setDucked(ducked: Boolean) = Unit
        override fun setCrossfadeDuration(durationMs: Long) = Unit
        override fun triggerSkipNext() { skipNextEvent.tryEmit(Unit) }
        override fun triggerSkipPrev() { skipPrevEvent.tryEmit(Unit) }
        var radioStops = 0
        override fun stopForRadioPause() {
            radioStops++
            stop()
        }
        override fun stop() { isPlaying.value = false; currentTrackId.value = null; soundingTrackId.value = null }
        override fun release() = Unit
        var item: MediaItem? = null
        private val testPlayer: Player by lazy { unimplemented { item } }
        override fun getPlayer(): Player = testPlayer
    }

    companion object {
        private inline fun <reified T> unimplemented(
            crossinline ready: () -> Boolean = { false },
            crossinline currentItem: () -> MediaItem? = { null }
        ): T = Proxy.newProxyInstance(
            T::class.java.classLoader,
            arrayOf(T::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getCurrentMediaItem" -> currentItem()
                "getPlayWhenReady" -> ready()
                "getPlaybackState" -> Player.STATE_ENDED
                "toString" -> "Unimplemented(${T::class.java.simpleName})"
                "hashCode" -> 0
                "equals" -> false
                else -> throw UnsupportedOperationException("${T::class.java.simpleName}.${method.name}")
            }
        } as T
    }
}
