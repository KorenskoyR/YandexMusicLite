package com.korenskoy.yandexmusic.data.player

import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/** Tracks whether the app's own voice search dialog currently holds the microphone (ref-counted for concurrent callers). */
@Singleton
class VoiceListeningState @Inject constructor() {
    var isOwnVoiceListening: Boolean
        get() = active
        set(value) {
            if (value) begin() else end()
        }

    companion object {
        private val count = AtomicInteger(0)

        val active: Boolean get() = count.get() > 0

        fun begin() {
            count.incrementAndGet()
        }

        fun end() {
            count.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
        }
    }
}
