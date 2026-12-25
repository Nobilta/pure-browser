package com.purebrowser.ui.library

import android.app.Application
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import kotlinx.coroutines.SupervisorJob
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.purebrowser.R
import com.purebrowser.data.Bookmark
import com.purebrowser.data.BookmarkManager
import com.purebrowser.data.HistoryEntry
import com.purebrowser.ui.shell.LocalSheetHost
import com.purebrowser.ui.shell.SheetChromeState
import com.purebrowser.ui.shell.SheetHost
import com.purebrowser.ui.theme.PureBrowserTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Selection actions follow the current loaded data: stale IDs are dropped after a refresh or
 * restore, while scrolling never removes loaded rows and so never clears a selection.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h900dp-mdpi")
class LibrarySelectionTest {
    private val context get() = RuntimeEnvironmentHolder.context

    @Test fun historySelectionDropsIdsRemovedByARefreshAndKeepsTheRest() = ui { fixture ->
        val entries = mutableStateOf(listOf(
            HistoryEntry(1, "First", "https://first.test", 3_000),
            HistoryEntry(2, "Second", "https://second.test", 2_000),
            HistoryEntry(3, "Third", "https://third.test", 1_000),
        ))
        fixture.render {
            HistorySheet(
                history = entries.value, query = "", loading = false, hasMore = false, error = false,
                onQueryChange = {}, onLoadMore = {}, onSelectHistory = {}, onOpenNewTab = {}, onCopy = {},
                onDeleteHistory = {}, onClearAll = {}, onDismiss = {},
            )
        }
        fixture.longPress("First")
        fixture.click("Second")
        fixture.click("Delete")
        assertTrue(fixture.hasText("Selected: 2"))
        fixture.click("Cancel")

        // A refresh (for example after a restore or another deletion) replaces the list and removes
        // "First" without changing the query.
        entries.value = listOf(
            HistoryEntry(2, "Second", "https://second.test", 2_000),
            HistoryEntry(3, "Third", "https://third.test", 1_000),
            HistoryEntry(4, "Fourth", "https://fourth.test", 500),
        )
        fixture.frame()
        fixture.click("Delete")
        assertTrue(fixture.hasText("Selected: 1"))
        fixture.click("Cancel")
        assertEquals(2L, entries.value.first { it.title == "Second" }.id)

        // Selecting another row after the refresh keeps the valid IDs consistent, and the
        // delete confirmation count matches the current selection.
        fixture.click("Third")
        fixture.click("Delete")
        assertTrue(fixture.hasText("Selected: 2"))
        fixture.click("Cancel")
        fixture.click("Third")
        fixture.click("Delete")
        assertTrue(fixture.hasText("Selected: 1"))
        fixture.click("Cancel")
        assertEquals(setOf(2L), entries.value.filter { it.id in setOf(2L) }.map { it.id }.toSet())
    }

