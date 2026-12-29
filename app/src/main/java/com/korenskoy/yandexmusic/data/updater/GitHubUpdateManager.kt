package com.korenskoy.yandexmusic.data.updater

import java.net.URI
import java.net.URISyntaxException
import java.security.NoSuchAlgorithmException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import com.korenskoy.yandexmusic.R
import androidx.core.net.toUri
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import com.korenskoy.yandexmusic.BuildConfig
import com.korenskoy.yandexmusic.data.dto.GitHubReleaseDto
import com.korenskoy.yandexmusic.di.UpdateClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

sealed class ApkInstallPreCheck {
    /** Pin the exact bytes even when an older release has no published digest. */
    internal data class Compatible(
        val file: File,
        val publishedSha256: String?,
        val verifiedSha256: String
    ) : ApkInstallPreCheck()
    data class SignatureMismatch(
        val currentSignatureDigest: String,
        val newSignatureDigest: String
    ) : ApkInstallPreCheck()
    data class CorruptedApk(val reason: String) : ApkInstallPreCheck()
}

sealed class UpdateCheckResult {
    data class UpdateAvailable(
        val versionName: String,
        val title: String,
        val changelog: String,
        val apkDownloadUrl: String,
        val apkSizeBytes: Long,
        /** Expected SHA-256 (hex) of the APK from the GitHub asset digest; null for old releases. */
        val apkSha256: String? = null
    ) : UpdateCheckResult()

    data class UpToDate(val currentVersion: String) : UpdateCheckResult()
    data class Error(val message: String, internal val allowFallback: Boolean = true) : UpdateCheckResult()
}

