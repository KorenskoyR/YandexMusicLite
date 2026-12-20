package com.korenskoy.yandexmusic.data.podcast

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

data class PodcastDownload(
    val entry: PodcastHistoryEntry,
    val bytes: Long,
    val total: Long? = null,
    val ready: Boolean = false,
)

/** User-requested, app-private RSS downloads unconnected to music, accounts or backups. */
@Singleton
class PodcastDownloads @Inject constructor(@ApplicationContext context: Context) {
    private val appContext = context
    private val dir = File(context.noBackupFilesDir, "rss-downloads")
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private data class Transfer(val job: Job, val stream: EpisodeStream)
    private val jobs = mutableMapOf<String, Transfer>()
    private val items = MutableStateFlow<Map<String, PodcastDownload>>(emptyMap())
    val entries = items.asStateFlow()
    private val issue = MutableStateFlow<String?>(null)
    val error = issue.asStateFlow()
    internal data class Problem(val entry: PodcastHistoryEntry, val text: String)
    private val problems = MutableStateFlow<Problem?>(null)
    internal val problem = problems.asStateFlow()

    private fun report(entry: PodcastHistoryEntry, message: String?) {
        problems.value = message?.let { Problem(entry, it) }
        issue.value = message
    }
    private val initialized = scope.launch {
        val existing = withContext(Dispatchers.IO) {
            dir.listFiles().orEmpty().filter { it.isDirectory }.sortedByDescending { it.lastModified() }
                .mapNotNull { folder ->
                    if (folder.name.endsWith(".part")) { folder.deleteRecursively(); return@mapNotNull null }
                    runCatching {
                        val meta = File(folder, "episode.json")
                        if (meta.length() !in 1..524288) return@runCatching null
                        val entry = json.decodeFromString<PodcastHistoryEntry>(meta.readText())
                        val file = File(folder, "audio")
                        file.length().takeIf { it > 0 && keyFor(entry) == folder.name }
                            ?.let { folder.name to PodcastDownload(entry, it, it, ready = true) }
                    }.getOrNull()
                }.toMap()
        }
        items.update { existing + it }
    }

    internal suspend fun readyEntries(): List<PodcastHistoryEntry> {
        initialized.join()
        return items.value.values.filter { it.ready }.map { it.entry }
    }

    fun fileFor(entry: PodcastHistoryEntry): File? = File(File(dir, keyFor(find(items.value, entry)?.entry ?: entry)), "audio")
        .takeIf { it.isFile && it.length() > 0 && File(it.parentFile, "episode.json").isFile }

