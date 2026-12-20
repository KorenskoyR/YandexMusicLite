package com.korenskoy.yandexmusic.data.download


/**
 * A removable drive (a flash drive or an SD card) the app may write to by itself, without the system's folder
 * window: [path] is the app's own folder on it.
 */
data class Drive(val path: String, val label: String, val usb: Boolean, val freeBytes: Long)

/** Android-managed removable storage metadata. */
object RemovableDrives {
    private const val APP_DIR = "/Android/data/"

    /** "/storage/1A2B-3C4D/Android/data/<app>/files" → "/storage/1A2B-3C4D": where the drive itself starts. */
    fun volumeRoot(appDir: String): String = appDir.substringBefore(APP_DIR)

    /** The app's own folder on a drive goes away with the app: the settings say so. */
    fun isAppFolder(path: String): Boolean = path.contains(APP_DIR)

    /** A flash drive, by the system's own name for it or by its mount point ("/mnt/usb_storage", "/storage/usbotg"). */
    fun isUsb(description: String?, path: String): Boolean =
        description?.contains("USB", ignoreCase = true) == true ||
            path.contains("usb", ignoreCase = true) ||
            path.contains("udisk", ignoreCase = true) ||
            path.contains("otg", ignoreCase = true) ||
            path.contains("mass_storage", ignoreCase = true)
}
