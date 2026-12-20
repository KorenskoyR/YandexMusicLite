package com.korenskoy.yandexmusic.data.updater

import java.net.URI
import java.net.URISyntaxException

/** Independent release channel for the AMOLED fork. The upstream project remains credited elsewhere. */
internal object GitHubReleaseSource {
    const val REPOSITORY = "djmustdie-png/YandexMusicLite"
    const val PROJECT_URL = "https://github.com/$REPOSITORY"
    const val LATEST_URL = "$PROJECT_URL/releases/latest"
    const val API_URL = "https://api.github.com/repos/$REPOSITORY/releases/latest"
    const val CHANNEL_ID = "djmustdie_png_yandexmusiclite"
    const val APK_NAME = "YandexMusicLite.apk"

    private val stableTag = Regex("""v?\d+(?:\.\d+){1,3}""")
    private val assetHosts = setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com")
    private val apkTypes = setOf("", "application/octet-stream", "application/vnd.android.package-archive")

    fun apkUrl(tag: String): String? =
        tag.takeIf(stableTag::matches)?.let { "$PROJECT_URL/releases/download/$it/$APK_NAME" }

    fun tagFromLocation(location: String?): String? {
        val locationUri = httpsUri(location ?: return null) ?: return null
        if (!locationUri.host.equals("github.com", ignoreCase = true)) return null
        val prefix = "/$REPOSITORY/releases/tag/"
        return locationUri.rawPath.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)
            ?.takeIf(stableTag::matches)
    }

    fun isApkUrl(url: String): Boolean {
        val prefix = "$PROJECT_URL/releases/download/"
        if (!url.startsWith(prefix)) return false
        return apkUrl(url.removePrefix(prefix).substringBefore('/')) == url
    }

    fun isReleaseAssetRedirect(url: String): Boolean {
        val uri = httpsUri(url) ?: return false
        return uri.host.lowercase() in assetHosts && uri.rawFragment == null
    }

    fun isApkType(contentType: String): Boolean = contentType.substringBefore(';').trim().lowercase() in apkTypes

    fun matchesAsset(tag: String, name: String, url: String, size: Long, contentType: String): Boolean =
        name == APK_NAME && size > 0 && apkUrl(tag) == url && isApkType(contentType)

    private fun httpsUri(url: String): URI? = try {
        URI(url).takeIf { it.scheme == "https" && it.host != null && it.userInfo == null && it.port in listOf(-1, 443) }
    } catch (_: URISyntaxException) {
        null
    }
}
