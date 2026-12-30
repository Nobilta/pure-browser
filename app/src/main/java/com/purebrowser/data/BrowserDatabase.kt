package com.purebrowser.data

import androidx.core.net.toUri
import android.content.Context
import android.os.CancellationSignal
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * SQLite database for bookmarks, bookmark folders and history.
 * Authoritative schema DDL lives in [onCreate] and [addOrganizationAndSearch] (version 4).
 *
 * Bookmarks table:
 * - id: INTEGER PRIMARY KEY AUTOINCREMENT
 * - title: TEXT NOT NULL
 * - url: TEXT NOT NULL, unique within folder_id
 * - favicon_url: TEXT (nullable)
 * - created_at: INTEGER NOT NULL (timestamp)
 * - folder_id: INTEGER NOT NULL DEFAULT 0 (0 = root)
 * - position: INTEGER NOT NULL DEFAULT 0 (-id for pre-v3 rows)
 * - host: TEXT NOT NULL DEFAULT ''
 *
 * bookmark_folders table:
 * - id: INTEGER PRIMARY KEY AUTOINCREMENT
 * - parent_id: INTEGER NOT NULL DEFAULT 0 (0 = root)
 * - title: TEXT NOT NULL
 * - position: INTEGER NOT NULL DEFAULT 0
 *
 * History table:
 * - id: INTEGER PRIMARY KEY AUTOINCREMENT
 * - title: TEXT NOT NULL
 * - url: TEXT NOT NULL
 * - visit_time: INTEGER NOT NULL (timestamp)
 * - visit_count: INTEGER NOT NULL DEFAULT 1 (added in version 2)
 * - host: TEXT NOT NULL DEFAULT ''
 */
