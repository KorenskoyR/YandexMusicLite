package com.korenskoy.yandexmusic

import android.app.Activity
import android.os.Bundle
import com.korenskoy.yandexmusic.data.start.ExternalControlDispatcher

/**
 * Translucent activity entry point for Tasker (Target=Activity) and steering-wheel mappers.
 * Dispatches one of the three whitelisted background-control actions and finishes immediately without animation.
 */
class ExternalControlActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ExternalControlDispatcher.dispatch(this, intent?.action)
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
