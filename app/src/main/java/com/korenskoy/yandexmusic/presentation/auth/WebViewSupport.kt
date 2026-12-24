package com.korenskoy.yandexmusic.presentation.auth

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView

/**
 * Whether this device can show Yandex's sign-in page. Some head units (the Geely Galaxy L7 among them) ship
 * without the Android System WebView, or with it switched off, and the first touch of it throws
 * MissingWebViewPackageException — the app used to close on the sign-in screen because of that. Others have one
 * too old for the page: on Android 7.1.1 the WebView is Chrome 69 (Android 7–9 use Chrome as their WebView), and it
 * draws the page in pieces; a head unit without a store never updates it. Both then sign in by a code on the phone.
 */
object WebViewSupport {
    /** Older than this, the sign-in page is not trusted to work. */
    const val MIN_VERSION = 80

    // Query metadata only on explicit page selection. CookieManager and WebSettings load Chromium.
    internal enum class Route { INLINE, ISOLATED, CODE_ONLY }

    internal fun route(): Route {
        if (Build.VERSION.SDK_INT != 35 || Build.SUPPORTED_ABIS.firstOrNull() != "x86_64") return Route.INLINE
        return runCatching {
            val pageSize = Os.sysconf(OsConstants._SC_PAGESIZE)
            if (pageSize != 16_384L) return Route.INLINE
            val version = WebView.getCurrentWebViewPackage()?.versionName
            when {
                affectedProvider(35, "x86_64", pageSize, version) -> Route.CODE_ONLY
                version == null || version.substringBefore('.') == "159" -> Route.ISOLATED
                else -> Route.INLINE
            }
        }.getOrDefault(Route.ISOLATED)
    }

    internal fun affectedProvider(sdk: Int, abi: String, pageSize: Long, version: String?): Boolean =
        sdk == 35 && abi == "x86_64" && pageSize == 16_384L &&
            version in setOf("124.0.6367.219", "159.0.8154.107")

    sealed interface State {
        data object Ready : State
        data object Missing : State
        data class Outdated(val version: Int) : State
    }

    // On 7.1 the package cannot be asked without androidx.webkit; trying the WebView below tells the same
    @SuppressLint("WebViewApiAvailability")
    fun state(context: Context): State {
        // Even looking up the provider can fail if a system image is missing WebView.
        val userAgent = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && WebView.getCurrentWebViewPackage() == null) return State.Missing
            CookieManager.getInstance()
            WebSettings.getDefaultUserAgent(context)
        } catch (_: Throwable) {
            return State.Missing
        }
        val version = chromeVersion(userAgent) ?: return State.Ready
        return if (version < MIN_VERSION) State.Outdated(version) else State.Ready
    }

    /** The engine's major version from a WebView's user agent ("… Chrome/55.0.2883.91 Mobile …" → 55). Pure; unit-tested. */
    fun chromeVersion(userAgent: String): Int? = Regex("""Chrome/(\d+)\.""").find(userAgent)?.groupValues?.get(1)?.toIntOrNull()
}
