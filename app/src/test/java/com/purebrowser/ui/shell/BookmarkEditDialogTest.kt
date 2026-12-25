package com.purebrowser.ui.shell

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import com.purebrowser.R
import com.purebrowser.data.BookmarkHomeOperations
import com.purebrowser.data.BookmarkManager
import com.purebrowser.home.HomeRepository
import com.purebrowser.search.SearchEngine
import com.purebrowser.ui.theme.PureBrowserTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h900dp-mdpi")
class BookmarkEditDialogTest {
    private val appContext get() = RuntimeEnvironment.getApplication()

    @Test fun localhostAndLanHostPortsCanBeToggledAndSavedToHome() {
        val cases = listOf(
            Triple("Local service", "localhost:8080", "http://localhost:8080"),
            Triple("LAN service", "192.168.1.5:8080", "http://192.168.1.5:8080"),
        )
        for ((title, rawUrl, normalizedUrl) in cases) {
            uiWithRealSave { fixture, saved ->
                fixture.renderEditor(title = title, url = rawUrl)
                assertTrue("Home toggle must be enabled for $rawUrl", fixture.homeToggleEnabled())
                assertFalse(fixture.homeToggleChecked())

                fixture.toggleHome()
                assertTrue(fixture.homeToggleChecked())
                assertTrue(fixture.clickSave())

                val input = saved.single()
                assertEquals(title, input.title)
                assertEquals(rawUrl, input.url)
                assertTrue(input.addToHome)
                assertEquals(listOf(normalizedUrl), fixture.home.loadShortcuts().map { it.url })
                assertNotNull(fixture.bookmarks.findBookmark(normalizedUrl))
            }
        }
    }

    @Test fun explicitHttpAndHttpsCanBeToggledAndSavedToHome() {
        for (url in listOf("http://example.com:8080/path", "https://example.com:8443/path")) {
            uiWithRealSave { fixture, saved ->
                fixture.renderEditor(title = "Explicit", url = url)
                assertTrue(fixture.homeToggleEnabled())
                fixture.toggleHome()
                assertTrue(fixture.homeToggleChecked())
                assertTrue(fixture.clickSave())

                assertEquals(1, saved.size)
                assertTrue(saved.single().addToHome)
                assertEquals(listOf(url), fixture.home.loadShortcuts().map { it.url })
                assertNotNull(fixture.bookmarks.findBookmark(url))
            }
        }
    }

    @Test fun uncheckedWebAddressSavesOnlyTheBookmark() {
        uiWithRealSave { fixture, saved ->
            fixture.renderEditor(title = "Local", url = "localhost:8080")
            assertTrue(fixture.homeToggleEnabled())
            assertFalse(fixture.homeToggleChecked())
            assertTrue(fixture.clickSave())

            assertEquals(false, saved.single().addToHome)
            assertTrue(fixture.home.loadShortcuts().isEmpty())
            assertNotNull(fixture.bookmarks.findBookmark("http://localhost:8080"))
        }
    }

    @Test fun editingUrlFromWebToHandoffDisablesToggleAndNeverAddsHome() {
        uiWithRealSave { fixture, saved ->
            fixture.renderEditor(title = "Mixed", url = "localhost:8080")
            fixture.toggleHome()
            assertTrue(fixture.homeToggleChecked())

            fixture.setUrlText("mailto:user@example.com")
            assertFalse(fixture.homeToggleEnabled())
            assertFalse("Disabled home toggle must not display as checked", fixture.homeToggleChecked())
            assertTrue(fixture.hasText(appContext.getString(R.string.bookmark_add_to_home_unavailable)))

            assertTrue(fixture.clickSave())
            assertEquals(false, saved.single().addToHome)
            assertTrue(fixture.home.loadShortcuts().isEmpty())
            assertNotNull(fixture.bookmarks.findBookmark("mailto:user@example.com"))

            // The reverse direction also unlocks the control once a web host:port is typed.
            fixture.renderEditor(title = "Typed", url = "tel:123456")
            assertFalse(fixture.homeToggleEnabled())
            fixture.setUrlText("192.168.1.5:8080")
            assertTrue(fixture.homeToggleEnabled())
            fixture.toggleHome()
            assertTrue(fixture.homeToggleChecked())
            assertTrue(fixture.clickSave())
            assertTrue(saved.last().addToHome)
            assertEquals(listOf("http://192.168.1.5:8080"), fixture.home.loadShortcuts().map { it.url })
        }
    }

    @Test fun nonWebUrlsDuplicatesAndEditingKeepHomeRestrictions() {
        for (url in listOf("tel:123456", "about:version")) {
            uiWithRealSave { fixture, saved ->
                fixture.renderEditor(title = "Non-web", url = url)
                assertFalse(fixture.homeToggleEnabled())
                assertFalse(fixture.homeToggleChecked())
                assertTrue(fixture.hasText(appContext.getString(R.string.bookmark_add_to_home_unavailable)))
                assertTrue(fixture.clickSave())
                assertFalse(saved.single().addToHome)
                assertTrue(fixture.home.loadShortcuts().isEmpty())
            }
        }

        uiWithRealSave { fixture, saved ->
            fixture.renderEditor(title = "Script", url = "javascript:alert(1)")
            assertFalse(fixture.homeToggleEnabled())
            assertFalse("Invalid URL disables save", fixture.clickSave())
            assertTrue(saved.isEmpty())
        }

        uiWithRealSave { fixture, saved ->
            fixture.renderEditor(title = "Duplicate", url = "localhost:8080", alreadyOnHome = { true })
            assertFalse(fixture.homeToggleEnabled())
            assertTrue(fixture.hasText(appContext.getString(R.string.home_shortcut_duplicate_url)))
            assertTrue(fixture.clickSave())
            assertFalse(saved.single().addToHome)
        }

        uiWithRealSave { fixture, saved ->
            fixture.renderEditor(
                title = "Editing", url = "https://example.com", isEditing = true, initialAddToHome = true,
            )
            assertFalse("Home checkbox is hidden while editing a bookmark", fixture.hasHomeToggle())
            assertTrue(fixture.clickSave())
            assertFalse(saved.single().addToHome)
        }
    }

