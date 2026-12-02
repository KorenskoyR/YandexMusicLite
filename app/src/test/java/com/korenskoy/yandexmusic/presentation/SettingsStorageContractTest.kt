package com.korenskoy.yandexmusic.presentation

import com.korenskoy.yandexmusic.data.download.Drive
import com.korenskoy.yandexmusic.data.download.StorageStatus
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager.Place
import com.korenskoy.yandexmusic.presentation.main.components.StorageHintKind
import com.korenskoy.yandexmusic.presentation.main.components.resolveStorageHintKind
import com.korenskoy.yandexmusic.presentation.main.components.shouldShowNoDriveBanner
import com.korenskoy.yandexmusic.presentation.main.components.shouldShowReserveOnDrive
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exhaustive contract check across all 32 boolean flag combinations for storage settings UI. */
class SettingsStorageContractTest {

    @Test
    fun all32StorageCombinationsHoldGlobalUiInvariants() {
        val bools = listOf(false, true)
        var combos = 0
        for (onCard in bools) {
            for (onUsb in bools) {
                for (pickerAvailable in bools) {
                    for (cardAvailable in bools) {
                        for (usbAvailable in bools) {
                            combos++
                            val status = StorageStatus(
                                cardAvailable = cardAvailable,
                                onCard = onCard && !onUsb,
                                cardFreeBytes = if (cardAvailable) 14_100_000_000L else 0L,
                                onUsb = onUsb,
                                usbChosen = onUsb || usbAvailable,
                                usbAvailable = usbAvailable,
                                usbFreeBytes = if (usbAvailable) 32_000_000_000L else 0L,
                                pickerAvailable = pickerAvailable,
                                drives = if (cardAvailable) listOf(Drive("/storage/1A2B/Android/data/app/files", "SD", false, 14_100_000_000L)) else emptyList(),
                                cardPath = if (cardAvailable) "/storage/1A2B/Android/data/app/files" else null,
                                internalFreeBytes = 0L
                            )

                            // 1. noDrive must NEVER be shown when pickerAvailable == true
                            if (pickerAvailable) {
                                assertFalse("pickerAvailable=true must suppress noDrive banner", shouldShowNoDriveBanner(status))
                            }

                            // 2. When Place.INTERNAL is selected, NEVER emit SD-card / direct-drive card labels
                            val hint = resolveStorageHintKind(status, noPicker = false)
                            if (status.place == Place.INTERNAL) {
                                assertNotEquals(StorageHintKind.CARD_DEFAULT, hint)
                                assertNotEquals(StorageHintKind.CARD_DRIVE_APP, hint)
                                assertNotEquals(StorageHintKind.CARD_DRIVE_DIRECT, hint)
                                assertNotEquals(StorageHintKind.CARD_MISSING, hint)
                            }

                            // 3. SAF-only USB without cardAvailable or existing reserveOnDrive must NOT advertise File-based reserve toggle
                            if (!cardAvailable) {
                                assertFalse(shouldShowReserveOnDrive(status, reserveMb = 300, reserveOnDrive = false))
                                assertTrue(shouldShowReserveOnDrive(status, reserveMb = 300, reserveOnDrive = true))
                            }
                        }
                    }
                }
            }
        }
        assertTrue(combos == 32)
    }
}
