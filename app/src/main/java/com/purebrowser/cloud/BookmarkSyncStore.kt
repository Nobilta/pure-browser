package com.purebrowser.cloud

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.purebrowser.core.UrlUtils
import com.purebrowser.data.BookmarkFolders
import com.purebrowser.data.BookmarkHtml
import com.purebrowser.data.BookmarkManager
import com.purebrowser.data.SearchKey
import org.json.JSONArray

/** One baseline for the currently linked file. Neither IDs nor tombstones enter portable backups. */
internal class BookmarkSyncStore(private val library: BookmarkManager, cfg: CloudSyncConfig) {
    private val root = cfg.folderId
    private val source = JSONArray(listOf(cfg.serverUrl, cfg.username, cfg.bookmarkPath, root)).toString()

    // Old links carry no proof that their last file was plaintext. Only a known plaintext link
    // (or a first pairing) may convert an existing plaintext file when encryption is enabled.
    private val plaintextSource = JSONArray(source).put(CloudBookmarkEncryption.NONE.name).toString()
    private val storedSource = if (cfg.bookmarkEncryption == CloudBookmarkEncryption.NONE) plaintextSource else source

    fun snapshot(): LocalTree = library.writeSync { readTree() }

    private fun SQLiteDatabase.readTree(): LocalTree {
        val folders = library.getFolders()
        val rootDepth = BookmarkFolders.path(root, folders).size
        val children = folders.groupBy { it.parentId }
        val items = arrayListOf<SyncItem>()
        val protected = mutableMapOf<String, MutableMap<Int, Long>>()
        fun visit(parent: Long, key: String) {
            children[parent].orEmpty().forEachIndexed { i, folder ->
                val child = "f${folder.id}"
                items += SyncItem(child, key, SyncXbel.syncTitle(folder.title, null), null, i)
                visit(folder.id, child)
            }
            rawQuery("SELECT id,title,url FROM bookmarks WHERE folder_id=? ORDER BY position,id",
                arrayOf(parent.toString())).use { cursor ->
                var position = 0
                while (cursor.moveToNext()) {
                    val url = cursor.getString(2)
                    if (!UrlUtils.isHttpUrl(url)) {
                        protected.getOrPut(key) { mutableMapOf() }[cursor.position] = cursor.getLong(0)
                        continue
                    }
                    items += SyncItem("b${cursor.getLong(0)}", key, SyncXbel.syncTitle(cursor.getString(1), url), url, position++)
                    require(items.size <= BookmarkHtml.MAX_BOOKMARKS + BookmarkFolders.MAX_FOLDERS)
                }
            }
        }
        visit(root, "")
        require(items.count { !it.folder } <= BookmarkHtml.MAX_BOOKMARKS)
        val base = mutableMapOf<String, SyncItem>()
        val ids = mutableMapOf<String, String>()
        val previousSource = rawQuery("SELECT scope FROM bookmark_sync_source WHERE scope IN (?,?)",
            arrayOf(source, plaintextSource)).use { if (it.moveToFirst()) it.getString(0) else null }
        val linked = previousSource != null
        if (linked) rawQuery("SELECT remote,local_id,parent,title,url,position FROM bookmark_sync", null).use { c ->
            while (c.moveToNext()) {
                val item = SyncItem(c.getString(0), c.getString(2), c.getString(3), c.getString(4), c.getInt(5))
                base[item.id] = item
                ids[item.id] = item.localKey(c.getLong(1))
            }
        }
        return LocalTree(items, base, ids, folders.size - items.count { it.folder }, rootDepth, protected, linked, plaintextLinked = previousSource == plaintextSource)
    }

