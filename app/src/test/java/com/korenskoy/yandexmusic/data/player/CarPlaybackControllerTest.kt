package com.korenskoy.yandexmusic.data.player

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.YandexMusicApp
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.censor.CensorBypassRepository
import com.korenskoy.yandexmusic.data.download.AutoDownloadBaseline
import com.korenskoy.yandexmusic.data.download.OfflineCollections
import com.korenskoy.yandexmusic.data.download.OfflineDownloads
import com.korenskoy.yandexmusic.data.dto.ResponseWrapper
import com.korenskoy.yandexmusic.data.dto.RotorSequenceItemDto
import com.korenskoy.yandexmusic.data.dto.RotorSessionNewRequest
import com.korenskoy.yandexmusic.data.dto.RotorSessionResponseDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.dto.UserPlaylistDto
import com.korenskoy.yandexmusic.data.local.LocalMusicRepository
import com.korenskoy.yandexmusic.data.local.LocalSource
import com.korenskoy.yandexmusic.data.local.LocalTrack
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.data.repository.CatalogRepository
import com.korenskoy.yandexmusic.data.repository.LibraryRepository
import com.korenskoy.yandexmusic.data.repository.LikedAlbumsRepository
import com.korenskoy.yandexmusic.data.repository.LikedArtistsRepository
import com.korenskoy.yandexmusic.data.repository.UserPlaylistsRepository
import com.korenskoy.yandexmusic.data.wave.WaveTuningStore
import com.korenskoy.yandexmusic.domain.model.RepeatMode
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.model.WaveDiversity
import com.korenskoy.yandexmusic.domain.model.WaveStyle
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import com.korenskoy.yandexmusic.domain.repository.PlayerRepository
import com.korenskoy.yandexmusic.presentation.catalog.CatalogViewModel
import com.korenskoy.yandexmusic.presentation.main.PlaylistsViewModel
import com.korenskoy.yandexmusic.widget.WidgetDependencies
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
// Separate the application-scoped DataStore from tests that run with a plain Application.
@Config(
    sdk = [35],
    application = YandexMusicApp::class,
    instrumentedPackages = ["com.korenskoy.yandexmusic.data.repository"]
)
class CarPlaybackControllerTest {
    @get:Rule
    val testName = TestName()

    @get:Rule
    val audioFiles = TemporaryFolder()

    private lateinit var playback: PlaybackController
    private lateinit var auth: AuthRepository
    private val hits = listOf(localTrack(1), localTrack(2), localTrack(3), localTrack(4))

    @Before
    fun signInForLocalPlayback() {
        val app = ApplicationProvider.getApplicationContext<YandexMusicApp>()
        val dependencies = EntryPointAccessors.fromApplication(app, WidgetDependencies::class.java)
        playback = dependencies.playbackController()
        val indexRepository = ReflectionHelpers.getField<CensorBypassRepository>(playback, "censorBypass")
        ReflectionHelpers.getField<CoroutineScope>(indexRepository, "scope").cancel()
        auth = ReflectionHelpers.getField(playback, "authRepository")
        val uid = testName.methodName.hashCode().toUInt().toString()
        val user = UserAccount(
            uid = uid, login = "car-test-$uid", token = "local-playback-test",
            hasPlus = true, plusCheckedAt = System.currentTimeMillis()
        )
        auth.saveOrUpdateAccount(user)
    }

    @After
    fun clearPlayback() {
        playback.stopAndClear()
        auth.clearAllAccounts()
        ReflectionHelpers.getField<CoroutineScope>(playback, "scope").cancel()
    }

    @Test
    fun hitsStartShuffledWithoutPinnedShuffle() {
        pinShuffle(false)

        playback.playHits(hits, shuffle = true)

        assertShuffledHits()
    }

    @Test
    fun hitsKeepTheirOriginalOrderWhenShuffleIsAlreadyPinned() {
        pinShuffle(true)
        playback.playHits(hits, shuffle = true)
        assertShuffledHits()
        val current = playback.currentTrack.value

        playback.toggleShuffle()

        assertFalse(playback.shuffled.value)
        assertEquals(hits, playback.currentPlaylist.value)
        assertEquals(current, playback.currentTrack.value)
    }

    @Test
    fun switchingHitsToInOrderKeepsThePlayingTrackWithoutPinnedShuffle() {
        pinShuffle(false)
        playback.playHits(hits, shuffle = true)
        assertShuffledHits()
        val current = playback.currentTrack.value

        playback.toggleShuffle()

        assertFalse(playback.shuffled.value)
        assertEquals(hits, playback.currentPlaylist.value)
        assertEquals(current, playback.currentTrack.value)
    }

    @Test
    fun returningFromOfflineMixKeepsShuffledHitsWithoutPinnedShuffle() {
        val shuffled = enterOfflineMix(pinned = false)
        val next = shuffled.drop(1).first()
        restoreConnection()

        playback.playNext()
        assertRestoredHits(shuffled, next)

        playback.toggleShuffle()
        assertHitsInOriginalOrder(next)
    }

    @Test
    fun returningFromOfflineMixKeepsShuffledHitsWithPinnedShuffle() {
        val shuffled = enterOfflineMix(pinned = true)
        val next = shuffled.drop(1).first()
        restoreConnection()

        playback.playNext()
        assertRestoredHits(shuffled, next)

        playback.toggleShuffle()
        assertHitsInOriginalOrder(next)
    }

