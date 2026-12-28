package com.korenskoy.yandexmusic.data.player

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** No free text, identifiers, media metadata, AudioDeviceInfo or caller data enter the trace. */
internal enum class FocusEvent(val label: String) {
    LOSS("Media3 · постоянная потеря"),
    TRANSIENT("Media3 · временная потеря"),
    DUCK("Media3 · приглушение"),
    GAIN("Media3 · возврат"),
    REQUEST("Media3 · результат запроса"),
    RELEASE("Lite · освобождение фокуса"),
    CALL_OBSERVED("Android · занят голосовой маршрут"),
    CALL_END("Android · голосовой маршрут свободен"),
    CALL_BLOCKED("Lite · запуск заблокирован звонком"),
    NAV_AUDIO("Android · активен поток навигации"),
    NAV_END("Android · поток навигации завершён"),
    ASSISTANT_AUDIO("Android · активен поток ассистента"),
    AUDIO_END("Android · поток ассистента завершён"),
    ASSISTANT_OBSERVED("Android · признаки ассистента"),
    ASSISTANT_END("Android · признаки ассистента исчезли"),
    OUTPUT_GONE("Android · выход отключён"),
    OUTPUT_ADDED("Android · выход подключён"),
    SLEEP("Lite · сон головного устройства"),
    MUTE("Android · Mute"),
    UNMUTE("Android · звук включён"),
    LEVEL("Lite · громкость"),
    BLOCK_SLEEP("Lite · головное устройство спит"),
    BLOCK_MUTE("Lite · включён Mute"),
    BLOCK_REPLACED("Lite · команда сменилась"),
    DECISION("Lite"),
    PAUSE("Lite · команда паузы"),
    PAUSED("Плеер · пауза"),
    PLAY("Lite · запуск разрешён"),
    OBSERVE("Плеер · проверка активного слота"),
    STOP("Плеер · остановка"),
    PLAYING("Плеер · запущен"),
    PREPARE("Плеер · подготовка следующего"),
    NEXT("Lite · запрос следующего"),
    PREVIOUS("Lite · запрос предыдущего"),
    TRACK("Плеер · смена трека"),
    SWITCH("Плеер · смена активного слота"),
    DISCONTINUITY("Плеер · разрыв позиции"),
    IDLE("Плеер · простаивает"),
    ENDED("Плеер · конец трека"),
    BUFFER("Плеер · буферизация"),
    READY("Плеер · готов"),
    ERROR("Плеер · код ошибки"),
    CHECK("Плеер · контроль после запуска"),
    STILL("За последние 750 мс рост позиции не подтверждён"),
    MOVING("Позиция растёт при воспроизведении"),
    SERVICE_END("Lite · служба остановлена")
}

internal data class FocusFrame(
    val want: Boolean,
    val running: Boolean,
    val ready: Boolean,
    val state: Int,
    val position: Long,
    val suppression: Int,
    val volume: Int,
    val duck: Int,
    val stream: Int,
    val maxStream: Int,
    val mode: Int,
    val sco: Boolean,
    val waitingNetwork: Boolean,
    val outputs: Int,
    val slot: Int,
    val moved: Boolean,
    val feedAgeMs: Long = -1
) {
    fun encode() = listOf(
        want.bit, running.bit, ready.bit, state, position, suppression, volume, duck, stream,
        maxStream, mode, sco.bit, waitingNetwork.bit, outputs, slot, moved.bit, feedAgeMs
    ).joinToString(",")

    fun describe(): String {
        val status = when (state) {
            1 -> "IDLE"
            2 -> "BUFFERING"
            3 -> "READY"
            4 -> "ENDED"
            else -> "?"
        }
        return "intent=${want.bit} playWhenReady=${ready.bit} playing=${running.bit} $status " +
            "pos=$position мс moved=${moved.bit} slot=$slot suppression=$suppression " +
            "vol=$volume% duck=$duck% music=$stream/$maxStream mode=$mode SCO=${sco.bit} " +
            "waitNet=${waitingNetwork.bit} outputs=$outputs feedAgeMs=$feedAgeMs"
    }

    private val Boolean.bit: Int get() = if (this) 1 else 0

    companion object {
        fun decode(text: String): FocusFrame {
            val a = text.split(',')
            require(a.size in 16..17)
            fun int(i: Int) = a[i].toInt()
            fun bit(i: Int) = when (int(i)) {
                0 -> false
                1 -> true
                else -> error("flag")
            }
            return FocusFrame(
                bit(0), bit(1), bit(2), int(3), a[4].toLong(), int(5), int(6), int(7),
                int(8), int(9), int(10), bit(11), bit(12), int(13), int(14), bit(15), a.getOrNull(16)?.toLong() ?: -1
            )
        }
    }
}

