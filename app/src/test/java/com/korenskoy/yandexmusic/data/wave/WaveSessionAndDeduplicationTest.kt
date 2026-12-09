package com.korenskoy.yandexmusic.data.wave

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.RecentlyPlayed
import com.korenskoy.yandexmusic.data.player.RotorFeedback
import com.korenskoy.yandexmusic.data.player.WaveQueue
import com.korenskoy.yandexmusic.domain.model.WaveDiversity
import com.korenskoy.yandexmusic.domain.model.WaveLanguage
import com.korenskoy.yandexmusic.domain.model.WaveMood
import com.korenskoy.yandexmusic.domain.model.WaveStyle
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WaveSessionAndDeduplicationTest {

    private fun track(id: String, artist: String, realId: String? = null, explicit: Boolean = false) = TrackDetailsDto(
        id = JsonPrimitive(id),
        title = "Title $id",
        artists = listOf(ArtistDto(id = JsonPrimitive("a_$artist"), name = artist)),
        realId = realId,
        contentWarning = if (explicit) "explicit" else null
    )

    @Test
    fun kidsAndStyleGenerateExactLiveVerifiedRotorSeeds() {
        val kids = WaveTuning(diversity = WaveDiversity.KIDS, style = WaveStyle.ANY)
        assertTrue(kids.isChildMode)
        assertFalse(kids.allowExplicit)
        assertEquals(listOf("user:onyourwave", "genre:forchildren"), kids.toRotorSeeds())

        val rockRussianActive = WaveTuning(
            diversity = WaveDiversity.FAVORITE,
            mood = WaveMood.ACTIVE,
            language = WaveLanguage.RUSSIAN,
            style = WaveStyle.ROCK
        )
        assertEquals(
            listOf(
                "user:onyourwave",
                "settingDiversity:favorite",
                "settingMoodEnergy:active",
                "settingLanguage:russian",
                "genre:allrock"
            ),
            rockRussianActive.toRotorSeeds()
        )
        assertEquals("genre:electronics", WaveStyle.ELECTRONIC.seedTag)
        assertEquals("genre:classicalmusic", WaveStyle.CLASSICAL.seedTag)
        assertEquals(11, WaveStyle.entries.size)
    }

    @Test
    fun rotorSessionFeedbackUsesNestedEventAndBatchIdInBody() {
        val req = RotorFeedback(
            station = WaveQueue.MY_WAVE,
            type = RotorFeedback.SKIP,
            atMs = 1_700_000_000_000L,
            trackId = "101",
            albumId = "55",
            batchId = "batch-xyz",
            playedSeconds = 12.5,
            sessionId = "sess-1"
        ).toSessionRequest()

        assertEquals("batch-xyz", req.batchId)
        assertEquals("radio-user-onyourwave", req.from)
        assertEquals("skip", req.event.type)
        assertEquals("101:55", req.event.trackId)
        assertEquals(12.5, req.event.totalPlayedSeconds ?: 0.0, 0.01)
    }

    @Test
    fun tuningStorePersistsDurablyPerAccountAcrossRestartAndMigration() = runBlocking {
        val app: Application = ApplicationProvider.getApplicationContext()
        val store = WaveTuningStore(app)
        store.clear("uid_1")
        store.clear("uid_2")
        store.clear("temp_abc")

        val chosen = WaveTuning(WaveDiversity.KIDS, WaveMood.CALM, WaveLanguage.RUSSIAN, WaveStyle.ELECTRONIC)
        assertTrue(store.save("temp_abc", chosen))
        store.migrateIfNeeded("temp_abc", "uid_1")

        // New instance simulates cold restart on head unit (e.g. Teyes CC3 #17)
        val reloaded = WaveTuningStore(app).load("uid_1")
        assertEquals(chosen, reloaded)
        assertEquals(null, WaveTuningStore(app).load("uid_2"))
    }

    @Test
    fun threeTierDeduplicationBlocksRealIdAndPersistsAcrossRebuilds() = runBlocking {
        val app: Application = ApplicationProvider.getApplicationContext()
        val history = WaveHistoryStore(app)
        history.clear("acc_1")
        val now = 1_700_000_000_000L

        history.record("acc_1", id = "100", realId = "canonical_999", artist = "Artist A", atMs = now - 60_000L)

        // Same canonical realId under a deluxe compilation ID must still count as recently heard
        val reissue = track(id = "200", artist = "Artist A", realId = "canonical_999")
        assertTrue(history.isRecentlyPlayed("acc_1", reissue, now))

        val fresh = track(id = "300", artist = "Artist B", realId = "canonical_300")
        assertFalse(history.isRecentlyPlayed("acc_1", fresh, now))

        // RecentlyPlayed in-memory tier also matches canonical realId
        val recent = RecentlyPlayed(300)
        recent.record("100", realId = "canonical_999")
        assertTrue(recent.containsTrack(reissue))
    }

    @Test
    fun spreadArtistsSeparatesConsecutiveTracksBySameArtist() {
        val tracks = listOf(
            track("1", "Artist A"),
            track("2", "Artist A"),
            track("3", "Artist B"),
            track("4", "Artist C"),
            track("5", "Artist A")
        )
        val spread = WaveQueue.spreadArtists(tracks, lastArtist = "Artist A")
        assertEquals(5, spread.size)
        assertNotEquals("Artist A", WaveQueue.primaryArtist(spread.first()))
        // First 4 tracks should not have identical adjacent artists when alternatives exist
        for (i in 0 until 3) {
            assertNotEquals(
                "Adjacent tracks at $i and ${i + 1} should vary artist when available",
                WaveQueue.primaryArtist(spread[i]),
                WaveQueue.primaryArtist(spread[i + 1])
            )
        }
    }
}
