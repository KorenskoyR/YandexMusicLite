package com.korenskoy.yandexmusic.data.player

import kotlin.math.pow

/** Splits loudness compensation between attenuation ([player.volume]) and positive DSP makeup ([boostDb]). */
data class LoudnessSplit(val attenuation: Float, val boostDb: Float)

/**
 * Volume normalization from the loudness the service measures for every track (EBU R128, the "r128"
 * field). Loud masters are brought down to [TARGET_LUFS]; quieter tracks are left alone unless positive
 * makeup is requested for quiet talk/news radio stations via [splitFor] + [LoudnessBoostProcessor]. Pure; unit-tested.
 */
object Loudness {
    /** About what streaming services aim at; a typical pop master is at -6..-9 LUFS. */
    const val TARGET_LUFS = -14.0
    /** Radio stations quieter than this (news/talk like Vesti FM -23.7, Sputnik -18.0) are always boosted. */
    const val QUIET_RADIO_THRESHOLD_LUFS = -16.0
    /** Never more than this much quieter: a wrong measurement must not make a track nearly silent. */
    const val MAX_CUT_DB = -12.0
    /** Safe ceiling for digital positive gain before peak limiting. */
    const val MAX_BOOST_DB = 12.0f

    /** The volume multiplier (1 = unchanged) for a track measured at [integratedLufs]; null loudness — unchanged. */
    fun gainFor(integratedLufs: Double?): Float {
        if (integratedLufs == null || integratedLufs.isNaN() || integratedLufs > 0.0 || integratedLufs < -70.0) return 1f
        val cutDb = (TARGET_LUFS - integratedLufs).coerceIn(MAX_CUT_DB, 0.0)
        return 10.0.pow(cutDb / 20.0).toFloat()
    }

    /** Computes attenuation when louder than [targetLufs] and positive [boostDb] when quieter and [allowBoost]. */
    fun splitFor(
        integratedLufs: Double?,
        allowBoost: Boolean,
        targetLufs: Double = TARGET_LUFS
    ): LoudnessSplit {
        if (integratedLufs == null || integratedLufs.isNaN() || integratedLufs > 0.0 || integratedLufs < -70.0) {
            return LoudnessSplit(1f, 0f)
        }
        val diff = targetLufs - integratedLufs
        if (diff <= 0.0) {
            val cutDb = diff.coerceIn(MAX_CUT_DB, 0.0)
            return LoudnessSplit(attenuation = 10.0.pow(cutDb / 20.0).toFloat(), boostDb = 0f)
        }
        val boost = if (allowBoost) diff.toFloat().coerceIn(0f, MAX_BOOST_DB) else 0f
        return LoudnessSplit(attenuation = 1f, boostDb = boost)
    }
}
