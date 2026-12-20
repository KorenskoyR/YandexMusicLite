package com.korenskoy.yandexmusic.presentation

import com.korenskoy.yandexmusic.data.download.Drive
import com.korenskoy.yandexmusic.data.download.RemovableDrives
import com.korenskoy.yandexmusic.presentation.auth.signInPageKey
import com.korenskoy.yandexmusic.presentation.auth.signInStartedOver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rules behind 1.14.4's additions: the car's layout lying down, a sign-in page that starts over, a drive by hand. */
class Rules1144Test {

    // --- «В авто» lying on a wide head unit ---

    /** 1920×720 at a large interface scale: the room the car screen gets, a little under the full three columns. */
    private val nearEdge = 1657f to 536f

    // --- Sign-in page that starts over ---

    @Test
    fun aSignInPageIsKnownByItsHostAndPath() {
        assertEquals("passport.yandex.ru/auth", signInPageKey("https://passport.yandex.ru/auth/?retpath=x&origin=y"))
        assertEquals("passport.yandex.ru/auth/welcome", signInPageKey("https://passport.yandex.ru/auth/welcome?x=1#z"))
        assertNull("the OAuth address only passes on", signInPageKey("https://oauth.yandex.ru/authorize?response_type=token"))
        assertNull(signInPageKey("about:blank"))
        assertNull(signInPageKey("data:text/html,x"))
        assertNull(signInPageKey(null))
    }

    @Test
    fun startingOverCountsOnlyAfterTheUserDidSomething() {
        val start = "passport.yandex.ru/auth"
        assertFalse("the first load", signInStartedOver(start, start, touched = false))
        assertTrue(signInStartedOver(start, start, touched = true))
        assertFalse("a step further is no reset", signInStartedOver(start, "passport.yandex.ru/auth/welcome", touched = true))
        assertFalse(signInStartedOver(null, start, touched = true))
    }

    // --- A flash drive without the system's folder window ---

    private val drives = listOf(
        Drive("/storage/1A2B-3C4D/Android/data/app/files", "USB-накопитель", usb = true, freeBytes = 1L),
        Drive("/storage/6266-080C/Android/data/app/files", "SD-карта", usb = false, freeBytes = 2L)
    )

    @Test
    fun aFlashDriveIsToldFromACard() {
        assertTrue(RemovableDrives.isUsb("USB-накопитель SanDisk", "/storage/1A2B-3C4D"))
        assertTrue(RemovableDrives.isUsb(null, "/mnt/usb_storage/USB_DISK0"))
        assertFalse(RemovableDrives.isUsb("SD-карта", "/storage/6266-080C"))
        assertEquals("/storage/1A2B-3C4D", RemovableDrives.volumeRoot(drives[0].path))
        assertTrue(RemovableDrives.isAppFolder(drives[0].path))
        assertFalse(RemovableDrives.isAppFolder("/mnt/usb_storage/USB_DISK0/YandexMusicLite"))
    }
}