class BrowserDatabase private constructor(context: Context) : SQLiteOpenHelper(
    context,
    DATABASE_NAME,
    null,
    DATABASE_VERSION,
) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE bookmarks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                url TEXT NOT NULL,
                favicon_url TEXT,
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )

        db.execSQL(
            """
            CREATE TABLE history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                url TEXT NOT NULL,
                visit_time INTEGER NOT NULL,
                visit_count INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent(),
        )

        // Index on history.visit_time for fast descending queries
        db.execSQL("CREATE INDEX idx_history_time ON history(visit_time DESC)")

        // Index on history.url for fast lookups
        db.execSQL("CREATE INDEX idx_history_url ON history(url)")
        addOrganizationAndSearch(db)
        addSyncTables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Never drop browsing data during an app upgrade. Version 2 only adds the
        // optional visit counter used by omnibar suggestions; older installations retain
        // every bookmark and history row.
        if (oldVersion < 2) {
            val hasVisitCount = db.rawQuery("PRAGMA table_info(history)", null).use { columns ->
                val nameColumn = columns.getColumnIndexOrThrow("name")
                generateSequence { if (columns.moveToNext()) columns.getString(nameColumn) else null }
                    .any { it == "visit_count" }
            }
            if (!hasVisitCount) db.execSQL(
                "ALTER TABLE history ADD COLUMN visit_count INTEGER NOT NULL DEFAULT 1",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_history_time ON history(visit_time DESC)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_history_url ON history(url)")
        }
        if (oldVersion < 3) addOrganizationAndSearch(db)
        if (oldVersion < 4) {
            // SQLite can't drop the table-level UNIQUE(url) constraint in place.
            val high = db.rawQuery("SELECT seq FROM sqlite_sequence WHERE name='bookmarks'", null)
                .use { if (it.moveToFirst()) it.getLong(0) else 0L }
            db.execSQL("ALTER TABLE bookmarks RENAME TO previous_bookmarks")
            db.execSQL("""CREATE TABLE bookmarks (id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL, url TEXT NOT NULL, favicon_url TEXT, created_at INTEGER NOT NULL,
                folder_id INTEGER NOT NULL DEFAULT 0, position INTEGER NOT NULL DEFAULT 0, host TEXT NOT NULL DEFAULT '')""")
            db.execSQL("""INSERT INTO bookmarks SELECT id,title,url,favicon_url,created_at,folder_id,position,host
                FROM previous_bookmarks""")
            db.execSQL("DROP TABLE previous_bookmarks")
            db.execSQL("UPDATE sqlite_sequence SET seq=MAX(seq,?) WHERE name='bookmarks'", arrayOf(high))
            db.execSQL("CREATE INDEX idx_bookmark_folder ON bookmarks(folder_id, position, id)")
            db.execSQL("CREATE INDEX idx_bookmark_order ON bookmarks(created_at DESC, id DESC)")
            db.execSQL("CREATE INDEX idx_bookmarks_host ON bookmarks(host COLLATE NOCASE)")
            db.execSQL("CREATE INDEX idx_bookmarks_title ON bookmarks(title COLLATE NOCASE)")
            db.execSQL("CREATE INDEX idx_bookmarks_prefix ON bookmarks(url COLLATE NOCASE)")
            addSyncTables(db)
        }
    }

    private fun addSyncTables(db: SQLiteDatabase) {
        db.execSQL("CREATE UNIQUE INDEX bookmark_per_folder ON bookmarks(url, folder_id)")
        db.execSQL("""CREATE TABLE bookmark_sync (remote TEXT PRIMARY KEY, local_id INTEGER NOT NULL,
            parent TEXT NOT NULL, title TEXT NOT NULL, url TEXT, position INTEGER NOT NULL)""")
        db.execSQL("CREATE TABLE bookmark_sync_source (scope TEXT PRIMARY KEY)")
    }

    private fun addOrganizationAndSearch(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE bookmark_folders (id INTEGER PRIMARY KEY AUTOINCREMENT, parent_id INTEGER NOT NULL DEFAULT 0, title TEXT NOT NULL, position INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE INDEX idx_folder_parent ON bookmark_folders(parent_id, position, id)")
        db.execSQL("ALTER TABLE bookmarks ADD COLUMN folder_id INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE bookmarks ADD COLUMN position INTEGER NOT NULL DEFAULT 0")
        db.execSQL("UPDATE bookmarks SET position = -id")
        db.execSQL("CREATE INDEX idx_bookmark_folder ON bookmarks(folder_id, position, id)")
        db.execSQL("CREATE INDEX idx_bookmark_order ON bookmarks(created_at DESC, id DESC)")
        db.execSQL("DROP INDEX IF EXISTS idx_history_time")
        db.execSQL("CREATE INDEX idx_history_time ON history(visit_time DESC, id DESC)")
        for (table in listOf("bookmarks", "history")) {
            db.execSQL("ALTER TABLE $table ADD COLUMN host TEXT NOT NULL DEFAULT ''")
            db.query(table, arrayOf("id", "url"), null, null, null, null, null).use { rows ->
                while (rows.moveToNext()) db.execSQL("UPDATE $table SET host = ? WHERE id = ?",
                    arrayOf<Any>(SearchKey.host(rows.getString(1)), rows.getLong(0)))
            }
            db.execSQL("CREATE INDEX idx_${table}_host ON $table(host COLLATE NOCASE)")
            db.execSQL("CREATE INDEX idx_${table}_title ON $table(title COLLATE NOCASE)")
            db.execSQL("CREATE INDEX idx_${table}_prefix ON $table(url COLLATE NOCASE)")
        }
    }

    companion object {
        private const val DATABASE_NAME = "browser.db"
        private const val DATABASE_VERSION = 4

        private val lock = Any()
        private var shared: BrowserDatabase? = null
        private var references = 0

        /**
         * Returns the process-local helper used by bookmark and history repositories.
         * SQLiteOpenHelper already serialises access, so two independent helpers for the
         * same file only add connection/setup overhead and make close ordering fragile.
         */
        fun acquire(context: Context): BrowserDatabase = synchronized(lock) {
            val helper = shared ?: BrowserDatabase(context.applicationContext).also { shared = it }
            references++
            helper
        }

        /** Releases one repository's reference without closing a helper still in use. */
        fun release(database: BrowserDatabase) = synchronized(lock) {
            references--
            if (references == 0) {
                shared = null
                database.close()
            }
        }
    }
}

/** Shared bounds/escaping rules for user-controlled SQLite search input. */
internal object SqlLike {
    const val MAX_QUERY_LENGTH = 256
    const val MAX_TITLE_LENGTH = 512
    const val MAX_URL_LENGTH = 8_192
    const val MAX_RESULTS = 200

    fun limitClause(limit: Int, offset: Int = 0): String? {
        if (limit == 0 && offset == 0) return null
        // Search callers apply MAX_RESULTS themselves. A folder reload may need the
        // entire already displayed prefix plus a sentinel, including beyond 200 rows.
        val count = if (limit == 0) Int.MAX_VALUE else limit.coerceAtLeast(1)
        return "$offset,$count"
    }

    /** Escapes LIKE metacharacters while keeping substring matching semantics. */
    fun pattern(query: String): String {
        val value = query.trim().take(MAX_QUERY_LENGTH)
        val escaped = buildString(value.length) {
            value.forEach { char ->
                when (char) {
                    '!' -> append("!!")
                    '%', '_' -> append('!').append(char)
                    else -> append(char)
                }
            }
        }
        return "%$escaped%"
    }

    fun prefix(query: String): String = pattern(query).removePrefix("%")

    const val ESCAPE_CLAUSE = " ESCAPE '!'"
}

internal object SearchKey {
    fun prefixQuery(query: String): Pair<String, Array<String>> {
        val text = "title LIKE ?${SqlLike.ESCAPE_CLAUSE} OR url LIKE ?${SqlLike.ESCAPE_CLAUSE}"
        val prefix = SqlLike.prefix(query)
        val host = input(query)
        if (host.isEmpty()) return text to arrayOf(prefix, prefix)
        return "host LIKE ?${SqlLike.ESCAPE_CLAUSE} OR $text" to arrayOf(SqlLike.prefix(host), prefix, prefix)
    }

    fun host(url: String): String = runCatching { url.toUri().host.orEmpty()
        .lowercase(java.util.Locale.ROOT).removePrefix("www.").trimEnd('.') }.getOrDefault("")
    fun input(query: String): String = query.trim().lowercase(java.util.Locale.ROOT)
        .removePrefix("https://").removePrefix("http://").removePrefix("www.").trimEnd('/')
}

/** Called on the IO dispatcher. Stop a stale SQLite scan as soon as its owner is cancelled. */
internal suspend fun <T> cancellableQuery(query: (CancellationSignal) -> T): T =
    suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        if (continuation.isActive) {
            try {
                continuation.resume(query(signal))
            } catch (error: Exception) {
                continuation.resumeWithException(error)
            }
        }
    }
