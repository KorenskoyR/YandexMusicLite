package com.korenskoy.yandexmusic.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.ai.AiMarks
import com.korenskoy.yandexmusic.data.cache.PlaybackSnapshot
import com.korenskoy.yandexmusic.data.cache.PlaybackStateStore
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.local.LocalRules
import com.korenskoy.yandexmusic.data.local.LocalSort
import com.korenskoy.yandexmusic.data.local.LocalSource
import com.korenskoy.yandexmusic.data.local.LocalTrack
import com.korenskoy.yandexmusic.data.lyrics.LyricLine
import com.korenskoy.yandexmusic.data.lyrics.Lyrics
import com.korenskoy.yandexmusic.data.lyrics.LyricsAnswer
import com.korenskoy.yandexmusic.data.lyrics.LyricsRules
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.data.player.NextAction
import com.korenskoy.yandexmusic.data.player.OutputWatch
import com.korenskoy.yandexmusic.data.player.PlaybackQueue
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.data.player.RecentlyPlayed
import com.korenskoy.yandexmusic.data.player.SleepTimer
import com.korenskoy.yandexmusic.data.player.VoiceListeningState
import com.korenskoy.yandexmusic.data.player.VoicePhrase
import com.korenskoy.yandexmusic.data.player.WaveQueue
import com.korenskoy.yandexmusic.data.repository.RadioRepository
import com.korenskoy.yandexmusic.data.repository.RadioRules
import com.korenskoy.yandexmusic.data.wave.WaveHistoryStore
import com.korenskoy.yandexmusic.data.wave.WaveTuningStore
import com.korenskoy.yandexmusic.domain.model.RadioCategory
import com.korenskoy.yandexmusic.domain.model.RadioStation
import com.korenskoy.yandexmusic.domain.model.RepeatMode
import com.korenskoy.yandexmusic.domain.model.WaveDiversity
import com.korenskoy.yandexmusic.domain.model.WaveMood
import com.korenskoy.yandexmusic.domain.model.WaveStyle
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import com.korenskoy.yandexmusic.presentation.radio.RadioDial
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.HttpException
import retrofit2.Response
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [30])
class Wave3PlaybackAndVoiceTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun track(id: String, realId: String? = null) = TrackDetailsDto(
        id = JsonPrimitive(id),
        realId = realId,
        title = "Track $id"
    )

    private fun failingApi(httpCode: Int): YandexMusicApi = Proxy.newProxyInstance(
        YandexMusicApi::class.java.classLoader,
        arrayOf(YandexMusicApi::class.java)
    ) { _, method, _ ->
        if (method.name == "toString") return@newProxyInstance "FailingApi($httpCode)"
        throw HttpException(Response.error<Any>(httpCode, """{"error":"$httpCode"}""".toResponseBody()))
    } as YandexMusicApi

    @Test
    fun waveTuningToRotorSeedsAppendsSanitizedPreferredGenresOnlyOnMyWaveDefaultStyle() {
        val defaultSeeds = WaveTuning().toRotorSeeds(
            preferredGenres = setOf("Rock", "genre:indie", "  electronic_1 ", "bad genre!", "INDIE", "a".repeat(60))
        )
        assertEquals(listOf("user:onyourwave", "genre:electronic_1", "genre:indie", "genre:rock"), defaultSeeds)

        val kidsSeeds = WaveTuning(diversity = WaveDiversity.KIDS).toRotorSeeds(preferredGenres = setOf("rock"))
        assertFalse(kidsSeeds.contains("genre:rock"))

        val styledSeeds = WaveTuning(style = WaveStyle.JAZZ).toRotorSeeds(preferredGenres = setOf("rock"))
        assertFalse(styledSeeds.contains("genre:rock"))
        assertTrue(styledSeeds.contains("genre:jazz"))

        val trackWaveSeeds = WaveTuning().toRotorSeeds(baseSeed = "track:123", preferredGenres = setOf("rock"))
        assertEquals(listOf("track:123"), trackWaveSeeds)
    }

    @Test
    fun recentlyPlayedEvictsRealIdWhenEntryDropsOut() {
        val recent = RecentlyPlayed(limit = 2)
        recent.record("1", realId = "canon_1")
        recent.record("2", realId = "canon_2")
        assertTrue("canon_1" in recent)
        assertEquals(1, recent.ageTrack(track("99", realId = "canon_1")))

        recent.record("3", realId = "canon_3")
        assertFalse("canon_1" in recent)
        assertFalse("1" in recent)
        assertNull(recent.ageTrack(track("99", realId = "canon_1")))
        assertTrue("canon_2" in recent)

        recent.restore(listOf("10"))
        assertFalse("canon_2" in recent)
        assertTrue("10" in recent)
    }

    @Test
    fun recentlyPlayedKeepsSharedRealIdUntilAllReferencesEvicted() {
        val recent = RecentlyPlayed(limit = 2)
        recent.record("1", realId = "shared")
        recent.record("2", realId = "shared")
        recent.record("3", realId = "other")
        assertTrue("shared" in recent)
        recent.record("4", realId = "last")
        assertFalse("shared" in recent)
    }

    @Test
    fun waveQueueGatherTracksDeduplicatesByRealIdAndCapturesSessions() = runBlocking {
        val gathered = WaveQueue.gatherTracks(
            lastQueued = null,
            queued = setOf("queued_canon"),
            heardAge = { if (it.realId == "heard_canon") 1 else null }
        ) { _ ->
            WaveQueue.Answer(
                tracks = listOf(
                    track("1", realId = "queued_canon"),
                    track("2", realId = "heard_canon"),
                    track("3", realId = "dup"),
                    track("4", realId = "dup"),
                    track("5", realId = null)
                ),
                batchId = "b1",
                sessionId = "s1"
            )
        }
        assertEquals(listOf("3", "5"), gathered.tracks.map { it.idString })
        assertEquals("s1", gathered.sessions["3"])
        assertEquals("b1", gathered.batches["5"])
    }

    @Test
    fun buildSessionQueueIdsOrdersChronologicallyAndCapsAtTwenty() {
        val history = (1..15).map { "h$it" }
        val current = listOf("h15", "c1", "c2", "c3", "c4", "c5", "c6")
        val queue = WaveQueue.buildSessionQueueIds(history, current, "c6")
        assertEquals(20, queue.size)
        assertEquals("h2", queue.first())
        assertEquals("c6", queue.last())
    }

    @Test
    fun playbackQueueRepeatSemanticsCoverOffAllOneVibeSingleAndManual() {
        val three = listOf("a", "b", "c")
        val single = listOf("only")

        assertEquals(NextAction.Stop, PlaybackQueue.nextActionForRepeat(three, 2, PlaylistSource.LIBRARY, RepeatMode.OFF, isAuto = true) { false })
        assertEquals(NextAction.PlayIndex(0), PlaybackQueue.nextActionForRepeat(three, 2, PlaylistSource.LIBRARY, RepeatMode.OFF, isAuto = false) { false })
        assertEquals(NextAction.PlayIndex(0), PlaybackQueue.nextActionForRepeat(three, 2, PlaylistSource.LIBRARY, RepeatMode.ALL, isAuto = true) { false })
        assertEquals(NextAction.PlayIndex(1), PlaybackQueue.nextActionForRepeat(three, 1, PlaylistSource.LIBRARY, RepeatMode.ONE, isAuto = true) { false })
        assertEquals(NextAction.PlayIndex(2), PlaybackQueue.nextActionForRepeat(three, 1, PlaylistSource.LIBRARY, RepeatMode.ONE, isAuto = false) { false })
        assertEquals(NextAction.FetchMoreWave, PlaybackQueue.nextActionForRepeat(three, 2, PlaylistSource.VIBE, RepeatMode.OFF, isAuto = true) { false })
        assertEquals(NextAction.Stop, PlaybackQueue.nextActionForRepeat(single, 0, PlaylistSource.LIBRARY, RepeatMode.OFF, isAuto = true) { false })
        assertEquals(NextAction.PlayIndex(0), PlaybackQueue.nextActionForRepeat(single, 0, PlaylistSource.LIBRARY, RepeatMode.ALL, isAuto = true) { false })
        assertEquals(NextAction.Stop, PlaybackQueue.nextActionForRepeat(three, 1, PlaylistSource.LIBRARY, RepeatMode.OFF, isAuto = true) { it == "c" })

        assertEquals(listOf("c"), PlaybackQueue.upcoming(three, 1, PlaylistSource.LIBRARY, 5, RepeatMode.OFF) { false })
        assertEquals(listOf("c", "a"), PlaybackQueue.upcoming(three, 1, PlaylistSource.LIBRARY, 5, RepeatMode.ALL) { false })
    }

    @Test
    fun playbackSnapshotRoundTripsAndRemainsBackwardCompatible() = runBlocking {
        val json = Json { ignoreUnknownKeys = true }
        val legacy = json.decodeFromString<PlaybackSnapshot>(
            """{"userFolder":"u1","source":"LIBRARY","queue":[],"currentTrackId":"1","positionMs":500,"shuffled":false}"""
        )
        assertNull(legacy.repeatMode)
        assertNull(legacy.originalOrderIds)

        val store = PlaybackStateStore(context, json)
        val snap = PlaybackSnapshot(
            userFolder = "u1",
            source = "LIBRARY",
            queue = listOf(track("2"), track("1")),
            currentTrackId = "2",
            positionMs = 1234L,
            shuffled = true,
            repeatMode = "ALL",
            originalOrderIds = listOf("1", "2")
        )
        store.save(snap)
        val loaded = store.load()
        assertEquals("ALL", loaded?.repeatMode)
        assertEquals(listOf("1", "2"), loaded?.originalOrderIds)
        store.clear()
    }

    @Test
    fun waveHistoryAndTuningStoresCacheMigrateAndClear() = runBlocking {
        val history = WaveHistoryStore(context)
        history.clear("acc1")
        history.record("acc1", id = "10", realId = "r10", artist = "Artist", atMs = 1_000L)
        val freshHistory = WaveHistoryStore(context)
        freshHistory.preload("acc1", nowMs = 2_000L)
        assertTrue(freshHistory.isIdRecentlyPlayed("acc1", "10", nowMs = 2_000L))
        assertTrue(freshHistory.isRecentlyPlayed("acc1", track("99", realId = "r10"), nowMs = 2_000L))

        val tuningStore = WaveTuningStore(context)
        val tuning = WaveTuning(diversity = WaveDiversity.DISCOVER, mood = WaveMood.ACTIVE)
        tuningStore.save("temp_1", tuning)
        tuningStore.migrateIfNeeded("temp_1", "uid_42")
        assertNull(tuningStore.loadAsync("temp_1"))
        assertEquals(tuning, tuningStore.loadAsync("uid_42"))
        tuningStore.clear("uid_42")
        assertNull(tuningStore.loadAsync("uid_42"))
    }

    @Test
    fun sleepTimerCancelsFadeAndFadesOutAtEndOfTrack() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var now = 1_000L
        val cancelCalls = AtomicInteger(0)
        val fadeArgs = mutableListOf<Long>()
        val finished = CompletableDeferred<Unit>()
        val timer = SleepTimer(
            scope = scope,
            fadeOutAndPause = { fadeArgs += it },
            onFinished = { finished.complete(Unit) },
            onCancelFade = { cancelCalls.incrementAndGet() },
            elapsedMs = { now }
        )
        timer.atEndOfTrack()
        assertTrue(timer.state.value?.atEndOfTrack == true)
        assertTrue(timer.takeEndOfTrack(tailMs = 0L))
        finished.await()
        assertEquals(listOf(0L), fadeArgs)
        assertNull(timer.state.value)

        val beforeCancel = cancelCalls.get()
        timer.cancel()
        assertEquals(beforeCancel + 1, cancelCalls.get())
        scope.cancel()
    }

    @Test
    fun lyricsParseLrcHandlesOffsetSpacesAndLongFractions() {
        val raw = "\uFEFF[offset: +500]\n[00:01.25][00:05.1234]  Hello <00:02>world  \n[00:00.10] Start"
        val parsed = LyricsRules.parseLrc(raw)
        assertEquals(
            listOf(
                LyricLine(600L, "Start"),
                LyricLine(1_750L, "Hello world"),
                LyricLine(5_623L, "Hello world")
            ),
            parsed
        )
        val negative = LyricsRules.parseLrc("[offset:-2000]\n[00:01.00] Clamped")
        assertEquals(listOf(LyricLine(0L, "Clamped")), negative)
    }

    @Test
    fun lyricsSingleFlightOverrideKnownAndCancellationRethrow() = runBlocking {
        val calls = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()
        var hasOverride = false
        val cacheDir = File(context.cacheDir, "lyrics_w3_test_${System.nanoTime()}").apply { mkdirs() }
        try {
            val lyrics = Lyrics(
                fetch = {
                    calls.incrementAndGet()
                    gate.await()
                    LyricsAnswer.Text("Plain")
                },
                cacheDir = cacheDir,
                fetchOverrideLrc = { "[00:01.00] Override" },
                hasOverrideCheck = { hasOverride }
            )
            val a = async { lyrics.of("555") }
            val b = async { lyrics.of("555:12") }
            delay(50L)
            gate.complete(Unit)
            assertEquals(LyricsAnswer.Text("Plain"), a.await())
            assertEquals(LyricsAnswer.Text("Plain"), b.await())
            assertEquals(1, calls.get())
            assertEquals(LyricsAnswer.Text("Plain"), lyrics.known("555"))

            hasOverride = true
            assertNull(lyrics.known("555"))
            val overrideRes = lyrics.of("555")
            assertTrue(overrideRes is LyricsAnswer.Synced)
            assertEquals(overrideRes, lyrics.known("555"))

            val cancelLyrics = Lyrics(fetch = { throw CancellationException("cancelled") }, cacheDir = cacheDir)
            var caughtCancel = false
            try {
                cancelLyrics.of("777")
            } catch (_: CancellationException) {
                caughtCancel = true
            }
            assertTrue(caughtCancel)
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun lyricsAndAiMarksDistinguish429TransientFrom404Permanent() = runBlocking {
        val client = OkHttpClient()
        assertEquals(LyricsAnswer.Failed, Lyrics.ask(failingApi(429), client, "101"))
        assertEquals(LyricsAnswer.None, Lyrics.ask(failingApi(404), client, "101"))
        assertEquals(LyricsAnswer.Failed, Lyrics.ask(failingApi(401), client, "101"))

        assertEquals(AiMarks.Answer.Failed, AiMarks.ask(failingApi(429), "101"))
        assertEquals(AiMarks.Answer.None, AiMarks.ask(failingApi(404), "101"))
        assertEquals(AiMarks.Answer.Failed, AiMarks.ask(failingApi(403), "101"))
    }

    @Test
    fun localRulesHandlesZeroDurationHomeDocumentMixedEncoding21GunsAndThreadSafety() {
        assertTrue(LocalRules.isMusic(0L, "Music/"))
        assertTrue(LocalRules.isMusic(null, "Music/"))
        assertFalse(LocalRules.isMusic(15_000L, "Music/"))
        assertTrue(LocalRules.isMusic(180_000L, "Music/"))

        assertEquals("primary" to "Documents/Music", LocalRules.placeOfDocument("home:Music"))
        assertEquals("primary" to "Documents", LocalRules.placeOfDocument("home:"))
        assertEquals("primary:music/a.mp3", LocalRules.placeKey("external_primary", "/Music/", "a.mp3"))

        assertEquals("Кино (Live 1990)", LocalRules.fixEncoding("Êèíî (Live 1990)"))
        assertEquals("Café de Flore", LocalRules.fixEncoding("Café de Flore"))
        assertEquals("Für Elise", LocalRules.fixEncoding("Für Elise"))
        assertEquals("Ёлка", LocalRules.fixEncoding("¨ëêà"))

        assertEquals("21 Guns" to "Green Day", LocalRules.nameOf("21 Guns", "Green Day", "21 Guns.mp3"))
        assertEquals("Кукушка" to "Кино", LocalRules.nameOf(null, null, "03 - Кино - Кукушка.mp3"))

        val sample = listOf("я", "а", "ё", "б", "м").mapIndexed { i, title ->
            LocalTrack("local_m$i", "content://$i", title, null, null, 180_000L, LocalSource.PHONE, "", i.toLong())
        }
        val pool = Executors.newFixedThreadPool(4)
        val latch = CountDownLatch(4)
        val failure = AtomicReference<Throwable?>(null)
        repeat(4) {
            pool.execute {
                try {
                    repeat(50) {
                        val sorted = LocalRules.sorted(sample, LocalSort.TITLE)
                        assertEquals("а", sorted.first().title)
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    latch.countDown()
                }
            }
        }
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertNull(failure.get())
    }

    @Test
    fun radioDialRangeTieBreakStepAndHttpsMigration() {
        assertEquals(87.5f, RadioDial.parseMhz("87.5 FM")!!, 0.001f)
        assertEquals(87.9f, RadioDial.parseMhz("87.9 FM")!!, 0.001f)
        val a = RadioStation("vesti", "Вести FM", "97.6 FM", "", "", RadioCategory.TALK)
        val b = RadioStation("rossii", "Радио России", "97.6 FM", "", "", RadioCategory.TALK)
        val frac = RadioDial.fraction(97.6f)
        assertEquals("rossii", RadioDial.nearest(listOf(a, b), frac, currentId = "rossii")?.id)
        assertEquals("vesti", RadioDial.nearest(listOf(a, b), frac, currentId = "vesti")?.id)

        assertNull(RadioRules.step(listOf(a), emptySet(), "vesti", +1))
        assertEquals("rossii", RadioRules.step(listOf(a, b), emptySet(), "vesti", +1)?.id)

        val stations = RadioRepository(context).getBuiltinStations()
        val httpOnly = stations.filter { it.streamUrl.startsWith("http://") }.map { it.id }
        assertEquals(listOf("miliceiskaya"), httpOnly)
    }

    @Test
    fun voicePhraseHandlesWaveLikedExplicitMediaAliasesAndExactMatch() {
        assertTrue(VoicePhrase.wave("включи мою волну"))
        assertTrue(VoicePhrase.wave("моя волна"))
        assertFalse(VoicePhrase.wave("включи песню волна"))

        assertTrue(VoicePhrase.liked("включи любимое"))
        assertTrue(VoicePhrase.liked("поставь мне нравится"))
        assertFalse(VoicePhrase.liked("включи трек любимое"))

        val songRadio = VoicePhrase.of("включи песню радио")
        assertFalse(songRadio.wantsRadio)
        assertEquals("радио", songRadio.query)

        val stations = RadioRepository(context).getBuiltinStations()
        assertEquals("record_rock", VoicePhrase.station("рок", wantsRadio = true, stations)?.id)
        assertNull(VoicePhrase.station("рок", wantsRadio = false, stations))

        val aliasChecks = mapOf(
            "рекорд" to "record",
            "максимум" to "maximum",
            "радио джаз" to "radio_jazz",
            "релакс фм" to "relax_fm",
            "дфм" to "dfm",
            "лайк фм" to "like_fm",
            "рок фм" to "rock_fm",
            "энерджи" to "energy",
            "монте карло" to "monte_carlo",
            "камеди радио" to "comedy_radio",
            "бизнес фм" to "business_fm",
            "радио ультра" to "radio_ultra",
            "студио 21" to "studio_21"
        )
        aliasChecks.forEach { (phrase, expectedId) ->
            assertEquals("alias '$phrase'", expectedId, VoicePhrase.station(phrase, wantsRadio = false, stations)?.id)
        }
        assertEquals("relax_fm", VoicePhrase.station("релакс", wantsRadio = true, stations)?.id)
        assertEquals("radio_jazz", VoicePhrase.station("джаз", wantsRadio = true, stations)?.id)
    }

    @Test
    fun voiceListeningStateIsRefCountedAndNeverUnderflows() {
        while (VoiceListeningState.active) VoiceListeningState.end()
        VoiceListeningState.end()
        assertFalse(VoiceListeningState.active)

        VoiceListeningState.begin()
        VoiceListeningState.begin()
        assertTrue(VoiceListeningState.active)
        VoiceListeningState.end()
        assertTrue(VoiceListeningState.active)
        VoiceListeningState.end()
        assertFalse(VoiceListeningState.active)
    }

    @Test
    fun outputWatchFlushReportsInProgressStallAndResets() {
        val watch = OutputWatch()
        assertNull(watch.tick(nowMs = 1_000L, playing = true, lastFedAtMs = 1_000L, positionMs = 0L))
        assertNull(watch.tick(nowMs = 2_500L, playing = true, lastFedAtMs = 1_000L, positionMs = 1_500L))
        val flushed = watch.flush(nowMs = 3_000L)
        assertNotNull(flushed)
        assertEquals(2_000L, flushed?.durationMs)
        assertNull(watch.flush(nowMs = 4_000L))
    }
}
