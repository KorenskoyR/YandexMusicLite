package com.korenskoy.yandexmusic.data.network

import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Decrypts AES-CTR encrypted audio streams (`transport: encraw`) returned by `/get-file-info`.
 *
 * Yandex Music serves lossless FLAC tracks as AES-CTR encrypted streams where the IV
 * is 16 zero bytes, and the key is a 16-byte (AES-128) or 32-byte (AES-256) hex string.
 */
object EncrawDecryptor {

    private const val CIPHER_ALGORITHM = "AES/CTR/NoPadding"

    fun hexToBytes(hexString: String): ByteArray {
        val clean = hexString.trim()
        require(clean.length % 2 == 0) { "Hex string length must be even" }
        val result = ByteArray(clean.length / 2)
        for (i in result.indices) {
            val high = Character.digit(clean[i * 2], 16)
            val low = Character.digit(clean[i * 2 + 1], 16)
            require(high != -1 && low != -1) { "Invalid hex character in key" }
            result[i] = ((high shl 4) or low).toByte()
        }
        return result
    }

    /**
     * Initializes an AES-CTR cipher for the given hex key with a 16-byte zero nonce and big-endian block counter
     * advanced to [byteOffset] for accurate seeks and partial downloads.
     */
    fun createCipher(hexKey: String, mode: Int = Cipher.DECRYPT_MODE, byteOffset: Long = 0L): Cipher {
        val keyBytes = hexToBytes(hexKey)
        require(keyBytes.size == 16 || keyBytes.size == 32) {
            "AES key must be 16 or 32 bytes, got ${keyBytes.size}"
        }
        val safeOffset = byteOffset.coerceAtLeast(0L)
        val blockIndex = safeOffset / 16L
        val iv = ByteBuffer.allocate(16).putLong(0L).putLong(blockIndex).array()
        val cipher = Cipher.getInstance(CIPHER_ALGORITHM)
        cipher.init(mode, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
        val skip = (safeOffset % 16L).toInt()
        if (skip > 0) cipher.update(ByteArray(skip))
        return cipher
    }

    /**
     * Wraps an input stream with a 32 KB buffered AES-CTR decrypting stream over [createCipher].
     */
    fun wrapInputStream(inputStream: InputStream, hexKey: String, byteOffset: Long = 0L): InputStream {
        val cipher = createCipher(hexKey, Cipher.DECRYPT_MODE, byteOffset)
        return BufferedCipherInputStream(inputStream, cipher, STREAM_BUFFER_BYTES)
    }

    private const val STREAM_BUFFER_BYTES = 32 * 1024

    private class BufferedCipherInputStream(
        private val upstream: InputStream,
        private val cipher: Cipher,
        bufferSize: Int
    ) : InputStream() {
        private val inBuf = ByteArray(bufferSize)
        private var outBuf = ByteArray(bufferSize)
        private var outPos = 0
        private var outLen = 0
        private var eof = false
        private val single = ByteArray(1)

        override fun read(): Int {
            val n = read(single, 0, 1)
            return if (n < 0) -1 else (single[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (outPos >= outLen) {
                if (eof) return -1
                refill()
            }
            val take = minOf(len, outLen - outPos)
            System.arraycopy(outBuf, outPos, b, off, take)
            outPos += take
            return take
        }

        override fun available(): Int = outLen - outPos

        override fun close() {
            upstream.close()
        }

        private fun refill() {
            outPos = 0
            outLen = 0
            while (!eof && outLen == 0) {
                val read = upstream.read(inBuf, 0, inBuf.size)
                if (read < 0) {
                    finalizeCipher()
                    return
                }
                if (read > 0) decryptChunk(read)
            }
        }

        private fun finalizeCipher() {
            eof = true
            val tail = try {
                cipher.doFinal()
            } catch (e: GeneralSecurityException) {
                throw IOException("Failed to finalize cipher stream", e)
            } catch (e: IllegalStateException) {
                throw IOException("Failed to finalize cipher stream", e)
            }
            if (tail != null && tail.isNotEmpty()) {
                outBuf = tail
                outLen = tail.size
            }
        }

        private fun decryptChunk(read: Int) {
            val needed = cipher.getOutputSize(read)
            if (outBuf.size < needed) outBuf = ByteArray(needed)
            outLen = try {
                cipher.update(inBuf, 0, read, outBuf, 0)
            } catch (e: GeneralSecurityException) {
                throw IOException("Failed to decrypt cipher stream", e)
            } catch (e: IllegalStateException) {
                throw IOException("Failed to decrypt cipher stream", e)
            }
        }
    }

    /**
     * Decrypts an entire byte buffer in memory (used for small payloads or tests).
     */
    fun decrypt(data: ByteArray, hexKey: String): ByteArray {
        val cipher = createCipher(hexKey, Cipher.DECRYPT_MODE)
        return cipher.doFinal(data)
    }
}
