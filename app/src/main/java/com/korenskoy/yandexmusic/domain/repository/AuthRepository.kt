package com.korenskoy.yandexmusic.domain.repository

import com.korenskoy.yandexmusic.domain.model.UserAccount
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface AuthRepository {
    /** Changes at sign-in, switch and sign-out, even when the same credentials are used again. */
    val sessionGeneration: Long get() = 0L

    fun getToken(): String?
    fun saveToken(token: String)
    fun isAuthorized(): Flow<Boolean>
    fun clearToken()

    fun getActiveAccount(): UserAccount?
    fun getAllAccounts(): List<UserAccount>
    fun saveOrUpdateAccount(account: UserAccount)
    /**
     * Atomically updates the account matching both [expectedUid] and [expectedToken] if it is still stored,
     * returning the updated account or null when it was removed or its token rotated meanwhile.
     */
    fun updateAccountIfPresent(
        expectedUid: String,
        expectedToken: String,
        transform: (UserAccount) -> UserAccount
    ): UserAccount? {
        val current = getAllAccounts().firstOrNull { it.uid == expectedUid && it.token == expectedToken } ?: return null
        val updated = transform(current)
        saveOrUpdateAccount(updated)
        return updated
    }
    fun switchAccount(uid: String): Boolean
    fun removeAccount(uid: String): UserAccount?
    fun clearAllAccounts()

    val activeAccount: StateFlow<UserAccount?>
    val allAccounts: StateFlow<List<UserAccount>>
    val defaultAccountUid: StateFlow<String?>

    fun getDefaultAccountUid(): String?
    fun setDefaultAccountUid(uid: String?)
}
