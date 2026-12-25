package com.purebrowser.data

import androidx.core.database.sqlite.transaction
import android.content.ContentValues
import android.content.Context
import android.os.CancellationSignal
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.util.Log

/** One row restored from a backup file; visit time and count are preserved, not re-stamped. */
data class ImportedHistory(val title: String, val url: String, val visitTime: Long, val visitCount: Int) {
    companion object {
        /** Upper bound for a restored counter; a crafted file must not store absurd values. */
        const val MAX_VISIT_COUNT = 1_000_000
    }
}

/** Repository for browsing history. */
class HistoryManager(context: Context) {

    private val db = BrowserDatabase.acquire(context)
    private var closed = false

    /**
     * Adds a visit, coalescing repeated visits to the same URL into one row. The update is
     * performed in one SQL statement so the timestamp and counter cannot drift apart.
     */
    @Synchronized
    fun addHistory(title: String, url: String): Long {
        if (closed) return -1L
        val cleanUrl = url.trim()
        if (cleanUrl.isEmpty() || cleanUrl.length > SqlLike.MAX_URL_LENGTH || '\u0000' in cleanUrl) return -1L
        val cleanTitle = title.replace("\u0000", "").trim().take(SqlLike.MAX_TITLE_LENGTH).ifBlank { cleanUrl }
        val database = db.writableDatabase
        val now = System.currentTimeMillis()

        database.beginTransaction()
        return try {
            val changed = database.compileStatement(
                "UPDATE history SET title = ?, visit_time = ?, host = ?, " +
                    "visit_count = COALESCE(visit_count, 1) + 1 WHERE url = ?",
            ).use { statement ->
                statement.bindString(1, cleanTitle)
                statement.bindLong(2, now)
                statement.bindString(3, SearchKey.host(cleanUrl))
                statement.bindString(4, cleanUrl)
                statement.executeUpdateDelete()
            }
            val id = if (changed > 0) {
                findId(database, cleanUrl)
            } else {
                val values = ContentValues().apply {
                    put("title", cleanTitle)
                    put("url", cleanUrl)
                    put("host", SearchKey.host(cleanUrl))
                    put("visit_time", now)
                    put("visit_count", 1)
                }
                database.insert("history", null, values)
            }
            database.setTransactionSuccessful()
            id
        } catch (error: RuntimeException) {
            // The caller only sees -1, which cannot tell a rejected URL from a full disk or a
            // closed database, so the reason has to reach the log for a bug report to be useful.
            Log.w(TAG, "Unable to record history visit", error)
            -1L
        } finally {
            database.endTransaction()
        }
    }

    /** Gets all history entries, ordered by visit time descending; 0 means no limit. */
    @Synchronized
    fun getAllHistory(limit: Int = 0, offset: Int = 0): List<HistoryEntry> {
        if (closed || limit < 0 || offset < 0) return emptyList()
        val result = mutableListOf<HistoryEntry>()
        db.readableDatabase.query(
            "history",
            COLUMNS,
            null,
            null,
            null,
            null,
            "visit_time DESC, id DESC",
            SqlLike.limitClause(limit, offset),
        ).use { cursor ->
            while (cursor.moveToNext()) result.add(cursor.toHistoryEntry())
        }
        return result
    }

    internal suspend fun searchPage(query: String, limit: Int, offset: Int): List<HistoryEntry> =
        cancellableQuery { searchHistory(query, limit, offset, it) }

    /** Searches history by title or URL with escaped substring matching and a hard cap. */
    @Synchronized
    fun searchHistory(query: String, limit: Int = DEFAULT_SEARCH_LIMIT, offset: Int = 0,
        signal: CancellationSignal? = null): List<HistoryEntry> {
        if (closed || query.isBlank() || limit <= 0 || offset < 0) return emptyList()
        val result = mutableListOf<HistoryEntry>()
        val pattern = SqlLike.pattern(query)
        val boundedLimit = limit.coerceAtMost(SqlLike.MAX_RESULTS)
        db.readableDatabase.query(
            false,
            "history",
            COLUMNS,
            "title LIKE ?${SqlLike.ESCAPE_CLAUSE} OR url LIKE ?${SqlLike.ESCAPE_CLAUSE}",
            arrayOf(pattern, pattern),
            null,
            null,
            "visit_time DESC, id DESC",
            SqlLike.limitClause(boundedLimit, offset),
            signal,
        ).use { cursor ->
            while (cursor.moveToNext()) result.add(cursor.toHistoryEntry())
        }
        return result
    }

    @Synchronized
    fun removeHistory(ids: Set<Long>) {
        check(!closed)
        db.writableDatabase.transaction {
            ids.forEach { delete("history", "id = ?", arrayOf(it.toString())) }
        }
    }

