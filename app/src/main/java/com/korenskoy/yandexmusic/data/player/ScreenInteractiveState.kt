package com.korenskoy.yandexmusic.data.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tracks whether the device screen is currently interactive (awake) vs turned off.
 * Used by playback/widget timers to avoid unnecessary Wakeups and disk I/O while the screen is off (#10, #16).
 */
@Singleton
class ScreenInteractiveState @Inject constructor(
    @ApplicationContext context: Context
) {
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val _isInteractive = MutableStateFlow(powerManager?.isInteractive ?: true)
    val isInteractive: StateFlow<Boolean> = _isInteractive.asStateFlow()

    init {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON -> _isInteractive.value = true
                    Intent.ACTION_SCREEN_OFF -> _isInteractive.value = false
                }
            }
        }
        runCatching {
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
    }

    fun isScreenOn(): Boolean = powerManager?.isInteractive ?: _isInteractive.value
}