private data class FocusRow(
    val elapsed: Long,
    val operation: Int,
    val event: FocusEvent,
    val value: Int?,
    val decision: FocusDecision?,
    val cause: StopCause?,
    val frame: FocusFrame?
) {
    fun encode() = listOf(
        elapsed, operation, event.name, value ?: "", decision?.name.orEmpty(), cause?.name.orEmpty(), frame?.encode().orEmpty()
    ).joinToString("/")

    fun description(): String = buildString {
        append(decision?.label ?: event.label)
        cause?.let { append(" · ").append(it.name) }
        value?.let {
            append(" · ")
            if (event != FocusEvent.REQUEST) append(it) else append(
                when (it) {
                    1 -> "GRANTED"
                    2 -> "DELAYED"
                    0 -> "FAILED"
                    else -> "UNAVAILABLE"
                }
            )
        }
    }

    companion object {
        fun decode(text: String): FocusRow {
            val f = text.split('/')
            require(f.size == 7)
            return FocusRow(
                f[0].toLong(), f[1].toInt(), FocusEvent.valueOf(f[2]),
                f[3].takeIf(String::isNotEmpty)?.toInt(),
                f[4].takeIf(String::isNotEmpty)?.let(FocusDecision::valueOf),
                f[5].takeIf(String::isNotEmpty)?.let(StopCause::valueOf),
                f[6].takeIf(String::isNotEmpty)?.let(FocusFrame::decode)
            )
        }
    }
}

