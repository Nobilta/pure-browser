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
class BookmarkFoldersTest {
    @Test fun relativeReorderingUsesWholeDirectoryAndKeepsOtherFoldersUntouched() {
        val manager = BookmarkManager(RuntimeEnvironment.getApplication())
        try {
            val folder = manager.addFolder("Ordered")
            val elsewhere = manager.addFolder("Other")
            val ids = (1..120).map { manager.addBookmark("Item $it", "https://order.test/$it") }
            manager.moveBookmarks(ids.toSet(), folder)
            val other = manager.addBookmark("Other", "https://other.test")
            manager.moveBookmarks(setOf(other), elsewhere)
            manager.moveRelative(ids.first(), false, folder, ids[80], true)
            val expected = ids.drop(1).toMutableList().apply { add(80, ids.first()) }
            assertEquals(expected, manager.getFolderBookmarks(folder, 200).map { it.id })
            assertEquals(listOf(other), manager.getFolderBookmarks(elsewhere).map { it.id })
            assertThrows(IllegalStateException::class.java) { manager.moveRelative(ids[1], false, folder, other, true) }
            assertEquals(expected, manager.getFolderBookmarks(folder, 200).map { it.id })
            manager.moveRelative(ids.first(), false, folder, ids[1], false)
            assertEquals(ids, manager.getFolderBookmarks(folder, 200).map { it.id })
            manager.moveRelative(elsewhere, true, 0, folder, false)
            assertEquals(listOf(elsewhere, folder), manager.getFolders().map { it.id })
        } finally { manager.close() }
    }

    @Test fun upgradingVersionTwoPreservesIdsAndTimestamps() {
        val context = RuntimeEnvironment.getApplication()
        val path = context.getDatabasePath("browser.db").also { it.parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            db.execSQL("CREATE TABLE bookmarks (id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, url TEXT NOT NULL UNIQUE, favicon_url TEXT, created_at INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE history (id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, url TEXT NOT NULL, visit_time INTEGER NOT NULL, visit_count INTEGER NOT NULL DEFAULT 1)")
            db.execSQL("INSERT INTO bookmarks VALUES (42,'中文资料','https://www.example.com/doc',NULL,123456)")
            db.execSQL("INSERT INTO history VALUES (7,'Visited','https://example.org',654321,8)")
            db.version = 2
        }
        val bookmarks = BookmarkManager(context)
        val history = HistoryManager(context)
        try {
            val row = bookmarks.getAllBookmarks().single()
            assertEquals(42L, row.id); assertEquals(123456L, row.createdAt); assertEquals(0L, row.folderId)
            assertEquals(8, history.getAllHistory().single().visitCount)
            assertEquals(row.id, bookmarks.suggestions("example.com").single().id)
            assertEquals(row.id, bookmarks.suggestions("文资").single().id)
        } finally { bookmarks.close(); history.close() }
    }

    @Test fun moveReorderRemoveFolderAndBulkDeletePreserveUnselectedItems() {
        val manager = BookmarkManager(RuntimeEnvironment.getApplication())
        try {
            val root = manager.addFolder("Work")
            val nested = manager.addFolder("Docs", root)
            val a = manager.addBookmark("A", "https://a.test")
            val b = manager.addBookmark("B", "https://b.test")
            val keep = manager.addBookmark("Keep", "https://keep.test")
            manager.moveBookmarks(linkedSetOf(a, b), nested)
            assertEquals(listOf(a, b), manager.getFolderBookmarks(nested).map { it.id })
            manager.moveRelative(b, false, nested, a, false)
            assertEquals(listOf(b, a), manager.getFolderBookmarks(nested).map { it.id })
            manager.removeFolder(nested)
            assertEquals(setOf(a, b), manager.getFolderBookmarks(root).map { it.id }.toSet())
            manager.deleteBookmarks(setOf(a, b))
            assertEquals(listOf(keep), manager.getAllBookmarks().map { it.id })
        } finally { manager.close() }
    }

