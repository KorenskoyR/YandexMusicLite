package com.korenskoy.yandexmusic.presentation.auth

import android.app.Activity
import android.app.Application
import android.content.Context
import android.webkit.WebView
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WebPageLifecycleTest {
    @Test
    fun explicitBackIsNotAProcessFailure() {
        val entry = AuthEntry()
        entry.receivePageResult(AuthWebActivity.USER_BACK, WebSignInTicket(), entry::phone) { error("no token") }
        assertEquals(AuthEntry.Step.Choose, entry.step)
    }

    @Test
    fun unexpectedProcessLossOffersRetryWithoutLaunchingWebView() {
        val entry = AuthEntry()
        entry.receivePageResult(Activity.RESULT_CANCELED, WebSignInTicket(), entry::phone) { error("no token") }
        assertEquals(AuthEntry.Step.Failed, entry.step)
    }

    @Test
    fun restoredOwnerWithoutATicketIgnoresEveryPageResult() {
        for (code in listOf(AuthWebActivity.PHONE, AuthWebActivity.FAILED, Activity.RESULT_OK, Activity.RESULT_CANCELED)) {
            val entry = AuthEntry()
            entry.receivePageResult(code, null, entry::phone) { error("result from an old session") }
            assertEquals(AuthEntry.Step.Choose, entry.step)
        }
    }

    @Test
    fun phoneAndFailedResultsAreAppliedToTheCurrentAttemptOnly() {
        val entry = AuthEntry()
        val ticket = WebSignInTicket()
        check(WebSignInTicket.claim(ticket))
        check(WebSignInTicket.deliver(ticket, "discard"))
        entry.receivePageResult(AuthWebActivity.PHONE, ticket, entry::phone) { error("cancelled token") }
        assertNull(ticket.close(success = true))
        assertEquals(AuthEntry.Step.Phone, entry.step)
        entry.back()
        entry.receivePageResult(AuthWebActivity.FAILED, WebSignInTicket(), entry::phone) { error("failed token") }
        assertEquals(AuthEntry.Step.Failed, entry.step)
    }

    @Test
    fun successDeliversOnlyToTheChoiceScreen() {
        for (changed in listOf(false, true)) {
            val entry = AuthEntry()
            val ticket = WebSignInTicket()
            check(WebSignInTicket.claim(ticket))
            check(WebSignInTicket.deliver(ticket, "fixture"))
            if (changed) entry.phone()
            var received: String? = null
            entry.receivePageResult(Activity.RESULT_OK, ticket, entry::phone) { received = it }
            assertEquals(if (changed) null else "fixture", received)
            assertNull(ticket.close(success = true))
        }
    }

    @Test
    fun releaseRemovesPageBeforeDestroyEvenWhenHolderStillOwnsIt() {
        val context = RuntimeEnvironment.getApplication()
        val holder = FrameLayout(context)
        val page = Page(context)
        holder.addView(page)
        releasePage(page, rendererGone = false)
        assertEquals(listOf("stop", "clear", "destroy detached"), page.events)
        assertEquals(0, holder.childCount)
    }

    @Test
    fun deadRendererNeedsNoAdditionalCommandsEvenWhenAlreadyDetached() {
        val page = Page(RuntimeEnvironment.getApplication())
        releasePage(page, rendererGone = true)
        assertEquals(listOf("destroy detached"), page.events)
    }

    private class Page(context: Context) : WebView(context) {
        val events = mutableListOf<String>()
        override fun stopLoading() { events.add("stop") }
        override fun clearCache(includeDiskFiles: Boolean) { events.add("clear") }
        override fun destroy() {
            events.add(if (parent != null || isAttachedToWindow) "destroy owned" else "destroy detached")
            super.destroy()
        }
    }
}