@Singleton
class GitHubUpdateManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    @param:UpdateClient private val okHttpClient: OkHttpClient
) {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    // GitHub repository endpoint
    private val repoOwner = "KorenskoyR"
    private val repoName = "YandexMusicLite"
    private val releasesApiUrl = "https://api.github.com/repos/$repoOwner/$repoName/releases/latest"

    /** Dedicated no-cache, manual-redirect client so large APKs never evict API http_cache or skip hop checks. */
    private val downloadClient: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .readTimeout(DOWNLOAD_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
    }

    private val _foundUpdate = MutableStateFlow<UpdateCheckResult.UpdateAvailable?>(null)
    /** Pending update discovered in the background (e.g. [UpdateCheckWorker]) waiting for the active UI. */
    val foundUpdate: StateFlow<UpdateCheckResult.UpdateAvailable?> = _foundUpdate.asStateFlow()

    fun publishFoundUpdate(update: UpdateCheckResult.UpdateAvailable?) {
        _foundUpdate.value = update
    }

    fun consumeFoundUpdate(): UpdateCheckResult.UpdateAvailable? = _foundUpdate.value.also { _foundUpdate.value = null }

    /**
     * Checks if a newer release exists on GitHub Releases.
     */
    /**
     * The latest release: GitHub's API first, its release page when the API refuses. The API lets 60 requests an hour
     * from one address, and a mobile operator puts thousands of phones behind one: the check failed, quietly, and the
     * update was never offered (1.15 feedback). The page has no such limit.
     */
    suspend fun checkForUpdates(): UpdateCheckResult = kotlinx.coroutines.coroutineScope {
        val active = AtomicReference<Call?>(null)
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                active.get()?.cancel()
            }
        }
        try {
            val api = checkViaApi(active)
            if (api !is UpdateCheckResult.Error || !api.allowFallback) {
                return@coroutineScope api
            }
            val page = checkViaReleasePage(active)
            if (page is UpdateCheckResult.Error) api else page
        } finally {
            watcher.cancel()
        }
    }

    /** Follow only trusted redirects. A missing or rejected asset must never become an update. */
    private suspend fun assetSize(url: String, active: AtomicReference<Call?>): Long? {
        try {
            executeTrusted(url, 0L, "HEAD", active).use { head ->
                val length = head.header("Content-Length")?.toLongOrNull() ?: 0L
                if (head.code == 200 && length > 0 && !isHtml(head)) return length
                if (head.code in setOf(404, 410)) return null
            }
        } catch (_: IOException) {
            coroutineContext.ensureActive()
        }
        return try {
            executeTrusted(url, 0L, "GET", active, probe = true).use(::probeLength)
        } catch (_: IOException) {
            coroutineContext.ensureActive()
            null
        }
    }

    private fun probeLength(response: Response): Long? {
        if (isHtml(response) || !response.body.source().request(1)) return null
        return when (response.code) {
            206 -> response.header("Content-Range")?.substringAfter("bytes 0-0/", "")
                ?.toLongOrNull()?.takeIf { it > 0 }
            200 -> response.body.contentLength().coerceAtLeast(0)
            else -> null
        }
    }

    private fun isHtml(response: Response): Boolean =
        response.header("Content-Type")?.startsWith("text/html", ignoreCase = true) == true

    private suspend fun checkViaReleasePage(active: AtomicReference<Call?>): UpdateCheckResult = withContext(Dispatchers.IO) {
        try {
            val location = downloadClient.newCall(
                Request.Builder().url("https://github.com/$repoOwner/$repoName/releases/latest").header("User-Agent", "YandexMusicLite-Android").build()
            ).also { active.set(it); coroutineContext.ensureActive() }.execute().use { response ->
                if (response.code !in REDIRECT_CODES) return@use null
                response.header("Location")?.let { response.request.url.resolve(it)?.toString() }
            }
            val tag = tagFromLocation(location) ?: return@withContext UpdateCheckResult.Error(context.getString(R.string.update_err_network))
            val remoteVersion = tag.removePrefix("v").trim()
            val localVersion = BuildConfig.VERSION_NAME.removePrefix("v").trim()
            if (!isVersionNewer(remoteVersion, localVersion)) return@withContext UpdateCheckResult.UpToDate(BuildConfig.VERSION_NAME)
            val root = "https://github.com/$repoOwner/$repoName/releases/download/$tag"
            val asset = assetNames(tag).firstNotNullOfOrNull { name ->
                val url = "$root/$name"
                assetSize(url, active)?.let { url to it }
            } ?: return@withContext UpdateCheckResult.Error(context.getString(R.string.update_err_no_apk, remoteVersion))
            val (apkUrl, size) = asset
            UpdateCheckResult.UpdateAvailable(
                versionName = remoteVersion,
                title = "Yandex Music Lite $tag",
                changelog = context.getString(R.string.update_notes_default),
                apkDownloadUrl = apkUrl,
                apkSizeBytes = size
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "No answer from the release page", e)
            UpdateCheckResult.Error(e.localizedMessage ?: context.getString(R.string.update_err_network))
        }
    }

    private suspend fun checkViaApi(active: AtomicReference<Call?>): UpdateCheckResult = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(releasesApiUrl)
                .header("Accept", "application/vnd.github.v3+json")
                .header("User-Agent", "YandexMusicLite-Android")
                .build()

            val release = okHttpClient.newCall(request).also {
                active.set(it)
                coroutineContext.ensureActive()
            }.execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext UpdateCheckResult.Error("HTTP ${response.code}: ${response.message}")
                }

                val body = response.body.string().ifEmpty { return@withContext UpdateCheckResult.Error(context.getString(R.string.update_err_empty_response)) }
                json.decodeFromString<GitHubReleaseDto>(body)
            }

            val remoteVersion = release.tagName.removePrefix("v").trim()
            val localVersion = BuildConfig.VERSION_NAME.removePrefix("v").trim()

            if (isVersionNewer(remoteVersion, localVersion)) {
                val apkAsset = release.assets.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) }
                    ?: return@withContext UpdateCheckResult.Error(context.getString(R.string.update_err_no_apk, remoteVersion))

                if (!isTrustedDownloadUrl(apkAsset.browserDownloadUrl)) {
                    return@withContext UpdateCheckResult.Error(context.getString(R.string.update_err_not_github), allowFallback = false)
                }
                val parsedDigest = apkAsset.digest?.let { normalizeSha256(it) }
                if (apkAsset.digest != null && parsedDigest == null) {
                    return@withContext UpdateCheckResult.Error(context.getString(R.string.update_err_checksum), allowFallback = false)
                }
                UpdateCheckResult.UpdateAvailable(
                    versionName = remoteVersion,
                    title = release.name ?: "Yandex Music Lite v$remoteVersion",
                    changelog = cleanChangelog(release.body ?: "", context.getString(R.string.update_notes_default)),
                    apkDownloadUrl = apkAsset.browserDownloadUrl,
                    apkSizeBytes = apkAsset.size,
                    apkSha256 = parsedDigest
                )
            } else {
                UpdateCheckResult.UpToDate(BuildConfig.VERSION_NAME)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error checking for updates", e)
            UpdateCheckResult.Error(e.localizedMessage ?: context.getString(R.string.update_err_network))
        }
    }

    /**
     * Cleans up all files in the updates cache folder.
     */
    fun cleanupUpdateFiles(preserveApk: Boolean = false) {
        try {
            val updatesDir = File(context.cacheDir, "updates")
            if (!updatesDir.exists()) return
            updatesDir.listFiles()
                ?.filter { !preserveApk || it.name != APK_NAME }
                ?.forEach(File::delete)
        } catch (e: Exception) {
            Log.e(TAG, "Error cleaning update cache", e)
        }
    }

    /**
     * Checks if the app is allowed to request package installations.
     */
    fun canRequestPackageInstalls(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            // Android 7.1: one switch for all apps, "Неизвестные источники"
            @Suppress("DEPRECATION")
            Settings.Secure.getInt(context.contentResolver, Settings.Secure.INSTALL_NON_MARKET_APPS, 0) == 1
        }

    /**
     * Opens Android system settings for allowing installation of unknown apps for this package,
     * falling back across manufacturer-specific settings screens when the primary screen is missing or blocked.
     */
    fun openInstallPermissionSettings(): Boolean {
        val candidates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            listOf(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri()),
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()),
                Intent(Settings.ACTION_SECURITY_SETTINGS),
                Intent(Settings.ACTION_SETTINGS)
            )
        } else {
            listOf(
                Intent(Settings.ACTION_SECURITY_SETTINGS),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()),
                Intent(Settings.ACTION_SETTINGS)
            )
        }
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val resolved = runCatching { intent.resolveActivity(context.packageManager) != null }.getOrDefault(true)
            if (!resolved) continue
            val launched = runCatching { context.startActivity(intent) }.isSuccess
            if (launched) return true
        }
        Log.e(TAG, "Failed to launch any unknown sources settings fallback")
        return false
    }

    /**
     * Downloads the APK file to the app's cache directory with streaming progress.
     */
    suspend fun downloadApk(
        downloadUrl: String,
        expectedSha256: String?,
        onProgress: (Float) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        if (!isTrustedDownloadUrl(downloadUrl)) {
            return@withContext Result.failure(SecurityException(context.getString(R.string.update_err_not_github)))
        }
        val normalizedSha = expectedSha256?.let(::normalizeSha256)
        if (expectedSha256 != null && normalizedSha == null) {
            return@withContext Result.failure(SecurityException(context.getString(R.string.update_err_checksum)))
        }
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val tempFile = File(updatesDir, TEMP_APK_NAME)
        val metaFile = File(updatesDir, TEMP_META_NAME)
        val targetFile = File(updatesDir, APK_NAME)
        val activeCall = AtomicReference<Call?>(null)
        // The request is blocking: cancelling the job (the window was closed) must cut the active hop too.
        // Register cancellation before execute() can block, even when every IO worker is busy.
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                activeCall.get()?.cancel()
            }
        }
        try {
            val resumeFrom = prepareResumeOffset(downloadUrl, updatesDir, tempFile, metaFile)
            val failure = streamAndVerify(downloadUrl, resumeFrom, tempFile, metaFile, normalizedSha, activeCall, onProgress)
            if (failure != null) return@withContext Result.failure(failure)
            val saveFailure = moveTempToTarget(tempFile, targetFile)
            if (saveFailure != null) return@withContext Result.failure(saveFailure)
            metaFile.delete()
            if (!targetFile.exists() || targetFile.length() == 0L) {
                return@withContext Result.failure(IOException(context.getString(R.string.update_err_apk_empty)))
            }
            Result.success(targetFile)
        } catch (e: CancellationException) {
            tempFile.delete()
            metaFile.delete()
            throw e
        } catch (e: IOException) {
            if (!coroutineContext.isActive || tempFile.length() == 0L) {
                tempFile.delete()
                metaFile.delete()
            }
            coroutineContext.ensureActive()
            Log.e(TAG, "Error downloading APK", e)
            Result.failure(e)
        } catch (e: Exception) {
            tempFile.delete()
            metaFile.delete()
            Log.e(TAG, "Error downloading APK", e)
            Result.failure(e)
        } finally {
            watcher.cancel()
        }
    }

    private fun moveTempToTarget(tempFile: File, targetFile: File): IOException? {
        val moved = tempFile.renameTo(targetFile) || (targetFile.delete() && tempFile.renameTo(targetFile))
        if (moved) return null
        return try {
            tempFile.copyTo(targetFile, overwrite = true)
            tempFile.delete()
            null
        } catch (e: IOException) {
            targetFile.delete()
            IOException(context.getString(R.string.update_err_save), e)
        }
    }

    private fun prepareResumeOffset(downloadUrl: String, updatesDir: File, tempFile: File, metaFile: File): Long {
        val sameUrl = tempFile.isFile && tempFile.length() > 0L &&
            metaFile.isFile && runCatching { metaFile.readText() }.getOrNull() == downloadUrl
        if (sameUrl) return tempFile.length()
        cleanupUpdateFiles()
        updatesDir.mkdirs()
        metaFile.writeText(downloadUrl)
        return 0L
    }

    @Suppress("LongParameterList", "ReturnCount")
    private suspend fun streamAndVerify(
        downloadUrl: String,
        initialResumeFrom: Long,
        tempFile: File,
        metaFile: File,
        expectedSha256: String?,
        activeCall: AtomicReference<Call?>,
        onProgress: (Float) -> Unit
    ): Throwable? {
        var resumeFrom = initialResumeFrom
        var response = executeTrusted(downloadUrl, resumeFrom, "GET", activeCall)
        if (response.code == HTTP_RANGE_NOT_SATISFIABLE && resumeFrom > 0L) {
            response.close()
            tempFile.delete()
            resumeFrom = 0L
            metaFile.writeText(downloadUrl)
            response = executeTrusted(downloadUrl, 0L, "GET", activeCall)
        }
        return response.use { res ->
            if (!res.isSuccessful) {
                if (res.code in 400..499) {
                    tempFile.delete()
                    metaFile.delete()
                }
                return@use IOException(context.getString(R.string.update_err_http, res.code))
            }
            val append = resumeFrom > 0L && res.code == HTTP_PARTIAL_CONTENT
            val resumeOffset = if (append) resumeFrom else 0L
            val contentLength = res.body.contentLength()
            val totalExpected = if (contentLength > 0L) resumeOffset + contentLength else -1L
            val sha256 = MessageDigest.getInstance("SHA-256")
            if (append) feedFileToDigest(tempFile, sha256)
            copyResponseBody(res.body.byteStream(), tempFile, append, resumeOffset, totalExpected, sha256, onProgress)
            val actualLen = tempFile.length()
            if (totalExpected > 0L && actualLen != totalExpected) {
                tempFile.delete()
                metaFile.delete()
                return@use IOException(context.getString(R.string.update_err_incomplete, actualLen, totalExpected))
            }
            val actualSha = sha256.digest().joinToString("") { "%02x".format(it) }
            if (expectedSha256 != null && !actualSha.equals(expectedSha256, ignoreCase = true)) {
                tempFile.delete()
                metaFile.delete()
                return@use SecurityException(context.getString(R.string.update_err_checksum))
            }
            null
        }
    }

    @Suppress("LongParameterList")
    private fun copyResponseBody(
        input: java.io.InputStream,
        tempFile: File,
        append: Boolean,
        resumeOffset: Long,
        totalExpected: Long,
        sha256: MessageDigest,
        onProgress: (Float) -> Unit
    ) {
        input.use { src ->
            BufferedOutputStream(FileOutputStream(tempFile, append), WRITE_BUFFER_BYTES).use { out ->
                pumpBytes(src, out, resumeOffset, totalExpected, sha256, onProgress)
                out.flush()
            }
        }
    }

    @Suppress("LongParameterList")
    private fun pumpBytes(
        src: java.io.InputStream,
        out: BufferedOutputStream,
        resumeOffset: Long,
        totalExpected: Long,
        sha256: MessageDigest,
        onProgress: (Float) -> Unit
    ) {
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var totalRead = resumeOffset
        var lastReported = -1f
        while (true) {
            val bytesRead = src.read(buffer)
            if (bytesRead == -1) break
            out.write(buffer, 0, bytesRead)
            sha256.update(buffer, 0, bytesRead)
            totalRead += bytesRead
            lastReported = reportProgress(totalRead, totalExpected, lastReported, onProgress)
        }
    }

    private fun reportProgress(totalRead: Long, totalExpected: Long, lastReported: Float, onProgress: (Float) -> Unit): Float {
        if (totalExpected <= 0L) return lastReported
        val progress = (totalRead.toFloat() / totalExpected).coerceIn(0f, 1f)
        if (lastReported >= 0f && progress - lastReported < PROGRESS_STEP && progress < 1f) return lastReported
        onProgress(progress)
        return progress
    }

    private suspend fun executeTrusted(
        initialUrl: String,
        rangeFrom: Long,
        method: String,
        activeCall: AtomicReference<Call?>,
        probe: Boolean = false
    ): Response {
        var currentUrl = initialUrl
        var hops = 0
        while (hops <= MAX_REDIRECTS) {
            hops++
            coroutineContext.ensureActive()
            if (!isTrustedDownloadUrl(currentUrl)) {
                throw SecurityException(context.getString(R.string.update_err_not_github))
            }
            val builder = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", "YandexMusicLite-Android")
            if (method == "HEAD") builder.head()
            if (probe) builder.header("Range", "bytes=0-0")
            if (method == "GET" && rangeFrom > 0L) builder.header("Range", "bytes=$rangeFrom-")
            val call = downloadClient.newCall(builder.build())
            activeCall.set(call)
            // Cancellation may have run between the loop's first check and publishing this hop.
            coroutineContext.ensureActive()
            val response = call.execute()
            if (response.code !in REDIRECT_CODES) return response
            val location = response.header("Location")
            response.close()
            val resolved = location?.let { currentUrl.toHttpUrlOrNull()?.resolve(it)?.toString() } ?: break
            currentUrl = resolved
        }
        throw IOException(context.getString(R.string.update_err_network))
    }

    private fun feedFileToDigest(file: File, digest: MessageDigest) {
        file.inputStream().use { input ->
            val buf = ByteArray(READ_BUFFER_BYTES)
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                digest.update(buf, 0, read)
            }
        }
    }

    private fun sha256OfFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        feedFileToDigest(file, digest)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Pre-checks the downloaded APK for corruption and signature compatibility with the installed application.
     */
    fun checkApkCompatibility(apkFile: File, expectedSha256: String? = null): ApkInstallPreCheck {
        if (!apkFile.exists() || apkFile.length() == 0L) {
            return ApkInstallPreCheck.CorruptedApk(context.getString(R.string.update_err_apk_missing))
        }

        return try {
            @Suppress("DEPRECATION")
            val baseFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                PackageManager.GET_SIGNATURES
            }
            val packageArchiveInfo = context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, baseFlags)
                ?: return ApkInstallPreCheck.CorruptedApk(context.getString(R.string.update_err_apk_corrupt))

            if (packageArchiveInfo.packageName != context.packageName) {
                return ApkInstallPreCheck.CorruptedApk(context.getString(R.string.update_err_apk_foreign))
            }

            val currentPackageInfo = context.packageManager.getPackageInfo(context.packageName, baseFlags)
            if (versionCodeOf(packageArchiveInfo) <= versionCodeOf(currentPackageInfo)) {
                return ApkInstallPreCheck.CorruptedApk(context.getString(R.string.update_err_apk_older))
            }

            val actualSha = sha256OfFile(apkFile)
            val publishedSha = normalizeSha256(expectedSha256)
            if (expectedSha256 != null && publishedSha != actualSha) {
                return ApkInstallPreCheck.CorruptedApk(context.getString(R.string.update_err_checksum))
            }
            val verified = ApkInstallPreCheck.Compatible(apkFile, publishedSha, actualSha)
            val currentDigests = installedSignatures(currentPackageInfo)
            val newDigests = archiveSignatures(apkFile, packageArchiveInfo)
            when {
                newDigests.isEmpty() || currentDigests.isEmpty() -> {
                    if (publishedSha != null) {
                        Log.w(TAG, "APK signatures unreadable; SHA-256 verified, deferring to system installer")
                        verified
                    } else {
                        Log.e(TAG, "APK signatures unreadable and no verified SHA-256; refusing install")
                        ApkInstallPreCheck.CorruptedApk(context.getString(R.string.update_err_apk_check))
                    }
                }
                currentDigests.none { it in newDigests } -> ApkInstallPreCheck.SignatureMismatch(
                    currentSignatureDigest = currentDigests.firstOrNull().orEmpty(),
                    newSignatureDigest = newDigests.first()
                )
                else -> verified
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error checking APK compatibility", e)
            // Fail closed: never install what could not be verified
            ApkInstallPreCheck.CorruptedApk(context.getString(R.string.update_err_apk_check))
        }
    }

    @Suppress("DEPRECATION")
    private fun versionCodeOf(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()

    /** Signatures of the installed app, reusing [alreadyLoaded] and falling back to legacy flags only when empty. */
    private fun installedSignatures(alreadyLoaded: PackageInfo): List<String> {
        val loaded = extractSignatures(alreadyLoaded)
        if (loaded.isNotEmpty() || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return loaded
        @Suppress("DEPRECATION")
        return extractSignatures(
            runCatching { context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES) }.getOrNull()
        )
    }

    /** Signatures of a downloaded APK, reusing [alreadyLoaded] and falling back to legacy GET_SIGNATURES only when empty. */
    private fun archiveSignatures(apkFile: File, alreadyLoaded: PackageInfo): List<String> {
        val loaded = extractSignatures(alreadyLoaded)
        if (loaded.isNotEmpty() || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return loaded
        @Suppress("DEPRECATION")
        return extractSignatures(
            runCatching { context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNATURES) }.getOrNull()
        )
    }

    private fun extractSignatures(packageInfo: PackageInfo?): List<String> {
        if (packageInfo == null) return emptyList()
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && packageInfo.signingInfo != null) {
            packageInfo.signingInfo?.apkContentsSigners
                ?: packageInfo.signingInfo?.signingCertificateHistory
        } else {
            @Suppress("DEPRECATION")
            packageInfo.signatures
        }

        return signatures?.mapNotNull { sig ->
            try {
                val md = MessageDigest.getInstance("SHA-256")
                val digest = md.digest(sig.toByteArray())
                digest.joinToString(":") { "%02X".format(it) }
            } catch (e: NoSuchAlgorithmException) {
                Log.w(TAG, "SHA-256 unavailable", e)
                null
            }
        } ?: emptyList()
    }

    /**
     * Shares or saves the downloaded APK using Android system chooser.
     */
    fun shareOrSaveApk(apkFile: File) {
        try {
            val authority = "${context.packageName}.update_provider"
            val contentUri = FileProvider.getUriForFile(context, authority, apkFile)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/vnd.android.package-archive"
                putExtra(Intent.EXTRA_STREAM, contentUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val chooser = Intent.createChooser(shareIntent, context.getString(R.string.update_share_title)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
        } catch (e: Exception) {
            Log.e(TAG, "Error sharing APK file", e)
        }
    }
    /** A single read-only grant follows Android's chosen handler. No package is preselected or granted access here. */
    internal fun installChooser(checked: ApkInstallPreCheck.Compatible): Intent? {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.update_provider", checked.file)
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            clipData = ClipData.newRawUri("APK", uri)
            putExtra(Intent.EXTRA_RETURN_RESULT, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (view.resolveActivity(context.packageManager) == null) return null
        return Intent.createChooser(view, context.getString(R.string.update_manual_open))
    }


    /**
     * Installs the downloaded APK using Android PackageInstaller.
     */
    fun installApk(apkFile: File): Result<Unit> {
        return try {
            if (!apkFile.exists() || apkFile.length() == 0L) {
                return Result.failure(Exception(context.getString(R.string.update_err_apk_missing)))
            }

            // Installing from this app must be allowed (Android 8+: for this app; 7.1: "Неизвестные источники")
            if (!canRequestPackageInstalls()) {
                openInstallPermissionSettings()
                return Result.failure(SecurityException(context.getString(R.string.update_err_allow_install)))
            }

            val authority = "${context.packageName}.update_provider"
            val contentUri = FileProvider.getUriForFile(context, authority, apkFile)

            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
                putExtra(Intent.EXTRA_INSTALLER_PACKAGE_NAME, context.packageName)
            }

            val resInfoList = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.queryIntentActivities(
                    installIntent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.queryIntentActivities(
                    installIntent,
                    PackageManager.MATCH_DEFAULT_ONLY
                )
            }

            for (resolveInfo in resInfoList) {
                val packageName = resolveInfo.activityInfo.packageName
                context.grantUriPermission(
                    packageName,
                    contentUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }

            context.startActivity(installIntent)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Error launching package installer", e)
            Result.failure(e)
        }
    }

    companion object {
        /** The name every release's APK has (release.yml). */
        const val APK_NAME = "YandexMusicLite.apk"
        internal fun assetNames(tag: String) = listOf("YandexMusicLite.$tag.apk", APK_NAME)
        private const val TEMP_APK_NAME = "YandexMusicLite_download.tmp"
        private const val TEMP_META_NAME = "YandexMusicLite_download.meta"
        private const val RELEASE_TAG_PREFIX = "/KorenskoyR/YandexMusicLite/releases/tag/"
        private const val DOWNLOAD_READ_TIMEOUT_SEC = 60L
        private const val MAX_REDIRECTS = 5
        private const val READ_BUFFER_BYTES = 32 * 1024
        private const val WRITE_BUFFER_BYTES = 64 * 1024
        private const val PROGRESS_STEP = 0.01f
        private const val HTTP_PARTIAL_CONTENT = 206
        private const val HTTP_RANGE_NOT_SATISFIABLE = 416
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val TAG_REGEX = Regex("^v?\\d+(?:\\.\\d+){1,3}$")
        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

        /** Normalizes an optional `sha256:`-prefixed digest; returns null if not exactly 64 hex chars. */
        fun normalizeSha256(raw: String?): String? =
            raw?.trim()?.removePrefix("sha256:")?.removePrefix("SHA256:")?.lowercase()
                ?.takeIf { SHA256_REGEX.matches(it) }

        /** The tag in this repository's release tag URL; null for any other host, repo, or malformed tag. */
        fun tagFromLocation(location: String?): String? {
            if (location.isNullOrBlank()) return null
            val uri = try { URI(location) } catch (_: URISyntaxException) { return null }
            val host = uri.host?.lowercase() ?: return null
            if (uri.scheme != "https" || host != "github.com") return null
            val path = uri.path ?: return null
            if (!path.startsWith(RELEASE_TAG_PREFIX)) return null
            return path.removePrefix(RELEASE_TAG_PREFIX).takeIf { TAG_REGEX.matches(it) }
        }

        private const val TAG = "GitHubUpdateManager"
        /** Used without a Context (tests); the app passes the localized string. */
        private const val DEFAULT_NOTES = "•"

        /**
         * Cleans technical noise and links from changelog text for user display.
         */
        fun cleanChangelog(rawBody: String, fallback: String = DEFAULT_NOTES): String {
            if (rawBody.isBlank()) return fallback

            val lines = rawBody.lines()
                .filterNot { it.contains("Full Changelog", ignoreCase = true) }
                .filterNot { it.contains("compare/v", ignoreCase = true) }
                .filterNot { it.contains("github.com", ignoreCase = true) && it.contains("/compare/") }
                .filterNot { it.startsWith("## What's Changed", ignoreCase = true) }
                // The window's own header already names the app and the version
                .filterNot { it.trim().matches(Regex("#{1,6}\\s*Yandex Music Lite\\s+v?[0-9][0-9.]*", RegexOption.IGNORE_CASE)) }
                .map { line ->
                    line.trim().replace(Regex("^#{1,6}\\s*"), "").replace("**", "")
                        .replace(Regex("by @[a-zA-Z0-9_-]+ in https://\\S+"), "")
                        .replace(Regex("\\[(.*?)\\]\\(https://\\S+\\)"), "$1")
                        .replace(Regex("https://github\\.com/\\S+"), "")
                        .replace(Regex("^[*-]\\s*"), "• ")
                        .trim()
                }
                .filter { it.isNotBlank() }

            return if (lines.isEmpty()) {
                fallback
            } else {
                lines.joinToString("\n")
            }
        }

        /**
         * Compares two semantic version strings (e.g. "1.2.0" vs "1.1.1").
         */
        /** Release assets are served from github.com and redirected to GitHub's object storage. */
        fun isTrustedDownloadUrl(url: String): Boolean {
            val uri = try { URI(url) } catch (e: URISyntaxException) { return false }
            val host = uri.host?.lowercase() ?: return false
            return uri.scheme == "https" && (host == "github.com" || host.endsWith(".githubusercontent.com"))
        }

        fun isVersionNewer(remoteVersion: String, localVersion: String): Boolean {
            val rParts = remoteVersion.removePrefix("v").split(".", "-", "_").mapNotNull { it.toIntOrNull() }
            val lParts = localVersion.removePrefix("v").split(".", "-", "_").mapNotNull { it.toIntOrNull() }
            val maxLen = maxOf(rParts.size, lParts.size)

            for (i in 0 until maxLen) {
                val r = rParts.getOrElse(i) { 0 }
                val l = lParts.getOrElse(i) { 0 }
                if (r > l) return true
                if (r < l) return false
            }
            return false
        }
    }
}