    @Synchronized
    fun clearAll() {
        if (!closed) db.writableDatabase.delete("history", null, null)
    }

    @Synchronized
    fun clearSince(sinceMs: Long, throughMs: Long) {
        check(!closed) { "History database closed" }
        db.writableDatabase.delete("history", "visit_time BETWEEN ? AND ?", arrayOf(sinceMs.toString(), throughMs.toString()))
    }

    @Synchronized
    fun suggestions(query: String, signal: CancellationSignal? = null): List<HistoryEntry> {
        if (closed || query.isBlank()) return emptyList()
        val (selection, args) = SearchKey.prefixQuery(query)
        val first = db.readableDatabase.query(false, "history", COLUMNS,
            selection, args, null, null,
            "visit_time DESC, id DESC", "30", signal).use { c -> buildList { while (c.moveToNext()) add(c.toHistoryEntry()) } }
        // The substring fallback cannot use an index; when the prefix query already filled
        // the result set there is nothing it could add, so do not scan the whole table.
        if (first.size >= 30) return first
        return (first + searchHistory(query, 20, signal = signal)).distinctBy { it.id }
    }

    /**
     * Most recent entries for a backup file. Unlike [getAllHistory] the limit is not
     * clamped to search-result bounds: the caller owns the file-size budget.
     */
    @Synchronized
    fun backupHistory(limit: Int): List<HistoryEntry> {
        // Same rule as the bulk import: a closed repository must not answer with an empty list,
        // because the export it feeds would look like a library with nothing in it.
        check(!closed)
        if (limit <= 0) return emptyList()
        return db.readableDatabase.query("history", COLUMNS, null, null, null, null,
            "visit_time DESC, id DESC", limit.toString()).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.toHistoryEntry()) }
        }
    }

    @Synchronized
    fun countHistory(): Int {
        check(!closed)
        return db.readableDatabase.rawQuery("SELECT COUNT(*) FROM history", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    /**
     * Restores imported rows in one transaction. Import is a merge, never a replace: a
     * URL that already exists keeps the later visit time and the larger visit count, so
     * importing the same file twice cannot duplicate rows or inflate counters.
     *
     * @return how many URLs were inserted; existing ones are merged instead.
     */
    @Synchronized
    fun importHistory(entries: List<ImportedHistory>): Int {
        // Same rule as BookmarkManager.importBookmarks: a closed repository fails loudly rather
        // than answering with zero rows. A caller cannot tell that zero from a merge that added
        // nothing, so it reports the group as applied — the shape that let a half-finished
        // settings import look successful.
        check(!closed)
        if (entries.isEmpty()) return 0
        val database = db.writableDatabase
        return database.transaction {
            var inserted = 0
            entries.forEach { entry ->
                val url = entry.url.trim()
                require(url.isNotEmpty() && url.length <= SqlLike.MAX_URL_LENGTH && '\u0000' !in url) { "History URL out of range" }
                require(entry.visitTime > 0) { "History visit time must be positive" }
                require(entry.visitCount in 1..ImportedHistory.MAX_VISIT_COUNT) { "History visit count out of range" }
                val existing = findId(database, url)
                if (existing < 0) {
                    val values = ContentValues().apply {
                        put("title", entry.title.replace("\u0000", "").trim().take(SqlLike.MAX_TITLE_LENGTH).ifBlank { url })
                        put("url", url)
                        put("host", SearchKey.host(url))
                        put("visit_time", entry.visitTime)
                        put("visit_count", entry.visitCount)
                    }
                    database.insertOrThrow("history", null, values)
                    inserted++
                } else {
                    database.execSQL(
                        "UPDATE history SET visit_time = MAX(visit_time, ?), " +
                            "visit_count = MAX(COALESCE(visit_count, 1), ?) WHERE id = ?",
                        arrayOf<Any>(entry.visitTime, entry.visitCount, existing),
                    )
                }
            }
            inserted
        }
    }

    private fun findId(database: SQLiteDatabase, url: String): Long =
        database.query(
            "history",
            arrayOf("id"),
            "url = ?",
            arrayOf(url),
            null,
            null,
            "visit_time DESC",
            "1",
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else -1L }

    private fun Cursor.toHistoryEntry() = HistoryEntry(
        id = getLong(0),
        title = getString(1),
        url = getString(2),
        visitTime = getLong(3),
        visitCount = getInt(4).coerceAtLeast(1),
    )

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        BrowserDatabase.release(db)
    }

    private companion object {
        const val TAG = "HistoryManager"
        val COLUMNS = arrayOf("id", "title", "url", "visit_time", "visit_count")
        const val DEFAULT_SEARCH_LIMIT = 50
    }
}
