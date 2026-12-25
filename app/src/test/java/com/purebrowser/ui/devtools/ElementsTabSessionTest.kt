package com.purebrowser.ui.devtools

import android.app.Application
import android.os.Looper
import android.webkit.ValueCallback
import android.webkit.WebView
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.purebrowser.R
import com.purebrowser.devtools.DevToolsSession
import com.purebrowser.devtools.EnhancedCaptureState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w640dp-h1000dp-mdpi")
class ElementsTabSessionTest {
    private class DomFixture(val tag: String) : WebView(RuntimeEnvironment.getApplication()) {
        var holdRoot = false
        private var pendingRoot: ValueCallback<String>? = null
        private val sourceText = "<b>src-$tag</b>"
        private val rootBody: JSONObject
            get() = JSONObject().put("root", node("root-$tag", "tag-$tag", 1))

        private fun node(id: String, name: String, children: Int) = JSONObject()
            .put("id", id).put("kind", "element").put("name", name).put("childCount", children)

        override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
            val payload: JSONObject = when {
                script.contains("a.domRoot(") -> {
                    if (holdRoot) {
                        pendingRoot = resultCallback
                        return
                    }
                    rootBody
                }
                script.contains("a.domChildren(") -> {
                    val nodes = org.json.JSONArray().put(node("child-$tag", "item-$tag", 0))
                    JSONObject().put("nodes", nodes).put("start", 0).put("total", 1)
                }
                script.contains("a.domDetails(") -> {
                    JSONObject().put("nodeId", "child-$tag").put("doc", "doc-$tag").put("kind", "element")
                        .put("attributes", org.json.JSONArray()).put("styles", org.json.JSONArray())
                        .put("computed", org.json.JSONArray()).put("box", "0,0,10,10")
                        .put("supportsInlineStyle", true)
                }
                script.contains("a.sourceInfo(") -> JSONObject().put("totalChars", sourceText.length).put("totalLines", 1)
                    .put("sourceId", 7).put("url", "https://example.test/$tag")
                script.contains("a.sourcePage(") -> JSONObject().put("offset", 0).put("end", sourceText.length)
                    .put("text", sourceText).put("startLine", 0).put("endLine", 1)
                    .put("totalChars", sourceText.length).put("totalLines", 1)
                    .put("next", JSONObject.NULL).put("continued", false).put("sourceId", 7)
                else -> JSONObject()
            }
            resultCallback?.onReceiveValue(JSONObject.quote(payload.toString()))
        }

        fun deliverHeldRoot() {
            val callback = pendingRoot ?: return
            pendingRoot = null
            callback.onReceiveValue(JSONObject.quote(rootBody.toString()))
        }

