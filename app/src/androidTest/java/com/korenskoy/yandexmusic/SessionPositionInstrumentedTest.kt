package com.korenskoy.yandexmusic

import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.AudioFocusBridge
import com.korenskoy.yandexmusic.data.player.PlaybackController
import com.korenskoy.yandexmusic.data.player.PlaybackJournal
import com.korenskoy.yandexmusic.data.player.StopCause
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.domain.repository.PlayerRepository
import com.korenskoy.yandexmusic.presentation.main.MainViewModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

/** Exercise the real transport adapter and Android's platform session, independently of HTTP and the cache. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class SessionPositionInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun lastFiniteTrackKeepsItsPositionWithoutAContentLength() = withLocalSession { platform, vm, repository, queue, bytes ->
        assertPosition(platform, vm, repository, "known length")
        // Same player, identity, queue and bytes, now with no length at open().
        val source = ProgressiveMediaSource.Factory(DataSource.Factory { WithoutLength(ByteArrayDataSource(bytes)) })
        instrumentation.runOnMainSync {
            val player = repository.activePlayerState.value
            player.setMediaSource(source.createMediaSource(checkNotNull(player.currentMediaItem)))
            player.prepare()
            player.play()
        }
        waitFor {
            val player = repository.activePlayerState.value
            player.isPlaying && player.isCurrentMediaItemLive && player.currentPosition > 1_500
        }
        check(vm.currentTrack.value?.idString == queue.last().idString)
        check(vm.currentTrackIndex.value == queue.lastIndex)
        assertPosition(platform, vm, repository, "unknown length")
    }

    @Test
    fun pauseBeforeIncomingStartsUpdatesTheSamePlatformSession() = withLocalSession { platform, _, repo, _, _ ->
        val token = platform.sessionToken
        val controls = platform.transportControls
        // Freeze the hand-off after the incoming slot is ready but before the fade starts it.
        instrumentation.runOnMainSync {
            val incoming = repo.activePlayerState.value
            check(incoming.isPlaying)
            repo.javaClass.getDeclaredField("awaitingIncoming").apply { isAccessible = true }.setBoolean(repo, true)
            incoming.pause()
            incoming.seekTo(0)
            check(!incoming.playWhenReady && repo.isPlaying.value)
        }
        waitFor {
            val p = repo.activePlayerState.value
            !p.isLoading && p.playbackState == Player.STATE_READY &&
                platform.playbackState?.state == PlaybackState.STATE_PLAYING
        }
        // Drain callbacks from setting up the waiting slot before issuing the only external command.
        instrumentation.waitForIdleSync()
        check(platform.playbackState?.state == PlaybackState.STATE_PLAYING)
        val title = checkNotNull(platform.metadata?.description?.title).toString()
        val updates = mutableListOf<Int>()
        val observer = object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                state?.let { updates.add(it.state) }
            }
        }
        instrumentation.runOnMainSync { platform.registerCallback(observer) }
        try {
            // An unrelated player update can also refresh Android. Verify the handoff itself.
            val pausedSlot = runBlocking {
                val signal = async(start = CoroutineStart.UNDISPATCHED) { repo.pausedHandoffs.first() }
                controls.pause()
                withTimeout(10_000) { signal.await() }
            }
            check(pausedSlot === repo.activePlayerState.value)
            waitFor {
                !repo.isAwaitingIncoming && !repo.isPlaying.value && !repo.activePlayerState.value.playWhenReady &&
                    platform.playbackState?.state == PlaybackState.STATE_PAUSED && PlaybackState.STATE_PAUSED in updates
            }
            check(platformController().sessionToken == token)
            check(platform.metadata?.description?.title?.toString() == title)
            instrumentation.runOnMainSync { updates.clear() }
            controls.play()
            waitFor {
                repo.isPlaying.value && platform.playbackState?.state == PlaybackState.STATE_PLAYING &&
                    PlaybackState.STATE_PLAYING in updates
            }
            check(platformController().sessionToken == token)
            check(platform.metadata?.description?.title?.toString() == title)
        } finally {
            instrumentation.runOnMainSync { platform.unregisterCallback(observer) }
        }
        InstrumentationRegistry.getArguments().getString("ymlRun")?.let { tokenId ->
            require(tokenId.matches(Regex("[a-f0-9]{32}")))
            Log.i("YmlLab", "COMPLETE $tokenId sessionPause")
        }
    }

    @Test
    fun systemControllerCanPauseAndResumeAfterSkippingTracks() = withLocalSession { platform, vm, repo, queue, _ ->
        val controls = platform.transportControls
        val token = platform.sessionToken
        fun pauseAndResume(index: Int) {
            controls.pause()
            waitFor { !repo.isPlaying.value && platform.playbackState?.state == PlaybackState.STATE_PAUSED }
            check(platformController().sessionToken == token)
            controls.play()
            waitFor {
                repo.isPlaying.value && vm.currentTrack.value?.idString == queue[index].idString &&
                    platform.playbackState?.state == PlaybackState.STATE_PLAYING
            }
        }
        check(platform.sessionActivity != null)
        pauseAndResume(queue.lastIndex)
        controls.seekTo(0)
        waitFor { vm.progress.value < 2_000 }
        controls.skipToPrevious()
        waitFor { vm.currentTrack.value?.idString == queue.first().idString && repo.isPlaying.value }
        pauseAndResume(0)
        controls.skipToNext()
        waitFor { vm.currentTrack.value?.idString == queue.last().idString && repo.isPlaying.value }
        pauseAndResume(queue.lastIndex)
    }

    @Test
    fun streamMutePausesAndUnmuteRestoresOnlyOwnedPause() = withLocalSession { _, vm, repo, _, _ ->
        val audio = context.getSystemService(android.media.AudioManager::class.java)
        val music = android.media.AudioManager.STREAM_MUSIC
        val controller: PlaybackController = field(vm, "playbackController")
        val journal: PlaybackJournal = field(controller, "journal")
        journal.clear()
        val initial = audio.getStreamVolume(music)
        check(!audio.isStreamMute(music) && initial > 0) { "Disposable AVD must start unmuted" }
        fun mute(on: Boolean) {
            val direction = if (on) android.media.AudioManager.ADJUST_MUTE else android.media.AudioManager.ADJUST_UNMUTE
            audio.adjustStreamVolume(music, direction, 0)
            waitFor { audio.isStreamMute(music) == on }
        }
        try {
            mute(true)
            waitFor { !repo.isPlaying.value }
            val position = vm.progress.value
            Thread.sleep(800)
            check(kotlin.math.abs(vm.progress.value - position) < 300)
            mute(false)
            waitFor { repo.isPlaying.value && vm.progress.value > position + 300 }
            mute(true)
            waitFor { !repo.isPlaying.value }
            instrumentation.runOnMainSync { vm.setPlayingByVoice(false) }
            mute(false)
            Thread.sleep(900)
            check(!repo.isPlaying.value)
            check(audio.getStreamVolume(music) == initial)
            val reports = journal.focusReport().split("Эпизод №").drop(1)
            check(reports.size == 2 && reports.all { " MUTE " in it && " UNMUTE " in it })
            check(" PLAY " !in reports.first() && " PLAY " in reports.last())
        } finally {
            if (audio.isStreamMute(music)) mute(false)
        }
    }

    @Test
    fun simulatedHeadUnitSleepCancelsProbeAndReleasesFocus() = withLocalSession { _, vm, repo, _, _ ->
        val controller: PlaybackController = field(vm, "playbackController")
        val journal: PlaybackJournal = field(controller, "journal")
        val bridge: AudioFocusBridge = field(controller, "audioFocusBridge")
        journal.clear()
        try {
            // Same two actions as DeviceWake. No claim about receiving a vendor-specific broadcast.
            instrumentation.runOnMainSync {
                controller.pause(StopCause.USER_DEVICE)
                bridge.releaseFocusAndSessionNow()
            }
            waitFor { !repo.isPlaying.value }
            Thread.sleep(1_100)
            instrumentation.runOnMainSync { check(!bridge.ensureFocusBeforePlay()) }
            val report = journal.focusReport()
            check(" BLOCK_SLEEP " in report)
            check(" SLEEP " in report && " RELEASE " in report)
            check(" MOVING " !in report && " RESUME " !in report)
            check(!repo.isPlaying.value)
        } finally {
            instrumentation.runOnMainSync { bridge.onHeadUnitAwake() }
        }
    }

    private fun withLocalSession(
        probe: (MediaController, MainViewModel, PlayerRepository, List<TrackDetailsDto>, ByteArray) -> Unit
    ) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("ymlLab") == "disposable")
        check(listOf("ro.kernel.qemu", "ro.boot.qemu").any { key ->
            val shell = instrumentation.uiAutomation.executeShellCommand("getprop $key")
            ParcelFileDescriptor.AutoCloseInputStream(shell).bufferedReader().use { it.readText().trim() == "1" }
        })
        // MPEG-1 Layer III stereo silence, 320 kbit/s, 48 kHz. No Xing, Info or duration tag.
        val frame = ByteArray(960)
        byteArrayOf(0xff.toByte(), 0xfb.toByte(), 0xe4.toByte(), 0).copyInto(frame)
        val bytes = ByteArray(5_000 * frame.size) { frame[it % frame.size] }
        val file = File.createTempFile("session", ".mp3", context.cacheDir)
        val queue = (1..2).map {
            TrackDetailsDto(
                id = JsonPrimitive("local_session_$it"), title = "Session $it",
                durationMs = 120_000L, localUri = Uri.fromFile(file).toString()
            )
        }
        try {
            file.writeBytes(bytes)
            TestAuthSeed.seedVerifiedPlusAccount(context)
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                lateinit var vm: MainViewModel
                lateinit var repository: PlayerRepository
                activity.onActivity {
                    vm = ViewModelProvider(it)[MainViewModel::class.java]
                    val controller: PlaybackController = field(vm, "playbackController")
                    repository = field(controller, "playerRepository")
                    vm.playTrack(queue.last().idString, queue, PlaylistSource.DEVICE)
                }
                try {
                    waitFor { vm.progress.value > 500 && repository.isPlaying.value }
                    val platform = platformController()
                    probe(platform, vm, repository, queue, bytes)
                } finally {
                    instrumentation.runOnMainSync { vm.stopAndClearPlayer() }
                }
            }
        } finally {
            TestAuthSeed.clearAccounts(context)
            file.delete()
        }
    }

    private fun platformController(): MediaController {
        if (android.os.Build.VERSION.SDK_INT <= 30) return notificationController(context)
        val automation = instrumentation.uiAutomation
        automation.adoptShellPermissionIdentity("android.permission.MEDIA_CONTENT_CONTROL")
        try {
            val sessions = checkNotNull(context.getSystemService(MediaSessionManager::class.java))
            return sessions.getActiveSessions(null).single { it.packageName == context.packageName }
        } finally {
            automation.dropShellPermissionIdentity()
        }
    }

    private fun assertPosition(platform: MediaController, vm: MainViewModel, repository: PlayerRepository, phase: String) {
        waitFor { platform.playbackState?.state == PlaybackState.STATE_PLAYING }
        val posted = SystemClock.elapsedRealtime()
        var valid = false
        lateinit var detail: String
        instrumentation.runOnMainSync {
            val started = SystemClock.elapsedRealtime()
            val state = checkNotNull(platform.playbackState)
            val player = repository.activePlayerState.value
            val ui = vm.progress.value
            val raw = player.currentPosition
            detail = "$phase ui=$ui position=${state.position} buffered=${state.bufferedPosition}" +
                " player=$raw repository=${repository.progress.value} speed=${state.playbackSpeed}" +
                " mainDelay=${started - posted} readMs=${SystemClock.elapsedRealtime() - started}" +
                " sessionAge=${started - state.lastPositionUpdateTime} duration=${player.duration}"
            Log.i("SessionPosition", detail)
            valid = state.position >= 0 && state.bufferedPosition >= 0 && abs(state.position - ui) < 1_000
        }
        assertTrue(detail, valid)
    }

    private fun waitFor(condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < end) {
            var ready = false
            instrumentation.runOnMainSync { ready = condition() }
            if (ready) return
            Thread.sleep(80)
        }
        error("Timed out waiting for playback")
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(instance: Any, name: String): T =
        instance.javaClass.getDeclaredField(name).run { isAccessible = true; get(instance) as T }

    private class WithoutLength(private val source: DataSource) : DataSource by source {
        override fun open(dataSpec: DataSpec): Long {
            source.open(dataSpec)
            return C.LENGTH_UNSET.toLong()
        }
    }
}
