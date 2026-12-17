package com.korenskoy.yandexmusic.data.player

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The sleep timer: after some minutes, or at the end of the current track, playback fades out and
 * pauses. [fadeOutAndPause] does the fade, [onFinished] runs once playback has stopped.
 */
internal class SleepTimer(
    private val scope: CoroutineScope,
    private val fadeOutAndPause: (Long) -> Unit,
    private val onFinished: suspend () -> Unit,
    private val onCancelFade: () -> Unit = {},
    private val elapsedMs: () -> Long = SystemClock::elapsedRealtime
) {
    private val _state = MutableStateFlow<SleepTimerState?>(null)
    val state: StateFlow<SleepTimerState?> = _state.asStateFlow()
    private var job: Job? = null
    private var endFadeJob: Job? = null

    /** Pause after [minutes] with a gentle fade, tracking [elapsedMs] so Doze pauses do not stretch the deadline. */
    fun start(minutes: Int) {
        val safeMinutes = minutes.coerceAtLeast(1)
        job?.cancel()
        endFadeJob?.cancel()
        onCancelFade()
        val durationMs = safeMinutes * 60_000L
        val endsAt = elapsedMs() + durationMs
        val fadeAt = endsAt - minOf(durationMs, FADE_MS)
        val fadeMs = (endsAt - fadeAt).coerceAtLeast(0L)
        _state.value = SleepTimerState(endsAt, atEndOfTrack = false)
        job = scope.launch {
            while (true) {
                val remaining = fadeAt - elapsedMs()
                if (remaining <= 0L) break
                delay(minOf(remaining, POLL_SLICE_MS))
            }
            fadeOutAndPause(fadeMs)
            if (fadeMs > 0L) delay(fadeMs)
            _state.value = null
            onFinished()
        }
    }

    /** Pause when the current track finishes instead of moving on. */
    fun atEndOfTrack() {
        job?.cancel()
        endFadeJob?.cancel()
        onCancelFade()
        _state.value = SleepTimerState(endsAtElapsedMs = null, atEndOfTrack = true)
    }

    fun cancel() {
        job?.cancel()
        job = null
        endFadeJob?.cancel()
        endFadeJob = null
        onCancelFade()
        _state.value = null
    }

    /**
     * The track ended: if the timer waits for that, fade out over [tailMs] (the crossfade tail, when the
     * end is announced early) and return true — the caller must not move on.
     */
    fun takeEndOfTrack(tailMs: Long): Boolean {
        if (_state.value?.atEndOfTrack != true) return false
        _state.value = null
        val fade = tailMs.coerceIn(0L, FADE_MS)
        endFadeJob?.cancel()
        endFadeJob = scope.launch {
            fadeOutAndPause(fade)
            if (fade > 0L) delay(fade)
            onFinished()
        }
        return true
    }

    companion object {
        const val FADE_MS = 8_000L
        private const val POLL_SLICE_MS = 15_000L
    }
}
