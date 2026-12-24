package com.korenskoy.yandexmusic.presentation.auth

import android.app.Application
import android.content.ComponentName
import android.os.Bundle
import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WebSignInTicketTest {
    @Test
    fun pageIsPrivateAndInAnotherProcess() {
        val app = RuntimeEnvironment.getApplication()
        val info = app.packageManager.getActivityInfo(ComponentName(app, AuthWebActivity::class.java), 0)
        assertFalse(info.exported)
        assertEquals(app.packageName + ":web_sign_in", info.processName)
    }

    @Test
    fun aRecreatedPageCannotClaimTheSameLaunchAndTheResultIsConsumedOnce() {
        val ticket = WebSignInTicket()
        val remote = roundTrip(ticket)
        assertFalse(WebSignInTicket.deliver(remote, "premature"))
        assertTrue(WebSignInTicket.claim(remote))
        assertFalse(WebSignInTicket.claim(remote))
        assertFalse(WebSignInTicket.deliver(remote, " "))
        assertTrue(WebSignInTicket.deliver(remote, "fixture"))
        assertFalse(WebSignInTicket.deliver(remote, "duplicate"))
        assertEquals("fixture", ticket.close(success = true))
        assertNull(ticket.close(success = true))
    }

    @Test
    fun cancellingEitherBeforeOrAfterDeliveryDiscardsTheToken() {
        listOf(false, true).forEach { delivered ->
            val ticket = WebSignInTicket()
            val remote = roundTrip(ticket)
            assertTrue(WebSignInTicket.claim(remote))
            if (delivered) assertTrue(WebSignInTicket.deliver(remote, "fixture"))
            assertNull(ticket.close(success = false))
            assertFalse(WebSignInTicket.deliver(remote, "late"))
            assertFalse(WebSignInTicket.claim(remote))
            assertNull(ticket.close(success = true))
        }
    }

    private fun roundTrip(ticket: WebSignInTicket): android.os.IBinder {
        val parcel = Parcel.obtain()
        return try {
            parcel.writeBundle(Bundle().apply { putBinder("test", ticket) })
            parcel.setDataPosition(0)
            checkNotNull(parcel.readBundle()?.getBinder("test"))
        } finally {
            parcel.recycle()
        }
    }
}
