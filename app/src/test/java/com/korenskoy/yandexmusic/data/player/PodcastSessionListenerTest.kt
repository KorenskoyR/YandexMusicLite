package com.korenskoy.yandexmusic.data.player

import androidx.media3.common.Player
import org.junit.Assert.assertTrue
import org.junit.Test

class PodcastSessionListenerTest {
    @Test fun noJavaDefaultCallbackIsSilentlyDropped() {
        val adapter = PodcastSessionListener::class.java
        val missed = Player.Listener::class.java.methods.filter { method ->
            method.name.startsWith("on") &&
                adapter.getMethod(method.name, *method.parameterTypes).declaringClass != adapter
        }
        assertTrue("Missing Player.Listener forwarding: $missed", missed.isEmpty())
    }
}
