package com.korenskoy.yandexmusic.data.player

import android.media.MediaCodecList
import android.media.MediaFormat
import com.korenskoy.yandexmusic.domain.repository.CodecPreferences
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject
import javax.inject.Singleton

enum class SoundQuality { AUTO, EXCELLENT, OPTIMAL, ECONOMY }

/** Only formats the catalogue player knows how to handle. Container names alone are not a codec. */
data class CodecPolicy(val excludeFlac: Boolean = false, val excludeAac: Boolean = false) {
    fun allows(codec: String?): Boolean = when (codec?.trim()?.lowercase()) {
        "mp3" -> true
        "flac", "flac-mp4" -> !excludeFlac
        "aac", "aac-mp4", "he-aac", "aac-lc", "aac+", "aacp" -> !excludeAac
        else -> false
    }

    /** Pre-1.6 downloads were MP3 and had no quality sidecar. Never infer a codec from the file extension. */
    fun allowsLocal(codec: String?): Boolean = codec.isNullOrBlank() || allows(codec)
}

/** The original compatible-sound choice controls only FLAC. AAC always needs an explicit opt-out. */
@Singleton
class SoundMode(
    chosen: Flow<Boolean?>,
    private val save: suspend (Boolean) -> Unit,
    hasFlacDecoder: () -> Boolean,
    private val qualityChoice: Flow<SoundQuality>,
    choices: Flow<CodecPreferences> = chosen.map { CodecPreferences(it) },
    scope: CoroutineScope = soundScope()
) {
    constructor(chosen: Flow<Boolean?>, save: suspend (Boolean) -> Unit, hasFlacDecoder: () -> Boolean) :
        this(chosen, save, kotlinx.coroutines.flow.flowOf(false), hasFlacDecoder)

    constructor(chosen: Flow<Boolean?>, save: suspend (Boolean) -> Unit, economyChoice: Flow<Boolean>, hasFlacDecoder: () -> Boolean) :
        this(chosen, save, hasFlacDecoder, economyChoice.map { if (it) SoundQuality.ECONOMY else SoundQuality.EXCELLENT })

    @Inject
    constructor(settings: SettingsRepository) : this(settings, soundScope())

    internal constructor(settings: SettingsRepository, scope: CoroutineScope) : this(
        settings.compatibleSound, settings::setCompatibleSound, ::deviceHasFlacDecoder,
        settings.soundQuality, settings.codecPreferences, scope
    )

    val quality: StateFlow<SoundQuality> = qualityChoice.stateIn(scope, SharingStarted.Eagerly, SoundQuality.AUTO)
    val economy = quality.map { it == SoundQuality.ECONOMY }.stateIn(scope, SharingStarted.Eagerly, false)
    suspend fun selectedQuality(): SoundQuality = qualityChoice.first()
    suspend fun isEconomy(): Boolean = selectedQuality() == SoundQuality.ECONOMY

    private val decoderPresent by lazy(hasFlacDecoder)

    private val policy = choices.map { CodecPolicy(it.excludeFlac ?: !decoderPresent, it.excludeAac) }
    val codecs: StateFlow<CodecPolicy> = policy.stateIn(scope, SharingStarted.Eagerly, CodecPolicy())
    suspend fun selectedCodecs(): CodecPolicy = policy.first()

    /** For the main thread. False for the moment it takes the saved choice to load. */
    val compatible: StateFlow<Boolean> = codecs.map { it.excludeFlac }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** Always the saved choice: a request must not slip through while it loads. */
    suspend fun isCompatible(): Boolean = selectedCodecs().excludeFlac

    /** Returns once [compatible] says so too, so what happens next already sees the new mode. */
    suspend fun choose(enabled: Boolean) {
        save(enabled)
        compatible.first { it == enabled }
    }
}

private fun soundScope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

/** A device that cannot answer keeps playing as it did. */
internal fun deviceHasFlacDecoder(): Boolean = runCatching {
    MediaCodecList(MediaCodecList.REGULAR_CODECS)
        .findDecoderForFormat(MediaFormat.createAudioFormat("audio/flac", 44_100, 2)) != null
}.getOrDefault(true)