    @Test fun removingFolderAppendsItsContentsInTheirCurrentOrder() {
        val manager = BookmarkManager(RuntimeEnvironment.getApplication())
        try {
            val parent = manager.addFolder("Parent")
            val removed = manager.addFolder("Remove", parent)
            val firstFolder = manager.addFolder("First", parent)
            val childFolder = manager.addFolder("Child", removed)
            val secondFolder = manager.addFolder("Second", parent)
            val anotherChild = manager.addFolder("Other child", removed)
            manager.moveRelative(anotherChild, true, removed, childFolder, false)
            val bookmarks = (1..5).map { manager.addBookmark("Item $it", "https://example.test/$it") }
            manager.moveBookmarks(bookmarks.take(3).toSet(), parent)
            manager.moveBookmarks(bookmarks.takeLast(2).reversed().toSet(), removed)
            manager.removeFolder(removed)
            assertEquals(bookmarks.take(3) + bookmarks.takeLast(2).reversed(), manager.getFolderBookmarks(parent).map { it.id })
            assertEquals(listOf(firstFolder, secondFolder, anotherChild, childFolder),
                manager.getFolders().filter { it.parentId == parent }.map { it.id })
        } finally { manager.close() }
    }

    @Test fun loadedSelectionsCanExceedTheHtmlTransferLimit() {
        val manager = BookmarkManager(RuntimeEnvironment.getApplication())
        try {
            val target = manager.addFolder("Target")
            val keep = manager.addBookmark("Keep", "https://keep.test")
            val count = BookmarkHtml.MAX_BOOKMARKS + 1
            val entries = List(count) { ImportedBookmark("Item $it", "https://batch.test/$it") }
            assertThrows(IllegalArgumentException::class.java) { manager.importBookmarks(entries) }
            entries.chunked(BookmarkHtml.MAX_BOOKMARKS).forEach { manager.importBookmarks(it) }
            val ids = manager.getAllBookmarks().map { it.id }.filterNot { it == keep }.toSet()
            assertEquals(count, ids.size)
            manager.moveBookmarks(ids, target)
            val moved = manager.findBookmarks(ids)
            assertEquals(count, moved.size)
            assertTrue(moved.all { it.folderId == target })
            assertEquals(0, manager.deleteBookmarks(setOf(999_999_999L)))
            val sample = ids.first()
            assertEquals(1, manager.deleteBookmarks(setOf(sample, 999_999_999L)))
            val remaining = ids - sample
            assertEquals(remaining.size, manager.deleteBookmarks(remaining))
            assertEquals(listOf(keep), manager.getAllBookmarks().map { it.id })
        } finally { manager.close() }
    }

    @Test fun aRemovedBookmarkRestoresItsFolderAndOrder() {
        val manager = BookmarkManager(RuntimeEnvironment.getApplication())
        try {
            val folder = manager.addFolder("Work")
            val id = manager.addBookmark("Docs", "https://docs.test")
            manager.moveBookmarks(linkedSetOf(id), folder)
            val before = manager.findBookmark("https://docs.test")!!
            assertEquals(1, manager.removeBookmark("https://docs.test"))
            assertNull(manager.findBookmark("https://docs.test"))
            val restoredId = manager.restoreBookmark(before)
            assertTrue(restoredId > 0)
            val after = manager.findBookmark("https://docs.test")!!
            assertEquals(folder, after.folderId)
            assertEquals(before.createdAt, after.createdAt)
            assertEquals(before.position, after.position)
        } finally { manager.close() }
    }

    @Test fun restoringIntoADeletedFolderFallsBackToRoot() {
        val manager = BookmarkManager(RuntimeEnvironment.getApplication())
        try {
            val folder = manager.addFolder("Work")
            val id = manager.addBookmark("Docs", "https://docs.test")
            manager.moveBookmarks(linkedSetOf(id), folder)
            val removed = manager.findBookmark("https://docs.test")!!
            manager.removeFolder(folder)
            manager.removeBookmark("https://docs.test")
            assertTrue(manager.restoreBookmark(removed) > 0)
            val restored = manager.findBookmark("https://docs.test")!!
            assertEquals(0L, restored.folderId)
        } finally { manager.close() }
    }

