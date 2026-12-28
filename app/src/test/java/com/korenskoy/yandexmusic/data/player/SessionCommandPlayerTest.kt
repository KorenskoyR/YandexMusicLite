package com.korenskoy.yandexmusic.data.player

import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
@OptIn(UnstableApi::class)
class SessionCommandPlayerTest {
    @Test
    fun everyMedia3CallbackIsForwarded() {
        val adapter = SessionCommandListener::class.java
        for (callback in Player.Listener::class.java.declaredMethods.filter { it.name.startsWith("on") }) {
            assertEquals(callback.name, adapter, adapter.getMethod(callback.name, *callback.parameterTypes).declaringClass)
        }
    }

    @Test
    fun slotChangesKeepQueueCommandsAndRemoveTheSameListener() {
        val listeners = mutableListOf<Player.Listener>()
        var raw = Player.Commands.EMPTY
        val slot = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, args ->
            when (method.name) {
                "getAvailableCommands" -> raw
                "addListener" -> listeners.add(args!![0] as Player.Listener)
                "removeListener" -> listeners.remove(args!![0] as Player.Listener)
                else -> error("Unexpected call: " + method.name)
            }
        } as Player
        val player = object : SessionCommandPlayer(slot) {}
        val delivered = mutableListOf<Player.Commands>()
        var ended = 0
        val observer = object : Player.Listener {
            override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
                delivered.add(availableCommands)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) ended++
            }
        }
        player.addListener(observer)
        player.addListener(observer)
        raw = Player.Commands.Builder().add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM).build()
        listeners.single().onAvailableCommandsChanged(raw)
        assertEquals(player.availableCommands, delivered.single())
        assertTrue(delivered.single().contains(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM))
        assertTrue(delivered.single().contains(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM))
        assertTrue(delivered.single().contains(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM))
        raw = Player.Commands.EMPTY
        listeners.single().onAvailableCommandsChanged(raw)
        assertEquals(player.availableCommands, delivered.last())
        assertFalse(delivered.last().contains(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM))
        listeners.single().onPlaybackStateChanged(Player.STATE_ENDED)
        assertEquals(1, ended)
        player.removeListener(observer)
        player.removeListener(observer)
        assertTrue(listeners.isEmpty())
    }
}
