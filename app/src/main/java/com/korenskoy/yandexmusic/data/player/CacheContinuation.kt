package com.korenskoy.yandexmusic.data.player

/** Carries the actual HTTP status through Media3's forwarding data sources, never a server-supplied pseudo-header. */
internal class StreamResponseHeaders(
    val status: Int,
    private val headers: Map<String, List<String>>,
    val startTail: ((Int, kotlinx.coroutines.CoroutineScope, (ByteArray) -> Unit) -> ResponseTail?)? = null,
    val catalogueDurationUs: Long? = null
) : Map<String, List<String>> by headers {
    override fun equals(other: Any?): Boolean = headers == other
    override fun hashCode(): Int = headers.hashCode()
}

/** A strong validator is scoped to a resource, not globally unique across URLs. */
internal class CacheContinuation private constructor(
    private val requested: String,
    private val resolved: String,
    private val validator: String,
    private val length: Long
) {
    fun matches(request: String, response: String?, headers: Map<String, List<String>>, offset: Long, remaining: Long): Boolean {
        if (headers !is StreamResponseHeaders || headers.status != 206 || offset !in 1 until length) return false
        if (request != requested || response != resolved || remaining != length - offset) return false
        return headers.single("ETag") == validator && headers.identityEncoding() &&
            headers.single("Content-Length")?.toLongOrNull() == remaining &&
            headers.single("Content-Range").equals("bytes $offset-${length - 1}/$length", ignoreCase = true)
    }

    companion object {
        private val strongTag = Regex("\"[!#-~\\x80-\\xFF]+\"")

        private fun StreamResponseHeaders.single(name: String): String? =
            this[name]?.singleOrNull()?.trim()

        private fun StreamResponseHeaders.identityEncoding() =
            !containsKey("Content-Encoding") || single("Content-Encoding").equals("identity", ignoreCase = true)

        fun start(request: String, response: String?, headers: Map<String, List<String>>, length: Long): CacheContinuation? {
            if (headers !is StreamResponseHeaders || headers.status != 200) return null
            if (response == null || length <= 0) return null
            if (headers.containsKey("Content-Range") || !headers.identityEncoding()) return null
            if (headers.single("Content-Length")?.toLongOrNull() != length) return null
            val tag = headers.single("ETag")?.takeIf(strongTag::matches) ?: return null
            return CacheContinuation(request, response, tag, length)
        }
    }
}
