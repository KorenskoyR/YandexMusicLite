package com.korenskoy.yandexmusic.data.podcast

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

@Serializable
data class PodcastHistoryEntry(
    val episode: PodcastEpisode,
    val feedUrl: String,
    val feedTitle: String,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val completed: Boolean = false
) {
    // A publisher's GUID is opaque and unique *within its feed*. Prefix distinguishes URL fallback.
    internal val episodeKey get() = episode.guid?.let { "guid:$it" } ?: "audio:" + episode.audioUrl
    internal fun matches(other: PodcastHistoryEntry) = feedUrl == other.feedUrl && episodeKey == other.episodeKey
}

/** Device-only, separate from music, accounts and backup. One bounded list, newest played first.
 * Main-thread API; one ordered writer. Periodic progress updates only three scalar columns.
 * Explicit transport changes wait for commit (force-stop does not deliver lifecycle callbacks).
 */
internal class PodcastHistory(context: Context) : AutoCloseable {
    private val db = object : SQLiteOpenHelper(context.applicationContext,
        File(context.noBackupFilesDir, "rss_history_v1.db").absolutePath, null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE entries (id INTEGER PRIMARY KEY AUTOINCREMENT, feed TEXT NOT NULL,
                key TEXT NOT NULL, metadata TEXT NOT NULL, pos INTEGER NOT NULL, duration INTEGER NOT NULL,
                done INTEGER NOT NULL, UNIQUE(feed,key))""")
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "rss-history").apply { isDaemon = true } }
    private val items = MutableStateFlow(read())
    val entries = items.asStateFlow()

    private fun read(): List<PodcastHistoryEntry> = try {
        db.readableDatabase.rawQuery("SELECT feed,metadata,pos,duration,done FROM entries ORDER BY id DESC LIMIT $LIMIT", null).use { c ->
            buildList {
                while (c.moveToNext()) {
                    try {
                        val j = JSONObject(c.getString(1))
                        val chapters = j.optJSONArray("chapters")
                        val episode = PodcastEpisode(j.getString("title"), j.getString("audio"), j.optional("mime"),
                            j.optional("chapterUrl"), j.optional("ccUrl"), j.optional("ccType"),
                            List(chapters?.length() ?: 0) { i -> chapters!!.getJSONArray(i).let { PodcastChapter(it.getLong(0), it.getString(1)) } },
                            guid = j.optional("guid"), artworkUrl = j.optional("art"),
                            enclosureBytes = podcastLength(j.optLong("audioBytes", -1L)))
                        add(PodcastHistoryEntry(episode,c.getString(0),j.getString("feedTitle"),c.getLong(2),c.getLong(3),c.getInt(4) != 0))
                    } catch (_: org.json.JSONException) { /* isolate a damaged entry */ }
                }
            }
        }
    } catch (_: SQLiteException) { emptyList() }

    /** Explicit play selects/reorders a record. Completed entries restart at zero. */
    fun begin(item: PodcastHistoryEntry): PodcastHistoryEntry {
        val old = items.value.firstOrNull(item::matches)
        val next = item.copy(positionMs = old?.takeUnless { it.completed }?.positionMs ?: 0, durationMs = old?.durationMs ?: 0)
        items.value = (listOf(next) + items.value.filterNot(item::matches)).take(LIMIT)
        write(urgent = true) { sql ->
            val e = next.episode
            val meta = JSONObject().put("feedTitle", next.feedTitle).put("title", e.title).put("audio", e.audioUrl)
                .put("art", e.artworkUrl).put("mime", e.mimeType).put("guid", e.guid).put("chapterUrl", e.chaptersUrl)
                .put("audioBytes", e.enclosureBytes)
                .put("ccUrl", e.transcriptUrl).put("ccType", e.transcriptType)
            if (e.inlineChapters.isNotEmpty()) meta.put("chapters", JSONArray().apply {
                e.inlineChapters.forEach { put(JSONArray().put(it.startMs).put(it.title)) }
            })
            sql.beginTransaction()
            try {
                val row = fields(next).apply { put("feed", next.feedUrl); put("key", next.episodeKey); put("metadata", meta.toString()) }
                sql.replaceOrThrow("entries", null, row)
                sql.execSQL("DELETE FROM entries WHERE id NOT IN (SELECT id FROM entries ORDER BY id DESC LIMIT $LIMIT)")
                sql.setTransactionSuccessful()
            } finally { sql.endTransaction() }
        }
        return next
    }

    /** Never infer completion from proximity to the end or from a duration estimate. */
    fun checkpoint(item: PodcastHistoryEntry, position: Long, duration: Long, ended: Boolean, urgent: Boolean) {
        val list = items.value
        val old = list.firstOrNull()?.takeIf(item::matches) ?: return
        val known = duration.takeIf { it > 0 } ?: old.durationMs
        val pos = if (ended && known > 0) known else position.coerceAtLeast(0)
        val next = old.copy(positionMs = pos, durationMs = known, completed = ended)
        if (next != old) {
            items.value = listOf(next) + list.drop(1)
            write(urgent) { sql -> sql.update("entries", fields(next), "feed=? AND key=?", arrayOf(next.feedUrl, next.episodeKey)) }
        } else if (urgent && pending != null) {
            // A pause right after a periodic checkpoint still waits for the pending disk write.
            pending?.get()
            pending = null
        }
    }

    private var pending: java.util.concurrent.Future<*>? = null
    private fun write(urgent: Boolean, change: (SQLiteDatabase) -> Unit) {
        pending = writer.submit {
            try { change(db.writableDatabase) } catch (_: SQLiteException) {
                Log.w("PodcastHistory", "Cannot save podcast progress on this device")
            }
        }
        if (urgent) { pending?.get(); pending = null }
    }

    override fun close() { writer.submit { db.close() }.get(); writer.shutdown() }

    private companion object {
        const val LIMIT = 60
        fun JSONObject.optional(name: String): String? = if (isNull(name)) null else getString(name)
        fun fields(item: PodcastHistoryEntry) = ContentValues().apply {
            put("pos", item.positionMs); put("duration", item.durationMs); put("done", if (item.completed) 1 else 0)
        }
    }
}
