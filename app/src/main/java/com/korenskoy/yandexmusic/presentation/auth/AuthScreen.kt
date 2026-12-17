package com.korenskoy.yandexmusic.presentation.auth

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.WindowInsets
import android.view.MotionEvent
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.activity.compose.BackHandler
import androidx.compose.ui.platform.LocalContext
import com.korenskoy.yandexmusic.presentation.crash.CrashLogDialog
import com.korenskoy.yandexmusic.presentation.crash.CrashLogViewModel
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.draw.drawBehind
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material.icons.Icons
import com.korenskoy.yandexmusic.presentation.hifi.LocalHiFiLite
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.HiFiActivityIndicator
import com.korenskoy.yandexmusic.presentation.hifi.HiFiType
import com.korenskoy.yandexmusic.presentation.hifi.IconPlaque
import com.korenskoy.yandexmusic.presentation.hifi.HiFiBackdrop
import androidx.lifecycle.compose.collectAsStateWithLifecycle

import com.korenskoy.yandexmusic.R
import androidx.compose.ui.res.stringResource
import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AuthScreen(
    onAuthSuccess: () -> Unit,
    viewModel: AuthViewModel = hiltViewModel(),
    crashVm: CrashLogViewModel = hiltViewModel()
) {
    var isUrlLoaded by remember { mutableStateOf(false) }
    var webViewInitFailed by remember { mutableStateOf(false) }
    val isNetworkAvailable by viewModel.isNetworkAvailable.collectAsStateWithLifecycle()
    // Without WebView the login page cannot open (the Geely Galaxy L7 closed here): sign in by a code instead
    val context = LocalContext.current
    var webView by remember { mutableStateOf(WebViewSupport.state(context)) }
    val webViewAvailable = webView == WebViewSupport.State.Ready && !webViewInitFailed
    val outdated = (webView as? WebViewSupport.State.Outdated)?.version
    var webViewStillMissing by remember { mutableStateOf(false) }
    val phoneState by viewModel.phone.collectAsStateWithLifecycle()
    val signedIn by viewModel.signedIn.collectAsStateWithLifecycle()
    LaunchedEffect(signedIn) { if (signedIn) onAuthSuccess() }
    DisposableEffect(Unit) { onDispose { viewModel.stopPhoneSignIn() } }
    // The sign-in by code is always there as a way out of Yandex's page: an old WebView can break it
    val byCodeAvailable = viewModel.phoneSignInAvailable && phoneState != PhoneSignInState.Misconfigured
    var byCode by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = byCode) {
        viewModel.stopPhoneSignIn()
        byCode = false
    }

    // A crash before signing in never reaches the journal in the settings: offer it here, once
    val crashReports by crashVm.reports.collectAsStateWithLifecycle()
    val crashUnseen by crashVm.unseen.collectAsStateWithLifecycle()
    if (crashUnseen && crashReports.isNotEmpty()) {
        CrashLogDialog(
            reports = crashReports,
            onSend = { crashVm.send() },
            onClear = { crashVm.clear() },
            onDismiss = { crashVm.markSeen() },
            title = stringResource(R.string.crash_offer_title)
        )
    }

    // The Yandex Music OAuth URL for getting the token (with minimal music+avatar scope and CSRF state).
    val oauthState = rememberSaveable { java.util.UUID.randomUUID().toString() }
    val authUrl = remember(oauthState) { buildAuthUrl(state = oauthState) }

    if (!isNetworkAvailable) {
        WaitingForInternetScreen()
    } else if (!webViewAvailable) {
        if (viewModel.phoneSignInAvailable && phoneState != PhoneSignInState.Misconfigured) {
            LaunchedEffect(Unit) { viewModel.startPhoneSignIn() }
            PhoneSignInScreen(phoneState, onNewCode = viewModel::newPhoneCode, outdatedWebView = outdated)
        } else {
            NoWebViewScreen(
                outdatedWebView = outdated,
                note = when {
                    webViewStillMissing -> stringResource(R.string.auth_webview_still_missing)
                    phoneState == PhoneSignInState.Misconfigured -> stringResource(R.string.auth_phone_misconfigured)
                    else -> null
                },
                onRetry = {
                    webViewInitFailed = false
                    webView = WebViewSupport.state(context)
                    webViewStillMissing = webView != WebViewSupport.State.Ready
                }
            )
        }
    } else if (byCode && byCodeAvailable) {
        LaunchedEffect(Unit) { viewModel.startPhoneSignIn() }
        PhoneSignInScreen(
            phoneState,
            onNewCode = viewModel::newPhoneCode,
            onBackToPage = {
                viewModel.stopPhoneSignIn()
                byCode = false
            }
        )
    } else {
        LaunchedEffect(Unit) { viewModel.stopPhoneSignIn() }
        // The page came back to its start after the user had done something on it: the strip stands out
        var startedOver by remember { mutableStateOf(false) }
        val keyboard = WindowInsets.isImeVisible
        var activeRetry by remember { mutableStateOf<Runnable?>(null) }
        val destroyedRef = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
        Column(Modifier.fillMaxSize().background(HiFi.palette.ground).windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout)).imePadding()) {
        AndroidView(
        modifier = Modifier.weight(1f).fillMaxWidth(),
        factory = { viewContext ->
            val created = try {
                WebView(viewContext)
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                android.util.Log.e("AuthScreen", "Failed to instantiate WebView", e)
                webViewInitFailed = true
                return@AndroidView android.view.View(viewContext)
            }
            destroyedRef.set(false)
            created.apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                clearCache(true)
                clearHistory()
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                // The login page never needs local files
                settings.allowFileAccess = false
                settings.allowContentAccess = false

                var tokenHandled = false
                var startPage: String? = null
                var touched = false
                var retryCount = 0
                setOnTouchListener { _, event ->
                    if (event.actionMasked == MotionEvent.ACTION_UP) touched = true
                    false
                }
                fun notePage(url: String?) {
                    val page = signInPageKey(url) ?: return
                    if (startPage == null) startPage = page
                    else if (signInStartedOver(startPage, page, touched)) startedOver = true
                }
                // The token is returned in the URL fragment: #access_token=...&state=...
                fun handleTokenUrl(url: String): Boolean {
                    if (tokenHandled || destroyedRef.get() || !isTrustedYandexUrl(url)) return false
                    val token = extractTokenFromUrl(url, expectedState = oauthState) ?: return false
                    tokenHandled = true
                    activeRetry?.let(::removeCallbacks)
                    activeRetry = null
                    viewModel.saveToken(token)
                    return true
                }

                webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        url?.let { handleTokenUrl(it) }
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        if (url?.startsWith("https://") == true) retryCount = 0
                        notePage(url)
                    }

                    // A page that changes its address by itself (no new load) is seen here
                    override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                        super.doUpdateVisitedHistory(view, url, isReload)
                        notePage(url)
                    }

                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val uri = request?.url ?: return true
                        if (handleTokenUrl(uri.toString())) return true
                        // Only HTTPS pages may load inside the login screen (no intent://, file://, http://)
                        return uri.scheme != "https"
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: android.webkit.WebResourceError?
                    ) {
                        super.onReceivedError(view, request, error)
                        // Sub-resource failures (images, analytics) must not replace the login page
                        if (request?.isForMainFrame != true || destroyedRef.get()) return
                        val failingUrl = request.url?.toString()
                        val targetView = view ?: return
                        activeRetry?.let(targetView::removeCallbacks)
                        activeRetry = null
                        if (retryCount >= MAX_WEBVIEW_RETRIES) {
                            targetView.loadData(
                                "<html><body style='background-color:#0A0A0E;'><div style='color:#AAAAAA; text-align:center; padding-top:40%; font-family:sans-serif;'>Не удалось подключиться к Яндексу. Проверьте сеть или войдите по коду.</div></body></html>",
                                "text/html",
                                "UTF-8"
                            )
                            return
                        }
                        val delayMs = 1500L shl retryCount
                        retryCount++
                        targetView.loadData(
                            "<html><body style='background-color:#0A0A0E;'><div style='color:#AAAAAA; text-align:center; padding-top:40%; font-family:sans-serif;'>Подключение к Яндексу...</div></body></html>",
                            "text/html",
                            "UTF-8"
                        )
                        val runnable = Runnable {
                            activeRetry = null
                            if (!destroyedRef.get() && viewModel.isNetworkAvailable.value) {
                                targetView.loadUrl(failingUrl ?: authUrl)
                            }
                        }
                        activeRetry = runnable
                        targetView.postDelayed(runnable, delayMs)
                    }
                }
                runCatching { android.webkit.WebStorage.getInstance().deleteAllData() }
                val cookieManager = runCatching { android.webkit.CookieManager.getInstance() }.getOrNull()
                if (cookieManager != null) {
                    cookieManager.removeAllCookies {
                        runCatching { cookieManager.flush() }
                        if (!destroyedRef.get() && !isUrlLoaded) {
                            loadUrl(authUrl)
                            isUrlLoaded = true
                        }
                    }
                } else {
                    loadUrl(authUrl)
                    isUrlLoaded = true
                }
            }
        },
        // Release Chromium when the login screen goes away; otherwise the WebView and its threads
        // stay alive in the music process for the rest of the session
        onRelease = { view ->
            destroyedRef.set(true)
            isUrlLoaded = false
            activeRetry?.let(view::removeCallbacks)
            activeRetry = null
            if (view is WebView) {
                view.stopLoading()
                view.destroy()
            }
        }
    )
        // Not while typing: the keyboard needs the room, and the page is in use
        if (byCodeAvailable && !keyboard) CodeFallbackStrip(startedOver, onSignInByCode = { byCode = true })
        }
    }
}

