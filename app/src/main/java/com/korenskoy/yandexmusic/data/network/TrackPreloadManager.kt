package com.korenskoy.yandexmusic.data.network

import com.korenskoy.yandexmusic.data.censor.CensorBypassRepository
import com.korenskoy.yandexmusic.data.player.AdaptiveDelivery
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

    private data class CachedTrackUrl(val url: String, val fetchedAtMs: Long, val compatibleMode: Boolean = false, val target: StreamTarget = StreamTarget.BEST)
    private data class CachedMirrors(val urls: List<String>, val fetchedAtMs: Long)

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
    private val resolvedMirrors = ConcurrentHashMap<String, CachedMirrors>()
    private data class RequestKey(val trackId: String, val compatible: Boolean, val target: StreamTarget, val allowBypass: Boolean)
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

    internal fun playbackUrl(trackId: String, chosen: String): String? =
        chosen.takeIf { it.isNotBlank() && permittedUrl(it) } ?: getResolvedUrl(trackId)

    fun getResolvedUrl(trackId: String): String? {
        val cached = resolvedUrls[trackId] ?: return null
        if (cached.target != targetNow() || cached.compatibleMode != soundMode.compatible.value) return null
        if (System.currentTimeMillis() - cached.fetchedAtMs > URL_TTL_MS) {
            resolvedUrls.remove(trackId)
            resolvedMirrors.remove(trackId)
            return null
        }
        return cached.url.takeIf(::permittedUrl)
    }

    /** Peeks the next unused CDN mirror URL without mutating [resolvedUrls]. */
    fun peekNextMirrorUrl(trackId: String, triedUrls: Set<String>): String? {
        val cached = resolvedMirrors[trackId] ?: return null
        if (System.currentTimeMillis() - cached.fetchedAtMs > URL_TTL_MS) {
            resolvedMirrors.remove(trackId)
            return null
        }
        return cached.urls.firstOrNull { it !in triedUrls && permittedUrl(it) }
    }

    /** Marks [url] as the active resolved URL for [trackId] preserving its cached TTL/mode. */
    fun selectMirrorUrl(trackId: String, url: String) {
        if (!permittedUrl(url)) return
        val cached = resolvedMirrors[trackId]
        val fetchedAt = cached?.fetchedAtMs ?: System.currentTimeMillis()
        val compatible = resolvedUrls[trackId]?.compatibleMode ?: soundMode.compatible.value
        resolvedUrls[trackId] = CachedTrackUrl(url, fetchedAt, compatible, resolvedUrls[trackId]?.target ?: targetNow())
    }

    /** Returns the next unused CDN mirror URL from previously resolved [streamUrls], or null if exhausted. */
    fun nextMirrorUrl(trackId: String, triedUrls: Set<String>): String? =
        peekNextMirrorUrl(trackId, triedUrls)?.also { selectMirrorUrl(trackId, it) }

    /** Resolves a track stream for Unified Read-Through / Reserve caching in user's chosen quality (incl. FLAC). */
    suspend fun resolveForCache(trackId: String, track: TrackDetailsDto? = null): ResolvedStream? {
        val compatible = soundMode.isCompatible()
        val cached = resolvedUrls[trackId]
        val mode = target()
        val hasBypass = mode == StreamTarget.BEST && censorBypass?.nextPreferredFallbackUrl(track ?: TrackDetailsDto(id = kotlinx.serialization.json.JsonPrimitive(trackId)), emptySet()) != null
        val matchesMode = cached != null && cached.compatibleMode == compatible && cached.target == mode
        if (matchesMode && !hasBypass) {
            val url = getResolvedUrl(trackId)
            val quality = url?.let { qualityForUrl(it, trackId) }
            if (url != null && quality != null) {
                val encKey = url.substringAfter("#encraw_key=", "").ifEmpty { null }
                val mirrors = resolvedMirrors[trackId]?.urls?.filter { it != url && permittedUrl(it) }.orEmpty()
                return ResolvedStream(url, quality, null, encKey, mirrors)
            }
        }
        return resolveForDownload(trackId, track)
    }

    internal suspend fun compressedForReserve(trackId: String): ResolvedStream? {
        if (soundMode.selectedQuality() != SoundQuality.AUTO) return null
        return try {
            resolveCompatible(trackId, ceiling = 320)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /** Quality degradation step: attempts HQ 320 kbps MP3 via get-file-info when FLAC stream fails or stalls. */
    suspend fun resolveHqFallback(trackId: String): ResolvedStream? = withContext(Dispatchers.IO) {
        if (target() !in listOf(StreamTarget.HIGH, StreamTarget.BEST)) return@withContext null
        val stream = tryResolveHq(trackId) ?: return@withContext null
        val now = System.currentTimeMillis()
        val allUrls = listOf(stream.url) + stream.fallbackUrls
        resolvedUrls[trackId] = CachedTrackUrl(stream.url, now, soundMode.compatible.value, targetNow())
        resolvedMirrors[trackId] = CachedMirrors(allUrls, now)
        rememberQuality(trackId, allUrls, stream.quality)
        stream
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
            resolveTarget(trackId, track, target(), soundMode.isCompatible(), allowBypass)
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
            if (target() == StreamTarget.MINIMUM) return@withContext resolveCompatible(trackId, economy = true)
            bypassStream(trackId, track)?.let { return@withContext it }
            val offered = api.getTrackDownloadInfo(trackId).result.orEmpty()
            StreamVariants.ranked(offered).filter { !it.preview }.firstNotNullOfOrNull { variant ->
                resolveXmlToStreamUrl(variant.downloadInfoUrl, variant.codec)?.let { url ->
                    ResolvedStream(url, StreamQuality(variant.codec, variant.bitrateInKbps))
                }
            }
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
            if (target() == StreamTarget.MINIMUM) return@withContext resolveCompatible(trackId, economy = true)
            // Only the codecs this app plays, as for any other stream
            val full = StreamVariants.economical(api.getTrackDownloadInfo(trackId).result.orEmpty())
            val order = full.filter { it.bitrateInKbps <= maxKbps }.sortedByDescending { it.bitrateInKbps } +
                full.filter { it.bitrateInKbps > maxKbps }.sortedBy { it.bitrateInKbps }
            order.firstNotNullOfOrNull { variant ->
                resolveXmlToStreamUrl(variant.downloadInfoUrl, variant.codec)?.let { url ->
                    val q = StreamQuality(variant.codec, variant.bitrateInKbps)
                    rememberQuality(null, listOf(url), q, updateTrackMap = false)
                    ResolvedStream(url, q)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("TrackPreloadManager", "No light stream for $trackId", e)
            null
        }
    }

    private suspend fun resolveTarget(
        id: String, track: TrackDetailsDto?, target: StreamTarget, compatible: Boolean, allowBypass: Boolean
    ): ResolvedStream? = when (target) {
        StreamTarget.MINIMUM -> resolveCompatible(id, economy = true)
        StreamTarget.BALANCED -> resolveCompatible(id, ceiling = 192)
        StreamTarget.HIGH -> if (compatible) resolveCompatible(id, ceiling = 320)
            else tryResolveHq(id) ?: resolveCompatible(id, ceiling = 320)
        StreamTarget.BEST -> (if (allowBypass) bypassStream(id, track) else null)
            ?: if (compatible) resolveCompatible(id) else resolveBest(id)
    }

    /** Do not mistake a short preview for a full track. */
    private suspend fun resolveCompatible(trackId: String, economy: Boolean = false, ceiling: Int = Int.MAX_VALUE): ResolvedStream? {
        val offeredList = api.getTrackDownloadInfo(trackId).result.orEmpty()
        putBounded(offered, trackId, StreamVariants.describe(offeredList))
        val bestMp3 = offeredList.filter { !it.preview && it.codec.equals("mp3", ignoreCase = true) }
            .maxByOrNull { it.bitrateInKbps }?.let { StreamQuality(it.codec, it.bitrateInKbps) }
        val variants = if (economy) StreamVariants.economical(offeredList) else StreamVariants.balanced(offeredList, ceiling)
        return variants.firstNotNullOfOrNull { variant ->
            resolveXmlToStreamUrl(variant.downloadInfoUrl, variant.codec)?.let { url ->
                ResolvedStream(url, StreamQuality(variant.codec, variant.bitrateInKbps), bestMp3)
            }
        }
    }

    /** Marks a downloaded copy that failed to open/decode as unusable for this session so online playback takes over. */
    fun markLocalCopyBroken(trackId: String) { brokenLocalCopyIds.add(trackId) }

    fun clearBrokenLocalCopy(trackId: String) { brokenLocalCopyIds.remove(trackId) }

    /** The downloaded file to play. In compatible sound a FLAC file does not count: on this device it would be silent. */
    fun playableCopy(trackId: String): java.io.File? =
        downloadManager.getLocalTrackFile(trackId)?.takeUnless { trackId in brokenLocalCopyIds || isSilentCopy(trackId) }

    /** The downloaded copy to play, as the player opens it: a file, or a document on a flash drive. */
    fun playableUri(trackId: String): String? =
        downloadManager.localTrackUri(trackId)?.takeUnless { trackId in brokenLocalCopyIds || isSilentCopy(trackId) }

    /** Main-thread friendly [playableCopy]: answers from memory. */
    fun hasPlayableCopy(trackId: String): Boolean {
        if (!downloadManager.isKnownDownloaded(trackId)) {
            brokenLocalCopyIds.remove(trackId)
            return false
        }
        return trackId !in brokenLocalCopyIds && !isSilentCopy(trackId)
    }

    private fun isSilentCopy(trackId: String): Boolean {
        if (!soundMode.compatible.value) return false
        if (downloadManager.downloadedQuality(trackId)?.isLossless != true) return false
        // In offline mode, play the already downloaded copy instead of trying to stream online.
        if (!isOnline()) return false
        return true
    }

    /** Tries the offered variants from the best down until one gives a link. */
    private suspend fun resolveBest(trackId: String): ResolvedStream? {
        // STEP 1: Attempt to get true Lossless (FLAC)
        val losslessStream = tryResolveLossless(trackId)
        if (losslessStream != null) return losslessStream

        // STEP 2: If FLAC is unavailable for this track, attempt to get HQ 320 kbps MP3 via get-file-info
        val hqStream = tryResolveHq(trackId)
        if (hqStream != null) return hqStream

        val offeredList = api.getTrackDownloadInfo(trackId).result.orEmpty()
        val baseDesc = StreamVariants.describe(offeredList)
        val losslessErr = lastLosslessError[trackId]
        val desc = if (!losslessErr.isNullOrBlank()) {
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
        putBounded(offered, trackId, desc)
        Log.i("TrackPreloadManager", "Track $trackId offered: $desc")
        val bestMp3 = offeredList.filter { !it.preview && it.codec.equals("mp3", ignoreCase = true) }
            .maxByOrNull { it.bitrateInKbps }?.let { StreamQuality(it.codec, it.bitrateInKbps) }
        for (variant in StreamVariants.balanced(offeredList, Int.MAX_VALUE)) {
            val url = resolveXmlToStreamUrl(variant.downloadInfoUrl, variant.codec) ?: continue
            return ResolvedStream(url, StreamQuality(variant.codec, variant.bitrateInKbps), bestMp3)
        }
        return null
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

    private suspend fun tryResolveLossless(trackId: String): ResolvedStream? {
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
            try {
                val sign = LosslessSigner.signFileInfo(
                    numericTrackId = numericId,
                    quality = "lossless",
                    codecs = strategy.codecs,
                    transport = strategy.transport,
                    key = strategy.key
                )
                val response = api.getFileInfo(
                    clientHeader = strategy.clientHeader,
                    userAgent = strategy.userAgent,
                    trackId = idString,
                    quality = "lossless",
                    codecs = strategy.codecs,
                    transports = strategy.transport,
                    ts = sign.ts,
                    sign = sign.sign
                )
                val downloadInfo = response.activeDownloadInfo
                if (downloadInfo != null && downloadInfo.streamUrls.isNotEmpty()) {
                    if (downloadInfo.isPreview) {
                        finalError = "требуется Яндекс Плюс (сервер выдал превью)"
                        Log.w("TrackPreloadManager", "get-file-info (${strategy.name}) returned preview for $trackId")
                        continue
                    }

                    val codec = downloadInfo.codec?.lowercase() ?: ""
                    // CRITICAL: Strict validation! Only accept if the stream is ACTUALLY Lossless FLAC!
                    // If the server ignored 'lossless' and downgraded to aac-mp4 or mp3, do NOT stop here!
                    if (!codec.startsWith("flac")) {
                        Log.w("TrackPreloadManager", "get-file-info (${strategy.name}) returned non-lossless codec ($codec) for $trackId, continuing...")
                        finalError = "нет FLAC (сервер предложил $codec)"
                        continue
                    }

                    val encrawKey = downloadInfo.key
                    val allPlayableUrls = downloadInfo.streamUrls.map { mirror ->
                        if (!encrawKey.isNullOrBlank() && strategy.transport == "encraw") {
                            "$mirror#encraw_key=$encrawKey"
                        } else mirror
                    }
                    val playableUrl = allPlayableUrls.first()
                    val fallbackUrls = allPlayableUrls.drop(1)
                    val quality = StreamQuality(codec, downloadInfo.bitrate?.takeIf { it > 0 } ?: 1411)

                    stickyLosslessStrategyName = strategy.name
                    val label = "FLAC Lossless"
                    putBounded(offered, trackId, label)
                    lastLosslessError.remove(trackId)
                    Log.i("TrackPreloadManager", "Track $trackId resolved via get-file-info (${strategy.name}): $label (${allPlayableUrls.size} CDN mirrors)")
                    return ResolvedStream(playableUrl, quality, null, encrawKey, fallbackUrls)
                } else {
                    if (stickyLosslessStrategyName == strategy.name) stickyLosslessStrategyName = null
                    val err = response.failureReason ?: "нет аудиопотока"
                    finalError = err
                    Log.w("TrackPreloadManager", "get-file-info (${strategy.name}) returned no stream for $trackId: $err")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (stickyLosslessStrategyName == strategy.name) stickyLosslessStrategyName = null
                val httpErrorBody = (e as? retrofit2.HttpException)?.response()?.errorBody()?.string()
                val parsed = extractServerError(httpErrorBody)
                finalError = parsed ?: e.message ?: e.javaClass.simpleName
                Log.w("TrackPreloadManager", "get-file-info (${strategy.name}) failed for $trackId: $finalError")
            }
        }

        putBounded(lastLosslessError, trackId, finalError ?: "нет FLAC для этого трека")
        return null
    }

    private suspend fun tryResolveHq(trackId: String): ResolvedStream? {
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
            try {
                val sign = LosslessSigner.signFileInfo(
                    numericTrackId = numericId,
                    quality = "hq",
                    codecs = strategy.codecs,
                    transport = strategy.transport,
                    key = strategy.key
                )
                val response = api.getFileInfo(
                    clientHeader = strategy.clientHeader,
                    userAgent = strategy.userAgent,
                    trackId = idString,
                    quality = "hq",
                    codecs = strategy.codecs,
                    transports = strategy.transport,
                    ts = sign.ts,
                    sign = sign.sign
                )
                val downloadInfo = response.activeDownloadInfo
                if (downloadInfo != null && downloadInfo.streamUrls.isNotEmpty() && !downloadInfo.isPreview) {
                    val allUrls = downloadInfo.streamUrls
                    val directUrl = allUrls.first()
                    val fallbackUrls = allUrls.drop(1)
                    val codec = downloadInfo.codec?.lowercase() ?: "mp3"
                    val bitrate = downloadInfo.bitrate?.takeIf { it > 0 } ?: 320
                    val quality = StreamQuality(codec, bitrate)

                    // Only take if it's high quality (>= 256 / 320 kbps)
                    if (bitrate < 256) {
                        Log.w("TrackPreloadManager", "HQ strategy ${strategy.name} returned low bitrate $bitrate for $trackId")
                        continue
                    }

                    stickyHqStrategyName = strategy.name
                    val label = "${quality.codec.uppercase()} ${quality.bitrateKbps}"
                    offered[trackId] = label
                    Log.i("TrackPreloadManager", "Track $trackId resolved via get-file-info HQ (${strategy.name}): $label")
                    return ResolvedStream(directUrl, quality, quality, null, fallbackUrls)
                } else if (stickyHqStrategyName == strategy.name) {
                    stickyHqStrategyName = null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (stickyHqStrategyName == strategy.name) stickyHqStrategyName = null
                Log.w("TrackPreloadManager", "get-file-info HQ (${strategy.name}) failed for $trackId: ${e.message}")
            }
        }
        return null
    }

    /** For tests: a stream that needs no account. */
    @androidx.annotation.VisibleForTesting
    internal fun seedForTest(trackId: String, url: String, quality: StreamQuality) {
        resolvedUrls[trackId] = CachedTrackUrl(url, System.currentTimeMillis(), soundMode.compatible.value, targetNow())
        rememberQuality(trackId, listOf(url), quality)
    }

    fun evictUrl(trackId: String) {
        resolvedUrls.remove(trackId)
        resolvedMirrors.remove(trackId)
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

    private suspend fun fetchOrAwait(trackId: String, allowBypass: Boolean = true): String? {
        if (trackId.startsWith("radio_")) return null
        if (playableUri(trackId) != null) return null
        val compatible = soundMode.isCompatible()
        val mode = target()
        // Reuse any valid cached URL within TTL (including <=192 kbps) while sound mode matches.
        resolvedUrls[trackId]?.takeIf { it.compatibleMode == compatible && it.target == mode }
            ?.let { getResolvedUrl(trackId) }
            ?.takeIf { allowBypass || !CensorBypassRepository.isBypassUrl(it) }
            ?.let { return it }

        val allowOriginal = allowBypass && censorBypass?.enabled?.value == true
        val requestKey = RequestKey(trackId, compatible, mode, allowOriginal)
        val deferred = inFlightRequests.computeIfAbsent(requestKey) {
            // A lookup in the local index may finish immediately. Publish the job before
            // launching it so a completed request can never remain in this map.
            scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    val stream = resolveTarget(trackId, null, mode, compatible, allowOriginal) ?: return@async null
                    if (!permittedUrl(stream.url)) return@async null
                    val now = System.currentTimeMillis()
                    val allUrls = listOf(stream.url) + stream.fallbackUrls
                    resolvedUrls[trackId] = CachedTrackUrl(stream.url, now, compatible, mode)
                    resolvedMirrors[trackId] = CachedMirrors(allUrls, now)
                    rememberQuality(trackId, allUrls, stream.quality)
                    stream.url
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
            deferred.await()?.takeIf(::permittedUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("TrackPreloadManager", "Awaiting URL for track $trackId failed", e)
            null
        }
    }

    fun clearCache() {
        resolvedUrls.clear()
        resolvedMirrors.clear()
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
