package com.purebrowser.ui.library

import android.app.Application
import com.purebrowser.backup.LibraryBackup
import com.purebrowser.data.BookmarkManager
import com.purebrowser.data.ImportedBookmark
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BookmarkLibraryRefreshTest {
    /** Holds database work until the test releases it, so the refresh window is observable. */
    private class ManualDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { queue.addLast(block) }
        val pending get() = queue.isNotEmpty()
        fun runOne() = check(queue.isNotEmpty()) { "No queued database work" }.let { queue.removeFirst().run() }
        fun runAll() { while (queue.isNotEmpty()) runOne() }
    }

    private class Harness {
        val scheduler = TestCoroutineScheduler()
        val main = StandardTestDispatcher(scheduler)
        val io = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        val repository = BookmarkManager(RuntimeEnvironment.getApplication())
        var failures = 0
        val library = BookmarkLibrary(scope, repository, io) { failures++ }

        /** Alternates main and database turns until neither has queued work. */
        fun drain() {
            repeat(100) {
                scheduler.runCurrent()
                if (io.pending) { io.runAll(); return@repeat }
                scheduler.runCurrent()
                return
            }
        }

        fun close() {
            scope.cancel()
            repository.close()
        }
    }

    @Test fun busyStaysSetUntilMutationRefreshPublishesAndRetapsAreIgnored() {
        val h = Harness()
        try {
            h.repository.addFolder("Root")
            h.library.refresh(); h.drain()
            assertEquals(listOf("Root"), h.library.folders.map { it.title })

            h.library.mutate { addFolder("First"); addBookmark("Inside", "https://inside.test") }
            h.scheduler.runCurrent()
            assertTrue("busy begins before the write starts", h.library.busy)
            h.io.runOne() // the database write
            h.scheduler.runCurrent()
            assertTrue("busy must cover the refresh after the write", h.library.busy)
            assertTrue("the refreshed page is not published yet", h.library.entries.isEmpty())

            // A second tap while the refresh is in flight must not start another write.
            h.library.mutate { addFolder("Second"); addBookmark("Late", "https://late.test") }
            h.scheduler.runCurrent()
            h.io.runAll(); h.scheduler.runCurrent()
            h.io.runAll(); h.scheduler.runCurrent()

            assertFalse(h.library.busy)
            assertEquals(listOf("Root", "First"), h.library.folders.map { it.title })
            assertEquals(1, h.library.entries.size)
            assertEquals("Inside", h.library.entries.single().title)
            assertEquals(0, h.failures)
        } finally { h.close() }
    }

    @Test fun aRestoreThatRemovesTheOpenFolderAlsoClearsItsSearchQuery() {
        val h = Harness()
        try {
            val folder = h.repository.addFolder("Folder")
            h.repository.addBookmark("Inside", "https://inside.test").also { h.repository.moveBookmarks(setOf(it), folder) }
            h.library.refresh(); h.drain()
            h.library.openFolder(folder); h.drain()
            h.library.search("Inside")
            h.scheduler.advanceTimeBy(200); h.drain()
            assertEquals("Inside", h.library.query)
            assertEquals(listOf("Inside"), h.library.entries.map { it.title })

            LibraryBackup.restore(RuntimeEnvironment.getApplication(), JSONObject()
                .put("bookmark_folders", JSONArray().put(JSONArray(listOf(90L, 0, "Restored", 0))))
                .put("bookmarks", JSONArray().put(JSONArray(listOf(5L, "Root bookmark", "https://root.test", JSONObject.NULL, 10L, 0, 0))))
                .put("history", JSONArray()))
            h.library.mutate { addFolder("After restore") }
            h.drain()

            assertFalse(h.library.busy)
            assertEquals(0L, h.library.folderId)
            assertEquals("", h.library.query)
            assertEquals(listOf("Root bookmark"), h.library.entries.map { it.title })
            assertEquals(0, h.failures)
        } finally { h.close() }
    }

    @Test fun aRestoreThatRemovesTheOpenFolderReturnsTheLibraryToTheRoot() {
        val h = Harness()
        try {
            val folder = h.repository.addFolder("Folder")
            h.repository.addBookmark("Inside", "https://inside.test").also { h.repository.moveBookmarks(setOf(it), folder) }
            h.library.refresh(); h.drain()
            h.library.openFolder(folder); h.drain()
            assertEquals(folder, h.library.folderId)
            assertEquals(listOf("Inside"), h.library.entries.map { it.title })

            // A library restore replaces the tree while the user is inside the old folder.
            LibraryBackup.restore(RuntimeEnvironment.getApplication(), JSONObject()
                .put("bookmark_folders", JSONArray().put(JSONArray(listOf(90L, 0, "Restored", 0))))
                .put("bookmarks", JSONArray().put(JSONArray(listOf(5L, "Root bookmark", "https://root.test", JSONObject.NULL, 10L, 0, 0))))
                .put("history", JSONArray()))
            h.library.mutate { addFolder("After restore") }
            h.drain()

            assertFalse(h.library.busy)
            assertEquals(0L, h.library.folderId)
            assertEquals(listOf("Restored", "After restore"), h.library.folders.map { it.title })
            assertEquals(listOf("Root bookmark"), h.library.entries.map { it.title })
            assertEquals(0, h.failures)
        } finally { h.close() }
    }

    private fun seedBookmarks(h: Harness, titlePrefix: String, urlPrefix: String, count: Int): List<Long> {
        h.repository.importBookmarks((1..count).map {
            ImportedBookmark("$titlePrefix $it", "$urlPrefix$it")
        })
        return h.repository.getAllBookmarks().filter { it.url.startsWith(urlPrefix) }.map { it.id }
    }

    private fun searchIds(repository: BookmarkManager, query: String): List<Long> {
        val result = mutableListOf<Long>()
        var offset = 0
        while (true) {
            val page = repository.searchBookmarks(query, 200, offset)
            result += page.map { it.id }
            if (page.size < 200) return result
            offset += page.size
        }
    }

    private fun searchUntilLoaded(h: Harness, query: String, target: Int) {
        h.library.search(query)
        h.scheduler.advanceTimeBy(200)
        h.drain()
        while (h.library.entries.size < target && h.library.hasMore) {
            h.library.loadMore()
            h.drain()
        }
        assertEquals(target, h.library.entries.size)
    }

    @Test fun searchRefreshWithTwoHundredLoadedKeepsTheNextRowReachable() {
        val h = Harness()
        try {
            seedBookmarks(h, "Needle", "https://example.test/needle/", 205)
            searchUntilLoaded(h, "needle", 200)
            val expected = searchIds(h.repository, "needle")
            assertEquals(205, expected.size)
            assertTrue(h.library.hasMore)

            h.library.mutate { addFolder("Trigger") }
            h.drain()

            assertFalse(h.library.busy)
            assertEquals(200, h.library.entries.size)
            assertEquals(expected.take(200), h.library.entries.map { it.id })
            assertTrue("The 201st match must survive a mutation refresh", h.library.hasMore)
            assertEquals(0, h.failures)

            h.library.loadMore(); h.drain()
            assertEquals(expected, h.library.entries.map { it.id })
            assertFalse(h.library.hasMore)
        } finally { h.close() }
    }

    @Test fun searchRefreshWithTwoHundredFiftyLoadedSegmentsReadsAndContinuesWithoutGaps() {
        val h = Harness()
        try {
            seedBookmarks(h, "Needle", "https://example.test/needle/", 310)
            searchUntilLoaded(h, "needle", 250)
            val before = searchIds(h.repository, "needle")
            assertTrue(h.library.hasMore)

            h.library.mutate {
                addBookmark("Needle newest", "https://example.test/needle/newest")
                deleteBookmarks(setOf(before.last()))
            }
            h.scheduler.runCurrent()
            assertTrue(h.library.busy)
            h.io.runAll()
            h.scheduler.runCurrent()
            assertTrue("busy covers the multi-chunk refresh read", h.library.busy)
            assertTrue(h.io.pending)
            h.io.runAll()
            h.scheduler.runCurrent()

            val expected = searchIds(h.repository, "needle")
            assertEquals(310, expected.size)
            assertFalse("busy is released only after publication", h.library.busy)
            assertEquals(250, h.library.entries.size)
            assertEquals(expected.take(250), h.library.entries.map { it.id })
            assertTrue(h.library.hasMore)
            assertFalse(h.library.loading)

            repeat(2) { h.library.loadMore(); h.drain() }
            assertEquals(expected, h.library.entries.map { it.id })
            assertEquals(expected.size, h.library.entries.distinctBy { it.id }.size)
            assertFalse(h.library.hasMore)
            assertEquals(0, h.failures)
        } finally { h.close() }
    }

    @Test fun searchRefreshAtExactLastPageKeepsAllLoadedRowsAndClearsHasMore() {
        val h = Harness()
        try {
            seedBookmarks(h, "Needle", "https://example.test/needle/", 251)
            seedBookmarks(h, "Exact", "https://example.test/exact/", 201)
            searchUntilLoaded(h, "needle", 250)
            val extraNeedle = searchIds(h.repository, "needle").last()
            h.library.mutate { deleteBookmarks(setOf(extraNeedle)) }
            h.drain()

            assertEquals(250, h.library.entries.size)
            assertEquals(searchIds(h.repository, "needle"), h.library.entries.map { it.id })
            assertFalse(h.library.hasMore)
            h.library.loadMore(); h.drain()
            assertEquals(250, h.library.entries.size)

            searchUntilLoaded(h, "exact", 200)
            val extraExact = searchIds(h.repository, "exact").last()
            h.library.mutate { deleteBookmarks(setOf(extraExact)) }
            h.drain()

            assertFalse(h.library.busy)
            assertEquals(200, h.library.entries.size)
            assertEquals(searchIds(h.repository, "exact"), h.library.entries.map { it.id })
            assertFalse(h.library.hasMore)
            h.library.loadMore(); h.drain()
            assertEquals(200, h.library.entries.size)
            assertEquals(0, h.failures)
        } finally { h.close() }
    }

    @Test fun movingBookmarksAndSwitchingSearchesKeepsOrderSegmentsAndNextPages() {
        val h = Harness()
        try {
            val folder = h.repository.addFolder("Folder")
            seedBookmarks(h, "Folder Needle", "https://example.test/folder/", 280)
            val seeded = h.repository.getAllBookmarks().map { it.id }
            h.repository.moveBookmarks(seeded.toSet(), folder)
            val otherIds = seedBookmarks(h, "Other", "https://example.test/other/", 90)

            h.library.openFolder(folder); h.drain()
            repeat(4) { h.library.loadMore(); h.drain() }
            assertEquals(250, h.library.entries.size)
            assertTrue(h.library.hasMore)

            // Move a bookmark from beyond the loaded window into it, then verify the full segment.
            val moving = seeded.first()
            val anchor = seeded[10]
            h.library.moveRelative(moving, folder = false, anchorId = anchor, after = true)
            h.drain()
            val folderOrder = h.repository.getFolderBookmarks(folder, 300).map { it.id }
            assertEquals(folderOrder.take(250), h.library.entries.map { it.id })
            assertEquals(250, h.library.entries.size)
            assertTrue(h.library.hasMore)
            h.library.loadMore(); h.drain()
            assertEquals(folderOrder, h.library.entries.map { it.id })
            assertFalse(h.library.hasMore)

            // Search across bookmarks, load past the query cap, and change membership in a mutation.
            searchUntilLoaded(h, "Folder Needle", 250)
            val renamed = h.library.entries[120].id
            h.library.mutate { updateBookmark(renamed, "Other renamed", "https://example.test/renamed") }
            h.drain()
            val matches = searchIds(h.repository, "Folder Needle")
            assertEquals(250, h.library.entries.size)
            assertEquals(matches.take(250), h.library.entries.map { it.id })
            assertTrue(h.library.hasMore)
            repeat(2) { h.library.loadMore(); h.drain() }
            assertEquals(matches, h.library.entries.map { it.id })
            assertFalse(h.library.hasMore)

            // Switching to another search term starts cleanly and pages through its own results.
            h.library.search("Other")
            h.scheduler.advanceTimeBy(200); h.drain()
            assertEquals("Other", h.library.query)
            val otherMatches = searchIds(h.repository, "Other")
            assertEquals(91, otherMatches.size) // 90 seeded + the renamed bookmark
            assertTrue(otherMatches.containsAll(otherIds))
            assertEquals(50, h.library.entries.size)
            assertTrue(h.library.hasMore)
            repeat(2) { h.library.loadMore(); h.drain() }
            assertEquals(otherMatches, h.library.entries.map { it.id })
            assertFalse(h.library.hasMore)
            assertEquals(0, h.failures)
        } finally { h.close() }
    }

    @Test fun refreshDuringMutationOrMoveIsCoalescedIntoTheFinalReload() {
        val h = Harness()
        try {
            val folder = h.repository.addFolder("Work")
            val first = h.repository.addBookmark("One", "https://example.test/1")
            val second = h.repository.addBookmark("Two", "https://example.test/2")
            h.repository.moveBookmarks(setOf(first, second), folder)
            h.library.openFolder(folder); h.drain()
            assertEquals(listOf(first, second), h.library.entries.map { it.id })

            // External bookmark added while mutate() is refreshing.
            h.library.mutate { addFolder("Extra") }
            h.scheduler.runCurrent()
            h.io.runOne() // DB write finishes
            h.scheduler.runCurrent()
            // Queue refresh while refreshAndWait() is suspended on IO.
            val external = h.repository.addBookmark("External", "https://example.test/3")
            h.repository.moveBookmarks(setOf(external), folder)
            h.library.refresh()
            h.drain()
            assertFalse(h.library.busy)
            assertTrue(h.library.entries.any { it.id == external })
            assertEquals(listOf("Work", "Extra"), h.library.folders.map { it.title })

            // Same race during moveRelative().
            h.library.moveRelative(second, folder = false, anchorId = first, after = false)
            h.scheduler.runCurrent()
            h.io.runOne() // moveRelative DB write
            h.scheduler.runCurrent()
            val external2 = h.repository.addBookmark("External2", "https://example.test/4")
            h.repository.moveBookmarks(setOf(external2), folder)
            h.library.refresh()
            h.drain()
            assertFalse(h.library.busy)
            assertTrue(h.library.entries.any { it.id == external2 })
            assertEquals(0, h.failures)
        } finally { h.close() }
    }
}
