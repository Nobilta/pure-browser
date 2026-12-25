package com.purebrowser.data

import android.content.ContentValues
import android.content.Context
import android.os.CancellationSignal
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.core.database.sqlite.transaction
import com.purebrowser.core.UrlUtils

data class BookmarkExportSnapshot(
    val entries: List<Bookmark>,
    val folders: List<BookmarkFolder>,
    val exportableCount: Int,
    val totalCount: Int,
)

/**
 * Repository for bookmarks.
 *
 * The helper is shared with [HistoryManager], while all database work remains synchronous so
 * callers can choose their dispatcher explicitly. MainActivity and suggestions already run
 * these methods on Dispatchers.IO.
 */
class BookmarkManager(context: Context) {

    private val db = BrowserDatabase.acquire(context)
    private var closed = false

    /**
     * Test seam inside the folder transactions: pauses after tree validation so a concurrent
     * library restore can be shown to wait for the transaction instead of interleaving.
     */
    @androidx.annotation.VisibleForTesting
    internal var afterTreeValidation: (() -> Unit)? = null

    /** Pauses after the entry read so tests can verify the surrounding export transaction. */
    @androidx.annotation.VisibleForTesting
    internal var afterExportRead: (() -> Unit)? = null

    /**
     * Adds or updates a bookmark while preserving the existing row id and creation time.
     * SQLite's CONFLICT_REPLACE deletes the old row before inserting a new one, which breaks
     * references and makes ordering jump unexpectedly; an explicit upsert avoids that.
     */
    @Synchronized
    fun addBookmark(title: String, url: String, faviconUrl: String? = null): Long {
        if (closed) return -1L
        val cleanUrl = url.trim()
        if (cleanUrl.isEmpty() || cleanUrl.length > SqlLike.MAX_URL_LENGTH || '\u0000' in cleanUrl) return -1L
        val cleanTitle = title.replace("\u0000", "").trim().take(SqlLike.MAX_TITLE_LENGTH).ifBlank { cleanUrl }
        val database = db.writableDatabase

        database.beginTransaction()
        return try {
            val updateValues = ContentValues().apply {
                put("title", cleanTitle)
                put("url", cleanUrl)
                put("host", SearchKey.host(cleanUrl))
                val cleanFavicon = faviconUrl?.replace("\u0000", "")?.trim()?.take(SqlLike.MAX_URL_LENGTH)
                if (cleanFavicon == null) putNull("favicon_url")
                else put("favicon_url", cleanFavicon)
            }
            val updated = database.update(
                "bookmarks",
                updateValues,
                "url = ?",
                arrayOf(cleanUrl),
            )
            val id = if (updated > 0) {
                findId(database, cleanUrl)
            } else {
                val insertValues = ContentValues(updateValues).apply {
                    put("created_at", System.currentTimeMillis())
                    put("position", nextPosition(database, "bookmarks", "folder_id", 0, first = true))
                }
                val inserted = database.insertWithOnConflict(
                    "bookmarks",
                    null,
                    insertValues,
                    SQLiteDatabase.CONFLICT_IGNORE,
                )
                if (inserted != -1L) inserted
                else {
                    // Handles a concurrent writer on older SQLite providers. Update the row
                    // that won the race and return its stable id.
                    database.update(
                        "bookmarks",
                        updateValues,
                        "url = ?",
                        arrayOf(cleanUrl),
                    )
                    findId(database, cleanUrl)
                }
            }
            database.setTransactionSuccessful()
            id
        } catch (error: RuntimeException) {
            // The caller only sees -1, which cannot tell a rejected URL from a full disk or a
            // closed database, so the reason has to reach the log for a bug report to be useful.
            Log.w(TAG, "Unable to record bookmark", error)
            -1L
        } finally {
            database.endTransaction()
        }
    }

