package com.purebrowser.ui.devtools

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import com.purebrowser.R
import com.purebrowser.devtools.DevToolsBudgets
import com.purebrowser.devtools.PageResult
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
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowTrace

/**
 * Regression test for the page-scoped editor used by [DevToolsEditDialog] above
 * [DevToolsBudgets.LARGE_VALUE_EDIT_CHARS].
 *
 * The editor used to commit only the current `take(pageSize)` slice, dropping everything after
 * the first page. These tests edit the real dialog through semantics: they change the first and
 * the last page and then check that Apply receives the complete, correctly reassembled value.
 * The fixture mirrors PrivacyCleanupRecoveryTest: no Compose UI test dependency, just a
 * Recomposer with a controlled clock and a ComposeView in a Robolectric dialog window.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h720dp-mdpi")
class LargeTextEditFieldTest {
    // Compact 8-page budget (1,024 / 128) keeps identical 9-page geometry while avoiding
    // repeated 256 KiB Robolectric Skia text layouts; production 256 KiB defaults are covered
    // end-to-end by `productionBudgetDefaultsPaginate262kValueEndToEnd` and the allocation test.
    private val editThreshold = 1_024
    private val pageSize = 128

    /** A 1,028-character value, one page past the 8 full pages covered by the threshold. */
    private val initial = "A".repeat(editThreshold) + "TAIL"

    @Test fun editingTheFirstPageKeepsTheTailAndAppliesTheWholeValue() = ui { fixture ->
        val pages = (initial.length + pageSize - 1) / pageSize
        assertEquals(9, pages)

        fixture.assertPage(1, pages, initial.substring(0, pageSize))
        assertFalse(fixture.hasText(fixture.pageLabel(2, pages)))
        assertFalse(fixture.isEnabled(fixture.previous))
        assertTrue(fixture.isEnabled(fixture.next))

        // Next moves to the second slice, Previous returns to the first.
        fixture.click(fixture.next)
        fixture.assertPage(2, pages, initial.substring(pageSize, 2 * pageSize))
        assertTrue(fixture.isEnabled(fixture.previous))
        assertTrue(fixture.isEnabled(fixture.next))
        fixture.click(fixture.previous)
        fixture.assertPage(1, pages, initial.substring(0, pageSize))

        // Prepend "Y" to the page. The extra character moves into the following page rather
        // than replacing the overhanging tail; the cursor follows the edit event.
        val edited = "Y" + initial.substring(0, pageSize)
        val afterEdit = "Y" + initial
        fixture.setValue(edited)
        val cursorPage = fixture.pageContaining(afterEdit, edited.length)
        fixture.assertPage(cursorPage, expectedPages(afterEdit), afterEdit.substring(boundaryFor(afterEdit, cursorPage - 1), boundaryFor(afterEdit, cursorPage)))
        // The previous page now shows the first pageSize characters of the edited text.
        fixture.click(fixture.previous)
        fixture.assertPage(1, expectedPages(afterEdit), afterEdit.substring(0, pageSize))

        // Apply without changing pages again: the whole value, including the original tail,
        // must arrive at onApply, with the extra character and no dropped text.
        fixture.click(fixture.apply)
        val applied = fixture.applied
        assertNotNull("Apply did not call onApply", applied)
        // initialName was null, so the name stays empty.
        assertEquals("", applied!!.first)
        assertSameText("Y" + initial, applied.second)
        assertEquals(initial.length + 1, applied.second.length)
        assertTrue(applied.second.endsWith("TAIL"))
    }

    @Test fun editingTheLastPageKeepsEveryEarlierPageAndAppliesTheWholeValue() = ui { fixture ->
        val pages = (initial.length + pageSize - 1) / pageSize
        assertEquals(9, pages)

        repeat(pages - 1) { fixture.click(fixture.next) }
        fixture.assertPage(pages, pages, "TAIL")

        // Append "Z" to the last page: nothing before it may be dropped.
        fixture.setValue("TAILZ")
        fixture.assertPage(pages, pages, "TAILZ")
        assertTrue(fixture.valueText().endsWith("TAILZ"))

        fixture.click(fixture.apply)
        val applied = fixture.applied
        assertNotNull("Apply did not call onApply", applied)
        assertSameText(initial + "Z", applied!!.second)
        assertEquals(initial.length + 1, applied.second.length)
        assertTrue(applied.second.endsWith("TAILZ"))
        assertEquals(initial.dropLast(4) + "TAILZ", applied.second)

        // The dialog stays open after a successful apply. Extending the final page past its
        // slice adds a 10th page; the cursor follows the typed text to that new last page.
        val grown = "TAILZ" + "B".repeat(pageSize)
        fixture.setValue(grown)
        assertEquals(10, (initial.length + 1 + pageSize + pageSize - 1) / pageSize)
        fixture.assertPage(pages + 1, pages + 1, "BBBBB")
        assertFalse(fixture.isEnabled(fixture.next))
        assertTrue(fixture.isEnabled(fixture.previous))

        fixture.click(fixture.previous)
        fixture.assertPage(pages, pages + 1, grown.substring(0, pageSize))
        assertTrue("Next must become available for the new last page", fixture.isEnabled(fixture.next))

        fixture.click(fixture.apply)
        val second = fixture.applied
        assertNotNull("Second Apply did not call onApply", second)
        assertSameText(initial + "Z" + "B".repeat(pageSize), second!!.second)
        assertEquals(initial.length + 1 + pageSize, second.second.length)
    }


    @Test fun aPageBoundaryInsideAnEmojiKeepsTheWholeSurrogatePairAndAppendsTextWithoutLoss() = ui(
        "A".repeat(pageSize - 1) + "😀" + "B".repeat(editThreshold - pageSize - 1) + "TAIL",
    ) { fixture ->
        val value = "A".repeat(pageSize - 1) + "😀" + "B".repeat(editThreshold - pageSize - 1) + "TAIL"
        // The raw page boundary falls on the low surrogate, so page one must include both units.
        val firstPage = value.substring(0, boundaryFor(value, 1))
        assertTrue(firstPage.endsWith("😀"))
        assertEquals("😀", firstPage.takeLast(2))
        val pages = expectedPages(value)
        fixture.assertPage(1, pages, firstPage)

        // Selecting by real character offsets inside the paged slice selects the whole emoji pair.
        fixture.setSelection(firstPage.length - 2, firstPage.length)
        val emojiSelection = fixture.selection()
        assertEquals("😀", fixture.valueText().substring(emojiSelection.start, emojiSelection.end))
        fixture.setSelection(firstPage.length, firstPage.length)
        assertEquals(TextRange(firstPage.length), fixture.selection())

        // Append after the emoji at the page boundary: the tail is kept and the extra character
        // moves into the following page once the slice is recomputed; the cursor follows it.
        val after = firstPage + "Z" + value.substring(boundaryFor(value, 1))
        fixture.setValue(firstPage + "Z")
        val afterPages = expectedPages(after)
        assertEquals(pages, afterPages)
        val secondPageExpected = "Z" + value.substring(firstPage.length, 2 * pageSize - 1)
        fixture.assertPage(2, afterPages, secondPageExpected)
        val afterSelection = fixture.selection()
        assertEquals(afterSelection.start, afterSelection.end)
        assertEquals("cursor must sit right after the typed Z", "Z", fixture.valueText().substring(0, afterSelection.end))
        fixture.click(fixture.previous)
        fixture.assertPage(1, afterPages, firstPage)
        fixture.click(fixture.next)
        fixture.assertPage(2, afterPages, secondPageExpected)
        fixture.click(fixture.apply)
        val applied = fixture.applied
        assertNotNull("Apply did not call onApply", applied)
        assertSameText(after, applied!!.second)
        assertTrue(applied.second.contains("😀"))
    }

    // Bound paragraph length in the full-field layout without moving a UTF-16 boundary.
    private fun thresholdText(size: Int): String {
        val line = "A".repeat(63) + "\n"
        return line.repeat(size / line.length) + "A".repeat(size % line.length)
    }

    @Test fun bothThresholdsKeepTheLightweightFlowAtMinusOneExactAndPlusOne() {
        for (size in listOf(editThreshold - 1, editThreshold, editThreshold + 1)) {
            val value = thresholdText(size - 1) + "Z"
            ui(value) { fixture ->
                if (size <= editThreshold) {
                    assertFalse("size $size must stay on the single lightweight field",
                        fixture.hasPageLabel())
                    assertSameText(value, fixture.valueText())
                } else {
                    assertEquals(expectedPages(value), fixture.pageCountShown())
                    fixture.assertPage(1, expectedPages(value), value.substring(0, pageSize))
                    repeat(expectedPages(value) - 1) { fixture.click(fixture.next) }
                    fixture.assertPage(expectedPages(value), expectedPages(value), value.substring(boundaryFor(value, expectedPages(value) - 1)))
                }
                fixture.click(fixture.apply)
                assertEquals("size $size", value, fixture.applied?.second)
            }
        }
        for (size in listOf(pageSize - 1, pageSize, pageSize + 1)) {
            val value = "B".repeat(size - 1) + "Y"
            ui(value) { fixture ->
                assertFalse("page-size $size stays below the edit threshold", fixture.hasPageLabel())
                assertSameText(value, fixture.valueText())
                fixture.click(fixture.apply)
                assertEquals("page-size $size", value, fixture.applied?.second)
            }
        }
    }

    @Test fun typingAtAPageTailKeepsImeCompositionVisibleThenFollowsTheCursorAcrossTheBoundary() = ui(
        "A".repeat(editThreshold) + "TAIL",
    ) { fixture ->
        val value = "A".repeat(editThreshold) + "TAIL"
        val pages = expectedPages(value)
        assertEquals(9, pages)
        fixture.focus()
        fixture.setSelection(pageSize, pageSize)
        fixture.assertPage(1, pages, value.substring(0, pageSize))

        // Composition text stays in the field on page 1; page state is not normalized until commit.
        fixture.compose("ni")
        assertTrue(fixture.hasText(fixture.pageLabel(1, pages)))
        assertSameText(value.substring(0, pageSize) + "ni", fixture.valueText())
        assertEquals(pageSize + 2, fixture.selection().end)

        // Commit replaces the composing run; the new character moves to page 2 with the cursor.
        fixture.commit("你")
        val committed = value.substring(0, pageSize) + "你" + value.substring(pageSize)
        val afterPages = expectedPages(committed)
        assertEquals(9, afterPages)
        fixture.assertPage(2, afterPages, committed.substring(pageSize, 2 * pageSize))
        assertEquals(1, fixture.selection().end)
        assertTrue(fixture.valueText().startsWith("你"))

        fixture.click(fixture.apply)
        val applied = fixture.applied
        assertNotNull("Apply did not call onApply", applied)
        assertSameText(committed, applied!!.second)
        // Reopening the saved value shows the same text on every page.
        ui(applied.second) { reopened ->
            reopened.assertPage(1, afterPages, applied.second.substring(0, pageSize))
            repeat(afterPages - 1) { reopened.click(reopened.next) }
            reopened.assertPage(afterPages, afterPages, applied.second.substring(boundaryFor(applied.second, afterPages - 1)))
            reopened.click(reopened.apply)
            assertSameText(applied.second, reopened.applied!!.second)
        }
    }

    @Test fun committingUnchangedCompositionTextAtTheEditThresholdRepaginates() {
        val threshold = editThreshold
        val value = thresholdText(threshold)
        ui(value) { fixture ->
            assertFalse(fixture.hasPageLabel())
            fixture.focus()
            fixture.setSelection(threshold, threshold)

            // The IME commits exactly what it composed, so the text does not change on commit.
            fixture.compose("A")
            fixture.commit("A")

            val expected = value + "A"
            val pages = expectedPages(expected)
            assertEquals(9, pages)
            fixture.assertPage(pages, pages, expected.substring(boundaryFor(expected, pages - 1), boundaryFor(expected, pages)))
            assertEquals(1, fixture.selection().end)

            fixture.click(fixture.apply)
            assertSameText(expected, fixture.applied!!.second)
        }
    }

    @Test fun committingUnchangedCompositionTextAcrossAPageBoundaryFollowsTheCursor() = ui(initial) { fixture ->
        val pages = expectedPages(initial)
        assertEquals(9, pages)
        fixture.focus()
        fixture.setSelection(pageSize, pageSize)

        fixture.compose("ni")
        assertSameText(initial.substring(0, pageSize) + "ni", fixture.valueText())

        // Same text as the composition: the commit still has to move the cursor to its page.
        fixture.commit("ni")
        val expected = initial.substring(0, pageSize) + "ni" + initial.substring(pageSize)
        val afterPages = expectedPages(expected)
        assertEquals(9, afterPages)
        fixture.assertPage(2, afterPages, expected.substring(pageSize, 2 * pageSize))
        assertEquals(2, fixture.selection().end)

        fixture.click(fixture.apply)
        assertSameText(expected, fixture.applied!!.second)
    }

    @Test fun pastingAcrossSeveralPagesOnlyReplacesThePageItWasMadeOn() = ui(initial) { fixture ->
        val paste = "X".repeat(pageSize + 32)
        fixture.setValue(initial.substring(0, pageSize) + paste)
        val expected = initial.substring(0, pageSize) + paste + initial.substring(pageSize)
        val pages = expectedPages(expected)
        assertTrue(pages > 9)
        val cursor = pageSize + paste.length
        val page = fixture.pageContaining(expected, cursor)
        fixture.assertPage(page, pages, expected.substring(boundaryFor(expected, page - 1), boundaryFor(expected, page)))
        fixture.click(fixture.apply)
        assertSameText(expected, fixture.applied!!.second)
        ui(fixture.applied!!.second) { reopened ->
            repeat(pages - 1) { reopened.click(reopened.next) }
            reopened.assertPage(pages, pages, expected.substring(boundaryFor(expected, pages - 1)))
        }
    }

    @Test fun deletingTheLastPageRemovesItAndReturnsToTheLightweightFlowAtTheThreshold() = ui(
        thresholdText(editThreshold) + "TAILZ",
    ) { fixture ->
        val value = thresholdText(editThreshold) + "TAILZ"
        val pages = expectedPages(value)
        assertEquals(9, pages)
        repeat(pages - 1) { fixture.click(fixture.next) }
        fixture.assertPage(pages, pages, "TAILZ")
        fixture.setValue("")
        val trimmed = thresholdText(editThreshold)
        // The page no longer exists; exactly the threshold value uses the single lightweight field.
        assertFalse(fixture.hasPageLabel())
        assertSameText(trimmed, fixture.valueText())
        fixture.click(fixture.apply)
        assertSameText(trimmed, fixture.applied!!.second)
    }

    @Test fun cancellingAfterEditingLeavesTheOriginalValueUntouched() {
        val value = "A".repeat(editThreshold) + "TAIL"
        ui(value) { fixture ->
            fixture.focus()
            fixture.setSelection(pageSize, pageSize)
            fixture.commit("Q")
            assertEquals(1, fixture.selection().end)
            assertTrue(fixture.valueText().startsWith("Q"))
            fixture.click(fixture.cancel)
            assertEquals(1, fixture.dismissed)
            assertEquals(null, fixture.applied)
        }
        ui(value) { reopened ->
            reopened.assertPage(1, 9, value.substring(0, pageSize))
            reopened.click(reopened.apply)
            assertSameText(value, reopened.applied!!.second)
        }
    }

    @Test fun pagedControlsAndSaveRemainReachableWithLargeFontOnANarrowScreen() {
        val value = initial
        val pages = expectedPages(value)
        ui(value, scale = 2f) { fixture ->
            assertTrue(fixture.hasPageLabel())
            val width = fixture.dialogWidth()
            for (label in listOf(fixture.previous, fixture.next, fixture.apply, fixture.cancel)) {
                val bounds = fixture.buttonBounds(label)
                assertTrue("$label bounds $bounds outside dialog width $width", bounds.width > 0f && bounds.left >= 0f && bounds.right <= width + 0.5f)
                assertTrue("$label bounds $bounds outside viewport height", bounds.bottom <= fixture.dialogHeight() + 0.5f)
            }
            fixture.click(fixture.next)
            fixture.assertPage(2, pages, value.substring(pageSize, 2 * pageSize))
            fixture.click(fixture.previous)
            fixture.assertPage(1, pages, value.substring(0, pageSize))
            fixture.click(fixture.apply)
            assertSameText(value, fixture.applied!!.second)
        }
    }

    @Test fun productionBudgetDefaultsPaginate262kValueEndToEnd() {
        val prodPageSize = DevToolsBudgets.LARGE_VALUE_PAGE_CHARS
        val fullValue = "A".repeat(DevToolsBudgets.LARGE_VALUE_EDIT_CHARS) + "TAIL"
        ui(fullValue, useProductionBudgets = true) { fixture ->
            assertEquals(9, fixture.pageCountShown())
            assertSameText(fullValue.substring(0, prodPageSize), fixture.valueText())
            fixture.click(fixture.next)
            assertSameText(fullValue.substring(prodPageSize, 2 * prodPageSize), fixture.valueText())
            fixture.click(fixture.apply)
            assertSameText(fullValue, fixture.applied!!.second)
        }
    }

    @Test fun editingALargeValueAllocatesOnlyTheAffectedPageAndMatchesWholeValueEdits() {
        val prodPageSize = DevToolsBudgets.LARGE_VALUE_PAGE_CHARS
        val value = "A".repeat(DevToolsBudgets.LARGE_VALUE_EDIT_CHARS) + "TAIL"
        val bean = java.lang.management.ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        val session = LargeTextEditSession(value, prodPageSize)
        fun allocated(): Long = bean?.getCurrentThreadAllocatedBytes() ?: -1L
        // Warm up both paths once so class loading is not part of the sample.
        session.replace(0, 0, "x"); session.replace(0, 1, "")
        "A".repeat(DevToolsBudgets.LARGE_VALUE_EDIT_CHARS).substring(0, prodPageSize) + "x" + value.substring(prodPageSize)
        val edits = 20
        val allocNew = allocated()
        repeat(edits) { index ->
            // Mirror the old editor: take the page the user is on, append a key, put it back.
            val page = index % session.pageCount()
            val start = session.boundary(page)
            val end = session.boundary(page + 1)
            val slice = session.slice(start, end)
            val edited = slice + "x"
            session.replace(start, end, edited)
            session.boundary(page); session.boundary(page + 1); session.slice(start, start + edited.length)
        }
        val newBytes = if (bean != null) allocated() - allocNew else -1L
        val allocOldStart = allocated()
        var legacy = value
        repeat(edits) { index ->
            val page = index % session.pageCount()
            val start = boundaryFor(legacy, page, prodPageSize)
            val end = boundaryFor(legacy, page + 1, prodPageSize)
            val edited = legacy.substring(start, end) + "x"
            legacy = legacy.substring(0, start) + edited + legacy.substring(end)
        }
        val oldBytes = if (bean != null) allocated() - allocOldStart else -1L
        if (bean != null && newBytes >= 0 && oldBytes > 0) {
            assertTrue("session allocated $newBytes bytes, legacy allocated $oldBytes", newBytes * 3 < oldBytes)
        }
        assertSameText(legacy, session.toString())
        assertEquals(value.length + edits, session.length)
    }

    // Robolectric retains every completed trace section. Laying out the full 256 Ki
    // character boundary can exhaust the test heap with traces this fixture never reads.
    private object LayoutTrace : ShadowTrace() {
        fun recordSections(enabled: Boolean) = setAppTracingAllowed(enabled)
    }

    private fun ui(
        initialValue: String = initial,
        scale: Float = 1f,
        width: Int = 360,
        height: Int = 720,
        useProductionBudgets: Boolean = false,
        block: (Fixture) -> Unit,
    ) {
        LayoutTrace.recordSections(false)
        try {
            val fixture = Fixture(initialValue, scale, width, height, useProductionBudgets)
            try { block(fixture) } finally { fixture.close() }
        } finally {
            LayoutTrace.recordSections(true)
        }
    }

    private fun assertSameText(expected: String, actual: String) {
        assertEquals("value length", expected.length, actual.length)
        if (expected != actual) {
            val at = expected.indices.first { expected[it] != actual[it] }
            fail("value differs at index $at: expected '${expected[at]}' but got '${actual[at]}' " +
                "(expected length ${expected.length}, actual ${actual.length})")
        }
    }

    private fun boundaryFor(value: String, page: Int, step: Int = pageSize): Int {
        val raw = page * step
        if (raw <= 0) return 0
        if (raw >= value.length) return value.length
        return if (value[raw].isLowSurrogate() && value[raw - 1].isHighSurrogate()) raw + 1 else raw
    }

    private fun expectedPages(value: String): Int {
        var pages = 1
        while (boundaryFor(value, pages) < value.length) pages++
        return pages
    }

    private inner class Fixture(
        initialValue: String,
        private val scale: Float = 1f,
        private val width: Int = 360,
        private val height: Int = 720,
        useProductionBudgets: Boolean = false,
    ) {
        private val scheduler = TestCoroutineScheduler()
        private val clock = BroadcastFrameClock()
        private val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler) + clock)
        private val recomposer = Recomposer(scope.coroutineContext)
        private val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        private val view = ComposeView(activity.get())
        private val context = activity.get()

        /** Set by [DevToolsEditDialog]'s onApply. */
        var applied: Pair<String, String>? = null
        var dismissed = 0
        var initialValueUsed: String = initialValue

        val next = context.getString(R.string.ui_next)
        val previous = context.getString(R.string.ui_previous)
        val apply = context.getString(R.string.dev_edit_apply)
        val cancel = context.getString(R.string.action_cancel)

        init {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            view.setContent {
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(1f, scale),
                ) {
                PureBrowserTheme {
                    if (useProductionBudgets) {
                        DevToolsEditDialog(
                            title = "Edit value",
                            initialValue = initialValue,
                            onApply = { name, value ->
                                applied = name to value
                                PageResult.Ok(Unit)
                            },
                            onApplied = {},
                            onDismiss = { dismissed++ },
                        )
                    } else {
                        DevToolsEditDialog(
                            title = "Edit value",
                            initialValue = initialValue,
                            onApply = { name, value ->
                                applied = name to value
                                PageResult.Ok(Unit)
                            },
                            onApplied = {},
                            onDismiss = { dismissed++ },
                            largeEditThreshold = editThreshold,
                            largePageSize = pageSize,
                        )
                    }
                }
                }
            }
            activity.get().setContentView(view)
            frame()
        }

        fun pageLabel(page: Int, total: Int): String =
            context.getString(R.string.dev_text_page, page, total)

        fun hasText(text: String): Boolean = nodes().any { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
        }

        fun valueText(): String = editable().config[SemanticsProperties.EditableText].text

        fun setValue(text: String) {
            val field = editable()
            val action = field.config[SemanticsActions.SetText].action
                ?: throw AssertionError("The value field has no SetText action")
            assertTrue(action.invoke(AnnotatedString(text)))
            frame()
        }

        fun assertPage(page: Int, total: Int, expectedSlice: String) {
            assertTrue("missing ${pageLabel(page, total)}", hasText(pageLabel(page, total)))
            assertSameText(expectedSlice, valueText())
            assertEquals("Previous enabled on page $page", page > 1, isEnabled(previous))
            assertEquals("Next enabled on page $page of $total", page < total, isEnabled(next))
        }

        fun isEnabled(label: String): Boolean = button(label).let { node ->
            node.config.contains(SemanticsActions.OnClick) && !node.config.contains(SemanticsProperties.Disabled)
        }

        fun click(label: String) {
            val target = button(label)
            if (target.config.contains(SemanticsProperties.Disabled)) {
                throw AssertionError("Button is disabled: $label")
            }
            val action = target.config[SemanticsActions.OnClick].action
                ?: throw AssertionError("Button has no OnClick: $label")
            assertTrue(action.invoke())
            frame()
        }

        /** The merged node of a text button, whatever the label's own node looks like. */
        private fun button(label: String): SemanticsNode {
            val text = nodes().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
            } ?: throw AssertionError("Button text missing: $label")
            return generateSequence(text) { it.parent }.firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) || node.config.contains(SemanticsProperties.Disabled)
            } ?: throw AssertionError("Clickable/disabled button missing: $label")
        }

        /** The one editable field of this dialog (initialName is null, so there is no name field). */
        private fun editable(): SemanticsNode = nodes().single { node ->
            node.config.contains(SemanticsActions.SetText) || node.config.contains(SemanticsProperties.EditableText)
        }

        fun hasPageLabel(): Boolean = nodes().any { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.startsWith(sectionPrefix) } == true
        }

        private val sectionPrefix: String = context.getString(R.string.dev_text_page, 1, 1).substringBefore("1")

        fun pageCountShown(): Int = nodes().first { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.startsWith(sectionPrefix) } == true
        }.let { node ->
            val text = node.config[SemanticsProperties.Text].first { it.text.startsWith(sectionPrefix) }.text
            text.takeLastWhile { it.isDigit() }.toInt()
        }

        fun focus() {
            val field = editable()
            val action = field.config.getOrNull(SemanticsActions.RequestFocus)?.action
                ?: throw AssertionError("The value field has no RequestFocus action")
            assertTrue(action.invoke())
            frame()
        }

        fun setSelection(start: Int, end: Int) {
            val field = editable()
            val action = field.config.getOrNull(SemanticsActions.SetSelection)?.action
                ?: throw AssertionError("The value field has no SetSelection action")
            assertTrue(action.invoke(start, end, false))
            frame()
        }

        fun selection(): TextRange = editable().config[SemanticsProperties.TextSelectionRange]

        private fun inputConnection(): InputConnection {
            val dialog = ShadowDialog.getLatestDialog()
            val root = dialog.window?.decorView ?: this.view
            fun find(view: View): View? {
                if (view.javaClass.name.contains("AndroidComposeView")) return view
                if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
                return null
            }
            val compose = find(root) ?: throw AssertionError("No AndroidComposeView in the dialog")
            frame()
            return compose.onCreateInputConnection(EditorInfo())
                ?: throw AssertionError("The focused value field has no InputConnection")
        }

        fun compose(text: String) {
            assertTrue(inputConnection().setComposingText(text, 1))
            frame()
        }

        fun commit(text: String) {
            assertTrue(inputConnection().commitText(text, 1))
            frame()
        }

        fun pageContaining(value: String, cursor: Int): Int {
            val pages = expectedPages(value)
            for (page in 1..pages) {
                val start = boundaryFor(value, page - 1)
                val end = boundaryFor(value, page)
                if (cursor in start..end) return page
            }
            return pages
        }

        fun buttonBounds(label: String) = button(label).touchBoundsInRoot

        fun dialogWidth(): Int {
            val dialog = ShadowDialog.getLatestDialog()
            return dialog?.window?.decorView?.width?.takeIf { it > 0 } ?: width
        }

        fun dialogHeight(): Int {
            val dialog = ShadowDialog.getLatestDialog()
            return dialog?.window?.decorView?.height?.takeIf { it > 0 } ?: height
        }

        fun frame() {
            scheduler.runCurrent()
            Snapshot.sendApplyNotifications()
            scheduler.runCurrent()
            clock.sendFrame(scheduler.currentTime * 1_000_000)
            scheduler.runCurrent()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            view.forceLayout()
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, width, height)
        }

        private fun nodes(): List<SemanticsNode> {
            val result = mutableListOf<SemanticsNode>()
            fun collect(node: SemanticsNode) {
                result += node
                node.children.forEach(::collect)
            }
            fun walk(view: View) {
                if (view is ViewRootForTest) collect(view.semanticsOwner.unmergedRootSemanticsNode)
                if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
            val dialog = ShadowDialog.getLatestDialog()
            val root: View? = if (dialog != null && dialog.isShowing) dialog.window?.decorView else null
            if (root != null) walk(root) else walk(this.view)
            return result
        }

        fun close() {
            ShadowDialog.getLatestDialog()?.dismiss()
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            scheduler.runCurrent()
            activity.pause().stop().destroy()
        }
    }
}