    @Test
    fun switchingShuffledCatalogCollectionToInOrderKeepsThePlayingTrack() {
        pinShuffle(false)
        val catalog = catalogViewModel()
        try {
            catalog.play(hits, shuffle = true)
        } finally {
            catalog.viewModelScope.cancel()
        }
        assertEquals(PlaylistSource.SEARCH, playback.currentSource.value)
        assertTrue(playback.shuffled.value)
        val current = checkNotNull(playback.currentTrack.value)
        assertEquals(current, playback.currentPlaylist.value.first())

        playback.toggleShuffle()

        assertFalse(playback.shuffled.value)
        assertEquals(hits, playback.currentPlaylist.value)
        assertEquals(current, playback.currentTrack.value)
    }

    @Test
    fun shufflingCatalogCollectionStartsFromTheExplicitlySelectedTrack() {
        val selected = hits.last()
        val catalog = catalogViewModel()
        try {
            catalog.play(hits, trackId = selected.idString, shuffle = true)
        } finally {
            catalog.viewModelScope.cancel()
        }

        assertTrue(playback.shuffled.value)
        assertEquals(selected, playback.currentTrack.value)
        assertEquals(hits.toSet(), playback.currentPlaylist.value.toSet())
    }

    @Test
    fun switchingTheQueueSourceClearsTheNamedPlaylistTitle() {
        playback.playTrack(hits.first().idString, hits, PlaylistSource.LIBRARY, queueName = "По дороге домой")
        playback.playTrack(hits.last().idString, hits)
        assertEquals("По дороге домой", playback.queueName.value)

        playback.playHits(hits, shuffle = false)

        assertEquals(PlaylistSource.TRENDS, playback.currentSource.value)
        assertNull(playback.queueName.value)
    }

    @Test
    fun leavingSimplifiedModeStopsTrackRepeatForWave() {
        val wave = (1..25).map(::localTrack)
        playback.playTrack(wave.first().idString, wave, PlaylistSource.VIBE)
        playback.setRepeatMode(RepeatMode.ONE)

        playback.stopWaveTrackRepeat()

        assertEquals(PlaylistSource.VIBE, playback.currentSource.value)
        assertEquals(RepeatMode.OFF, playback.repeatMode.value)
    }

    @Test
    fun leavingSimplifiedModePreservesPlaylistRepeat() {
        playback.playTrack(hits.first().idString, hits, PlaylistSource.LIBRARY)
        playback.setRepeatMode(RepeatMode.ONE)

        playback.stopWaveTrackRepeat()

        assertEquals(PlaylistSource.LIBRARY, playback.currentSource.value)
        assertEquals(RepeatMode.ONE, playback.repeatMode.value)
    }

    @Test
    fun startingAPlaylistDoesNotCarryWaveTrackRepeatIntoIt() {
        val wave = (1..25).map(::localTrack)
        playback.playTrack(wave.first().idString, wave, PlaylistSource.VIBE)
        playback.setRepeatMode(RepeatMode.ONE)

        playback.playTrack(hits.first().idString, hits, PlaylistSource.LIBRARY)

        assertEquals(PlaylistSource.LIBRARY, playback.currentSource.value)
        assertEquals(RepeatMode.OFF, playback.repeatMode.value)
    }

    @Test
    fun explicitlyShufflingAnotherPlaylistClearsTrackRepeatAndAdvancesOnNaturalEnd() {
        playback.playCollection(hits, PlaylistSource.LIBRARY)
        playback.setRepeatMode(RepeatMode.ONE)
        val other = listOf(localTrack(10), localTrack(11), localTrack(12))

        playback.playCollection(other, PlaylistSource.LIBRARY, shuffle = true)

        assertEquals(RepeatMode.OFF, playback.repeatMode.value)
        assertTrue(playback.shuffled.value)
        val queue = playback.currentPlaylist.value
        assertEquals(queue.first(), playback.currentTrack.value)
        emitNaturalTrackEnd()
        assertEquals(queue.drop(1).first(), playback.currentTrack.value)
    }

    @Test
    fun applyingPinnedShuffleToAnotherPlaylistPreservesTrackRepeat() {
        pinShuffle(true)
        playback.playCollection(hits, PlaylistSource.LIBRARY)
        playback.setRepeatMode(RepeatMode.ONE)

        playback.playCollection(listOf(localTrack(10), localTrack(11)), PlaylistSource.LIBRARY)

        assertTrue(playback.shuffled.value)
        assertEquals(RepeatMode.ONE, playback.repeatMode.value)
    }

    @Test
    fun explicitlyShufflingDeviceMusicClearsTrackRepeatAndCanRestoreItsOrder() {
        val device = repeatingPlaylistAndDeviceTracks(pinned = false)

        playback.playLocalCollection(device, shuffle = true)

        val next = assertShuffledDeviceCollection(device)
        emitNaturalTrackEnd()
        assertEquals(next, playback.currentTrack.value)
        playback.toggleShuffle()
        assertDeviceOrderRestored(device, next)
    }

    @Test
    fun explicitlyShufflingDeviceMusicWithPinnedShuffleCanRestoreItsOrder() {
        val device = repeatingPlaylistAndDeviceTracks(pinned = true)

        playback.playLocalCollection(device, shuffle = true)

        val next = assertShuffledDeviceCollection(device)
        emitNaturalTrackEnd()
        assertEquals(next, playback.currentTrack.value)
        playback.toggleShuffle()
        assertDeviceOrderRestored(device, next)
    }

