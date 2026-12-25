package com.purebrowser.ui.shell

import android.app.Application
import android.os.Looper
import android.view.View
import android.webkit.WebView
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.core.view.descendants
import com.purebrowser.R
import com.purebrowser.devtools.CookieResult
import com.purebrowser.devtools.CookieRow
import com.purebrowser.devtools.DevToolsController
import com.purebrowser.devtools.DevToolsSession
import com.purebrowser.reader.ReaderDocument
import com.purebrowser.reader.ReaderSession
import com.purebrowser.reader.ReaderSpeechController
import com.purebrowser.reader.ReaderStyle
import com.purebrowser.ui.components.QrCode
import com.purebrowser.ui.devtools.DeveloperTools
import com.purebrowser.ui.devtools.LocalDevToolsFeedback
import com.purebrowser.ui.devtools.StorageTab
import com.purebrowser.ui.devtools.StorageTabState
import com.purebrowser.ui.settings.ScriptPosition
import com.purebrowser.ui.settings.UserScriptSourceSheet
import com.purebrowser.ui.theme.PureBrowserTheme
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w720dp-h360dp-mdpi")
class AdaptiveSheetTest {
    private val scheduler = TestCoroutineScheduler()
    private val clock = BroadcastFrameClock()

    @Test fun shortConsoleWithoutImeKeepsTabsAndOutput() {
        val controller = DevToolsController()
        render(720, 240, {
            DeveloperTools(null, controller, emptyList(), {}, {}, {}, null, {}, {}, {}, {})
        }) { view ->
            val nodes = view.nodes()
            for (label in listOf(R.string.ui_console, R.string.ui_network, R.string.dev_tab_elements, R.string.dev_tab_storage)) {
                assertTrue(nodes.any { it.hasText(view.context.getString(label)) })
            }
            val line = nodes.first { it.hasText(view.context.getString(R.string.ui_no_console_output)) }
            assertTrue(line.boundsInRoot.height > 0)
        }
    }

    @Test fun longStorageNameLeavesRoomForDetails() {
        val page = WebView(RuntimeEnvironment.getApplication())
        val session = DevToolsSession(page)
        val url = "https://example.test"
        try {
            session.onDocumentStarted(url)
            val cookie = CookieRow("field".repeat(100), "value", mapOf("domain" to "example.test", "path" to "/"))
            val state = StorageTabState().apply {
                cookies = CookieResult(listOf(cookie), richAttributes = true, url = url, documentId = session.documentId)
                selectedCookie = cookie
                loadedRequest = listOf(0, 0, session.documentId, url, "")
            }
            render(320, 360, {
                CompositionLocalProvider(LocalDevToolsFeedback provides {}, LocalDensity provides Density(1f, 2f)) {
                    StorageTab(session, url, state)
                }
            }) { view ->
                val name = view.nodes().first { it.hasText(view.context.getString(R.string.dev_storage_name)) }
                assertTrue(name.boundsInRoot.height > 0)
            }
        } finally {
            session.close()
            page.destroy()
        }
    }

    @Test fun qrFitsTheMeasuredDialogBodyAtDifferentDensities() {
        val url = "https://example.test/"
        val code = checkNotNull(QrCode.encode(url))
        try {
            for (density in listOf(1, 3)) {
                render(420 * density, 188 * density, {
                    CompositionLocalProvider(LocalDensity provides Density(density.toFloat())) {
                        QrCodeContent(url, code, loading = false)
                    }
                }) { view ->
                    val label = view.context.getString(R.string.qr_encode_title)
                    val image = view.nodes().single {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
                    }
                    assertEquals(image.size.width, image.size.height)
                    assertTrue(image.size.height in 1..(188 * density))
                    assertEquals(image.size.height.toFloat(), image.boundsInRoot.height, 1f)
                }
            }
        } finally { code.recycle() }
    }

    @Test fun shortReaderWithSpeechKeepsTheArticleVisible() {
        val page = WebView(RuntimeEnvironment.getApplication())
        val session = ReaderSession(page, "tab", ReaderDocument("Article", "en", "", "", "", listOf("Text")),
            {}, { null }, { _, _ -> }, {}, {})
        val speech = ReaderSpeechController.State(documentId = "tab", title = "Article")
        try {
            render(1024, 192, {
                ReaderScreen(session, ReaderStyle(), false, {}, {}, {}, {}, {}, {}, speech) {
                    ReaderSpeechBar(speech, {}, {}, {})
                }
            }) { view ->
                val article = view.nodes().single { it.config.getOrNull(SemanticsProperties.TestTag) == "reader_article" }
                assertTrue("Article bounds ${article.boundsInRoot}", article.boundsInRoot.height >= 48f)
                val label = "A+ " + view.context.getString(R.string.reader_font_larger)
                val action = view.nodes().first {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
                }
                val widths = generateSequence(action) { it.parent }.map { it.size.width }.toList()
                assertTrue("Expected 480dp style bar in $widths", 480 in widths)
            }
        } finally {
            session.close()
            page.destroy()
        }
    }

    @Test fun scriptEditorUpdatesItsPaddingWithoutReplacingTheView() {
        val density = mutableStateOf(2f)
        render(1440, 1200, {
            CompositionLocalProvider(LocalDensity provides Density(density.value)) {
                UserScriptSourceSheet("hello", {}, false, null, ScriptPosition(), false, {}, {}, {})
            }
        }) { view ->
            val editor = view.descendants.filterIsInstance<EditText>().single()
            assertEquals(24, editor.paddingLeft)
            density.value = 3f
            frame(view, 1440, 1200)
            assertSame(editor, view.descendants.filterIsInstance<EditText>().single())
            assertEquals(36, editor.paddingLeft)
        }
    }

    private fun SemanticsNode.hasText(text: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true

    private fun ComposeView.nodes(): List<SemanticsNode> {
        fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
        return all((getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
    }

    private fun frame(view: ComposeView, width: Int, height: Int) {
        scheduler.advanceTimeBy(16)
        Snapshot.sendApplyNotifications()
        scheduler.runCurrent()
        clock.sendFrame(scheduler.currentTime * 1_000_000)
        scheduler.runCurrent()
        shadowOf(Looper.getMainLooper()).idle()
        view.forceLayout()
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, height)
    }

    private fun render(width: Int, height: Int, content: @Composable () -> Unit, check: (ComposeView) -> Unit) {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler) + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        val view = ComposeView(activity.get())
        view.setParentCompositionContext(recomposer)
        try {
            view.setContent {
                val host = remember { SheetHost(SheetChromeState(), 0L) }
                CompositionLocalProvider(LocalSheetHost provides host) { PureBrowserTheme { content() } }
            }
            activity.get().setContentView(view)
            frame(view, width, height)
            check(view)
        } finally {
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            scheduler.runCurrent()
            activity.pause().stop().destroy()
        }
    }
}
