package com.korenskoy.yandexmusic.presentation.voice

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit

/** Device-level speech preferences live with the current recognition service selection. */
internal object VoiceContinuation {
    private const val KEY = "continue_dialogue"
    private fun prefs(context: Context) = context.getSharedPreferences("voice", Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean(KEY, true)

    fun set(context: Context, enabled: Boolean) = prefs(context).edit { putBoolean(KEY, enabled) }

    @Composable
    fun rememberEnabled(): State<Boolean> {
        val context = LocalContext.current
        val current = remember(context) { mutableStateOf(enabled(context)) }
        DisposableEffect(context) {
            val storage = prefs(context)
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == KEY || key == null) current.value = enabled(context)
            }
            storage.registerOnSharedPreferenceChangeListener(listener)
            onDispose { storage.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        return current
    }
}