    @Test
    fun trackWaveFromTheCurrentTrackClearsRepeatAndAdvancesWithoutRestartingIt() {
        val next = localTrack(60)
        val networkGate = holdNetworkDuringWave(next)
        try {
            val before = startRepeatingPlaylistWithWaveSeed()
            val request = ReflectionHelpers.getField<Long>(playback, "startRequestId")

            playback.startTrackWave(before.track)

            assertEquals(PlaylistSource.VIBE, playback.currentSource.value)
            assertEquals(before.track, playback.currentTrack.value)
            assertEquals(request, ReflectionHelpers.getField<Long>(playback, "startRequestId"))
            assertEquals(RepeatMode.OFF, playback.repeatMode.value)
            awaitPlayback { playback.currentPlaylist.value.getOrNull(1) == next }
            assertEquals(listOf(before.track, next), playback.currentPlaylist.value)
            assertEquals(before.track, playback.currentTrack.value)

            ReflectionHelpers.callInstanceMethod<Unit>(playback, "onTrackEnded")

            assertEquals(next, playback.currentTrack.value)
        } finally {
            networkGate.countDown()
        }
    }

    @Test
    fun undoingTrackWaveFromTheCurrentTrackRestoresItsPlaylistAndRepeat() {
        val networkGate = holdNetworkDuringWave()
        try {
            val before = startRepeatingPlaylistWithWaveSeed()
            val request = ReflectionHelpers.getField<Long>(playback, "startRequestId")
            playback.startTrackWave(before.track)
            assertEquals(PlaylistSource.VIBE, playback.currentSource.value)
            assertEquals(RepeatMode.OFF, playback.repeatMode.value)

            playback.undoTrackWave()

            assertRestoredPlaylist(before)
            assertEquals(request, ReflectionHelpers.getField<Long>(playback, "startRequestId"))
            assertEquals(RepeatMode.ONE, playback.repeatMode.value)
        } finally {
            networkGate.countDown()
        }
    }

    @Test
    fun selectingMyWaveFromATrackWaveKeepsTheCurrentTrackAndUsesThePersonalStation() {
        val networkGate = holdNetworkDuringWave()
        try {
            awaitPlayback { playback.isSessionRestored.value }
            startWaveFromAnotherTrack()
            val current = checkNotNull(playback.currentTrack.value)
            val personal = localTrack(70)
            savePersonalWave(listOf(current, personal))
            val request = ReflectionHelpers.getField<Long>(playback, "startRequestId")
            assertEquals(WaveQueue.trackStation(current.idString), waveQueue().station)

            playback.selectMyWave()

            awaitPlayback { playback.currentPlaylist.value.getOrNull(1) == personal }
            assertEquals(WaveQueue.MY_WAVE, waveQueue().station)
            assertNull(playback.waveSeed.value)
            assertEquals(PlaylistSource.VIBE, playback.currentSource.value)
            assertEquals(listOf(current, personal), playback.currentPlaylist.value)
            assertEquals(current, playback.currentTrack.value)
            assertEquals(request, ReflectionHelpers.getField<Long>(playback, "startRequestId"))
        } finally {
            networkGate.countDown()
        }
    }

    @Test
    fun selectingMyWaveWhileNextWaitsForTheOldStationKeepsPlaying() {
        val oldRequestStarted = CountDownLatch(1)
        val releaseOldReply = CountDownLatch(1)
        val networkGate = holdNetworkDuringWave(localTrack(60)) {
            oldRequestStarted.countDown()
            check(releaseOldReply.await(15, TimeUnit.SECONDS))
        }
        try {
            awaitPlayback { playback.isSessionRestored.value }
            val personalQueue = (70..81).map(::localTrack)
            savePersonalWave(personalQueue)
            addOfflineTrack()
            val wave = waveQueue()
            val scope = ReflectionHelpers.getField<CoroutineScope>(wave, "scope")
            val fetches = SupervisorJob(scope.coroutineContext[Job])
            ReflectionHelpers.setField(wave, "scope", CoroutineScope(scope.coroutineContext + fetches))
            startWaveFromAnotherTrack()
            val current = checkNotNull(playback.currentTrack.value)
            awaitPlayback { oldRequestStarted.count == 0L && playback.isPlaying.value }
            assertEquals("The old station must have an unanswered request", 0L, oldRequestStarted.count)
            assertTrue(playback.isPlaying.value)
            assertEquals(listOf(current), playback.currentPlaylist.value)
            val oldFetch = fetches.children.single()
            playback.playNext(sendFeedback = false)

            playback.selectMyWave()

            awaitPlayback { wave.station == WaveQueue.MY_WAVE }
            assertPersonalWaveStillPlaying(listOf(current) + personalQueue)

            releaseOldReply.countDown()
            awaitPlayback { oldFetch.isCompleted }
            assertTrue("The fetch for the old station must finish before the final assertions", oldFetch.isCompleted)
            assertPersonalWaveStillPlaying(listOf(current) + personalQueue)
        } finally {
            releaseOldReply.countDown()
            networkGate.countDown()
        }
    }

    @Test
    fun changingWaveTuningWhileTheFirstTrackLoadsStartsTheRetunedWave() {
        awaitPlayback { playback.isSessionRestored.value }
        restoreConnection()
        val tuning = WaveTuning(style = WaveStyle.JAZZ)
        val next = playableLocalTrack(71)
        delayedWaveReply(next, checkNotNull(WaveStyle.JAZZ.seedTag)).use { reply ->
            assertTrue(waveQueue().tracks.value.isEmpty())
            playback.playMyVibe()
            val oldFetch = awaitOldWaveRequest(reply)
            assertNull(playback.currentTrack.value)
            assertTrue(playback.isStarting.value)

            playback.setWaveTuning(tuning)

            assertNewWaveTrackStarts(next)
            reply.release.countDown()
            awaitPlayback { oldFetch.isCompleted }
            assertTrue("The previous Wave request must finish", oldFetch.isCompleted)
            assertNewWaveTrackStarts(next)
        }
    }

