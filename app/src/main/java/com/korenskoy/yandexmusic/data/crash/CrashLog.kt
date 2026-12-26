package com.korenskoy.yandexmusic.data.crash

import android.content.Context
import android.media.AudioManager
import android.os.Build
import com.korenskoy.yandexmusic.BuildConfig
import com.korenskoy.yandexmusic.data.player.AppPresence
import com.korenskoy.yandexmusic.data.player.CallAndAssistantWatch
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Local crash journal: an uncaught exception is written to a file before the app closes, so the user
 * can send it to the developer from the settings. Nothing leaves the device by itself; no third-party
 * service is involved. Sign-in tokens are blanked out of every report.
 */
object CrashLog {

    private const val DIR = "crashes"
    private const val MAX_REPORTS = 10
    private const val REPORT_TTL_MS = 60 * 60 * 1000L

    data class Report(val file: File, val time: Date, val summary: String)

    /** The last events of the playback journal, set by the journal itself: what the player did just before. */
    @Volatile
    var recentPlayback: () -> String? = { null }

    /** Receives non-fatal critical errors so they appear in PlaybackJournal even without a process crash. */
    @Volatile
    var nonFatalSink: ((tag: String, summary: String) -> Unit)? = null

    /** Last known playback stop cause summary for crash diagnostics. */
    @Volatile
    var lastStopSummary: () -> String? = { null }

