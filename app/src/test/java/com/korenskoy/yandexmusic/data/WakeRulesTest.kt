package com.korenskoy.yandexmusic.data

import android.content.Intent
import android.os.BatteryManager
import com.korenskoy.yandexmusic.data.start.WakeRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The starts and wakings that open the app with «Запуск с устройством», head-unit detection, and throttle rules. */
class WakeRulesTest {

    @Test
    fun phoneScreenLockMustNotPauseForUnknownBatteryTechnologyOrVoltage() {
        for ((technology, voltage) in listOf("LiIon" to 4130, "" to 4140, null to -1, "Li-ion" to 8200)) {
            assertFalse(
                "SCREEN_OFF on a discharging phone: $technology, $voltage mV",
                WakeRules.isLikelyHeadUnit(
                    batteryPresent = true,
                    voltageMv = voltage,
                    batteryTechnology = technology,
                    batteryStatus = BatteryManager.BATTERY_STATUS_DISCHARGING,
                    isAutomotive = false,
                    isCarUiMode = false,
                    batteryLevel = 52,
                    batteryPlugged = 0,
                    hasTelephony = true
                )
            )
        }
    }

    @Test
    fun aModemAloneDoesNotTurnAFakeHeadUnitBatteryIntoAPhone() {
        assertTrue(
            WakeRules.isLikelyHeadUnit(
                batteryPresent = true,
                voltageMv = 0,
                batteryTechnology = "",
                batteryStatus = BatteryManager.BATTERY_STATUS_UNKNOWN,
                isAutomotive = false,
                isCarUiMode = false,
                batteryLevel = 100,
                batteryPlugged = BatteryManager.BATTERY_PLUGGED_AC,
                hasTelephony = true
            )
        )
    }

    @Test
    fun chargingWifiTabletWithDualCellBatteryIsNotAHeadUnit() {
        assertFalse(
            WakeRules.isLikelyHeadUnit(
                batteryPresent = true,
                voltageMv = 8320,
                batteryTechnology = null,
                batteryStatus = BatteryManager.BATTERY_STATUS_CHARGING,
                isAutomotive = false,
                isCarUiMode = false,
                batteryLevel = 85,
                batteryPlugged = BatteryManager.BATTERY_PLUGGED_USB,
                hasTelephony = false
            )
        )
    }

    @Test
    fun pinnedFiveVoltBatteryOnAnLteHeadUnitRemainsASleepSignal() {
        assertTrue(
            WakeRules.isLikelyHeadUnit(
                batteryPresent = true, voltageMv = 5000, batteryTechnology = "Li-ion",
                batteryStatus = BatteryManager.BATTERY_STATUS_FULL, isAutomotive = false,
                isCarUiMode = false, batteryLevel = 100, batteryPlugged = BatteryManager.BATTERY_PLUGGED_AC,
                hasTelephony = true
            )
        )
    }

    @Test
    fun theBootsAndTheIgnitionsOfTheUnitsAreStarts() {
        val expectedVendor = listOf(
            "com.fyt.boot.ACCON",
            "com.glsx.boot.ACCON",
            "com.cayboy.action.ACC_ON",
            "com.carboy.action.ACC_ON",
            "com.xyauto.broadcast.ACC_ON",
            "com.ts.MainUI.ACC_ON",
            "com.qf.action.ACC_ON",
            "com.microntek.bootcheck",
            "com.hct.boot",
            "com.forfan.accon",
            "com.tw.acc.on",
            "com.dudu.acc.on",
            "com.autochips.acc.on",
            "com.syu.ms.accon"
        )
        for (action in listOf(
            "android.intent.action.BOOT_COMPLETED",
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            "android.intent.action.ACTION_BOOT_IPO",
            "SCREEN_ON",
            Intent.ACTION_USER_PRESENT
        ) + expectedVendor) {
            assertTrue(action, WakeRules.isStart(action))
        }
        for (action in expectedVendor) {
            assertTrue("$action must be in MANIFEST_VENDOR_WAKES", action in WakeRules.MANIFEST_VENDOR_WAKES)
        }
        assertTrue(Intent.ACTION_USER_PRESENT in WakeRules.VENDOR_WAKES)
        assertFalse(Intent.ACTION_USER_PRESENT in WakeRules.MANIFEST_VENDOR_WAKES)
        assertFalse(Intent.ACTION_SCREEN_ON in WakeRules.MANIFEST_VENDOR_WAKES)
        assertFalse(WakeRules.isStart("android.intent.action.TIME_TICK"))
        assertFalse(WakeRules.isStart(null))
        assertEquals(60_000L, WakeRules.LONG_SLEEP_MS)
    }

