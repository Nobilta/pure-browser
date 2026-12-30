package com.purebrowser.backup

import android.content.ContentValues
import android.content.Context
import android.util.JsonReader
import android.util.JsonToken
import androidx.core.database.sqlite.transaction
import com.purebrowser.cloud.CloudSyncSettingsRepository
import com.purebrowser.core.UrlUtils
import com.purebrowser.data.BookmarkFolders
import com.purebrowser.data.isBookmarkUrl
import com.purebrowser.data.BrowserDatabase
import com.purebrowser.data.SearchKey
import com.purebrowser.data.SqlLike
import org.json.JSONObject

/** A full library snapshot preserves IDs, folder relationships, ordering and visit counts. */
internal object LibraryBackup {
    private val columns = linkedMapOf(
        "bookmark_folders" to listOf("id", "parent_id", "title", "position"),
        "bookmarks" to listOf("id", "title", "url", "favicon_url", "created_at", "folder_id", "position"),
        "history" to listOf("id", "title", "url", "visit_time", "visit_count"),
    )
    private val textColumns = setOf("title", "url", "favicon_url")

    /** Marker handed to the shared row checks when a row element is an array/object. */
    private object InvalidValue

    private val empty: LibrarySnapshot by lazy {
        val output = ChunkedOutput()
        SnapshotWriter(output).use { writer ->
            writer.beginObject()
            columns.forEach { (table, _) ->
                writer.name(table)
                writer.beginArray()
                writer.endArray()
            }
            writer.endObject()
        }
        output.toSnapshot()
    }

    fun empty(): LibrarySnapshot = empty

    /** Compatibility/tree entry point: small tests and old callers still read a JSONObject. */
    fun collect(context: Context): JSONObject = collectSnapshot(context).toJsonObject()

    /**
     * Reads the three tables inside one transaction straight into a chunked UTF-8 snapshot.
     * Nothing is validated here, exactly as before: export precheck validates the collected data.
     */
    fun collectSnapshot(context: Context): LibrarySnapshot {
        val helper = BrowserDatabase.acquire(context)
        return try {
            helper.readableDatabase.transaction {
                val output = ChunkedOutput()
                SnapshotWriter(output).use { writer ->
                    writer.beginObject()
                    columns.forEach { (table, names) ->
                        writer.name(table)
                        writer.beginArray()
                        query(table, names.toTypedArray(), null, null, null, null, "id").use { cursor ->
                            while (cursor.moveToNext()) {
                                writer.beginArray()
                                names.forEachIndexed { i, name ->
                                    when {
                                        cursor.isNull(i) -> writer.nullValue()
                                        name in textColumns -> writer.value(cursor.getString(i))
                                        else -> writer.value(cursor.getLong(i))
                                    }
                                }
                                writer.endArray()
                            }
                        }
                        writer.endArray()
                    }
                    writer.endObject()
                }
                output.toSnapshot()
            }
        } finally { BrowserDatabase.release(helper) }
    }

