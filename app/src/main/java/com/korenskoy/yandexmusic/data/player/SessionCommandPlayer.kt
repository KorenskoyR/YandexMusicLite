package com.korenskoy.yandexmusic.data.player

import androidx.annotation.OptIn
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import java.util.IdentityHashMap

/** The queue belongs to the controller. Each ExoPlayer only knows about its own single item. */
@OptIn(UnstableApi::class)
internal abstract class SessionCommandPlayer(player: Player) : ForwardingPlayer(player) {
    private val adapters = IdentityHashMap<Player.Listener, Player.Listener>()

    override fun getAvailableCommands(): Player.Commands =
        super.getAvailableCommands().buildUpon()
            .add(Player.COMMAND_PLAY_PAUSE)
            .add(Player.COMMAND_STOP)
            .add(Player.COMMAND_SEEK_TO_NEXT)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS)
            .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .add(Player.COMMAND_SET_REPEAT_MODE)
            .add(Player.COMMAND_SET_SHUFFLE_MODE)
            .build()

    override fun isCommandAvailable(command: Int): Boolean =
        availableCommands.contains(command)

    // ForwardingPlayer otherwise relays the raw slot commands after preparation. In particular,
    // a controller would lose NEXT and PREVIOUS immediately after a rapid crossfade.
    override fun addListener(listener: Player.Listener) {
        if (adapters.containsKey(listener)) return
        val adapter = SessionCommandListener(listener) { availableCommands }
        adapters[listener] = adapter
        super.addListener(adapter)
    }

    override fun removeListener(listener: Player.Listener) {
        val adapter = adapters.remove(listener) ?: return
        super.removeListener(adapter)
    }
}