private data class FocusEpisode(
    val wall: Long,
    val started: Long,
    val rows: MutableList<FocusRow> = mutableListOf(),
    var dropped: Int = 0
) {
    fun encode() = "F1\t$wall\t$dropped\t" + rows.joinToString("|") { it.encode() } + "|."

    fun summary(): String {
        // A successful Next must not be reported as a successful automatic return.
        val interruption = rows.takeWhile { it.event !in transitions }
        val policy = interruption.lastOrNull { it.decision != null }
        val result = interruption.lastOrNull { it.event in outcomes }
        return buildString {
            append(rows.first().event.name)
            if (dropped > 0) append(" · неполная запись")
            if (rows.first().event in promptAudio && interruption.none { it.event in commands }) {
                append(" · команда фокуса не зафиксирована")
            }
            policy?.let { append(" · ").append(it.description()) }
            if (result?.event == FocusEvent.STILL && interruption.any {
                    it.operation == result.operation && it.event == FocusEvent.MOVING
                }
            ) append(" · сначала позиция росла")
            if (result != null) {
                if (policy?.decision in setOf(FocusDecision.PERMANENT_LOSS, FocusDecision.LISTENER_CANCELLED) &&
                    interruption.any { it.event == FocusEvent.PLAY }
                ) append(" · после новой команды")
                append(" · +").append(result.elapsed).append(" мс · ").append(result.description())
            }
            if (interruption.size != rows.size) append(" · далее переход")
        }
    }

    fun format(number: Int, clock: SimpleDateFormat): String {
        var text = render(number, clock)
        while (text.toByteArray().size > MAX_REPORT_BYTES && rows.size > 2) {
            discard()
            text = render(number, clock)
        }
        return text
    }

    /** Preserve the trigger and the most useful decisions on noisy devices. */
    fun discard() {
        val expendable = (1 until rows.lastIndex).firstOrNull { rows[it].event in details }
        rows.removeAt(expendable ?: 1)
        dropped++
    }

    private fun render(number: Int, clock: SimpleDateFormat) = buildString {
        appendLine("Эпизод №$number · ${clock.format(Date(wall))} · ${summary()}")
        rows.forEachIndexed { index, row ->
            if (index == 1 && dropped > 0) appendLine("Пропущено событий: $dropped")
            append("+${row.elapsed} мс #${row.operation} ${row.decision?.name ?: row.event.name} · ${row.description()}")
            row.frame?.let { append(" · ").append(it.describe()) }
            appendLine()
        }
    }

    companion object {
        private val promptAudio = setOf(FocusEvent.NAV_AUDIO, FocusEvent.ASSISTANT_AUDIO)
        private val commands = setOf(FocusEvent.TRANSIENT, FocusEvent.DUCK, FocusEvent.GAIN, FocusEvent.LOSS)
        private val details = setOf(
            FocusEvent.READY, FocusEvent.BUFFER, FocusEvent.LEVEL, FocusEvent.CHECK,
            FocusEvent.OBSERVE, FocusEvent.PREPARE, FocusEvent.DISCONTINUITY
        )
        private val transitions = setOf(FocusEvent.SWITCH, FocusEvent.NEXT, FocusEvent.PREVIOUS, FocusEvent.TRACK)
        private val outcomes = setOf(
            FocusEvent.PLAY, FocusEvent.MOVING, FocusEvent.STILL, FocusEvent.ERROR,
            FocusEvent.BLOCK_SLEEP, FocusEvent.BLOCK_MUTE, FocusEvent.BLOCK_REPLACED, FocusEvent.SLEEP,
            FocusEvent.CALL_BLOCKED, FocusEvent.OUTPUT_GONE, FocusEvent.MUTE, FocusEvent.STOP
        )

        fun decode(line: String): FocusEpisode? = runCatching {
            require(line.length <= MAX_ENCODED_LINE && line.endsWith("|."))
            val f = line.dropLast(2).split('\t')
            require(f.size == 4 && f.first() == "F1")
            val rows = f[3].split('|').mapTo(mutableListOf(), FocusRow::decode)
            require(rows.size in 1..MAX_ROWS && rows.first().elapsed == 0L)
            require(rows.zipWithNext().all { (a, b) -> b.elapsed >= a.elapsed })
            FocusEpisode(f[1].toLong(), 0, rows, f[2].toInt().coerceAtLeast(0))
        }.getOrNull()
    }
}

private const val MAX_EPISODES = 10
private const val MAX_ROWS = 32
private const val MAX_ENCODED_LINE = 6400
private const val MAX_REPORT_BYTES = 6300

/**
 * One live interval at a time. Never reuse a slot as a callback identifier. Formatting and
 * serialization are done from snapshots, and no store or player code runs under this lock.
 */
