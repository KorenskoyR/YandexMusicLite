package com.korenskoy.yandexmusic.data.podcast

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.Reader

/** Enforces the same limit on decompressed network data before XML parsing. */
internal class BoundedFeedInput(source: InputStream, private val max: Int) : FilterInputStream(source) {
    private var remaining = max
    override fun read(): Int {
        val value = super.read()
        if (value >= 0 && --remaining < 0) throw IOException("RSS слишком большой")
        return value
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = super.read(b, off, minOf(len, remaining + 1))
        if (n > 0) { remaining -= n; if (remaining < 0) throw IOException("RSS слишком большой") }
        return n
    }
}

/** XML forbids a space between <! and DOCTYPE/ENTITY. Refuse both before the parser reads
 * these characters, even across arbitrary socket boundaries and on Android's Expat reader. */
internal class GuardedFeedReader(private val source: Reader) : Reader() {
    private var tail = ""
    private var first = true
    override fun read(cbuf: CharArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        var n = source.read(cbuf, off, len)
        if (n <= 0) return n
        if (first) {
            first = false
            if (cbuf[off] == '﻿') {
                cbuf.copyInto(cbuf, off, off + 1, off + n)
                n--
                if (n == 0) return read(cbuf, off, len)
            }
        }
        val s = tail + String(cbuf, off, n)
        if (s.any { it.code == 0 } || s.contains("<!DOCTYPE", ignoreCase = true) ||
            s.contains("<!ENTITY", ignoreCase = true)) throw IOException("DTD и объявления сущностей в RSS не поддерживаются")
        tail = s.takeLast(8)
        return n
    }
    override fun close() = source.close()
}
