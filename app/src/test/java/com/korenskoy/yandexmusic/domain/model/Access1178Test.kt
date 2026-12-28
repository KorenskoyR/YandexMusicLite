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
}
