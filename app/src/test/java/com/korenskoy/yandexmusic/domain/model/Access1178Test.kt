package com.korenskoy.yandexmusic.domain.model

import org.junit.Assert.*
import org.junit.Test

class Access1178Test {
    private val now = 500_000_000L
    private val fresh = UserAccount("101", token = "test", hasPlus = true, plusCheckedAt = now)

    @Test fun expiredProfilesRetainOnlyOwnedFilesAndRadio() {
        for (expired in listOf(
            fresh.copy(plusCheckedAt = now - PLUS_OFFLINE_GRACE_MS - 1),
            fresh.copy(plusCheckedAt = now - 100, plusExpiresAt = now),
            fresh.copy(hasPlus = false, activatedWithPlus = true)
        )) {
            assertTrue(expired.activated)
            assertFalse(expired.allowsPlayback(false, false, now))
            assertTrue(expired.allowsPlayback(true, false, now))
            assertTrue(expired.allowsPlayback(false, true, now))
        }
        assertTrue(fresh.allowsPlayback(false, false, now))
    }

    @Test fun firstUseAndUnresolvedAccountsCannotBorrowAccess() {
        for (newProfile in listOf(fresh.copy(uid = "202", hasPlus = false),
            fresh.copy(plusCheckedAt = 0), fresh.copy(plusExpiresAt = now),
            fresh.copy(uid = "me"), fresh.copy(uid = "temp_1", activatedWithPlus = true))) {
            assertFalse(newProfile.activated)
            assertFalse(newProfile.allowsPlayback(true, false, now))
            assertFalse(newProfile.allowsPlayback(false, true, now))
        }
    }

    @Test fun downloadAccessHasItsOwnDeadlineButNeverRenewsTheCatalogue() {
        val day = 86_400_000L
        val week = now + 7 * day
        assertTrue(fresh.hasVerifiedActivePlus(now + day))
        assertFalse(fresh.hasVerifiedActivePlus(now + day + 1))
        assertTrue(fresh.hasDownloadAccess(week))
        assertFalse(fresh.allowsPlayback(false, false, week))
        assertTrue(fresh.hasDownloadAccess(now + 14 * day - 1))
        assertFalse(fresh.hasDownloadAccess(now + 14 * day))
        for (limit in listOf(now + day / 2, week, now + 31 * day)) {
            val dated = fresh.copy(plusExpiresAt = limit)
            assertTrue(dated.hasDownloadAccess(limit - 1))
            assertFalse(dated.hasDownloadAccess(limit))
        }
        assertFalse(fresh.copy(hasPlus = false, activatedWithPlus = true).hasDownloadAccess(week))
        assertFalse(fresh.copy(plusCheckedAt = 0L).hasDownloadAccess(week))
        assertFalse(fresh.copy(uid = "temp_42").hasDownloadAccess(week))
        assertFalse(fresh.hasDownloadAccess(now - 1))
    }
}
