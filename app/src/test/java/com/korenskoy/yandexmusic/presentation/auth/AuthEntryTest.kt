package com.korenskoy.yandexmusic.presentation.auth

import org.junit.Assert.assertEquals
import org.junit.Test

class AuthEntryTest {
    @Test
    fun startsWithYandexPageOnHealthyProviderAndCodeOnRiskyDevices() {
        val entry = AuthEntry()
        entry.openInitialPage(WebViewSupport.Route.INLINE, true) { WebViewSupport.State.Ready }
        assertEquals(AuthEntry.Step.Page, entry.step)
        for (route in listOf(WebViewSupport.Route.CODE_ONLY, WebViewSupport.Route.ISOLATED)) {
            val safe = AuthEntry()
            safe.openInitialPage(route, true) { error("unsafe WebView") }
            assertEquals(AuthEntry.Step.Phone, safe.step)
        }
    }

    @Test
    fun blockedProviderNeverRunsTheProbeEvenOnRepeatedSelection() {
        val entry = AuthEntry()
        repeat(3) {
            assertEquals(false, entry.selectPage(WebViewSupport.Route.CODE_ONLY) { error("loaded WebView") })
            assertEquals(AuthEntry.Step.CodeOnly, entry.step)
        }
        entry.phone()
        assertEquals(AuthEntry.Step.Phone, entry.step)
    }

    @Test
    fun providerRiskIsLimitedToTheObservedPlatform() {
        assertEquals(true, WebViewSupport.affectedProvider(35, "x86_64", 16384, "124.0.6367.219"))
        assertEquals(false, WebViewSupport.affectedProvider(35, "x86_64", 4096, "124.0.6367.219"))
        assertEquals(false, WebViewSupport.affectedProvider(35, "x86_64", 16384, "124.0.6367.220"))
        assertEquals(false, WebViewSupport.affectedProvider(35, "arm64-v8a", 16384, "124.0.6367.219"))
        assertEquals(false, WebViewSupport.affectedProvider(35, "arm64-v8a", 16384, "159.0.8154.107"))
        assertEquals(false, WebViewSupport.affectedProvider(35, "x86_64", 16384, "159.0.8154.108"))
        assertEquals(true, WebViewSupport.affectedProvider(35, "x86_64", 16384, "159.0.8154.107"))
        assertEquals(false, WebViewSupport.affectedProvider(35, "arm64-v8a", 16384, "159.0"))
        assertEquals(false, WebViewSupport.affectedProvider(35, "x86_64", 4096, "159.0"))
        assertEquals(false, WebViewSupport.affectedProvider(36, "x86_64", 16384, "159.0"))
        assertEquals(false, WebViewSupport.affectedProvider(35, "x86_64", 16384, "160.0"))
    }

    @Test
    fun warningRequiresAnotherActionAndIsNeverRestoredAsConsent() {
        var calls = 0
        val probe = { calls++; WebViewSupport.State.Ready }
        val entry = AuthEntry()
        assertEquals(false, entry.page(true, probe))
        assertEquals(AuthEntry.Step.ConfirmPage, entry.step)
        assertEquals(AuthEntry.Step.Choose, AuthEntry(entry.restorePhone).step)
        entry.phone()
        entry.page(true, probe)
        entry.back()
        entry.page(true, probe)
        assertEquals(0, calls)
        assertEquals(true, entry.page(true, probe))
        // The confirmation may only start a separate Activity. Even a provider probe here
        // would load Chromium into the player process and recreate the original crash.
        assertEquals(0, calls)
        assertEquals(AuthEntry.Step.Choose, entry.step)
        entry.page(true, probe)
        assertEquals(AuthEntry.Step.ConfirmPage, entry.step)
        assertEquals(0, calls)
    }

    @Test
    fun onlyExplicitPageSelectionCanStartTheProvider() {
        var calls = 0
        val probe = { calls++; WebViewSupport.State.Ready }
        val entry = AuthEntry()
        assertEquals(AuthEntry.Step.Choose, entry.step)
        entry.phone()
        assertEquals(AuthEntry.Step.Phone, entry.step)
        entry.back()
        assertEquals(AuthEntry.Step.Choose, entry.step)
        assertEquals(0, calls)
        entry.page(check = probe)
        assertEquals(AuthEntry.Step.Page, entry.step)
        entry.back()
        assertEquals(AuthEntry.Step.Choose, entry.step)
        assertEquals(1, calls)
    }

    @Test
    fun restoringPhoneKeepsTheMethodButNeverRestoresChromiumAfterProcessDeath() {
        val entry = AuthEntry()
        entry.phone()
        assertEquals(AuthEntry.Step.Phone, AuthEntry(entry.restorePhone).step)
        entry.page { WebViewSupport.State.Ready }
        assertEquals(AuthEntry.Step.Choose, AuthEntry(entry.restorePhone).step)
    }

    @Test
    fun missingOrOutdatedProviderCanBeRetriedOrBypassed() {
        val entry = AuthEntry()
        entry.page { WebViewSupport.State.Missing }
        assertEquals(AuthEntry.Step.Unavailable, entry.step)
        entry.page { WebViewSupport.State.Outdated(70) }
        assertEquals(70, entry.outdated)
        assertEquals(AuthEntry.Step.Unavailable, entry.step)
        entry.phone()
        assertEquals(AuthEntry.Step.Phone, entry.step)
        entry.page { WebViewSupport.State.Ready }
        assertEquals(null, entry.outdated)
        assertEquals(AuthEntry.Step.Page, entry.step)
        entry.unavailable()
        assertEquals(AuthEntry.Step.Unavailable, entry.step)
        entry.page { WebViewSupport.State.Ready }
        entry.loadFailed()
        assertEquals(AuthEntry.Step.Failed, entry.step)
        entry.back()
        assertEquals(AuthEntry.Step.Choose, entry.step)
    }

    @Test
    fun latePageErrorsDoNotInterruptPhoneSignIn() {
        val entry = AuthEntry()
        entry.page { WebViewSupport.State.Ready }
        entry.phone()
        entry.loadFailed()
        entry.unavailable()
        assertEquals(AuthEntry.Step.Phone, entry.step)
    }
}
