package com.korenskoy.yandexmusic.data.player

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the music went through in the last hour: stops and their causes, errors, switches to a copy, light streams,
 * crossfades. Kept on the device, so it outlives the app being closed by Android (and tells that it was); shown in
 * "О приложении → Журнал воспроизведения" and shared as text with a report, so a "it stops" can be told apart: the
 * link, another app, the headphones, the device or the app.
 */
@Singleton
class PlaybackJournal private constructor(
    private val now: () -> Long,
    private val store: JournalStore?,
    /** How the app's previous run ended, if it ended after the given time; null when Android does not say. */
    private val exitSince: (Long) -> ProcessExit?,
    loadAsync: Boolean,
    private val elapsed: () -> Long,
    private val streamVolumeProvider: () -> Pair<Int, Int>? = { null }
) {
    constructor(
        now: () -> Long = System::currentTimeMillis,
        store: JournalStore? = null,
        exitSince: (Long) -> ProcessExit? = { null }
    ) : this(now, store, exitSince, loadAsync = false, elapsed = now, streamVolumeProvider = { null })

    @Inject
    constructor(@ApplicationContext context: Context) : this(
        System::currentTimeMillis,
        FileJournalStore(File(context.filesDir, FILE_NAME)),
        ProcessExits(context)::lastSince,
        loadAsync = true,
        elapsed = android.os.SystemClock::elapsedRealtime,
        streamVolumeProvider = {
            runCatching {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                if (am != null) {
                    am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) to
                        am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
                } else {
                    null
                }
            }.getOrNull()
        }
    ) {
        // A crash report tells what the player did just before
        com.korenskoy.yandexmusic.data.crash.CrashLog.recentPlayback = ::recentForCrash
        com.korenskoy.yandexmusic.data.crash.CrashLog.nonFatalSink = { tag, summary ->
            record(Kind.NON_FATAL, detail = "$tag: $summary")
        }
        com.korenskoy.yandexmusic.data.crash.CrashLog.lastStopSummary = { lastPause()?.cause?.name }
    }

    enum class Kind {
        /** The music ran dry mid-track; [Event.valueMs] is how long. */
        STALL,
        /** The link became uneven. */
        UNEVEN,
        /** The playing track went on from its copy in the cache, at [Event.valueMs]. */
        COPY,
        /** The track plays from a light stream. */
        LIGHT,
        /** The link has been steady long enough: the chosen quality again. */
        STEADY,
        /** A crossfade with the next track ready in time. */
        CROSSFADE,
        /** A crossfade where the next track came late and faded in after the previous one. */
        CROSSFADE_LATE,
        /** "Слабая связь" lit up; [Event.valueMs] is the [LinkReason]'s ordinal. */
        LINK_WEAK,
        /** "Нет связи"; [Event.valueMs] is the [LinkReason]'s ordinal. */
        LINK_NONE,
        /** The link is good again; [Event.valueMs] is the [LinkReason]'s ordinal. */
        LINK_BACK,
        /** The wave fetched more: [Event.valueMs] tracks offered, [Event.count] of them heard lately. */
        WAVE_BATCH,
        /** The wave played a track heard lately. */
        WAVE_REPEAT,
        /** The music paused; [Event.count] is the [StopCause]'s ordinal, [Event.detail] who or what. */
        PAUSED,
        /** The music plays again after a pause the listener did not ask for: [Event.valueMs] of silence, [Event.count] its [StopCause]. */
        RESUMED,
        /** The track failed: [Event.detail] the error, [Event.count] the [Recovery]'s ordinal (-1: a file of the device), [Event.valueMs] where. */
        ERROR,
        /** The stream's link ran out mid-track and a fresh one went on from the same byte, unheard. */
        LINK_RENEWED,
        /** The device did not keep up with the sound: [Event.count] gaps. Not the link. */
        UNDERRUN,
        /** Android closed the app while the music played: [Event.detail] its [ProcessExit.reason], [Event.valueMs] when. */
        KILLED,
        /** A track took [Event.valueMs] to start sounding. */
        SLOW_START,
        /** The wave got nothing new to play and did not start over: [Event.detail] why. */
        WAVE_STUCK,
        /** The output took no sound for [Event.valueMs] while the track played: [Event.detail] where the sound went. */
        OUTPUT_STALL,
        /** The position went back by [Event.valueMs] without a seek: [Event.detail] where the sound went. */
        POSITION_BACK,
        /** An output came or went while the music played (headphones, a speaker, a car): [Event.detail] which. */
        OUTPUT_CHANGED,
        /** Play after the device slept or a long pause: the track opened afresh; [Event.valueMs] the pause. */
        REOPENED_AFTER_REST,
        /** A media button or another app's command reached the player: [Event.detail] which and from where. */
        MEDIA_KEY,
        /** The music goes back from the device to the streams, on trial. */
        RETURN_TRY,
        /** The trial stayed silent: back to the device; [Event.valueMs] until the next try. */
        RETURN_FAILED,
        /** «Запуск с устройством»: [Event.detail] the signal and what came of it. */
        AUTOSTART,
        /** AudioFocus transition or call/assistant snapshot: [Event.detail]. */
        FOCUS,
        /** MusicService foreground promise / lifecycle event: [Event.detail]. */
        SERVICE,
        /** ExoPlayer playback suppression reason: [Event.detail]. */
        SUPPRESSED,
        /** Caught critical non-fatal error: [Event.detail]. */
        NON_FATAL,
        DELIVERY
    }

    data class Event(
        val atMs: Long,
        val kind: Kind,
        val title: String? = null,
        val valueMs: Long = 0L,
        val count: Int = 0,
        val detail: String? = null
    ) {
        /** Worth a line in the list; ordinary crossfades are only counted. */
        val notable: Boolean get() = kind != Kind.CROSSFADE

        val cause: StopCause? get() = if (kind == Kind.PAUSED || kind == Kind.RESUMED) StopCause.entries.getOrNull(count) else null
    }

    data class Summary(
        val playedMs: Long = 0L,
        val stalls: Int = 0,
        val stalledMs: Long = 0L,
        val copySwitches: Int = 0,
        val lightTracks: Int = 0,
        val crossfades: Int = 0,
        val crossfadesLate: Int = 0,
        /** Tracks the wave's station offered, and how many of them were heard lately. */
        val waveOffered: Int = 0,
        val waveOfferedHeard: Int = 0,
        val waveRepeats: Int = 0,
        /** Pauses the listener did not ask for: another app, the headphones, no connection, unknown. */
        val pausesNotAsked: Int = 0,
        val errors: Int = 0,
        val kills: Int = 0,
        val underruns: Int = 0,
        val renewedLinks: Int = 0,
        val slowStarts: Int = 0,
        /** The output stopped taking sound while the track played, and how long in all. */
        val outputStalls: Int = 0,
        val outputStalledMs: Long = 0L,
        /** The track's time went back without a seek. */
        val positionJumps: Int = 0,
        /** Number of ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION broadcasts sent in this window (#59). */
        val eqAnnounces: Int = 0
    ) {
        /** The wave played in this hour: its lines are shown. */
        val waveUsed: Boolean get() = waveOffered > 0 || waveRepeats > 0

        /** Every time the music stopped without being asked to: the row of the settings counts these. */
        val stops: Int get() = stalls + pausesNotAsked + errors + kills
    }

    data class Snapshot(val summary: Summary = Summary(), val events: List<Event> = emptyList())

    /** The last pause of the music, while it lasts. */
    data class Pause(val cause: StopCause, val atMs: Long) {
        /** The headphones or the Bluetooth went away a moment ago and paused it: their coming back brings the music back. */
        fun isOutputBlip(nowMs: Long): Boolean = cause == StopCause.OUTPUT_GONE && nowMs - atMs in 0..OUTPUT_BLIP_MS
    }

    internal val focusTrace = FocusTrace(now, elapsed) { store?.requestSave(urgent = false, ::encode) }

    internal fun focusReport(): String = focusTrace.report()

    private val events = ArrayDeque<Event>()
    private val played = ArrayDeque<Pair<Long, Long>>()
    private val _state = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = _state.asStateFlow()

    /** One request, one player callback. The ticket is never persisted or matched by timestamp. */
    class PauseTicket internal constructor(
        internal val cause: StopCause,
        internal val detail: String?,
        internal val issued: Long
    ) {
        internal var event: Event? = null
    }

    private var cleared = false
    private var expected: PauseTicket? = null
    private var lastPause: Pause? = null
    private var playing = false
    private var playingSince = 0L
    private var killNotice: Event? = null
    private var lastPlayedPublishAt = 0L
    private var eqAnnounces = 0

    init {
        val backingStore = store
        if (loadAsync && backingStore != null) {
            Thread({
                val text = runCatching { backingStore.load() }.getOrNull()
                if (text != null) mergeRestored(text)
            }, "playback-journal-init").apply { isDaemon = true }.start()
        } else {
            val needsSave = synchronized(this) {
                val dirty = backingStore?.load()?.let(::restore) == true
                publish(save = false)
                dirty
            }
            if (needsSave) backingStore?.requestSave(urgent = true, ::encode)
        }
    }

    private fun mergeRestored(text: String) {
        val needsSave = synchronized(this) {
            if (cleared) return
            val liveEvents = events.toList()
            val livePlayed = played.toList()
            events.clear()
            played.clear()
            val dirty = restore(text)
            events.addAll(liveEvents)
            played.addAll(livePlayed)
            publish(save = false)
            dirty
        }
        if (needsSave) store?.requestSave(urgent = true, ::encode)
    }

    @Synchronized
    fun record(kind: Kind, title: String? = null, valueMs: Long = 0L, count: Int = 0, detail: String? = null) {
        events.addLast(Event(now(), kind, title, valueMs, count, detail))
        publish()
    }

    /** [ms] more of music heard. Throttles Snapshot rebuilds so 100ms progress ticks don't spam GC on Main thread. */
    @Synchronized
    fun addPlayed(ms: Long) {
        if (ms <= 0L) return
        val at = now()
        val last = played.lastOrNull()
        // A few seconds together: an hour is a few hundred entries, not tens of thousands
        if (last != null && at - last.first < PLAYED_STEP_MS) {
            played.removeLast()
            played.addLast(last.first to last.second + ms)
        } else {
            played.addLast(at to ms)
        }
        if (lastPlayedPublishAt == 0L || at - lastPlayedPublishAt >= 5_000L) {
            lastPlayedPublishAt = at
            publish(save = false)
        }
    }

    /** The next pause is for [cause]: said just before the player is paused. */
    @Synchronized
    fun expectPause(cause: StopCause, detail: String? = null): PauseTicket {
        val at = now()
        // When A2DP disappeared first, a second pause will not generate another player callback.
        // Keep the original event, but revoke its short-lived permission to restart.
        if (lastPause?.cause == StopCause.OUTPUT_GONE && (cause.byListener || cause == StopCause.FOCUS_LOST)) {
            lastPause = Pause(cause, at)
        }
        focusTrace.note(FocusEvent.PAUSE, cause = cause)
        return PauseTicket(cause, detail, elapsed()).also { expected = it }
    }

    /**
     * The playing track has just paused. [outputGone]: the player itself paused because the headphones or the
     * Bluetooth went away. Otherwise the cause is the one said just before, or nobody's: [StopCause.UNKNOWN].
     */
    @Synchronized
    fun onPaused(title: String?, outputGone: Boolean = false) {
        val said = expected?.takeIf { !outputGone && elapsed() - it.issued in 0..EXPECT_MS }
        expected = null
        val cause = if (outputGone) StopCause.OUTPUT_GONE else said?.cause ?: StopCause.UNKNOWN
        lastPause = Pause(cause, now())
        focusTrace.note(FocusEvent.PAUSED, cause = cause)
        val event = Event(now(), Kind.PAUSED, title, count = cause.ordinal, detail = said?.detail)
        said?.event = event
        events.addLast(event)
        publish()
    }

    /** Records an explicit stop() / stopAndClear() while playing so stops by NO_PLUS or car transport are visible. */
    @Synchronized
    fun recordExplicitStop(cause: StopCause, title: String?, detail: String? = null) {
        expected = null
        lastPause = Pause(cause, now())
        focusTrace.note(FocusEvent.STOP, cause = cause)
        record(Kind.PAUSED, title, count = cause.ordinal, detail = detail)
    }

    /** The playing track sounds (again): a pause the listener did not ask for is over, and how long it was is told. */
    @Synchronized
    fun onPlaying(title: String?, volumeDetail: String? = null, volumeDetailProvider: (() -> String?)? = null) {
        val pause = lastPause ?: return
        lastPause = null
        val pausedMs = (now() - pause.atMs).coerceAtLeast(0L)
        if (!pause.cause.byListener) record(Kind.RESUMED, title, valueMs = pausedMs, count = pause.cause.ordinal)
        if (pausedMs > VOLUME_SNAPSHOT_PAUSE_MS) {
            val detail = volumeDetail ?: volumeDetailProvider?.invoke() ?: streamVolumeProvider()?.let { (cur, max) -> "vol=?/?/$cur/$max" }
            if (detail != null) record(Kind.SERVICE, title = title, detail = detail)
        }
    }

    /** Formats vol=<logical>/<duck>/<streamCur>/<streamMax> using the current STREAM_MUSIC snapshot when available. */
    fun formatVolumeSnapshot(logical: Float, duck: Float): String {
        val stream = streamVolumeProvider()
        val cur = stream?.first ?: -1
        val max = stream?.second ?: -1
        return String.format(java.util.Locale.US, "vol=%.2f/%.2f/%d/%d", logical, duck, cur, max)
    }

    /** What the last pause was, while the music has not played since. */
    @Synchronized
    fun lastPause(): Pause? = lastPause

    /** Ignore cancelled, expired, evicted or cleared pauses, including identical events in the same millisecond. */
    @Synchronized
    fun amendPause(ticket: PauseTicket, detail: String) {
        val event = ticket.event ?: return
        if (event.detail != null || elapsed() - ticket.issued !in 0..ATTRIBUTION_MS) return
        val index = events.indexOfFirst { it === event }
        if (index < 0) return
        ticket.event = null
        events[index] = event.copy(detail = detail)
        publish()
    }

    /** One more gap of the device's sound; gaps of one track close together make one line. */
    @Synchronized
    fun recordUnderrun(title: String?, bufferSizeMs: Long = 0L, elapsedSinceLastFeedMs: Long = 0L) {
        val detail = listOfNotNull(
            bufferSizeMs.takeIf { it > 0L }?.let { "буфер $it мс" },
            elapsedSinceLastFeedMs.takeIf { it > 0L }?.let { "задержка $it мс" }
        ).takeIf { it.isNotEmpty() }?.joinToString(" · ")
        val index = events.indexOfLast { it.kind == Kind.UNDERRUN }
        val last = events.getOrNull(index)
        if (last != null && last.title == title && now() - last.atMs < UNDERRUN_MERGE_MS) {
            events[index] = last.copy(count = last.count + 1, detail = detail ?: last.detail)
            publish()
        } else {
            record(Kind.UNDERRUN, title, count = 1, detail = detail)
        }
    }

    /** The music wants to play (or no longer does): kept on the device at once, so a closed app is noticed. */
    @Synchronized
    fun setPlaying(on: Boolean) {
        if (on == playing) return
        playing = on
        if (on) playingSince = now()
        store?.requestSave(urgent = true, ::encode)
    }

    /** The app was closed by Android while the music played, found at this start: told once. */
    @Synchronized
    fun takeKillNotice(): Event? = killNotice.also { killNotice = null }

    /** Counts an emitted ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION broadcast for #59 diagnostics. */
    @Synchronized
    fun recordEqAnnounce() {
        eqAnnounces++
        publish(save = false)
    }

    /** Compact diagnostic header line included at the top of encoded journal output and crash reports. */
    @Synchronized
    fun diagnosticHeader(): String = "eqAnnounces=$eqAnnounces"

    @Synchronized
    fun clear() {
        events.clear()
        played.clear()
        lastPause = null
        expected = null
        killNotice = null
        cleared = true
        focusTrace.clear()
        eqAnnounces = 0
        publish(save = false)
        store?.requestSave(urgent = true, ::encode)
    }

    private fun publish(save: Boolean = true) {
        val since = now() - WINDOW_MS
        while (events.isNotEmpty() && events.first().atMs < since) events.removeFirst()
        while (played.isNotEmpty() && played.first().first < since) played.removeFirst()
        while (events.size > MAX_KEPT) events.removeFirst()
        fun count(kind: Kind) = events.count { it.kind == kind }
        val stalls = events.filter { it.kind == Kind.STALL }
        val batches = events.filter { it.kind == Kind.WAVE_BATCH }
        _state.value = Snapshot(
            Summary(
                playedMs = played.sumOf { it.second },
                stalls = stalls.size,
                stalledMs = stalls.sumOf { it.valueMs },
                copySwitches = count(Kind.COPY),
                lightTracks = count(Kind.LIGHT),
                crossfades = count(Kind.CROSSFADE) + count(Kind.CROSSFADE_LATE),
                crossfadesLate = count(Kind.CROSSFADE_LATE),
                waveOffered = batches.sumOf { it.valueMs.toInt() },
                waveOfferedHeard = batches.sumOf { it.count },
                waveRepeats = count(Kind.WAVE_REPEAT),
                pausesNotAsked = events.count { it.kind == Kind.PAUSED && it.cause?.byListener == false },
                errors = count(Kind.ERROR),
                kills = count(Kind.KILLED),
                underruns = events.filter { it.kind == Kind.UNDERRUN }.sumOf { it.count },
                renewedLinks = count(Kind.LINK_RENEWED),
                slowStarts = count(Kind.SLOW_START),
                outputStalls = count(Kind.OUTPUT_STALL),
                outputStalledMs = events.filter { it.kind == Kind.OUTPUT_STALL }.sumOf { it.valueMs },
                positionJumps = count(Kind.POSITION_BACK),
                eqAnnounces = eqAnnounces
            ),
            events.filter { it.notable }.takeLast(MAX_SHOWN)
        )
        if (save) store?.requestSave(urgent = false, ::encode)
    }

    /** The last events, plainly, for a crash report: what the player did just before. */
    @Synchronized
    internal fun recentForCrash(): String {
        val format = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
        return events.takeLast(CRASH_EVENTS).joinToString("\n") { e ->
            listOfNotNull(
                format.format(java.util.Date(e.atMs)),
                e.kind.name,
                e.cause?.name,
                e.title?.let { "«$it»" },
                e.detail,
                when (e.kind) {
                    Kind.WAVE_BATCH -> "offered=${e.valueMs} heard=${e.count}"
                    Kind.LINK_WEAK, Kind.LINK_NONE, Kind.LINK_BACK ->
                        LinkReason.entries.getOrNull(e.valueMs.toInt())?.name ?: "reason=${e.valueMs}"
                    Kind.KILLED -> "at=${format.format(java.util.Date(e.valueMs))}"
                    else -> e.valueMs.takeIf { it != 0L }?.let { "$it мс" }
                }
            ).joinToString(" ")
        }
    }

    /** The journal as lines of text, for the device. Snapshots under lock, formats off-lock to avoid blocking addPlayed(). */
    internal fun encode(): String {
        val snap = synchronized(this) {
            Quad(playing, playingSince, played.toList(), events.toList())
        }
        val header = diagnosticHeader()
        return buildString {
            appendLine(VERSION)
            appendLine(listOf("S", if (snap.playing) 1 else 0, snap.since, now(), header).joinToString(SEP))
            snap.played.forEach { (at, ms) -> appendLine(listOf("P", at, ms).joinToString(SEP)) }
            snap.events.forEach { e ->
                appendLine(listOf("E", e.atMs, e.kind.name, e.valueMs, e.count, clean(e.title), clean(e.detail)).joinToString(SEP))
            }
            append(focusTrace.encode())
        }
    }

    private data class Quad(
        val playing: Boolean,
        val since: Long,
        val played: List<Pair<Long, Long>>,
        val events: List<Event>
    )

    private fun restore(text: String): Boolean {
        val lines = text.lines()
        if (lines.firstOrNull() != VERSION) return false
        focusTrace.restore(lines)
        var wasPlaying = false
        var since = 0L
        var savedAt = 0L
        for (line in lines.drop(1)) {
            val f = line.split(SEP)
            when (f.firstOrNull()) {
                "S" -> if (f.size >= 4) {
                    wasPlaying = f[1] == "1"
                    since = f[2].toLongOrNull() ?: 0L
                    savedAt = f[3].toLongOrNull() ?: 0L
                }
                "P" -> if (f.size >= 3) {
                    val at = f[1].toLongOrNull() ?: continue
                    played.addLast(at to (f[2].toLongOrNull() ?: continue))
                }
                "E" -> if (f.size >= 7) {
                    val kind = Kind.entries.firstOrNull { it.name == f[2] } ?: continue
                    events.addLast(
                        Event(
                            f[1].toLongOrNull() ?: continue, kind, f[5].ifEmpty { null },
                            f[3].toLongOrNull() ?: 0L, f[4].toIntOrNull() ?: 0, f[6].ifEmpty { null }
                        )
                    )
                }
            }
        }
        if (wasPlaying) {
            // The music was playing when the app went: nobody paused it, the app was closed
            val exit = runCatching { exitSince(since) }.getOrNull()
            val killed = Event(now(), Kind.KILLED, valueMs = exit?.atMs ?: savedAt, detail = exit?.reason)
            events.addLast(killed)
            killNotice = killed
            return true
        }
        return false
    }

    companion object {
        const val WINDOW_MS = 60 * 60_000L
        private const val MAX_SHOWN = 100
        /** Events a crash report carries. */
        private const val CRASH_EVENTS = 30
        private const val MAX_KEPT = 1_000
        private const val PLAYED_STEP_MS = 10_000L
        /** A pause said this long before the player paused is still the one meant. */
        const val EXPECT_MS = 2_000L
        private const val ATTRIBUTION_MS = 8_000L
        const val UNDERRUN_MERGE_MS = 60_000L
        const val VOLUME_SNAPSHOT_PAUSE_MS = 60_000L

        /** The headphones or the Bluetooth back within this: the music plays on by itself. */
        const val OUTPUT_BLIP_MS = 15_000L
        private const val VERSION = "journal 1"
        private const val SEP = "\t"
        const val FILE_NAME = "playback_journal.txt"

        private fun clean(text: String?): String = text?.replace('\t', ' ')?.replace('\n', ' ')?.replace('\r', ' ').orEmpty()
    }
}
