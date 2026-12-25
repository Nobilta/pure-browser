package com.purebrowser.ui.devtools

import com.purebrowser.devtools.CookieRow
import com.purebrowser.devtools.DomNode
import com.purebrowser.devtools.DomNodeKind
import com.purebrowser.devtools.StorageEntry
import com.purebrowser.devtools.StorageSnapshot
import android.app.Application
import android.webkit.ValueCallback
import android.webkit.WebView
import com.purebrowser.devtools.DevToolsSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Storage page merging and restored DOM detail titles that the developer tools tabs depend on. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DevToolsT9RegressionTest {
    private fun session(): DevToolsSession = DevToolsSession(object : WebView(RuntimeEnvironment.getApplication()) {
        override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) = Unit
    })
    private fun entry(name: String, value: String = "v", chars: Int = value.length) =
        StorageEntry(name, value, chars, chars > value.length)

    private fun snapshot(entries: List<StorageEntry>, total: Int, truncated: Boolean = false, next: Int? = null) =
        StorageSnapshot("https://example.test", entries, total, truncated, next, "token", 1L)

    @Test fun overlappingPagesAreDeduplicatedBeforeTheTruncationDecision() {
        val first = snapshot(listOf(entry("a"), entry("b")), total = 4, next = 2)
        val second = snapshot(listOf(entry("b"), entry("c")), total = 4)
        val merged = mergeStoragePage(first, second)
        assertEquals(listOf("a", "b", "c"), merged.entries.map { it.name })
        assertTrue("3 of 4 entries loaded must still report truncation", merged.truncated)
        assertEquals(4, merged.total)
        assertEquals(null, merged.nextOffset)
    }

    @Test fun overlappingLastPageWithEveryEntryPresentIsNotTruncated() {
        val first = snapshot(listOf(entry("a"), entry("b")), total = 3, next = 2)
        val second = snapshot(listOf(entry("b"), entry("c")), total = 3)
        val merged = mergeStoragePage(first, second)
        assertEquals(listOf("a", "b", "c"), merged.entries.map { it.name })
        assertFalse(merged.truncated)
        assertEquals(null, merged.nextOffset)
    }

    @Test fun changedKeySetsUseTheFinalEntryCountAndTotal() {
        // Page 1 loaded a; page 2 replaced b with c between reads and reports total 2.
        val first = snapshot(listOf(entry("a")), total = 2, next = 1)
        val second = snapshot(listOf(entry("a"), entry("c")), total = 2)
        val merged = mergeStoragePage(first, second)
        assertEquals(listOf("a", "c"), merged.entries.map { it.name })
        assertFalse(merged.truncated)
    }

    @Test fun pendingPageOrTruncatedValueStillReportsTruncation() {
        val withNext = mergeStoragePage(
            snapshot(listOf(entry("a")), total = 2, next = 1),
            snapshot(listOf(entry("b")), total = 2, next = 2),
        )
        assertTrue(withNext.truncated)
        assertEquals(2, withNext.nextOffset)

        val valueCut = mergeStoragePage(
            snapshot(listOf(entry("a")), total = 2, next = 1),
            snapshot(listOf(entry("b", value = "x", chars = 100)), total = 2),
        )
        assertEquals(2, valueCut.entries.size)
        assertTrue("A value preview that was cut short keeps the truncation hint", valueCut.truncated)

        val pageCut = mergeStoragePage(
            snapshot(listOf(entry("a")), total = 2, next = 1),
            snapshot(listOf(entry("b")), total = 2, truncated = true),
        )
        assertTrue(pageCut.truncated)
    }

    @Test fun failedCookieSelectionFollowsTheWholeRowRatherThanARepeatedCookieKey() {
        val attributes = mapOf("domain" to "example.test", "path" to "/")
        val gone = CookieRow("sid", "gone", attributes)
        val failed = CookieRow("sid", "failed", attributes)
        val unselected = CookieRow("sid", "unselected", attributes)
        val previous = listOf(gone, failed, unselected)
        val selected = setOf(cookieRowKey(0, gone), cookieRowKey(1, failed))
        val current = listOf(failed, unselected)

        assertEquals(
            setOf(cookieRowKey(0, failed)),
            reconcileCookieSelection(previous, current, selected),
        )
    }

    @Test fun identicalCookieRowsDoNotGuessWhichSelectionSurvivedRemoval() {
        val duplicate = CookieRow("sid", "same", mapOf("domain" to "example.test", "path" to "/"))
        val previous = listOf(duplicate, duplicate)
        val selected = setOf(cookieRowKey(0, duplicate))

        assertTrue(reconcileCookieSelection(previous, listOf(duplicate), selected).isEmpty())
    }

    @Test fun restoredDetailsTitleFallsBackToTheLoadedRowWhenTheNameWasNotRestored() {
        val node = DomNode("n7", DomNodeKind.ELEMENT, "section", emptyList(), "", false, 0, 2)
        val state = DomTreeState(session())
        state.rows.add(DomRow(node, 1))
        assertEquals("section", domNodeTitle(state, "n7"))
    }

    @Test fun selectedDomNameStillWinsWhenPresent() {
        val node = DomNode("n7", DomNodeKind.ELEMENT, "section", emptyList(), "", false, 0, 2)
        val state = DomTreeState(session())
        state.rows.add(DomRow(node, 1))
        state.select(node)
        assertEquals("section", domNodeTitle(state, "n7"))
        assertEquals("section", domNodeTitle(state, "missing"))
    }
}
