package com.purebrowser.tabs

import android.app.Application
import android.content.Context
import android.os.Bundle
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TabManagerTest {
    @Test fun aLiveTabKeepsTheFullUrlAndNeverRestoresAPrefix() {
        val url = "https://example.org/?q=" + "x".repeat(TabManager.MAX_TAB_URL_LENGTH)
        val tabs = TabManager()
        tabs.createTab(url)
        assertEquals(url, tabs.currentTab!!.url)
        val restored = TabManager()
        assertTrue(restored.restoreMetadata(tabs.snapshotMetadata()))
        assertEquals("", restored.currentTab!!.url)
    }

    @Test fun clearingMetadataCancelsDelayedAndCleanupWrites() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val manager = TabManager()
        val prefs = context.getSharedPreferences("clear_pending_tabs", Context.MODE_PRIVATE)
        manager.createTab("https://private-should-not-persist.example")
        manager.scheduleSaveMetadata(context, "clear_pending_tabs")
        manager.clearMetadata(context, "clear_pending_tabs").join()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
        manager.cleanup()
        assertTrue(prefs.all.isEmpty())
    }

    @Test fun replacementInvalidatesPendingAndLateWritesUntilTheNewSessionLoadsIt() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val name = "replacement_tabs"
        val oldWindow = TabManager()
        val imported = TabManager()
        val nextWindow = TabManager()
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        try {
            oldWindow.restoreMetadata(context, name)
            oldWindow.createTab("https://old.example")
            oldWindow.scheduleSaveMetadata(context, name)

            imported.createTab("https://imported.example")
            val snapshot = imported.snapshotMetadata()
            TabManager.replaceMetadata(context, name, snapshot)
            main.idleFor(java.time.Duration.ofSeconds(1))
            assertEquals(snapshot.getString(TabManager.KEY_TABS), prefs.getString(TabManager.KEY_TABS, null))

            oldWindow.clearMetadata(context, name)
            oldWindow.scheduleSaveMetadata(context, name)
            oldWindow.cleanup()
            assertTrue(nextWindow.restoreMetadata(context, name))
            assertEquals("https://imported.example", nextWindow.currentTab!!.url)

            nextWindow.createTab("https://new.example")
            val nextSnapshot = nextWindow.snapshotMetadata()
            nextWindow.scheduleSaveMetadata(context, name)
            nextWindow.cleanup()
            assertTrue(oldWindow.restoreMetadata(context, name))
            assertEquals(nextSnapshot.getString(TabManager.KEY_TABS), prefs.getString(TabManager.KEY_TABS, null))
        } finally {
            oldWindow.cleanup()
            imported.cleanup()
            nextWindow.cleanup()
        }
    }

    @Test fun queuedWritesAndCleanupDoNotWaitForAnImportOrOverwriteItsReplacement() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val name = "queued_before_import"
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val manager = TabManager()
        val replacement = TabManager().apply { createTab("https://new.example") }.snapshotMetadata()
        val write = synchronized(prefs) {
            val job = manager.saveMetadata(context, name)
            manager.cleanup()
            assertFalse(job.isCompleted)
            TabManager.replaceMetadata(context, name, replacement)
            job
        }
        write.join()
        assertTrue(manager.restoreMetadata(context, name))
        assertEquals("https://new.example", manager.currentTab!!.url)
    }

    @Test fun exportUsesTheCapturedRowsAndSelectionEvenIfTheLiveWindowChanges() {
        val manager = TabManager()
        manager.createTab("https://captured.example")
        val snapshot = manager.captureMetadata()
        manager.currentTab!!.url = "https://changed.example"
        manager.switchToIndex(0)
        manager.cleanup()
        val restored = TabManager()
        assertTrue(restored.restoreMetadata(manager.snapshotMetadata(snapshot)))
        assertEquals(1, restored.currentIndex)
        assertEquals("https://captured.example", restored.currentTab!!.url)
    }

    @Test fun explicitExitWaitsForItsOwnSaveBeforeFinishing() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val manager = TabManager()
        try {
            manager.createTab("https://exit.example")
            // The debounced write is still queued when the window saves on its way out, so only
            // this call can be what put the snapshot into preferences.
            manager.scheduleSaveMetadata(context, "exit_tabs")
            manager.saveMetadata(context, "exit_tabs").join()
            val prefs = context.getSharedPreferences("exit_tabs", Context.MODE_PRIVATE)
            assertEquals(manager.snapshotMetadata().getString(TabManager.KEY_TABS),
                prefs.getString(TabManager.KEY_TABS, null))
            assertEquals(manager.currentIndex, prefs.getInt(TabManager.KEY_CURRENT, -1))
        } finally { manager.cleanup() }
    }

    @Test fun largeSnapshotRoundTripsWithoutLosingTabs() {
        val original = TabManager()
        val restored = TabManager()
        try {
            val tabCount = 64
            repeat(tabCount - 1) { original.createTab() }
            original.tabs.forEachIndexed { index, tab ->
                tab.url = "https://example.com/" + "a".repeat(8_000) + index
                tab.title = "\"".repeat(TabManager.MAX_TAB_TITLE_LENGTH)
                tab.group = "\\".repeat(TabManager.MAX_TAB_GROUP_LENGTH)
            }
            original.switchToIndex(tabCount - 1)
            val snapshot = original.snapshotMetadata()
            assertTrue(snapshot.getString("tabs")!!.length > 256 * 1024)
            assertTrue(restored.restoreMetadata(snapshot))
            assertEquals(original.tabs.map { Triple(it.url, it.title, it.group) }, restored.tabs.map { Triple(it.url, it.title, it.group) })
            assertEquals(original.currentIndex, restored.currentIndex)
        } finally { original.cleanup(); restored.cleanup() }
    }

    @Test
    fun childReturnsToItsOpenerEvenAfterOtherTabsWereSelected() {
        val manager = TabManager()
        try {
            val opener = manager.currentTab!!.id
            val child = manager.createTab("https://child.example", openerTabId = opener)
            manager.createTab("https://other.example")
            manager.switchToIndex(manager.tabs.indexOfFirst { it.id == child })
            manager.closeTab(manager.currentIndex)
            assertEquals(opener, manager.currentTab!!.id)
            assertEquals(2, manager.count)
        } finally { manager.cleanup() }
    }

    @Test
    fun nestedChildrenReturnOneOpenerAtATime() {
        val manager = TabManager()
        try {
            val root = manager.currentTab!!.id
            val child = manager.createTab("https://child.example", openerTabId = root)
            manager.createTab("https://grandchild.example", openerTabId = child)
            manager.closeTab(manager.currentIndex)
            assertEquals(child, manager.currentTab!!.id)
            manager.closeTab(manager.currentIndex)
            assertEquals(root, manager.currentTab!!.id)
        } finally { manager.cleanup() }
    }

    @Test
    fun closingOpenerClearsReferencesAndFallsBackToTheMostRecentlyVisitedTab() {
        val manager = TabManager()
        try {
            val opener = manager.currentTab!!.id
            val child = manager.createTab("https://child.example", openerTabId = opener)
            val recent = manager.createTab("https://recent.example")
            manager.createTab("https://never-visited.example", select = false)
            manager.switchToIndex(manager.tabs.indexOfFirst { it.id == child })
            manager.closeTab(manager.tabs.indexOfFirst { it.id == opener })
            assertEquals(child, manager.currentTab!!.id)
            assertNull(manager.currentTab!!.openerTabId)
            manager.closeTab(manager.currentIndex)
            assertEquals(recent, manager.currentTab!!.id)
        } finally { manager.cleanup() }
    }

    @Test
    fun unknownOpenerCannotCrossTabManagersAndClosingOpenerClearsRelationships() {
        val normal = TabManager()
        val privateTabs = TabManager()
        try {
            privateTabs.createTab("https://private.example", openerTabId = normal.currentTab!!.id)
            assertNull(privateTabs.currentTab!!.openerTabId)
            val root = normal.currentTab!!.id
            val child = normal.createTab("https://child.example", openerTabId = root)
            normal.closeTab(0)
            assertEquals(child, normal.currentTab!!.id)
            assertNull(normal.currentTab!!.openerTabId)
        } finally { normal.cleanup(); privateTabs.cleanup() }
    }

    @Test
    fun restoringMetadataDoesNotPersistSessionOnlyOpenerRelationships() {
        val original = TabManager()
        val restored = TabManager()
        try {
            original.createTab("https://child.example", openerTabId = original.currentTab!!.id)
            assertTrue(restored.restoreMetadata(original.snapshotMetadata()))
            assertTrue(restored.tabs.all { it.openerTabId == null })
        } finally { original.cleanup(); restored.cleanup() }
    }

    @Test
    fun backgroundTabsStayUnloadedAndKeepCurrentSelection() {
        val manager = TabManager()
        val currentId = manager.currentTab!!.id
        val backgroundId = manager.createTab("https://example.com/background", select = false, title = "Later")
        assertEquals(currentId, manager.currentTab!!.id)
        assertEquals(2, manager.count)
        assertNull(manager.tabs.last().savedState)
        assertNull(manager.tabs.last().thumbnail)
        manager.switchToIndex(manager.tabs.indexOfFirst { it.id == backgroundId })
        assertEquals("Later", manager.currentTab!!.title)
        manager.cleanup()
    }

    @Test
    fun closingBackgroundTabsKeepsSelectedTab() {
        val manager = TabManager()
        val selected = manager.createTab("https://selected.example")
        manager.createTab("https://background.example", select = false)
        manager.closeTab(0)
        assertEquals(selected, manager.currentTab!!.id)
        assertEquals(0, manager.currentIndex)
        manager.closeTab(1)
        assertEquals(listOf(selected), manager.tabs.map { it.id })
        manager.closeTab(0)
        assertEquals(1, manager.count)
        assertNotEquals(selected, manager.currentTab!!.id)
        assertTrue(manager.currentTab!!.url.isEmpty())
        manager.cleanup()
    }

    @Test
    fun restoredDuplicateIdsCannotSelectOrCloseWrongTab() {
        val manager = TabManager()
        assertTrue(manager.restoreMetadata(Bundle().apply {
            putString("tabs", """[{"id":"duplicate","url":"https://one.example"},{"id":"duplicate","url":"https://two.example"}]""")
        }))
        assertEquals(2, manager.tabs.map { it.id }.distinct().size)
        manager.closeTab(1)
        assertEquals("https://one.example", manager.currentTab!!.url)
        manager.cleanup()
    }

    @Test
    fun snapshotRestoresTabsAndSelectedIndex() {
        val original = TabManager()
        val restored = TabManager()
        try {
            original.currentTab!!.url = "https://one.example/page"
            original.currentTab!!.title = "One"
            original.createTab("https://two.example/page")
            original.switchToIndex(0)
            assertTrue(restored.restoreMetadata(original.snapshotMetadata()))
            assertEquals(2, restored.count)
            assertEquals(0, restored.currentIndex)
            assertEquals("One", restored.currentTab!!.title)
            assertEquals(original.tabs.map { it.id }, restored.tabs.map { it.id })
        } finally {
            original.cleanup()
            restored.cleanup()
        }
    }

    @Test
    fun clearingSavedSessionPreventsLaterRestore() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val manager = TabManager()
        try {
            manager.currentTab!!.url = "https://example.com/private"
            manager.saveMetadata(app, "test_tabs")
            assertTrue(manager.restoreMetadata(app, "test_tabs"))
            manager.clearMetadata(app, "test_tabs")
            assertFalse(manager.restoreMetadata(app, "test_tabs"))
            assertTrue(app.getSharedPreferences("test_tabs", Context.MODE_PRIVATE).all.isEmpty())
        } finally { manager.cleanup() }
    }

    @Test
    fun corruptAndUnsafeSnapshotsDoNotNavigateToLocalContent() {
        val manager = TabManager()
        try {
            assertFalse(manager.restoreMetadata(Bundle().apply { putString("tabs", "invalid") }))
            assertTrue(manager.restoreMetadata(Bundle().apply {
                putString("tabs", """[{"url":"file:///data/secret","title":"test"}]""")
                putInt("current", 900)
            }))
            assertEquals("", manager.currentTab!!.url)
            assertEquals(0, manager.currentIndex)
        } finally { manager.cleanup() }
    }

    @Test
    fun clearAllTabsReplacesExistingTabsWithSingleFreshBlankTab() {
        val manager = TabManager()
        try {
            val firstId = manager.currentTab!!.id
            manager.currentTab!!.url = "https://one.example"
            manager.createTab("https://two.example")
            manager.createTab("https://three.example")
            assertEquals(3, manager.count)

            manager.clearAllTabs()
            assertEquals(1, manager.count)
            assertEquals(0, manager.currentIndex)
            assertEquals("", manager.currentTab!!.url)
            assertFalse("fresh tab must have a new id", manager.currentTab!!.id == firstId)
        } finally { manager.cleanup() }
    }
}
