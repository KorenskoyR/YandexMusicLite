package com.korenskoy.yandexmusic.data.network

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Compensates local system clock skew (common on car head units without GPS/NTP fix)
 * using the HTTP `Date` header returned by Yandex API servers so HMAC signatures stay valid.
 */
object TimeSync {
    @Volatile
    var serverTimeOffsetSec: Long = 0L
        private set

    @Volatile
    var hasSynced: Boolean = false
        private set

    private val httpDateFormats = object : ThreadLocal<List<SimpleDateFormat>>() {
        override fun initialValue(): List<SimpleDateFormat> {
            val gmt = TimeZone.getTimeZone("GMT")
            return listOf(
                SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply { timeZone = gmt },
                SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply { timeZone = gmt },
                SimpleDateFormat("EEEE, dd-MMM-yy HH:mm:ss zzz", Locale.US).apply { timeZone = gmt }
            )
        }
    }

    fun currentTimestampSec(nowMs: Long = System.currentTimeMillis()): Long =
        (nowMs / 1000L) + serverTimeOffsetSec

    fun currentTimeMillis(nowMs: Long = System.currentTimeMillis()): Long =
        nowMs + serverTimeOffsetSec * 1000L

    fun updateFromHttpDate(dateHeader: String?, localNowMs: Long = System.currentTimeMillis()) {
        if (dateHeader.isNullOrBlank()) return
        val trimmed = dateHeader.trim()
        val formats = httpDateFormats.get().orEmpty()
        for (fmt in formats) {
            val parsedMs = runCatching { fmt.parse(trimmed)?.time }.getOrNull()
            if (parsedMs != null) {
                serverTimeOffsetSec = (parsedMs - localNowMs) / 1000L
                hasSynced = true
                return
            }
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun resetForTest() {
        serverTimeOffsetSec = 0L
        hasSynced = false
    }
}