private const val MAX_WEBVIEW_RETRIES = 3

/** Builds Yandex OAuth authorize URL requesting only music playback/library and avatar permissions. */
internal fun buildAuthUrl(
    clientId: String = com.korenskoy.yandexmusic.data.auth.DeviceSignIn.CLIENT_ID,
    scope: String = com.korenskoy.yandexmusic.data.auth.DeviceSignIn.OAUTH_SCOPE,
    state: String? = null
): String {
    val encodedScope = java.net.URLEncoder.encode(scope, "UTF-8").replace("+", "%20")
    val base = "https://oauth.yandex.ru/authorize?response_type=token&client_id=$clientId&scope=$encodedScope"
    if (state.isNullOrBlank()) return base
    val encodedState = java.net.URLEncoder.encode(state, "UTF-8").replace("+", "%20")
    return "$base&state=$encodedState"
}

/** The token is only accepted from Yandex's own pages, never from a third-party redirect. */
internal fun isTrustedYandexUrl(url: String): Boolean {
    val uri = try { java.net.URI(url) } catch (e: java.net.URISyntaxException) { return false }
    if (uri.scheme != "https") return false
    val host = uri.host?.lowercase() ?: return false
    val trustedRoots = listOf("yandex.ru", "yandex.com", "yandex.by", "yandex.kz", "ya.ru")
    return trustedRoots.any { host == it || host.endsWith(".$it") }
}

