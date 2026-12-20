package com.korenskoy.yandexmusic.data.player

import android.app.Application
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@OptIn(UnstableApi::class)
class PodcastAudioQualityTest {
    @Test fun averageMp3HasPriorityOverTransportEstimateAndPeak() {
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_MPEG)
            .setAverageBitrate(128_000).setPeakBitrate(192_000).setSampleRate(44_100).build()
        assertEquals("MP3 · 128 кбит/с · 44,1 кГц", podcastAudioQuality(format, 200_000))
    }

    @Test fun flacNeverInventsBitrate() {
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_FLAC).setSampleRate(48_000).build()
        assertEquals("FLAC · 48 кГц", podcastAudioQuality(format))
    }

    @Test fun measuredEstimateIsAlwaysMarkedAndRealPeakIsNotAverage() {
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_MPEG)
            .setPeakBitrate(256_000).setSampleRate(48_000).build()
        assertEquals("MP3 · ≈128 кбит/с · 48 кГц", podcastAudioQuality(format, 128_221))
        assertEquals("MP3 · 256 кбит/с пик · 48 кГц", podcastAudioQuality(format))
    }

    @Test fun uncompressedStereoCalculatesExactBitBudgetWithoutUsingTransport() {
        val pcm = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setSampleRate(44_100)
            .setChannelCount(2).setPcmEncoding(C.ENCODING_PCM_16BIT).build()
        assertEquals("PCM · 1411 кбит/с · 44,1 кГц", podcastAudioQuality(pcm, 9999))
    }

    @Test fun unknownDataAndContainerDoNotBecomeMp3() {
        assertNull(podcastAudioQuality(Format.Builder().build(), 128_000))
        assertNull(podcastAudioQuality(Format.Builder().setSampleMimeType("audio/mp4").build(), -1))
        assertNull(podcastAudioQuality(Format.Builder().setSampleMimeType("video/mp4").build(), 128_000))
        val partial = Format.Builder().setSampleMimeType("audio/mp4").setSampleRate(22_050).build()
        assertEquals("22,05 кГц", podcastAudioQuality(partial))
    }
}