    @Test fun bookmarkMultiSelectHidesTheConflictingFolderMenuAndKeepsSelectionUntilDeselected() = ui { fixture ->
        val bookmarks = mutableStateOf(listOf(
            Bookmark(10, "Alpha", "https://alpha.test"),
            Bookmark(11, "Beta", "https://beta.test"),
        ))
        val repository = BookmarkManager(context)
        try {
            val realFolderId = repository.addFolder("Real folder")
            val library = BookmarkLibrary(fixture.scope, repository, fixture.io) {}
            library.refresh()
            fixture.scheduler.advanceUntilIdle()
            fixture.render {
                BookmarksSheet(
                    bookmarks = bookmarks.value, query = "", loading = false, hasMore = false, error = false,
                    onQueryChange = {}, onLoadMore = {}, onSelectBookmark = {}, onOpenNewTab = {},
                    homepageUrls = emptySet(), onAddToHome = {}, onEditBookmark = {}, onCopy = {},
                    onDeleteBookmark = {}, onDeleteBookmarks = {}, onDismiss = {},
                    onImport = {}, onExport = {}, transferBusy = false, library = library,
                )
            }
            library.refresh()
            fixture.awaitUntil("real folder loaded") { library.folders.any { it.id == realFolderId } }
            fixture.frame()
            // Normal mode: the real folder row's own ⋮ action is available.
            fixture.folderMenuAction("Real folder")
            val itemActions = context.getString(R.string.library_item_actions)
            assertTrue(fixture.nodes().any {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(itemActions) == true
            })

            fixture.longPress("Alpha")
            fixture.frame()
            assertTrue(fixture.hasText("Select all"))
            fixture.click("Beta")
            assertTrue(fixture.hasText("Move"))

            // While selecting bookmarks the folder row's action menu is gone; bookmark row actions
            // are replaced by checkboxes, so no item-actions button remains.
            val actionLabels = fixture.nodes().mapNotNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull() }
            assertFalse(actionLabels.any { it.contains(itemActions) })
            // The selection stays while the list is refreshed with the same rows (e.g. scroll or
            // an unrelated reload); count and delete targets are both valid bookmarks.
            bookmarks.value = listOf(Bookmark(10, "Alpha", "https://alpha.test"), Bookmark(11, "Beta", "https://beta.test"), Bookmark(12, "Gamma", "https://gamma.test"))
            fixture.frame()
            fixture.click("Delete")
            assertTrue(fixture.hasText("Selected: 2"))
            fixture.click("Cancel")

            // Rows removed by a refresh drop out of the selection.
            bookmarks.value = listOf(Bookmark(11, "Beta", "https://beta.test"), Bookmark(12, "Gamma", "https://gamma.test"))
            fixture.frame()
            fixture.click("Delete")
            assertTrue(fixture.hasText("Selected: 1"))
            fixture.click("Cancel")
        } finally { repository.close() }
    }

    @Test fun folderRowMenusDeliverTheirOwnFolderIdsForRenameDeleteAndOpen() = ui { fixture ->
        val repository = BookmarkManager(context)
        try {
            val firstId = repository.addFolder("First folder")
            val secondId = repository.addFolder("Second folder")
            assertTrue(firstId > 0L && secondId > 0L && firstId != secondId)
            val library = BookmarkLibrary(fixture.scope, repository, fixture.io) {}
            library.refresh()
            fixture.scheduler.advanceUntilIdle()
            assertEquals(2, library.folders.size)
            fixture.render {
                BookmarksSheet(
                    bookmarks = emptyList(), query = "", loading = false, hasMore = false, error = false,
                    onQueryChange = { library.search(it) }, onLoadMore = {}, onSelectBookmark = {}, onOpenNewTab = {},
                    homepageUrls = emptySet(), onAddToHome = {}, onEditBookmark = {}, onCopy = {},
                    onDeleteBookmark = {}, onDeleteBookmarks = {}, onDismiss = {},
                    onImport = {}, onExport = {}, transferBusy = false, library = library,
                )
            }
            fixture.awaitUntil("folder rows visible") { fixture.hasText("First folder") && fixture.hasText("Second folder") }
            // Both rows show the same "Item actions" description; only the target row's menu may open.
            assertFalse(fixture.folderMenuAction("First folder").id == fixture.folderMenuAction("Second folder").id)
            fixture.openFolderMenu("Second folder")
            fixture.click(context.getString(R.string.bookmarks_rename_folder))
            fixture.setDialogText("Second renamed")
            fixture.clickInDialog(context.getString(R.string.bookmark_save))
            fixture.awaitUntil("second folder renamed") {
                !library.busy && repository.getFolders().firstOrNull { it.id == secondId }?.title == "Second renamed"
            }
            assertEquals(
                mapOf(firstId to "First folder", secondId to "Second renamed"),
                repository.getFolders().associate { it.id to it.title },
            )

            fixture.openFolderMenu("Second renamed")
            fixture.click(context.getString(R.string.cd_delete))
            val removeNote = context.getString(R.string.bookmarks_remove_folder_note)
            assertTrue("folder delete confirmation did not open", fixture.dialogNodes().any {
                it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == removeNote } == true
            })
            fixture.confirmDelete()
            fixture.awaitUntil("second folder deleted") {
                !library.busy && repository.getFolders().none { it.id == secondId }
            }
            assertEquals(listOf(firstId), repository.getFolders().map { it.id })

            fixture.click("First folder")
            fixture.awaitUntil("first folder opened") { library.folderId == firstId }
            assertEquals(firstId, library.folderId)
        } finally { repository.close() }
    }

    private fun ui(block: (Fixture) -> Unit) {
        val fixture = Fixture()
        try { block(fixture) } finally { fixture.close() }
    }

    private class Fixture {
        val scheduler = TestCoroutineScheduler()
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler) + clock)
        val io = StandardTestDispatcher(scheduler)
        private val recomposer = Recomposer(scope.coroutineContext)
        private val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        private val activity = controller.get()
        private val view = ComposeView(activity)

        init { scope.launch { recomposer.runRecomposeAndApplyChanges() }; view.setParentCompositionContext(recomposer) }

        fun render(content: @Composable () -> Unit) {
            view.setContent {
                PureBrowserTheme {
                    val chrome = remember { SheetChromeState() }
                    val host = remember(chrome) { SheetHost(chrome, 0L) }
                    val snackbar = remember { androidx.compose.material3.SnackbarHostState() }
                    CompositionLocalProvider(
                        com.purebrowser.ui.shell.LocalSnackbarHostState provides snackbar,
                        com.purebrowser.ui.shell.LocalSnackbarWindows provides com.purebrowser.ui.shell.SnackbarWindows(),
                        LocalSheetHost provides host,
                    ) { content() }
                }
            }
            activity.setContentView(view)
            frame()
        }

        fun frame() {
            scheduler.runCurrent()
            Snapshot.sendApplyNotifications()
            scheduler.runCurrent()
            clock.sendFrame(scheduler.currentTime * 1_000_000)
            scheduler.runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            view.forceLayout()
            view.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 360, 900)
            shadowOf(Looper.getMainLooper()).idle()
            scheduler.runCurrent()
        }

        private fun collectFromRoots(roots: List<View>): List<SemanticsNode> {
            val result = mutableListOf<SemanticsNode>()
            fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
            fun walk(target: View) {
                if (target is ViewRootForTest) result += all(target.semanticsOwner.unmergedRootSemanticsNode)
                if (target is android.view.ViewGroup) for (i in 0 until target.childCount) walk(target.getChildAt(i))
            }
            roots.distinct().forEach(::walk)
            return result
        }

        fun nodes(): List<SemanticsNode> {
            val global = android.view.inspector.WindowInspector.getGlobalWindowViews()
                .filter { it.isAttachedToWindow && it !== view.rootView }
            return collectFromRoots(listOf(view) + global)
        }

        fun dialogNodes(): List<SemanticsNode> {
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }
            return dialog?.window?.decorView?.let { collectFromRoots(listOf(it)) }.orEmpty()
        }

        private fun allChildren(node: SemanticsNode): List<SemanticsNode> =
            listOf(node) + node.children.flatMap(::allChildren)

        private fun isItemActionsDescription(node: SemanticsNode): Boolean {
            val label = RuntimeEnvironmentHolder.context.getString(R.string.library_item_actions)
            return node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
        }

        fun folderMenuAction(folderTitle: String): SemanticsNode {
            val title = textNode(folderTitle)
            // Nearest ancestor containing both this folder title and exactly one row action menu.
            // In the unmerged tree the icon owns ContentDescription and the IconButton parent owns OnClick.
            val row = generateSequence(title) { it.parent }.first { ancestor ->
                val subtree = allChildren(ancestor)
                subtree.any { it.id == title.id } && subtree.count(::isItemActionsDescription) == 1
            }
            val icon = allChildren(row).single(::isItemActionsDescription)
            return generateSequence(icon) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
        }

        fun openFolderMenu(folderTitle: String) {
            val button = folderMenuAction(folderTitle)
            assertTrue(button.config[SemanticsActions.OnClick].action!!.invoke())
            frame()
        }

        private fun dialogNodeWithText(text: String): SemanticsNode = dialogNodes().first { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
        }

        fun setDialogText(text: String) {
            val field = dialogNodes().first { it.config.contains(SemanticsActions.SetText) }
            assertTrue(field.config[SemanticsActions.SetText].action!!.invoke(androidx.compose.ui.text.AnnotatedString(text)))
            frame()
        }

        fun clickInDialog(text: String) {
            val node = dialogNodeWithText(text)
            val action = generateSequence(node) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
            assertTrue(action.config[SemanticsActions.OnClick].action!!.invoke())
            frame()
        }

        fun awaitUntil(description: String, condition: () -> Boolean) {
            repeat(30) {
                if (condition()) {
                    // State reached by a coroutine still needs recomposition + layout passes.
                    repeat(4) { frame() }
                    if (condition()) return
                }
                frame()
            }
            repeat(4) { frame() }
            assertTrue("condition not reached: $description", condition())
        }

        fun hasText(text: String): Boolean = nodes().any { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
        }

        private fun textNode(text: String): SemanticsNode = nodes().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
        } ?: throw AssertionError("Missing text '$text'; visible=" + nodes().mapNotNull { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString("|") { it.text }
                ?: node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString("|")
        }.filter { it.isNotBlank() }.distinct().take(80))

        fun click(text: String) {
            val node = textNode(text)
            val action = generateSequence(node) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
            assertTrue(action.config[SemanticsActions.OnClick].action!!.invoke())
            frame()
        }

        fun longPress(text: String) {
            val node = textNode(text)
            val action = generateSequence(node) { it.parent }.first { it.config.contains(SemanticsActions.OnLongClick) }
            assertTrue(action.config[SemanticsActions.OnLongClick].action!!.invoke())
            frame()
        }

        fun confirmDelete() {
            val confirm = RuntimeEnvironmentHolder.context.getString(R.string.cd_delete)
            clickInDialog(confirm)
        }

        fun close() {
            org.robolectric.shadows.ShadowDialog.getLatestDialog()?.dismiss()
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            scheduler.runCurrent()
            controller.pause().stop().destroy()
        }
    }

    private object RuntimeEnvironmentHolder {
        val context get() = org.robolectric.RuntimeEnvironment.getApplication()
    }
}
