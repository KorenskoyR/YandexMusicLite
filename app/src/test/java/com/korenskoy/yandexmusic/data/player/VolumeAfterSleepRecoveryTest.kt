package com.korenskoy.yandexmusic.data.player

import android.app.Application
import android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
import android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.data.repository.PlayerRepositoryImpl
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit

/**
 * TDD regressions for Comment 2 (minimum volume / silence after head-unit sleep):
 * - Head-unit sleep clears ducking before the next requestBeforePlay();
 * - PlayerRepositoryImpl restores logicalVolume[activeIdx] = 1f and player.volume after pauseImmediatelySilent()
 *   on resume(), playTrack(), and onPlayingStateChanged(isPlaying = true) (when not crossfading);
 * - AfterRest stale-sleep + player.volume == 0f recovery restores volume and emits STALE_AFTER_REST reopen;
 * - PlaybackJournal.onPlaying logs vol=<logical>/<duck>/<streamCur>/<streamMax> after pause > 1 min;
 * - External low/muted ForwardingPlayer volume helper logs to PlaybackJournal.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class VolumeAfterSleepRecoveryTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    private class FakeFocusWorld : FocusPolicy.Actions {
        var playing = false
        var ducked = false
        var requestCount = 0
        var abandonCount = 0
        val events = mutableListOf<String>()

        override fun request(): Int {
            requestCount++
            events += "request"
            return AUDIOFOCUS_REQUEST_GRANTED
        }
        override fun abandon() {
            abandonCount++
            events += "abandon"
        }
        override fun wantsToPlay(): Boolean = playing
        override fun pause(cause: StopCause) { playing = false; events += "pause:$cause" }
        override fun resume() { playing = true; events += "resume" }
        override fun duck(on: Boolean) { ducked = on; events += "duck:$on" }
    }

    private class FakeExoState {
        var volume = 1f
        var playWhenReady = false
        var isPlaying = false
        var playbackState = Player.STATE_READY
        var currentPosition = 0L
        var duration = 120_000L
        var mediaItem: MediaItem? = null
        val listeners = mutableListOf<Player.Listener>()

        fun emitIsPlaying(value: Boolean) {
            isPlaying = value
            listeners.toList().forEach { it.onIsPlayingChanged(value) }
        }
    }

    private fun fakeExoPlayer(state: FakeExoState): ExoPlayer {
        return Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader,
            arrayOf(ExoPlayer::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "addListener" -> { state.listeners += args[0] as Player.Listener; Unit }
                "removeListener" -> { state.listeners -= args[0] as Player.Listener; Unit }
                "addAnalyticsListener", "removeAnalyticsListener" -> Unit
                "setVolume" -> { state.volume = args[0] as Float; Unit }
                "getVolume" -> state.volume
                "setPlayWhenReady" -> { state.playWhenReady = args[0] as Boolean; Unit }
                "getPlayWhenReady" -> state.playWhenReady
                "isPlaying" -> state.isPlaying
                "getPlaybackState" -> state.playbackState
                "getCurrentPosition" -> state.currentPosition
                "getDuration" -> state.duration
                "getTotalBufferedDuration" -> 10_000L
                "getBufferedPosition" -> state.currentPosition + 10_000L
                "isLoading" -> false
                "getPlayerError" -> null
                "getMediaItemCount" -> if (state.mediaItem != null) 1 else 0
                "getCurrentMediaItem" -> state.mediaItem
                "getMediaMetadata" -> state.mediaItem?.mediaMetadata ?: MediaMetadata.EMPTY
                "setMediaItem" -> { state.mediaItem = args[0] as MediaItem; state.playbackState = Player.STATE_READY; Unit }
                "clearMediaItems" -> { state.mediaItem = null; Unit }
                "prepare" -> { state.playbackState = Player.STATE_READY; Unit }
                "play" -> { state.playWhenReady = true; state.isPlaying = true; Unit }
                "pause" -> { state.playWhenReady = false; state.isPlaying = false; Unit }
                "stop" -> { state.playWhenReady = false; state.isPlaying = false; state.playbackState = Player.STATE_IDLE; Unit }
                "seekTo" -> Unit
                "release" -> Unit
                "hashCode" -> System.identityHashCode(state)
                "equals" -> args[0] === proxy
                "toString" -> "FakeExoPlayer"
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    java.lang.Double.TYPE -> 0.0
                    else -> null
                }
            }
        } as ExoPlayer
    }

    private object NoAuth : AuthRepository {
        override val activeAccount = MutableStateFlow<UserAccount?>(null)
        override val allAccounts = MutableStateFlow<List<UserAccount>>(emptyList())
        override val defaultAccountUid = MutableStateFlow<String?>(null)
        override fun isAuthorized() = flowOf(false)
        override fun saveToken(token: String) = Unit
        override fun getToken(): String? = null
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

    private fun newPreload(): TrackPreloadManager {
        val client = OkHttpClient()
        val json = Json { ignoreUnknownKeys = true }
        val api = Retrofit.Builder()
            .baseUrl("https://api.music.yandex.net/")
            .client(client)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(YandexMusicApi::class.java)
        return TrackPreloadManager(api, TrackDownloadManager(app, client), client, NoAuth, SoundMode(flowOf(false), {}, { true }))
    }

    @Test
    fun focusPolicyClearsStuckDuckFactorWhenExplicitlyStartingPlayAfterSleepWithoutGain() {
        val world = FakeFocusWorld()
        val policy = FocusPolicy(world)
        world.playing = true
        policy.onWantsToPlay(true)

        // Navigator sent CAN_DUCK right before sleep; GAIN was never delivered across sleep.
        policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(policy.hasFocus)
        assertTrue(policy.isDucked)
        assertTrue(world.ducked)

        // The head-unit sleep hook releases focus, even if Android omits GAIN.
        policy.abandon()
        assertFalse(policy.isDucked)
        assertFalse(world.ducked)
        // Wake starts a new session. Changing tracks in the old one must preserve ducking.
        world.events.clear()
        assertTrue(policy.requestBeforePlay())
        assertFalse("Stuck isDucked must clear on requestBeforePlay()", policy.isDucked)
        assertFalse("duck(false) must fire on requestBeforePlay()", world.ducked)
        assertTrue("duck:false" in world.events)

        // Meanwhile, a redundant onWantsToPlay(true) while actively ducked for a navigator must NOT unduck mid-prompt.
        policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        world.events.clear()
        policy.onWantsToPlay(true)
        assertTrue("Active navigator duck must stay ducked on redundant onWantsToPlay(true)", policy.isDucked)
        assertTrue(world.ducked)
    }

    private fun withTransition(block: (PlayerRepositoryImpl, FakeExoState, FakeExoState) -> Unit) {
        val current = FakeExoState().apply {
            mediaItem = MediaItem.Builder().setMediaId("local_1").setUri("file:///a.mp3").build()
            playWhenReady = true
            isPlaying = true
        }
        val next = FakeExoState()
        val repo = PlayerRepositoryImpl(
            fakeExoPlayer(current), fakeExoPlayer(next), newPreload(), PlaybackWakeLockHelper(app)
        )
        try {
            block(repo, current, next)
        } finally {
            repo.release()
        }
    }

    @Test
    fun endedStandbyIsPreparedAgainWithAndWithoutCrossfade() {
        for (fade in listOf(0L, 3_000L)) withTransition { repo, _, next ->
            repo.setCrossfadeDuration(fade)
            repo.prepareNextTrack("local_2", "file:///b.mp3", "Next", null, null)
            shadowOf(app.mainLooper).idle()
            assertEquals("local_2", next.mediaItem?.mediaId)
            // End arrived before the standby was made active. It cannot deliver that event twice.
            next.playbackState = Player.STATE_ENDED
            next.listeners.forEach { it.onPlaybackStateChanged(Player.STATE_ENDED) }
            repo.playTrack("local_2", "file:///b.mp3", "Next", null, null, crossfade = true)
            shadowOf(app.mainLooper).idle()
            assertEquals("fade=$fade", Player.STATE_READY, next.playbackState)
            assertTrue(next.playWhenReady)
        }
    }

    @Test
    fun readyStandbyIsReusedWithoutResettingItsBuffer() = withTransition { repo, _, next ->
        repo.prepareNextTrack("local_2", "file:///b.mp3", "Next", null, null)
        shadowOf(app.mainLooper).idle()
        val prepared = checkNotNull(next.mediaItem)
        repo.playTrack("local_2", "file:///b.mp3", "Next", null, null, crossfade = true)
        shadowOf(app.mainLooper).idle()
        assertSame(prepared, next.mediaItem)
        assertTrue(next.playWhenReady)
    }

    @Test
    fun pauseWhileFreeingOutgoingPlayerCannotStartThePendingTrack() {
        for (reason in listOf("manual", "focus", "timer")) withTransition { repo, current, next ->
            repo.playTrack("local_2", "file:///b.mp3", "Next", null, null, crossfade = true)
            shadowOf(app.mainLooper).idle()
            assertTrue(repo.inTransition)
            // A second transition yields while the outgoing slot is being faded out.
            repo.playTrack("local_3", "file:///c.mp3", "Third", null, null, crossfade = true)
            shadowOf(app.mainLooper).idle()
            assertEquals("local_2", repo.currentTrackId.value)
            when (reason) {
                "manual" -> repo.pause()
                "focus" -> repo.pauseImmediatelySilent()
                "timer" -> repo.fadeOutAndPause(80L)
            }
            shadowOf(app.mainLooper).idleFor(500L, TimeUnit.MILLISECONDS)
            assertFalse("pending track took over after $reason pause", current.playWhenReady)
            assertFalse(next.playWhenReady)
            assertFalse(repo.isPlaying.value)
        }
    }

    @Test
    fun pauseImmediatelySilentFollowedByResumeAndPlayingCallbackRestoresFullVolume() {
        val stateA = FakeExoState().apply {
            mediaItem = MediaItem.Builder().setMediaId("local_1").setUri("file:///a.mp3").build()
            playWhenReady = true
            isPlaying = true
        }
        val stateB = FakeExoState()
        val journal = PlaybackJournal(now = { 10_000L })
        val repo = PlayerRepositoryImpl(
            playerA = fakeExoPlayer(stateA),
            playerB = fakeExoPlayer(stateB),
            preloadManager = newPreload(),
            wakeLockHelper = PlaybackWakeLockHelper(app),
            journal = journal
        )
        try {
            repo.pauseImmediatelySilent()
            assertEquals(0f, stateA.volume, 0.0001f)
            assertEquals(0f, stateB.volume, 0.0001f)

            // Resume restores logicalVolume and player.volume to 1f.
            assertTrue(repo.resume())
            assertEquals(1f, stateA.volume, 0.0001f)

            // Even if an external MediaSession/OEM muted player.volume to 0f without going through resume(),
            // onPlayingStateChanged(isPlaying = true) (not crossfading) restores 1f.
            stateA.volume = 0f
            stateA.emitIsPlaying(true)
            assertEquals(1f, stateA.volume, 0.0001f)

            // playTrack() after silent pause guarantees active player volume is restored to 1f before playback.
            repo.pauseImmediatelySilent()
            assertEquals(0f, stateA.volume, 0.0001f)
            repo.playTrack("local_2", "file:///b.mp3", "Song 2", "Artist", null, crossfade = false)
            shadowOf(app.mainLooper).idle()
            assertEquals(1f, repo.getActivePlayer().volume, 0.0001f)
        } finally {
            repo.release()
        }
    }

    @Test
    fun afterRestVolumeZeroWhilePlayingRestoresVolumeAndTriggersReopenWhenStale() {
        var elapsed = 1_000_000L
        var uptime = 1_000_000L
        val afterRest = AfterRest(elapsed = { elapsed }, uptime = { uptime })
        afterRest.onPaused()
        // Sleep across SLEPT_MS so staleFor() is non-null.
        elapsed += AfterRest.SLEPT_MS + 10_000L

        val stateA = FakeExoState().apply {
            mediaItem = MediaItem.Builder().setMediaId("track_99").setUri("https://cdn.example/99.mp3").build()
            volume = 0f
            playWhenReady = true
            isPlaying = true
            currentPosition = 45_000L
        }
        val stateB = FakeExoState()
        val journal = PlaybackJournal(now = { 2_000_000L })
        val repo = PlayerRepositoryImpl(
            playerA = fakeExoPlayer(stateA),
            playerB = fakeExoPlayer(stateB),
            preloadManager = newPreload(),
            wakeLockHelper = PlaybackWakeLockHelper(app),
            journal = journal,
            afterRest = afterRest
        )
        try {
            repo.playTrack("local_99", "file:///99.mp3", "Song 99", "Artist", null, crossfade = false)
            shadowOf(app.mainLooper).idle()
            val active = repo.getActivePlayer()
            val activeState = if (active === repo.getActivePlayer() && stateB.mediaItem?.mediaId == "local_99") stateB else stateA
            activeState.isPlaying = false
            activeState.emitIsPlaying(false)
            activeState.volume = 0f
            elapsed += AfterRest.SLEPT_MS + 5_000L
            activeState.emitIsPlaying(true)
            assertEquals("Volume must be restored to 1f after rest", 1f, active.volume, 0.0001f)
            assertTrue(
                "Stale rest with zero volume must record REOPENED_AFTER_REST",
                journal.state.value.events.any { it.kind == PlaybackJournal.Kind.REOPENED_AFTER_REST }
            )
        } finally {
            repo.release()
        }
    }

    @Test
    fun journalLogsVolumeSnapshotAfterPauseLongerThanOneMinuteOnly() {
        var now = 1_000_000L
        val journal = PlaybackJournal(now = { now })
        journal.expectPause(StopCause.USER_APP)
        journal.onPaused("Track A")
        now += 30_000L
        journal.onPlaying("Track A", volumeDetail = "vol=1.00/1.00/10/15")
        assertFalse(
            "Short pause (<= 1 min) should not emit vol= snapshot",
            journal.state.value.events.any { it.detail?.contains("vol=") == true }
        )

        journal.expectPause(StopCause.USER_APP)
        journal.onPaused("Track A")
        now += 61_000L
        journal.onPlaying("Track A", volumeDetail = "vol=1.00/0.20/12/15")
        assertTrue(
            "Pause > 1 min must record vol=<logical>/<duck>/<streamCur>/<streamMax>",
            journal.state.value.events.any { it.kind == PlaybackJournal.Kind.SERVICE && it.detail == "vol=1.00/0.20/12/15" }
        )
    }

    @Test
    fun externalLowVolumeAndMuteCallsAreFormattedAndLoggedByMusicServiceRule() {
        assertTrue(MusicServiceFocusRules.shouldLogExternalVolume(0.0f))
        assertTrue(MusicServiceFocusRules.shouldLogExternalVolume(0.049f))
        assertFalse(MusicServiceFocusRules.shouldLogExternalVolume(0.05f))
        assertFalse(MusicServiceFocusRules.shouldLogExternalVolume(0.2f))

        val serviceFile = File("src/main/java/com/korenskoy/yandexmusic/data/player/MusicService.kt")
            .takeIf { it.exists() }
            ?: File("app/src/main/java/com/korenskoy/yandexmusic/data/player/MusicService.kt")
        val source = serviceFile.readText()
        assertTrue(source.contains("override fun setVolume(volume: Float)"))
        assertTrue(source.contains("override fun setDeviceMuted("))
        assertTrue(source.contains("override fun setDeviceVolume("))
        val onDestroyBody = source.substringAfter("override fun onDestroy()").substringBefore("companion object")
        assertTrue("onDestroy must clear equalizer.onAnnounced callback", onDestroyBody.contains("equalizer.onAnnounced = {}"))
    }

    @Test
    fun focusPolicyOnListenerPauseImmediatelyReleasesFocusAndExplicitPlayReacquiresIt() {
        val world = FakeFocusWorld().apply { playing = true }
        val policy = FocusPolicy(world)
        assertTrue(policy.requestBeforePlay())
        assertEquals(1, world.requestCount)

        // Explicit pause immediately releases focus and clears stuck ducking
        policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(world.ducked)
        world.playing = false
        policy.onListenerPause()
        assertEquals(1, world.abandonCount)
        assertFalse(policy.hasFocus)
        assertFalse(policy.isDucked)
        assertFalse(world.ducked)

        // Next explicit Play re-requests focus cleanly at full volume
        world.playing = true
        assertTrue(policy.requestBeforePlay())
        assertEquals(2, world.requestCount)
        assertTrue(policy.hasFocus)
        assertFalse(world.ducked)
    }

    @Test
    fun journalSkipsLazyVolumeProviderWhenNotAfterLongPause() {
        var now = 1_000_000L
        var providerCalls = 0
        val journal = PlaybackJournal(now = { now })

        // No prior pause
        journal.onPlaying("Track A", volumeDetailProvider = { providerCalls++; "vol=1.00/1.00/5/15" })
        assertEquals(0, providerCalls)

        // Short pause (<= 60s)
        journal.expectPause(StopCause.USER_APP)
        journal.onPaused("Track A")
        now += 60_000L
        journal.onPlaying("Track A", volumeDetailProvider = { providerCalls++; "vol=1.00/1.00/5/15" })
        assertEquals(0, providerCalls)

        // Long pause (> 60s)
        journal.expectPause(StopCause.USER_APP)
        journal.onPaused("Track A")
        now += 60_001L
        journal.onPlaying("Track A", volumeDetailProvider = { providerCalls++; "vol=1.00/1.00/8/15" })
        assertEquals(1, providerCalls)
        assertTrue(journal.state.value.events.any { it.detail == "vol=1.00/1.00/8/15" })
    }

    @Test
    fun awaitingIncomingPreventsReopenAfterRestDuringSeekOrTransition() {
        var elapsed = 1_000_000L
        val afterRest = AfterRest(elapsed = { elapsed }, uptime = { elapsed })
        val stateA = FakeExoState().apply {
            mediaItem = MediaItem.Builder().setMediaId("local_10").setUri("file:///10.mp3").build()
            playWhenReady = true
            isPlaying = true
        }
        val stateB = FakeExoState()
        val journal = PlaybackJournal(now = { 2_000_000L })
        val repo = PlayerRepositoryImpl(
            playerA = fakeExoPlayer(stateA),
            playerB = fakeExoPlayer(stateB),
            preloadManager = newPreload(),
            wakeLockHelper = PlaybackWakeLockHelper(app),
            journal = journal,
            afterRest = afterRest
        )
        try {
            repo.playTrack("local_10", "file:///10.mp3", "Song 10", "Artist", null, crossfade = false)
            shadowOf(app.mainLooper).idle()
            val activeState = if (stateB.mediaItem?.mediaId == "local_10") stateB else stateA
            activeState.emitIsPlaying(false)
            activeState.volume = 0f
            elapsed += AfterRest.SLEPT_MS + 5_000L
            // seekTo sets awaitingIncoming = true via finishCrossfadeNow(..., startAwaitingIncoming = true)
            repo.seekTo(15_000L)
            activeState.emitIsPlaying(true)
            assertFalse(
                "REOPENED_AFTER_REST must not fire while awaitingIncoming is true",
                journal.state.value.events.any { it.kind == PlaybackJournal.Kind.REOPENED_AFTER_REST }
            )
        } finally {
            repo.release()
        }
    }
}
