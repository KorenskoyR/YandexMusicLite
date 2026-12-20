package com.korenskoy.yandexmusic

import android.app.Notification
import android.app.NotificationManager
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.korenskoy.yandexmusic.data.player.PodcastPlayback
import com.korenskoy.yandexmusic.data.podcast.*
import com.korenskoy.yandexmusic.presentation.podcast.PodcastAction
import com.korenskoy.yandexmusic.presentation.podcast.PodcastViewModel
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Disposable AVD only. Exercise the installed app, real decoder and its own notification token. */
@RunWith(AndroidJUnit4::class)
class PodcastSystemPlayerTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val args = InstrumentationRegistry.getArguments()

    private fun fixture(entry: PodcastHistoryEntry): File {
        val dir = File(context.noBackupFilesDir, "rss-downloads/" + PodcastDownloads.keyFor(entry))
        check(dir.mkdirs())
        File(dir, "episode.json").writeText(Json.encodeToString(entry))
        val bytes = 16000 * 2 * 360
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(bytes)
        File(dir, "audio").outputStream().use { out ->
            out.write(header.array())
            val wave = ByteBuffer.allocate(32000).order(ByteOrder.LITTLE_ENDIAN)
            repeat(16000) { wave.putShort((800 * kotlin.math.sin(it * Math.PI / 20)).toInt().toShort()) }
            repeat(360) { out.write(wave.array()) }
        }
        return dir
    }

    @Suppress("DEPRECATION")
    private fun token() = manager.activeNotifications.firstOrNull {
        it.notification.category == Notification.CATEGORY_TRANSPORT &&
            it.notification.flags and Notification.FLAG_FOREGROUND_SERVICE != 0
    }?.notification?.extras?.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION)

    private fun await(label: String, condition: () -> Boolean) {
        val start = SystemClock.elapsedRealtime()
        while (!condition()) {
            if (SystemClock.elapsedRealtime() - start > 10000) fail(label)
            Thread.sleep(100)
        }
    }

    @Test fun engineAndAndroidTransportStayTogether() {
        org.junit.Assume.assumeTrue(args.getString("isolatedSession") == "true" && android.os.Build.HARDWARE.startsWith("ranchu"))
        val id = System.nanoTime()
        val entries = (1..3).map {
            PodcastHistoryEntry(PodcastEpisode("QA $it", "https://example.org/$id/$it.wav", "audio/wav"),
                "https://example.org/$id/rss", "QA")
        }
        val dirs = entries.map(::fixture)
        val activity = ActivityScenario.launch(MainActivity::class.java)
        try {
            lateinit var vm: PodcastViewModel
            lateinit var playback: PodcastPlayback
            activity.onActivity {
                vm = ViewModelProvider(it)[PodcastViewModel::class.java]
                playback = PodcastViewModel::class.java.getDeclaredField("player").run {
                    isAccessible = true
                    get(vm) as PodcastPlayback
                }
            }
            fun engine(): Pair<Int, Long> {
                var sample = -1 to -1L
                inst.runOnMainSync {
                    val p = playback.sessionPlayer.value
                    if (p != null) sample = p.playbackState to (if (p.isPlaying) p.currentPosition else -1L)
                }
                return sample
            }
            inst.runOnMainSync { vm.action(PodcastAction.Resume(entries[1])) }
            await("decoder readiness") { engine().let { it.first == Player.STATE_READY && it.second > 1000 } }
            await("foreground media notification") { token() != null }
            val system = MediaController(context, checkNotNull(token()))
            val controls = system.transportControls
            fun position(s: PlaybackState): Long = s.position +
                ((SystemClock.elapsedRealtime() - s.lastPositionUpdateTime) * s.playbackSpeed).toLong()
            fun checkSync() {
                val p = engine()
                val s = checkNotNull(system.playbackState)
                val details = "engine=$p system=${s.state} pos=${s.position} speed=${s.playbackSpeed} projected=${position(s)}"
                android.util.Log.i("YapodSessionQA", details)
                assertEquals(details, Player.STATE_READY, p.first)
                assertEquals(details, PlaybackState.STATE_PLAYING, s.state)
                assertTrue(details, s.playbackSpeed > 0 && p.second > 0 && kotlin.math.abs(position(s) - p.second) < 1500)
                assertTrue(details, s.actions and PlaybackState.ACTION_PAUSE != 0L)
                assertEquals(system.sessionToken, token())
            }
            checkSync()
            controls.pause()
            await("platform pause") { system.playbackState?.state == PlaybackState.STATE_PAUSED && engine().second < 0 }
            val pausedAt = system.playbackState!!.position
            Thread.sleep(700)
            assertEquals(pausedAt, system.playbackState!!.position)
            controls.seekTo(31000)
            await("seek while paused") { system.playbackState!!.position in 30900L..31500L }
            controls.play()
            await("platform resume") { engine().second > 32000 }
            checkSync()
            inst.runOnMainSync {
                playback.play(entries[1].episode, entries[1].feedUrl, "QA", entries.map { it.episode })
            }
            val next = PlaybackState.ACTION_SKIP_TO_NEXT
            val prev = PlaybackState.ACTION_SKIP_TO_PREVIOUS
            fun skips() = system.playbackState!!.actions and (next or prev)
            await("both neighbors") { skips() == (next or prev) }
            controls.skipToNext()
            await("last episode") { playback.state.value.episode == entries.last().episode && skips() == prev && engine().second > 500 }
            checkSync()
            controls.skipToPrevious()
            await("middle episode") { playback.state.value.episode == entries[1].episode && skips() == (next or prev) }
            controls.skipToPrevious()
            await("first episode") { playback.state.value.episode == entries.first().episode && skips() == next && engine().second > 700 }
            checkSync()
            if (args.getString("background") == "true") {
                val device = UiDevice.getInstance(inst)
                device.pressHome()
                val start = engine().second
                repeat(6) {
                    if (it == 1) device.sleep()
                    if (it == 5) device.wakeUp()
                    Thread.sleep(30000)
                    checkSync()
                }
                assertTrue(engine().second > start + 170000)
            }
            controls.stop()
            await("system stop") { engine().first == Player.STATE_IDLE && system.playbackState?.state != PlaybackState.STATE_PLAYING }
        } finally {
            activity.close()
            dirs.forEach { it.deleteRecursively() }
        }
    }

    @Test fun downloadedEpisodeFromUiToMusicAndBack() {
        org.junit.Assume.assumeTrue(args.getString("isolatedSession") == "true" && android.os.Build.HARDWARE.startsWith("ranchu"))
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            inst.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        val id = System.nanoTime()
        val entry = PodcastHistoryEntry(PodcastEpisode("Offline QA", "https://example.org/$id/qa.wav", "audio/wav"),
            "https://example.org/$id/rss", "Test")
        val dir = fixture(entry)
        val resolver = context.contentResolver
        val uri = checkNotNull(resolver.insert(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "Test-$id.wav")
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "audio/wav")
            }))
        val intent = android.content.Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_OPEN_TAB, "podcasts").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { output ->
                File(dir, "audio").inputStream().use { it.copyTo(output) }
            }
            ActivityScenario.launch<MainActivity>(intent).use { activity ->
                val device = UiDevice.getInstance(inst)
                fun tap(text: String) {
                    val node = device.wait(androidx.test.uiautomator.Until.findObject(androidx.test.uiautomator.By.text(text)), 12000)
                    checkNotNull(node) { "Missing $text" }.click()
                }
                val link = device.wait(androidx.test.uiautomator.Until.findObject(androidx.test.uiautomator.By.text("Подкасты без входа")), 2000)
                link?.click()
                tap("Медиатека")
                if (!device.wait(androidx.test.uiautomator.Until.hasObject(androidx.test.uiautomator.By.text("Offline QA")), 2000)) {
                    device.swipe(device.displayWidth / 2, device.displayHeight * 3 / 4, device.displayWidth / 2, device.displayHeight / 3, 25)
                }
                tap("Offline QA")
                await("episode notification") { token() != null }
                val system = MediaController(context, checkNotNull(token()))
                fun playing(title: String) = system.playbackState?.state == PlaybackState.STATE_PLAYING &&
                    system.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) == title
                await("episode from library") { playing("Offline QA") }
                assertTrue(device.wait(androidx.test.uiautomator.Until.hasObject(androidx.test.uiautomator.By.desc("Пауза")), 6000))
                val track = com.korenskoy.yandexmusic.data.local.LocalTrack("local_m" + uri.lastPathSegment,
                    uri.toString(), "QA music", "Artist", null, 360000,
                    com.korenskoy.yandexmusic.data.local.LocalSource.PHONE, "Music/", 0L)
                lateinit var music: com.korenskoy.yandexmusic.presentation.main.MainViewModel
                activity.onActivity {
                    music = ViewModelProvider(it)[com.korenskoy.yandexmusic.presentation.main.MainViewModel::class.java]
                    music.playLocal(track, listOf(track))
                }
                await("music takeover") { playing(track.title) && music.isPlaying.value && music.progress.value > 500 }
                assertEquals(system.sessionToken, token())
                system.transportControls.pause()
                await("music pause") { !music.isPlaying.value && system.playbackState?.state == PlaybackState.STATE_PAUSED }
                system.transportControls.play()
                await("music resume") { playing(track.title) && music.isPlaying.value }
                activity.onActivity { ViewModelProvider(it)[PodcastViewModel::class.java].action(PodcastAction.Resume(entry)) }
                await("podcast returns") { playing("Offline QA") && !music.isPlaying.value }
                assertEquals(system.sessionToken, token())
                system.transportControls.pause()
                await("podcast pause") { system.playbackState?.state == PlaybackState.STATE_PAUSED }
            }
        } finally {
            resolver.delete(uri, null, null)
            dir.deleteRecursively()
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun exoPlayerDecodesFlacFromSource() {
        org.junit.Assume.assumeTrue(args.getString("isolatedSession") == "true" && android.os.Build.HARDWARE.startsWith("ranchu"))
        val source = File.createTempFile("session-qa", ".flac", context.cacheDir)
        lateinit var player: androidx.media3.exoplayer.ExoPlayer
        try {
            inst.context.assets.open("quality-selftest.flac").use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            val extractor = android.media.MediaExtractor()
            try {
                extractor.setDataSource(source.path)
                android.util.Log.i("YapodFlacQA", "framework=" + extractor.getTrackFormat(0).getString(android.media.MediaFormat.KEY_MIME))
            } finally { extractor.release() }
            inst.runOnMainSync {
                player = androidx.media3.exoplayer.ExoPlayer.Builder(context).build()
                player.volume = 0f
                player.repeatMode = Player.REPEAT_MODE_ONE
                player.setMediaItem(androidx.media3.common.MediaItem.fromUri(android.net.Uri.fromFile(source)))
                player.prepare()
                player.play()
            }
            await("FLAC input format and decoded audio buffers") {
                var ready = false
                inst.runOnMainSync {
                    val mime = player.audioFormat?.sampleMimeType
                    val played = player.audioDecoderCounters?.renderedOutputBufferCount ?: 0
                    ready = player.isPlaying && player.currentPosition > 150 && played > 0 &&
                        com.korenskoy.yandexmusic.data.repository.resolveDetectedAudioFormat("tone", mime, -1, -1)?.codec == "FLAC"
                    if (ready) android.util.Log.i("YapodFlacQA", "exo=$mime buffers=$played position=" + player.currentPosition)
                }
                ready
            }
        } finally {
            inst.runOnMainSync { player.release() }
            source.delete()
        }
    }
}
