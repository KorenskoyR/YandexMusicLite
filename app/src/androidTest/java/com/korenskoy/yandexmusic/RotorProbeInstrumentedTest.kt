package com.korenskoy.yandexmusic

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.dto.ResponseWrapper
import com.korenskoy.yandexmusic.data.dto.RotorSessionNewRequest
import com.korenskoy.yandexmusic.data.dto.RotorSessionResponseDto
import com.korenskoy.yandexmusic.data.dto.RotorSessionTracksRequest
import com.korenskoy.yandexmusic.di.NetworkModule
import com.korenskoy.yandexmusic.domain.model.WaveStyle
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import com.korenskoy.yandexmusic.domain.repository.AccountSession
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import retrofit2.http.Body
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Tag

internal interface RotorProbeApi {
    @POST("rotor/session/new")
    suspend fun recommendations(
        @Tag session: AccountSession, @Body body: JsonObject
    ): ResponseWrapper<JsonObject>

    @POST("rotor/session/{id}/tracks")
    suspend fun more(
        @Tag session: AccountSession, @Path("id") id: String, @Body body: RotorSessionTracksRequest
    ): ResponseWrapper<JsonObject>
}

/** Dedicated account only. Fetch recommendations without playback, preferences or feedback. Report counts only. */
@RunWith(AndroidJUnit4::class)
class RotorProbeInstrumentedTest {
    @Test fun inspectFirstPage() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("rotorProbe") == "recommendations")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val entry = EntryPointAccessors.fromApplication(
            instrumentation.targetContext.applicationContext, ListeningProbeAccess::class.java
        )
        val api = entry.retrofit().create(RotorProbeApi::class.java)
        val owner = requireNotNull(entry.listeningSync().session())
        val json = NetworkModule.provideJson()
        val legacy = args.getString("legacyFlags") == "true"
        val styles = if (args.getString("allStyles") == "true") WaveStyle.entries.toList()
            else listOf(WaveStyle.ANY, WaveStyle.CLASSICAL, WaveStyle.CHANSON)
        var ordinary = emptySet<String>()
        val failed = mutableListOf<String>()
        for (style in styles) {
            owner.checkCurrent()
            val tuning = WaveTuning(style = style)
            val request = RotorSessionNewRequest(
                seeds = tuning.toRotorSeeds(), queue = emptyList(), includeTracksInResponse = true,
                child = tuning.isChildMode, allowExplicit = tuning.allowExplicit
            )
            val body = if (legacy) {
                json.encodeToJsonElement(request.copy(includeTracksInResponse = false, includeWaveModel = true)).jsonObject
            } else json.encodeToJsonElement(request).jsonObject
            val result = api.recommendations(owner, body).result
            owner.checkCurrent()
            val page = result?.let { json.decodeFromJsonElement<RotorSessionResponseDto>(it) }
            val ids = linkedSetOf<String>()
            val knownGenres = mutableListOf<String>()
            fun collect(data: JsonObject?, parsed: RotorSessionResponseDto?) {
                val rows = data?.get("sequence") as? JsonArray
                parsed?.sequence.orEmpty().forEachIndexed { index, item ->
                    val id = item.track?.idString ?: return@forEachIndexed
                    if (ids.size >= 10 || !ids.add(id)) return@forEachIndexed
                    val track = (rows?.getOrNull(index) as? JsonObject)?.get("track") as? JsonObject
                    val album = (track?.get("albums") as? JsonArray)?.firstOrNull() as? JsonObject
                    (album?.get("genre") as? JsonPrimitive)?.contentOrNull
                        ?.takeIf { it.matches(Regex("[a-z0-9_-]{1,32}")) }?.let(knownGenres::add)
                }
            }
            collect(result, page)
            val active = page != null && !page.radioSessionId.isNullOrBlank() &&
                !page.terminated && !page.unknownSession
            val first = ids.size
            if (active && !legacy && ids.size in 1..9) {
                delay(300)
                owner.checkCurrent()
                val more = api.more(owner, requireNotNull(page?.radioSessionId), RotorSessionTracksRequest(ids.toList())).result
                owner.checkCurrent()
                collect(more, more?.let { json.decodeFromJsonElement<RotorSessionResponseDto>(it) })
            }
            val tag = style.seedTag?.substringAfter(':')
            val matching = knownGenres.count { it == tag }
            val explicitRequest = body["includeTracksInResponse"]
            val genres = if (style == WaveStyle.CLASSICAL || style == WaveStyle.CHANSON) {
                knownGenres.groupingBy { it }.eachCount().toString()
            } else ""
            val detail = "rotor ${style.name} request=$explicitRequest active=$active first=$first unique=${ids.size}" +
                " overlap=${ids.intersect(ordinary).size} genreKnown=${knownGenres.size} exactTag=$matching $genres"
            instrumentation.sendStatus(0, Bundle().apply { putString("stream", "$detail\n") })
            if (!active || ids.isEmpty()) failed.add(style.name)
            if (style == WaveStyle.ANY) ordinary = ids
            delay(550)
        }
        if (legacy) {
            assertTrue("The legacy response changed", failed.size == styles.size)
        } else {
            assertTrue("No playable preview for $failed", failed.isEmpty())
        }
    }
}
