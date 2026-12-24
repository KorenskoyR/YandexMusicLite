package com.korenskoy.yandexmusic.presentation.auth

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.korenskoy.yandexmusic.BuildConfig
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme

/** Private window for the affected WebView provider. Only the player process owns accounts. */
internal class AuthWebActivity : ComponentActivity() {
    private var pageOpened = false
    private var probe: WebViewProbe? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webEvent("activityCreate")
        val ticket = intent.extras?.getBinder(TICKET)
        if (savedInstanceState != null || ticket == null || !WebSignInTicket.claim(ticket)) {
            finish()
            return
        }
        if (WebViewSupport.route() == WebViewSupport.Route.CODE_ONLY || !directoryReady) {
            complete(FAILED)
            return
        }
        val entry = AuthEntry()
        entry.page { WebViewSupport.state(this) }
        if (entry.step != AuthEntry.Step.Page) {
            complete(FAILED)
            return
        }
        // A system loss returns RESULT_CANCELED. Explicit Back must be distinguishable.
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = complete(USER_BACK)
        })
        pageOpened = true
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        if (BuildConfig.QA_TRACE && android.util.Log.isLoggable("YmlWebMinimal", android.util.Log.DEBUG)) {
            probe = WebViewProbe(this).also { it.open() }
            return
        }
        webEvent("compose")
        val onCode: (() -> Unit)? = if (intent.getBooleanExtra(CODE, false)) ({ complete(PHONE) }) else null
        setContent {
            if (entry.step != AuthEntry.Step.Page) {
                androidx.compose.runtime.LaunchedEffect(Unit) { complete(FAILED) }
            } else {
                YandexMusicTheme(darkTheme = intent.getBooleanExtra(DARK, true)) {
                    WebSignInPage(entry, onCode, onToken = { token ->
                        if (!isFinishing && !isDestroyed) {
                            complete(if (WebSignInTicket.deliver(ticket, token)) RESULT_OK else RESULT_CANCELED)
                        }
                    }, canRetry = { !isFinishing && !isDestroyed })
                }
            }
        }
    }

    private fun complete(code: Int) {
        if (isFinishing || isDestroyed) return
        setResult(code)
        finish()
    }

    override fun onDestroy() {
        webEvent("activityDestroy")
        if (BuildConfig.QA_TRACE) probe?.release()
        super.onDestroy()
        // Clear this process's cookies on exit. The page also clears them before loading
        // on the next attempt in case this process died without running onDestroy.
        if (pageOpened) {
            runCatching {
                val cookies = CookieManager.getInstance()
                cookies.removeAllCookies { runCatching { cookies.flush() } }
            }
            runCatching { WebStorage.getInstance().deleteAllData() }
        }
        webEvent("activityDestroyed")
    }

    companion object {
        const val PHONE = RESULT_FIRST_USER
        const val FAILED = RESULT_FIRST_USER + 1
        const val USER_BACK = RESULT_FIRST_USER + 2
        private const val TICKET = "page_ticket"
        private const val CODE = "can_use_code"
        private const val DARK = "dark"

        fun intent(context: Context, ticket: WebSignInTicket, phone: Boolean, dark: Boolean): Intent =
            Intent(context, AuthWebActivity::class.java).putExtras(Bundle().apply {
                putBinder(TICKET, ticket)
                putBoolean(CODE, phone)
                putBoolean(DARK, dark)
            })

        // Once per child process, strictly before accessing WebSettings, cookies or WebView.
        private val directoryReady by lazy {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                Application.getProcessName().endsWith(":web_sign_in") &&
                runCatching { WebView.setDataDirectorySuffix("signin") }.isSuccess
        }
    }
}
