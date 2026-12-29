package com.korenskoy.yandexmusic.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.rules.ExternalResource

/** A Robolectric application gets a new directory per test, but the process-wide delegate
 * can still point at an earlier test. Keep both the file and its readers in this test. */
class SettingsStoreRule : ExternalResource() {
    private var job = SupervisorJob()
    val scope get() = CoroutineScope(job + Dispatchers.IO)
    lateinit var store: DataStore<Preferences>
        private set

    override fun before() = openStore()

    private fun openStore() {
        val file = ApplicationProvider.getApplicationContext<Context>().preferencesDataStoreFile("settings")
        store = PreferenceDataStoreFactory.create(scope = scope) { file }
    }

    /** Reopen the same file after the first writer and its subscribers have finished. */
    suspend fun reopen() {
        job.cancelAndJoin()
        job = SupervisorJob()
        openStore()
    }

    override fun after() = runBlocking { job.cancelAndJoin() }
}
