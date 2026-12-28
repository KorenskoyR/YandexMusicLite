package com.korenskoy.yandexmusic.data.player

import android.media.AudioManager
import android.os.Looper
import com.korenskoy.yandexmusic.domain.repository.PlayerRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Observes the existing service and player. Does not request focus, change volume or retry playback. */
internal class FocusDiagnostics(
    private val trace: FocusTrace,
    private val scope: CoroutineScope,
    private val repository: PlayerRepository,
    private val controller: PlaybackController,
    private val manager: AudioManager?,
    private val watch: CallAndAssistantWatch
) {
    private var probe: Job? = null
    private var ticket: Any? = null
    private var stream = -1
    private var maximum = -1
    private var outputs = -1

    // Cache binder reads outside focus callbacks. A failing OEM audio service must not prevent a pause.
    fun levels() {
        val audio = manager ?: return
        stream = runCatching { audio.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
        maximum = runCatching { audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
    }

    fun devices() {
        outputs = runCatching { manager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.size ?: -1 }.getOrDefault(-1)
    }

    fun signal(event: FocusEvent, value: Int? = null) {
        if (event == FocusEvent.REQUEST && value == AudioManager.AUDIOFOCUS_REQUEST_GRANTED && !trace.active()) return
        trace.signal(event, frame(), value)
    }

    fun focusChanged(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> signal(FocusEvent.LOSS)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> signal(FocusEvent.TRANSIENT)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> signal(FocusEvent.DUCK)
            AudioManager.AUDIOFOCUS_GAIN -> signal(FocusEvent.GAIN)
        }
    }

    /** Also called when a delayed handover makes a different slot active. Discard probes of the old operation. */
    fun start(observed: Boolean = false) {
        if (!trace.active() || ticket?.let(trace::matches) == true) return
        val initial = frame() ?: return
        val token = trace.start(initial, observed) ?: return
        ticket = token
        probe?.cancel()
        probe = scope.launch {
            for (wait in listOf(1_000L, 2_000L)) {
                delay(wait)
                if (!trace.matches(token)) return@launch
                levels()
                devices()
                val sample = frame() ?: return@launch
                trace.check(token, sample, final = wait == 2_000L)
            }
        }
    }

    fun frame(): FocusFrame? {
        if (Looper.myLooper() != Looper.getMainLooper()) return null
        return runCatching {
            val player = repository.activePlayerState.value
            val slot = repository.activeSlot
            FocusFrame(
                want = repository.isPlaying.value || controller.isStarting.value,
                running = player.isPlaying,
                ready = player.playWhenReady,
                state = player.playbackState,
                position = player.currentPosition,
                suppression = player.playbackSuppressionReason,
                volume = (player.volume * 100).toInt(),
                duck = (repository.duckMultiplier * 100).toInt(),
                stream = stream,
                maxStream = maximum,
                mode = watch.observedMode,
                sco = watch.isScoConnected(),
                waitingNetwork = controller.waitingForNetwork,
                outputs = outputs,
                slot = slot,
                moved = trace.movedRecently(slot),
                feedAgeMs = repository.audioFeedAgeMs
            )
        }.getOrNull()
    }
}
