package com.purebrowser.ui.devtools

import android.app.Application
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import com.purebrowser.R
import com.purebrowser.devtools.CookieResult
import com.purebrowser.devtools.CookieRow
import com.purebrowser.devtools.DevToolsSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w640dp-h1200dp-mdpi")
class StorageSelectionTest {
    private fun cookie(name: String, removable: Boolean = true) = CookieRow(
        name, "value-$name",
        if (removable) mapOf("domain" to "example.test", "path" to "/") else mapOf("path" to "/"),
    )

    @Test fun toggleHelperOnlySelectsCurrentSelectableKeys() {
        val selectable = setOf("a", "b")
        assertNull(toggleStorageKey(emptySet(), selectable, "not-deletable"))
        assertEquals(setOf("a"), toggleStorageKey(emptySet(), selectable, "a"))
        assertEquals(setOf("stale"), toggleStorageKey(setOf("a", "stale"), selectable, "a"))
        assertNull(toggleStorageKey(setOf("stale"), selectable, "stale"))
    }

    private class Ui(val session: DevToolsSession, val state: StorageTabState) {
        val harness = DevtoolsComposeHarness(width = 640, height = 1200)
        val url = "https://example.test/page"

        init {
            val cookies = state.cookies
            if (cookies != null) state.loadedRequest = listOf(0, 0, session.documentId, url, "")
            harness.setContent {
                androidx.compose.runtime.CompositionLocalProvider(LocalDevToolsFeedback provides {}) {
                    StorageTab(session = session, pageUrl = url, state = state, header = {})
                }
            }
        }

        fun settle() = harness.frame()

        fun allNodes() = harness.nodes()

        fun subtreeText(node: androidx.compose.ui.semantics.SemanticsNode) = harness.subtreeText(node)

        fun rowNode(name: String) = allNodes().first { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                (node.config.getOrNull(SemanticsProperties.Role) == Role.Button ||
                    node.config.getOrNull(SemanticsProperties.Role) == Role.Checkbox) &&
                subtreeText(node).contains(name)
        }

