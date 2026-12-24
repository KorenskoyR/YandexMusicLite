package com.korenskoy.yandexmusic.data.repository

import com.korenskoy.yandexmusic.domain.repository.TrackEndSignal

/** Main-thread state. A seek or a new play of even the same media id invalidates queued offers. */
internal class TrackEndGate {
    private var generation = 0L
    var handled = false
        private set

    fun reset() {
        generation++
        handled = false
    }

    fun offer(trackId: String, remainingMs: Long, stillActive: () -> Boolean): TrackEndSignal {
        val run = generation
        return TrackEndSignal(trackId, remainingMs) {
            val accepted = run == generation && !handled && stillActive()
            if (accepted) handled = true
            accepted
        }
    }
}
