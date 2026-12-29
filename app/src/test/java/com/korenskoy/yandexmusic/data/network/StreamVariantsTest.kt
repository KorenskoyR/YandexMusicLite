package com.korenskoy.yandexmusic.data.network

import com.korenskoy.yandexmusic.data.dto.DownloadInfoResponseDto
import com.korenskoy.yandexmusic.data.dto.ResponseWrapper
import com.korenskoy.yandexmusic.data.player.CodecPolicy
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Choosing the stream to play from what `tracks/{id}/download-info` offers. */
class StreamVariantsTest {

    private fun v(codec: String, kbps: Int, preview: Boolean = false) =
        DownloadInfoResponseDto(codec = codec, bitrateInKbps = kbps, preview = preview, downloadInfoUrl = "u/$codec/$kbps")

    private fun ranked(vararg offered: DownloadInfoResponseDto) =
        StreamVariants.ranked(offered.toList()).map { "${it.codec}${it.bitrateInKbps}" }

    @Test
    fun codecMatrixUsesOnlyFullPermittedFormatsAtEveryTargetRate() {
        val formats = listOf(v("flac", 1411), v("aac", 192), v("mp3", 128))
        for (restriction in 0..3) {
            val policy = CodecPolicy(excludeFlac = restriction and 1 != 0, excludeAac = restriction and 2 != 0)
            for (supply in 0..7) {
                val offered = formats.filterIndexed { index, _ -> supply and (1 shl index) != 0 }
                val input = offered + v("mp3", 320, preview = true) + v("other", 256)
                val expected = offered.filterNot {
                    (it.codec == "aac" && policy.excludeAac) || (it.codec == "flac" && policy.excludeFlac)
                }
                assertEquals(offered.isNotEmpty() && expected.isEmpty(), StreamVariants.excludedOnly(input, policy))
                for (ceiling in listOf(0, 192, 320, Int.MAX_VALUE)) {
                    val actual = StreamVariants.full(input, policy, ceiling)
                    assertEquals(expected.toSet(), actual.toSet())
                    val best = expected.maxByOrNull { if (it.bitrateInKbps > ceiling) -it.bitrateInKbps else it.bitrateInKbps }
                    assertEquals(best, actual.firstOrNull())
                }
            }
        }
    }

    @Test
    fun codecFilterAppliesToRequestsAndUnexpectedHighQualityReplies() {
        val noAac = CodecPolicy(excludeAac = true)
        val noFlac = CodecPolicy(excludeFlac = true)
        val mp3Only = CodecPolicy(excludeFlac = true, excludeAac = true)
        val codecs = "flac,flac-mp4,aac-mp4,aac,mp3"
        assertEquals("flac,flac-mp4,mp3", StreamVariants.requestCodecs(codecs, noAac))
        assertEquals("aac-mp4,aac,mp3", StreamVariants.requestCodecs(codecs, noFlac))
        assertEquals("mp3", StreamVariants.requestCodecs(codecs, mp3Only))
        assertEquals("", StreamVariants.requestCodecs("aac-mp4,AAC", mp3Only))
        for (codec in listOf("AAC", "aac-mp4", "he-aac", null, "", "unknown")) {
            assertEquals(null, StreamVariants.hqQuality(codec, 320, noAac))
        }
        assertTrue(noAac.allows("FLAC-MP4"))
        assertTrue(mp3Only.allowsLocal(null))
        assertFalse(mp3Only.allows(null))
        assertEquals("mp3", StreamVariants.hqQuality("MP3", 320, mp3Only)?.codec)
        assertEquals("aac-mp4", StreamVariants.hqQuality("AAC-MP4", 256, noFlac)?.codec)
        assertEquals(null, StreamVariants.hqQuality("flac", 1411, noFlac))
        assertEquals(null, StreamVariants.hqQuality("mp3", 192, mp3Only))
    }

