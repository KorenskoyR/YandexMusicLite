package com.korenskoy.yandexmusic.domain.model

import com.korenskoy.yandexmusic.data.network.TimeSync
import kotlinx.serialization.Serializable

/** Verification window for streams, new downloads and the road reserve. Explicit downloads use their own deadline. */
const val PLUS_OFFLINE_GRACE_MS = 24L * 60L * 60L * 1000L

/** Preemptive background Plus refresh window (18h) so continuous head-unit sessions renew before 24h expiry. */
const val PLUS_PREEMPTIVE_REFRESH_MS = 18L * 60L * 60L * 1000L

/** Only for an existing offline download with no server-supplied expiry. */
internal const val DOWNLOAD_GRACE_MS = 14L * PLUS_OFFLINE_GRACE_MS

@Serializable
data class UserAccount(
    val uid: String,
    val login: String = "",
    val displayName: String = "",
    val token: String,
    val avatarUrl: String? = null,
    val lastActiveTimestamp: Long = System.currentTimeMillis(),
    val hasPlus: Boolean = false,
    /** When the server last said whether the account has Plus; 0 — never (an old account, no answer yet). */
    val plusCheckedAt: Long = 0L,
    /** Subscription expiration timestamp in epoch millis when reported by the server, or null if omitted. */
    val plusExpiresAt: Long? = null,
    /** Local activation only. Never grants access to streams, downloads or cached catalogue tracks. */
    val activatedWithPlus: Boolean = false
) {
    /**
     * The server has said there is no Plus. Never true without a clear answer — no network
     * or an answer without the "plus" part keeps what was known, so a subscriber is not locked out by a failure.
     */
    val plusMissing: Boolean
        get() = plusCheckedAt > 0L && !hasPlus

    /** Upgrade old profiles using only a positive verification while the subscription was still valid. */
    val activated: Boolean
        get() = hasRealUid && (activatedWithPlus ||
            (hasPlus && plusCheckedAt > 0L && (plusExpiresAt == null || plusExpiresAt > plusCheckedAt)))

    fun allowsPlayback(personal: Boolean, station: Boolean, nowMs: Long = TimeSync.currentTimeMillis()): Boolean =
        hasRealUid && (hasVerifiedActivePlus(nowMs) || (activated && (personal || station)))

    internal val downloadDeadlineMs: Long
        get() = plusExpiresAt ?: (plusCheckedAt + DOWNLOAD_GRACE_MS)

    /** The caller must also check the source, the current profile's index and the file itself. */
    fun hasDownloadAccess(nowMs: Long = TimeSync.currentTimeMillis()): Boolean =
        hasRealUid && hasPlus && plusCheckedAt > 0L && nowMs >= plusCheckedAt &&
            nowMs < downloadDeadlineMs

    /** True until the server has confirmed subscription status at least once. */
    val isPlusUnverified: Boolean
        get() = plusCheckedAt <= 0L

    /** True when the 24h offline verification grace period has elapsed. */
    fun isPlusGraceExpired(nowMs: Long = TimeSync.currentTimeMillis()): Boolean =
        plusCheckedAt <= 0L || (nowMs - plusCheckedAt) > PLUS_OFFLINE_GRACE_MS

    /** True when the server reported an expiration timestamp that has already passed. */
    fun isPlusSubscriptionExpired(nowMs: Long = TimeSync.currentTimeMillis()): Boolean =
        plusExpiresAt != null && plusExpiresAt <= nowMs

    /** Strict Plus check: active subscription, verified online within the last 24 hours, and not expired. */
    fun hasVerifiedActivePlus(nowMs: Long = TimeSync.currentTimeMillis()): Boolean =
        hasPlus && !isPlusGraceExpired(nowMs) && !isPlusSubscriptionExpired(nowMs)

    /** True when the subscription status should be silently refreshed in background (>= 18h since last check). */
    fun needsPreemptivePlusRefresh(nowMs: Long = TimeSync.currentTimeMillis()): Boolean =
        plusCheckedAt <= 0L || (nowMs - plusCheckedAt) >= PLUS_PREEMPTIVE_REFRESH_MS

    /**
     * False until the server has told who this is: right after sign-in the account carries a provisional
     * "temp_..." id, and an account from the old single-token storage carries "me". The server does not
     * accept either in the address of a playlist.
     */
    val hasRealUid: Boolean
        get() = isRealUid(uid)

    companion object {
        fun isRealUid(uid: String?): Boolean =
            !uid.isNullOrBlank() && uid != "me" && uid != "default" && !uid.startsWith("temp_")
    }

    /**
     * Sanitized user folder name suitable for directory paths in Android filesystem:
     * e.g. "roman_korenskoy" or "user123".
     */
    val folderName: String
        get() {
            val baseName = login.ifBlank { displayName }.ifBlank { uid }
            val sanitized = baseName.replace(Regex("[^a-zA-Z0-9а-яА-Я_-]"), "_").trim('_')
            return sanitized.ifBlank { "user_$uid" }.take(40)
        }
}