        fun selectionState(name: String): ToggleableState? = allNodes().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.ToggleableState) != null && subtreeText(node).contains(name)
        }?.config?.getOrNull(SemanticsProperties.ToggleableState)

        fun isSelecting(): Boolean = allNodes().any { it.config.contains(SemanticsProperties.ToggleableState) }

        fun clickRow(name: String) {
            assertTrue(rowNode(name).config[SemanticsActions.OnClick].action!!.invoke())
            harness.frame()
        }

        fun longClickRow(name: String) {
            val textNode = allNodes().first {
                it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == name } == true
            }
            val row = generateSequence(textNode) { it.parent }.first { it.config.contains(SemanticsActions.OnLongClick) }
            assertTrue(row.config[SemanticsActions.OnLongClick].action!!.invoke())
            harness.frame()
        }

        fun clickLabel(label: String, last: Boolean = false) {
            val target = harness.findClickable(label, last)
            assertTrue(target.config[SemanticsActions.OnClick].action!!.invoke())
            harness.frame()
        }

        fun texts(): List<String> = allNodes().map { subtreeText(it) }

        fun close() {
            harness.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun newSessionAndState(cookies: List<CookieRow>): Triple<DevToolsSession, StorageTabState, WebView> {
        val page = object : WebView(RuntimeEnvironment.getApplication()) {
            override fun evaluateJavascript(script: String, callback: android.webkit.ValueCallback<String>?) = Unit
        }
        val session = DevToolsSession(page)
        session.onDocumentStarted("https://example.test/page")
        val result = CookieResult(cookies, richAttributes = true,
            url = "https://example.test/page", documentId = session.documentId)
        val state = StorageTabState()
        state.cookies = result
        return Triple(session, state, page)
    }

    @Test fun firstLongPressOnNonRemovableCookieDoesNotEnterSelectionAndClickOpensDetail() {
        val bare = cookie("bareCookie", removable = false)
        val ok = cookie("okCookie", removable = true)
        val (session, state, page) = newSessionAndState(listOf(bare, ok))
        val ui = Ui(session, state)
        val context = RuntimeEnvironment.getApplication()
        try {
            ui.longClickRow("bareCookie")
            assertFalse("long press on non-removable row must not enter selection", ui.isSelecting())
            assertNotEquals(ToggleableState.On, ui.selectionState("bareCookie"))

            ui.clickRow("bareCookie")
            assertEquals("non-selecting click must open detail for that cookie", bare, state.selectedCookie)
        } finally {
            ui.close(); session.close(); page.destroy()
        }
    }

    @Test fun mixedMultiSelectSelectAllAndPermissionChangeOnlyDeleteRemovableRows() {
        CookieManager.getInstance().removeAllCookies(null)
        val bare = cookie("bareCookie", removable = false)
        val c1 = cookie("alphaCookie")
        val c2 = cookie("betaCookie")
        val (session, state, page) = newSessionAndState(listOf(bare, c1, c2))
        val ui = Ui(session, state)
        val context = RuntimeEnvironment.getApplication()
        try {
            // First long-press on removable row selects it and enters multi-select.
            ui.longClickRow("alphaCookie")
            assertTrue("long press on removable row enters selection", ui.isSelecting())
            assertEquals(ToggleableState.On, ui.selectionState("alphaCookie"))

            // Select all selects only the two removable cookies; non-removable row stays unchecked.
            ui.clickLabel(context.getString(R.string.library_select_all))
            assertEquals(ToggleableState.On, ui.selectionState("alphaCookie"))
            assertEquals(ToggleableState.On, ui.selectionState("betaCookie"))
            assertNotEquals(ToggleableState.On, ui.selectionState("bareCookie"))

            // Refresh after a permission change: alpha loses domain/path and must leave selection;
            // only beta remains selected, so batch delete confirm text reports 1 rather than 2.
            val refreshedBareAlpha = cookie("alphaCookie", removable = false)
            val newList = listOf(bare, refreshedBareAlpha, c2)
            state.cookies = CookieResult(newList, richAttributes = true,
                url = ui.url, documentId = session.documentId)
            val batchLabel = context.getString(R.string.ui_remove)
            assertTrue("removable beta still selected -> remove enabled", ui.harness.awaitTrue {
                ui.harness.nodes().any { n -> n.config.contains(SemanticsActions.OnClick) &&
                    ui.harness.subtreeText(n).contains(batchLabel) }
            })
            ui.clickLabel(batchLabel)
            assertTrue("alpha must be reconciled out of selection; confirm count is 1", ui.harness.awaitTrue {
                ui.harness.hasText(context.getString(R.string.dev_storage_remove_selected_confirm, 1))
            })
            // Dialog is already open for the remaining 1 item; change permissions again while it is open.
            val nowBareBeta = cookie("betaCookie", removable = false)
            state.cookies = CookieResult(listOf(bare, refreshedBareAlpha, nowBareBeta), richAttributes = true,
                url = ui.url, documentId = session.documentId)
            ui.settle()

            // Seed a cookie directly; confirm deletion with zero removable targets submits nothing.
            CookieManager.getInstance().setCookie(ui.url, "survivor=1; Domain=example.test; Path=/")
            ui.clickLabel(context.getString(R.string.ui_remove), last = true)
            assertTrue("dialog closes after confirm", ui.harness.awaitTrue {
                ui.harness.nodes().none { n ->
                    n.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == context.getString(R.string.action_cancel) } == true
                }
            })
            assertTrue(CookieManager.getInstance().getCookie(ui.url).orEmpty().contains("survivor=1"))
        } finally {
            ui.close(); session.close(); page.destroy()
            CookieManager.getInstance().removeAllCookies(null)
        }
    }

    @Test fun confirmedBatchDeleteRemovesOnlySelectedRemovableCookies() {
        CookieManager.getInstance().removeAllCookies(null)
        val bare = cookie("bareCookie", removable = false)
        val c1 = cookie("alphaCookie")
        val c2 = cookie("betaCookie")
        val (session, state, page) = newSessionAndState(listOf(bare, c1, c2))
        val url = "https://example.test/page"
        for (item in listOf(c1, c2)) {
            CookieManager.getInstance().setCookie(url, "${item.name}=${item.value}; Domain=example.test; Path=/")
        }
        val before = CookieManager.getInstance().getCookie(url).orEmpty()
        assertTrue(before.contains("alphaCookie=") && before.contains("betaCookie="))
        val ui = Ui(session, state)
        try {
            ui.longClickRow("alphaCookie")
            assertTrue(ui.isSelecting())
            // Only alpha is selected; beta and the non-removable bare row stay untouched.
            assertEquals(ToggleableState.Off, ui.selectionState("betaCookie"))
            val removeLabel = RuntimeEnvironment.getApplication().getString(R.string.ui_remove)
            ui.clickLabel(removeLabel)
            assertTrue(ui.harness.awaitTrue { ui.harness.nodes().any { n ->
                n.config.getOrNull(SemanticsProperties.Text)?.any {
                    it.text == RuntimeEnvironment.getApplication().getString(R.string.dev_storage_remove_selected_confirm, 1)
                } == true
            } })
            ui.clickLabel(removeLabel, last = true)
            val removed = ui.harness.awaitTrue {
                val remaining = CookieManager.getInstance().getCookie(ui.url).orEmpty()
                !remaining.contains("alphaCookie=value-alphaCookie")
            }
            assertTrue("selected alpha should be removed: " + CookieManager.getInstance().getCookie(ui.url), removed)
            val remaining = CookieManager.getInstance().getCookie(ui.url).orEmpty()
            assertTrue("unselected beta must keep its value: $remaining", remaining.contains("betaCookie=value-betaCookie"))
        } finally {
            ui.close(); session.close(); page.destroy()
            CookieManager.getInstance().removeAllCookies(null)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        }
    }
}