    @Test
    fun balancedChoosesFullFormatsBelowCeilingThenClosestAbove() {
        val offers = listOf(v("mp3", 320), v("aac", 256), v("mp3", 160), v("aac", 192), v("aac", 64, true))
        assertEquals(listOf(192, 160, 256, 320), StreamVariants.balanced(offers).map { it.bitrateInKbps })
        assertEquals(160, StreamVariants.economical(offers).first().bitrateInKbps)
    }

    @Test
    fun highestBitrateWinsWhateverTheCodec() {
        // The old code took the best MP3 only, so an AAC 256 offer played as MP3 192
        assertEquals(listOf("aac256", "mp3192", "mp3128"), ranked(v("mp3", 192), v("aac", 256), v("mp3", 128)))
    }

    @Test
    fun aacGoesFirstAtAnEqualBitrate() {
        assertEquals(listOf("aac192", "mp3192"), ranked(v("mp3", 192), v("aac", 192)))
    }

    @Test
    fun mp3_320IsChosenWhenOffered() {
        assertEquals("mp3320", ranked(v("mp3", 320), v("aac", 192), v("mp3", 192)).first())
    }

    @Test
    fun previewsAndUnknownCodecsAreSkipped() {
        assertEquals(listOf("mp3192"), ranked(v("mp3", 320, preview = true), v("flac", 999), v("mp3", 192)))
    }

    @Test
    fun onlyAPreviewIsStillPlayable() {
        assertEquals(listOf("mp3128"), ranked(v("mp3", 128, preview = true)))
    }

    @Test
    fun betterDecidesWhetherADownloadIsUpgraded() {
        fun q(codec: String, kbps: Int) = TrackPreloadManager.StreamQuality(codec, kbps)
        // Lossless beats any lossy stream
        assertTrue(StreamVariants.isBetter(q("flac", 1411), q("mp3", 320)))
        assertTrue(StreamVariants.isBetter(q("flac-mp4", 0), q("mp3", 320)))
        assertTrue(StreamVariants.isBetter(q("flac", 1411), q("aac", 256)))
        assertFalse(StreamVariants.isBetter(q("mp3", 320), q("flac", 1411)))
        assertFalse(StreamVariants.isBetter(q("mp3", 320), q("flac-mp4", 0)))

        // HQ 320 beats 192
        assertTrue(StreamVariants.isBetter(q("mp3", 320), q("mp3", 192)))
        assertTrue(StreamVariants.isBetter(q("mp3", 320), q("aac", 192)))

        // AAC vs MP3
        assertTrue(StreamVariants.isBetter(q("aac", 256), q("mp3", 192)))
        assertTrue(StreamVariants.isBetter(q("aac", 192), q("mp3", 192)))
        assertFalse(StreamVariants.isBetter(q("mp3", 192), q("mp3", 192)))
        assertFalse(StreamVariants.isBetter(q("mp3", 128), q("mp3", 192)))
    }

    @Test
    fun describeListsTheOfferBestFirst() {
        assertEquals("AAC 192 · MP3 192 · MP3 128 (фрагмент)", StreamVariants.describe(listOf(v("mp3", 128, true), v("mp3", 192), v("aac", 192))))
    }

    @Test
    fun parsesTheServerResponse() {
        val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }
        val body = """{"result":[
            {"codec":"mp3","gain":false,"preview":false,"downloadInfoUrl":"https://x/1","direct":false,"bitrateInKbps":192},
            {"codec":"aac","preview":false,"downloadInfoUrl":"https://x/2","bitrateInKbps":64}]}"""
        val offered = json.decodeFromString<ResponseWrapper<List<DownloadInfoResponseDto>>>(body).result!!
        assertEquals(listOf("mp3192", "aac64"), StreamVariants.ranked(offered).map { "${it.codec}${it.bitrateInKbps}" })
    }

    @Test
    fun linkPathNamesTheCodec() {
        assertTrue(Md5Helper.generateStreamUrl("h.example", "/p/1", "ts", "s", "aac").startsWith("https://h.example/get-aac/"))
        assertTrue(Md5Helper.generateMp3Url("h.example", "/p/1", "ts", "s").startsWith("https://h.example/get-mp3/"))
    }
}
