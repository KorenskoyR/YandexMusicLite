package com.korenskoy.yandexmusic.domain.repository

/** Extra OEM occlusion expressed in unscaled system dp. Zero leaves the system insets in place. */
data class SafeInsets(val left: Int = 0, val right: Int = 0, val top: Int = 0, val bottom: Int = 0) {
    fun clamped() = SafeInsets(limit(left), limit(right), limit(top), limit(bottom))

    private fun limit(value: Int): Int = value.coerceIn(0, SettingsRepository.MAX_SAFE_INSET_DP)

    companion object {
        val LiAuto = SafeInsets(left = 974)
    }
}
