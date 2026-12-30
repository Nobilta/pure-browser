package com.purebrowser.data

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BookmarkFolderIdentityTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private val url = "https://example.test/article"

    @Test fun undoAfterFolderDeletionDoesNotOverwriteAnIndependentRootCopy() {
        val library = BookmarkManager(context)
        try {
            library.addBookmark("Original", url, "root-icon")
            val original = library.getFolderBookmarks(0).single()
            val folder = library.addFolder("Work")
            library.addBookmark("Work copy", url, "work-icon", folder)
            val copy = library.getFolderBookmarks(folder).single()
            library.deleteBookmarks(setOf(copy.id))
            library.removeFolder(folder)
            assertEquals(-1L, library.restoreBookmark(copy))
            assertEquals(listOf(original), library.getAllBookmarks())
        } finally { library.close() }
    }

    @Test fun deletingFolderWithIdenticalCopyKeepsParentIdentityAndMovesOtherChildren() {
        val library = BookmarkManager(context)
        try {
            val parentId = library.addBookmark("Original", url)
            val folder = library.addFolder("Copies")
            assertTrue(library.copyBookmark(parentId, folder))
            val other = library.addBookmark("Other", "https://other.test/", folderId = folder)
            library.removeFolder(folder)
            assertEquals(setOf(parentId, other), library.getFolderBookmarks(0).map { it.id }.toSet())
            assertTrue(library.getFolders().isEmpty())
        } finally { library.close() }
    }

    @Test
    fun upgradingVersionThreePreservesFoldersHistoryAndDeletedHighIds() {
        val path = context.getDatabasePath("browser.db").also { it.parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            db.execSQL("""CREATE TABLE bookmarks (id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL,
                url TEXT NOT NULL UNIQUE, favicon_url TEXT, created_at INTEGER NOT NULL,
                folder_id INTEGER NOT NULL DEFAULT 0, position INTEGER NOT NULL DEFAULT 0,
                host TEXT NOT NULL DEFAULT '')""")
            db.execSQL("""CREATE TABLE bookmark_folders (id INTEGER PRIMARY KEY AUTOINCREMENT,
                parent_id INTEGER NOT NULL DEFAULT 0, title TEXT NOT NULL, position INTEGER NOT NULL DEFAULT 0)""")
            db.execSQL("""CREATE TABLE history (id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL,
                url TEXT NOT NULL, visit_time INTEGER NOT NULL, visit_count INTEGER NOT NULL DEFAULT 1,
                host TEXT NOT NULL DEFAULT '')""")
            db.execSQL("CREATE INDEX idx_bookmark_folder ON bookmarks(folder_id, position, id)")
            db.execSQL("CREATE INDEX idx_bookmark_order ON bookmarks(created_at DESC, id DESC)")
            for (field in listOf("host", "title", "url")) {
                val suffix = if (field == "url") "prefix" else field
                db.execSQL("CREATE INDEX idx_bookmarks_$suffix ON bookmarks($field COLLATE NOCASE)")
            }
            db.execSQL("INSERT INTO bookmark_folders VALUES (7,0,'Work',3), (9,7,'Read',4)")
            db.execSQL("INSERT INTO bookmarks VALUES (42,'Saved',?,'icon',12345,9,-2,'example.test')", arrayOf(url))
            db.execSQL("INSERT INTO bookmarks VALUES (90,'Old','https://old.test',NULL,12346,0,0,'old.test')")
            db.execSQL("DELETE FROM bookmarks WHERE id = 90")
            db.execSQL("INSERT INTO history VALUES (12,'Visit',?,67890,8,'example.test')", arrayOf(url))
            db.version = 3
        }

        val library = BookmarkManager(context)
        val history = HistoryManager(context)
        try {
            val original = Bookmark(42, "Saved", url, "icon", 12345, 9, -2)
            assertEquals(original, library.getAllBookmarks().single())
            assertEquals(listOf(BookmarkFolder(7, 0, "Work", 3), BookmarkFolder(9, 7, "Read", 4)), library.getFolders())
            assertEquals(HistoryEntry(12, "Visit", url, 67890, 8), history.getAllHistory().single())
            library.writeSync {
                assertEquals(4, version)
                rawQuery("SELECT host FROM bookmarks WHERE id = 42", null).use {
                    assertTrue(it.moveToFirst())
                    assertEquals("example.test", it.getString(0))
                }
                for (table in listOf("bookmark_sync", "bookmark_sync_source")) {
                    rawQuery("SELECT * FROM $table", null).use { assertFalse(it.moveToFirst()) }
                }
            }
            val fresh = library.addBookmark("At root", url)
            assertTrue("Deleted bookmark IDs cannot be recycled", fresh > 90)
            assertEquals(fresh, library.addBookmark("Root updated", url))
            assertEquals(original, library.getFolderBookmarks(9).single())
            assertEquals(2, library.countBookmarks())
        } finally {
            history.close()
            library.close()
        }
    }

    @Test
    fun copiesRemainIndependentAcrossEditingRemovalAndUndo() {
        val library = BookmarkManager(context)
        try {
            val folder = library.addFolder("Work")
            val rootId = library.addBookmark("Root", url, "root-icon")
            assertTrue(library.copyBookmark(rootId, folder))
            val localId = library.getFolderBookmarks(folder).single().id
            assertNotEquals(rootId, localId)
            assertEquals(localId, library.addBookmark("Work copy", url, "work-icon", folder))
            assertTrue(library.copyBookmark(rootId, folder))
            val copy = library.getFolderBookmarks(folder).single()
            assertEquals("Work copy", copy.title)
            assertEquals("work-icon", copy.faviconUrl)
            val root = library.findBookmark(url)!!
            assertEquals(rootId, root.id)
            assertEquals(1, library.removeBookmark(url))
            assertTrue(library.isBookmarked(url))
            assertEquals(copy, library.findBookmark(url))
            assertEquals(rootId, library.restoreBookmark(root))
            assertEquals(copy, library.getFolderBookmarks(folder).single())
            val other = library.addBookmark("Other", "https://other.test")
            assertThrows(android.database.sqlite.SQLiteConstraintException::class.java) {
                library.moveBookmarks(linkedSetOf(other, rootId), folder)
            }
            assertEquals(0L, library.findBookmarks(setOf(other)).single().folderId)
            library.deleteBookmarks(setOf(other))
            assertTrue(library.updateBookmark(localId, "Edited", "https://edited.test"))
            assertNull(library.getFolderBookmarks(folder).single().faviconUrl)
            assertEquals("Root", library.findBookmark(url)!!.title)
            assertEquals("root-icon", library.findBookmark(url)!!.faviconUrl)
            assertEquals(2, library.countBookmarks())
        } finally {
            library.close()
        }
    }

    @Test
    fun repeatedSiblingNamesAndIdenticalUrlsRoundTripUnderSelectedRoot() {
        val library = BookmarkManager(context)
        try {
            val root = library.addFolder("Sync")
            val outsider = library.addBookmark("Outside", url)
            val folders = listOf(listOf("Docs"), listOf("Docs"))
            val rows = listOf(
                ImportedBookmark("First", url, folders[0], 1),
                ImportedBookmark("Duplicate", url, folders[0], 1),
                ImportedBookmark("Second", url, folders[1], 2),
                ImportedBookmark("Sync root", url),
            )
            assertEquals(3, library.importBookmarks(rows, folders, root))
            val before = library.exportSnapshot()
            assertEquals(0, library.importBookmarks(rows, folders, root))
            assertEquals(before, library.exportSnapshot())
            val siblings = library.getFolders().filter { it.parentId == root }
            assertEquals(2, siblings.size)
            assertEquals(listOf("First", "Second"), siblings.map { library.getFolderBookmarks(it.id).single().title })
            assertEquals("Sync root", library.getFolderBookmarks(root).single().title)
            assertEquals(outsider, library.getFolderBookmarks(0).single().id)

            val parsed = BookmarkHtml.parse(BookmarkHtml.encode(before.entries, before.folders).toString(Charsets.UTF_8))
            assertEquals(4, parsed.entries.size)
            assertEquals(4, parsed.entries.map { it.folderNumber }.distinct().size)
            assertEquals(4, library.replaceAllBookmarks(parsed.entries, parsed.folders))
            assertEquals(before.entries.map { it.title }.toSet(), library.getAllBookmarks().map { it.title }.toSet())
            assertEquals(4, library.getAllBookmarks().map { it.folderId }.distinct().size)
        } finally {
            library.close()
        }
    }
}
