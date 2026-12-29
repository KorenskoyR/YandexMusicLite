package com.korenskoy.yandexmusic.data.download

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.StatFs
import androidx.core.graphics.scale
import coil3.disk.DiskCache
import com.korenskoy.yandexmusic.data.local.LocalArtProvider
import com.korenskoy.yandexmusic.utils.CoverSize
import com.korenskoy.yandexmusic.utils.toCoverUrl
import okio.Path.Companion.toOkioPath
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** One bounded JPEG per profile and artwork, independent of the audio medium and of Coil's disposable cache. */
internal class OfflineCoverStore(
    context: Context,
    owner: String,
    private val enoughSpace: (File) -> Boolean = { StatFs(it.absolutePath).availableBytes > MIN_FREE_BYTES }
) {
    private val directory = File(context.noBackupFilesDir, ROOT).resolve(owner.also { require(it.matches(KEY)) })
    private val generation = synchronized(commit) { profiles.getOrPut(directory) { Any() } }

    fun present(cover: OfflineCover) = directory.resolve(cover.key).length() in 1L..MAX_JPEG_BYTES.toLong()

    fun save(cover: OfflineCover, bytes: ByteArray, stillOwned: () -> Boolean): Boolean {
        if (bytes.size !in 1..MAX_INPUT || !stillOwned()) return false
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) return false
        if (!enoughSpace(directory)) return false
        val jpeg = encode(bytes) ?: return false
        return try {
            val part = File.createTempFile(pendingPrefix, ".tmp", directory)
            try {
                FileOutputStream(part).use { it.write(jpeg); it.fd.sync() }
                synchronized(commit) {
                    profiles[directory] === generation && stillOwned() && part.renameTo(directory.resolve(cover.key))
                }
            } finally {
                part.delete()
            }
        } catch (_: IOException) {
            false
        }
    }

    /** Existing 1.17.7 stores have a separate key per size. Try the largest usable one first. */
    fun copyFrom(cache: DiskCache, cover: OfflineCover, stillOwned: () -> Boolean): Boolean {
        val urls = CoverSize.entries.reversed().mapNotNull { cover.template.toCoverUrl(it) }
        for (url in urls + cover.template.replace("%%", "orig")) {
            val bytes = readSnapshot(cache, url)
            if (bytes != null && save(cover, bytes, stillOwned)) return true
        }
        return false
    }

    private fun readSnapshot(cache: DiskCache, url: String): ByteArray? = try {
        cache.openSnapshot(url)?.use { snapshot ->
            val file = snapshot.data.toFile()
            if (file.length() in 1L..MAX_INPUT.toLong()) file.readBytes() else null
        }
    } catch (_: IOException) {
        null
    }

    /** Never infer removal from a missing card or USB document. Retention uses the account's metadata. */
    fun retain(keys: Set<String>) = synchronized(commit) {
        if (profiles[directory] !== generation) return@synchronized
        var changed = false
        for (file in directory.listFiles().orEmpty()) {
            if (file.name.startsWith("pending-") && !file.name.startsWith(pendingPrefix)) file.delete()
            if (file.name.matches(KEY) && file.name !in keys && file.delete()) changed = true
        }
        if (changed) OfflineArtworkMode.changed()
    }

    fun clear() = synchronized(commit) {
        profiles.remove(directory)
        directory.deleteRecursively()
        OfflineArtworkMode.changed()
    }

    companion object {
        const val MAX_INPUT = 4 * 1024 * 1024
        private const val MAX_JPEG_BYTES = 256 * 1024
        private const val MIN_FREE_BYTES = 16L * 1024 * 1024
        private const val ROOT = "download_artwork"
        private const val STAGING = "pending_coil_"
        private val KEY = Regex("[a-f0-9]{64}")
        private val commit = Any()
        private val profiles = mutableMapOf<File, Any>()
        private val pendingPrefix = "pending-${System.nanoTime()}-"

        /** Synchronous rename on upgrade. Opening the old index and decoding are deferred until after injection. */
        fun stageUpgrade(context: Context) {
            val live = context.cacheDir.resolve("covers")
            if (!live.isDirectory) return
            val staged = context.noBackupFilesDir.resolve("$STAGING${System.nanoTime()}")
            live.renameTo(staged)
        }

        /** Retired caches have no active writers. Leave an interrupted import for the next process start. */
        suspend fun importStaged(context: Context, consume: suspend (DiskCache) -> Unit) {
            val retired = context.noBackupFilesDir.listFiles { file -> file.name.startsWith(STAGING) && file.isDirectory }
            for (dir in retired.orEmpty()) {
                val cache = DiskCache.Builder().directory(dir.toOkioPath()).maxSizeBytes(150L * 1024 * 1024).build()
                try {
                    consume(cache)
                } finally {
                    cache.shutdown()
                }
                dir.deleteRecursively()
            }
        }

        fun resolve(context: Context, uri: Uri): File? {
            if (uri.scheme != "content" || uri.authority != LocalArtProvider.AUTHORITY) return null
            if (uri.query != null || uri.fragment != null) return null
            val parts = uri.pathSegments
            if (parts.size != 4 || parts[0] != "download" || parts[3].toLongOrNull() == null) return null
            if (parts[1] != OfflineArtworkMode.owner || !parts[2].matches(KEY)) return null
            val file = context.noBackupFilesDir.resolve(ROOT).resolve(parts[1]).resolve(parts[2])
            return file.takeIf { it.isFile && it.length() in 1L..MAX_JPEG_BYTES.toLong() }
        }

        /** Decode and re-encode so malformed files and EXIF metadata never reach notifications or Android Auto. */
        private fun encode(bytes: ByteArray): ByteArray? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth !in 1..8192 || bounds.outHeight !in 1..8192) return null
            var image: Bitmap? = null
            return try {
                val size = maxOf(bounds.outWidth, bounds.outHeight)
                val options = BitmapFactory.Options().apply {
                    inSampleSize = 1
                    while (size / inSampleSize >= 2 * CoverSize.Large.px) inSampleSize *= 2
                }
                val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
                image = decoded
                compress(decoded)
            } catch (_: OutOfMemoryError) {
                null
            } finally {
                image?.recycle()
            }
        }

        private fun compress(decoded: Bitmap): ByteArray? {
            for (limit in listOf(CoverSize.Large.px, 600, CoverSize.Medium.px)) {
                val scale = minOf(1f, limit.toFloat() / maxOf(decoded.width, decoded.height))
                val bitmap = if (scale == 1f) decoded else decoded.scale(
                    (decoded.width * scale).toInt().coerceAtLeast(1),
                    (decoded.height * scale).toInt().coerceAtLeast(1),
                    filter = true
                )
                try {
                    val bytes = ByteArrayOutputStream()
                    if (bitmap.compress(Bitmap.CompressFormat.JPEG, 86, bytes) && bytes.size() in 1..MAX_JPEG_BYTES) {
                        return bytes.toByteArray()
                    }
                } finally {
                    if (bitmap !== decoded) bitmap.recycle()
                }
            }
            return null
        }
    }
}