internal fun extractTokenFromUrl(url: String, expectedState: String? = null): String? {
    val fragment = url.substringAfter("#", "")
    if (fragment.isEmpty()) return null
    return try {
        val params = LinkedHashMap<String, String>()
        for (pair in fragment.split("&")) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val key = pair.substring(0, eq)
            val rawValue = pair.substring(eq + 1)
            params[key] = java.net.URLDecoder.decode(rawValue, "UTF-8")
        }
        val token = params["access_token"]?.takeIf { it.isNotBlank() } ?: return null
        if (expectedState != null && params["state"] != expectedState) return null
        token
    } catch (e: Exception) {
        android.util.Log.e("AuthScreen", "Cannot parse token URL", e)
        null
    }
}

/**
 * Sign-in needs the network: the Hi-Fi page with soft rings breathing out from the middle (drawn in the
 * draw phase, still in lite mode), a plaque, one line of explanation and the activity mark.
 */
@Composable
fun WaitingForInternetScreen() {
    val lite = LocalHiFiLite.current
    val wave: androidx.compose.runtime.State<Float>? = if (!lite) {
        rememberInfiniteTransition(label = "network_rings").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(2600, easing = LinearOutSlowInEasing), RepeatMode.Restart),
            label = "network_rings_phase"
        )
    } else null

    val ringColor = HiFi.palette.textPrimary
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        HiFiBackdrop()
        Spacer(
            Modifier
                .size(360.dp)
                .drawBehind {
                    val p = wave?.value ?: return@drawBehind
                    val maxRadius = size.minDimension / 2f
                    for (k in 0..1) {
                        val f = (p + k * 0.5f) % 1f
                        drawCircle(
                            ringColor.copy(alpha = (1f - f) * 0.16f),
                            radius = maxRadius * f,
                            style = androidx.compose.ui.graphics.drawscope.Stroke(1.5.dp.toPx())
                        )
                    }
                }
        )
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            IconPlaque(Icons.Rounded.WifiOff, size = 56.dp)
            Spacer(modifier = Modifier.height(20.dp))
            Text(
                text = stringResource(R.string.auth_ozhidanie_interneta),
                style = HiFiType.LargeTitle.copy(fontSize = 24.sp, lineHeight = 30.sp)
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.auth_waiting_for_network),
                style = HiFiType.Caption.copy(fontSize = 15.sp, lineHeight = 21.sp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.padding(horizontal = 40.dp)
            )
            Spacer(modifier = Modifier.height(28.dp))
            HiFiActivityIndicator(size = 28.dp)
        }
    }
}
