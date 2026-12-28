package com.korenskoy.yandexmusic.presentation.auth

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue

/** A restored task must never recreate a crashing WebView. Restore only the choice of phone sign-in. */
internal class AuthEntry(phoneSelected: Boolean = false) {
    enum class Step { Choose, Phone, CodeOnly, ConfirmPage, Page, Unavailable, Failed }

    var step by mutableStateOf(if (phoneSelected) Step.Phone else Step.Choose)
        private set
    var outdated by mutableStateOf<Int?>(null)
        private set
    val restorePhone get() = step == Step.Phone

    fun selectPage(route: WebViewSupport.Route, check: () -> WebViewSupport.State): Boolean {
        if (route == WebViewSupport.Route.CODE_ONLY) {
            step = Step.CodeOnly
            return false
        }
        return page(route == WebViewSupport.Route.ISOLATED, check)
    }

    fun openInitialPage(route: WebViewSupport.Route, codeAvailable: Boolean, check: () -> WebViewSupport.State) {
        if (route == WebViewSupport.Route.INLINE) {
            selectPage(route, check)
            if (step == Step.Unavailable && codeAvailable) phone()
        } else if (codeAvailable) {
            phone()
        } else {
            selectPage(route, check)
        }
    }

    fun phone() { step = Step.Phone }
    fun back() { step = Step.Choose }

    /** Returns true only for the explicit confirmation of a separate-process launch. */
    fun page(warn: Boolean = false, check: () -> WebViewSupport.State): Boolean {
        if (warn) {
            val confirmed = step == Step.ConfirmPage
            // Leave a safe screen under the new window, even if its process dies before onCreate.
            step = if (confirmed) Step.Choose else Step.ConfirmPage
            return confirmed
        }
        val state = check()
        outdated = (state as? WebViewSupport.State.Outdated)?.version
        step = if (state == WebViewSupport.State.Ready) Step.Page else Step.Unavailable
        return false
    }

    fun externalPageFailed() {
        if (step == Step.Choose) step = Step.Failed
    }

    fun unavailable() {
        if (step == Step.Page) step = Step.Unavailable
    }

    fun loadFailed() {
        if (step == Step.Page) step = Step.Failed
    }

    companion object {
        val saver = Saver<AuthEntry, Boolean>(save = { it.restorePhone }, restore = { AuthEntry(it) })
    }
}
