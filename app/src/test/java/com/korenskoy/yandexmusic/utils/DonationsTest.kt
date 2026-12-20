package com.korenskoy.yandexmusic.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The support details are exactly the owner's: a typo in a wallet address would send money nowhere. */
class DonationsTest {

    @Test
    fun theWalletIsAValidTronAddress() {
        assertTrue(Donations.isTronAddress(Donations.USDT_TRC20))
        assertEquals("TSRm6hdTAE7xPrMsgh7ockVygVA5ah21GB", Donations.USDT_TRC20)
    }

    @Test
    fun aTypoBreaksTheAddress() {
        // Leading "T" lost
        assertFalse(Donations.isTronAddress("SRm6hdTAE7xPrMsgh7ockVygVA5ah21GB"))
        // One letter changed, one swapped, one cut
        assertFalse(Donations.isTronAddress("TSRm6hdTAE7xPrMsgh7ockVygVA5ah21GC"))
        assertFalse(Donations.isTronAddress("TSRm6hdTAE7xPrMsgh7ockVygVA5ah21BG"))
        assertFalse(Donations.isTronAddress("TSRm6hdTAE7xPrMsgh7ockVygVA5ah21G"))
        // Not Base58 at all, and empty
        assertFalse(Donations.isTronAddress("TSRm6hdTAE7xPrMsgh7ockVygVA5ah20GB"))
        assertFalse(Donations.isTronAddress(""))
    }

    @Test
    fun theFundraiserIsTheOwnersPage() {
        assertEquals("https://yoomoney.ru/fundraise/1LGNB9FPDB3.261112", Donations.YOOMONEY_URL)
    }
}
