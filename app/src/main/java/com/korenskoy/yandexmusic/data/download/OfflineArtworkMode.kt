package com.korenskoy.yandexmusic.data.download

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import coil3.intercept.Interceptor
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageResult
import com.korenskoy.yandexmusic.data.local.LocalArtProvider
import com.korenskoy.yandexmusic.utils.toOfflineCoverUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okio.ByteString.Companion.encodeUtf8
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The queue outlives the screen. The library and its car overlay may both be on screen during a transition. */
internal object OfflineArtworkMode {
    private val blocked = MutableStateFlow(false)
    val restricted = blocked.asStateFlow()
    val localOnly get() = blocked.value
    var displayLocal by mutableStateOf(false)
        private set
    private var queue = false
    private var pages = 0

    @Volatile private var account: () -> String? = { null }
    @Volatile private var previous: Pair<String, String>? = null
    val owner: String? get() {
        val uid = account() ?: return null
        return previous?.takeIf { it.first == uid }?.second ?: profile(uid).also { previous = uid to it }
    }

    // Only the affected image requests read this state. A completed offline import can replace a placeholder.
    var revision by mutableLongStateOf(0L)
        private set

    fun bind(activeUid: () -> String?) {
        account = activeUid
        previous = null
    }

    fun profile(uid: String) = uid.encodeUtf8().sha256().hex()

    @Synchronized fun changed() { revision++ }

    @Synchronized
    fun setQueue(active: Boolean) {
        queue = active
        update()
    }

    @Synchronized
    fun enterPage() {
        pages++
        update()
    }

    @Synchronized
    fun leavePage() {
        if (pages > 0) pages--
        update()
    }

    private fun update() {
        val now = queue || pages > 0
        if (blocked.value == now) return
        blocked.value = now
        displayLocal = now
        if (now && images.isInitialized()) images.value.dispatcher.cancelAll()
    }

    // Dedicated, unauthenticated image client, separate from the music API and every playback connection.
    // Recheck at execution time in case the user opened Downloads while a Coil request was queued.
    private val images = lazy {
        OkHttpClient.Builder().addInterceptor { chain ->
            if (localOnly) throw IOException("Offline artwork only")
            chain.proceed(chain.request())
        }.build()
    }
    fun imageClient() = images.value
    val repairClient by lazy {
        imageClient().newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}

/** Templates and all three rendered sizes identify the same cover. Never persist URLs or accept arbitrary hosts. */
internal class OfflineCover private constructor(val template: String) {
    val key = template.encodeUtf8().sha256().hex()

    fun uri(owner: String) = "content://${LocalArtProvider.AUTHORITY}/download/$owner/$key/${OfflineArtworkMode.revision}"

    companion object {
        private val accepted = Regex(
            """https://avatars(?:\.mds)?\.yandex\.(?:net|ru)/get-music-[a-zA-Z0-9_-]+/(?:[a-zA-Z0-9_.~-]+/)+(?:%%|\d{1,4}x\d{1,4}|orig)"""
        )

        fun from(raw: String?): OfflineCover? {
            if (raw.isNullOrBlank() || raw.length > 1024 || ".." in raw) return null
            val url = if (raw.startsWith("avatars.")) "https://$raw" else raw
            if (!accepted.matches(url)) return null
            return OfflineCover(url.substringBeforeLast('/') + "/%%")
        }
    }
}

/** Includes raw .data(url) requests used by widgets, tints, sharing and the blurred player background. */
internal object OfflineCoverInterceptor : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val source = when (val data = request.data) {
            is String -> data
            is Uri, is coil3.Uri -> data.toString()
            else -> return chain.proceed()
        }
        fun missing() = ErrorResult(null, request, FileNotFoundException("No offline artwork"))
        val direct = source.startsWith("content://${LocalArtProvider.AUTHORITY}/download/")
        if (!direct && !source.startsWith("https://", true) && !source.startsWith("http://", true)) return chain.proceed()
        val owner = OfflineArtworkMode.owner
        val local = source.toOfflineCoverUri()
        if (local == null) return if (OfflineArtworkMode.localOnly) missing() else chain.proceed()
        // Check the account before Coil can return a cached image and again after an asynchronous decode.
        if (owner == null || !local.startsWith("content://${LocalArtProvider.AUTHORITY}/download/$owner/")) return missing()
        if (!OfflineArtworkMode.localOnly) {
            val available = withContext(Dispatchers.IO) { OfflineCoverStore.resolve(request.context, local.toUri()) != null }
            if (!available && !direct && !OfflineArtworkMode.localOnly) return chain.proceed()
        }
        val offline = request.newBuilder()
            .data(local)
            .apply { if (!direct) memoryCacheKey("$local|${chain.size}") }
            .diskCachePolicy(CachePolicy.DISABLED)
            .networkCachePolicy(CachePolicy.DISABLED)
            .build()
        val result = chain.withRequest(offline).proceed()
        return if (OfflineArtworkMode.owner == owner) result else missing()
    }
}
