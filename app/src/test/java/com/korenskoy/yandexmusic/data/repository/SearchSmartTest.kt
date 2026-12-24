package com.korenskoy.yandexmusic.data.repository

import com.korenskoy.yandexmusic.data.dto.ResponseWrapper
import com.korenskoy.yandexmusic.data.dto.SearchResponseDto
import com.korenskoy.yandexmusic.data.dto.SearchSuggestResponseDto
import com.korenskoy.yandexmusic.data.dto.SearchTracksResultDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation

class SearchSmartTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun fakeApi(
        onSearch: (text: String, nocorrect: Boolean) -> SearchResponseDto,
        onSuggest: (part: String) -> SearchSuggestResponseDto = { SearchSuggestResponseDto() }
    ): YandexMusicApi {
        return Proxy.newProxyInstance(
            YandexMusicApi::class.java.classLoader,
            arrayOf(YandexMusicApi::class.java)
        ) { _, method, args ->
            when (method.name) {
                "search" -> {
                    val text = args[0] as String
                    val nocorrect = args[3] as Boolean
                    ResponseWrapper(result = onSearch(text, nocorrect))
                }
                "searchSuggest" -> {
                    val part = args[0] as String
                    ResponseWrapper(result = onSuggest(part))
                }
                else -> {
                    if (args?.lastOrNull() is Continuation<*>) {
                        error("Unexpected suspend call ${method.name}")
                    }
                    null
                }
            }
        } as YandexMusicApi
    }

    @Test
    fun `all search retains books and podcasts alongside music without another request`() = runBlocking {
        var calls = 0
        val api = fakeApi(onSearch = { _, _ ->
            calls++
            json.decodeFromString<SearchResponseDto>(
                """{
                    "albums":{"results":[{"id":1,"title":"Music","metaType":"music"}]},
                    "podcasts":{"results":[
                        {"id":2,"title":"Book","metaType":"podcast","type":"audiobook"},
                        {"id":"3","title":"Show","metaType":"podcast","type":"podcast"},
                        {"id":3,"title":"Show","type":"podcast"},
                        {"title":"No id"}
                    ]}
                }"""
            )
        })

        val result = SearchRepository(api, json).search("test")

        assertEquals(listOf("1", "2", "3"), result.albums.map { it.idString })
        assertEquals(1, calls)
    }

    @Test
    fun `search passes nocorrect false and preserves misspell corrected query`() = runBlocking {
        var seenNocorrect: Boolean? = null
        val api = fakeApi(
            onSearch = { _, nocorrect ->
                seenNocorrect = nocorrect
                SearchResponseDto(
                    tracks = SearchTracksResultDto(
                        results = listOf(
                            TrackDetailsDto(id = JsonPrimitive("101"), title = "Группа крови")
                        )
                    ),
                    misspellResult = "кино",
                    misspellOriginal = "rbyj",
                    misspellCorrected = true
                )
            }
        )
        val repo = SearchRepository(api, json)

        val result = repo.search("rbyj")

        assertEquals(false, seenNocorrect)
        assertEquals("кино", result.correctedQuery)
        assertEquals("rbyj", result.originalQuery)
        assertEquals(1, result.tracks.size)
    }

    @Test
    fun `empty search triggers single suggest fallback and exposes corrected query`() = runBlocking {
        val searchQueries = mutableListOf<String>()
        val api = fakeApi(
            onSearch = { text, _ ->
                searchQueries += text
                if (text == "би 2") {
                    SearchResponseDto(
                        tracks = SearchTracksResultDto(
                            results = listOf(TrackDetailsDto(id = JsonPrimitive("202"), title = "Полковнику никто не пишет"))
                        )
                    )
                } else {
                    SearchResponseDto()
                }
            },
            onSuggest = {
                SearchSuggestResponseDto(suggestions = listOf("би 2", "би 2 серебро"))
            }
        )
        val repo = SearchRepository(api, json)

        val result = repo.search("би22")

        assertEquals(listOf("би22", "би 2"), searchQueries)
        assertEquals("би 2", result.correctedQuery)
        assertEquals("би22", result.originalQuery)
        assertEquals(1, result.tracks.size)
    }

    @Test
    fun `empty fallback does not loop and returns empty result`() = runBlocking {
        var searchCalls = 0
        val api = fakeApi(
            onSearch = { _, _ ->
                searchCalls++
                SearchResponseDto()
            },
            onSuggest = {
                SearchSuggestResponseDto(suggestions = listOf("another"))
            }
        )
        val repo = SearchRepository(api, json)

        val result = repo.search("zzzzzz")

        assertEquals(2, searchCalls)
        assertNull(result.correctedQuery)
        assertEquals(0, result.tracks.size)
    }

    @Test
    fun `suggest deduplicates case-insensitively and ignores short queries`() = runBlocking {
        val api = fakeApi(
            onSearch = { _, _ -> SearchResponseDto() },
            onSuggest = { SearchSuggestResponseDto(suggestions = listOf("Zivert", "zivert", "  Zivert Live  ", "")) }
        )
        val repo = SearchRepository(api, json)

        assertEquals(emptyList<String>(), repo.suggest("a").suggestions)
        assertEquals(listOf("Zivert", "Zivert Live"), repo.suggest("zi").suggestions)
    }
}