internal class FocusTrace(
    private val now: () -> Long,
    private val elapsed: () -> Long,
    private val changed: () -> Unit
) {
    private val episodes = ArrayDeque<FocusEpisode>()
    private var current: FocusEpisode? = null
    private var operation = 0
    private var lastSignal = 0L
    private var pending = false
    private var inCall = false
    private var assistant = false
    private var navigationAudio = false
    private var assistantAudio = false
    private val interrupted: Boolean get() = pending || inCall || assistant || navigationAudio || assistantAudio
    private var checking: Any? = null
    private var previousPosition = -1L
    private var lastMovement = -1L
    private var previousSlot = -1
    private var movementReported = false

    @Synchronized
    fun active(): Boolean = live(elapsed()) != null

    private fun live(at: Long): FocusEpisode? = current?.takeIf {
        at - it.started in 0..PlaybackJournal.WINDOW_MS && (interrupted || at - lastSignal <= FOLLOW_MS)
    }

    private inline fun update(block: () -> Boolean) {
        if (synchronized(this) { block() }) changed()
    }

    fun signal(event: FocusEvent, frame: FocusFrame? = null, value: Int? = null) = update {
        val at = elapsed()
        val previous = live(at)
        // Mode changes and focus commands may arrive in either order for the same call.
        val newEpisode = when (event) {
            in interruptions -> previous == null || !interrupted
            FocusEvent.OUTPUT_GONE, FocusEvent.MUTE, FocusEvent.SLEEP, FocusEvent.LOSS -> true
            FocusEvent.REQUEST -> value != 1 && (previous == null || !pending)
            FocusEvent.BLOCK_SLEEP, FocusEvent.BLOCK_MUTE -> previous == null
            else -> false
        }
        if (newEpisode) {
            current = FocusEpisode(now(), at).also(episodes::addLast)
            while (episodes.size > MAX_EPISODES) episodes.removeFirst()
            operation = 0
            checking = null
            resetSignals()
        } else if (previous == null) return@update false
        if (newEpisode || (event != FocusEvent.LEVEL && event != FocusEvent.REQUEST)) lastSignal = at
        when (event) {
            FocusEvent.CALL_OBSERVED -> inCall = true
            FocusEvent.ASSISTANT_OBSERVED -> assistant = true
            FocusEvent.ASSISTANT_END -> assistant = false
            FocusEvent.NAV_AUDIO -> navigationAudio = true
            FocusEvent.NAV_END -> navigationAudio = false
            FocusEvent.ASSISTANT_AUDIO -> assistantAudio = true
            FocusEvent.AUDIO_END -> assistantAudio = false
            FocusEvent.TRANSIENT, FocusEvent.DUCK -> pending = true
            FocusEvent.REQUEST -> if (value == 2) pending = true
            FocusEvent.CALL_END -> inCall = false
            FocusEvent.GAIN, FocusEvent.LOSS, FocusEvent.RELEASE -> pending = false
            FocusEvent.SERVICE_END -> resetSignals()
            else -> Unit
        }
        add(current ?: return@update false, at, event, value, frame = frame)
    }

    fun decision(value: FocusDecision) = update {
        val at = elapsed()
        val episode = live(at) ?: return@update false
        when (value) {
            FocusDecision.RESUME, FocusDecision.RESUME_BLOCKED, FocusDecision.LISTENER_CANCELLED,
            FocusDecision.ABANDON_CANCELLED, FocusDecision.PERMANENT_LOSS,
            FocusDecision.STALE_TRANSIENT -> pending = false
            FocusDecision.WAIT_FOCUS -> pending = true
            FocusDecision.WAIT_CALL_END -> inCall = true
            else -> Unit
        }
        lastSignal = at
        add(episode, at, FocusEvent.DECISION, decision = value)
    }

    fun note(event: FocusEvent, value: Int? = null, cause: StopCause? = null) = update {
        val at = elapsed()
        if (event in discontinuities) {
            checking = null
            previousPosition = -1
            lastMovement = -1
        }
        val episode = live(at) ?: return@update false
        if (event in discontinuities && event != FocusEvent.PAUSED) operation++
        add(episode, at, event, value, cause = cause)
    }

    private fun add(
        episode: FocusEpisode,
        at: Long,
        event: FocusEvent,
        value: Int? = null,
        decision: FocusDecision? = null,
        cause: StopCause? = null,
        frame: FocusFrame? = null
    ): Boolean {
        val row = FocusRow(at - episode.started, operation, event, value, decision, cause, frame)
        if (event in repeatable && episode.rows.lastOrNull()?.copy(elapsed = row.elapsed) == row) return false
        if (episode.rows.size == MAX_ROWS) {
            episode.discard()
        }
        episode.rows.add(row)
        return true
    }

    /** Existing progress tick, only while the active player reports isPlaying. Never count a seek as progress. */
    fun position(slot: Int, position: Long, at: Long) = update {
        val advanced = slot == previousSlot && previousPosition >= 0 && position > previousPosition
        previousPosition = position
        previousSlot = slot
        if (!advanced) return@update false
        lastMovement = at
        if (checking == null || movementReported) return@update false
        val episode = live(at) ?: return@update false
        movementReported = true
        add(episode, at, FocusEvent.MOVING)
    }

    @Synchronized
    fun movedRecently(slot: Int): Boolean = slot == previousSlot && lastMovement >= 0 && elapsed() - lastMovement in 0..750

    fun start(frame: FocusFrame, observed: Boolean = false): Any? {
        val ticket = synchronized(this) {
            val at = elapsed()
            val episode = live(at) ?: return null
            operation++
            add(episode, at, if (observed) FocusEvent.OBSERVE else FocusEvent.PLAY, frame = frame)
            previousPosition = -1
            lastMovement = -1
            movementReported = false
            Any().also { checking = it }
        }
        changed()
        return ticket
    }

    @Synchronized
    fun matches(ticket: Any) = checking === ticket && live(elapsed()) != null

    fun check(ticket: Any, frame: FocusFrame, final: Boolean) = update {
        val at = elapsed()
        if (checking !== ticket) return@update false
        val episode = live(at) ?: return@update false
        val result = if (frame.running && frame.moved) FocusEvent.CHECK else FocusEvent.STILL
        if (result == FocusEvent.STILL) movementReported = false
        if (final && result == FocusEvent.CHECK) checking = null
        add(episode, at, result, frame = frame)
    }

    @Synchronized
    fun clear() {
        episodes.clear()
        current = null
        checking = null
        previousPosition = -1
        lastMovement = -1
        resetSignals()
    }

    private fun resetSignals() {
        pending = false
        assistant = false
        inCall = false
        navigationAudio = false
        assistantAudio = false
    }

    @Synchronized
    private fun snapshot(): List<FocusEpisode> {
        val at = elapsed()
        val wall = now()
        return episodes.filter {
            if (it === current) at - it.started in 0..PlaybackJournal.WINDOW_MS
            else wall - it.wall in 0..PlaybackJournal.WINDOW_MS
        }.map { it.copy(rows = it.rows.toMutableList()) }
    }

    fun restore(lines: List<String>) {
        val restored = lines.asSequence().filter { it.startsWith("F1\t") }
            .mapNotNull(FocusEpisode::decode)
            .filter { now() - it.wall in 0..PlaybackJournal.WINDOW_MS }
            .toList().takeLast(MAX_EPISODES)
        synchronized(this) {
            restored.takeLast(MAX_EPISODES - episodes.size).asReversed().forEach(episodes::addFirst)
        }
    }

    fun encode(): String = buildString {
        for (episode in snapshot()) {
            var text = episode.encode()
            while (text.length > MAX_ENCODED_LINE) {
                episode.discard()
                text = episode.encode()
            }
            appendLine(text)
        }
    }

    fun report(): String {
        val items = snapshot()
        if (items.isEmpty()) return ""
        val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
        return buildString {
            appendLine("Аудиофокус · ${items.size} из $MAX_EPISODES")
            appendLine("Последнее прерывание · ${items.last().summary()}")
            appendLine("Время от начала эпизода, # — операция. Громкость на выходе устройства неизвестна.")
            appendLine("vol — плеер, duck — множитель Lite, music — системный уровень, -1 — нет данных.")
            appendLine("feedAgeMs — время с последней обработки аудиобуфера в активном плеере, мс.")
            for (i in items.indices.reversed()) append(items[i].format(i + 1, clock))
        }.trimEnd()
    }

    private companion object {
        const val FOLLOW_MS = 60_000L
        val interruptions = setOf(
            FocusEvent.TRANSIENT, FocusEvent.DUCK, FocusEvent.CALL_OBSERVED, FocusEvent.ASSISTANT_OBSERVED,
            FocusEvent.CALL_BLOCKED, FocusEvent.NAV_AUDIO, FocusEvent.ASSISTANT_AUDIO
        )
        val discontinuities = setOf(
            FocusEvent.PAUSE, FocusEvent.PAUSED, FocusEvent.STOP, FocusEvent.TRACK, FocusEvent.NEXT, FocusEvent.PREVIOUS,
            FocusEvent.ENDED,
            FocusEvent.SWITCH, FocusEvent.DISCONTINUITY, FocusEvent.SERVICE_END
        )
        val repeatable = setOf(
            FocusEvent.DECISION, FocusEvent.BUFFER, FocusEvent.READY, FocusEvent.IDLE, FocusEvent.LEVEL, FocusEvent.REQUEST
        )
    }
}
