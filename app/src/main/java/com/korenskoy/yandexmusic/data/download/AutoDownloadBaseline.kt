package com.korenskoy.yandexmusic.data.download

import android.content.Context
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * "Скачивать избранное" takes the likes made after it was switched on; what was liked before goes with «Скачать всю
 * коллекцию». Switching it on downloaded the whole collection at once, so the two did the same (owner, 1.14.10).
 * The tracks liked when it was switched on are kept here; null — not taken yet (it was on before this rule: the
 * first sync of the likes takes them).
 */
@Singleton
class AutoDownloadBaseline internal constructor(
    private val context: Context,
    private val folderProvider: () -> String?
) {
    constructor(context: Context) : this(context, { null })

    @Inject
    constructor(
        @ApplicationContext context: Context,
        authRepository: AuthRepository
    ) : this(context, { authRepository.getActiveAccount()?.folderName?.takeIf { it.isNotBlank() } })

    @Volatile
    private var cachedFolder: String? = UNSET_FOLDER

    @Volatile
    private var cached: Set<String>? = null

    private fun currentFile(folder: String?): File {
        val name = if (folder.isNullOrBlank()) FILE else "auto_download_baseline_$folder.txt"
        return File(context.filesDir, name)
    }

    @Synchronized
    fun get(): Set<String>? {
        val folder = folderProvider()
        if (cachedFolder == folder && cached != null) return cached
        val target = currentFile(folder)
        if (!target.exists() || target.length() == 0L) {
            cachedFolder = folder
            cached = null
            return null
        }
        return runCatching {
            val lines = target.readLines()
            val body = if (lines.firstOrNull() == HEADER_V2) lines.drop(1) else lines
            body.filter { it.isNotBlank() }.toSet()
        }.getOrNull().also {
            cachedFolder = folder
            cached = it
        }
    }

    @Synchronized
    fun set(trackIds: Collection<String>) {
        val folder = folderProvider()
        val ids = trackIds.toSet()
        val target = currentFile(folder)
        runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.${System.nanoTime()}.tmp")
            val payload = buildString {
                append(HEADER_V2).append('\n')
                ids.forEach { append(it).append('\n') }
            }
            FileOutputStream(tmp).use { fos ->
                fos.write(payload.toByteArray(Charsets.UTF_8))
                fos.flush()
                fos.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            }
        }
        cachedFolder = folder
        cached = ids
    }

    @Synchronized
    fun clear() {
        val folder = folderProvider()
        currentFile(folder).delete()
        cachedFolder = folder
        cached = null
    }

    /** Drops the in-memory pointer without deleting another account's baseline file on account switch. */
    @Synchronized
    fun invalidateCache() {
        cachedFolder = UNSET_FOLDER
        cached = null
    }

    /** Deletes the baseline file belonging to [folder] when that account signs out or is removed. */
    @Synchronized
    fun clearForFolder(folder: String?) {
        if (folder.isNullOrBlank()) return
        currentFile(folder).delete()
        if (cachedFolder == folder) {
            cachedFolder = UNSET_FOLDER
            cached = null
        }
    }

    private companion object {
        const val FILE = "auto_download_baseline.txt"
        const val HEADER_V2 = "#v2"
        const val UNSET_FOLDER = "\u0000"
    }
}
