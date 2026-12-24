package com.korenskoy.yandexmusic.presentation.auth

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import com.korenskoy.yandexmusic.BuildConfig

// R8 removes the probe from normal releases. No page data, identifiers or intents are logged.
internal fun webEvent(event: String) {
    if (BuildConfig.QA_TRACE) Log.i("YmlWebLife", event)
}

internal class TracedWebView(context: Context) : WebView(context) {
    override fun onWindowVisibilityChanged(visibility: Int) {
        webEvent("window=$visibility")
        super.onWindowVisibilityChanged(visibility)
        webEvent("windowDone=$visibility")
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        webEvent("attached")
    }

    override fun onDetachedFromWindow() {
        webEvent("detaching")
        super.onDetachedFromWindow()
        webEvent("detached")
    }

    override fun destroy() {
        webEvent("destroy attached=$isAttachedToWindow parent=${parent != null}")
        super.destroy()
        webEvent("destroyed")
    }
}

/** Lab control for opening and closing the same page without Compose. Never delivers a sign-in result. */
internal class WebViewProbe(private val owner: Activity) {
    private val page = TracedWebView(owner)
    private var released = false

    @SuppressLint("SetJavaScriptEnabled")
    fun open() {
        webEvent("minimal")
        page.isSaveEnabled = false
        page.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
        }
        page.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.scheme != "https"
        }
        owner.setContentView(page)
        page.clearCache(true)
        WebStorage.getInstance().deleteAllData()
        CookieManager.getInstance().removeAllCookies {
            if (!released && !owner.isFinishing && !owner.isDestroyed) {
                page.loadUrl(buildAuthUrl(state = java.util.UUID.randomUUID().toString()))
            }
        }
    }

    fun release() {
        released = true
        webEvent("minimalRelease")
        (page.parent as? ViewGroup)?.removeView(page)
        page.stopLoading()
        page.clearCache(true)
        page.destroy()
    }
}
