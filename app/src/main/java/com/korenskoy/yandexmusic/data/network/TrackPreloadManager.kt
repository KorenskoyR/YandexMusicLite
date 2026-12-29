package com.korenskoy.yandexmusic.data.network

import com.korenskoy.yandexmusic.data.censor.CensorBypassRepository
import com.korenskoy.yandexmusic.data.player.AdaptiveDelivery
import com.korenskoy.yandexmusic.data.player.CodecPolicy
import com.korenskoy.yandexmusic.data.player.SoundQuality
import com.korenskoy.yandexmusic.data.player.StreamTarget
import com.korenskoy.yandexmusic.data.player.streamTarget
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import okhttp3.OkHttpClient
import okhttp3.Request

@Singleton
class TrackPreloadManager(
    private val api: YandexMusicApi,
    private val downloadManager: TrackDownloadManager,
    private val okHttpClient: OkHttpClient,
    private val authRepository: com.korenskoy.yandexmusic.domain.repository.AuthRepository,
    private val soundMode: com.korenskoy.yandexmusic.data.player.SoundMode,
    private val isOnline: () -> Boolean = { true },
    private val censorBypass: CensorBypassRepository? = null
) {
    @Inject
    constructor(
        api: YandexMusicApi,
        downloadManager: TrackDownloadManager,
        okHttpClient: OkHttpClient,
        authRepository: com.korenskoy.yandexmusic.domain.repository.AuthRepository,
        soundMode: com.korenskoy.yandexmusic.data.player.SoundMode,
        networkMonitor: NetworkMonitor,
        censorBypass: CensorBypassRepository
    ) : this(api, downloadManager, okHttpClient, authRepository, soundMode, { networkMonitor.isConnectedFlow.value }, censorBypass)
    internal val delivery = AdaptiveDelivery()
    internal fun targetNow() = streamTarget(soundMode.quality.value, delivery.level.value)
    private suspend fun target() = streamTarget(soundMode.selectedQuality(), delivery.level.value)

    /** Publish the link, its mirrors and their actual quality atomically, even on a late response. */
    private data class CachedTrackUrl(
        val url: String,
        val fetchedAtMs: Long,
        val policy: CodecPolicy,
        val target: StreamTarget,
        val quality: StreamQuality?,
        val urls: List<String>
    )

    /**
     * A playable link and what it is. [bestMp3] is the best MP3 offered: what a file downloaded before 1.6
     * holds, as those always took the best MP3. [encrawKey] is the AES-CTR decryption key for lossless streams.
     */
    data class ResolvedStream(
        val url: String,
        val quality: StreamQuality,
        val bestMp3: StreamQuality? = null,
        val encrawKey: String? = null,
        val fallbackUrls: List<String> = emptyList()
    )

    companion object {
        const val URL_TTL_MS = 45 * 60 * 1000L // 45 минут
        private const val MAX_URL_QUALITIES = 200
        private const val MAX_META_ENTRIES = 500
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val preloadSemaphore = Semaphore(2)
    private val resolvedUrls = ConcurrentHashMap<String, CachedTrackUrl>()
    private val excludedStreams = ConcurrentHashMap<String, CodecPolicy>()
    private data class RequestKey(val trackId: String, val policy: CodecPolicy, val target: StreamTarget, val allowBypass: Boolean)
    private val inFlightRequests = ConcurrentHashMap<RequestKey, Deferred<String?>>()
    private val brokenLocalCopyIds = ConcurrentHashMap.newKeySet<String>()
    private val urlQualitiesLock = Any()
    private val urlQualities = object : LinkedHashMap<String, StreamQuality>(MAX_URL_QUALITIES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, StreamQuality>?): Boolean =
            size > MAX_URL_QUALITIES
    }
    @Volatile
    private var stickyLosslessStrategyName: String? = null
    @Volatile
    private var stickyHqStrategyName: String? = null

    data class StreamQuality(val codec: String, val bitrateKbps: Int, val original: Boolean = false) {
        val isLossless: Boolean get() = codec.startsWith("flac", ignoreCase = true)
    }
    private val qualities = ConcurrentHashMap<String, StreamQuality>()

    fun qualityOf(trackId: String): StreamQuality? = qualities[trackId]

    /** Returns exact quality associated with [url] (preventing 192k fallback URLs from being tagged as FLAC). */
    fun qualityForUrl(url: String, trackId: String? = null): StreamQuality? {
        val exact = synchronized(urlQualitiesLock) {
            urlQualities[url] ?: urlQualities[url.substringBefore("#encraw_key=")]
        }
        return exact ?: trackId?.let { qualities[it] }
    }

    // Redirects often end at an unregistered CDN address. A preload for the same ID
    // may already have changed the track-wide fallback while this request was in flight.
    internal fun qualityForResponse(original: String, resolved: String?, trackId: String): StreamQuality? {
        resolved?.let { qualityForUrl(it) }?.let { return it }
        // A preferred mirror can be opened directly, without fetchOrAwait. Never use an unrelated
        // track-wide quality (for example a previous FLAC) for this version.
        if (CensorBypassRepository.isBypassUrl(original)) return originalQuality
        return qualityForUrl(original, trackId)
    }

    internal fun rememberQuality(trackId: String?, urls: List<String>, quality: StreamQuality, updateTrackMap: Boolean = true) {
        synchronized(urlQualitiesLock) {
            for (u in urls) {
                urlQualities[u] = quality
                val clean = u.substringBefore("#encraw_key=")
                if (clean != u) urlQualities[clean] = quality
            }
        }
        if (updateTrackMap && trackId != null) {
            putBounded(qualities, trackId, quality)
        }
    }

    private fun <V> putBounded(map: ConcurrentHashMap<String, V>, key: String, value: V) {
        if (map.size >= MAX_META_ENTRIES && !map.containsKey(key)) map.clear()
        map[key] = value
    }

    /** Every variant the server offered for a track ("AAC 192 · MP3 192 · …"), for the player's quality details. */
    private val offered = ConcurrentHashMap<String, String>()
    fun offeredOf(trackId: String): String? = offered[trackId]

    /** Diagnostic failure reason for Lossless if fallback occurred. */
    private val lastLosslessError = ConcurrentHashMap<String, String>()

    /** A cached result or a delayed response must still respect the current content preference. */
    private fun permittedUrl(url: String): Boolean =
        censorBypass?.enabled?.value == true || !CensorBypassRepository.isBypassUrl(url)

    fun noCompatibleStream(trackId: String): Boolean = excludedStreams[trackId] == soundMode.codecs.value

    suspend fun allowsDownload(quality: StreamQuality): Boolean = soundMode.selectedCodecs().allows(quality.codec)

    /** Re-check a capture already in progress, without blocking Media3's loader thread. */
    fun allowsDownloadNow(quality: StreamQuality): Boolean = soundMode.codecs.value.allows(quality.codec)

    private fun permittedChoice(trackId: String, url: String, policy: CodecPolicy): Boolean {
        if (url.isBlank() || !permittedUrl(url)) return false
        if (trackId.startsWith("radio_") || CensorBypassRepository.isBypassUrl(url)) return true
        val known = qualityForUrl(url) ?: resolvedUrls[trackId]?.takeIf { url in it.urls }?.quality
        if (known != null) return policy.allows(known.codec)
        // A remote URL whose exact metadata was evicted must be re-resolved under an active filter.
        return (!policy.excludeAac && !policy.excludeFlac) || !url.startsWith("http", ignoreCase = true)
    }

    internal fun playbackUrl(trackId: String, chosen: String): String? =
        chosen.takeIf { permittedChoice(trackId, it, soundMode.codecs.value) } ?: getResolvedUrl(trackId)

    suspend fun selectedPlaybackUrl(trackId: String, chosen: String): String? {
        val policy = soundMode.selectedCodecs()
        return chosen.takeIf { permittedChoice(trackId, it, policy) } ?: cachedFor(trackId, policy, target())?.url
    }

    private fun cachedFor(trackId: String, policy: CodecPolicy, mode: StreamTarget): CachedTrackUrl? {
        val cached = resolvedUrls[trackId] ?: return null
        if (cached.target != mode || cached.policy != policy) return null
        if (System.currentTimeMillis() - cached.fetchedAtMs > URL_TTL_MS) {
            resolvedUrls.remove(trackId, cached)
            return null
        }
        return cached.takeIf { permittedChoice(trackId, it.url, policy) }
    }

    fun getResolvedUrl(trackId: String): String? = cachedFor(trackId, soundMode.codecs.value, targetNow())?.url

    /** Peeks the next unused CDN mirror URL without mutating [resolvedUrls]. */
    fun peekNextMirrorUrl(trackId: String, triedUrls: Set<String>): String? {
        val cached = cachedFor(trackId, soundMode.codecs.value, targetNow()) ?: return null
        return cached.urls.firstOrNull { it !in triedUrls && permittedUrl(it) }
    }

    /** Marks [url] as the active resolved URL for [trackId] preserving its cached TTL/mode. */
    fun selectMirrorUrl(trackId: String, url: String) {
        val policy = soundMode.codecs.value
        if (!permittedChoice(trackId, url, policy)) return
        val cached = resolvedUrls[trackId]
        if (cached != null) {
            if (cached.policy == policy && url in cached.urls) {
                resolvedUrls.replace(trackId, cached, cached.copy(url = url))
            }
        } else {
            val fresh = CachedTrackUrl(url, System.currentTimeMillis(), policy, targetNow(), qualityForUrl(url), listOf(url))
            resolvedUrls.putIfAbsent(trackId, fresh)
        }
    }

    /** Returns the next unused CDN mirror URL from previously resolved [streamUrls], or null if exhausted. */
    fun nextMirrorUrl(trackId: String, triedUrls: Set<String>): String? =
        peekNextMirrorUrl(trackId, triedUrls)?.also { selectMirrorUrl(trackId, it) }

    /** Resolves a track stream for Unified Read-Through / Reserve caching in user's chosen quality (incl. FLAC). */
    suspend fun resolveForCache(trackId: String, track: TrackDetailsDto? = null): ResolvedStream? {
        val policy = soundMode.selectedCodecs()
        val mode = target()
        val cached = cachedFor(trackId, policy, mode)
        val hasBypass = mode == StreamTarget.BEST && censorBypass?.nextPreferredFallbackUrl(track ?: TrackDetailsDto(id = kotlinx.serialization.json.JsonPrimitive(trackId)), emptySet()) != null
        if (cached?.quality != null && !hasBypass && allowsDownload(cached.quality)) {
            val url = cached.url
            val encKey = url.substringAfter("#encraw_key=", "").ifEmpty { null }
            val mirrors = cached.urls.filter { it != url && permittedUrl(it) }
            return ResolvedStream(url, cached.quality, null, encKey, mirrors)
        }
        return resolveForDownload(trackId, track)
    }

    internal suspend fun compressedForReserve(trackId: String): ResolvedStream? {
        if (soundMode.selectedQuality() != SoundQuality.AUTO) return null
        return try {
            ordinary(trackId, soundMode.selectedCodecs(), ceiling = 320)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /** Quality degradation step: attempts HQ 320 kbps MP3 via get-file-info when FLAC stream fails or stalls. */
    suspend fun resolveHqFallback(trackId: String): ResolvedStream? = withContext(Dispatchers.IO) {
        val mode = target()
        if (mode != StreamTarget.HIGH && mode != StreamTarget.BEST) return@withContext null
        val policy = soundMode.selectedCodecs()
        val stream = tryResolveHq(trackId, policy) ?: return@withContext null
        cacheStream(trackId, stream, policy, mode)
    }

    /**
     * The best stream for keeping offline, ignoring any copy already downloaded.
     * Prefers uncensored original versions when [censorBypass] is enabled and holds a match.
     * Null when the track has no playable stream or the network failed.
     */
    suspend fun resolveForDownload(
        trackId: String,
        track: TrackDetailsDto? = null,
        allowBypass: Boolean = true,
        onTemporaryFailure: () -> Unit = {}
    ): ResolvedStream? = withContext(Dispatchers.IO) {
        fun failed(error: Exception, temporary: Boolean): ResolvedStream? {
            if (temporary) onTemporaryFailure()
            Log.w("TrackPreloadManager", "Download resolution failed: ${error.javaClass.simpleName}")
            return null
        }

        try {
            resolveTarget(trackId, track, target(), soundMode.selectedCodecs(), allowBypass)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: java.io.IOException) {
            failed(e, temporary = true)
        } catch (e: retrofit2.HttpException) {
            failed(e, temporary = retryableDownloadStatus(e.code()))
        } catch (e: Exception) {
            failed(e, temporary = false)
        }
    }

    /**
     * The ordinary stream the service offers this app, for the road reserve: full tracks only (without a
     * subscription there are just previews, so null), and only what download-info lists.
     */
    suspend fun resolveOrdinaryStream(trackId: String, track: TrackDetailsDto? = null): ResolvedStream? = withContext(Dispatchers.IO) {
        try {
            val minimum = target() == StreamTarget.MINIMUM
            if (!minimum) bypassStream(trackId, track)?.let { return@withContext it }
            ordinary(trackId, soundMode.selectedCodecs(), ceiling = if (minimum) 0 else Int.MAX_VALUE)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("TrackPreloadManager", "No ordinary stream for $trackId", e)
            null
        }
    }

    private val originalQuality = StreamQuality("mp3", 320, original = true)

    private fun bypassStream(trackId: String, track: TrackDetailsDto?): ResolvedStream? {
        val repo = censorBypass ?: return null
        val urls = if (track != null) repo.resolveUrls(track) else listOfNotNull(repo.audioUrlFor(trackId))
        val primary = urls.firstOrNull() ?: return null
        val quality = originalQuality
        rememberQuality(trackId, urls, quality, updateTrackMap = false)
        return ResolvedStream(
            url = primary,
            quality = quality,
            fallbackUrls = urls.drop(1)
        )
    }

    /**
     * A light ordinary stream for an uneven link: the best full-track variant not heavier than [maxKbps], else
     * the lightest one. Nothing is cached here: once the link is steady the chosen quality comes back.
     */
    suspend fun resolveLightStream(trackId: String, maxKbps: Int): ResolvedStream? = withContext(Dispatchers.IO) {
        try {
            val ceiling = if (target() == StreamTarget.MINIMUM) 0 else maxKbps
            ordinary(trackId, soundMode.selectedCodecs(), ceiling)?.also {
                rememberQuality(null, listOf(it.url), it.quality, updateTrackMap = false)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("TrackPreloadManager", "No light stream for $trackId", e)
            null
        }
    }

    /** A failed alternative is inconclusive, even when ordinary metadata lists only excluded versions. */
    internal class CatalogueAttempt(val target: StreamTarget, val playback: Boolean) {
        private var temporaryFailure: Exception? = null

        fun failed(error: Exception) {
            if (error is java.io.IOException || error is retrofit2.HttpException && retryableDownloadStatus(error.code())) {
                temporaryFailure = error
            }
        }

        fun requireComplete(online: Boolean) {
            temporaryFailure?.let { throw it }
            if (!online) throw java.io.IOException("No connection while checking alternative formats")
        }
    }

    private suspend fun resolveTarget(
        id: String, track: TrackDetailsDto?, target: StreamTarget, policy: CodecPolicy,
        allowBypass: Boolean, playback: Boolean = false
    ): ResolvedStream? {
        val attempt = CatalogueAttempt(target, playback)
        if (playback) excludedStreams.remove(id, policy)
        val stream = when (target) {
            StreamTarget.MINIMUM -> ordinary(id, policy, 0, attempt)
            StreamTarget.BALANCED -> ordinary(id, policy, 192, attempt)
            StreamTarget.HIGH -> (if (!policy.excludeFlac) tryResolveHq(id, policy, attempt) else null)
                ?: ordinary(id, policy, 320, attempt)
            StreamTarget.BEST -> (if (allowBypass) bypassStream(id, track) else null)
                ?: (if (!policy.excludeFlac) tryResolveLossless(id, policy, attempt) ?: tryResolveHq(id, policy, attempt) else null)
                ?: ordinary(id, policy, Int.MAX_VALUE, attempt)
        }
        return stream?.takeIf { permittedUrl(it.url) && allowsDownload(it.quality) }
    }

    /** A reserve/light request cannot override the main track's availability or silently fetch a heavier version. */
    private suspend fun ordinary(
        trackId: String, policy: CodecPolicy, ceiling: Int, attempt: CatalogueAttempt? = null
    ): ResolvedStream? {
        val offeredList = api.getTrackDownloadInfo(trackId).result.orEmpty()
        if (policy != soundMode.selectedCodecs()) return null
        val variants = StreamVariants.full(offeredList, policy, ceiling, compressedOnly = attempt == null)
        if (attempt != null) {
            val losslessTried = attempt.target == StreamTarget.BEST && !policy.excludeFlac
            val description = describeOffer(trackId, StreamVariants.describe(offeredList), losslessTried)
            putBounded(offered, trackId, description)
            if (variants.isEmpty() && StreamVariants.excludedOnly(offeredList, policy)) {
                return remainingFormats(trackId, policy, attempt)
            }
        }
        val bestMp3 = offeredList.filter { !it.preview && it.codec.equals("mp3", ignoreCase = true) }
            .maxByOrNull { it.bitrateInKbps }?.let { StreamQuality(it.codec, it.bitrateInKbps) }
        for (variant in variants) {
            if (policy != soundMode.selectedCodecs()) return null
            val codec = variant.codec.trim().lowercase()
            val url = resolveXmlToStreamUrl(variant.downloadInfoUrl, codec) ?: continue
            val quality = StreamQuality(codec, variant.bitrateInKbps)
            if (!allowsDownload(quality)) return null
            return ResolvedStream(url, quality, bestMp3)
        }
        return null
    }

    /** Only a confirmed codec conflict warrants trying an unqueried catalogue quality. Never loop. */
    private suspend fun remainingFormats(trackId: String, policy: CodecPolicy, attempt: CatalogueAttempt): ResolvedStream? {
        val target = attempt.target
        val triedHq = !policy.excludeFlac && (target == StreamTarget.BEST || target == StreamTarget.HIGH)
        val connected = isOnline()
        if (connected && !triedHq) tryResolveHq(trackId, policy, attempt)?.let { return it }
        if (connected && !policy.excludeFlac && target != StreamTarget.BEST) {
            tryResolveLossless(trackId, policy, attempt)?.let { return it }
        }
        attempt.requireComplete(connected && isOnline())
        if (attempt.playback && soundMode.selectedCodecs() == policy) putBounded(excludedStreams, trackId, policy)
        return null
    }

    /** Marks a downloaded copy that failed to open/decode as unusable for this session so online playback takes over. */
    fun markLocalCopyBroken(trackId: String) { brokenLocalCopyIds.add(trackId) }

    fun clearBrokenLocalCopy(trackId: String) { brokenLocalCopyIds.remove(trackId) }

    fun incompatibleCopy(trackId: String): Boolean =
        !soundMode.codecs.value.allowsLocal(downloadManager.downloadedQuality(trackId)?.codec)

    fun playableCopy(trackId: String): java.io.File? =
        downloadManager.getLocalTrackFile(trackId)?.takeUnless { trackId in brokenLocalCopyIds || incompatibleCopy(trackId) }

    /** The downloaded copy to play, as the player opens it: a file, or a document on a flash drive. */
    fun playableUri(trackId: String): String? =
        downloadManager.localTrackUri(trackId)?.takeUnless { trackId in brokenLocalCopyIds || incompatibleCopy(trackId) }

    suspend fun selectedPlayableUri(trackId: String): String? {
        if (trackId.startsWith("local_") || trackId.startsWith("radio_")) return null
        // A path may be visible before the startup scan has read its codec sidecar.
        // Joining the shared scan is cancellable and never cancels it for the next Play.
        downloadManager.awaitInitialScan()
        if (trackId in brokenLocalCopyIds) return null
        val uri = withContext(Dispatchers.IO) { downloadManager.localTrackUri(trackId) } ?: return null
        return uri.takeIf { soundMode.selectedCodecs().allowsLocal(downloadManager.downloadedQuality(trackId)?.codec) }
    }

    /** Recheck a delayed local hand-off. A separate reserve file can have another format. */
    internal suspend fun acceptsLocalLocation(trackId: String, uri: String): Boolean {
        if (soundMode.selectedCodecs().allowsLocal(downloadManager.downloadedQuality(trackId)?.codec)) return true
        if (uri.startsWith("content:")) return false
        return withContext(Dispatchers.IO) { downloadManager.localTrackUri(trackId) != uri }
    }

    /** Main-thread friendly [playableCopy]: answers from memory. */
    fun hasPlayableCopy(trackId: String): Boolean {
        if (!downloadManager.isKnownDownloaded(trackId)) {
            brokenLocalCopyIds.remove(trackId)
            return false
        }
        return trackId !in brokenLocalCopyIds && !incompatibleCopy(trackId)
    }

    private fun describeOffer(trackId: String, baseDesc: String, losslessTried: Boolean): String {
        val losslessErr = if (losslessTried) lastLosslessError[trackId] else null
        return if (!losslessErr.isNullOrBlank()) {
            val userFriendly = when {
                losslessErr.contains("превью", ignoreCase = true) -> "нужен Яндекс Плюс (превью)"
                losslessErr.contains("not-allowed", ignoreCase = true) || losslessErr.contains("no-rights", ignoreCase = true) -> {
                    if (authRepository.getActiveAccount()?.hasPlus != true) {
                        "нужен Яндекс Плюс"
                    } else {
                        "нет FLAC для этого трека"
                    }
                }
                losslessErr.contains("bad-signature", ignoreCase = true) -> "ошибка подписи"
                losslessErr.contains("403") -> {
                    if (authRepository.getActiveAccount()?.hasPlus != true) {
                        "нужен Яндекс Плюс (403)"
                    } else {
                        "доступ ограничен (403)"
                    }
                }
                else -> losslessErr
            }
            "$baseDesc (Lossless: $userFriendly)"
        } else {
            baseDesc
        }
    }

    private fun extractServerError(body: String?): String? {
        if (body.isNullOrBlank()) return null
        if (body.contains("not-allowed", ignoreCase = true)) return "not-allowed"
        if (body.contains("bad-signature", ignoreCase = true)) return "bad-signature"
        if (body.contains("no-rights", ignoreCase = true)) return "no-rights"
        val messageRegex = """"message"\s*:\s*"([^"]+)"""".toRegex()
        val match = messageRegex.find(body)
        if (match != null) {
            val msg = match.groupValues[1]
            if (msg.isNotBlank()) return msg
        }
        val nameRegex = """"name"\s*:\s*"([^"]+)"""".toRegex()
        val nameMatch = nameRegex.find(body)
        if (nameMatch != null) {
            val name = nameMatch.groupValues[1]
            if (name.isNotBlank()) return name
        }
        return null
    }

    private fun forgetLosslessStrategy(name: String) {
        if (stickyLosslessStrategyName == name) stickyLosslessStrategyName = null
    }

    private fun forgetHqStrategy(name: String) {
        if (stickyHqStrategyName == name) stickyHqStrategyName = null
    }

    private suspend fun tryResolveLossless(trackId: String, policy: CodecPolicy, attempt: CatalogueAttempt): ResolvedStream? {
        if (policy.excludeFlac) return null
        val numericId = LosslessSigner.parseNumericTrackId(trackId) ?: run {
            lastLosslessError[trackId] = "некорректный ID"
            return null
        }
        val idString = numericId.toString()
        var finalError: String? = null

        val sticky = stickyLosslessStrategyName
        val orderedStrategies = if (sticky != null) {
            LosslessSigner.LOSSLESS_STRATEGIES.sortedByDescending { it.name == sticky }
        } else {
            LosslessSigner.LOSSLESS_STRATEGIES
        }

        for (strategy in orderedStrategies) {
            if (strategy.key.isBlank()) continue
            val codecs = StreamVariants.requestCodecs(strategy.codecs, policy)
            if (codecs.isEmpty()) continue
            if (policy != soundMode.selectedCodecs()) return null
            try {
                val sign = LosslessSigner.signFileInfo(
                    numericTrackId = numericId,
                    quality = "lossless",
                    codecs = codecs,
                    transport = strategy.transport,
                    key = strategy.key
                )
                val response = api.getFileInfo(
                    clientHeader = strategy.clientHeader,
                    userAgent = strategy.userAgent,
                    trackId = idString,
                    quality = "lossless",
                    codecs = codecs,
                    transports = strategy.transport,
                    ts = sign.ts,
                    sign = sign.sign
                )
                val downloadInfo = response.activeDownloadInfo
                if (policy != soundMode.selectedCodecs()) return null
                if (downloadInfo == null || downloadInfo.streamUrls.isEmpty()) {
                    forgetLosslessStrategy(strategy.name)
                    finalError = response.failureReason ?: "нет аудиопотока"
                    Log.w("TrackPreloadManager", "get-file-info (${strategy.name}) returned no stream for $trackId: $finalError")
                    continue
                }
                if (downloadInfo.isPreview) {
                    finalError = "требуется Яндекс Плюс (сервер выдал превью)"
                    Log.w("TrackPreloadManager", "get-file-info (${strategy.name}) returned preview for $trackId")
                    continue
                }
                // A server downgrade to AAC/MP3 is not a successful lossless choice.
                val codec = downloadInfo.codec?.trim()?.lowercase().orEmpty()
                if (!downloadInfo.isLossless || !policy.allows(codec)) {
                    finalError = "нет FLAC (сервер предложил $codec)"
                    continue
                }

                val encrawKey = downloadInfo.key
                val allPlayableUrls = if (!encrawKey.isNullOrBlank() && strategy.transport == "encraw") {
                    downloadInfo.streamUrls.map { mirror -> "$mirror#encraw_key=$encrawKey" }
                } else downloadInfo.streamUrls
                val quality = StreamQuality(codec, downloadInfo.bitrate?.takeIf { it > 0 } ?: 1411)
                stickyLosslessStrategyName = strategy.name
                val label = "FLAC Lossless"
                putBounded(offered, trackId, label)
                lastLosslessError.remove(trackId)
                Log.i("TrackPreloadManager", "Track $trackId resolved via get-file-info (${strategy.name}): $label (${allPlayableUrls.size} CDN mirrors)")
                return ResolvedStream(allPlayableUrls.first(), quality, null, encrawKey, allPlayableUrls.drop(1))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                attempt.failed(e)
                forgetLosslessStrategy(strategy.name)
                val httpErrorBody = (e as? retrofit2.HttpException)?.response()?.errorBody()?.string()
                val parsed = extractServerError(httpErrorBody)
                finalError = parsed ?: e.message ?: e.javaClass.simpleName
                Log.w("TrackPreloadManager", "get-file-info (${strategy.name}) failed for $trackId: $finalError")
            }
        }

        putBounded(lastLosslessError, trackId, finalError ?: "нет FLAC для этого трека")
        return null
    }

    private suspend fun tryResolveHq(trackId: String, policy: CodecPolicy, attempt: CatalogueAttempt? = null): ResolvedStream? {
        val numericId = LosslessSigner.parseNumericTrackId(trackId) ?: return null
        val idString = numericId.toString()

        val stickyHq = stickyHqStrategyName
        val orderedHq = if (stickyHq != null) {
            LosslessSigner.HQ_STRATEGIES.sortedByDescending { it.name == stickyHq }
        } else {
            LosslessSigner.HQ_STRATEGIES
        }

        for (strategy in orderedHq) {
            // A transport can finish with IOException after playback was cancelled.
            currentCoroutineContext().ensureActive()
            if (strategy.key.isBlank()) continue
            val codecs = StreamVariants.requestCodecs(strategy.codecs, policy)
            if (codecs.isEmpty()) continue
            if (policy != soundMode.selectedCodecs()) return null
            try {
                val sign = LosslessSigner.signFileInfo(
                    numericTrackId = numericId,
                    quality = "hq",
                    codecs = codecs,
                    transport = strategy.transport,
                    key = strategy.key
                )
                val response = api.getFileInfo(
                    clientHeader = strategy.clientHeader,
                    userAgent = strategy.userAgent,
                    trackId = idString,
                    quality = "hq",
                    codecs = codecs,
                    transports = strategy.transport,
                    ts = sign.ts,
                    sign = sign.sign
                )
                val downloadInfo = response.activeDownloadInfo
                if (policy != soundMode.selectedCodecs()) return null
                if (downloadInfo == null || downloadInfo.streamUrls.isEmpty() || downloadInfo.isPreview) {
                    forgetHqStrategy(strategy.name)
                    continue
                }
                val allUrls = downloadInfo.streamUrls
                val quality = StreamVariants.hqQuality(downloadInfo.codec, downloadInfo.bitrate, policy) ?: continue
                stickyHqStrategyName = strategy.name
                val label = "${quality.codec.uppercase()} ${quality.bitrateKbps}"
                putBounded(offered, trackId, label)
                Log.i("TrackPreloadManager", "Track $trackId resolved via get-file-info HQ (${strategy.name}): $label")
                val bestMp3 = quality.takeIf { it.codec == "mp3" }
                return ResolvedStream(allUrls.first(), quality, bestMp3, null, allUrls.drop(1))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                attempt?.failed(e)
                forgetHqStrategy(strategy.name)
                Log.w("TrackPreloadManager", "get-file-info HQ (${strategy.name}) failed for $trackId: ${e.message}")
            }
        }
        return null
    }

    private suspend fun cacheStream(
        trackId: String, stream: ResolvedStream, policy: CodecPolicy, mode: StreamTarget
    ): ResolvedStream? {
        currentCoroutineContext().ensureActive()
        if (soundMode.selectedCodecs() != policy || !policy.allows(stream.quality.codec) || !permittedUrl(stream.url)) return null
        val urls = listOf(stream.url) + stream.fallbackUrls
        rememberQuality(trackId, urls, stream.quality)
        excludedStreams.remove(trackId, policy)
        putBounded(resolvedUrls, trackId, CachedTrackUrl(stream.url, System.currentTimeMillis(), policy, mode, stream.quality, urls))
        return stream
    }

    /** For tests: a stream that needs no account. */
    @androidx.annotation.VisibleForTesting
    internal fun seedForTest(trackId: String, url: String, quality: StreamQuality) {
        resolvedUrls[trackId] = CachedTrackUrl(url, System.currentTimeMillis(), soundMode.codecs.value, targetNow(), quality, listOf(url))
        rememberQuality(trackId, listOf(url), quality)
    }

    fun evictUrl(trackId: String) {
        resolvedUrls.remove(trackId)
        inFlightRequests.keys.filter { it.trackId == trackId }
            .forEach { inFlightRequests.remove(it)?.cancel() }
    }

    fun preloadTracks(trackIds: List<String>) {
        scope.launch {
            trackIds.distinct().map { trackId ->
                async {
                    preloadSemaphore.withPermit {
                        fetchOrAwait(trackId)
                    }
                }
            }.awaitAll()
        }
    }

    suspend fun preloadSingleTrackPriority(trackId: String): String? {
        return fetchOrAwait(trackId)
    }

    suspend fun getOrFetchUrl(trackId: String, allowBypass: Boolean = true): String? = fetchOrAwait(trackId, allowBypass)

    /** Playback can use a copy that arrived during the initial scan. HTTP link renewal cannot. */
    internal suspend fun playbackLocation(trackId: String, allowBypass: Boolean): String? =
        fetchOrAwait(trackId, allowBypass, includeLocal = true)

    private suspend fun fetchOrAwait(
        trackId: String, allowBypass: Boolean = true, includeLocal: Boolean = false
    ): String? {
        if (trackId.startsWith("radio_") || trackId.startsWith("local_")) return null
        selectedPlayableUri(trackId)?.let { return if (includeLocal) it else null }
        val policy = soundMode.selectedCodecs()
        if (!policy.allowsLocal(downloadManager.downloadedQuality(trackId)?.codec) && !isOnline()) return null
        val mode = target()
        // Reuse any valid cached URL within TTL (including <=192 kbps) while sound mode matches.
        cachedFor(trackId, policy, mode)?.url
            ?.takeIf { allowBypass || !CensorBypassRepository.isBypassUrl(it) }
            ?.let { return it }

        val allowOriginal = allowBypass && censorBypass?.enabled?.value == true
        val requestKey = RequestKey(trackId, policy, mode, allowOriginal)
        val deferred = inFlightRequests.computeIfAbsent(requestKey) {
            // A lookup in the local index may finish immediately. Publish the job before
            // launching it so a completed request can never remain in this map.
            scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    val stream = resolveTarget(trackId, null, mode, policy, allowOriginal, playback = true) ?: return@async null
                    cacheStream(trackId, stream, policy, mode)?.url
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("TrackPreloadManager", "Error resolving URL for track $trackId", e)
                    null
                }
            }
        }
        deferred.invokeOnCompletion { inFlightRequests.remove(requestKey, deferred) }
        return try {
            deferred.await()?.takeIf { policy == soundMode.selectedCodecs() && permittedUrl(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("TrackPreloadManager", "Awaiting URL for track $trackId failed", e)
            null
        }
    }

    fun clearCache() {
        resolvedUrls.clear()
        excludedStreams.clear()
        brokenLocalCopyIds.clear()
        qualities.clear()
        offered.clear()
        lastLosslessError.clear()
        synchronized(urlQualitiesLock) { urlQualities.clear() }
        inFlightRequests.values.forEach { it.cancel() }
        inFlightRequests.clear()
    }

    private suspend fun resolveXmlToStreamUrl(infoUrl: String, codec: String): String? = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder().url(infoUrl).build()
            val xmlData = okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val xmlResponse = response.body.string().ifEmpty { return@use null }
                DownloadInfoParser.parseXml(xmlResponse)
            }
            if (xmlData != null) {
                return@withContext Md5Helper.generateStreamUrl(
                    xmlData.host,
                    xmlData.path,
                    xmlData.ts,
                    xmlData.s,
                    codec
                )
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("TrackPreloadManager", "Download metadata failed: ${e.javaClass.simpleName}")
            null
        }
    }
}