    private data class SavedCall(val title: String, val url: String, val addToHome: Boolean)

    private fun uiWithRealSave(block: (Fixture, List<SavedCall>) -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        val bookmarks = BookmarkManager(app)
        val home = HomeRepository(app)
        bookmarks.clearAll()
        app.getSharedPreferences("browser_settings", android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        val ops = BookmarkHomeOperations(app, bookmarks, home)
        val saved = mutableListOf<SavedCall>()
        val fixture = Fixture(bookmarks, home)
        try {
            fixture.onSave = { title, url, addToHome ->
                saved += SavedCall(title, url, addToHome)
                val input = ops.prepare(title, url, addToHome, SearchEngine.BAIDU)
                assertNotNull("Dialog accepted an input rejected by BookmarkHomeOperations: $url", input)
                val result = ops.save(null, input!!, null)
                assertTrue("Bookmark write failed for ${input.url}", result.id > 0)
            }
            block(fixture, saved)
        } finally {
            fixture.close()
            bookmarks.close()
        }
    }

    private class Fixture(
        val bookmarks: BookmarkManager,
        val home: HomeRepository,
    ) {
        private val appContext get() = RuntimeEnvironment.getApplication()
        var onSave: (String, String, Boolean) -> Unit = { _, _, _ -> }
        private val scheduler = TestCoroutineScheduler()
        private val clock = BroadcastFrameClock()
        private val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler) + clock)
        private val recomposer = Recomposer(scope.coroutineContext)
        private val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        private val activity = controller.get()
        private val view = ComposeView(activity)

        init {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
        }

        fun renderEditor(
            title: String,
            url: String,
            isEditing: Boolean = false,
            initialAddToHome: Boolean = false,
            alreadyOnHome: (String) -> Boolean = { false },
        ) {
            val save = onSave
            view.setContent {
                PureBrowserTheme {
                    BookmarkEditDialog(
                        initialTitle = title,
                        initialUrl = url,
                        onSave = save,
                        onDismiss = {},
                        isEditing = isEditing,
                        initialAddToHome = initialAddToHome,
                        alreadyOnHome = alreadyOnHome,
                    )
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
            for (target in listOfNotNull(view, ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView)) {
                target.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY))
                target.layout(0, 0, 360, 900)
            }
        }

        fun nodes(): List<SemanticsNode> {
            val result = mutableListOf<SemanticsNode>()
            fun walkSemantics(node: SemanticsNode) {
                result += node
                node.children.forEach(::walkSemantics)
            }
            fun walkViews(target: View) {
                if (target is ViewRootForTest) walkSemantics(target.semanticsOwner.unmergedRootSemanticsNode)
                if (target is ViewGroup) for (i in 0 until target.childCount) walkViews(target.getChildAt(i))
            }
            ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView?.let(::walkViews)
            walkViews(view)
            return result
        }

        private fun hasText(node: SemanticsNode, text: String): Boolean =
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true ||
                node.children.any { hasText(it, text) }

        fun hasText(text: String): Boolean = nodes().any { hasText(it, text) }

        private fun checkboxNode(): SemanticsNode? = nodes().firstOrNull {
            it.config.getOrNull(SemanticsProperties.Role) == Role.Checkbox &&
                it.config.contains(SemanticsProperties.ToggleableState) &&
                hasText(it, appContext.getString(R.string.bookmark_add_to_home))
        }

        fun hasHomeToggle(): Boolean = checkboxNode() != null

        fun homeToggleEnabled(): Boolean {
            val node = checkNotNull(checkboxNode()) { "Home checkbox row is missing" }
            return !node.config.contains(SemanticsProperties.Disabled) &&
                node.config.contains(SemanticsActions.OnClick)
        }

        fun homeToggleChecked(): Boolean {
            val node = checkNotNull(checkboxNode()) { "Home checkbox row is missing" }
            return node.config.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On
        }

        fun toggleHome() {
            val node = checkNotNull(checkboxNode()) { "Home checkbox row is missing" }
            val action = checkNotNull(node.config.getOrNull(SemanticsActions.OnClick)) { "Home toggle is not clickable" }
            assertTrue(action.action!!.invoke())
            frame()
        }

        fun setUrlText(value: String) {
            val label = appContext.getString(R.string.bookmark_edit_url)
            val field = nodes().single {
                it.config.contains(SemanticsActions.SetText) &&
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { text -> text == label } == true
            }
            assertTrue(field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value)))
            frame()
        }

        fun clickSave(): Boolean {
            val label = appContext.getString(R.string.bookmark_save)
            val button = nodes().first { node ->
                node.config.getOrNull(SemanticsProperties.Role) == Role.Button && hasText(node, label)
            }
            val action = button.config.getOrNull(SemanticsActions.OnClick) ?: return false
            assertTrue(action.action!!.invoke())
            frame()
            return true
        }

        fun close() {
            ShadowDialog.getLatestDialog()?.dismiss()
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            scheduler.runCurrent()
            controller.pause().stop().destroy()
        }
    }
}