    fun toggle(entry: PodcastHistoryEntry) {
        val key = keyFor(entry)
        if (fileFor(entry) != null) return // Removal is explicit, never a second tap alone.
        jobs[key]?.let { transfer ->
            transfer.job.cancel()
            transfer.stream.cancelPending()
            return
        }
        if (jobs.size >= 2) { report(entry, "Сначала дождитесь одной из двух текущих загрузок."); return }
        clearError()
        items.update { it + (key to PodcastDownload(entry, 0)) }
        val staged = File(dir, "$key.part")
        val final = File(dir, key)
        val stream = EpisodeStream(PodcastNetwork.audioClient, PodcastNetwork.audioRecovery, requireRecoveryValidator = true,
            radioVpn = { RadioTVpnRoute.onActiveVpn(appContext) })
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var failure: String? = null
            try {
                initialized.join()
                val count = withContext(Dispatchers.IO) {
                    if (final.exists()) throw TransferProblem("У выпуска уже есть офлайн-копия.")
                    if (!staged.mkdirs()) throw TransferProblem("Не удалось создать временный файл выпуска.")
                    val n = stream.use {
                        val total = it.open(entry.episode.audioUrl, 0, -1).takeIf { length -> length > 0L }
                        copy(entry, key, staged, total) { bytes -> it.read(bytes, 0, bytes.size) }
                    }
                    File(staged, "episode.json").writeText(json.encodeToString(entry.copy(positionMs = 0, durationMs = 0, completed = false)))
                    ensureActive()
                    if (final.exists() || !staged.renameTo(final)) throw TransferProblem("Не удалось сохранить офлайн-копию выпуска.")
                    n
                }
                items.update { it + (key to PodcastDownload(entry, count, count, ready = true)) }
            } catch (e: CancellationException) {
                val n = fileFor(entry)?.length()
                items.update { if (n != null) it + (key to PodcastDownload(entry, n, n, ready = true)) else it - key }
                throw e
            } catch (e: Exception) {
                val n = fileFor(entry)?.length()
                items.update { if (n != null) it + (key to PodcastDownload(entry, n, n, ready = true)) else it - key }
                if (isActive) failure = if (e is TransferProblem) e.message else podcastDownloadFailure(e)
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { staged.deleteRecursively() }
                jobs.remove(key)
                failure?.let { report(entry, it) }
            }
        }
        jobs[key] = Transfer(job, stream)
        job.start()
    }

    fun remove(entry: PodcastHistoryEntry) {
        val key = keyFor(entry)
        scope.launch {
            initialized.join()
            val folder = File(dir, key)
            val removed = withContext(Dispatchers.IO) { !folder.exists() || folder.deleteRecursively() }
            if (removed) items.update { it - key }
            else report(entry, "Не удалось удалить скачанный выпуск.")
        }
    }

    fun clearError() { problems.value = null; issue.value = null }

    private suspend fun copy(
        entry: PodcastHistoryEntry, key: String, staged: File, total: Long?,
        read: (ByteArray) -> Int
    ): Long {
        val ctx = currentCoroutineContext()
        val free = staged.usableSpace
        if (total != null && total > LIMIT) throw TransferProblem("Выпуск больше 1 ГБ.")
        if (free < RESERVE || (total != null && total > free - RESERVE)) throw TransferProblem("Недостаточно места для офлайн-копии.")
        val buffer = ByteArray(64 * 1024)
        var copied = 0L
        var last = 0L
        FileOutputStream(File(staged, "audio")).use { out ->
            while (true) {
                ctx.ensureActive()
                val n = read(buffer)
                if (n < 0) break
                if (n == 0) throw TransferProblem("Не удалось прочитать выпуск целиком.")
                copied += n
                if (copied > LIMIT) throw TransferProblem("Выпуск больше 1 ГБ.")
                out.write(buffer, 0, n)
                val now = System.nanoTime()
                if (now - last >= 250_000_000L) {
                    if (staged.usableSpace < RESERVE) throw TransferProblem("Недостаточно места для офлайн-копии.")
                    items.update { it + (key to PodcastDownload(entry, copied, total?.takeIf { it > 0L })) }
                    last = now
                }
            }
            if (copied <= 0L) throw TransferProblem("Файл выпуска пуст.")
            if (total != null && copied != total) throw TransferProblem("Не удалось прочитать выпуск целиком.")
            out.fd.sync()
        }
        return copied
    }

    private class TransferProblem(text: String) : IOException(text)

    companion object {
        private const val LIMIT = 1024L * 1024 * 1024
        private const val RESERVE = 24L * 1024 * 1024
        internal fun find(items: Map<String, PodcastDownload>, entry: PodcastHistoryEntry): PodcastDownload? {
            items[keyFor(entry)]?.let { return it }
            if (items.isEmpty()) return null
            val show = podcastIdentity(entry.feedUrl) ?: return null
            return items.values.firstOrNull { stored ->
                podcastIdentity(stored.entry.feedUrl) == show &&
                    ((!entry.episode.guid.isNullOrBlank() && entry.episode.guid == stored.entry.episode.guid) ||
                     entry.episode.audioUrl == stored.entry.episode.audioUrl)
            }
        }
        internal fun keyFor(entry: PodcastHistoryEntry): String {
            val key = entry.feedUrl + "\n" + entry.episodeKey
            return MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
    }
}


internal fun podcastDownloadFailure(error: Throwable): String {
    val causes = generateSequence(error) { it.cause }.take(12).toList()
    val http = causes.filterIsInstance<EpisodeHttpError>().firstOrNull()
    return when {
        causes.any { it is PodcastFakeIp } -> "Скачивание аудио: сеть вернула подменный DNS-адрес (Fake-IP)."
        http?.status == 403 -> "Скачивание аудио: сервер не разрешил доступ (HTTP 403)."
        http != null -> "Скачивание аудио: сервер ответил HTTP ${http.status}."
        causes.any { it is EpisodeUnverifiedResume } -> "Скачивание остановлено: не удалось подтвердить, что сервер отдаёт тот же файл."
        causes.any { it is java.net.SocketTimeoutException || it is java.io.InterruptedIOException } ->
            "Скачивание аудио: сервер перестал передавать данные."
        causes.any { it is java.net.UnknownHostException } -> "Скачивание аудио: не удалось найти публичный адрес сервера."
        causes.any { it is javax.net.ssl.SSLException } -> "Скачивание аудио: не удалось подтвердить безопасное соединение с сервером."
        causes.filterIsInstance<android.system.ErrnoException>().any { it.errno == android.system.OsConstants.ENOSPC } ->
            "Недостаточно места для офлайн-копии."
        causes.any { it is java.io.EOFException } -> "Скачивание аудио: сервер передал неполный файл."
        else -> "Не удалось скачать аудио выпуска. Повторите загрузку позже."
    }
}
