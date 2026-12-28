package com.korenskoy.yandexmusic

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.JsonObject
import com.korenskoy.yandexmusic.data.dto.ResponseWrapper
import com.korenskoy.yandexmusic.data.history.ProgressQuery
import com.korenskoy.yandexmusic.domain.repository.AccountSession
import retrofit2.http.*
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import retrofit2.HttpException

internal interface ProbeSchema {
    @GET("non-music/bookshelf/liked?page=0&pageSize=50")
    suspend fun shelf(@Tag session: AccountSession): ResponseWrapper<JsonObject>

    @POST("streams/progress/sync")
    suspend fun progress(@Tag session: AccountSession, @Body query: ProgressQuery): ResponseWrapper<JsonObject>
}

/** Opt-in test profile only. No mutations, no exported account, history or track data. */
@RunWith(AndroidJUnit4::class)
class ListeningReadInstrumentedTest {
    @Test fun readOnlyContract() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("listeningProbe") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val entry = EntryPointAccessors.fromApplication(
            instrumentation.targetContext.applicationContext, ListeningProbeAccess::class.java
        )
        val sync = entry.listeningSync()
        val schema = entry.retrofit().create(ProbeSchema::class.java)
        fun shape(page: ResponseWrapper<JsonObject>): String {
            val result = page.result ?: return if (page.error != null) "rejected" else "no_result"
            val known = setOf("trackStreams", "lastSyncTimestamp", "title", "typeForFrom", "pager", "entities",
                "items", "albums", "tracks", "streams", "lastSync", "lastUpdate", "empty", "total")
            return result.keys.intersect(known).sorted().joinToString(",") + "_size_" + result.size
        }
        val owner = sync.session()
        assertNotNull("Profile needs online verification", owner)
        owner ?: return@runBlocking
        suspend fun check(name: String, request: suspend () -> String) {
            val result = try {
                request()
            } catch (e: HttpException) {
                "http_" + e.code()
            } catch (e: Exception) {
                e.javaClass.simpleName
            }
            instrumentation.sendStatus(0, Bundle().apply { putString("stream", "probe $name $result\n") })
        }
        check("shelf") {
            val response = sync.api.shelf(owner, 0, 50)
            when {
                response.error != null -> "rejected"
                response.result?.entities == null -> shape(schema.shelf(owner))
                response.result.entities.orEmpty().isEmpty() -> "empty"
                else -> "items"
            }
        }
        check("progress") {
            val points = sync.readProgress(owner)
            when {
                points == null -> shape(schema.progress(owner, ProgressQuery("1970-01-01T00:00:00.000Z", emptyList())))
                points.isEmpty() -> "empty"
                points.all { it.timestamp != null && it.finished != null } -> "timestamped"
                else -> "partial"
            }
        }
        check("history") {
            val response = sync.api.history(owner, 10)
            val tabs = response.result?.get("historyTabs")?.jsonArray
            when {
                response.error != null -> "rejected"
                tabs == null -> "missing"
                tabs.isEmpty() -> "empty"
                else -> "groups"
            }
        }
        owner.checkCurrent()
    }
}
