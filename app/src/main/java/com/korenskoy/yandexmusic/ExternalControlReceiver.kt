package com.korenskoy.yandexmusic

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.korenskoy.yandexmusic.data.start.ExternalControlDispatcher

/**
 * Exported broadcast entry point for automation apps (Tasker, MacroDroid, head-unit key mappers).
 * Accepts only the three whitelisted background-control actions, debounced per action and gated on auth + Plus.
 */
class ExternalControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        ExternalControlDispatcher.dispatch(context, intent?.action)
    }
}