    /** Call first thing in Application.onCreate; keeps the system handler (the "app stopped" dialog). */
    fun install(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { record(appContext, thread, error) }
            previous?.uncaughtException(thread, error)
        }
    }

    fun record(context: Context, thread: Thread, error: Throwable, now: Date = Date()) {
        val dir = File(context.filesDir, DIR).apply { mkdirs() }
        val target = File(dir, "crash_%015d.txt".format(Locale.US, now.time))
        if (error is OutOfMemoryError) {
            recordMinimalOom(target, thread, error, now)
            pruneOldReports(dir)
            return
        }
        val rawStack = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
        val stack = truncateStackTrace(rawStack)
        val text = buildString {
            appendLine("Время: " + SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.US).format(now))
            appendLine("Версия: " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")")
            appendLine("Устройство: " + Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")")
            appendLine("Поток: " + thread.name)
            runCatching { memoryLine(context) }.getOrNull()?.let { appendLine(it) }
            runCatching { webViewLine() }.getOrNull()?.let { appendLine(it) }
            runCatching { "Вывод звука: " + com.korenskoy.yandexmusic.data.player.AudioOutputs.current(context) }.getOrNull()?.let { appendLine(it) }
            appendLine("Сервис: running=${AppPresence.playerServiceRunning}, fgsPromise=${AppPresence.foregroundPromiseActive}")
            runCatching { audioModeLine(context) }.getOrNull()?.let { appendLine(it) }
            runCatching { lastStopSummary() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { appendLine("Последняя пауза: $it") }
            appendLine()
            append(stack)
            runCatching { recentPlayback() }.getOrNull()?.takeIf { it.isNotBlank() }?.let {
                appendLine()
                appendLine("Последние события воспроизведения:")
                append(it)
            }
        }
        target.writeText(redact(text))
        pruneOldReports(dir)
    }

    private fun recordMinimalOom(target: File, thread: Thread, error: OutOfMemoryError, now: Date) {
        BufferedWriter(OutputStreamWriter(FileOutputStream(target), Charsets.UTF_8), 2048).use { w ->
            w.write("Time: ")
            w.write(now.time.toString())
            w.newLine()
            w.write("Version: ")
            w.write(BuildConfig.VERSION_NAME)
            w.newLine()
            w.write("Thread: ")
            w.write(thread.name)
            w.newLine()
            w.newLine()
            val pw = PrintWriter(w)
            pw.println(error.javaClass.name)
            val trace = error.stackTrace
            val limit = minOf(trace.size, 64)
            for (i in 0 until limit) {
                pw.print("\tat ")
                pw.println(trace[i].toString())
            }
            pw.flush()
        }
    }

    private fun pruneOldReports(dir: File) {
        dir.listFiles()?.sortedByDescending(::reportTimestamp)?.drop(MAX_REPORTS)?.forEach { it.delete() }
    }

    private fun reportTimestamp(file: File): Long =
        file.name.removePrefix("crash_").removeSuffix(".txt").toLongOrNull() ?: file.lastModified()

    /** "Память: свободно 812 МБ из 3 712, мало: нет; приложение 143 из 512 МБ". */
    private fun memoryLine(context: Context): String {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val info = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val rt = Runtime.getRuntime()
        val mb = 1024 * 1024
        return "Память: свободно ${info.availMem / mb} МБ из ${info.totalMem / mb}, мало: ${if (info.lowMemory) "да" else "нет"}; " +
            "приложение ${(rt.totalMemory() - rt.freeMemory()) / mb} из ${rt.maxMemory() / mb} МБ"
    }

    /** The WebView of the device (the sign-in page): an old one crashes on some. */
    private fun webViewLine(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val p = android.webkit.WebView.getCurrentWebViewPackage() ?: return "WebView: нет"
        return "WebView: " + p.packageName + " " + p.versionName
    }

    /** Newest first. */
    fun reports(context: Context): List<Report> {
        val cutoff = System.currentTimeMillis() - REPORT_TTL_MS
        File(context.cacheDir, "reports").listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
        return File(context.filesDir, DIR).listFiles { f -> f.name.startsWith("crash_") }.orEmpty()
            .sortedByDescending(::reportTimestamp)
            .map { file ->
                val time = Date(reportTimestamp(file))
                val summary = file.useLines { lines -> lines.dropWhile { it.isNotBlank() }.firstOrNull { it.isNotBlank() } }.orEmpty()
                Report(file, time, redact(summary))
            }
    }

    /** All reports as one text to send. */
    fun fullText(context: Context): String = reports(context).joinToString("\n\n———\n\n") { it.file.readText() }

    fun clear(context: Context) {
        File(context.filesDir, DIR).deleteRecursively()
        File(context.cacheDir, "reports").deleteRecursively()
        File(File(context.cacheDir, "updates"), "crash_report.txt").delete()
    }

    /** Records a caught critical error into the playback journal (with OAuth token redaction). */
    fun recordNonFatal(tag: String, error: Throwable) {
        val summary = redact("${error.javaClass.simpleName}: ${error.message.orEmpty().take(160)}")
        runCatching { nonFatalSink?.invoke(tag, summary) }
    }

    private fun audioModeLine(context: Context): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val mode = am?.mode ?: AudioManager.MODE_NORMAL
        return "Режим звука: ${CallAndAssistantWatch.audioModeName(mode)}"
    }

    internal fun truncateStackTrace(raw: String, maxLines: Int = 120): String {
        val lines = raw.lines()
        if (lines.size <= maxLines) return raw
        val headCount = 65
        val tailCount = 45
        val omitted = lines.size - headCount - tailCount
        return buildString {
            lines.take(headCount).forEach { appendLine(it) }
            appendLine("... ($omitted frames omitted) ...")
            lines.takeLast(tailCount).forEachIndexed { idx, line ->
                if (idx == tailCount - 1) append(line) else appendLine(line)
            }
        }
    }

    private val yandexTokenRegex = Regex("""\b(y\d_|AQAD)[A-Za-z0-9_\-]+""")
    private val authSchemeRegex = Regex("""(?i)\b(OAuth|Bearer)\s+[A-Za-z0-9_\-.]+""")
    private val sensitiveHeaderRegex = Regex("""(?im)^(\s*(?:Authorization|Cookie|Set-Cookie)\s*:\s*).+$""")
    private val sensitiveParamRegex = Regex(
        """(?i)\b(access_token|refresh_token|client_secret|device_code|encraw_key|sign|Session_id|sessionid2)\s*=\s*[^&\s;'"\r\n]+"""
    )

    /** OAuth tokens, headers, cookies and sensitive query/fragment parameters never get into a report. */
    internal fun redact(text: String): String = text
        .replace(yandexTokenRegex) { m -> m.groupValues[1] + "***" }
        .replace(authSchemeRegex, "$1 ***")
        .replace(sensitiveHeaderRegex, "$1***")
        .replace(sensitiveParamRegex, "$1=***")
}
