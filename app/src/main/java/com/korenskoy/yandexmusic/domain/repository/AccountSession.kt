package com.korenskoy.yandexmusic.domain.repository

import com.korenskoy.yandexmusic.domain.model.UserAccount
import kotlinx.coroutines.CancellationException
import java.io.IOException

/** An opaque, process-local request tag. Never serialize or log credentials. */
class AccountSession private constructor(
    private val auth: AuthRepository,
    private val account: UserAccount?,
    private val generation: Long,
    private val valid: () -> Boolean
) {
    val folder = account?.folderName ?: "default"
    val uid = if (account?.hasRealUid == true) account.uid else "me"

    fun current(): Boolean = synchronized(auth) {
        val active = auth.getActiveAccount()
        valid() && generation == auth.sessionGeneration && active?.uid == account?.uid && active?.token == account?.token
    }

    fun checkCurrent() {
        if (!current()) throw CancellationException("Account changed")
    }

    /** A provisional identity may learn its server UID, without crossing a sign-in boundary. */
    internal fun resolved(uid: String): AccountSession = synchronized(auth) {
        if (current()) return this
        val active = auth.getActiveAccount()
        val provisional = account?.takeUnless { it.hasRealUid } ?: throw CancellationException("Not provisional")
        if (!valid() || generation != auth.sessionGeneration) throw CancellationException("Account changed")
        if (active == null || active.uid != uid || active.token != provisional.token) {
            throw CancellationException("Identity changed")
        }
        AccountSession(auth, active, generation, valid)
    }

    internal fun requestToken(source: AuthRepository): String {
        if (source !== auth || !current()) throw IOException("Account changed")
        return account?.token?.takeIf { it.isNotBlank() } ?: throw IOException("No session")
    }

    companion object {
        /** Local files may predate sign-in. This snapshot can never authorize an anonymous request. */
        fun local(auth: AuthRepository): AccountSession = synchronized(auth) {
            AccountSession(auth, auth.getActiveAccount(), auth.sessionGeneration) { true }
        }

        fun capture(auth: AuthRepository, valid: () -> Boolean = { true }): AccountSession? =
            synchronized(auth) {
                val account = auth.getActiveAccount()?.takeIf { it.token.isNotBlank() } ?: return null
                AccountSession(auth, account, auth.sessionGeneration, valid)
            }
    }
}