        fun hasHeldRoot(): Boolean = pendingRoot != null
    }

    private fun sessionFor(fixture: DomFixture): DevToolsSession = DevToolsSession(fixture).also { session ->
        mapOf("enabled" to true, "namespace" to "__fixture", "documentId" to 1L).forEach { (name, value) ->
            DevToolsSession::class.java.getDeclaredField(name).apply { isAccessible = true }.set(session, value)
        }
    }

    @Test fun sameDocumentIdAcrossSessionsLoadsCorrectPageAndResetsDetailOnSwitch() {
        val context = RuntimeEnvironment.getApplication()
        val fixtureA = DomFixture("alpha")
        val fixtureB = DomFixture("beta")
        val sessionA = sessionFor(fixtureA)
        val sessionB = sessionFor(fixtureB)
        val harness = DevtoolsComposeHarness(width = 640, height = 1000)
        val current = mutableStateOf<DevToolsSession>(sessionA)
        val capture = EnhancedCaptureState(supported = true, enabled = true, ready = true, documentId = 1L)
        var latestDom: DomTreeState? = null
        var latestSource: SourceViewerState? = null

        fun clickText(label: String) {
            val target = harness.nodes().first { node ->
                node.config.contains(SemanticsActions.OnClick) && harness.subtreeText(node).contains(label)
            }
            assertTrue(target.config[SemanticsActions.OnClick].action!!.invoke())
            harness.frame()
        }

        try {
            harness.setContent {
                val session = current.value
                val dom = androidx.compose.runtime.remember(session) { DomTreeState(session) }
                val source = androidx.compose.runtime.remember(session) { SourceViewerState(session) }
                latestDom = dom
                latestSource = source
                androidx.compose.runtime.CompositionLocalProvider(LocalDevToolsFeedback provides {}) {
                    ElementsTab(
                        session = session,
                        capture = capture,
                        domState = dom,
                        sourceState = source,
                        onInspectNode = {},
                        header = {},
                    )
                }
            }

            assertTrue("A DOM should load, notice=${latestDom?.notice}",
                harness.awaitTrue { latestDom?.root != null && latestDom?.rows?.any { it.node?.id == "child-alpha" } == true })
            // Publishing DOM rows can precede the frame that exposes them to accessibility.
            var visible = ""
            val rendered = harness.awaitTrue {
                visible = harness.nodes().firstOrNull()?.let(harness::subtreeText).orEmpty()
                "<tag-alpha" in visible && "<item-alpha" in visible
            }
            assertTrue("A DOM rows should be visible, found $visible", rendered)

            // Open detail and select a node on A.
            clickText("<item-alpha")
            assertEquals("item-alpha", latestDom?.selectedName)
            val detailTitle = context.getString(R.string.dev_dom_details)
            assertTrue("detail view for A is open", harness.awaitTrue { harness.hasText(detailTitle) })

            // Switch to B which also has documentId == 1 while composition stays mounted.
            current.value = sessionB
            val bLoaded = harness.awaitTrue {
                latestDom?.root?.id == "root-beta" && latestDom?.rows?.any { it.node?.id == "child-beta" } == true
            }
            assertTrue("B DOM should load first time: root=${latestDom?.root?.id}", bLoaded)
            assertTrue("B shows its own child rows", latestDom?.rows?.none { it.node?.id?.contains("alpha") == true } == true)
            assertFalse("B must not keep A's detail page open", harness.hasText(detailTitle))

            // Same-page switch back to A reloads A's DOM from A's session, not B's cache.
            current.value = sessionA
            assertTrue("A DOM should reload on switch back", harness.awaitTrue {
                latestDom?.root?.id == "root-alpha" && latestDom?.rows?.any { it.node?.id == "child-alpha" } == true
            })
            assertTrue(latestDom?.rows?.none { it.node?.id?.contains("beta") == true } == true)

            // Switch DOM -> Source -> DOM on the same page uses A's source session.
            clickText(context.getString(R.string.dev_elements_source))
            assertTrue("A source should load", harness.awaitTrue {
                latestSource?.blocks?.joinToString("") { it.text } == "<b>src-alpha</b>"
            })
            clickText(context.getString(R.string.dev_elements_dom))
            assertTrue(harness.awaitTrue { latestDom?.rows?.any { it.node?.id == "child-alpha" } == true })
        } finally {
            harness.close()
            sessionA.close(); sessionB.close()
            fixtureA.destroy(); fixtureB.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun lateDomResultAfterNavigationIsDiscardedAndSubsequentLoadSucceeds() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val fixture = DomFixture("held").apply { holdRoot = true }
            val session = sessionFor(fixture)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val state = DomTreeState(session)
                val first = scope.launch { state.load() }
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(fixture.hasHeldRoot())
                session.onDocumentStarted("https://example.test/other")
                fixture.holdRoot = false
                fixture.deliverHeldRoot()
                runBlocking { first.join() }
                assertNull(state.root)
                assertFalse(state.loading)

                runBlocking { state.load() }
                assertNotNull(state.root)
                assertEquals(2L, session.documentId)
                assertTrue(state.rows.any { it.node?.id == "child-held" })
            } finally {
                scope.cancel()
                session.close()
                fixture.destroy()
            }
        } finally { Dispatchers.resetMain() }
    }
}