    @Test
    fun oneStartOpensTheAppOnce() {
        assertTrue(WakeRules.opens(now = 100_000, lastAt = 0))
        assertFalse(WakeRules.opens(now = 130_000, lastAt = 100_000))
        assertTrue(WakeRules.opens(now = 100_000 + WakeRules.ONCE_PER_MS, lastAt = 100_000))
    }

    @Test
    fun headUnitDetectionHandlesFakeHalWithoutMisclassifyingPhonesOrAndroidAuto() {
        // Real Pixel phone on battery
        assertFalse(
            WakeRules.isLikelyHeadUnit(
                batteryPresent = true,
                voltageMv = 4150,
                batteryTechnology = "Li-ion",
                batteryStatus = BatteryManager.BATTERY_STATUS_DISCHARGING,
                isAutomotive = false,
                isCarUiMode = false,
                batteryLevel = 74,
                batteryPlugged = 0,
                hasTelephony = true
            )
        )
        // Phone in Android Auto plugged in at 100%
        assertFalse(
            WakeRules.isLikelyHeadUnit(
                batteryPresent = true,
                voltageMv = 4300,
                batteryTechnology = "li-po",
                batteryStatus = BatteryManager.BATTERY_STATUS_FULL,
                isAutomotive = false,
                isCarUiMode = true,
                batteryLevel = 100,
                batteryPlugged = BatteryManager.BATTERY_PLUGGED_USB,
                hasTelephony = true
            )
        )
        // SM-T725 LTE tablet plugged at 100%
        assertFalse(
            WakeRules.isLikelyHeadUnit(
                batteryPresent = true,
                voltageMv = 4200,
                batteryTechnology = "LI-POLY",
                batteryStatus = BatteryManager.BATTERY_STATUS_CHARGING,
                isAutomotive = false,
                isCarUiMode = false,
                batteryLevel = 100,
                batteryPlugged = BatteryManager.BATTERY_PLUGGED_AC,
                hasTelephony = true
            )
        )
        // Wi-Fi tablet charging at 85% with LiFePO4 (case-insensitive)
        assertFalse(
            WakeRules.isLikelyHeadUnit(
                batteryPresent = true,
                voltageMv = 3600,
                batteryTechnology = "lifepo4",
                batteryStatus = BatteryManager.BATTERY_STATUS_CHARGING,
                isAutomotive = false,
                isCarUiMode = false,
                batteryLevel = 85,
                batteryPlugged = BatteryManager.BATTERY_PLUGGED_AC,
                hasTelephony = false
            )
        )
        // Fake-HAL head unit / TBox with 4200 mV and blank tech
        assertTrue(
            WakeRules.isLikelyHeadUnit(
                batteryPresent = true,
                voltageMv = 4200,
                batteryTechnology = "",
                batteryStatus = BatteryManager.BATTERY_STATUS_UNKNOWN,
                isAutomotive = false,
                isCarUiMode = false,
                batteryLevel = 100,
                batteryPlugged = BatteryManager.BATTERY_PLUGGED_AC,
                hasTelephony = false
            )
        )
        // Fake-HAL head unit / TBox pinned at 4000 mV, Li-ion, 100%, AC, no telephony
        assertTrue(
            WakeRules.isLikelyHeadUnit(
                batteryPresent = true,
                voltageMv = 4000,
                batteryTechnology = "Li-ion",
                batteryStatus = BatteryManager.BATTERY_STATUS_FULL,
                isAutomotive = false,
                isCarUiMode = false,
                batteryLevel = 100,
                batteryPlugged = BatteryManager.BATTERY_PLUGGED_AC,
                hasTelephony = false
            )
        )
        // Wi-Fi tablet charging at 85% with Li-polymer (case-insensitive)
        assertFalse(
            WakeRules.isLikelyHeadUnit(
                batteryPresent = true,
                voltageMv = 4050,
                batteryTechnology = "Li-polymer",
                batteryStatus = BatteryManager.BATTERY_STATUS_CHARGING,
                isAutomotive = false,
                isCarUiMode = false,
                batteryLevel = 85,
                batteryPlugged = BatteryManager.BATTERY_PLUGGED_AC,
                hasTelephony = false
            )
        )
        // AAOS unit with cellular modem is still a head unit
        assertTrue(
            WakeRules.isLikelyHeadUnit(
                batteryPresent = true,
                voltageMv = 4200,
                batteryTechnology = "Li-ion",
                batteryStatus = BatteryManager.BATTERY_STATUS_FULL,
                isAutomotive = true,
                isCarUiMode = true,
                batteryLevel = 50,
                batteryPlugged = BatteryManager.BATTERY_PLUGGED_AC,
                hasTelephony = true
            )
        )
    }
}