    /** Checks if a URL is bookmarked. */
    @Synchronized
    fun isBookmarked(url: String): Boolean {
        if (closed) return false
        val cleanUrl = url.trim()
        if (cleanUrl.isEmpty() || cleanUrl.length > SqlLike.MAX_URL_LENGTH) return false
        db.readableDatabase.query(
            "bookmarks",
            arrayOf("id"),
            "url = ?",
            arrayOf(cleanUrl),
            null,
            null,
            null,
            "1",
        ).use { cursor -> return cursor.moveToFirst() }
    }

    /** The row a removal would delete, so it can be offered back from a snackbar. */
    @Synchronized
    fun findBookmark(url: String): Bookmark? {
        if (closed) return null
        val cleanUrl = url.trim()
        if (cleanUrl.isEmpty()) return null
        return db.readableDatabase.query(
            "bookmarks", COLUMNS, "url = ?", arrayOf(cleanUrl), null, null, null, "1",
        ).use { cursor -> if (cursor.moveToFirst()) cursor.toBookmark() else null }
    }

    /** Rows selected by a multi-select delete, including rows outside the visible page. */
    @Synchronized
    fun findBookmarks(ids: Set<Long>): List<Bookmark> {
        if (closed || ids.isEmpty()) return emptyList()
        // SQLite has a bound-parameter ceiling; a multi-page selection can be much larger than
        // one page, so query in bounded chunks rather than failing the undo snapshot.
        return ids.chunked(500).flatMap { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            db.readableDatabase.query(
                "bookmarks", COLUMNS, "id IN ($placeholders)", chunk.map(Long::toString).toTypedArray(),
                null, null, null,
            ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toBookmark()) } }
        }
    }

    /**
     * Puts back a row removed moments ago, keeping its folder, order and creation time when
     * that folder still exists. If the folder was deleted in the meantime the row returns to
     * the root rather than becoming an orphan the folder UI cannot show. A URL that was added
     * again in the window is updated in place instead of failing the undo.
     */
    @Synchronized
    fun restoreBookmark(bookmark: Bookmark): Long {
        if (closed) return -1L
        return try {
            db.writableDatabase.transaction { restoreBookmarkLocked(this, bookmark) }
        } catch (error: RuntimeException) {
            Log.w(TAG, "Unable to restore bookmark", error)
            -1L
        }
    }
    private fun restoreBookmarkLocked(database: SQLiteDatabase, bookmark: Bookmark): Long {
        val folderId = bookmark.folderId.takeIf { it == 0L || folderExists(database, it) } ?: 0L
        val position = if (folderId == bookmark.folderId) {
            bookmark.position
        } else {
            nextPosition(database, "bookmarks", "folder_id", folderId)
        }
        val values = ContentValues().apply {
            put("title", bookmark.title.replace("\u0000", ""))
            put("url", bookmark.url)
            put("host", SearchKey.host(bookmark.url))
            if (bookmark.faviconUrl == null) putNull("favicon_url")
            else put("favicon_url", bookmark.faviconUrl.replace("\u0000", ""))
            put("created_at", bookmark.createdAt)
            put("folder_id", folderId)
            put("position", position)
        }
        val existing = findId(database, bookmark.url)
        return if (existing > 0L) {
            database.update("bookmarks", values, "id = ?", arrayOf(existing.toString()))
            existing
        } else {
            val inserted = database.insertWithOnConflict(
                "bookmarks", null, values, SQLiteDatabase.CONFLICT_IGNORE,
            )
            if (inserted != -1L) inserted else findId(database, bookmark.url)
        }
    }

    private fun folderExists(database: SQLiteDatabase, id: Long): Boolean =
        database.query(
            "bookmark_folders", arrayOf("id"), "id = ?", arrayOf(id.toString()),
            null, null, null, "1",
        ).use { it.moveToFirst() }

    /** Removes a bookmark by URL. */
    @Synchronized
    fun removeBookmark(url: String): Int {
        if (closed) return 0
        return db.writableDatabase.delete("bookmarks", "url = ?", arrayOf(url.trim()))
    }

    /** Gets all bookmarks, ordered by creation time descending; 0 means no explicit limit. */
    @Synchronized
    fun getAllBookmarks(limit: Int = 0, offset: Int = 0): List<Bookmark> {
        if (closed || limit < 0 || offset < 0) return emptyList()
        val result = mutableListOf<Bookmark>()
        db.readableDatabase.query(
            "bookmarks",
            COLUMNS,
            null,
            null,
            null,
            null,
            "created_at DESC, id DESC",
            SqlLike.limitClause(limit, offset),
        ).use { cursor ->
            while (cursor.moveToNext()) result.add(cursor.toBookmark())
        }
        return result
    }

    /** Searches bookmarks by title or URL, with escaped substring matching and a hard cap. */
    @Synchronized
    fun searchBookmarks(query: String, limit: Int = DEFAULT_SEARCH_LIMIT, offset: Int = 0,
        signal: CancellationSignal? = null): List<Bookmark> {
        if (closed || query.isBlank() || limit <= 0 || offset < 0) return emptyList()
        val result = mutableListOf<Bookmark>()
        val pattern = SqlLike.pattern(query)
        val boundedLimit = limit.coerceAtMost(SqlLike.MAX_RESULTS)
        db.readableDatabase.query(
            false,
            "bookmarks",
            COLUMNS,
            "title LIKE ?${SqlLike.ESCAPE_CLAUSE} OR url LIKE ?${SqlLike.ESCAPE_CLAUSE}",
            arrayOf(pattern, pattern),
            null,
            null,
            "created_at DESC, id DESC",
            SqlLike.limitClause(boundedLimit, offset),
            signal,
        ).use { cursor ->
            while (cursor.moveToNext()) result.add(cursor.toBookmark())
        }
        return result
    }

    @androidx.annotation.VisibleForTesting
    @Synchronized
    internal fun clearAll() {
        if (!closed) db.writableDatabase.transaction {
            delete("bookmarks", null, null)
            delete("bookmark_folders", null, null)
        }
    }

    /** Import is one transaction; duplicates keep the user's existing title and identity. */
    @Synchronized
    fun importBookmarks(entries: List<ImportedBookmark>, folders: List<List<String>> = emptyList()): Int {
        check(!closed)
        require(entries.size <= BookmarkHtml.MAX_BOOKMARKS)
        val database = db.writableDatabase
        return database.transaction {
            val ids = HashMap<List<String>, Long>()
            ids[emptyList()] = 0
            // The parser lists each folder before its children. Match repeated sibling names in
            // display order so another import of the same file reuses the same directories.
            val occurrences = HashMap<Pair<Long, String>, Int>()
            fun folderId(path: List<String>, declared: Boolean = false): Long {
                require(path.size <= BookmarkFolders.MAX_DEPTH)
                var parent = 0L
                val cleanedPath = ArrayList<String>(path.size)
                path.forEachIndexed { index, raw ->
                    val title = raw.replace("\u0000", "").trim()
                    require(title.isNotBlank() && title.length <= BookmarkFolders.MAX_NAME)
                    cleanedPath += title
                    val key = cleanedPath.toList()
                    val declaring = declared && index == path.lastIndex
                    if (!declaring && key in ids) {
                        parent = ids.getValue(key)
                        return@forEachIndexed
                    }
                    val ordinal = if (declaring) {
                        val sibling = parent to title
                        (occurrences[sibling] ?: 0).also { occurrences[sibling] = it + 1 }
                    } else 0
                    parent = database.query("bookmark_folders", arrayOf("id"), "parent_id = ? AND title = ?",
                        arrayOf(parent.toString(), title), null, null, "position, id", SqlLike.limitClause(1, ordinal)).use { cursor ->
                        if (cursor.moveToFirst()) cursor.getLong(0) else addFolder(title, parent)
                    }
                    ids[key] = parent
                }
                return parent
            }
            require(folders.size <= BookmarkFolders.MAX_FOLDERS)
            val folderIds = folders.map { folderId(it, declared = true) }
            var inserted = 0
            entries.forEach { entry ->
                require(entry.url.length <= SqlLike.MAX_URL_LENGTH && com.purebrowser.core.UrlUtils.isHttpUrl(entry.url))
                val values = ContentValues().apply {
                    put("title", entry.title.replace("\u0000", "").take(SqlLike.MAX_TITLE_LENGTH).ifBlank { entry.url })
                    put("url", entry.url)
                    put("host", SearchKey.host(entry.url))
                    val target = if (entry.folderNumber == 0) folderId(entry.folderPath) else folderIds[entry.folderNumber - 1]
                    put("folder_id", target)
                    put("position", nextPosition(database, "bookmarks", "folder_id", target))
                    put("created_at", System.currentTimeMillis())
                }
                if (database.insertWithOnConflict("bookmarks", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L) inserted++
            }
            inserted
        }
    }

    /** All HTML export inputs come from one database snapshot. */
    @Synchronized
    fun exportSnapshot(): BookmarkExportSnapshot {
        check(!closed)
        return db.readableDatabase.transaction {
            BookmarkExportSnapshot(
                entries = bookmarksForExport(),
                folders = getFolders(),
                exportableCount = countExportableBookmarks(),
                totalCount = countBookmarks(),
            )
        }
    }

    /**
     * Web bookmarks for the HTML export, up to the export cap.
     *
     * Filtering happens while paging: taking the first 5,000 rows and filtering afterwards
     * could let 5,000 non-web rows hide every valid bookmark behind them.
     */
    @Synchronized
    fun bookmarksForExport(): List<Bookmark> {
        check(!closed)
        val result = ArrayList<Bookmark>(BookmarkHtml.MAX_BOOKMARKS)
        var offset = 0
        while (result.size < BookmarkHtml.MAX_BOOKMARKS) {
            val page = exportPage(offset)
            if (page.isEmpty()) break
            for (bookmark in page) {
                if (result.size >= BookmarkHtml.MAX_BOOKMARKS) break
                if (UrlUtils.isHttpUrl(bookmark.url)) result += bookmark
            }
            offset += page.size
        }
        afterExportRead?.invoke()
        return result
    }

    /** Web bookmarks in the library, without materializing the whole library. */
    @Synchronized
    fun countExportableBookmarks(): Int {
        check(!closed)
        var count = 0
        var offset = 0
        while (true) {
            val page = db.readableDatabase.query(
                "bookmarks", arrayOf("url"), null, null, null, null,
                "folder_id, position, id", SqlLike.limitClause(EXPORT_PAGE_SIZE, offset),
            ).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
            if (page.isEmpty()) break
            count += page.count { UrlUtils.isHttpUrl(it) }
            offset += page.size
        }
        return count
    }

    private fun exportPage(offset: Int): List<Bookmark> =
        db.readableDatabase.query(
            "bookmarks", COLUMNS, null, null, null, null,
            "folder_id, position, id", SqlLike.limitClause(EXPORT_PAGE_SIZE, offset),
        ).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.toBookmark()) }
        }

    /**
     * Rows for a backup file, capped instead of refused: a library larger than the
     * export budget should still produce a usable file. The caller reports what was
     * left out using [countBookmarks].
     */
    @Synchronized
    fun backupBookmarks(limit: Int): List<Bookmark> {
        // Same rule as the bulk import: a closed repository must not answer with an empty list,
        // because the export it feeds would look like a library with nothing in it.
        check(!closed)
        if (limit <= 0) return emptyList()
        return db.readableDatabase.query("bookmarks", COLUMNS, null, null, null, null,
            "folder_id, position, id", limit.toString()).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.toBookmark()) }
        }
    }

    @Synchronized
    fun countBookmarks(): Int {
        check(!closed)
        return db.readableDatabase.rawQuery("SELECT COUNT(*) FROM bookmarks", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    /** Editing preserves row identity and fails atomically when another bookmark owns the URL. */
    @Synchronized
    fun updateBookmark(id: Long, title: String, url: String): Boolean {
        val cleanUrl = url.trim()
        if (closed || cleanUrl.isEmpty() || cleanUrl.length > SqlLike.MAX_URL_LENGTH || '\u0000' in cleanUrl) return false
        val database = db.writableDatabase
        return try {
            val previousUrl = database.query("bookmarks", arrayOf("url"), "id = ?",
                arrayOf(id.toString()), null, null, null, "1").use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else return false
            }
            database.update("bookmarks", ContentValues().apply {
                put("title", title.replace("\u0000", "").trim().take(SqlLike.MAX_TITLE_LENGTH).ifBlank { cleanUrl })
                put("url", cleanUrl)
                put("host", SearchKey.host(cleanUrl))
                if (previousUrl != cleanUrl) putNull("favicon_url")
            }, "id = ?", arrayOf(id.toString())) == 1
        } catch (_: RuntimeException) {
            false
        }
    }

    @Synchronized
    fun getFolders(): List<BookmarkFolder> {
        check(!closed)
        return readFolders(db.readableDatabase)
    }

    /** Reads and validates the folder tree inside the caller's transaction. */
    private fun readFolders(database: SQLiteDatabase): List<BookmarkFolder> =
        database.query("bookmark_folders", arrayOf("id", "parent_id", "title", "position"),
            null, null, null, null, "position, id", (BookmarkFolders.MAX_FOLDERS + 1).toString()).use { c ->
            buildList { while (c.moveToNext()) add(BookmarkFolder(c.getLong(0), c.getLong(1), c.getString(2), c.getLong(3))) }
        }.also(BookmarkFolders::validate)

    @Synchronized
    fun getFolderBookmarks(folderId: Long, limit: Int = 50, offset: Int = 0): List<Bookmark> {
        check(!closed)
        return db.readableDatabase.query("bookmarks", COLUMNS, "folder_id = ?", arrayOf(folderId.toString()),
            null, null, "position, id", SqlLike.limitClause(limit, offset)).use { c ->
            buildList { while (c.moveToNext()) add(c.toBookmark()) }
        }
    }

    @Synchronized
    fun addFolder(title: String, parentId: Long = 0): Long {
        check(!closed)
        val name = title.replace("\u0000", "").trim()
        val database = db.writableDatabase
        return database.transaction {
            // Tree checks and the insert share one transaction so a library restore cannot
            // replace the tree between validation and the write.
            val folders = readFolders(this)
            require(name.isNotBlank() && name.length <= BookmarkFolders.MAX_NAME && folders.size < BookmarkFolders.MAX_FOLDERS)
            require(BookmarkFolders.path(parentId, folders).size < BookmarkFolders.MAX_DEPTH)
            afterTreeValidation?.invoke()
            insertOrThrow("bookmark_folders", null, ContentValues().apply {
                put("parent_id", parentId); put("title", name)
                put("position", nextPosition(database, "bookmark_folders", "parent_id", parentId))
            })
        }
    }

    @Synchronized
    fun updateFolder(id: Long, title: String, parentId: Long) {
        check(!closed)
        val name = title.replace("\u0000", "").trim()
        db.writableDatabase.transaction {
            val folders = readFolders(this)
            require(folders.any { it.id == id })
            BookmarkFolders.validate(folders.map { if (it.id == id) it.copy(title = name, parentId = parentId) else it })
            afterTreeValidation?.invoke()
            update("bookmark_folders", ContentValues().apply {
                put("title", name); put("parent_id", parentId)
            }, "id = ?", arrayOf(id.toString()))
        }
    }

    /** Deleting a folder keeps its contents and moves them up one level. */
    @Synchronized
    fun removeFolder(id: Long) {
        check(!closed)
        db.writableDatabase.transaction {
            val folder = readFolders(this).first { it.id == id }
            afterTreeValidation?.invoke()
            fun appendContents(table: String, parent: String) {
                val ids = query(table, arrayOf("id"), "$parent = ?", arrayOf(id.toString()), null, null, "position, id").use { rows ->
                    buildList { while (rows.moveToNext()) add(rows.getLong(0)) }
                }
                var position = nextPosition(this, table, parent, folder.parentId)
                for (child in ids) {
                    execSQL("UPDATE $table SET $parent = ?, position = ? WHERE id = ?", arrayOf(folder.parentId, position++, child))
                }
            }
            appendContents("bookmarks", "folder_id")
            appendContents("bookmark_folders", "parent_id")
            delete("bookmark_folders", "id = ?", arrayOf(id.toString()))
        }
    }

    @Synchronized
    fun moveBookmarks(ids: Set<Long>, folderId: Long) {
        check(!closed)
        db.writableDatabase.transaction {
            BookmarkFolders.path(folderId, readFolders(this))
            afterTreeValidation?.invoke()
            var position = nextPosition(this, "bookmarks", "folder_id", folderId)
            ids.forEach { id ->
                update("bookmarks", ContentValues().apply { put("folder_id", folderId); put("position", position++) },
                    "id = ?", arrayOf(id.toString()))
            }
        }
    }

    @Synchronized
    fun deleteBookmarks(ids: Set<Long>): Int {
        check(!closed)
        var deleted = 0
        db.writableDatabase.transaction {
            ids.forEach { deleted += delete("bookmarks", "id = ?", arrayOf(it.toString())) }
        }
        return deleted
    }

    @Synchronized
    fun moveRelative(id: Long, folder: Boolean, parentId: Long, anchorId: Long, after: Boolean) {
        check(!closed)
        require(id != anchorId)
        val table = if (folder) "bookmark_folders" else "bookmarks"
        val parent = if (folder) "parent_id" else "folder_id"
        db.writableDatabase.transaction {
            val ids = query(table, arrayOf("id"), "$parent = ?", arrayOf(parentId.toString()), null, null, "position, id").use {
                buildList { while (it.moveToNext()) add(it.getLong(0)) }.toMutableList()
            }
            // Resolve stable IDs against the complete directory, not the visible page.
            check(id in ids && anchorId in ids) { "Bookmark directory changed" }
            ids.remove(id)
            ids.add(ids.indexOf(anchorId) + if (after) 1 else 0, id)
            ids.forEachIndexed { index, row ->
                execSQL("UPDATE $table SET position = ? WHERE id = ?", arrayOf<Any>(index, row))
            }
        }
    }

    /** Indexed prefixes lead; bounded substring fallback preserves Chinese/URL search. */
    @Synchronized
    fun suggestions(query: String, signal: CancellationSignal? = null): List<Bookmark> {
        if (closed || query.isBlank()) return emptyList()
        val (selection, args) = SearchKey.prefixQuery(query)
        val first = db.readableDatabase.query(false, "bookmarks", COLUMNS,
            selection, args, null, null,
            "created_at DESC, id DESC", "30", signal).use { c -> buildList { while (c.moveToNext()) add(c.toBookmark()) } }
        // The substring fallback cannot use an index; when the prefix query already filled
        // the result set there is nothing it could add, so do not scan the whole table.
        if (first.size >= 30) return first
        return (first + searchBookmarks(query, 20, signal = signal)).distinctBy { it.id }
    }

    private fun nextPosition(database: SQLiteDatabase, table: String, parent: String, id: Long, first: Boolean = false): Long =
        database.rawQuery("SELECT COALESCE(${if (first) "MIN" else "MAX"}(position), 0) FROM $table WHERE $parent = ?", arrayOf(id.toString())).use {
            it.moveToFirst(); it.getLong(0) + if (first) -1 else 1
        }

    private fun findId(database: SQLiteDatabase, url: String): Long =
        database.query(
            "bookmarks",
            arrayOf("id"),
            "url = ?",
            arrayOf(url),
            null,
            null,
            null,
            "1",
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else -1L }

    private fun Cursor.toBookmark() = Bookmark(
        id = getLong(0),
        title = getString(1),
        url = getString(2),
        faviconUrl = getString(3),
        createdAt = getLong(4),
        folderId = getLong(5),
        position = getLong(6),
    )

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        BrowserDatabase.release(db)
    }

    private companion object {
        const val TAG = "BookmarkManager"
        val COLUMNS = arrayOf("id", "title", "url", "favicon_url", "created_at", "folder_id", "position")
        const val DEFAULT_SEARCH_LIMIT = 50
        const val EXPORT_PAGE_SIZE = 1_024
    }
}
