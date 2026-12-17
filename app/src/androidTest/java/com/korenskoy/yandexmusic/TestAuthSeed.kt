package com.korenskoy.yandexmusic

import android.content.Context
import androidx.core.content.edit
import com.korenskoy.yandexmusic.domain.model.UserAccount
import dagger.hilt.android.EntryPointAccessors

/** Seeds a verified Plus test account into the live singleton [AuthRepository] and cleans it up cleanly. */
internal object TestAuthSeed {
    const val FAKE_TOKEN = "y0_instrumentation_fake_token"
    const val DEFAULT_UID = "990000001"
    const val DEFAULT_DISPLAY_NAME = "Яндекс Аккаунт"
    private const val PLUS_VALIDITY_MS = 7L * 24L * 60L * 60L * 1000L
    private val PREF_NAMES = listOf("auth_secure", "auth_prefs", "auth_prefs_fallback")

    fun seedVerifiedPlusAccount(
        context: Context,
        token: String = FAKE_TOKEN,
        uid: String = DEFAULT_UID,
        displayName: String = DEFAULT_DISPLAY_NAME
    ): UserAccount {
        val now = System.currentTimeMillis()
        val account = UserAccount(
            uid = uid,
            login = "",
            displayName = displayName,
            token = token,
            lastActiveTimestamp = now,
            hasPlus = true,
            plusCheckedAt = now,
            plusExpiresAt = now + PLUS_VALIDITY_MS
        )
        val appCtx = context.applicationContext
        EntryPointAccessors.fromApplication(
            appCtx,
            DebugAuthEntryPoint::class.java
        ).authRepository().saveOrUpdateAccount(account)
        flushPrefs(appCtx)
        return account
    }

    fun clearAccounts(context: Context) {
        val appCtx = context.applicationContext
        runCatching {
            EntryPointAccessors.fromApplication(
                appCtx,
                DebugAuthEntryPoint::class.java
            ).authRepository().clearAllAccounts()
        }
        // Clear via edit(commit = true) instead of deleteSharedPreferences() so the live
        // AuthRepositoryImpl singleton keeps pointing at the same SharedPreferencesImpl instance.
        for (name in PREF_NAMES) {
            appCtx.getSharedPreferences(name, Context.MODE_PRIVATE).edit(commit = true) { clear() }
        }
    }

    private fun flushPrefs(appCtx: Context) {
        for (name in PREF_NAMES) {
            appCtx.getSharedPreferences(name, Context.MODE_PRIVATE).edit(commit = true) {}
        }
    }
}