    @Test
    fun selectingMyWaveAfterTheLastTrackEndsStartsTheNextPersonalTrack() {
        awaitPlayback { playback.isSessionRestored.value }
        val next = playableLocalTrack(72)
        delayedWaveReply(next, WaveQueue.MY_WAVE).use { reply ->
            startWaveFromAnotherTrack()
            val oldFetch = awaitOldWaveRequest(reply)
            val ended = checkNotNull(playback.currentTrack.value)
            assertEquals(listOf(ended), playback.currentPlaylist.value)
            assertEquals(WaveQueue.trackStation(ended.idString), waveQueue().station)
            val expectedQueue = listOf(ended, next)
            emitNaturalTrackEndWaitingForWave()
            assertEquals(ended, playback.currentTrack.value)

            playback.selectMyWave()

            assertNewWaveTrackStarts(next, expectedQueue)
            reply.release.countDown()
            awaitPlayback { oldFetch.isCompleted }
            assertTrue("The previous Wave request must finish", oldFetch.isCompleted)
            assertNewWaveTrackStarts(next, expectedQueue)
        }
    }

    @Test
    fun returningToKidsWaveSkipsExplicitTracksInItsSavedQueue() {
        awaitPlayback { playback.isSessionRestored.value }
        restoreConnection()
        val explicit = localTrack(73).copy(contentWarning = "explicit")
        val safe = localTrack(74)
        val tuning = WaveTuning(diversity = WaveDiversity.KIDS)
        val store = ReflectionHelpers.getField<WaveTuningStore>(playback, "waveTuningStore")
        val account = checkNotNull(auth.getActiveAccount())
        val networkGate = holdNetworkDuringWave()
        try {
            savePersonalWave(listOf(explicit, safe))
            playback.setWaveTuning(tuning)
            awaitPlayback { store.load(account.uid) == tuning && playback.isFetchingMoreQueue.value }
            assertEquals(tuning, store.load(account.uid))
            startWaveFromAnotherTrack()
            val current = checkNotNull(playback.currentTrack.value)
            assertFalse(ReflectionHelpers.getField<StateFlow<Boolean>>(playback, "skipExplicit").value)

            playback.selectMyWave()

            awaitPlayback { waveQueue().station == WaveQueue.MY_WAVE && safe in playback.currentPlaylist.value }
            assertEquals(tuning, playback.waveTuning.value)
            playback.playNext(sendFeedback = false)
            assertEquals("The saved explicit track must not play in Kids mode", safe, playback.currentTrack.value)
            assertEquals(listOf(current, safe), playback.currentPlaylist.value)
            assertEquals(listOf(safe), waveQueue().tracks.value)
        } finally {
            networkGate.countDown()
        }
    }

    @Test
    fun changingWaveTuningAfterTheLastTrackEndsStartsTheNextRetunedTrack() {
        awaitPlayback { playback.isSessionRestored.value }
        val next = playableLocalTrack(75)
        val tuning = WaveTuning(style = WaveStyle.JAZZ)
        delayedWaveReply(next, checkNotNull(WaveStyle.JAZZ.seedTag)).use { reply ->
            startWaveFromAnotherTrack()
            val oldFetch = awaitOldWaveRequest(reply)
            val ended = checkNotNull(playback.currentTrack.value)
            assertEquals(listOf(ended), playback.currentPlaylist.value)
            val station = WaveQueue.trackStation(ended.idString)
            val expectedQueue = listOf(ended, next)
            emitNaturalTrackEndWaitingForWave()

            playback.setWaveTuning(tuning)

            assertNewWaveTrackStarts(next, expectedQueue, station)
            reply.release.countDown()
            awaitPlayback { oldFetch.isCompleted }
            assertTrue("The previous Wave request must finish", oldFetch.isCompleted)
            assertNewWaveTrackStarts(next, expectedQueue, station)
        }
    }

    @Test
    fun returningToMyWaveAfterTheLastTrackEndsStartsTheNextPersonalTrack() {
        awaitPlayback { playback.isSessionRestored.value }
        val next = playableLocalTrack(76)
        delayedWaveReply(next, WaveQueue.MY_WAVE).use { reply ->
            startWaveFromAnotherTrack()
            val oldFetch = awaitOldWaveRequest(reply)
            val ended = checkNotNull(playback.currentTrack.value)
            assertEquals(listOf(ended), playback.currentPlaylist.value)
            val expectedQueue = listOf(ended, next)
            emitNaturalTrackEndWaitingForWave()

            playback.returnToMyWave()

            assertNewWaveTrackStarts(next, expectedQueue)
            reply.release.countDown()
            awaitPlayback { oldFetch.isCompleted }
            assertTrue("The previous Wave request must finish", oldFetch.isCompleted)
            assertNewWaveTrackStarts(next, expectedQueue)
        }
    }

