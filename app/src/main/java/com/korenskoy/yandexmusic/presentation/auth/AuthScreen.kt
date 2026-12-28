package com.korenskoy.yandexmusic.presentation.auth

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.WindowInsets
import android.view.MotionEvent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.korenskoy.yandexmusic.BuildConfig

@Composable
fun AuthScreen(
    onAuthSuccess: () -> Unit,
    viewModel: AuthViewModel = hiltViewModel(),
    crashVm: CrashLogViewModel = hiltViewModel()
) {
    val isNetworkAvailable by viewModel.isNetworkAvailable.collectAsStateWithLifecycle()
    val phoneState by viewModel.phone.collectAsStateWithLifecycle()
    val signedIn by viewModel.signedIn.collectAsStateWithLifecycle()
    LaunchedEffect(signedIn) { if (signedIn) onAuthSuccess() }
    DisposableEffect(viewModel) { onDispose { viewModel.stopPhoneSignIn() } }

    val context = LocalContext.current
    // A fresh launch goes straight to the provider. A restored task does not re-open a failed renderer.
    val entry = rememberSaveable(saver = AuthEntry.saver) {
        AuthEntry().apply {
            if (!signedIn) openInitialPage(WebViewSupport.route(), viewModel.phoneSignInAvailable) {
                WebViewSupport.state(context)
            }
        }
    }
    val codeMisconfigured = phoneState == PhoneSignInState.Misconfigured
    val onCode: (() -> Unit)? = if (viewModel.phoneSignInAvailable && !codeMisconfigured) entry::phone else null
    LaunchedEffect(entry.step, onCode != null) {
        if (entry.step == AuthEntry.Step.Phone && onCode == null) {
            viewModel.stopPhoneSignIn()
            entry.back()
        }
    }
    val dark = HiFi.palette.isDark
    val pageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        entry.receivePageResult(result.resultCode, viewModel.takeWebSignIn(), onCode, viewModel::saveToken)
    }
    val onPage: () -> Unit = {
        viewModel.stopPhoneSignIn()
        val isolated = entry.selectPage(WebViewSupport.route()) { WebViewSupport.state(context) }
        if (isolated) {
            viewModel.beginWebSignIn()?.let { ticket ->
                runCatching { pageLauncher.launch(AuthWebActivity.intent(context, ticket, onCode != null, dark)) }
                    .onFailure {
                        viewModel.cancelWebSignIn()
                        entry.externalPageFailed()
                    }
            }
        }
    }
    BackHandler(enabled = entry.step != AuthEntry.Step.Choose) {
        viewModel.stopPhoneSignIn()
        if (entry.step == AuthEntry.Step.Phone) onPage() else entry.back()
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

    when {
        signedIn -> Unit
        !isNetworkAvailable -> WaitingForInternetScreen()
        entry.step == AuthEntry.Step.Phone && onCode != null -> {
            LaunchedEffect(viewModel) { viewModel.startPhoneSignIn() }
            PhoneSignInScreen(phoneState, onNewCode = viewModel::newPhoneCode, onBackToPage = onPage)
        }
        entry.step == AuthEntry.Step.Unavailable -> {
            var triedAgain by remember { mutableStateOf(false) }
            NoWebViewScreen(
                note = if (triedAgain) stringResource(R.string.auth_webview_still_missing) else null,
                onRetry = {
                    triedAgain = true
                    onPage()
                },
                outdatedWebView = entry.outdated,
                onCode = onCode
            )
        }
        entry.step == AuthEntry.Step.CodeOnly -> WebSignInWarning(null, onCode, entry::back)
        entry.step == AuthEntry.Step.ConfirmPage -> WebSignInWarning(onPage, onCode, entry::back)
        entry.step == AuthEntry.Step.Page -> WebSignInPage(entry, onCode, viewModel::saveToken) {
            viewModel.isNetworkAvailable.value
        }
        else -> SignInChoice(onPage, onCode, entry.step == AuthEntry.Step.Failed, codeMisconfigured)
    }
}

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WebSignInPage(
    entry: AuthEntry,
    onCode: (() -> Unit)?,
    onToken: (String) -> Unit,
    canRetry: () -> Boolean
) {
    val oauthState = remember { java.util.UUID.randomUUID().toString() }
    val authUrl = remember(oauthState) { buildAuthUrl(state = oauthState) }
    // The page came back to its start after the user had done something on it: the strip stands out
    var startedOver by remember { mutableStateOf(false) }
    val keyboard = WindowInsets.isImeVisible
    var activeRetry by remember { mutableStateOf<Runnable?>(null) }
    val destroyedRef = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val rendererGone = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    Column(Modifier.fillMaxSize().background(HiFi.palette.ground).windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout)).imePadding()) {
        AndroidView(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            factory = { viewContext ->
                val created = try {
                    if (BuildConfig.QA_TRACE) TracedWebView(viewContext) else WebView(viewContext)
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    android.util.Log.e("AuthScreen", "Failed to instantiate WebView", e)
                    entry.unavailable()
                    return@AndroidView android.view.View(viewContext)
                }
                destroyedRef.set(false)
                rendererGone.set(false)
                created.apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    clearCache(true)
                    clearHistory()
                    isSaveEnabled = false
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
                    fun acceptsCallbacks() = !tokenHandled && !destroyedRef.get() && entry.step == AuthEntry.Step.Page
                    // The token is returned in the URL fragment: #access_token=...&state=...
                    fun handleTokenUrl(url: String): Boolean {
                        if (!acceptsCallbacks() || !isTrustedYandexUrl(url)) return false
                        val token = extractTokenFromUrl(url, expectedState = oauthState) ?: return false
                        tokenHandled = true
                        activeRetry?.let(::removeCallbacks)
                        activeRetry = null
                        onToken(token)
                        return true
                    }

                    webViewClient = object : WebViewClient() {
                        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                            if (acceptsCallbacks()) entry.loadFailed()
                            rendererGone.set(true)
                            destroyedRef.set(true)
                            return true
                        }

                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            super.onPageStarted(view, url, favicon)
                            url?.let { handleTokenUrl(it) }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            // Failed loads can also dispatch onPageFinished, while a retry is pending.
                            if (activeRetry == null && url?.startsWith("https://") == true) retryCount = 0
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
                            if (request?.isForMainFrame != true || !acceptsCallbacks()) return
                            val failingUrl = request.url?.toString()
                            val targetView = view ?: return
                            activeRetry?.let(targetView::removeCallbacks)
                            activeRetry = null
                            if (retryCount >= MAX_WEBVIEW_RETRIES) {
                                entry.loadFailed()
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
                                if (acceptsCallbacks() && canRetry()) {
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
                            if (!destroyedRef.get() && entry.step == AuthEntry.Step.Page) loadUrl(authUrl)
                        }
                    } else {
                        loadUrl(authUrl)
                    }
                }
            },
            // Release Chromium when the login screen goes away; otherwise the WebView and its threads
            // stay alive in the music process for the rest of the session
            onRelease = { view ->
                webEvent("onRelease")
                destroyedRef.set(true)
                activeRetry?.let(view::removeCallbacks)
                activeRetry = null
                if (view is WebView) releasePage(view, rendererGone.get())
            }
        )
        // Not while typing: the keyboard needs the room, and the page is in use
        if (onCode != null && !keyboard) CodeFallbackStrip(startedOver, onSignInByCode = onCode)
    }
}

internal fun releasePage(view: WebView, rendererGone: Boolean) {
    // Compose normally detaches first. If a container still owns the page at final release,
    // remove only that child while Chromium can still process the detach callbacks.
    (view.parent as? ViewGroup)?.removeView(view)
    if (!rendererGone) {
        view.stopLoading()
        view.clearCache(true)
    }
    view.destroy()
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
    } catch (_: IllegalArgumentException) {
        // URLDecoder exception text may include fragment data.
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
                text = stringResource(R.string.auth_entry_waiting),
                style = HiFiType.Caption.copy(fontSize = 15.sp, lineHeight = 21.sp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.padding(horizontal = 40.dp)
            )
            Spacer(modifier = Modifier.height(28.dp))
            HiFiActivityIndicator(size = 28.dp)
        }
    }
}
