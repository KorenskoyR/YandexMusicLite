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
import com.korenskoy.yandexmusic.data.player.PlaybackController
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.domain.repository.PlayerRepository
import com.korenskoy.yandexmusic.presentation.main.MainViewModel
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
        assertPosition(platform, vm, "known length")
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
        assertPosition(platform, vm, "unknown length")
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
        val automation = instrumentation.uiAutomation
        automation.adoptShellPermissionIdentity("android.permission.MEDIA_CONTENT_CONTROL")
        try {
            val sessions = checkNotNull(context.getSystemService(MediaSessionManager::class.java))
            return sessions.getActiveSessions(null).single { it.packageName == context.packageName }
        } finally {
            automation.dropShellPermissionIdentity()
        }
    }

    private fun assertPosition(platform: MediaController, vm: MainViewModel, phase: String) {
        waitFor { platform.playbackState?.state == PlaybackState.STATE_PLAYING }
        val state = checkNotNull(platform.playbackState)
        val ui = vm.progress.value
        val detail = "$phase ui=$ui position=${state.position} buffered=${state.bufferedPosition}"
        Log.i("SessionPosition", detail)
        assertTrue(detail, state.position >= 0 && state.bufferedPosition >= 0 && abs(state.position - ui) < 1_000)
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
