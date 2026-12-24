package com.korenskoy.yandexmusic.data.reserve

/**
 * Validates audio container magic headers and rejects HTML/JSON error pages before committing cache `.part` files.
 */
object AudioHeaderValidator {
    const val MIN_REAL_AUDIO_BYTES = 4_096L

    fun looksLikeErrorPayload(bytes: ByteArray, size: Int): Boolean {
        val len = minOf(size, bytes.size)
        if (len < 4) return false
        val prefix = String(bytes, 0, minOf(len, 16), Charsets.ISO_8859_1).trimStart().lowercase()
        return prefix.startsWith("<html") ||
            prefix.startsWith("<!doc") ||
            prefix.startsWith("<?xml") ||
            prefix.startsWith("{\"err") ||
            prefix.startsWith("{\"name") ||
            prefix.startsWith("{\"mess")
    }

    internal fun isMp4(bytes: ByteArray): Boolean = bytes.size >= 8 &&
        bytes[4] == 0x66.toByte() && bytes[5] == 0x74.toByte() && bytes[6] == 0x79.toByte() && bytes[7] == 0x70.toByte()

    fun isValidAudio(bytes: ByteArray, size: Int, codecHint: String? = null): Boolean {
        val len = minOf(size, bytes.size)
        if (len < 4) return false
        if (looksLikeErrorPayload(bytes, len)) return false

        val isFlac = bytes[0] == 0x66.toByte() && bytes[1] == 0x4C.toByte() && bytes[2] == 0x61.toByte() && bytes[3] == 0x43.toByte()
        val isId3 = bytes[0] == 0x49.toByte() && bytes[1] == 0x44.toByte() && bytes[2] == 0x33.toByte()
        val isFtyp = len >= 8 && isMp4(bytes)
        val isOgg = bytes[0] == 0x4F.toByte() && bytes[1] == 0x67.toByte() && bytes[2] == 0x67.toByte() && bytes[3] == 0x53.toByte()
        val isMpegOrAdtsSync = (bytes[0].toInt() and 0xFF) == 0xFF && (bytes[1].toInt() and 0xE0) == 0xE0

        val hint = codecHint?.lowercase().orEmpty()
        return when {
            hint == "flac" -> isFlac || (isId3 && hasFlacAfterId3(bytes, len))
            hint == "flac-mp4" || hint == "aac-mp4" || hint == "mp4" -> isFtyp || isFlac || isMpegOrAdtsSync
            else -> isFlac || isId3 || isFtyp || isOgg || isMpegOrAdtsSync
        }
    }

    private fun hasFlacAfterId3(bytes: ByteArray, len: Int): Boolean {
        if (len < 14) return false
        val tagSize = ((bytes[6].toInt() and 0x7F) shl 21) or
            ((bytes[7].toInt() and 0x7F) shl 14) or
            ((bytes[8].toInt() and 0x7F) shl 7) or
            (bytes[9].toInt() and 0x7F)
        val hasFooter = (bytes[5].toInt() and 0x10) != 0
        val id3End = 10 + tagSize + if (hasFooter) 10 else 0
        if (id3End < 10 || id3End + 4 > len) return false
        return bytes[id3End] == 0x66.toByte() &&
            bytes[id3End + 1] == 0x4C.toByte() &&
            bytes[id3End + 2] == 0x61.toByte() &&
            bytes[id3End + 3] == 0x43.toByte()
    }
}