    @Test fun rejectsCyclesAndUnknownDestinationsWithoutMovingData() {
        val manager = BookmarkManager(RuntimeEnvironment.getApplication())
        try {
            val a = manager.addFolder("A")
            val b = manager.addFolder("B", a)
            val id = manager.addBookmark("Keep", "https://keep.test")
            assertThrows(IllegalArgumentException::class.java) { manager.updateFolder(a, "A", b) }
            assertThrows(IllegalArgumentException::class.java) { manager.moveBookmarks(setOf(id), 999) }
            assertEquals(0L, manager.getFolders().first { it.id == a }.parentId)
            assertEquals(0L, manager.getAllBookmarks().single().folderId)
        } finally { manager.close() }
    }

    @Test fun nestedAndEmptyFoldersRoundTripThroughRealRustParser() {
        val manager = BookmarkManager(RuntimeEnvironment.getApplication())
        try {
            val root = manager.addFolder("中文 & Work")
            val leaf = manager.addFolder("Docs", root)
            manager.addFolder("Empty")
            val id = manager.addBookmark("A & B", "https://docs.test/?a=1&b=2")
            manager.moveBookmarks(setOf(id), leaf)
            val parsed = BookmarkHtml.parse(BookmarkHtml.encode(manager.bookmarksForExport(), manager.getFolders()).toString(Charsets.UTF_8))
            assertEquals(listOf("中文 & Work", "Docs"), parsed.entries.single().folderPath)
            assertTrue(parsed.folders.contains(listOf("Empty")))
            manager.clearAll()
            manager.importBookmarks(parsed.entries, parsed.folders)
            assertEquals(3, manager.getFolders().size)
            val result = manager.getAllBookmarks().single()
            assertEquals(listOf("中文 & Work", "Docs"), BookmarkFolders.path(result.folderId, manager.getFolders()).map { it.title })
        } finally { manager.close() }
    }

    @Test fun sameNamedSiblingsKeepNestedBookmarksAndEmptyFoldersAcrossHtmlImports() {
        val manager = BookmarkManager(RuntimeEnvironment.getApplication())
        try {
            for (index in 1..2) {
                val parent = manager.addFolder("Work")
                manager.addFolder("Docs", parent)
                val nested = manager.addFolder("Docs", parent)
                val id = manager.addBookmark("Item $index", "https://work.test/$index")
                manager.moveBookmarks(setOf(id), nested)
            }
            manager.addFolder("Work")
            val parsed = BookmarkHtml.parse(BookmarkHtml.encode(manager.bookmarksForExport(), manager.getFolders()).toString(Charsets.UTF_8))
            assertEquals(7, parsed.folders.size)
            manager.clearAll()
            assertEquals(2, manager.importBookmarks(parsed.entries, parsed.folders))
            assertEquals(0, manager.importBookmarks(parsed.entries, parsed.folders))
            val folders = manager.getFolders()
            assertEquals(7, folders.size)
            val parents = folders.filter { it.parentId == 0L }
            assertEquals(List(3) { "Work" }, parents.map { it.title })
            parents.take(2).forEachIndexed { index, parent ->
                val children = folders.filter { it.parentId == parent.id }
                assertEquals(listOf("Docs", "Docs"), children.map { it.title })
                assertTrue(manager.getFolderBookmarks(children.first().id).isEmpty())
                assertEquals("Item ${index + 1}", manager.getFolderBookmarks(children.last().id).single().title)
            }
            assertTrue(folders.none { it.parentId == parents.last().id })
        } finally { manager.close() }
    }

    @Test fun invalidImportRollsBackFoldersAsWellAsBookmarks() {
        val manager = BookmarkManager(RuntimeEnvironment.getApplication())
        try {
            assertThrows(IllegalArgumentException::class.java) { manager.importBookmarks(listOf(
                ImportedBookmark("Valid", "https://valid.test", listOf("Added")),
                ImportedBookmark("Bad", "javascript:alert(1)"))) }
            assertTrue(manager.getFolders().isEmpty())
            assertTrue(manager.getAllBookmarks().isEmpty())
        } finally { manager.close() }
    }
}
