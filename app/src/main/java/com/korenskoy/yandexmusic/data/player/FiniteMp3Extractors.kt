package com.korenskoy.yandexmusic.data.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ForwardingExtractor
import androidx.media3.extractor.ForwardingExtractorOutput
import androidx.media3.extractor.ForwardingExtractorsFactory
import androidx.media3.extractor.ForwardingSeekMap
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.mp3.Mp3Extractor

/**
 * Without both Content-Length and a duration tag Media3 assumes a live stream, and skips even
 * buffered seeks. Carry a catalogue estimate in-process, never accept duration from HTTP headers.
 * The extractor remains responsible for seekability, offsets and end of input.
 */
@UnstableApi
internal class FiniteMp3Extractors : ForwardingExtractorsFactory(DefaultExtractorsFactory()) {
    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> {
        val result = super.createExtractors(uri, responseHeaders)
        val durationUs = (responseHeaders as? StreamResponseHeaders)?.catalogueDurationUs ?: return result
        val index = result.indexOfFirst { it.underlyingImplementation is Mp3Extractor }
        if (index >= 0) result[index] = FiniteMp3(result[index], durationUs)
        return result
    }

    private class FiniteMp3(extractor: Extractor, val durationUs: Long) : ForwardingExtractor(extractor) {
        override fun init(output: ExtractorOutput) {
            super.init(object : ForwardingExtractorOutput(output) {
                override fun seekMap(seekMap: SeekMap) {
                    if (seekMap.durationUs != C.TIME_UNSET) {
                        super.seekMap(seekMap)
                    } else {
                        super.seekMap(object : ForwardingSeekMap(seekMap) {
                            override fun getDurationUs() = this@FiniteMp3.durationUs
                            override fun isEstimated() = true
                        })
                    }
                }
            })
        }
    }
}