    @Test
    fun selectingMyWaveIgnoresTheOldNextRequestWhileReadingTheSavedQueue() {
        awaitPlayback { playback.isSessionRestored.value }
        val personalQueue = (80..91).map(::localTrack)
        savePersonalWave(personalQueue)
        delayedWaveReply(personalQueue.first(), WaveQueue.MY_WAVE).use { reply ->
            startWaveFromAnotherTrack()
            val oldFetch = awaitOldWaveRequest(reply)
            awaitPlayback { playback.isPlaying.value }
            assertTrue(playback.isPlaying.value)
            val current = checkNotNull(playback.currentTrack.value)
            assertEquals(listOf(current), playback.currentPlaylist.value)
            val beforeNext = ReflectionHelpers.getField<Long>(playback, "startRequestId")
            playback.playNext(sendFeedback = false)
            val pendingNext = beforeNext + 1
            assertEquals("Next must be waiting for the old Wave", pendingNext, ReflectionHelpers.getField<Long>(playback, "startRequestId"))

            val cache = cache()
            val importMutex = ReflectionHelpers.getField<Mutex>(cache, "importMutex")
            assertTrue(importMutex.tryLock())
            // Hold the real cache's read barrier while the old Rotor request completes.
            ReflectionHelpers.setField(cache, "legacyImported", false)
            try {
                playback.selectMyWave()

                val switch = ReflectionHelpers.getField<Job>(playback, "waveSwitchJob")
                assertTrue(switch.isActive)
                reply.release.countDown()
                awaitPlayback { oldFetch.isCompleted }
                assertTrue("The old response must arrive during the cache read", oldFetch.isCompleted)
                assertTrue(switch.isActive)
                assertEquals(WaveQueue.trackStation(current.idString), waveQueue().station)
                assertEquals(PlaylistSource.VIBE, playback.currentSource.value)
                assertEquals("The old Next request must not start another track", current, playback.currentTrack.value)
                val journal = ReflectionHelpers.getField<PlaybackJournal>(playback, "journal")
                assertFalse("The old Wave must not pause or fall back", journal.state.value.events.any { it.kind == PlaybackJournal.Kind.WAVE_STUCK })
                assertEquals("The old reply must not restart playback", pendingNext, ReflectionHelpers.getField<Long>(playback, "startRequestId"))
                assertTrue("The current track must keep playing while the cache is read", playback.isPlaying.value)
            } finally {
                importMutex.unlock()
            }
            awaitPlayback { playback.currentPlaylist.value == listOf(current) + personalQueue }
            assertPersonalWaveStillPlaying(listOf(current) + personalQueue)
        }
    }

    @Test
    fun selectingMyWaveFromAPlaylistStartsThePersonalStationEvenWhenSeedRemains() {
        val networkGate = holdNetworkDuringWave()
        try {
            awaitPlayback { playback.isSessionRestored.value }
            startWaveFromAnotherTrack()
            val seed = checkNotNull(playback.waveSeed.value)
            playback.playCollection(hits, PlaylistSource.LIBRARY)
            assertEquals(PlaylistSource.LIBRARY, playback.currentSource.value)
            assertEquals(seed, playback.waveSeed.value)
            val personal = localTrack(70)
            savePersonalWave(listOf(personal))

            playback.selectMyWave()

            awaitPlayback { playback.currentTrack.value == personal }
            assertEquals(WaveQueue.MY_WAVE, waveQueue().station)
            assertNull(playback.waveSeed.value)
            assertEquals(PlaylistSource.VIBE, playback.currentSource.value)
            assertEquals(listOf(personal), playback.currentPlaylist.value)
            assertEquals(personal, playback.currentTrack.value)
        } finally {
            networkGate.countDown()
        }
    }

    @Test
    fun selectingMyWaveWithoutASeedStartsThePersonalStation() {
        val personal = localTrack(70)
        val networkGate = holdNetworkDuringWave(personal)
        try {
            awaitPlayback { playback.isSessionRestored.value }
            restoreConnection()
            assertNull(playback.waveSeed.value)
            assertEquals(PlaylistSource.NONE, playback.currentSource.value)

            playback.selectMyWave()

            awaitPlayback { playback.currentTrack.value == personal }
            assertEquals(WaveQueue.MY_WAVE, waveQueue().station)
            assertNull(playback.waveSeed.value)
            assertEquals(PlaylistSource.VIBE, playback.currentSource.value)
            assertEquals(personal, playback.currentTrack.value)
        } finally {
            networkGate.countDown()
        }
    }

    @Test
    fun undoingTrackWaveRestoresTheNamedShuffledPlaylistWithoutPinnedShuffle() {
        val before = startNamedPlaylistForWave(pinned = false)
        val networkGate = holdNetworkDuringWave()
        try {
            startWaveFromAnotherTrack()

            playback.undoTrackWave()

            assertRestoredPlaylist(before)
            playback.toggleShuffle()
            assertHitsInOriginalOrder(before.track)
        } finally {
            networkGate.countDown()
        }
    }

    @Test
    fun undoingTrackWaveRestoresTheNamedShuffledPlaylistWithPinnedShuffle() {
        val before = startNamedPlaylistForWave(pinned = true)
        val networkGate = holdNetworkDuringWave()
        try {
            startWaveFromAnotherTrack()

            playback.undoTrackWave()

            assertRestoredPlaylist(before)
            playback.toggleShuffle()
            assertHitsInOriginalOrder(before.track)
        } finally {
            networkGate.countDown()
        }
    }

