package com.korenskoy.yandexmusic.data.player

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioFocusManager
import androidx.media3.common.util.UnstableApi

/**
 * One Media3 focus owner for the entire output. During a fade both ExoPlayers are audible.
 * Giving each one its own AudioFocusManager would make the incoming track evict the outgoing one.
 * Calls and Media3 callbacks run on the application looper.
 */
@OptIn(UnstableApi::class)
internal class Media3PlaybackFocus(
    private val context: Context,
    private val onChange: (Int) -> Unit
) {
    private var current: Session? = null

    // A callback already posted for a released request cannot affect a new listening session.
    private inner class Session : AudioFocusManager.PlayerControl {
        val manager = AudioFocusManager(context, Looper.getMainLooper(), this).apply {
            setAudioAttributes(musicAttributes)
        }

        override fun executePlayerCommand(playerCommand: Int) {
            if (current !== this) return
            when (playerCommand) {
                AudioFocusManager.PLAYER_COMMAND_WAIT_FOR_CALLBACK ->
                    onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
                AudioFocusManager.PLAYER_COMMAND_PLAY_WHEN_READY ->
                    onChange(AudioManager.AUDIOFOCUS_GAIN)
                AudioFocusManager.PLAYER_COMMAND_DO_NOT_PLAY -> {
                    // Media3 abandons this request immediately after delivering the command.
                    current = null
                    onChange(AudioManager.AUDIOFOCUS_LOSS)
                }
            }
        }

        override fun setVolumeMultiplier(volumeMultiplier: Float) {
            // Media3 also resets its multiplier on LOSS and GAIN. The corresponding command
            // clears the shared duck factor once, without an intermediate burst of full volume.
            if (current === this && volumeMultiplier < 1f) {
                onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
            }
        }
    }

    fun request(): Int {
        val session = current ?: Session().also { current = it }
        val command = try {
            session.manager.updateAudioFocus(true, Player.STATE_BUFFERING)
        } catch (error: SecurityException) {
            Log.w(TAG, "Focus request denied", error)
            AudioFocusManager.PLAYER_COMMAND_DO_NOT_PLAY
        }
        if (command == AudioFocusManager.PLAYER_COMMAND_PLAY_WHEN_READY) {
            return AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            command == AudioFocusManager.PLAYER_COMMAND_WAIT_FOR_CALLBACK
        ) return AudioManager.AUDIOFOCUS_REQUEST_DELAYED
        abandon()
        return AudioManager.AUDIOFOCUS_REQUEST_FAILED
    }

    fun abandon() {
        val session = current ?: return
        current = null
        try {
            session.manager.release()
        } catch (error: SecurityException) {
            Log.w(TAG, "Focus release denied", error)
        }
    }

    companion object {
        private const val TAG = "Media3PlaybackFocus"
        val musicAttributes: AudioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
    }
}
