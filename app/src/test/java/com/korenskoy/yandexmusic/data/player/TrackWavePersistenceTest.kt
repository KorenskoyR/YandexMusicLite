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
import com.korenskoy.yandexmusic.data.download.OfflineCollection
import com.korenskoy.yandexmusic.data.download.OfflineCollections
import com.korenskoy.yandexmusic.data.ai.AiMarks
import com.korenskoy.yandexmusic.data.cache.PlaybackSnapshot
import com.korenskoy.yandexmusic.data.cache.PlaybackStateStore
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.censor.CensorBypassRepository
import com.korenskoy.yandexmusic.data.dto.ArtistBriefDto
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.CreditDto
import com.korenskoy.yandexmusic.data.dto.ErrorDto
import com.korenskoy.yandexmusic.data.dto.LibraryTrackDto
import com.korenskoy.yandexmusic.data.dto.ResponseWrapper
import com.korenskoy.yandexmusic.data.dto.RotorSequenceItemDto
import com.korenskoy.yandexmusic.data.dto.RotorSessionNewRequest
import com.korenskoy.yandexmusic.data.dto.RotorSessionResponseDto
import com.korenskoy.yandexmusic.data.dto.RotorSessionTracksRequest
import com.korenskoy.yandexmusic.data.dto.RotorSettingsDto
import com.korenskoy.yandexmusic.data.dto.RotorStationInfoDto
import com.korenskoy.yandexmusic.data.dto.RotorStationTracksResponseDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.dto.TracksResponseDto
import com.korenskoy.yandexmusic.data.local.LocalMusicRepository
import com.korenskoy.yandexmusic.data.network.NetworkMonitor
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.data.repository.LibraryRepository
import com.korenskoy.yandexmusic.data.repository.LikedArtistsRepository
import com.korenskoy.yandexmusic.data.repository.RadioRepository
import com.korenskoy.yandexmusic.data.reserve.ProtectedCacheWindow
import com.korenskoy.yandexmusic.data.reserve.ReserveEntry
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
import com.korenskoy.yandexmusic.domain.repository.AccountSession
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
        File(context.cacheDir, "road_reserve").deleteRecursively()
        context.getSharedPreferences("wave_tuning_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("wave_history_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        // The Robolectric Room singleton outlives individual methods. A successful play in the
        // previous test must not make a new recommendation look heard or restore the wrong shelf.
        runBlocking {
            val cache = PlaylistCacheManager(context, json)
            cache.saveRecentTrackIds(account.folderName, emptyList())
            cache.saveWaveQueue(account.folderName, emptyList())
            cache.saveLikedArtists(account.folderName, emptyList())
        }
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

    @Test
    fun rotorAlwaysRequestsTracksWithExplicitChildAndContentFlags() = runBlocking {
        val requests = CopyOnWriteArrayList<RotorSessionNewRequest>()
        val api = FakeApi(sessionTracks = listOf(track("16")), onCreateSession = { requests.add(it) })
        val scope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        try {
            val settings = WaveStyle.entries.map { WaveTuning(style = it) to true } + listOf(
                WaveTuning(diversity = WaveDiversity.KIDS) to true,
                WaveTuning(style = WaveStyle.CHANSON) to false
            )
            for ((tuning, explicitAllowed) in settings) {
                val before = requests.size
                val queue = WaveQueue(api, PlaylistCacheManager(context, json), scope, RecentlyPlayed(80), { false }, { account.folderName },
                    tuningProvider = { tuning }, preferredGenresProvider = { setOf("rock") },
                    explicitAllowed = { explicitAllowed }, onFresh = {})
                assertTrue(queue.fetchMoreAwait())
                assertTrue(requests.size > before)
                val body = requests[before]
                assertEquals(tuning.toRotorSeeds(preferredGenres = setOf("rock")), body.seeds)
                val genre = tuning.style.seedTag
                if (genre != null) assertEquals(listOf(genre), body.seeds.filter { it.startsWith("genre:") })
                assertTrue("Rotor must return tracks for every style", body.includeTracksInResponse)
                assertEquals(tuning.isChildMode, body.child)
                assertEquals(tuning.allowExplicit && explicitAllowed, body.allowExplicit)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun emptyStyledSessionDoesNotSilentlyAppendOrdinaryStationTracks() = runBlocking {
        var fallbackCalls = 0
        val api = object : YandexMusicApi by FakeApi() {
            override suspend fun getStationTracks(station: String, queue: String?, settings2: Boolean): ResponseWrapper<RotorStationTracksResponseDto> {
                fallbackCalls++
                return ResponseWrapper(result = RotorStationTracksResponseDto(
                    radioIsAvailable = true,
                    batchId = "ordinary",
                    sequence = listOf(RotorSequenceItemDto(track = track("16")))
                ))
            }
        }
        val scope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        try {
            val queue = WaveQueue(api, PlaylistCacheManager(context, json), scope, RecentlyPlayed(80), { false }, { account.folderName },
                tuningProvider = { WaveTuning(style = WaveStyle.CLASSICAL) }, onFresh = {})
            val previous = track("15")
            queue.switchTo(WaveQueue.MY_WAVE, listOf(previous))
            assertEquals(false, queue.fetchMoreAwait())
            assertEquals(0, fallbackCalls)
            assertEquals(listOf(previous), queue.tracks.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun artistRefreshFailureIsNotAnEmptyCollectionAndPreservesSavedHearts() = runBlocking {
        val artist = ArtistDto(id = JsonPrimitive("82"), name = "Singer")
        val auth = FakeAuthRepository(account)
        val cache = PlaylistCacheManager(context, json)
        cache.saveLikedArtists(account.folderName, listOf(artist))
        val api = object : YandexMusicApi by FakeApi() {
            var answer = ResponseWrapper<JsonElement>(error = ErrorDto(name = "unavailable"))
            override suspend fun getLikedArtistsRaw(userId: String, withTimestamps: Boolean) = answer
        }
        val artists = LikedArtistsRepository(api, auth, LibraryRepository(api, auth, cache), cache, json)
        artists.loadCached()
        assertEquals(setOf("82"), artists.likedIds.value)
        assertFalse("An error body must not clear artist hearts", artists.refresh())
        assertEquals(setOf("82"), artists.likedIds.value)
        api.answer = ResponseWrapper(result = json.parseToJsonElement("""[{"artist":{}}]"""))
        assertFalse(artists.refresh())
        assertEquals(listOf(artist), cache.loadLikedArtists(account.folderName))
        api.answer = ResponseWrapper(result = json.parseToJsonElement("[]"))
        assertTrue(artists.refresh())
        assertTrue(artists.likedIds.value.isEmpty())
        assertTrue(cache.loadLikedArtists(account.folderName).isEmpty())
    }

    @Test
    fun favoriteArtistsRestrictNextSongsPreserveOrdinaryStyleAndNeverReuseRotorFeedback() = runBlocking {
        val tuning = WaveTuning(style = WaveStyle.CLASSICAL, mood = WaveMood.CALM)
        val store = WaveTuningStore(context)
        assertTrue(store.save(account.uid, tuning))
        val artist = ArtistDto(id = JsonPrimitive("82"), name = "Singer")
        val songs = (401..407).map { track(it.toString()).copy(artists = listOf(artist)) }
        val api = object : YandexMusicApi by FakeApi(sessionTracks = (501..515).map { track(it.toString()) }) {
            override suspend fun getLikedArtistsRaw(userId: String, withTimestamps: Boolean): ResponseWrapper<JsonElement> =
                ResponseWrapper(result = json.parseToJsonElement("""[{"artist":{"id":82,"name":"Singer"}}]"""))

            override suspend fun getArtistBriefInfo(artistId: String): ResponseWrapper<ArtistBriefDto> =
                ResponseWrapper(result = ArtistBriefDto(
                    artist = artist,
                    popularTracks = songs + track("408") + track("409").copy(artists = listOf(artist), available = false)
                ))

            override suspend fun getReactionState(
                userId: String, collection: String, session: AccountSession, richTracks: Boolean
            ): ResponseWrapper<TracksResponseDto> {
                assertEquals("dislikes", collection)
                return ResponseWrapper(result = TracksResponseDto(directTracks = listOf(LibraryTrackDto(id = JsonPrimitive("401")))))
            }
        }
        songs.forEach { writeDownloadedTrack(it.idString) }
        writeDownloadedTrack("501")
        val controller = createController(api = api, tuningStore = store)
        assertTrue(awaitUntil { controller.isSessionRestored.value && !controller.isFetchingMoreQueue.value })
        val baseline = (701..714).map { track(it.toString()).copy(localUri = "file:///$it.wav") }
        controller.playTrack("701", baseline, PlaylistSource.VIBE)
        controller.setFavoriteArtistsOnly(true)
        assertTrue(awaitUntil { store.load(account.uid)?.favoriteArtistsOnly == true && !controller.waveRefreshing.value })
        val next = controller.currentPlaylist.value.drop(1)
        assertEquals((402..407).map { it.toString() }.toSet(), next.map { it.idString }.toSet())
        assertTrue(next.all { controller.waveQueue().artistOf(it.idString) == "82" })
        assertNull(controller.waveQueue().activeSessionId)
        assertTrue(next.all { controller.waveQueue().sessionIdOf(it.idString) == null })
        assertEquals("701", controller.currentTrack.value?.idString)
        assertEquals(tuning.copy(favoriteArtistsOnly = true), controller.waveTuning.value)
        controller.setFavoriteArtistsOnly(false)
        assertTrue(awaitUntil { store.load(account.uid) == tuning && !controller.waveRefreshing.value })
        assertEquals(tuning, controller.waveTuning.value)
        assertEquals("501", controller.currentPlaylist.value[1].idString)
        controller.setFavoriteArtistsOnly(false)
        assertFalse(controller.waveRefreshing.value)
    }

    @Test
    fun automaticDownloadsRespectBothFiltersWhileManualChoiceAndMissingMarksRemainPlayable() = runBlocking {
        val tracks = listOf(track("851").copy(contentWarning = "explicit"), track("852"), track("853"))
        tracks.forEach { writeDownloadedTrack(it.idString) }
        val marks = AiMarks({ id ->
            if (id == "852") AiMarks.Answer.Credits(listOf(CreditDto("AI use", "Track produced with AI")))
            else AiMarks.Answer.None
        }, null)
        marks.want("852")
        assertTrue(awaitUntil { marks.isAi("852") })
        val player = FakePlayerRepository()
        val controller = createController(player = player, skipExplicit = true, skipAi = true, aiMarks = marks)
        assertTrue(awaitUntil { controller.isSessionRestored.value })
        controller.playTrack("851", tracks, PlaylistSource.LIBRARY)
        assertTrue(awaitUntil { player.soundingTrackId.value == "851" })
        assertTrue(controller.visibleQueue(0).isEmpty())
        assertEquals(listOf("851"), controller.visibleQueue(1).map { it.idString })
        assertEquals(listOf("851", "853"), controller.visibleQueue(8).map { it.idString })
        controller.playNext(isAuto = true)
        assertTrue(awaitUntil { player.soundingTrackId.value == "853" })
        controller.playTrack("852", tracks.take(2), PlaylistSource.LIBRARY)
        assertTrue(awaitUntil { player.soundingTrackId.value == "852" })
        controller.setRepeatMode(RepeatMode.ALL)
        controller.playNext(isAuto = true)
        assertFalse(player.isPlaying.value)
        assertEquals("852", controller.currentTrack.value?.idString)
        assertEquals(tracks.take(2), controller.currentPlaylist.value)
    }

    @Test
    fun shakeKeepsPausedAudioAndLiveManualQueueThenRestoresItAfterRestart() = runBlocking {
        val old = (100..114).map { track(it.toString()).copy(localUri = "file:///$it.wav") }
        val fresh = (301..315).map { track(it.toString()) }
        writeDownloadedTrack("301")
        val player = FakePlayerRepository()
        val pending = kotlinx.coroutines.CompletableDeferred<Unit>()
        val counter = java.util.concurrent.atomic.AtomicInteger()
        val api = object : YandexMusicApi by FakeApi() {
            @Volatile var shaking = false
            override suspend fun createRotorSession(body: RotorSessionNewRequest): ResponseWrapper<RotorSessionResponseDto> {
                if (!shaking) return FakeApi().createRotorSession(body)
                counter.incrementAndGet()
                pending.await()
                return FakeApi(sessionTracks = fresh).createRotorSession(body)
            }
        }
        val controller = createController(api = api, player = player)
        assertTrue(awaitUntil { controller.isSessionRestored.value && !controller.isFetchingMoreQueue.value })
        controller.playTrack("100", old, PlaylistSource.VIBE)
        assertTrue(awaitUntil { player.soundingTrackId.value == "100" })
        controller.cycleRepeatMode()
        assertEquals(RepeatMode.ONE, controller.repeatMode.value)
        player.progress.value = 80_000L
        controller.pause()
        api.shaking = true
        repeat(5) { controller.shakeWave() }
        assertTrue(awaitUntil { counter.get() > 0 })
        assertEquals(old, controller.currentPlaylist.value)
        controller.enqueueNext(track("180").copy(localUri = "file:///180.wav"))
        pending.complete(Unit)
        val replaced = awaitUntil { controller.currentPlaylist.value.getOrNull(2)?.idString == "301" }
        assertTrue(controller.diag(), replaced)
        assertEquals(1, counter.get())
        assertEquals("100", player.currentTrackId.value)
        assertEquals(80_000L, player.progress.value)
        assertFalse(player.isPlaying.value)
        val expected = listOf("100", "180") + fresh.map { it.idString }
        assertEquals(expected, controller.currentPlaylist.value.map { it.idString })
        controller.persistNow()
        val store = PlaybackStateStore(context, json)
        assertTrue(awaitUntil { store.load()?.manualWaveIds == listOf("180") })
        val second = createController()
        assertTrue(awaitUntil { second.isSessionRestored.value })
        assertEquals(expected, second.currentPlaylist.value.map { it.idString })
        assertEquals(RepeatMode.ONE, second.repeatMode.value)
        second.cycleRepeatMode()
        assertEquals(RepeatMode.OFF, second.repeatMode.value)
        second.playNext(isAuto = true)
        assertEquals("180", second.currentTrack.value?.idString)
    }

    @Test
    fun shakingOutsideWavePreparesShelfButNextStillBelongsToLocalFolder() = runBlocking {
        val old = (151..153).map { track(it.toString()).copy(localUri = "file:///$it.wav") }
        val fresh = (351..365).map { track(it.toString()) }
        writeDownloadedTrack("351")
        val api = object : YandexMusicApi by FakeApi() {
            @Volatile var shaking = false
            override suspend fun createRotorSession(body: RotorSessionNewRequest): ResponseWrapper<RotorSessionResponseDto> {
                return FakeApi(sessionTracks = if (shaking) fresh else emptyList()).createRotorSession(body)
            }
        }
        val controller = createController(api = api)
        assertTrue(awaitUntil { controller.isSessionRestored.value && !controller.isFetchingMoreQueue.value })
        controller.playTrack("151", old, PlaylistSource.DEVICE)
        api.shaking = true
        controller.shakeWave()
        assertTrue(awaitUntil { controller.wavePreview.value.firstOrNull()?.idString == "351" })
        assertEquals(PlaylistSource.DEVICE, controller.currentSource.value)
        assertEquals(old, controller.currentPlaylist.value)
        controller.playNext()
        assertEquals("152", controller.currentTrack.value?.idString)
        controller.playMyVibe()
        assertEquals("351", controller.currentTrack.value?.idString)
    }

    @Test
    fun lastStyleWinsAndAnOlderResponseCannotOverwriteItOrItsSession() = runBlocking {
        val initial = (610..624).map { track(it.toString()).copy(localUri = "file:///$it.wav") }
        val pending = kotlinx.coroutines.CompletableDeferred<Unit>()
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val api = object : YandexMusicApi by FakeApi() {
            override suspend fun createRotorSession(body: RotorSessionNewRequest): ResponseWrapper<RotorSessionResponseDto> {
                val first = when {
                    "genre:classicalmusic" in body.seeds -> {
                        started.complete(Unit)
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            kotlinx.coroutines.withTimeoutOrNull(5_000L) { pending.await() }
                        }
                        710
                    }
                    "genre:shanson" in body.seeds -> 810
                    else -> return FakeApi().createRotorSession(body)
                }
                return ResponseWrapper(result = RotorSessionResponseDto(
                    radioSessionId = "station-$first", batchId = "batch-$first",
                    sequence = (first..first + 13).map { RotorSequenceItemDto(track = track(it.toString())) }
                ))
            }
        }
        writeDownloadedTrack("710")
        writeDownloadedTrack("810")
        val store = WaveTuningStore(context)
        val controller = createController(api = api, tuningStore = store)
        assertTrue(awaitUntil { controller.isSessionRestored.value && !controller.isFetchingMoreQueue.value })
        controller.playTrack("610", initial, PlaylistSource.VIBE)
        controller.setWaveTuning(WaveTuning(style = WaveStyle.CLASSICAL))
        assertTrue(awaitUntil { started.isCompleted })
        assertEquals(initial, controller.currentPlaylist.value)
        val chanson = WaveTuning(style = WaveStyle.CHANSON)
        controller.setWaveTuning(chanson)
        assertTrue(awaitUntil { store.load(account.uid) == chanson })
        pending.complete(Unit)
        assertTrue(awaitUntil { !controller.waveRefreshing.value })
        assertEquals(chanson, controller.waveTuning.value)
        assertEquals("610", controller.currentTrack.value?.idString)
        assertEquals("810", controller.currentPlaylist.value[1].idString)
        assertEquals("station-810", controller.waveQueue().activeSessionId)
        assertEquals("batch-810", controller.waveQueue().batchOf("810"))
        assertNull(controller.waveQueue().batchOf("710"))
    }

    @Test
    fun failedWaveRefreshLeavesPlayingTrackManualNextAndPreviousRecommendationsAlone() = runBlocking {
        val requests = CopyOnWriteArrayList<RotorSessionNewRequest>()
        val controller = createController(api = FakeApi(onCreateSession = { requests.add(it) }))
        assertTrue(awaitUntil { controller.isSessionRestored.value })
        val songs = (101..114).map { track(it.toString()).copy(localUri = "file:///$it.wav") }
        controller.playTrack("101", songs, PlaylistSource.VIBE)
        controller.enqueueNext(track("181").copy(localUri = "file:///181.wav"))
        val before = controller.currentPlaylist.value
        requests.clear()
        controller.restartWaveAfterCurrent()
        assertTrue(awaitUntil { requests.isNotEmpty() && !controller.isFetchingMoreQueue.value && !controller.waveRefreshing.value })
        assertEquals(before.map { it.idString }, controller.currentPlaylist.value.map { it.idString })
        assertEquals("101", controller.currentTrack.value?.idString)
        assertEquals(0, controller.currentIndex.value)
    }

    @Test
    fun weekOfflineOnlyOpensProfileDownloadsAndRevocationStopsPlayback() = runBlocking {
        setNetworkOnline(false)
        val weekAgo = System.currentTimeMillis() - 7L * 86_400_000L
        val owner = account.copy(plusCheckedAt = weekAgo)
        val auth = FakeAuthRepository(owner)
        val kept = OfflineCollections(context, auth)
        kept.ensureLoaded()
        val saved = track("7178")
        val unrelated = track("8178")
        kept.save(OfflineCollection(OfflineCollection.SINGLES_KEY, "test", tracks = listOf(saved)))
        writeDownloadedTrack(saved.idString)
        writeDownloadedTrack(unrelated.idString)
        val player = FakePlayerRepository()
        val controller = createController(auth = auth, player = player, offline = kept)
        assertTrue(awaitUntil { controller.isSessionRestored.value && controller.plusBlocked.value })
        controller.playTrack(saved.idString, listOf(saved), PlaylistSource.SEARCH)
        assertTrue(player.starts.isEmpty())
        controller.playTrack(saved.idString, listOf(saved), PlaylistSource.DOWNLOADS)
        assertTrue(awaitUntil { player.soundingTrackId.value == saved.idString })
        assertTrue(player.startedUrls[saved.idString].orEmpty().startsWith("file:"))
        assertFalse(controller.canPlay(unrelated))
        assertFalse(controller.canPlay(saved.copy(available = false)))
        assertFalse(controller.catalogueAvailable())
        auth.saveOrUpdateAccount(owner.copy(hasPlus = false, activatedWithPlus = true))
        assertTrue(awaitUntil { player.soundingTrackId.value == null && !controller.downloadAccess.value })
        assertFalse(controller.canPlay(saved))
        auth.saveOrUpdateAccount(owner.copy(uid = "313", login = "other"))
        assertFalse(controller.canPlay(saved))
    }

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
        tuningStore: WaveTuningStore = WaveTuningStore(context),
        reserveMb: Int = 0,
        skipExplicit: Boolean = false,
        skipAi: Boolean = false,
        offline: OfflineCollections? = null,
        aiMarks: AiMarks = AiMarks({ AiMarks.Answer.Credits(emptyList()) }, null)
    ): PlaybackController {
        val cache = PlaylistCacheManager(context, json)
        val downloads = TrackDownloadManager(context, client, lazyInit = false)
        val soundMode = SoundMode(flowOf(false), {}, { true })
        val monitor = NetworkMonitor(context).also { monitors += it }
        val bypass = CensorBypassRepository(null, null, json, MutableStateFlow(false), null, null)
        val preload = TrackPreloadManager(api, downloads, client, auth, soundMode, { monitor.isCurrentlyConnected() }, bypass)
        val radio = RadioRepository(context, auth)
        val stateStore = PlaybackStateStore(context, json)
        val settings = fakeSettings(reserveMb, skipExplicit, skipAi)
        val reserve = RoadReserve(context, client, json)
        val journal = PlaybackJournal(now = { 10_000L })
        val localMusic = LocalMusicRepository(context, { emptyList() }, null, { false }, observe = false)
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
            libraryRepository = library,
            offlineCollections = offline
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
        writeDownloadedTrack("102")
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
    fun firstTrackStationRequestAlreadyContainsPreviouslySavedStyle() = runBlocking {
        val requests = CopyOnWriteArrayList<RotorSessionNewRequest>()
        val artistSeed = track("361")
        val station = WaveQueue.trackStation(artistSeed.idString)
        val desired = WaveTuning(style = WaveStyle.CLASSICAL)
        writeDownloadedTrack("361")
        val store = WaveTuningStore(context)
        assertTrue(store.save("${account.uid}__track_361", desired))
        val api = FakeApi(sessionTracks = listOf(track("362")), onCreateSession = { requests.add(it) })
        val controller = createController(api = api, tuningStore = store)
        assertTrue(awaitUntil { controller.isSessionRestored.value && !controller.isFetchingMoreQueue.value })
        controller.startTrackWave(artistSeed)
        assertTrue(awaitUntil { requests.any { station in it.seeds } })
        assertEquals(desired.toRotorSeeds(station), requests.first { station in it.seeds }.seeds)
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
    fun clearingReserveOfflineKeepsPausedWaveManualOrderingAndAvailableDownload() = runBlocking {
        val current = track("741")
        val next = track("742")
        val saved = track("743")
        writeDownloadedTrack(saved.idString)
        val directory = File(context.cacheDir, "road_reserve").apply { mkdirs() }
        val entries = listOf(current, next).map {
            File(directory, "${it.idString}.audio").writeBytes(ByteArray(32) { 1 })
            ReserveEntry(it, 32L, "mp3", 192, 1L)
        }
        File(directory, "index.json").writeText(json.encodeToString(entries))
        setNetworkOnline(false)
        val player = FakePlayerRepository()
        val controller = createController(reserveMb = 128, player = player)
        assertTrue(awaitUntil { controller.isSessionRestored.value && controller.linkState.value == LinkState.NONE })
        val reserve = PlaybackController::class.java.getDeclaredField("reserve").apply { isAccessible = true }
            .get(controller) as RoadReserve
        reserve.awaitInitialScan()
        controller.playTrack(current.idString, listOf(current, next), PlaylistSource.VIBE)
        assertTrue(awaitUntil { player.soundingTrackId.value == current.idString })
        controller.enqueueNext(saved)
        player.progress.value = 25_000L
        controller.pause()
        controller.clearReserve()
        assertTrue(awaitUntil { reserve.entries.value.isEmpty() })
        assertEquals(listOf(current, saved, next), controller.currentPlaylist.value)
        assertEquals(PlaylistSource.VIBE, controller.currentSource.value)
        assertEquals(current.idString, player.currentTrackId.value)
        assertEquals(25_000L, player.progress.value)
        assertFalse(player.isPlaying.value)
        assertTrue(File(directory, "741.audio").exists())
        assertFalse(File(directory, "742.audio").exists())
        assertTrue(File(context.filesDir, "tracks/743.mp3").exists())
        controller.playNext()
        assertTrue(awaitUntil { player.soundingTrackId.value == saved.idString && !File(directory, "741.audio").exists() })
        controller.playNext(isAuto = true)
        assertFalse(player.isPlaying.value)
        assertEquals(listOf(current, saved, next), controller.currentPlaylist.value)
        assertEquals(saved.idString, controller.currentTrack.value?.idString)
        assertFalse(controller.inOfflineMix.value)
    }

    @Test
    fun consumedPageCanRefillWhileThePreviousPageIsStillBeingSaved() = runBlocking {
        val scope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
        val api = object : YandexMusicApi by FakeApi(sessionTracks = listOf(track("141"))) {
            override suspend fun getRotorSessionTracks(sessionId: String, body: RotorSessionTracksRequest) =
                ResponseWrapper(result = RotorSessionResponseDto(
                    radioSessionId = sessionId, batchId = "second",
                    sequence = listOf(RotorSequenceItemDto(track = track("142")))
                ))
        }
        val delivered = mutableListOf<String>()
        val queue = WaveQueue(
            api, PlaylistCacheManager(context, json), scope, RecentlyPlayed(80), { false }, { account.folderName },
            onFresh = { songs -> delivered += songs.map { it.idString } }
        )
        val saving = WaveQueue::class.java.getDeclaredField("saving").apply { isAccessible = true }
            .get(queue) as kotlinx.coroutines.sync.Mutex
        saving.lock()
        try {
            queue.fetchMore()
            assertTrue(awaitUntil { delivered == listOf("141") })
            var ready = false
            queue.fetchMore { ready = it }
            assertTrue("Saving a consumed page must not block a refill", awaitUntil { ready })
            assertEquals(listOf("141", "142"), delivered)
        } finally {
            scope.cancel()
            saving.unlock()
        }
    }

    /** One real controller and simulated end-of-track callbacks. The test player records starts, not audio. */
    private suspend fun PlaybackController.automaticStarts(
        player: FakePlayerRepository,
        additionalInfo: () -> String = { "" },
        beforeEnd: suspend (Int) -> Unit = {}
    ): List<String> {
        assertTrue("The seed must start before automatic transitions", awaitUntil { player.starts.size == 1 })
        repeat(100) { index ->
            beforeEnd(index)
            val id = requireNotNull(player.soundingTrackId.value)
            player.trackEndedEvent.emit(TrackEndGate().offer(id, 0) { true })
            if (!awaitUntil { player.starts.size > index + 1 }) {
                throw AssertionError(
                    "No automatic start after #$index ($id), index=${currentIndex.value}/${currentPlaylist.value.size}, " +
                        "reason=${lastStopCause()}, starts=${player.starts.takeLast(4)}, " +
                        "fetching=${isFetchingMoreQueue.value}, ${additionalInfo()} ${diag()}"
                )
            }
            assertEquals("One start per end event", index + 2, player.starts.size)
            assertTrue(player.isPlaying.value)
        }
        assertEquals("A duplicate or an unexpected rewind occurred", 101, player.starts.toSet().size)
        return player.starts.drop(1)
    }

    @Test
    fun oneHundredWaveStartsWithOverlappingResponsesOnStableNetwork() = runBlocking {
        checkWaveStarts(interruptions = false)
    }

    @Test
    fun oneHundredWaveStartsWithFiveNetworkInterruptions() = runBlocking {
        checkWaveStarts(interruptions = true)
    }

    private suspend fun checkWaveStarts(interruptions: Boolean) {
        val songs = (21_001..21_140).map { track(it.toString()) }
        // Keep delivery deterministic. Only recommendation requests see the fake network.
        songs.forEach { writeDownloadedTrack(it.idString) }
        val pages = java.util.concurrent.atomic.AtomicInteger()
        val api = object : YandexMusicApi by FakeApi() {
            private fun page(): ResponseWrapper<RotorSessionResponseDto> {
                val offset = pages.getAndIncrement() * 20
                val offered = songs.drop(offset).take(20)
                val repeated = listOfNotNull(songs.getOrNull(offset - 1), offered.firstOrNull())
                val alias = offered.firstOrNull()?.let { it.copy(id = JsonPrimitive("9" + it.idString), realId = it.idString) }
                return ResponseWrapper(result = RotorSessionResponseDto(
                    radioSessionId = "overlap", batchId = "page-$offset",
                    sequence = (offered + repeated + listOfNotNull(alias)).map { RotorSequenceItemDto(track = it) }
                ))
            }

            override suspend fun createRotorSession(body: RotorSessionNewRequest) = page()
            override suspend fun getRotorSessionTracks(sessionId: String, body: RotorSessionTracksRequest) = page()
        }
        val player = FakePlayerRepository()
        val controller = createController(api = api, player = player)
        assertTrue(awaitUntil { controller.isSessionRestored.value && controller.linkState.value == LinkState.GOOD })
        controller.playMyVibe()
        val starts = controller.automaticStarts(player, { "pages=${pages.get()}" }) { index ->
            if (interruptions && (index % 20 == 5 || index % 20 == 9)) {
                val online = index % 20 == 9
                setNetworkOnline(online)
                val expected = if (online) LinkState.GOOD else LinkState.NONE
                assertTrue(awaitUntil { controller.linkState.value == expected })
            }
            assertEquals(PlaylistSource.VIBE, controller.currentSource.value)
        }
        assertTrue("The queue must actually refill", pages.get() >= 6)
        assertEquals(songs.take(101).map { it.idString }.toSet(), player.starts.toSet())
        assertTrue("Only the downloaded test copies should be selected", starts.all { player.startedUrls[it] == "" })
    }

    @Test
    fun oneHundredOfflineStartsUseBothOriginsBeforeReturningToRecentSongs() = runBlocking {
        val stored = (25_001..25_060).map { track(it.toString()) }
        val downloads = (26_001..26_060).map { track(it.toString()) }
        val dir = File(context.cacheDir, "road_reserve").apply { mkdirs() }
        val entries = stored.map { song ->
            File(dir, "${song.idString}.audio").writeBytes(ByteArray(32) { 1 })
            ReserveEntry(song, 32L, "mp3", 192, 1L)
        }
        File(dir, "index.json").writeText(json.encodeToString(entries))
        downloads.forEach { writeDownloadedTrack(it.idString) }
        val recent = (stored.take(5) + downloads.take(5)).map { it.idString }
        PlaylistCacheManager(context, json).saveRecentTrackIds(account.folderName, recent)
        PlaybackStateStore(context, json).save(
            PlaybackSnapshot(account.folderName, PlaylistSource.VIBE.name, listOf(track("25000")), "25000", 0L)
        )
        setNetworkOnline(false)
        val player = FakePlayerRepository()
        val controller = createController(player = player, reserveMb = 128)
        assertTrue(awaitUntil { controller.isSessionRestored.value && controller.linkState.value == LinkState.NONE })
        val reserve = PlaybackController::class.java.getDeclaredField("reserve").apply { isAccessible = true }
            .get(controller) as RoadReserve
        reserve.awaitInitialScan()
        assertEquals(60, reserve.entries.value.size)
        controller.updateLibrary(downloads)
        controller.play()
        val starts = controller.automaticStarts(player) { assertEquals(PlaylistSource.LIBRARY, controller.currentSource.value) }
        assertTrue(player.starts.none { it in recent })
        val reserveIds = stored.map { it.idString }.toSet()
        val downloadIds = downloads.map { it.idString }.toSet()
        assertTrue(starts.count { it in reserveIds } in 45..55)
        assertTrue(starts.count { it in downloadIds } in 45..55)
        assertEquals(100, starts.count { it in reserveIds || it in downloadIds })
        for (id in starts) {
            val url = player.startedUrls.getValue(id)
            if (id in reserveIds) {
                assertEquals(android.net.Uri.fromFile(File(dir, "$id.audio")).toString(), url)
            } else assertEquals("", url)
        }
    }

    @Test
    fun offlineMixPrefersUnheardDownloadToJustPlayedReserve() = runBlocking {
        val saved = track("731")
        val cached = track("732")
        writeDownloadedTrack(saved.idString)
        val dir = File(context.cacheDir, "road_reserve").apply { mkdirs() }
        File(dir, "732.audio").writeBytes(ByteArray(32) { 1 })
        val entry = ReserveEntry(cached, 32L, "mp3", 192, 1L)
        File(dir, "index.json").writeText(json.encodeToString(listOf(entry)))
        PlaylistCacheManager(context, json).saveRecentTrackIds(account.folderName, listOf(cached.idString))
        PlaybackStateStore(context, json).save(
            PlaybackSnapshot(account.folderName, PlaylistSource.VIBE.name, listOf(track("730")), "730", 5_000L)
        )
        setNetworkOnline(false)
        val controller = createController(reserveMb = 128)
        assertTrue(awaitUntil { controller.isSessionRestored.value && controller.linkState.value == LinkState.NONE })
        val reserve = PlaybackController::class.java.getDeclaredField("reserve").apply { isAccessible = true }
            .get(controller) as RoadReserve
        reserve.awaitInitialScan()
        assertTrue("The cached candidate must still exist", reserve.has(cached.idString))
        controller.updateLibrary(listOf(saved))
        controller.play()
        assertTrue(awaitUntil { controller.currentSource.value == PlaylistSource.LIBRARY })
        assertEquals(saved.idString, controller.currentTrack.value?.idString)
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

    private fun fakeSettings(reserveMb: Int, skipExplicit: Boolean, skipAi: Boolean): SettingsRepository = Proxy.newProxyInstance(
        SettingsRepository::class.java.classLoader,
        arrayOf(SettingsRepository::class.java)
    ) { _, method, _ ->
        when (method.name) {
            "getCrossfadeSeconds" -> MutableStateFlow(0)
            "getPreferredGenres" -> MutableStateFlow(emptySet<String>())
            "getSkipExplicit" -> MutableStateFlow(skipExplicit)
            "getSkipAi" -> MutableStateFlow(skipAi)
            "getShufflePinned", "getNormalizeVolume", "getSmoothPlayback" -> MutableStateFlow(false)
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

    private class FakePlayerRepository : PlayerRepository {
        val starts = CopyOnWriteArrayList<String>()
        val startedUrls = mutableMapOf<String, String>()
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
            currentTrackId.value = trackId
            isPlaying.value = true
            soundingTrackId.value = trackId
            progress.value = startPositionMs
            startedUrls[trackId] = url
            starts.add(trackId)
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
