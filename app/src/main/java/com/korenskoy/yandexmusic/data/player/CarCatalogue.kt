package com.korenskoy.yandexmusic.data.player

/** Root shape travels in its id. Two simultaneous browsers can send different hints without racing. */
internal object CarCatalogue {
    const val HOME = "car/home"
    const val MUSIC = "car/music"
    const val OFFLINE = "car/offline"
    const val RADIO = "radio"
    const val ALL = "car/all"
    const val COLLECTION = "car/collection"
    const val SOURCES = "car/sources"
    const val RECENT = "car/recent"
    const val SUGGESTED = "car/suggested"
    const val RESUME = "continue"
    const val QUEUE = "car/queue"
    const val QUEUE_TRACK = "car/queue/"

    fun queueId(revision: Long, id: String): String = "$QUEUE_TRACK$revision/$id"
    private const val MORE = "more/"

    fun more(parent: String, offset: Int) = "$MORE$offset/$parent"

    /** Do not recurse into nested continuation links or accept offsets that can overflow indices. */
    fun offset(id: String): Int? {
        if (!id.startsWith(MORE)) return 0
        val path = id.removePrefix(MORE)
        val parent = path.substringAfter('/', "")
        if (parent.isBlank() || parent.startsWith(MORE)) return null
        val n = path.substringBefore('/').toIntOrNull() ?: return null
        return n.takeIf { it > 0 && more(parent, n) == id }
    }
    private const val ROOT = "car/root/"

    const val LEGACY_FLAGS = "androidx.media.MediaBrowserCompat.Extras.KEY_ROOT_CHILDREN_SUPPORTED_FLAGS"
    const val SUPPORTS_SEARCH = "android.media.browse.SEARCH_SUPPORTED"

    fun root(limit: Int) = ROOT + limit.coerceIn(1, 4)

    fun limit(parent: String): Int? =
        if (parent.startsWith(ROOT)) parent.removePrefix(ROOT).toIntOrNull()?.takeIf { it in 1..4 && root(it) == parent }
        else null

    /** The radio tab goes straight to stations. The combined tabs contain clickable rows or nested folders. */
    fun tabs(limit: Int, catalogue: Boolean): List<String> = when {
        limit <= 1 -> listOf(ALL)
        !catalogue -> listOf(OFFLINE, RADIO)
        limit == 2 -> listOf(COLLECTION, SOURCES)
        limit == 3 -> listOf(HOME, MUSIC, SOURCES)
        else -> listOf(HOME, MUSIC, OFFLINE, RADIO)
    }

    /** At most [maximum] items per binder transaction. An unpaged legacy browser receives a continuation folder. */
    fun page(count: Int, page: Int, pageSize: Int, maximum: Int): IntRange {
        val size = pageSize.coerceIn(1, maximum)
        val start = (page.coerceAtLeast(0).toLong() * size).coerceAtMost(count.toLong()).toInt()
        return start until (start.toLong() + size).coerceAtMost(count.toLong()).toInt()
    }
}
