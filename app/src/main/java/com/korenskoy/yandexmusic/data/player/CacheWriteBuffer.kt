package com.korenskoy.yandexmusic.data.player

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel

/** Single producer. Keep the memory bound independent of Media3's sample/read sizes. */
internal class CacheWriteBuffer {
    private val pending = Channel<ByteArray>(MAX_QUEUED_BYTES / BLOCK_BYTES)
    val chunks: ReceiveChannel<ByteArray> get() = pending
    private var block = ByteArray(BLOCK_BYTES)
    private var used = 0

    /** A slow disk may cost a cache entry, but must never delay audio playback. */
    fun offer(bytes: ByteArray, offset: Int, size: Int): Boolean {
        var copied = 0
        while (copied < size) {
            val count = minOf(size - copied, block.size - used)
            bytes.copyInto(block, used, offset + copied, offset + copied + count)
            copied += count
            used += count
            if (used == BLOCK_BYTES) {
                if (!pending.trySend(block).isSuccess) return false
                block = ByteArray(BLOCK_BYTES)
                used = 0
            }
        }
        return true
    }

    fun finish(): Boolean {
        val complete = used == 0 || pending.trySend(block.copyOf(used)).isSuccess
        pending.close()
        return complete
    }

    fun abort() = pending.cancel()

    internal companion object {
        const val BLOCK_BYTES = 32 * 1024
        const val MAX_QUEUED_BYTES = 2 * 1024 * 1024
    }
}