    @Test
    fun playingAnOwnPlaylistFromCarUsesItsNameAndTracks() = runBlocking {
        val playlist = UserPlaylistDto(kind = JsonPrimitive("301"), title = "Своя подборка", revision = 1)
        val vm = carPlaylistsViewModel(playlist, cacheKey = "301")
        try {
            assertNull(vm.playFromCar(playlist))

            assertEquals(playlist.title, playback.queueName.value)
            assertEquals(hits, playback.currentPlaylist.value)
            assertEquals(hits.first(), playback.currentTrack.value)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun playingASavedPlaylistFromCarUsesItsNameAndTracks() = runBlocking {
        val playlist = UserPlaylistDto(uid = JsonPrimitive("42"), kind = JsonPrimitive("301"), title = "Сохранённая подборка", revision = 1)
        val vm = carPlaylistsViewModel(playlist, cacheKey = "42:301", saved = listOf(playlist))
        try {
            assertNull(vm.playFromCar(playlist))

            assertEquals(playlist.title, playback.queueName.value)
            assertEquals(hits, playback.currentPlaylist.value)
            assertEquals(hits.first(), playback.currentTrack.value)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    private data class NamedQueue(val track: TrackDetailsDto, val title: String, val order: List<TrackDetailsDto>, val shuffled: Boolean)

    private fun repeatingPlaylistAndDeviceTracks(pinned: Boolean): List<LocalTrack> {
        pinShuffle(pinned)
        playback.playCollection(hits, PlaylistSource.LIBRARY)
        playback.setRepeatMode(RepeatMode.ONE)
        return (10..13).map { index ->
            LocalTrack(
                id = "local_device_$index", uri = "file:///test/car/$index.wav", title = "Трек $index",
                artist = null, album = null, durationMs = 180_000, source = LocalSource.PHONE, folder = "", addedAt = 0
            )
        }
    }

    private fun assertShuffledDeviceCollection(device: List<LocalTrack>): TrackDetailsDto {
        assertEquals(PlaylistSource.DEVICE, playback.currentSource.value)
        assertEquals(RepeatMode.OFF, playback.repeatMode.value)
        assertTrue(playback.shuffled.value)
        val queue = playback.currentPlaylist.value
        assertEquals(device.map { it.id }.toSet(), queue.map { it.idString }.toSet())
        assertEquals(queue.first(), playback.currentTrack.value)
        return queue.drop(1).first()
    }

    private fun assertDeviceOrderRestored(device: List<LocalTrack>, current: TrackDetailsDto) {
        assertFalse(playback.shuffled.value)
        assertEquals(device.map { it.id }, playback.currentPlaylist.value.map { it.idString })
        assertEquals(current, playback.currentTrack.value)
    }

    private fun emitNaturalTrackEnd() {
        val player = ReflectionHelpers.getField<PlayerRepository>(playback, "playerRepository")
        val ended = ReflectionHelpers.getField<MutableSharedFlow<Unit>>(player, "_trackEndedEvent")
        assertTrue("The playback controller must be listening for natural track-end events", ended.subscriptionCount.value > 0)
        assertTrue(ended.tryEmit(Unit))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun emitNaturalTrackEndWaitingForWave() {
        awaitPlayback { playback.isPlaying.value }
        assertTrue(playback.isPlaying.value)
        val request = ReflectionHelpers.getField<Long>(playback, "startRequestId") + 1
        emitNaturalTrackEnd()
        assertEquals("Natural track end must request the next track", request, ReflectionHelpers.getField<Long>(playback, "startRequestId"))
        assertEquals("The next track must be waiting for Rotor", request, ReflectionHelpers.getField<Long?>(playback, "waveTrackAfterEndRequest"))
    }

    private fun startRepeatingPlaylistWithWaveSeed(): NamedQueue {
        restoreConnection()
        val seed = TrackDetailsDto(id = JsonPrimitive("800"), title = "Текущий трек", durationMs = 180_000)
        val title = "Подборка с повтором"
        playback.playCollection(listOf(seed) + hits, PlaylistSource.LIBRARY, trackId = seed.idString, shuffle = true, queueName = title)
        playback.setRepeatMode(RepeatMode.ONE)
        return NamedQueue(seed, title, playback.currentPlaylist.value, shuffled = true)
    }

    private fun startNamedPlaylistForWave(pinned: Boolean): NamedQueue {
        pinShuffle(pinned)
        val selected = hits.last()
        playback.playCollection(hits, PlaylistSource.LIBRARY, trackId = selected.idString, shuffle = true, queueName = "Подборка в дороге")
        assertTrue(playback.shuffled.value)
        assertEquals(selected, playback.currentPlaylist.value.first())
        return NamedQueue(
            checkNotNull(playback.currentTrack.value), checkNotNull(playback.queueName.value),
            playback.currentPlaylist.value, playback.shuffled.value
        )
    }

    private fun startWaveFromAnotherTrack() {
        restoreConnection()
        val seed = TrackDetailsDto(id = JsonPrimitive("900"), title = "Другой трек", durationMs = 180_000)
        playback.startTrackWave(seed)
        assertEquals(PlaylistSource.VIBE, playback.currentSource.value)
        assertEquals(seed, playback.currentTrack.value)
    }

    private fun assertRestoredPlaylist(before: NamedQueue) {
        awaitPlayback { playback.currentSource.value == PlaylistSource.LIBRARY && playback.currentTrack.value == before.track }
        assertEquals(PlaylistSource.LIBRARY, playback.currentSource.value)
        assertEquals(before.track, playback.currentTrack.value)
        assertEquals(before.title, playback.queueName.value)
        assertEquals(before.order, playback.currentPlaylist.value)
        assertEquals(before.shuffled, playback.shuffled.value)
    }

    private fun awaitPlayback(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.yield()
        }
    }

    private fun assertPersonalWaveStillPlaying(queue: List<TrackDetailsDto>) {
        assertEquals(WaveQueue.MY_WAVE, waveQueue().station)
        assertNull(waveQueue().activeSessionId)
        assertEquals(PlaylistSource.VIBE, playback.currentSource.value)
        assertEquals(queue.first(), playback.currentTrack.value)
        assertEquals(queue, playback.currentPlaylist.value)
        assertTrue("Switching stations must keep the player in the playing state", playback.isPlaying.value)
        val journal = ReflectionHelpers.getField<PlaybackJournal>(playback, "journal")
        assertFalse(journal.state.value.events.any { it.kind == PlaybackJournal.Kind.WAVE_STUCK })
    }

    private fun holdNetworkDuringWave(next: TrackDetailsDto? = null, beforeWaveReply: (() -> Unit)? = null): CountDownLatch {
        val gate = CountDownLatch(1)
        val api = testApi(gate) { request ->
            if (next != null && request.url.encodedPath in listOf("/rotor/session/new", "/rotor/session/fixture/tracks")) {
                beforeWaveReply?.invoke()
                waveBatch("fixture", next)
            } else {
                null
            }
        }
        installPlaybackApi(api)
        return gate
    }

    private fun installPlaybackApi(api: YandexMusicApi) {
        ReflectionHelpers.setField(playback, "api", api)
        ReflectionHelpers.setField(waveQueue(), "api", api)
        ReflectionHelpers.setField(ReflectionHelpers.getField<TrackPreloadManager>(playback, "preloadManager"), "api", api)
    }

    private class DelayedWaveReply(val fetches: Job) : AutoCloseable {
        val requested = CountDownLatch(1)
        val release = CountDownLatch(1)
        val otherRequests = CountDownLatch(1)

        override fun close() {
            release.countDown()
            otherRequests.countDown()
        }
    }

    private fun delayedWaveReply(next: TrackDetailsDto, newSeed: String): DelayedWaveReply {
        val wave = waveQueue()
        val scope = ReflectionHelpers.getField<CoroutineScope>(wave, "scope")
        val fetches = SupervisorJob(scope.coroutineContext[Job])
        ReflectionHelpers.setField(wave, "scope", CoroutineScope(scope.coroutineContext + fetches))
        val reply = DelayedWaveReply(fetches)
        val stale = playableLocalTrack(60)
        val api = testApi(reply.otherRequests) { request ->
            when (request.url.encodedPath) {
                "/rotor/session/new" -> {
                    val body = Buffer()
                    checkNotNull(request.body).writeTo(body)
                    val seeds = Json.decodeFromString<RotorSessionNewRequest>(body.readUtf8()).seeds
                    if (newSeed in seeds) {
                        waveBatch("new-station", next)
                    } else {
                        reply.requested.countDown()
                        check(reply.release.await(15, TimeUnit.SECONDS))
                        waveBatch("old-station", stale)
                    }
                }
                "/rotor/session/new-station/tracks" -> waveBatch("new-station", next)
                else -> null
            }
        }
        installPlaybackApi(api)
        return reply
    }

    private fun awaitOldWaveRequest(reply: DelayedWaveReply): Job {
        awaitPlayback { reply.requested.count == 0L }
        assertEquals("The previous Wave request must be pending", 0L, reply.requested.count)
        return reply.fetches.children.single()
    }

    private fun assertNewWaveTrackStarts(
        next: TrackDetailsDto,
        expectedQueue: List<TrackDetailsDto> = listOf(next),
        station: String = WaveQueue.MY_WAVE
    ) {
        awaitPlayback { next in waveQueue().tracks.value && playback.currentTrack.value == next && playback.isPlaying.value }
        assertEquals(station, waveQueue().station)
        assertEquals("new-station", waveQueue().activeSessionId)
        assertEquals(PlaylistSource.VIBE, playback.currentSource.value)
        assertEquals("The first track of the new station must start", next, playback.currentTrack.value)
        assertEquals(expectedQueue, playback.currentPlaylist.value)
        assertTrue(playback.isPlaying.value)
    }

    private fun waveQueue(): WaveQueue = ReflectionHelpers.getField(playback, "wave")

    private fun savePersonalWave(tracks: List<TrackDetailsDto>) = runBlocking {
        cache().saveWaveQueue(checkNotNull(auth.getActiveAccount()).folderName, tracks)
    }

    private fun catalogViewModel(): CatalogViewModel {
        val api = testApi()
        val library = LibraryRepository(api, auth, cache())
        return CatalogViewModel(
            CatalogRepository(api), playback, PlayRequests(), offline(library),
            LikedAlbumsRepository(api, auth, library, cache()),
            LikedArtistsRepository(api, auth, library, cache(), Json)
        )
    }

    private suspend fun carPlaylistsViewModel(
        playlist: UserPlaylistDto, cacheKey: String, saved: List<UserPlaylistDto> = emptyList()
    ): PlaylistsViewModel {
        val app = ApplicationProvider.getApplicationContext<YandexMusicApp>()
        val folder = checkNotNull(auth.getActiveAccount()).folderName
        val cache = cache()
        cache.saveSavedPlaylists(folder, saved)
        cache.savePlaylistTracks(folder, cacheKey, playlist.revision, hits)
        val api = testApi()
        val library = LibraryRepository(api, auth, cache)
        val repo = UserPlaylistsRepository(api, auth, library, cache)
        repo.loadCached()
        return PlaylistsViewModel(
            app, repo, playback, PlayRequests(), offline(library),
            ReflectionHelpers.getField(playback, "networkMonitor")
        )
    }

    private fun cache(): PlaylistCacheManager = ReflectionHelpers.getField(playback, "cacheManager")

    private fun offline(library: LibraryRepository): OfflineDownloads {
        val app = ApplicationProvider.getApplicationContext<YandexMusicApp>()
        return OfflineDownloads(
            app, OfflineCollections(app), ReflectionHelpers.getField(playback, "downloadManager"), library,
            ReflectionHelpers.getField(playback, "settingsRepository"), AutoDownloadBaseline(app), auth, cache()
        )
    }

    private fun waveBatch(session: String, track: TrackDetailsDto) = RotorSessionResponseDto(
        radioSessionId = session, sequence = listOf(RotorSequenceItemDto(track = track))
    )

    private fun testApi(gate: CountDownLatch? = null, waveReply: (Request) -> RotorSessionResponseDto? = { null }): YandexMusicApi {
        val type = "application/json".toMediaType()
        // The held stream and feedback requests must not block the new station's Rotor request.
        val dispatcher = Dispatcher().apply { maxRequestsPerHost = 16 }
        val client = OkHttpClient.Builder().dispatcher(dispatcher).addInterceptor { chain ->
            val request = chain.request()
            val waveResponse = waveReply(request)
            if (waveResponse != null) {
                val json = Json.encodeToString(
                    ResponseWrapper.serializer(RotorSessionResponseDto.serializer()),
                    ResponseWrapper(result = waveResponse)
                )
                return@addInterceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body(json.toResponseBody(type)).build()
            }
            gate?.await(15, TimeUnit.SECONDS)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(503).message("Test server offline").body("{}".toResponseBody(type)).build()
        }.build()
        return Retrofit.Builder().baseUrl("https://playback.invalid/").client(client)
            .addConverterFactory(Json.asConverterFactory(type)).build().create(YandexMusicApi::class.java)
    }

    private fun assertShuffledHits() {
        assertEquals(PlaylistSource.TRENDS, playback.currentSource.value)
        assertTrue(playback.shuffled.value)
        val queue = playback.currentPlaylist.value
        assertEquals(hits.size, queue.size)
        assertEquals(hits.toSet(), queue.toSet())
        assertEquals(playback.currentTrack.value, queue.first())
    }

    private fun enterOfflineMix(pinned: Boolean): List<TrackDetailsDto> {
        pinShuffle(pinned)
        playback.playHits(hits, shuffle = true)
        assertShuffledHits()
        val shuffled = playback.currentPlaylist.value
        val current = checkNotNull(playback.currentTrack.value)
        val offline = addOfflineTrack()

        val link = ReflectionHelpers.getField<LinkTracker>(playback, "link")
        link.onNetwork(false)
        val point = ReflectionHelpers.callInstanceMethod<Any>(
            playback, "captureReturnPoint", ClassParameter.from(String::class.java, current.idString)
        )
        ReflectionHelpers.callInstanceMethod<Unit>(
            playback, "playOfflineMix",
            ClassParameter.from(point.javaClass, point),
            ClassParameter.from(Int::class.javaPrimitiveType, R.string.msg_offline_no_downloads),
            ClassParameter.from(Int::class.javaObjectType, null),
            ClassParameter.from(String::class.java, null),
            ClassParameter.from(Boolean::class.javaPrimitiveType, false)
        )
        assertEquals(PlaylistSource.LIBRARY, playback.currentSource.value)
        assertEquals(offline.id, playback.currentTrack.value?.idString)
        return shuffled
    }

    private fun addOfflineTrack(): LocalTrack {
        val local = ReflectionHelpers.getField<LocalMusicRepository>(playback, "localMusic")
        ReflectionHelpers.getField<CoroutineScope>(local, "scope").cancel()
        val offline = LocalTrack(
            id = "local_offline", uri = "file:///test/car/offline.wav", title = "Скачанный трек",
            artist = null, album = null, durationMs = 180_000, source = LocalSource.PHONE, folder = "", addedAt = 0
        )
        val library = ReflectionHelpers.getField<MutableStateFlow<LocalMusicRepository.Library>>(local, "_library")
        library.value = LocalMusicRepository.Library(tracks = listOf(offline), scanned = true)
        return offline
    }

    private fun restoreConnection() {
        val app = ApplicationProvider.getApplicationContext<YandexMusicApp>()
        val manager = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        val connectivity = shadowOf(manager)
        connectivity.setActiveNetworkInfo(
            ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, true)
        )
        val capabilities = ShadowNetworkCapabilities.newInstance()
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        connectivity.setNetworkCapabilities(checkNotNull(manager.activeNetwork), capabilities)
        ReflectionHelpers.getField<LinkTracker>(playback, "link").onNetwork(true)
    }

    private fun assertRestoredHits(shuffled: List<TrackDetailsDto>, next: TrackDetailsDto) {
        assertEquals(PlaylistSource.TRENDS, playback.currentSource.value)
        assertEquals(next, playback.currentTrack.value)
        assertTrue(playback.shuffled.value)
        assertEquals(shuffled, playback.currentPlaylist.value)
    }

    private fun assertHitsInOriginalOrder(next: TrackDetailsDto) {
        assertFalse(playback.shuffled.value)
        assertEquals(hits, playback.currentPlaylist.value)
        assertEquals(next, playback.currentTrack.value)
    }

    private fun pinShuffle(pinned: Boolean) {
        // Supply the preference already observed by the controller, without running a DataStore migration.
        ReflectionHelpers.setField(playback, "shufflePinned", pinned)
    }

    private fun playableLocalTrack(index: Int): TrackDetailsDto {
        val track = localTrack(index)
        val sampleRate = 8_000
        val bytesPerSample = 2
        val bytesPerSecond = sampleRate * bytesPerSample
        val audioSize = (checkNotNull(track.durationMs) * bytesPerSecond / 1_000).toInt()
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + audioSize)
            put("WAVEfmt ".toByteArray())
            putInt(16)
            putShort(1) // PCM audio
            putShort(1) // mono
            putInt(sampleRate)
            putInt(bytesPerSecond)
            putShort(bytesPerSample.toShort())
            putShort((bytesPerSample * 8).toShort())
            put("data".toByteArray())
            putInt(audioSize)
        }
        val audio = audioFiles.newFile("track-$index.wav")
        RandomAccessFile(audio, "rw").use { file ->
            file.write(header.array())
            file.setLength(header.capacity().toLong() + audioSize)
        }
        return track.copy(localUri = Uri.fromFile(audio).toString())
    }

    private fun localTrack(index: Int) = TrackDetailsDto(
        id = JsonPrimitive("local_car_$index"), title = "Трек $index",
        localUri = "file:///test/car/$index.wav", durationMs = 180_000
    )
}