    /**
     * Copies one JSON value from [reader] into the canonical compact UTF-8 snapshot. Nesting uses
     * the same budget [BackupJson.value] applied, and integer/double tokens keep their distinct
     * types so validation sees exactly the value the old JSONObject tree carried.
     */
    fun read(reader: JsonReader, depth: Int = 2): LibrarySnapshot {
        require(depth <= 128) { "Backup JSON is nested too deeply" }
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            val output = ChunkedOutput()
            SnapshotWriter(output).use { writer -> writeValue(reader, writer, depth) }
            return output.toSnapshot()
        }
        // JSONObject replaces a duplicated name in place (first position, last value). Keep the
        // same semantics so a duplicated table can neither be re-exported nor restored twice.
        // Unknown tables take part in neither validation nor restore, so they are skipped while
        // streaming instead of being copied into the snapshot.
        val members = linkedMapOf<String, LibrarySnapshot>()
        reader.beginObject()
        while (reader.hasNext()) {
            val name = reader.nextName()
            if (name !in columns) {
                BackupJson.skip(reader, depth + 1)
                continue
            }
            val output = ChunkedOutput()
            SnapshotWriter(output).use { writer -> writeValue(reader, writer, depth + 1) }
            members[name] = output.toSnapshot()
        }
        reader.endObject()
        val chunks = ArrayList<ByteArray>()
        var size = 0L
        fun add(bytes: ByteArray) {
            if (bytes.isNotEmpty()) { chunks.add(bytes); size += bytes.size }
        }
        add(byteArrayOf('{'.code.toByte()))
        var first = true
        for ((name, value) in members) {
            if (!first) add(byteArrayOf(','.code.toByte()))
            first = false
            add(BackupJson.quote(name).toByteArray(Charsets.UTF_8))
            add(byteArrayOf(':'.code.toByte()))
            for (chunk in value.chunks) add(chunk)
        }
        add(byteArrayOf('}'.code.toByte()))
        return LibrarySnapshot(chunks, size)
    }

    private fun writeValue(reader: JsonReader, writer: SnapshotWriter, depth: Int) {
        require(depth <= 128) { "Backup JSON is nested too deeply" }
        when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> {
                writer.beginObject()
                reader.beginObject()
                while (reader.hasNext()) {
                    writer.name(reader.nextName())
                    writeValue(reader, writer, depth + 1)
                }
                reader.endObject()
                writer.endObject()
            }
            JsonToken.BEGIN_ARRAY -> {
                writer.beginArray()
                reader.beginArray()
                while (reader.hasNext()) writeValue(reader, writer, depth + 1)
                reader.endArray()
                writer.endArray()
            }
            JsonToken.STRING -> writer.value(reader.nextString())
            JsonToken.BOOLEAN -> writer.value(reader.nextBoolean())
            JsonToken.NULL -> { reader.nextNull(); writer.nullValue() }
            JsonToken.NUMBER -> {
                val number = readNumber(reader)
                if (number is Long) writer.value(number) else writer.value(number.toDouble())
            }
            else -> error("Invalid backup JSON")
        }
    }

    /** Parses a number the same way [BackupJson.value] does: integral longs, otherwise doubles. */
    private fun readNumber(reader: JsonReader): Number {
        val text = reader.nextString()
        val long = text.toLongOrNull()
        return long ?: text.toDouble().also { require(it.isFinite()) }
    }

    /** Canonical bytes for an already validated JSONObject (legacy object/tree entry points). */
    fun snapshot(data: JSONObject): LibrarySnapshot {
        val output = ChunkedOutput()
        SnapshotWriter(output).use { writer -> writeTreeValue(data, writer) }
        return output.toSnapshot()
    }

    /**
     * Writes an org.json value without changing its numeric type. Validation accepts Int/Long
     * only, so an integral Double still has to reach the snapshot as a Double (and be rejected)
     * exactly like it was in the tree.
     */
    private fun writeTreeValue(value: Any?, writer: SnapshotWriter) {
        when (value) {
            null, JSONObject.NULL -> writer.nullValue()
            is JSONObject -> {
                writer.beginObject()
                for (name in value.keys()) {
                    writer.name(name)
                    writeTreeValue(value.get(name), writer)
                }
                writer.endObject()
            }
            is org.json.JSONArray -> {
                writer.beginArray()
                for (index in 0 until value.length()) writeTreeValue(value.get(index), writer)
                writer.endArray()
            }
            is String -> writer.value(value)
            is Boolean -> writer.value(value)
            is Int, is Long -> writer.value((value as Number).toLong())
            is Number -> {
                val double = value.toDouble()
                require(double.isFinite()) { "Forbidden numeric value: $value" }
                writer.value(double)
            }
            else -> error("Unsupported backup value")
        }
    }

    // --- Validation: one set of per-row rules shared by the tree and the snapshot path. ---

    private class TableState {
        val ids = hashSetOf<Long>()
        val urls = hashSetOf<Pair<Long, String>>()
        var rows = 0
        val parents = hashMapOf<Long, Long>()
        val bookmarkFolders = hashSetOf<Long>()
    }

    fun validate(data: JSONObject) {
        val states = hashMapOf<String, TableState>()
        columns.forEach { (table, names) ->
            val rows = data.getJSONArray(table)
            val state = TableState()
            for (i in 0 until rows.length()) {
                val row = rows.getJSONArray(i)
                val values = ArrayList<Any?>(row.length())
                for (index in 0 until row.length()) values.add(row.get(index))
                validateRow(table, names, values, state)
            }
            states[table] = state
        }
        validateTables(states)
    }

    /** Streaming equivalent of [validate] for a snapshot: no rows are ever materialised. */
    fun validate(snapshot: LibrarySnapshot) {
        val states = hashMapOf<String, TableState>()
        snapshot.inputStream().use { input ->
            val reader = JsonReader(BackupJson.source(input))
            reader.beginObject()
            while (reader.hasNext()) {
                val table = reader.nextName()
                val names = columns[table]
                if (names == null) {
                    BackupJson.skip(reader, 2)
                } else {
                    // JSONObject keeps the last value of a duplicated name; do the same.
                    states[table] = readTable(reader, table, names)
                }
            }
            reader.endObject()
            if (reader.peek() != JsonToken.END_DOCUMENT) throw IllegalArgumentException("Invalid backup JSON")
        }
        validateTables(states)
    }

    private fun readTable(reader: JsonReader, table: String, names: List<String>): TableState {
        if (reader.peek() != JsonToken.BEGIN_ARRAY) throw IllegalArgumentException("No value for $table")
        val state = TableState()
        reader.beginArray()
        while (reader.hasNext()) {
            if (reader.peek() != JsonToken.BEGIN_ARRAY) throw IllegalArgumentException("Invalid $table row")
            reader.beginArray()
            val values = ArrayList<Any?>(names.size)
            while (reader.hasNext()) {
                if (values.size >= names.size) throw IllegalArgumentException("Invalid $table row")
                values.add(readValue(reader))
            }
            reader.endArray()
            require(values.size == names.size)
            validateRow(table, names, values, state)
        }
        reader.endArray()
        return state
    }

    private fun readValue(reader: JsonReader): Any? = when (reader.peek()) {
        JsonToken.STRING -> reader.nextString()
        JsonToken.BOOLEAN -> reader.nextBoolean()
        JsonToken.NULL -> { reader.nextNull(); JSONObject.NULL }
        JsonToken.NUMBER -> readNumber(reader)
        JsonToken.BEGIN_OBJECT, JsonToken.BEGIN_ARRAY -> {
            // A row can only hold scalars; still consume arbitrary JSON within the same nesting
            // budget as the old materialising parser so the failure stays a type rejection.
            BackupJson.skip(reader, 5)
            InvalidValue
        }
        else -> error("Invalid backup JSON")
    }

    private fun validateRow(table: String, names: List<String>, values: List<Any?>, state: TableState) {
        require(values.size == names.size)
        state.rows++
        names.forEachIndexed { index, name ->
            val value = values[index]
            if (name == "favicon_url" && value == JSONObject.NULL) return@forEachIndexed
            if (name in textColumns) {
                // Untitled bookmarks/visits store their full URL as the title.
                val limit = if (table == "bookmark_folders") BookmarkFolders.MAX_NAME else SqlLike.MAX_URL_LENGTH
                require(value is String && value.length <= limit)
                require(!value.contains('\u0000'))
                if (table == "bookmark_folders") require(value.isNotBlank())
                if (name == "url") {
                    if (table == "bookmarks") require(isBookmarkUrl(value))
                    else require(UrlUtils.isHttpUrl(value))
                }
            } else {
                require(value is Int || value is Long)
                if (name == "id") require((value as Number).toLong() in 1..1_000_000_000_000L && state.ids.add(value.toLong()))
                if (name == "visit_time") require((value as Number).toLong() >= 0L)
                if (name == "visit_count") require((value as Number).toLong() in 1 until Int.MAX_VALUE.toLong())
            }
        }
        when (table) {
            "bookmark_folders" -> state.parents[(values[0] as Number).toLong()] = (values[1] as Number).toLong()
            "bookmarks" -> {
                val folder = (values[5] as Number).toLong()
                require(state.urls.add(folder to (values[2] as String)))
                state.bookmarkFolders.add(folder)
            }
        }
    }

    private fun validateTables(states: Map<String, TableState>) {
        val folders = states["bookmark_folders"] ?: throw IllegalArgumentException("No value for bookmark_folders")
        val bookmarks = states["bookmarks"] ?: throw IllegalArgumentException("No value for bookmarks")
        states["history"] ?: throw IllegalArgumentException("No value for history")
        require(folders.rows <= BookmarkFolders.MAX_FOLDERS)
        folders.parents.keys.forEach { id ->
            var current = id
            val visited = hashSetOf<Long>()
            while (current != 0L) {
                require(visited.add(current) && visited.size <= BookmarkFolders.MAX_DEPTH)
                current = requireNotNull(folders.parents[current])
            }
        }
        for (folder in bookmarks.bookmarkFolders) require(folder == 0L || folder in folders.parents)
    }

    // Commit the pause before committing new IDs. A failed preference write rolls back the library.
    private fun android.database.sqlite.SQLiteDatabase.resetSync(context: Context) {
        delete("bookmark_sync", null, null)
        delete("bookmark_sync_source", null, null)
        CloudSyncSettingsRepository(context).invalidateBookmarkSyncAfterLibraryRestore()
    }

    fun restore(context: Context, data: JSONObject) {
        val helper = BrowserDatabase.acquire(context)
        try {
            helper.writableDatabase.transaction {
                columns.forEach { (table, names) ->
                    delete(table, null, null)
                    delete("sqlite_sequence", "name = ?", arrayOf(table))
                    val rows = data.getJSONArray(table)
                    for (i in 0 until rows.length()) {
                        val row = rows.getJSONArray(i)
                        val values = ContentValues()
                        names.forEachIndexed { index, name ->
                            when (val value = row.get(index)) {
                                JSONObject.NULL -> values.putNull(name)
                                is String -> values.put(name, value)
                                is Number -> values.put(name, value.toLong())
                            }
                        }
                        if ("url" in names) values.put("host", SearchKey.host(values.getAsString("url")))
                        insertOrThrow(table, null, values)
                    }
                }
                resetSync(context)
            }
        } finally { BrowserDatabase.release(helper) }
    }

    /** Streams the snapshot into the database inside one transaction, row by row. */
    fun restore(context: Context, snapshot: LibrarySnapshot) {
        val helper = BrowserDatabase.acquire(context)
        try {
            helper.writableDatabase.transaction {
                snapshot.inputStream().use { input ->
                    val reader = JsonReader(BackupJson.source(input))
                    reader.beginObject()
                    val restored = hashSetOf<String>()
                    while (reader.hasNext()) {
                        val table = reader.nextName()
                        val names = columns[table]
                        if (names == null) {
                            BackupJson.skip(reader, 2)
                            continue
                        }
                        if (reader.peek() != JsonToken.BEGIN_ARRAY) throw IllegalArgumentException("No value for $table")
                        delete(table, null, null)
                        delete("sqlite_sequence", "name = ?", arrayOf(table))
                        reader.beginArray()
                        while (reader.hasNext()) {
                            if (reader.peek() != JsonToken.BEGIN_ARRAY) throw IllegalArgumentException("Invalid $table row")
                            reader.beginArray()
                            val values = ContentValues()
                            var index = 0
                            while (reader.hasNext()) {
                                val name = names.getOrNull(index)
                                if (name == null) {
                                    // restore(JSONObject) read only the named columns; extra values are ignored.
                                    BackupJson.skip(reader, 5)
                                } else when (reader.peek()) {
                                    JsonToken.NULL -> { reader.nextNull(); values.putNull(name) }
                                    JsonToken.STRING -> values.put(name, reader.nextString())
                                    JsonToken.NUMBER -> values.put(name, readNumber(reader).toLong())
                                    JsonToken.BOOLEAN -> reader.nextBoolean()
                                    JsonToken.BEGIN_OBJECT, JsonToken.BEGIN_ARRAY -> BackupJson.skip(reader, 5)
                                    else -> error("Invalid backup JSON")
                                }
                                index++
                            }
                            reader.endArray()
                            require(index >= names.size)
                            if ("url" in names) values.put("host", SearchKey.host(values.getAsString("url")))
                            insertOrThrow(table, null, values)
                        }
                        reader.endArray()
                        restored.add(table)
                    }
                    reader.endObject()
                    for (table in columns.keys) require(table in restored)
                }
                resetSync(context)
            }
        } finally { BrowserDatabase.release(helper) }
    }
}
