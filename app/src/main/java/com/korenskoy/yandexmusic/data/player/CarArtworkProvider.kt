package com.korenskoy.yandexmusic.data.player

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.korenskoy.yandexmusic.BuildConfig
import com.korenskoy.yandexmusic.utils.CoverSize
import com.korenskoy.yandexmusic.utils.cover
import com.korenskoy.yandexmusic.utils.toOfflineCoverUri
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileNotFoundException
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Handles are opaque. The request URI never supplies a filename, a source URI, a server or credentials. */
internal class CarArtworkLease private constructor(
    private val context: Context,
    private val valid: () -> Boolean
) {
    private val key = UUID.randomUUID().toString()
    private val base = Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(key).build()
    private val urls = LinkedHashMap<String, String>(64, 0.75f, true)
    private val names = mutableMapOf<String, String>()
    @Volatile private var closed = false

    @Synchronized
    fun alias(url: String, localOnly: Boolean = false): Uri? {
        if (closed || !CarArtworkRule.publicCover(url)) return null
        // Validate the public catalogue URL before replacing it with a private, profile-bound reference.
        val source = if (localOnly) url.toOfflineCoverUri() ?: return null else url
        val handle = names[source] ?: UUID.randomUUID().toString().also { names[source] = it }
        urls[handle] = source
        if (urls.size > MAX_KEYS) urls.remove(urls.keys.first())?.let(names::remove)
        return base.buildUpon().appendPath(handle).build()
    }

    @Synchronized
    private fun resolve(handle: String): String? =
        if (closed || !valid()) null else urls[handle]

    fun current(): Boolean = !closed && valid()

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        names.clear()
        urls.clear()
        leases.remove(key)
        runCatching { context.revokeUriPermission(base, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    companion object {
        private val AUTHORITY = BuildConfig.APPLICATION_ID + ".carart"
        private const val MAX_KEYS = 1_024
        private val leases = ConcurrentHashMap<String, WeakReference<CarArtworkLease>>()

        fun create(context: Context, packageName: String, valid: () -> Boolean): CarArtworkLease? {
            val lease = CarArtworkLease(context, valid)
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            return try {
                context.grantUriPermission(packageName, lease.base, flags)
                leases.entries.removeIf { it.value.get() == null }
                leases[lease.key] = WeakReference(lease)
                lease
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        fun resolve(uri: Uri): String? {
            if (uri.scheme != "content" || uri.authority != AUTHORITY) return null
            if (uri.query != null || uri.fragment != null) return null
            val parts = uri.pathSegments
            if (parts.size != 2) return null
            return leases[parts[0]]?.get()?.resolve(parts[1])
        }
    }
}

/** Only publicly served music covers. Local art, user avatars and personal playlist artwork stay private. */
internal object CarArtworkRule {
    private val allowed = Regex("https://avatars\\.yandex\\.net/get-music-content/[0-9]+/[a-zA-Z0-9_.-]+/400x400")
    fun publicCover(url: String): Boolean = url.length <= 512 && ".." !in url && allowed.matches(url)

    fun canExposeDirectly(url: String, offline: Boolean, station: Boolean): Boolean =
        !offline && (publicCover(url) || (station && url.startsWith("https://")))
}

/** The manifest keeps this provider private. A connected, trusted browser receives only its own read grant. */
class CarArtworkProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val app = context?.applicationContext ?: throw FileNotFoundException()
        if (mode != "r" || CarArtworkLease.resolve(uri) == null) throw FileNotFoundException()
        // Coil shares its cache with the app. A slow or disconnected host must not hold up the media thread.
        return openPipeHelper(uri, "image/jpeg", null, Unit) { pipe, requested, _, _, _ ->
            ParcelFileDescriptor.AutoCloseOutputStream(pipe).use { output ->
                val url = CarArtworkLease.resolve(requested) ?: return@use
                runCatching {
                    val request = ImageRequest.Builder(app).cover(url, CoverSize.Medium).allowHardware(false).build()
                    val image = runBlocking {
                        withTimeoutOrNull(5_000L) { SingletonImageLoader.get(app).execute(request) as? SuccessResult }
                    }?.image ?: return@runCatching
                    if (CarArtworkLease.resolve(requested) == url) image.toBitmap().compress(Bitmap.CompressFormat.JPEG, 90, output)
                }
            }
        }
    }

    override fun getType(uri: Uri): String? = "image/jpeg".takeIf { CarArtworkLease.resolve(uri) != null }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
}
