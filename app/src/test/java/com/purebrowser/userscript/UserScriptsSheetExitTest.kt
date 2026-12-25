package com.purebrowser.userscript

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.purebrowser.R
import com.purebrowser.ui.settings.ScriptEditorExit
import com.purebrowser.ui.settings.ScriptEditorExit.Target
import com.purebrowser.ui.settings.UserScriptsSheet
import com.purebrowser.ui.shell.LocalSheetHost
import com.purebrowser.ui.shell.SheetChromeState
import com.purebrowser.ui.shell.SheetHost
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File

/**
 * Editor exit ownership in the mounted sheet: source preview returns to the same draft, only
 * changed source prompts, and the first external exit request wins while a review is in flight.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h900dp-mdpi")
class UserScriptsSheetExitTest {
    private companion object {
        const val SOURCE = "// ==UserScript==\n// @name Fixture\n// @namespace pure.tests\n// @match https://example.com/*\n// @grant none\n// ==/UserScript==\nconsole.log('one');\n"
    }
    private val source = SOURCE

    @Test fun sourcePreviewReturnsToTheEditedDraftAndOnlyChangedSourceAsksToDiscard() = ui(seedInstalled = true) { fixture ->
        // Installed source opens read-only, without a draft to protect.
        fixture.openInstalledSource()
        assertEquals(source, fixture.editorText())
        val opened = fixture.opened
        fixture.request("unchanged")
        fixture.await { opened == listOf("unchanged") }
        assertFalse(fixture.hasText(R.string.script_discard_title))
        assertNull(fixture.exit.source)

        // Editing to a changed source protects the draft; the first exit request wins over later ones.
        fixture.openInstalledSource()
        fixture.click(R.string.script_edit)
        fixture.setTextInEditor(source + "// edit\n")
        fixture.request("second")
        fixture.request("third")
        fixture.await { fixture.hasText(R.string.script_discard_title) }
        assertEquals(listOf("unchanged"), opened)
        fixture.click(R.string.script_keep_editing)
        fixture.await { !fixture.hasText(R.string.script_discard_title) }
        assertEquals(source + "// edit\n", fixture.editorText())
        assertEquals(listOf("unchanged"), opened)
        assertNull(fixture.exit.pending)

        // Preview -> "Back to code" returns to the same edited draft, still pending discard.
        fixture.click(R.string.script_preview)
        fixture.await { fixture.hasText(R.string.script_replace) && fixture.hasText(R.string.script_continue_editing) }
        fixture.click(R.string.script_continue_editing)
        fixture.await { fixture.hasText(R.string.script_preview) && !fixture.hasText(R.string.script_replace) }
        assertEquals(source + "// edit\n", fixture.editorText())

        // Asking again after "Keep editing" starts a fresh request; discarding returns the sheet.
        fixture.request("fourth")
        fixture.await { fixture.hasText(R.string.script_discard_title) }
        fixture.click(R.string.script_discard_confirm)
        fixture.await { opened == listOf("unchanged", "fourth") && !fixture.hasText(R.string.script_discard_title) }
        assertNull(fixture.exit.pending)
        // Reopening paste code starts from a blank draft, not the discarded source.
        fixture.openPaste()
        assertEquals("", fixture.editorText())
        fixture.request("blank")
        fixture.await { fixture.exit.source == null }
        // Restoring the opened text is not an edit: leaving never asks to discard it.
        fixture.openInstalledSource()
        fixture.click(R.string.script_edit)
        fixture.setTextInEditor(source + "// temp\n")
        fixture.setTextInEditor(source)
        fixture.request("reverted")
        fixture.await { opened == listOf("unchanged", "fourth", "blank", "reverted") }
        assertFalse(fixture.hasText(R.string.script_discard_title))
    }

    @Test fun anExitRequestedDuringReviewWaitsForThePreviewThenFollowsTheDraftAnswer() = ui { fixture ->
        fixture.openPaste()
        val edited = source + "// typed\n"
        fixture.setTextInEditor(edited)
        fixture.click(R.string.script_preview, pump = false)
        val opened = fixture.opened
        // The review is in flight (busy); requesting an external exit must not drop the answer.
        assertTrue(fixture.exit.busy)
        fixture.request("external")
        fixture.request("later")
        fixture.recreate()
        assertEquals("external", (fixture.exit.pending as Target.Link).text)
        // While the discard confirmation is pending, the preview dialog stays hidden.
        fixture.await { fixture.hasText(R.string.script_discard_title) }
        assertFalse(fixture.hasText(R.string.script_install))
        assertEquals(emptyList<String>(), opened)
        // Keeping edits dismisses the confirmation and reveals the preview produced by review.
        fixture.click(R.string.script_keep_editing)
        fixture.await { fixture.hasText(R.string.script_install) && !fixture.hasText(R.string.script_discard_title) }
        assertEquals(emptyList<String>(), opened)
        // The preview is still shown; backing out returns to the editor with the draft intact.
        fixture.click(R.string.script_continue_editing)
        fixture.await { fixture.hasText(R.string.script_preview) && !fixture.hasText(R.string.script_install) }
        assertEquals(edited, fixture.editorText())
        fixture.request("external")
        fixture.await { fixture.hasText(R.string.script_discard_title) }
        fixture.click(R.string.script_discard_confirm)
        fixture.await { opened == listOf("external") }
    }

    @Test fun anExitRequestedDuringReviewWithSourceRestoredToOpenedLeavesAfterTheReview() = ui(seedInstalled = true) { fixture ->
        fixture.openInstalledSource()
        fixture.click(R.string.script_edit)
        fixture.setTextInEditor(source + "// temp\n")
        fixture.setTextInEditor(source)
        // Request the exit while the review is still in flight.
        val opened = fixture.opened
        fixture.click(R.string.script_preview, pump = false)
        assertTrue(fixture.exit.busy)
        fixture.request("leave")
        assertTrue(opened.isEmpty())
        fixture.recreate()
        // Once review finished the draft equals the opened source, so no discard prompt is shown.
        fixture.await { opened == listOf("leave") }
        assertFalse(fixture.hasText(R.string.script_discard_title))
    }

    @Test fun recreationKeepsSelectionScrollAndOnlyTheFirstRequestUntilTheNewWindowAnswers() = ui(seedInstalled = true) { fixture ->
        fixture.openInstalledSource()
        fixture.click(R.string.script_edit)
        val edited = source + "// more text\n".repeat(250)
        fixture.setTextInEditor(edited)
        val input = fixture.editor()
        input.setSelection(220, 225)
        val viewport = input.parent as ScrollView
        viewport.scrollTo(0, 120)
        fixture.frame()
        val scroll = viewport.scrollY
        assertTrue("Not scrolled, content ${input.height}px / viewport ${viewport.height}px", scroll > 0)
        fixture.request("cancel")
        fixture.await { fixture.hasText(R.string.script_discard_title) }
        fixture.recreate()
        fixture.await { fixture.hasText(R.string.script_discard_title) }
        fixture.click(R.string.script_keep_editing)
        fixture.await { !fixture.hasText(R.string.script_discard_title) }
        assertTrue(fixture.opened.isEmpty())
        assertNull(fixture.exit.pending)
        assertEquals(source, fixture.exit.source!!.opened)
        assertEquals(edited, fixture.editorText())
        assertEquals(220, fixture.editor().selectionStart)
        assertEquals(225, fixture.editor().selectionEnd)
        assertEquals(scroll, (fixture.editor().parent as ScrollView).scrollY)
        fixture.request("first")
        val pending = fixture.exit.pending!!
        fixture.recreate()
        fixture.request("second")
        assertSame(pending, fixture.exit.pending)
        fixture.await { fixture.hasText(R.string.script_discard_title) }
        fixture.click(R.string.script_discard_confirm)
        fixture.exit.answer(pending, true) { error("Already opened") }
        fixture.recreate()
        assertEquals(listOf("first"), fixture.opened)
        assertNull(fixture.exit.source)
        assertNull(fixture.exit.pending)
    }

    @Test fun largeSourceIsExcludedFromWindowState() = ui { fixture ->
        fixture.openPaste()
        fixture.setTextInEditor("// " + "x".repeat(256 * 1024))
        fixture.request("pending")
        fixture.await { fixture.hasText(R.string.script_discard_title) }
        assertFalse(fixture.editor().isSaveEnabled)
        val state = Bundle()
        fixture.controller.saveInstanceState(state)
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(state)
            assertTrue("Saved state was ${parcel.dataSize()} bytes", parcel.dataSize() < 128 * 1024)
        } finally { parcel.recycle() }
    }

    private fun ui(seedInstalled: Boolean = false, block: (Fixture) -> Unit) {
        val fixture = Fixture(seedInstalled)
        try { block(fixture) } finally { fixture.close() }
    }

    private class Fixture(seedInstalled: Boolean) {
        private val scheduler = TestCoroutineScheduler()
        private val clock = BroadcastFrameClock()
        private val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler) + clock)
        private val recomposer = Recomposer(scope.coroutineContext)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity: ComponentActivity get() = controller.get()
        private lateinit var view: ComposeView
        val store = UserScriptStore(activity)
        val exit = ScriptEditorExit()
        val opened = mutableListOf<String>()

        init {
            File(activity.filesDir, "userscripts").deleteRecursively()
            if (seedInstalled) kotlinx.coroutines.runBlocking { store.install(SOURCE, null) }
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            mount()
        }

        fun request(text: String) {
            exit.beforeLeaving(Target.Link(text)) { opened += (it as Target.Link).text }
        }

        fun recreate() {
            val old = activity
            controller.recreate()
            assertTrue(old.isDestroyed)
            mount()
        }

        private fun mount() {
            val owner = activity
            view = ComposeView(owner)
            view.setParentCompositionContext(recomposer)
            view.setContent {
                PureBrowserTheme {
                    val chrome = remember { SheetChromeState() }
                    val host = remember(chrome) { SheetHost(chrome, 0L) }
                    CompositionLocalProvider(LocalSheetHost provides host) {
                        UserScriptsSheet(store, onDismiss = {}, editorExit = exit,
                            onLeave = { target ->
                                assertSame(owner, activity)
                                opened += (target as Target.Link).text
                            })
                    }
                }
            }
            activity.setContentView(view)
            frame()
        }

        private fun allNodes(): List<SemanticsNode> {
            val result = mutableListOf<SemanticsNode>()
            fun collect(node: SemanticsNode) {
                result += node
                node.children.forEach(::collect)
            }
            fun walk(view: View) {
                if (view is ViewRootForTest) collect(view.semanticsOwner.unmergedRootSemanticsNode)
                if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
            walk(view)
            ShadowDialog.getShownDialogs().filter { it.isShowing }.forEach { dialog ->
                dialog.window?.decorView?.let(::walk)
            }
            return result
        }

        fun texts(): List<String> = allNodes().mapNotNull { it.config.getOrNull(SemanticsProperties.Text)?.joinToString { t -> t.text } }.distinct()

        private fun visibleEditText(): EditText? {
            var found: EditText? = null
            fun walk(view: View) {
                if (found != null) return
                if (view is EditText) { found = view; return }
                if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
            walk(view)
            ShadowDialog.getShownDialogs().filter { it.isShowing }.forEach { dialog ->
                dialog.window?.decorView?.let(::walk)
            }
            return found
        }

        fun openPaste() {
            click(R.string.script_paste)
            await { visibleEditText() != null }
            frame()
        }

        fun openInstalledSource() {
            val name = allNodes().firstOrNull { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == "Fixture" } == true }
                ?: throw AssertionError("Script card missing; texts=" + texts() + " store=" + store.scripts.value.map { it.metadata.name + "/" + it.enabled })
            val card = generateSequence(name) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
            assertTrue(card.config[SemanticsActions.OnClick].action!!.invoke())
            frame()
            // Details is a read-only preview; its source action opens the installed source read-only.
            val sourceLabel = activity.getString(R.string.script_source)
            val sourceNode = allNodes().first { n ->
                generateSequence(n) { it.parent }.any { p -> p.config.contains(SemanticsActions.OnClick) } &&
                    (n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == sourceLabel } == true ||
                        n.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(sourceLabel) == true)
            }
            val sourceAction = generateSequence(sourceNode) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
            assertTrue(sourceAction.config[SemanticsActions.OnClick].action!!.invoke())
            await { visibleEditText() != null }
            frame()
        }

        fun editorText(): String = visibleEditText()?.text?.toString().orEmpty()
        fun editor(): EditText = visibleEditText() ?: error("Editor missing")

        fun setTextInEditor(text: String) {
            val editor = visibleEditText() ?: error("Editor missing")
            activity.runOnUiThread { editor.setText(text) }
            frame()
        }

        fun click(stringRes: Int, pump: Boolean = true) {
            val text = activity.getString(stringRes)
            val node = allNodes().firstOrNull { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == text } == true }
                ?: throw AssertionError("Text missing: $text in " + allNodes().mapNotNull { it.config.getOrNull(SemanticsProperties.Text)?.joinToString { t -> t.text } }.distinct().take(40))
            val clickable = generateSequence(node) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
                ?: throw AssertionError("Clickable missing: $text")
            assertTrue(text, clickable.config[SemanticsActions.OnClick].action!!.invoke())
            if (pump) frame()
        }

        fun hasText(stringRes: Int): Boolean = hasText(activity.getString(stringRes))
        fun hasText(text: String): Boolean = allNodes().any { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
        }

        fun await(timeoutMs: Long = 5_000, condition: () -> Boolean) {
            val deadline = System.nanoTime() + timeoutMs * 1_000_000
            while (!condition() && System.nanoTime() < deadline) { Thread.sleep(10); frame() }
            assertTrue("Condition not reached; texts=" + allNodes().mapNotNull { it.config.getOrNull(SemanticsProperties.Text)?.joinToString { t -> t.text } }.distinct().take(40), condition())
            frame()
        }

        fun frame() {
            scheduler.runCurrent()
            Snapshot.sendApplyNotifications()
            scheduler.runCurrent()
            clock.sendFrame(scheduler.currentTime * 1_000_000)
            scheduler.runCurrent()
            // The source modal has a separate window. Lay out its native viewport before
            // dispatching the posted scroll restoration, just as a real frame would.
            (visibleEditText()?.parent as? ScrollView)?.let { viewport ->
                viewport.measure(View.MeasureSpec.makeMeasureSpec(328, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
                viewport.layout(0, 0, 328, 720)
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            view.forceLayout()
            view.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 360, 900)
        }

        fun close() {
            ShadowDialog.getShownDialogs().filter { it.isShowing }.forEach { it.dismiss() }
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            scheduler.runCurrent()
            controller.pause().stop().destroy()
        }
    }
}
