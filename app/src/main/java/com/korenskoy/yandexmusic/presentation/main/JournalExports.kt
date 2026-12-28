package com.korenskoy.yandexmusic.presentation.main

import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One generation per clear. The main thread invalidates outstanding shares immediately,
 * while file work and delivery are serialized without blocking that thread.
 */
internal class JournalExports {
    class Request internal constructor()

    @Volatile
    var current = Request()
        private set

    private val files = Mutex()
    private var cleaned = current

    fun clear(clearJournal: () -> Unit) {
        current = Request()
        clearJournal()
    }

    suspend fun removeCleared(cacheDir: () -> File) {
        files.withLock {
            if (cleaned !== current) tryStorage { prune(cacheDir(), current) }
        }
    }

    suspend fun share(
        request: Request,
        cacheDir: () -> File,
        ordinary: String,
        focus: String,
        deliver: suspend (message: String, file: File?) -> Boolean
    ) {
        files.withLock {
            if (request !== current) return
            val report = focus.takeUnless { it.isBlank() }.orEmpty()
            // Long episode timelines belong only in the file, never at the expense of the usual summary.
            val introduction = report.lineSequence().take(2).joinToString("\n").prefix(1_000)
            val message = prepend(introduction, ordinary).prefix(3_500)
            val file = tryStorage {
                val root = prune(cacheDir(), request)
                write(root, prepend(report, ordinary))
            }
            var shared = false
            try {
                if (request === current) shared = deliver(message, file)
            } finally {
                if (file != null && (!shared || request !== current)) tryStorage { remove(file) }
            }
        }
    }

    private fun prepend(prefix: String, text: String) = when {
        prefix.isBlank() -> text
        prefix.endsWith('\n') -> "$prefix\n$text"
        else -> "$prefix\n\n$text"
    }

    private fun String.prefix(limit: Int): String {
        if (length <= limit) return this
        return take(if (this[limit - 1].isHighSurrogate()) limit - 1 else limit)
    }

    /** If a new share wins the mutex, finish the outstanding clear before creating its file.
     * A delayed cleanup for the same generation will then leave the new report alone. */
    private fun prune(cache: File, request: Request): File {
        val updates = childDirectory(cache, "updates")
        val legacy = File(updates, NAME)
        if (legacy.isFile) deleteReport(legacy)
        val root = childDirectory(updates, "playback-journals")
        if (root.exists()) {
            val retained = if (cleaned === request) MAX_FILES - 1 else 0
            val directories = root.listFiles() ?: throw IOException()
            val canonicalRoot = root.canonicalFile
            directories.filter { it.isDirectory && it.canonicalFile == File(canonicalRoot, it.name) }
                .map { File(it, NAME) }
                .sortedByDescending { it.lastModified() }
                .drop(retained)
                .forEach { remove(it) }
        }
        cleaned = request
        return root
    }

    private fun childDirectory(parent: File, name: String): File {
        val dir = File(parent, name)
        if (dir.canonicalFile != File(parent.canonicalFile, name)) throw IOException()
        return dir
    }

    /** Keep the public filename, never reuse a URI that may have an earlier reader. */
    private fun write(root: File, body: String): File {
        val dir = File(root, UUID.randomUUID().toString())
        if (!dir.mkdirs()) throw IOException()
        val file = File(dir, NAME)
        var complete = false
        try {
            file.writeText(body)
            complete = true
            return file
        } finally {
            if (!complete) tryStorage { remove(file) }
        }
    }

    private fun deleteReport(file: File) {
        if (!file.delete() && file.exists()) throw IOException()
    }

    private fun remove(file: File) {
        deleteReport(file)
        file.parentFile?.delete()
    }

    private inline fun <T> tryStorage(action: () -> T): T? = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalStateException) {
        null
    }

    private companion object {
        const val NAME = "playback_journal.txt"
        const val MAX_FILES = 10
    }
}
