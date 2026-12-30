package com.korenskoy.yandexmusic.data.account

import com.korenskoy.yandexmusic.data.dto.AccountDto
import com.korenskoy.yandexmusic.data.dto.AccountStatusResponseDto
import com.korenskoy.yandexmusic.data.dto.AutoRenewableDto
import com.korenskoy.yandexmusic.data.dto.NonAutoRenewableDto
import com.korenskoy.yandexmusic.data.dto.PlusInfoDto
import com.korenskoy.yandexmusic.data.dto.SubscriptionDto
import com.korenskoy.yandexmusic.domain.model.PLUS_OFFLINE_GRACE_MS
import com.korenskoy.yandexmusic.domain.model.PLUS_PREEMPTIVE_REFRESH_MS
import com.korenskoy.yandexmusic.domain.model.UserAccount
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TDD reproduction for strict Yandex Plus verification (#23):
 * - unverified account (plusCheckedAt == 0L) cannot play offline/online;
 * - offline playback allowed only if verified <= 24h ago AND plusExpiresAt is in the future;
 * - AccountStatusResponseDto keeps account-only responses distinct from an explicit negative
 *   and extracts subscription status from subscription.autoRenewable / nonAutoRenewable.
 */
class PlusGateStrictTest {

    private val baseNow = 1_780_000_000_000L

    @Test
    fun strictVerifiedPlusRulesAcross24hGraceAndExpiry() {
        val unverified = UserAccount(uid = "10", token = "t", hasPlus = false, plusCheckedAt = 0L)
        assertTrue(unverified.isPlusUnverified)
        assertFalse("Unverified account must be blocked until server responds", unverified.hasVerifiedActivePlus(baseNow))

        val noPlus = UserAccount(uid = "10", token = "t", hasPlus = false, plusCheckedAt = baseNow)
        assertFalse(noPlus.hasVerifiedActivePlus(baseNow))

        val withinGrace = UserAccount(uid = "10", token = "t", hasPlus = true, plusCheckedAt = baseNow - PLUS_OFFLINE_GRACE_MS + 60_000L)
        assertTrue("Verified <= 24h ago must allow offline downloads", withinGrace.hasVerifiedActivePlus(baseNow))

        val expiredGrace = UserAccount(uid = "10", token = "t", hasPlus = true, plusCheckedAt = baseNow - PLUS_OFFLINE_GRACE_MS - 1L)
        assertFalse("Verified > 24h ago must be blocked until re-verified", expiredGrace.hasVerifiedActivePlus(baseNow))

        val expiredSubscription = UserAccount(
            uid = "10",
            token = "t",
            hasPlus = true,
            plusCheckedAt = baseNow,
            plusExpiresAt = baseNow - 1_000L
        )
        assertFalse("Expired plusExpiresAt must block playback immediately", expiredSubscription.hasVerifiedActivePlus(baseNow))

        val activeWithExpiry = UserAccount(
            uid = "10",
            token = "t",
            hasPlus = true,
            plusCheckedAt = baseNow,
            plusExpiresAt = baseNow + 86_400_000L
        )
        assertTrue(activeWithExpiry.hasVerifiedActivePlus(baseNow))
    }

    @Test
    fun accountStatusResolvesSubscriptionAndDistinguishesPartialResponses() {
        val noPlusNoSub = AccountStatusResponseDto(
            account = AccountDto(uid = JsonPrimitive("12345"), login = "user"),
            plus = null,
            subscription = null
        )
        val noPlusRes = noPlusNoSub.resolvePlusStatus(baseNow)
        assertFalse("Account metadata alone does not revoke a download", noPlusRes.known)
        val denied = noPlusNoSub.copy(plus = PlusInfoDto(hasPlus = false)).resolvePlusStatus(baseNow)
        assertTrue(denied.known)
        assertFalse(denied.hasPlus)
        assertFalse(noPlusRes.hasPlus)
        assertFalse(noPlusNoSub.copy(plus = PlusInfoDto()).resolvePlusStatus(baseNow).known)
        assertFalse(noPlusNoSub.copy(subscription = SubscriptionDto()).resolvePlusStatus(baseNow).known)
        val emptyEntry = SubscriptionDto(autoRenewable = listOf(AutoRenewableDto()))
        assertFalse(noPlusNoSub.copy(subscription = emptyEntry).resolvePlusStatus(baseNow).known)

        val autoRenewJson = """
            {
              "account": {"uid": 999, "login": "subuser"},
              "subscription": {
                "autoRenewable": [
                  {"expires": "2035-01-15T12:00:00Z", "finished": false}
                ]
              }
            }
        """.trimIndent()
        val parsedAuto = Json { ignoreUnknownKeys = true }.decodeFromString(AccountStatusResponseDto.serializer(), autoRenewJson)
        val autoRes = parsedAuto.resolvePlusStatus(baseNow)
        assertTrue(autoRes.known)
        assertTrue("Active autoRenewable subscription grants Plus even when plus block is omitted", autoRes.hasPlus)
        assertNotNull(autoRes.expiresAtMs)

        val finishedAuto = AccountStatusResponseDto(
            account = AccountDto(uid = JsonPrimitive("999")),
            plus = PlusInfoDto(hasPlus = false),
            subscription = SubscriptionDto(
                autoRenewable = listOf(AutoRenewableDto(expires = "2020-01-01T00:00:00Z", finished = true)),
                nonAutoRenewable = NonAutoRenewableDto(start = "2020-01-01T00:00:00Z", end = "2035-06-01T00:00:00+03:00")
            )
        )
        val nonAutoRes = finishedAuto.resolvePlusStatus(baseNow)
        assertTrue(nonAutoRes.known)
        assertTrue("Active nonAutoRenewable subscription grants Plus", nonAutoRes.hasPlus)
        assertNotNull(nonAutoRes.expiresAtMs)
    }

    @Test
    fun oldSavedUserAccountJsonWithoutPlusExpiresAtDecodesSafely() {
        val raw = """{"uid":"42","login":"legacy","token":"tok","hasPlus":true,"plusCheckedAt":1780000000000}"""
        val decoded = Json { ignoreUnknownKeys = true }.decodeFromString(UserAccount.serializer(), raw)
        assertEquals("42", decoded.uid)
        assertEquals(null, decoded.plusExpiresAt)
        assertTrue(decoded.hasVerifiedActivePlus(1780000000000L + 10_000L))
    }

    @Test
    fun preemptiveRefreshTriggersAt18HoursBefore24hGraceExpires() {
        val unverified = UserAccount(uid = "10", token = "t", hasPlus = true, plusCheckedAt = 0L)
        assertTrue(unverified.needsPreemptivePlusRefresh(baseNow))

        val fresh = UserAccount(uid = "10", token = "t", hasPlus = true, plusCheckedAt = baseNow - PLUS_PREEMPTIVE_REFRESH_MS + 60_000L)
        assertFalse(fresh.needsPreemptivePlusRefresh(baseNow))

        val due = UserAccount(uid = "10", token = "t", hasPlus = true, plusCheckedAt = baseNow - PLUS_PREEMPTIVE_REFRESH_MS)
        assertTrue(due.needsPreemptivePlusRefresh(baseNow))
        assertTrue("At 18h offline grace is still valid while background refresh runs", due.hasVerifiedActivePlus(baseNow))
    }
}
