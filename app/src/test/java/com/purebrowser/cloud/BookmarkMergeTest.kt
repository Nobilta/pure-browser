package com.purebrowser.cloud

import android.app.Application
import com.purebrowser.data.BookmarkFolders
import com.purebrowser.data.BookmarkManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BookmarkMergeTest {
    private val url = "https://example.test/"
    private val cfg = CloudSyncConfig(serverUrl = "https://sync.example/", username = "one", bookmarkPath = "bookmarks.xbel")

    private fun local(
        items: List<SyncItem>,
        baseline: List<SyncItem>,
        privateParents: Set<String> = emptySet(),
    ) = LocalTree(items, baseline.associateBy { it.id }, baseline.associate { it.id to it.id }, 0, 0, privateParents.associateWith { emptyMap() }, linked = baseline.isNotEmpty())

    private fun merge(tree: LocalTree, remote: List<SyncItem>): MergePlan {
        var next = 100
        return mergeBookmarks(tree, remote, "Conflicts") { (++next).toString() }
    }

    @Test
    fun mergeTracksMovesByIdAndCombinesIndependentEdits() {
        val folder = SyncItem("1", "", "Work", null, 0)
        val row = SyncItem("2", "", "Article", url, 0)
        val base = listOf(folder, row)
        val tree = local(listOf(folder, row.copy(parent = "1", title = "Local")), base)
        val plan = merge(tree, listOf(folder.copy(title = "Remote"), row.copy(url = "https://changed.test/")))
        assertEquals(listOf(
            folder.copy(title = "Remote"),
            row.copy(parent = "1", title = "Local", url = "https://changed.test/"),
        ), plan.items)
        assertEquals(0, plan.removals)
        // One URL replacement out of a two-entry baseline crosses the small-tree review threshold.
        assertTrue(plan.needsReview)
    }

    @Test
    fun conflictingTitlesKeepBothVersionsEvenAtTheSameUrl() {
        val row = SyncItem("1", "", "Before", url, 0)
        val edited = row.copy(title = "Local")
        val plan = merge(local(listOf(edited), listOf(row)), listOf(row.copy(title = "Remote")))
        val recovered = plan.items.single { it.folder }
        assertEquals("Conflicts", recovered.title)
        assertEquals(edited, plan.items.single { it.id == row.id })
        val second = plan.items.single { it.parent == recovered.id }
        assertEquals(url, second.url)
        assertEquals("Remote", second.title)
        assertNotEquals(row.id, second.id)
        assertFalse(plan.needsReview)
    }

    @Test
    fun conflictingTitlesKeepTheOriginalUrlFromEachDevice() {
        val original = SyncItem("1", "", "Before", url, 0)
        val phone = original.copy(title = "Phone")
        val desktop = original.copy(title = "Desktop", url = "https://desktop.test/")
        for ((a, b) in listOf(phone to desktop, desktop to phone)) {
            val plan = merge(local(listOf(a), listOf(original)), listOf(b))
            val versions = plan.items.filterNot { it.folder }.map { it.title to it.url }
            assertEquals(listOf(a.title to a.url, b.title to b.url), versions)
            val xml = SyncXbel(SyncXbel.EMPTY, emptySet()).write(plan.items)
            val saved = SyncXbel(xml, emptySet()).items
            assertEquals(plan.items, merge(local(saved, saved), saved).items)
        }
    }

    @Test
    fun additionsAndRemovalsDoNotUndoIndependentReordering() {
        fun rows(ids: String) = ids.mapIndexed { i, id -> SyncItem("$id", "", "$id", "$url$id", i) }
        fun checkOrder(original: String, a: String, b: String, expected: String) {
            val merged = merge(local(rows(a), rows(original)), rows(b)).items
            assertEquals(expected, merged.joinToString("") { it.title })
            assertEquals(merged.indices.toList(), merged.map { it.position })
        }
        checkOrder("ABC", "BAC", "XABC", "XBAC")
        checkOrder("ABC", "XABC", "BAC", "XBAC")
        checkOrder("ABCD", "ABDC", "BCD", "BDC")
        checkOrder("ABCD", "BCD", "ABDC", "BDC")
    }

    @Test
    fun concurrentMovesToDifferentFoldersKeepSingleBookmarkWithoutConflictFolder() {
        val folders = listOf(SyncItem("10", "", "A", null, 0), SyncItem("11", "", "B", null, 1))
        val row = SyncItem("1", "", "Page", url, 0)
        val base = folders + row
        val plan = merge(local(folders + row.copy(parent = "10"), base), folders + row.copy(parent = "11"))
        assertEquals("10", plan.items.single { !it.folder }.parent)
        assertFalse(plan.items.any { it.folder && it.title == "Conflicts" })
        assertEquals(0, plan.removals)
        assertFalse(plan.needsReview)
    }

    @Test
    fun reusedRemoteIdsChangingUrlsJoinTheReviewGuard() {
        val base = List(5) { SyncItem((it + 1).toString(), "", "Page $it", "$url$it", it) }
        val remote = base.take(3).map { it.copy(title = "New", url = "https://other.test/${it.id}") }
        val replacedPlan = merge(local(base, base), remote)
        assertEquals(2, replacedPlan.removals)
        assertEquals(3, replacedPlan.urlReplacements)
        assertTrue(replacedPlan.needsReview)

        val largeBase = List(20) { SyncItem((it + 1).toString(), "", "Page $it", "$url$it", it) }
        val smallOverwrite = largeBase.mapIndexed { i, item ->
            if (i < 4) item.copy(url = "https://other.test/$i") else item
        }
        val smallPlan = merge(local(largeBase, largeBase), smallOverwrite)
        assertEquals(4, smallPlan.urlReplacements)
        assertFalse(smallPlan.needsReview)

        val mixedLocal = listOf(largeBase.first().copy(url = "https://phone.test/")) + largeBase.drop(1)
        val remoteMixed = largeBase.map { it.copy(url = "https://other.test/${it.id}") }
        val mixedPlan = merge(local(mixedLocal, largeBase), remoteMixed)
        assertEquals(19, mixedPlan.urlReplacements)
        assertTrue(mixedPlan.needsReview)

        // Combined removals + URL replacements (6 removed + 5 replaced = 11 >= 10) also trigger review.
        val combinedRemote = largeBase.drop(6).mapIndexed { i, item ->
            if (i < 5) item.copy(url = "https://combined.test/$i") else item
        }
        val combinedPlan = merge(local(largeBase, largeBase), combinedRemote)
        assertEquals(6, combinedPlan.removals)
        assertEquals(5, combinedPlan.urlReplacements)
        assertTrue(combinedPlan.needsReview)
    }

    @Test
    fun deletionOnlyWinsAgainstUneditedItemsAndCannotOrphanProtectedChildren() {
        val folder = SyncItem("1", "", "Read", null, 0)
        val page = SyncItem("2", "1", "Article", url, 0)
        val base = listOf(folder, page)
        val edited = page.copy(title = "Edited")
        assertEquals(listOf(folder, edited), merge(local(listOf(folder, edited), base), emptyList()).items)
        assertEquals(listOf(folder, edited), merge(local(emptyList(), base), listOf(folder, edited)).items)
        val hidden = merge(local(base, base, setOf("1")), emptyList())
        assertEquals(listOf(folder), hidden.items)
        assertEquals(1, hidden.removals)
        assertTrue(hidden.needsReview)
        val removed = merge(local(listOf(folder, page.copy(position = 4)), base), emptyList())
        assertTrue(removed.items.isEmpty())
        assertEquals(2, removed.removals)
        assertTrue(removed.needsReview)
    }

    @Test
    fun removalThresholdsAndFolderBoundsUseTheEntireTree() {
        val rows = List(25) { SyncItem((it + 1).toString(), "", "Page $it", "$url$it", it) }
        val tree = local(rows, rows)
        assertFalse(merge(tree, rows.drop(9)).needsReview)
        assertTrue(merge(tree, rows.drop(10)).needsReview)
        val few = rows.take(4)
        assertTrue(merge(local(few, few), few.take(2)).needsReview)
        val folder = SyncItem("76", "", "Excess", null, 0)
        assertThrows(IllegalArgumentException::class.java) {
            merge(tree.copy(outsideFolders = BookmarkFolders.MAX_FOLDERS), listOf(folder))
        }
        assertThrows(IllegalArgumentException::class.java) {
            merge(tree.copy(rootDepth = BookmarkFolders.MAX_DEPTH), listOf(folder))
        }
        assertThrows(IllegalArgumentException::class.java) {
            merge(tree, listOf(rows.first().copy(url = null)))
        }
    }

    @Test
    fun concurrentFolderMovesCannotLeaveACycle() {
        val a = SyncItem("1", "", "A", null, 0)
        val b = SyncItem("2", "", "B", null, 1)
        val child = SyncItem("3", "1", "Child", null, 0)
        val baseChild = child.copy(parent = "")
        val tree = local(listOf(b, a.copy(parent = "2"), child), listOf(baseChild, a, b))
        val plan = merge(tree, listOf(baseChild, a, b.copy(parent = "1")))
        assertEquals("1", plan.items.single { it.id == child.id }.parent)
        assertEquals(setOf("1", "2", "3"), plan.items.map { it.id }.toSet())
        val root = plan.items.single { it.parent.isEmpty() }
        assertEquals(root.id, plan.items.single { it.id != root.id && it.id != child.id }.parent)
    }

    @Test
    fun xbelPreservesDesktopMetadataAndUnsupportedBookmarksAndAssignsFreshIds() {
        val xml = """
            <xbel version="1.0">
              <!--- highestId :50 for Floccus bookmark sync browser extension -->
              <folder id="1"><title>Read</title>
                <bookmark id="2" added="2025-01-01" href="$url"><title>Old</title>
                  <info><metadata owner="desktop"><tag>special</tag></metadata></info>
                </bookmark>
                <separator/>
                <bookmark id="49" href="mailto:test@example.test"><title>Mail</title></bookmark>
              </folder>
              <bookmark href="https://new.test/"><title>New</title></bookmark>
            </xbel>
        """.trimIndent()
        val file = SyncXbel(xml, setOf("55"))
        assertTrue(file.assignedIds)
        assertEquals(listOf("1", "2", "56"), file.items.map { it.id })
        assertEquals("57", file.nextId())
        val changed = file.items.map {
            if (it.id == "2") it.copy(title = "Edited <&>", url = "https://new.test/?a=1&b=2") else it
        }
        val updated = file.write(changed)
        assertTrue(updated.contains("mailto:test@example.test"))
        assertTrue(updated.contains("<tag>special</tag>"))
        assertTrue(updated.contains("added=\"2025-01-01\""))
        assertTrue(updated.indexOf("<separator") in 1 until updated.indexOf("mailto:"))
        val reopened = SyncXbel(updated, emptySet())
        assertFalse(reopened.assignedIds)
        assertEquals(changed, reopened.items)
        assertEquals("58", reopened.nextId())
        assertThrows(IllegalArgumentException::class.java) { reopened.write(listOf(changed.last())) }
    }

    @Test
    fun deletingAndInsertingBookmarksKeepDesktopSeparatorsBetweenSurvivingSiblings() {
        val original = """<xbel><bookmark id="a" href="https://a.test"/><separator/>
            <bookmark id="b" href="https://b.test"/><bookmark id="c" href="https://c.test"/></xbel>"""
        val file = SyncXbel(original, emptySet())
        val remaining = file.items.drop(1).mapIndexed { index, item -> item.copy(position = index) }
        val deleted = file.write(remaining)
        assertTrue(deleted.indexOf("<separator") in 0 until deleted.indexOf("id=\"b\""))
        val inserted = listOf(SyncItem("new", "", "New", "https://new.test", 0)) +
            file.items.map { it.copy(position = it.position + 1) }
        val updated = SyncXbel(original, emptySet()).write(inserted)
        assertTrue(updated.indexOf("id=\"a\"") in 0 until updated.indexOf("<separator"))
        assertTrue(updated.indexOf("<separator") in 0 until updated.indexOf("id=\"b\""))
        assertEquals(inserted, SyncXbel(updated, emptySet()).items)
    }

    @Test fun desktopSeparatorsStayWithUnmovedSiblingsAcrossReorderAndFolderRemoval() {
        fun bookmark(id: String) = """<bookmark id="$id" href="https://$id.test/"/>"""
        val pair = bookmark("a") + "<separator/>" + bookmark("b")
        val flat = SyncXbel("<xbel>" + pair + bookmark("c") + bookmark("d") + "</xbel>", emptySet())
        val reordered = (flat.items.takeLast(1) + flat.items.dropLast(1))
            .mapIndexed { i, item -> item.copy(position = i) }
        val written = flat.write(reordered)
        assertTrue(written.indexOf("<separator") in written.indexOf("https://a.test/") until written.indexOf("https://b.test/"))
        assertEquals(reordered, SyncXbel(written, emptySet()).items)

        val nested = SyncXbel("""<xbel><folder id="f">$pair</folder></xbel>""", emptySet())
        val lifted = nested.items.drop(1).map { it.copy(parent = "") }
        val promoted = nested.write(lifted)
        assertTrue(promoted.indexOf("<separator") in promoted.indexOf("https://a.test/") until promoted.indexOf("https://b.test/"))
        assertEquals(lifted, SyncXbel(promoted, emptySet()).items)
    }

    @Test
    fun implicitTitleSurvivesUrlEditAndLocalTitlesRoundTrip() {
        val file = SyncXbel("""<xbel><bookmark id="a" href="https://a.test/"/></xbel>""", emptySet())
        val edited = file.items.single().copy(url = "https://b.test/")
        assertEquals(edited, SyncXbel(file.write(listOf(edited)), emptySet()).items.single())
        assertEquals("one\ntwo", SyncXbel.syncTitle(" one\r\ntw\u0007o ", url))
        assertEquals(url, SyncXbel.syncTitle(" \u000B ", url))
    }

    @Test
    fun xbelRoundTripsTheFullUrlUsedAsAnUntitledBookmarksTitle() {
        val longUrl = url + "a".repeat(600)
        val file = SyncXbel(SyncXbel.EMPTY, emptySet())
        val items = listOf(SyncItem(file.nextId(), "", longUrl, longUrl, 0))
        assertEquals(items, SyncXbel(file.write(items), emptySet()).items)
    }

    @Test
    fun xbelRejectsAmbiguousIdsAndHonorsHighestCounterAndNewDocumentOrder() {
        val byCounter = SyncXbel("<xbel><!--- highestId :90 for Floccus --><folder/></xbel>", emptySet())
        assertEquals("91", byCounter.items.single().id)
        assertThrows(IllegalArgumentException::class.java) {
            SyncXbel("""<xbel><folder id="3"/><bookmark id="3" href="$url"/></xbel>""", emptySet())
        }
        for (id in listOf("01", "-1", "folder-abc", "9007199254740992")) {
            val original = SyncXbel("""<xbel><folder id="$id"/></xbel>""", setOf(id))
            assertEquals(id, SyncXbel(original.write(original.items), emptySet()).items.single().id)
        }

        val file = SyncXbel(SyncXbel.EMPTY, emptySet())
        val folder = SyncItem(file.nextId(), "", "A", null, 0)
        val a = SyncItem(file.nextId(), folder.id, "First", url, 0)
        val b = SyncItem(file.nextId(), folder.id, "Second", "https://b.test/", 1)
        val initial = SyncXbel(file.write(listOf(folder, a, b)), emptySet())
        val reordered = listOf(folder, b.copy(position = 0), a.copy(position = 1))
        assertEquals(reordered, SyncXbel(initial.write(reordered), emptySet()).items)
    }

    @Test
    fun emptyLinkSurvivesReopeningAndBelongsToTheSelectedFile() {
        val library = BookmarkManager(RuntimeEnvironment.getApplication())
        try {
            val store = BookmarkSyncStore(library, cfg)
            val empty = store.snapshot()
            assertFalse(empty.linked)
            assertTrue(store.apply(empty, merge(empty, emptyList())))
            assertTrue(BookmarkSyncStore(library, cfg).snapshot().linked)
            assertFalse(BookmarkSyncStore(library, cfg.copy(bookmarkPath = "other.xbel")).snapshot().linked)
        } finally {
            library.close()
        }
    }

    @Test
    fun selectedRootPairsByParentAndKeepsHiddenItemsAndOutsiders() {
        val library = BookmarkManager(RuntimeEnvironment.getApplication())
        try {
            val root = library.addFolder("Sync")
            val nested = library.addFolder("Child", root)
            val outside = library.addBookmark("Outside", url)
            val top = library.addBookmark("Inside", url, folderId = root)
            val child = library.addBookmark("Child copy", url, folderId = nested)
            val hidden = library.addBookmark("Mail", "mailto:test@example.test", folderId = nested)
            val settings = cfg.copy(folderId = root)
            val store = BookmarkSyncStore(library, settings)
            val before = store.snapshot()
            assertEquals(1, before.rootDepth)
            assertEquals(1, before.outsideFolders)
            assertEquals(setOf("f$nested"), before.privateSlots.keys)
            assertEquals(setOf("f$nested", "b$top", "b$child"), before.items.map { it.id }.toSet())
            val remote = listOf(
                SyncItem("1", "", "Child", null, 0),
                SyncItem("2", "1", "Child copy", url, 0),
                SyncItem("3", "", "Inside", url, 0),
            )
            val plan = merge(before, remote)
            assertEquals(remote, plan.items)
            assertTrue(store.apply(before, plan))
            val saved = store.snapshot()
            assertEquals(remote.associateBy { it.id }, saved.baseline)
            assertEquals(mapOf("1" to "f$nested", "2" to "b$child", "3" to "b$top"), saved.localIds)
            assertTrue(store.apply(saved, merge(saved, remote)))
            assertEquals(saved, store.snapshot())
            for (other in listOf(
                settings.copy(username = "two"), settings.copy(bookmarkPath = "other.xbel"),
                settings.copy(serverUrl = "https://other.example/"), settings.copy(folderId = 0),
            )) assertTrue(BookmarkSyncStore(library, other).snapshot().baseline.isEmpty())

            val deleted = merge(saved, emptyList())
            assertTrue(deleted.needsReview)
            assertTrue(store.apply(saved, deleted))
            assertEquals(setOf(hidden, outside), library.getAllBookmarks().map { it.id }.toSet())
            assertEquals(nested, library.findBookmarks(setOf(hidden)).single().folderId)
            assertEquals(listOf("1"), store.snapshot().baseline.keys.toList())
        } finally {
            library.close()
        }
    }

    @Test
    fun webEditsAndRemoteReorderingPreserveLocalOnlySlots() {
        val library = BookmarkManager(RuntimeEnvironment.getApplication())
        try {
            val a = library.addBookmark("Oldest", url)
            val mail = library.addBookmark("Mail", "mailto:test@example.test")
            val b = library.addBookmark("Newest", "https://new.test/")
            val store = BookmarkSyncStore(library, cfg)
            fun order() = library.getFolderBookmarks(0).map { it.id }
            val initial = store.snapshot()
            val plan = merge(initial, emptyList())
            assertEquals(listOf(b, mail, a), order())
            assertTrue(store.apply(initial, plan))
            assertEquals(listOf(b, mail, a), order())
            val remote = plan.items.reversed().mapIndexed { i, item -> item.copy(position = i) }
            val saved = store.snapshot()
            assertTrue(store.apply(saved, merge(saved, remote)))
            assertEquals(listOf(a, mail, b), order())
        } finally { library.close() }
    }

    @Test
    fun applyRechecksTheSnapshotAndSwapsUrlsWithoutChangingRowIdentity() {
        val library = BookmarkManager(RuntimeEnvironment.getApplication())
        try {
            val a = library.addBookmark("A", url, "icon-a")
            val b = library.addBookmark("B", "https://b.test/", "icon-b")
            val store = BookmarkSyncStore(library, cfg)
            val initial = store.snapshot()
            val first = merge(initial, emptyList())
            assertTrue(store.apply(initial, first))
            val saved = store.snapshot()
            val swap = first.items.map { it.copy(url = if (it.url == url) "https://b.test/" else url) }
            val plan = merge(saved, swap)
            assertTrue(library.updateBookmark(a, "Concurrent", url))
            assertFalse(store.apply(saved, plan))
            assertEquals("Concurrent", library.findBookmarks(setOf(a)).single().title)
            assertEquals(saved.baseline, store.snapshot().baseline)

            val current = store.snapshot()
            assertTrue(store.apply(current, merge(current, swap)))
            val updated = library.getAllBookmarks().associateBy { it.id }
            assertEquals("https://b.test/", updated.getValue(a).url)
            assertEquals("Concurrent", updated.getValue(a).title)
            assertEquals(url, updated.getValue(b).url)
            assertTrue(updated.values.all { it.faviconUrl == null })
            assertEquals(saved.localIds, store.snapshot().localIds)
            library.replaceAllBookmarks(emptyList(), emptyList())
            assertTrue(store.snapshot().baseline.isEmpty())
        } finally {
            library.close()
        }
    }
}
