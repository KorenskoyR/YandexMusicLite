package com.korenskoy.yandexmusic.presentation.auth

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.RemoteException

internal fun AuthEntry.receivePageResult(
    resultCode: Int,
    ticket: WebSignInTicket?,
    onCode: (() -> Unit)?,
    onToken: (String) -> Unit
) {
    // ActivityResult may be redelivered after Android recreated the owner without its in-memory ticket.
    // Even PHONE and FAILED must belong to a live attempt before changing the current screen.
    if (ticket == null) return
    val token = ticket.close(resultCode == android.app.Activity.RESULT_OK)
    when {
        step != AuthEntry.Step.Choose -> Unit
        token != null -> onToken(token)
        resultCode == AuthWebActivity.PHONE -> onCode?.invoke()
        resultCode == AuthWebActivity.USER_BACK -> back()
        else -> externalPageFailed()
    }
}

/**
 * One explicit press permits one page, even if Android tries to restart a dead Activity.
 * The token crosses a private Binder connection only, never an Intent or saved state.
 * The owner must also receive RESULT_OK before it can consume the token.
 */
internal class WebSignInTicket : Binder() {
    private var claimed = false
    private var closed = false
    private var pending: String? = null

    @Synchronized
    fun close(success: Boolean): String? {
        closed = true
        val result = pending
        pending = null
        return result.takeIf { success }
    }

    @Synchronized
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code != CLAIM && code != DELIVER) return super.onTransact(code, data, reply, flags)
        if (getCallingUid() != Process.myUid() || closed || reply == null) return false
        data.enforceInterface(PROTOCOL)
        if (code == CLAIM) {
            if (claimed) return false
            claimed = true
        } else {
            if (!claimed || pending != null) return false
            pending = data.readString()?.takeIf(String::isNotBlank) ?: return false
        }
        reply.writeNoException()
        return true
    }

    companion object {
        private const val PROTOCOL = "com.korenskoy.yandexmusic.auth.WebSignIn"
        private const val CLAIM = IBinder.FIRST_CALL_TRANSACTION
        private const val DELIVER = CLAIM + 1

        fun claim(ticket: IBinder): Boolean = send(ticket, CLAIM, null)
        fun deliver(ticket: IBinder, token: String): Boolean = send(ticket, DELIVER, token)

        private fun send(ticket: IBinder, code: Int, value: String?): Boolean {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            return try {
                data.writeInterfaceToken(PROTOCOL)
                if (value != null) data.writeString(value)
                if (!ticket.transact(code, data, reply, 0)) return false
                reply.readException()
                true
            } catch (_: RemoteException) {
                false
            } finally {
                reply.recycle()
                data.recycle()
            }
        }
    }
}
