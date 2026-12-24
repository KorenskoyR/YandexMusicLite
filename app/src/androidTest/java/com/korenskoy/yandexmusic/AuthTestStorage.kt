package com.korenskoy.yandexmusic

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import androidx.test.platform.app.InstrumentationRegistry

/**
 * Keep the real preference implementation, filenames and migration checks, but away from the
 * running Application and its auth singleton. Only synthetic data may be written here.
 */
internal class AuthTestStorage private constructor(storage: Context) : ContextWrapper(storage) {
    // The legacy preference library uses applicationContext, whereas the repository checks
    // applicationInfo.dataDir for XML files. Both must point at this same test store.
    override fun getApplicationContext(): Context = this

    override fun getApplicationInfo(): ApplicationInfo =
        ApplicationInfo(baseContext.applicationInfo).apply { dataDir = baseContext.dataDir.absolutePath }

    fun reset() {
        for (name in listOf("auth_secure", "auth_prefs", "auth_prefs_fallback", "qa_auth_restart")) {
            val prefs = getSharedPreferences(name, MODE_PRIVATE)
            // Deleting an XML file while an earlier apply() is pending can recreate it later.
            check(prefs.edit().clear().commit()) { "Could not drain pending writes for $name" }
            check(deleteSharedPreferences(name)) { "Could not remove test file $name" }
        }
    }

    companion object {
        fun create(): AuthTestStorage {
            val target = InstrumentationRegistry.getInstrumentation().targetContext
            val storage = target.createDeviceProtectedStorageContext()
            check(storage.dataDir.canonicalFile != target.dataDir.canonicalFile) {
                "Refusing to use the live auth directory for instrumentation"
            }
            return AuthTestStorage(storage)
        }
    }
}