    /** Recheck after I/O and commit mappings and content together. No HTTP while SQLite is locked. */
    fun apply(expected: LocalTree, plan: MergePlan, uploaded: Boolean = false): Boolean = library.writeSync {
        val latest = readTree()
        if (latest != expected) {
            if (uploaded && latest.linked == expected.linked && latest.baseline == expected.baseline &&
                latest.localIds == expected.localIds) {
                // The local input to the successful PUT is the common ancestor of the
                // uploaded tree and subsequent local edits. Remote-only rows still need
                // importing, and deleted local rows must keep their assigned identity.
                val remoteIds = plan.localIds.entries.associate { (remote, local) -> local to remote }
                resetBaseline()
                for (row in expected.items) {
                    saveBaseline(row.copy(id = remoteIds.getValue(row.id), parent = remoteIds.getValue(row.parent)),
                        row.id.drop(1).toLong())
                }
            }
            return@writeSync false
        }
        val rows = expected.items.associateBy { it.id }
        val used = plan.items.mapNotNull { plan.localIds[it.id] }.toSet()
        val parents = mutableMapOf("" to root)
        val unchanged = hashSetOf<String>()
        for (item in plan.items) {
            val key = plan.localIds[item.id] ?: continue
            val current = rows.getValue(key)
            val parent = plan.localIds[item.parent] ?: continue
            if (current == item.copy(id = key, parent = parent)) unchanged += item.id
        }
        if (expected.linked && expected.plaintextLinked == (storedSource == plaintextSource) && plan.items.associateBy { it.id } == expected.baseline &&
            plan.items.size == unchanged.size && used.size == rows.size &&
            plan.items.all { expected.localIds[it.id] == plan.localIds[it.id] }) return@writeSync true

        for ((key, row) in rows) {
            if (key !in used) delete(if (row.folder) "bookmark_folders" else "bookmarks", "id=?", arrayOf(key.drop(1)))
        }
        // A swap of two URLs or folder moves may otherwise transiently violate the unique index.
        for (item in plan.items) {
            val key = plan.localIds[item.id] ?: continue
            if (!item.folder && item.id !in unchanged) {
                execSQL("UPDATE bookmarks SET folder_id=-id WHERE id=?", arrayOf(key.drop(1).toLong()))
            }
        }
        // Merge positions only count web bookmarks. Keep each local-only link in its own slot.
        for (slots in expected.privateSlots.values) {
            for ((position, id) in slots) execSQL("UPDATE bookmarks SET position=? WHERE id=?", arrayOf(position.toLong(), id))
        }
        val offsets = mutableMapOf<String, Int>()
        fun localPosition(item: SyncItem): Int {
            if (item.folder) return item.position
            val slots = expected.privateSlots[plan.localIds[item.parent]] ?: return item.position
            var offset = offsets[item.parent] ?: 0
            while (item.position + offset in slots) offset++
            offsets[item.parent] = offset
            return item.position + offset
        }
        resetBaseline()
        for (item in plan.items) {
            val key = plan.localIds[item.id]
            val oldId = key?.drop(1)?.toLong()
            val table = if (item.folder) "bookmark_folders" else "bookmarks"
            val values = ContentValues().apply {
                put("title", item.title)
                put("position", localPosition(item))
                put(if (item.folder) "parent_id" else "folder_id", parents.getValue(item.parent))
                if (item.url != null) {
                    put("url", item.url)
                    put("host", SearchKey.host(item.url))
                    if (oldId == null) put("created_at", System.currentTimeMillis())
                    else if (rows[key]?.url != item.url) putNull("favicon_url")
                }
            }
            val id = if (oldId == null) insertOrThrow(table, null, values) else {
                // Normalize all positions when a sibling was inserted or removed.
                check(update(table, values, "id=?", arrayOf(oldId.toString())) == 1)
                oldId
            }
            if (item.folder) parents[item.id] = id
            saveBaseline(item, id)
        }
        BookmarkFolders.validate(library.getFolders())
        true
    }

    private fun SQLiteDatabase.resetBaseline() {
        delete("bookmark_sync", null, null)
        delete("bookmark_sync_source", null, null)
        execSQL("INSERT INTO bookmark_sync_source(scope) VALUES(?)", arrayOf(storedSource))
    }

    private fun SQLiteDatabase.saveBaseline(item: SyncItem, id: Long) {
        execSQL("INSERT INTO bookmark_sync(remote,local_id,parent,title,url,position) VALUES(?,?,?,?,?,?)",
            arrayOf<Any?>(item.id, id, item.parent, item.title, item.url, item.position))
    }
}
