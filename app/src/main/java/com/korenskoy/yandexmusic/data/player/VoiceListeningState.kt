package com.korenskoy.yandexmusic.data.player

import javax.inject.Inject
import javax.inject.Singleton

/** Tracks whether the app's own voice search dialog currently holds the microphone. */
@Singleton
class VoiceListeningState @Inject constructor() {
    var isOwnVoiceListening: Boolean
        get() = active
        set(value) {
            active = value
        }

    companion object {
        @Volatile
        var active: Boolean = false
    }
}
