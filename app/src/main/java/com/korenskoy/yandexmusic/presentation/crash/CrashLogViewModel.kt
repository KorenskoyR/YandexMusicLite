package com.korenskoy.yandexmusic.presentation.crash

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.content.edit
import java.io.File
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.korenskoy.yandexmusic.BuildConfig
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.crash.CrashLog
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** The crash journal in the settings: what is recorded, sending it (the user picks how), clearing it. */
@HiltViewModel
class CrashLogViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context
) : ViewModel() {

    private val _reports = MutableStateFlow<List<CrashLog.Report>>(emptyList())
    val reports: StateFlow<List<CrashLog.Report>> = _reports.asStateFlow()

    private val prefs = context.getSharedPreferences("crash_log", Context.MODE_PRIVATE)

    /**
     * A crash the person has not been told about yet. Shown once on the sign-in screen: a crash before
     * signing in (the Geely head unit) would otherwise never reach the journal in the settings.
     */
    val unseen: StateFlow<Boolean> = MutableStateFlow(false).also { flow ->
        viewModelScope.launch {
            _reports.collect { list ->
                val newest = list.firstOrNull()?.time?.time ?: 0L
                flow.value = newest > prefs.getLong(KEY_OFFERED_UNTIL, 0L)
            }
        }
    }

    /** The person saw the offer: the same crashes are not offered again. */
    fun markSeen() {
        val newest = _reports.value.firstOrNull()?.time?.time ?: return
        prefs.edit { putLong(KEY_OFFERED_UNTIL, newest) }
        (unseen as MutableStateFlow).value = false
    }

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch { _reports.value = withContext(Dispatchers.IO) { CrashLog.reports(context) } }
    }

    /** The system share sheet with the reports as a file attachment + short summary (avoids Binder TransactionTooLarge). */
    fun send() {
        viewModelScope.launch {
            val text = withContext(Dispatchers.IO) {
                try {
                    CrashLog.redact(CrashLog.fullText(context))
                } catch (_: java.io.IOException) {
                    ""
                }
            }
            if (text.isBlank()) return@launch
            val summary = text.take(3_500)
            val attachment = withContext(Dispatchers.IO) {
                val dir = File(context.cacheDir, "reports")
                var temp: File? = null
                runCatching {
                    dir.mkdirs()
                    val file = File.createTempFile("crash_", ".txt", dir)
                    temp = file
                    file.writeText(text)
                    FileProvider.getUriForFile(context, "${context.packageName}.update_provider", file) to file
                }.onFailure { temp?.delete() }.getOrNull()
            }
            val streamUri = attachment?.first
            val send = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.crash_log_subject, BuildConfig.VERSION_NAME))
                .putExtra(Intent.EXTRA_TEXT, summary)
            if (streamUri != null) {
                send.putExtra(Intent.EXTRA_STREAM, streamUri)
                send.clipData = ClipData.newRawUri("Crash report", streamUri)
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching {
                val chooser = Intent.createChooser(send, context.getString(R.string.crash_log_send)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (streamUri != null) {
                        clipData = ClipData.newRawUri("Crash report", streamUri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
                context.startActivity(chooser)
            }.onFailure {
                Log.w("CrashLogViewModel", "Share sheet unavailable")
                withContext(Dispatchers.IO) { attachment?.second?.delete() }
            }
        }
    }

    private companion object {
        const val KEY_OFFERED_UNTIL = "offered_until"
    }

    fun clear() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { CrashLog.clear(context) }
            _reports.value = emptyList()
        }
    }
}
