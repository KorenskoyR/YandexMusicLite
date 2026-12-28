package com.korenskoy.yandexmusic.data.repository

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.account.LibrarySyncPolicy
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.cache.CacheDatabase
import com.korenskoy.yandexmusic.data.cache.ValueEntity
import com.korenskoy.yandexmusic.data.dto.AlbumDto
import com.korenskoy.yandexmusic.data.dto.AlbumKind
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.history.ListeningSync
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AccountSession
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

/**
 * Albums and other people's playlists saved in the official app show up here, and a heart on an album page
 * goes to the server. The fake server answers like the real one does for `likes/albums` and `likes/playlists`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SavedCollectionsTest {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }
    private val requested = mutableListOf<String>()
    private val posted = mutableListOf<String>()
    private var serverDown = false
    private var albumIds = listOf(5, 6)
    private var likeRefused = false
    private var albumReply: ((Request) -> String?)? = null
    private var partStatus = 200
    private var conditionalStatus = 200
    private val requestedRevisions = mutableListOf<String?>()
    private var serverTracks = """{"result":{"revision":1,"tracks":[]}}"""

    private val server = Interceptor { chain ->
        val request = chain.request()
        val path = request.url.encodedPath
        val rich = request.url.queryParameter("rich")
        if (path == "/users/$ME/likes/tracks") requestedRevisions += request.url.queryParameter("if-modified-since-revision")
        requested += path + (rich?.let { "?rich=$it" } ?: "")
        request.body?.let { body -> posted += Buffer().also(body::writeTo).readUtf8() }
        if (path.startsWith("/users/$ME/likes/albums") || path == "/non-music/bookshelf/liked") {
            albumReply?.invoke(request)?.let { return@Interceptor respond(chain, 200, it) }
        }
        when {
            serverDown -> respond(chain, 503, """{"error":{"name":"unavailable","message":""}}""")
            path == "/users/$ME/likes/tracks" && request.url.queryParameter("if-modified-since-revision") != null &&
                conditionalStatus != 200 -> respond(chain, conditionalStatus, "")
            path == "/users/me/likes/tracks" -> respond(chain, 403, "")
            path == "/users/$ME/likes/tracks" -> respond(chain, 200, serverTracks)
            path.startsWith("/users/$ME/likes/tracks/") ->
                if (partStatus == 200) respond(chain, 200, """{"result":"ok"}""")
                else respond(chain, partStatus, """{"error":{"name":"refused"}}""")
            path == "/users/$ME/playlists/list" -> respond(chain, 200, """{"result":[{"uid":$ME,"kind":1003,"title":"Мой","revision":4}]}""")
            path == "/users/$ME/likes/playlists" -> respond(chain, 200, """{"result":[{"timestamp":"2026-11-01","playlist":{"uid":$OTHER,"kind":1003,"title":"Чужой","revision":2,"trackCount":1}}]}""")
            path == "/users/$ME/playlists/1003" -> respond(chain, 200, playlist(ME, 4, "111"))
            path == "/users/$OTHER/playlists/1003" -> respond(chain, 200, playlist(OTHER, 2, "222"))
            path == "/users/$ME/likes/albums" && rich == "false" ->
                respond(chain, 200, """{"result":[${albumIds.joinToString(",") { """{"id":$it,"timestamp":"2026-11-0$it"}""" }}]}""")
            path == "/users/$ME/likes/albums" ->
                respond(chain, 200, """{"result":[${albumIds.joinToString(",") { """{"id":$it,"album":{"id":$it,"title":"Альбом $it","year":2019,"artists":[{"id":1,"name":"Исполнитель"}]}}""" }}]}""")
            path.startsWith("/users/$ME/likes/albums/") ->
                if (likeRefused) respond(chain, 500, """{"error":{"name":"internal","message":""}}""") else respond(chain, 200, """{"result":"ok"}""")
            else -> respond(chain, 404, """{"error":{"name":"not-found","message":""}}""")
        }
    }

    private fun playlist(owner: String, revision: Int, track: String) =
        """{"result":{"uid":$owner,"kind":1003,"revision":$revision,"tracks":[{"id":$track,"track":{"id":"$track","title":"Трек $track"}}]}}"""

    private fun respond(chain: Interceptor.Chain, code: Int, body: String): Response = Response.Builder()
        .request(chain.request())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    private val retrofit = Retrofit.Builder()
        .baseUrl("https://api.music.yandex.net/")
        .client(OkHttpClient.Builder().addInterceptor(server).build())
        .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
        .build()
    private val api = retrofit.create(YandexMusicApi::class.java)

    private val cache = PlaylistCacheManager(ApplicationProvider.getApplicationContext(), json)
    private val auth = FakeAuth(UserAccount(uid = ME, login = "saved_" + System.nanoTime(), token = "token"))
    private val library = LibraryRepository(api, auth, cache)

    @Test
    fun noUpdatesMarkerIsValidOnlyForAnUnchangedConditionalList() = runBlocking {
        serverTracks = """{"result":"no-updates"}"""
        assertFalse(library.syncLikes())
        assertTrue(library.likesSyncFailed.value)

        serverTracks = """{"result":{"revision":2,"tracks":[{"track":{"id":100,"title":"Music"}}]}}"""
        assertTrue(library.syncLikes())
        serverTracks = """{"result":"unexpected"}"""
        assertFalse(library.syncLikes())
        assertTrue(library.likesSyncFailed.value)

        requested.clear()
        serverTracks = """{"result":"no-updates"}"""
        assertFalse(library.syncLikes())
        assertFalse(library.likesSyncFailed.value)
        assertEquals(listOf("/users/$ME/likes/tracks"), requested)
        assertEquals(setOf("100"), library.likedIds.value)

        serverTracks = """{"result":{"revision":3,"tracks":[{"track":{"id":200,"title":"New"}}]}}"""
        assertTrue(library.syncLikes())
        assertEquals(setOf("200"), library.likedIds.value)
        assertEquals(listOf(null, null, "2", "2", "2"), requestedRevisions)
    }

    @Test
    fun unchangedConditionalListDoesNotFallThroughToForbiddenSecondRequest() = runBlocking {
        serverTracks = """{"result":{"revision":2,"tracks":[{"track":{"id":100,"title":"Music"}}]}}"""
        assertTrue(library.syncLikes())
        requested.clear()
        conditionalStatus = 304
        assertFalse(library.syncLikes())
        assertFalse(library.likesSyncFailed.value)
        assertEquals(listOf("/users/$ME/likes/tracks"), requested)
        assertEquals(setOf("100"), library.likedIds.value)
        conditionalStatus = 403
        requested.clear()
        assertFalse(library.syncLikes())
        assertTrue(library.likesSyncFailed.value)
        assertEquals(listOf("/users/$ME/likes/tracks"), requested)
        assertEquals(setOf("100"), library.likedIds.value)
    }

    private fun albumsWithShelf(): LikedAlbumsRepository {
        val account = requireNotNull(auth.getActiveAccount())
        auth.saveOrUpdateAccount(account.copy(hasPlus = true, plusCheckedAt = System.currentTimeMillis()))
        val sync = ListeningSync(retrofit, auth, ApplicationProvider.getApplicationContext())
        return LikedAlbumsRepository(api, auth, library, cache, sync)
    }

    @Test
    fun albumSyncRetainsBookAndPodcastKindsWhenRichAlbumsAreIncomplete() = runBlocking {
        val albums = albumsWithShelf()
        albumReply = { request ->
            when {
                request.url.encodedPath == "/non-music/bookshelf/liked" -> """{"result":{"entities":[
                    {"album":{"id":5,"title":"Book","type":"audiobook"}},
                    {"album":{"id":6,"title":"Show","type":"podcast"}},
                    {"album":{"id":7,"title":"Shelf only","type":"audiobook"}}
                ],"pager":{"total":3}}}"""
                request.url.queryParameter("rich") == "true" ->
                    """{"result":[{"id":5,"album":{"id":5,"title":"Book"}},{"id":6}]}"""
                else -> null
            }
        }
        assertTrue(albums.refresh())
        assertEquals(listOf("7", "5", "6"), albums.albums.value.map { it.idString })
        assertEquals(listOf(AlbumKind.BOOK, AlbumKind.BOOK, AlbumKind.PODCAST), albums.albums.value.map { it.kind })
        val restored = albumsWithShelf()
        restored.loadCached()
        assertEquals(albums.albums.value, restored.albums.value)
        assertFalse(restored.refresh())
        assertTrue(library.likedParts.value.isEmpty())
    }

    @Test
    fun albumSyncAppliesTypeFromShelfEvenWithUnchangedAlbumIds() = runBlocking {
        val albums = albumsWithShelf()
        var entities = "[]"
        albumReply = { request ->
            if (request.url.encodedPath == "/non-music/bookshelf/liked") """{"result":{"entities":$entities}}""" else null
        }
        assertTrue(albums.refresh())
        assertEquals(AlbumKind.MUSIC, albums.albums.value.first().kind)
        entities = """[{"album":{"id":5,"type":"audiobook","title":"Book"}}]"""
        assertTrue(albums.refresh())
        assertEquals(AlbumKind.BOOK, albums.albums.value.first().kind)
        assertEquals(1, requested.count { it.endsWith("likes/albums?rich=true") })
        entities = "[]"
        assertFalse(albums.refresh())
        assertEquals(AlbumKind.BOOK, albums.albums.value.first().kind)
        albumIds = listOf(6)
        assertTrue(albums.refresh())
        assertEquals(listOf("6"), albums.albums.value.map { it.idString })
    }

    @Test
    fun aMissingShelfCannotConfirmRemovalOfAShowListedInBothFeeds() = runBlocking {
        val albums = albumsWithShelf()
        var shelf = """{"result":{"entities":[{"album":{"id":"5","title":"Show","type":"podcast"}}]}}"""
        albumReply = { request -> if (request.url.encodedPath == "/non-music/bookshelf/liked") shelf else null }
        assertTrue(albums.refresh())
        assertEquals(listOf(AlbumKind.PODCAST, AlbumKind.MUSIC), albums.albums.value.map { it.kind })

        albumIds = listOf(8)
        shelf = """{"error":{"name":"unavailable"}}"""
        assertTrue(albums.refresh())
        assertEquals(listOf("5", "8"), albums.albums.value.map { it.idString })
        val restored = albumsWithShelf()
        restored.loadCached()
        assertEquals(albums.albums.value, restored.albums.value)
        assertFalse(restored.refresh())

        shelf = """{"result":{"entities":[]}}"""
        assertTrue(restored.refresh())
        assertEquals(listOf("8"), restored.albums.value.map { it.idString })
        assertFalse(restored.refresh())
    }

    @Test
    fun oneIncompleteShelfEntryCannotEraseAnotherBookOnRefresh() = runBlocking {
        val albums = albumsWithShelf()
        val show = """{"album":{"id":7,"title":"Show","type":"podcast"}}"""
        var other = """{"album":{"id":9,"title":"Book","type":"audiobook"}}"""
        albumReply = { request ->
            if (request.url.encodedPath == "/non-music/bookshelf/liked")
                """{"result":{"entities":[$show,$other]}}""" else null
        }
        assertTrue(albums.refresh())
        val initial = albums.albums.value
        assertEquals(listOf("7", "9", "5", "6"), initial.map { it.idString })
        for (incomplete in listOf("{}", """{"album":{"id":9}}""", """{"album":{"type":"audiobook","id":""}}""")) {
            other = incomplete
            assertFalse(albums.refresh())
            assertEquals(initial, albums.albums.value)
        }
        other = """{"album":{"id":11,"title":"New book","type":"audiobook"}},{}"""
        assertTrue(albums.refresh())
        assertEquals(listOf("7", "11", "9", "5", "6"), albums.albums.value.map { it.idString })
        other = """{"track":{"id":99,"type":"podcast-episode"}}"""
        assertTrue(albums.refresh())
        assertEquals(listOf("7", "5", "6"), albums.albums.value.map { it.idString })
    }

    @Test
    fun albumSyncPinsSessionForBothListsAndHeartChanges() = runBlocking {
        val albums = LikedAlbumsRepository(api, auth, library, cache)
        val tagged = mutableListOf<String?>()
        albumReply = { request ->
            tagged += request.tag(AccountSession::class.java)?.takeIf { it.current() }?.uid
            null
        }
        assertTrue(albums.refresh())
        val book = AlbumDto(JsonPrimitive(7), "Book", type = "audiobook")
        albums.setLiked(book, true)
        albums.setLiked(book, false)
        assertEquals(List(4) { ME }, tagged)
    }

    @Test
    fun albumSyncIgnoresDelayedListFromPreviousSessionWithSameFolder() = runBlocking {
        val albums = LikedAlbumsRepository(api, auth, library, cache)
        assertTrue(albums.refresh())
        val original = albums.albums.value
        albumIds = listOf(7)
        albumReply = { request ->
            if (request.url.queryParameter("rich") == "true") auth.sessionGeneration++
            null
        }
        assertFalse(albums.refresh())
        assertEquals(original, albums.albums.value)
        assertEquals(original, cache.loadLikedAlbums(requireNotNull(auth.getActiveAccount()).folderName))
    }

    @Test
    fun albumSyncIgnoresDelayedHeartFromPreviousSessionWithSameFolder() = runBlocking {
        val albums = LikedAlbumsRepository(api, auth, library, cache)
        assertTrue(albums.refresh())
        val original = albums.albums.value
        albumReply = { auth.sessionGeneration++; null }
        val book = AlbumDto(JsonPrimitive(7), "Book", type = "audiobook")
        val failure = runCatching { albums.setLiked(book, true) }.exceptionOrNull()
        assertTrue(failure is kotlinx.coroutines.CancellationException)
        assertEquals(original, albums.albums.value)
        assertEquals(original, cache.loadLikedAlbums(requireNotNull(auth.getActiveAccount()).folderName))
    }

    @Test
    fun albumSyncRejectsErrorWithResultWithoutReplacingTheCollection() = runBlocking {
        val albums = LikedAlbumsRepository(api, auth, library, cache)
        assertTrue(albums.refresh())
        val original = albums.albums.value
        albumIds = listOf(7)
        for (rich in listOf("false", "true")) {
            albumReply = { request ->
                if (request.url.queryParameter("rich") == rich) """{"error":{"name":"refused"},"result":[]}""" else null
            }
            assertFalse(albums.refresh())
            assertEquals(original, albums.albums.value)
        }
    }

    @Test
    fun albumSyncExplicitFalseDoesNotConfirmAddingOrRemovingAHeart() = runBlocking {
        val albums = LikedAlbumsRepository(api, auth, library, cache)
        assertTrue(albums.refresh())
        val original = albums.albums.value
        val book = AlbumDto(JsonPrimitive(7), "Book", type = "audiobook")
        val refusals = listOf(
            """{"result":false}""",
            """{"error":{"name":"refused"},"result":"ok"}""",
            """{"result":{"success":false}}""",
            """{"result":null}"""
        )
        for (body in refusals) {
            albumReply = { body }
            assertTrue(runCatching { albums.setLiked(book, true) }.exceptionOrNull() is java.io.IOException)
            assertTrue(runCatching { albums.setLiked(original.first(), false) }.exceptionOrNull() is java.io.IOException)
            assertEquals(original, albums.albums.value)
        }
    }

    @Test
    fun omittedWholeBookSurvivesRefreshUntilListedAndLaterRemovedRemotely() = runBlocking {
        val albums = LikedAlbumsRepository(api, auth, library, cache)
        albums.refresh()
        val book = AlbumDto(JsonPrimitive(7), "Книга", type = "audiobook")
        albums.toggle(book)
        val restored = LikedAlbumsRepository(api, auth, library, cache)
        restored.loadCached()
        restored.refresh()
        assertEquals(book, restored.albums.value.first())
        cache.clearUserCache(requireNotNull(auth.getActiveAccount()).folderName, preservePartHearts = true)
        val local = LikedAlbumsRepository(api, auth, library, cache)
        local.loadCached()
        assertEquals(listOf(book), local.albums.value)
        assertTrue(library.likedParts.value.isEmpty())
        albumIds = listOf(7, 5, 6)
        restored.refresh()
        assertEquals(AlbumKind.BOOK, restored.albums.value.first().kind)
        albumIds = listOf(5, 6)
        val after = LikedAlbumsRepository(api, auth, library, cache)
        after.loadCached()
        after.refresh()
        assertEquals(listOf("5", "6"), after.albums.value.map { it.idString })
    }

    @Test
    fun savedPlaylistsArriveAndKeepTheirTracksApartFromTheUsersOwn() = runBlocking {
        val playlists = UserPlaylistsRepository(api, auth, library, cache)
        playlists.refresh()

        val own = playlists.playlists.value.single()
        val saved = playlists.saved.value.single()
        assertEquals(OTHER, saved.ownerUid)
        assertTrue(playlists.isOwn(own))
        assertFalse("someone else's playlist is not edited here", playlists.isOwn(saved))

        assertEquals(listOf("111"), playlists.tracks(own).map { it.idString })
        assertEquals(listOf("222"), playlists.tracks(saved).map { it.idString })
        // Both have number 1003: offline each opens its own copy, not the other's
        serverDown = true
        assertEquals(listOf("111"), playlists.tracks(own).map { it.idString })
        assertEquals(listOf("222"), playlists.tracks(saved).map { it.idString })
    }

    @Test
    fun savedPlaylistsSurviveARestart() = runBlocking {
        UserPlaylistsRepository(api, auth, library, cache).refresh()
        serverDown = true

        val restarted = UserPlaylistsRepository(api, auth, library, cache)
        restarted.loadCached()

        assertEquals(listOf("Чужой"), restarted.saved.value.map { it.title })
    }

    @Test
    fun oldWholeBookHeartKeepsTheKindAndDoesNotCreateLikedChaptersAcrossRestart() = runBlocking {
        val albums = LikedAlbumsRepository(api, auth, library, cache)
        albums.refresh()
        val chapter = json.decodeFromString<TrackDetailsDto>(
            """{"id":"101","type":"audiobook","albums":[{"id":7,"title":"Book","metaType":"podcast","type":"audiobook"}]}"""
        )
        val book = requireNotNull(chapter.spokenAlbum())
        albums.toggle(book)
        assertEquals(listOf("album-ids=7"), posted)

        val restarted = LikedAlbumsRepository(api, auth, library, cache)
        restarted.loadCached()
        assertEquals(AlbumKind.BOOK, restarted.albums.value.first().kind)
        library.loadCached()
        assertTrue(library.likedParts.value.isEmpty())
        assertEquals(listOf("7", "5", "6"), restarted.albums.value.map { it.idString })
        val unopened = LikedAlbumsRepository(api, auth, library, cache)
        unopened.toggle(book)
        assertEquals(listOf("5", "6"), unopened.albums.value.map { it.idString })
        assertTrue(requested.last().endsWith("likes/albums/remove"))
    }

    @Test
    fun partsSurviveMusicOnlyResponsesAndRestartWithoutLikingParentsOrPollutingMusic() = runBlocking {
        val book = AlbumDto(JsonPrimitive(70), "Книга", type = "audiobook")
        val first = TrackDetailsDto(JsonPrimitive(101), "Один").withSpokenParent(book)
        val second = TrackDetailsDto(JsonPrimitive(102), "Два").withSpokenParent(book)
        val episode = TrackDetailsDto(JsonPrimitive(103), "Выпуск").withSpokenParent(
            AlbumDto(JsonPrimitive(71), "Подкаст", type = "podcast")
        )
        assertTrue(library.togglePart(first))
        assertTrue(library.togglePart(second))
        assertTrue(library.togglePart(first))
        assertTrue(library.togglePart(episode))
        assertEquals(listOf("track-ids=101", "track-ids=102", "track-ids=101", "track-ids=103"), posted)
        assertTrue(requested[2].endsWith("/likes/tracks/remove"))
        assertTrue(requested.none { "albums" in it })
        serverTracks = """{"result":{"revision":2,"tracks":[{"track":{"id":100,"title":"Музыка"}}]}}"""
        assertTrue(library.syncLikes())
        val restart = LibraryRepository(api, auth, cache)
        restart.loadCached()
        assertEquals(listOf(episode, second), restart.likedParts.value)
        assertEquals(setOf("100"), restart.likedIds.value)
        assertEquals(listOf("100"), restart.likedTracks.value.map { it.idString })
    }

    @Test
    fun offlineChapterIsFlushedOnceOnlyByItsOwnerEvenIfTheFeedReturnsOnlyIds() = runBlocking {
        val firstUser = requireNotNull(auth.getActiveAccount())
        val chapter = TrackDetailsDto(JsonPrimitive(101)).withSpokenParent(AlbumDto(JsonPrimitive(7), type = "audiobook"))
        serverDown = true
        assertTrue(library.togglePart(chapter))
        assertEquals(listOf(chapter), library.likedParts.value)
        serverDown = false
        posted.clear()
        library.resetForAccountChange()
        auth.saveOrUpdateAccount(firstUser.copy(uid = OTHER, login = "other_${System.nanoTime()}"))
        library.loadCached()
        library.flushPendingReactions()
        assertTrue(library.likedParts.value.isEmpty())
        assertTrue(posted.isEmpty())
        auth.saveOrUpdateAccount(firstUser)
        val restart = LibraryRepository(api, auth, cache)
        restart.loadCached()
        assertEquals(listOf(chapter), restart.likedParts.value)
        serverTracks = """{"result":{"revision":2,"tracks":[{"id":101}]}}"""
        restart.syncLikes()
        restart.flushPendingReactions()
        assertEquals(listOf("track-ids=101"), posted)
        assertTrue(restart.likedTracks.value.isEmpty())
        assertEquals(listOf(chapter), restart.likedParts.value)
        serverTracks = """{"result":{"revision":3,"tracks":[]}}"""
        restart.syncLikes()
        assertTrue(restart.likedParts.value.isEmpty())
    }

    @Test
    fun refusedAuthorizationIsRolledBackButUnsupportedEpisodeCanStayLocal() = runBlocking {
        val episode = TrackDetailsDto(JsonPrimitive(103)).withSpokenParent(AlbumDto(JsonPrimitive(71), type = "podcast"))
        for (status in listOf(401, 403)) {
            partStatus = status
            assertFalse(library.togglePart(episode))
            assertTrue(library.likedParts.value.isEmpty())
        }
        partStatus = 404
        assertTrue(library.togglePart(episode))
        val restart = LibraryRepository(api, auth, cache)
        restart.syncLikes()
        assertEquals(listOf(episode), restart.likedParts.value)
        assertTrue(restart.likedIds.value.isEmpty())
    }

    @Test
    fun damagedPartDoesNotBlockMusicAndOnlyAccountRemovalClearsOfflineHearts() = runBlocking {
        val folder = requireNotNull(auth.getActiveAccount()).folderName
        val chapter = TrackDetailsDto(JsonPrimitive(101)).withSpokenParent(AlbumDto(JsonPrimitive(7), type = "audiobook"))
        val song = TrackDetailsDto(JsonPrimitive(105))
        serverDown = true
        library.togglePart(chapter)
        cache.saveLikedTracks(folder, listOf(song))
        CacheDatabase.get(ApplicationProvider.getApplicationContext<Application>()).dao()
            .putValue(ValueEntity(folder, "part:7:102", "broken"))
        val restart = LibraryRepository(api, auth, cache)
        restart.loadCached()
        assertEquals(listOf(chapter), restart.likedParts.value)
        assertEquals(listOf(song), restart.likedTracks.value)
        cache.clearUserCache(folder, preservePartHearts = true)
        assertEquals(chapter, requireNotNull(cache.loadPartHearts(folder)).single().track)
        assertTrue(cache.loadLikedTracks(folder).isEmpty())
        cache.clearUserCache(folder)
        assertTrue(requireNotNull(cache.loadPartHearts(folder)).isEmpty())
    }

    @Test
    fun onlineSpokenTrackFromAnotherClientIsExcludedFromTheMusicLibrary() = runBlocking {
        serverTracks = """{"result":{"tracks":[{"track":{"id":103,"albums":[{"id":71,"type":"podcast","title":"Шоу"}]}},{"track":{"id":123,"title":"Музыка"}}]}}"""
        library.syncLikes()
        assertEquals(listOf("103"), library.likedParts.value.map { it.idString })
        assertEquals(setOf("123"), library.likedIds.value)
        assertEquals(listOf("123"), library.likedTracks.value.map { it.idString })
    }

    @Test
    fun legacyAlbumCacheWithUnchangedIdsRefreshesMetadataOnce() = runBlocking {
        val folder = requireNotNull(auth.getActiveAccount()).folderName
        cache.saveLikedAlbums(folder, albumIds.map { AlbumDto(JsonPrimitive(it)) })
        val albums = LikedAlbumsRepository(api, auth, library, cache)
        albums.loadCached()
        assertTrue(albums.refresh())
        assertFalse(albums.refresh())
        assertEquals(1, requested.count { it.endsWith("likes/albums?rich=true") })
    }

    @Test
    fun albumsAreFetchedWholeOnlyWhenTheListChanged() = runBlocking {
        val albums = LikedAlbumsRepository(api, auth, library, cache)

        assertTrue(albums.refresh())
        assertEquals(listOf("5", "6"), albums.albums.value.map { it.idString })
        assertEquals("Альбом 5", albums.albums.value.first().title)

        assertFalse("nothing changed: only the ids were asked for", albums.refresh())
        assertEquals(1, requested.count { it.endsWith("likes/albums?rich=true") })

        albumIds = listOf(7, 5, 6) // added in the official app
        assertTrue(albums.refresh())
        assertEquals(listOf("7", "5", "6"), albums.albums.value.map { it.idString })
        assertEquals(2, requested.count { it.endsWith("likes/albums?rich=true") })
    }

    @Test
    fun theHeartGoesToTheServerAndARefusalPutsItBack() = runBlocking {
        val albums = LikedAlbumsRepository(api, auth, library, cache)
        albums.refresh()
        val newOne = AlbumDto(id = JsonPrimitive(9), title = "Новый")

        albums.setLiked(newOne, liked = true)
        assertEquals(listOf("9", "5", "6"), albums.albums.value.map { it.idString })
        assertTrue(requested.contains("/users/$ME/likes/albums/add-multiple"))
        assertTrue(posted.any { it == "album-ids=9" })

        likeRefused = true
        try {
            albums.setLiked(albums.albums.value.first { it.idString == "5" }, liked = false)
            fail("the refusal must come through, so the screen can say so")
        } catch (_: Exception) {
        }
        assertEquals("the album is back", listOf("9", "5", "6"), albums.albums.value.map { it.idString })

        likeRefused = false
        albums.setLiked(albums.albums.value.first { it.idString == "5" }, liked = false)
        assertEquals(listOf("9", "6"), albums.albums.value.map { it.idString })
        assertTrue(requested.contains("/users/$ME/likes/albums/remove"))
    }

    @Test
    fun anUnconfirmedHeartIsShownOverTheServersList() {
        fun album(id: Int) = AlbumDto(id = JsonPrimitive(id))
        val server = listOf(album(1), album(2))
        val shown = LikedAlbumsRepository.overlay(
            server,
            listOf(LikedAlbumsRepository.Pending(album(3), liked = true), LikedAlbumsRepository.Pending(album(2), liked = false))
        )
        assertEquals(listOf("3", "1"), shown.map { it.idString })
        assertFalse(LikedAlbumsRepository.changed(listOf("1", "2"), server))
        assertTrue(LikedAlbumsRepository.changed(listOf("2", "1"), server))
    }

    @Test
    fun theLibraryIsAskedAgainOnlyWhenItIsDue() {
        assertTrue("never synced", LibrarySyncPolicy.due(null, 1_000, LibrarySyncPolicy.ON_SHOW_MS))
        assertFalse("just synced", LibrarySyncPolicy.due(1_000, 20_000, LibrarySyncPolicy.ON_SHOW_MS))
        assertTrue(LibrarySyncPolicy.due(1_000, 31_000, LibrarySyncPolicy.ON_SHOW_MS))
        assertFalse(LibrarySyncPolicy.due(0, 2 * 60_000, LibrarySyncPolicy.WHILE_SHOWN_MS))
        assertTrue(LibrarySyncPolicy.due(0, 3 * 60_000, LibrarySyncPolicy.WHILE_SHOWN_MS))
    }

    private class FakeAuth(account: UserAccount) : AuthRepository {
        @Volatile override var sessionGeneration = 0L
        override val activeAccount = MutableStateFlow<UserAccount?>(account)
        override val allAccounts = MutableStateFlow(listOf(account))
        override val defaultAccountUid = MutableStateFlow<String?>(null)
        override fun getActiveAccount() = activeAccount.value
        override fun getAllAccounts() = allAccounts.value
        override fun getToken() = activeAccount.value?.token
        override fun isAuthorized() = flowOf(true)
        override fun getDefaultAccountUid(): String? = null
        override fun saveToken(token: String) = Unit
        override fun clearToken() = Unit
        override fun saveOrUpdateAccount(account: UserAccount) {
            activeAccount.value = account
        }
        override fun switchAccount(uid: String) = false
        override fun removeAccount(uid: String): UserAccount? = null
        override fun clearAllAccounts() = Unit
        override fun setDefaultAccountUid(uid: String?) = Unit
    }

    private companion object {
        const val ME = "414787002"
        const val OTHER = "555000111"
    }
}
