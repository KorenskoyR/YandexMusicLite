package com.korenskoy.yandexmusic

import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager
import com.korenskoy.yandexmusic.data.player.DeliverySnapshot
import com.korenskoy.yandexmusic.data.player.DeliverySource
import com.korenskoy.yandexmusic.data.player.LinkState
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.data.player.SoundQuality
import com.korenskoy.yandexmusic.data.reserve.RoadReserve
import com.korenskoy.yandexmusic.presentation.main.MainViewModel
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

/** A minute of 500 Hz mono audio. The test asset contains four independent MPEG-1 Layer III
 * frames (48 kHz, 192 kb/s, 24 ms each), encoded with the bit reservoir disabled. */
internal fun writeTestMp3(file: File) {
    val frames = InstrumentationRegistry.getInstrumentation().context.assets.open("tonal-192.mp3").use { it.readBytes() }
    check(frames.size == 4 * 576)
    file.outputStream().buffered().use { out -> repeat(625) { out.write(frames) } }
}

/**
 * The real player with the network really turned off: what plays when, and what happens when it comes
 * back. No account is needed: the tracks in the reserve are generated here.
 */
@RunWith(AndroidJUnit4::class)
class RoadFallbackInstrumentedTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var scenario: ActivityScenario<MainActivity>
    private lateinit var vm: MainViewModel
    private lateinit var reserve: RoadReserve

    private fun shell(command: String) {
        instrumentation.uiAutomation.executeShellCommand(command).close()
    }

    private fun setNetwork(on: Boolean) {
        val word = if (on) "enable" else "disable"
        shell("svc wifi $word")
        shell("svc data $word")
    }

    private fun waitUntil(timeoutMs: Long, message: String, condition: () -> Boolean) {
        val start = System.currentTimeMillis()
        while (!condition()) {
            if (System.currentTimeMillis() - start > timeoutMs) throw AssertionError("Timeout: $message")
            Thread.sleep(50)
        }
    }

    private fun track(id: String) = TrackDetailsDto(
        id = JsonPrimitive(id),
        title = "Track $id",
        artists = listOf(ArtistDto(id = JsonPrimitive("1"), name = "Tester")),
        durationMs = 60_000
    )

    private fun addToReserve(vararg tracks: TrackDetailsDto, mislabeledWav: Boolean = false) = runBlocking {
        for (track in tracks) {
            val temp = File.createTempFile("road", if (mislabeledWav) ".wav" else ".mp3", context.cacheDir)
            try {
                if (mislabeledWav) temp.writeBytes(toneWav(seconds = 60)) else writeTestMp3(temp)
                val declared = TrackPreloadManager.StreamQuality("mp3", 192)
                assertTrue(reserve.adopt(track, temp, declared))
                assertEquals(declared, reserve.qualityOf(track.idString))
            } finally {
                temp.delete()
            }
        }
    }

    private fun toneWav(seconds: Int, rate: Int = 8_000): ByteArray {
        val samples = seconds * rate
        val out = ByteArrayOutputStream(44 + samples * 2)
        fun int(v: Int) = repeat(4) { out.write((v shr (8 * it)) and 0xFF) }
        fun short(v: Int) = repeat(2) { out.write((v shr (8 * it)) and 0xFF) }
        out.write("RIFF".toByteArray()); int(36 + samples * 2); out.write("WAVEfmt ".toByteArray())
        int(16); short(1); short(1); int(rate); int(rate * 2); short(2); short(16)
        out.write("data".toByteArray()); int(samples * 2)
        for (i in 0 until samples) short((sin(2 * PI * 220 * i / rate) * 800).toInt() and 0xFFFF)
        return out.toByteArray()
    }

    private fun play(track: TrackDetailsDto, queue: List<TrackDetailsDto>, source: PlaylistSource = PlaylistSource.SEARCH) {
        instrumentation.runOnMainSync { vm.playTrack(track.idString, queue, source) }
    }

    private fun assertPlaysAudibly(trackId: String) {
        waitUntil(15_000, "$trackId is the current track") { vm.currentTrack.value?.idString == trackId }
        waitUntil(15_000, "$trackId is playing") { vm.isPlaying.value && !vm.isBuffering.value }
        val from = vm.progress.value
        waitUntil(8_000, "$trackId moves on: really sounds") { vm.progress.value > from + 300 }
    }

    private fun assertCacheQuality(trackId: String, format: String) {
        lateinit var snapshot: DeliverySnapshot
        var details: String? = null
        instrumentation.runOnMainSync {
            snapshot = vm.deliverySnapshot()
            details = vm.qualityDetails()?.playing
        }
        assertEquals(trackId, vm.currentTrack.value?.idString)
        assertEquals(DeliverySource.CACHE, snapshot.source)
        assertEquals(format, snapshot.format)
        assertEquals("$format · из кэша", vm.streamQuality.value)
        assertEquals(vm.streamQuality.value, details)
    }

    /** Observe the provisional label before Media3 has parsed the deliberately mislabeled file. */
    private fun playUntilProvisionalLabel(track: TrackDetailsDto, queue: List<TrackDetailsDto>) = runBlocking {
        val label = async(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
            vm.streamQuality.first { it == "MP3 · 192 кбит/с · из кэша" && vm.currentTrack.value?.idString == track.idString }
        }
        play(track, queue)
        withTimeout(15_000) { label.await() }
    }

    @Before
    fun setUp() {
        // Generated reserve tracks still enter through the normal account check.
        TestAuthSeed.seedVerifiedPlusAccount(instrumentation.targetContext)
        setNetwork(true)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        scenario.onActivity { vm = ViewModelProvider(it)[MainViewModel::class.java] }
        // The reserve the player itself plays from (the settings page holds the same singleton)
        val controller = MainViewModel::class.java.getDeclaredField("playbackController").run {
            isAccessible = true
            get(vm)!!
        }
        reserve = controller.javaClass.getDeclaredField("reserve").run {
            isAccessible = true
            get(controller) as RoadReserve
        }
        runBlocking { reserve.clear() }
    }

    private var restoreSound: (suspend () -> Unit)? = null

    @After
    fun tearDown() {
        try {
            setNetwork(true)
            if (::vm.isInitialized) instrumentation.runOnMainSync { vm.stopAndClearPlayer() }
            if (::reserve.isInitialized) runBlocking { reserve.clear() }
            restoreSound?.let { restore -> runBlocking { restore() } }
            if (::scenario.isInitialized) scenario.close()
        } finally {
            TestAuthSeed.clearAccounts(instrumentation.targetContext)
        }
    }

    private fun goOffline() {
        setNetwork(false)
        waitUntil(30_000, "the app sees no connection") { vm.linkState.value == LinkState.NONE }
    }

    private fun goOnline() {
        setNetwork(true)
        waitUntil(60_000, "the app sees the connection back") { vm.linkState.value == LinkState.GOOD }
    }

    @Test
    fun noConnectionPlaysTheReserveCopyAndSaysItsQuality() {
        val a = track("road_a")
        addToReserve(a)
        goOffline()

        play(a, listOf(a))

        assertPlaysAudibly(a.idString)
        assertCacheQuality(a.idString, "MP3 · 192 кбит/с")
    }

    @Test
    fun decodedWaveOverridesTheWrongReserveLabel() {
        val wav = track("road_wave")
        addToReserve(wav, mislabeledWav = true)
        goOffline()
        playUntilProvisionalLabel(wav, listOf(wav))
        assertPlaysAudibly(wav.idString)
        // 8,000 samples/s × 16 bits × 1 channel.
        assertCacheQuality(wav.idString, "RAW · 128 кбит/с")
    }

    @Test
    fun switchingWhileTheFormatIsPendingKeepsTheNewTrackAndItsLabels() {
        val wav = track("road_pending")
        val mp3 = track("road_mp3")
        addToReserve(wav, mislabeledWav = true)
        addToReserve(mp3)
        goOffline()
        val queue = listOf(wav, mp3)
        playUntilProvisionalLabel(wav, queue)
        play(mp3, queue)
        assertPlaysAudibly(mp3.idString)
        assertCacheQuality(mp3.idString, "MP3 · 192 кбит/с")
        val position = vm.progress.value
        waitUntil(8_000, "new track continues") { vm.progress.value > position + 1_000 }
        assertCacheQuality(mp3.idString, "MP3 · 192 кбит/с")
    }

    @Test
    fun noConnectionSkipsWhatIsNotOnTheDeviceAndKeepsTheQueue() {
        val missing = track("road_missing")
        val a = track("road_a")
        val b = track("road_b")
        addToReserve(a, b)
        val queue = listOf(missing, a, b)
        goOffline()

        play(missing, queue)

        assertPlaysAudibly(a.idString)
        assertEquals("the queue stays what it was", queue.map { it.idString }, vm.currentPlaylist.value.map { it.idString })
        assertEquals(PlaylistSource.SEARCH, vm.currentSource.value)

        instrumentation.runOnMainSync { vm.playNext() }
        assertPlaysAudibly(b.idString)
    }

    @Test
    fun withTheQueueOutOfReachTheRestOfTheReservePlaysThenTheQueueComesBack() {
        val x = track("road_x")
        val y = track("road_y")
        val saved = track("road_saved")
        addToReserve(saved)
        goOffline()

        play(x, listOf(x, y))

        assertPlaysAudibly(saved.idString)

        goOnline()
        instrumentation.runOnMainSync { vm.playNext() }

        waitUntil(10_000, "the music is back in its queue, after the track it left") { vm.currentTrack.value?.idString == y.idString }
        assertEquals(PlaylistSource.SEARCH, vm.currentSource.value)
        assertEquals(listOf(x, y).map { it.idString }, vm.currentPlaylist.value.map { it.idString })
    }

    @Test
    fun withNothingOnTheDeviceTheMusicWaitsAndComesBackByItself() {
        val z = track("road_z")
        goOffline()

        play(z, listOf(z))
        waitUntil(10_000, "no spinner stuck") { !vm.isBuffering.value }

        // The next track appears on the device; the connection comes back: the music continues unasked
        addToReserve(z)
        setNetwork(true)
        waitUntil(60_000, "the connection is back") { vm.linkState.value == LinkState.GOOD }
        assertPlaysAudibly(z.idString)
    }

    @Test
    fun aDropMidTrackContinuesFromTheCopyAtTheSameSecond() {
        val a = track("road_stream")
        addToReserve(a)
        // A better stream than the copy: the track starts from the network, as with a good link
        val preload = MainViewModel::class.java.getDeclaredField("playbackController").run {
            isAccessible = true
            get(vm)
        }.let { controller ->
            controller.javaClass.getDeclaredField("preloadManager").run {
                isAccessible = true
                get(controller) as TrackPreloadManager
            }
        }
        // This case is about a dropped connection; "Не прерывать музыку" would rightly switch to the copy at the
        // first stall of the live stream already, so it is off here (and back on afterwards)
        val settings = MainViewModel::class.java.getDeclaredField("settingsRepository").run {
            isAccessible = true
            get(vm) as SettingsRepository
        }
        // AUTO intentionally reuses the 192 kb/s copy. EXCELLENT can start a better stream.
        runBlocking {
            val oldQuality = settings.soundQuality.first()
            val oldSmooth = settings.smoothPlayback.first()
            restoreSound = {
                settings.setSoundQuality(oldQuality)
                settings.setSmoothPlayback(oldSmooth)
            }
            settings.setSmoothPlayback(false)
            settings.setSoundQuality(SoundQuality.EXCELLENT)
        }
        waitUntil(10_000, "excellent quality is active") {
            var ready = false
            instrumentation.runOnMainSync { ready = vm.deliverySnapshot().quality == SoundQuality.EXCELLENT }
            ready
        }
        preload.seedForTest(a.idString, STREAM, TrackPreloadManager.StreamQuality("mp3", 320))
        // The earlier cases here cut the connection: the controller still counts the link as uneven and would
        // rightly play the copy. This case starts from a steady link.
        MainViewModel::class.java.getDeclaredField("playbackController").run {
            isAccessible = true
            get(vm)
        }.let { controller ->
            controller.javaClass.getDeclaredField("steadiness").run {
                isAccessible = true
                get(controller)
            }.let { it.javaClass.getMethod("reset").invoke(it) }
        }

        fun source(): DeliverySource {
            var current = DeliverySource.UNKNOWN
            instrumentation.runOnMainSync { current = vm.deliverySnapshot().source }
            return current
        }
        play(a, listOf(a))
        try {
            waitUntil(30_000, "the stream plays") {
                vm.isPlaying.value && !vm.isBuffering.value && source() == DeliverySource.STREAM
            }
        } catch (e: AssertionError) {
            throw AssertionError("${e.message}: quality=${vm.streamQuality.value} playing=${vm.isPlaying.value} buffering=${vm.isBuffering.value} track=${vm.currentTrack.value?.idString}")
        }
        Thread.sleep(3_000)
        val beforeDrop = vm.progress.value

        setNetwork(false)

        waitUntil(90_000, "the copy took over") {
            source() == DeliverySource.CACHE && vm.streamQuality.value?.contains("192") == true
        }
        val resumedAt = vm.progress.value
        assertTrue("goes on from where it was, not from the start: $beforeDrop -> $resumedAt", resumedAt >= beforeDrop)
        assertPlaysAudibly(a.idString)
        assertCacheQuality(a.idString, "MP3 · 192 кбит/с")
    }

    private companion object {
        const val STREAM = "https://nashe1.hostingradio.ru/nashe-128.mp3"
    }
}
