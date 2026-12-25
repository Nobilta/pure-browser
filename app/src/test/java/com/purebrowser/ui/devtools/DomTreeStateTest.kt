package com.purebrowser.ui.devtools

import android.app.Application
import android.webkit.ValueCallback
import android.webkit.WebView
import com.purebrowser.devtools.DevToolsSession
import com.purebrowser.devtools.DomPathEntry
import com.purebrowser.devtools.DomSearchResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DomTreeStateTest {
    @Test fun movingALiveNodeBetweenLoadedBranchesDoesNotDuplicateListKeys() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            var moved = false
            fun node(id: String, count: Int = 0) = JSONObject().put("id", id)
                .put("kind", "element").put("name", "div").put("childCount", count)
            val fixture = object : WebView(RuntimeEnvironment.getApplication()) {
                override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
                    val response = if (script.contains("a.domRoot(")) {
                        JSONObject().put("root", node("root", 2))
                    } else if (script.contains("a.reset()")) {
                        JSONObject()
                    } else {
                        val parent = Regex("a.domChildren\\(\"([^\"]+)\",").find(script)!!.groupValues[1]
                        val children = when (parent) {
                            "root" -> listOf(node("left", if (moved) 0 else 1), node("right", if (moved) 2 else 1))
                            "left" -> if (moved) emptyList() else listOf(node("moving"))
                            else -> if (moved) listOf(node("fixed"), node("moving")) else listOf(node("fixed"))
                        }
                        JSONObject().put("nodes", JSONArray(children)).put("start", 0).put("total", children.size)
                    }
                    resultCallback?.onReceiveValue(JSONObject.quote(response.toString()))
                }
            }
            val session = DevToolsSession(fixture)
            mapOf("enabled" to true, "namespace" to "__fixture", "documentId" to 1L).forEach { (name, value) ->
                DevToolsSession::class.java.getDeclaredField(name).apply { isAccessible = true }.set(session, value)
            }
            val state = DomTreeState(session)
            runBlocking {
                state.load()
                state.toggle(state.rows.first { it.node?.id == "left" }.node!!)
                moved = true
                state.toggle(state.rows.first { it.node?.id == "right" }.node!!)
                val keys = state.rows.map { it.node?.id ?: "more-${it.moreParent}" }
                assertEquals(keys.distinct(), keys)
                assertEquals(DomNotice.STALE, state.notice)
                state.refresh()
                state.toggle(state.rows.first { it.node?.id == "right" }.node!!)
                assertEquals(listOf("root", "left", "right", "fixed", "moving"), state.rows.map { it.node?.id })
                assertEquals(DomNotice.NONE, state.notice)
            }
        } finally { Dispatchers.resetMain() }
    }

    private class Fixture : WebView(RuntimeEnvironment.getApplication()) {
        var fixtureChildCount = 220
        val offsets = mutableListOf<Int>()
        var attributeValue = "before"
        var textValue = "\n "
        var suspendChildren = false
        val childRequested = CompletableDeferred<Unit>()
        override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
            val response = if (script.contains("a.domRoot(")) {
                JSONObject().put("root", JSONObject().put("id", "root").put("kind", "element")
                    .put("name", "html").put("childCount", fixtureChildCount)
                    .put("attributes", JSONArray().put(JSONObject().put("name", "lang").put("value", attributeValue))))
            } else {
                val start = Regex("a.domChildren\\(\"root\",(\\d+),").find(script)!!.groupValues[1].toInt()
                offsets += start
                if (suspendChildren) {
                    childRequested.complete(Unit)
                    return
                }
                val nodes = JSONArray()
                for (i in start until minOf(start + 100, fixtureChildCount)) nodes.put(JSONObject()
                    .put("id", "child-$i").put("kind", if (i % 2 == 0) "text" else "element")
                    .put("name", if (i % 2 == 0) "" else "p").put("text", textValue)
                    .put("attributes", JSONArray().put(JSONObject().put("name", "title").put("value", attributeValue)))
                    .put("formattingWhitespace", i % 2 == 0 && textValue.isBlank()))
                JSONObject().put("nodes", nodes).put("start", start).put("total", fixtureChildCount)
            }
            resultCallback?.onReceiveValue(JSONObject.quote(response.toString()))
        }
    }

    @Test fun largeLoadedTreeKeepsOrderAndPagingWhenWhitespaceChanges() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val fixture = Fixture().apply { fixtureChildCount = 5_000 }
            val session = DevToolsSession(fixture)
            mapOf("enabled" to true, "namespace" to "__fixture", "documentId" to 1L).forEach { (name, value) ->
                DevToolsSession::class.java.getDeclaredField(name).apply { isAccessible = true }.set(session, value)
            }
            val state = DomTreeState(session)
            runBlocking {
                state.load()
                repeat(49) { state.loadMore("root") }
            }
            state.setWhitespaceVisible(true)
            state.setWhitespaceVisible(false)
            assertEquals((0 until 50).map { it * 100 }, fixture.offsets)
            assertEquals((1 until 5_000 step 2).map { "child-$it" }, state.rows.drop(1).map { it.node!!.id })
            state.setWhitespaceVisible(true)
            assertEquals((0 until 5_000).map { "child-$it" }, state.rows.drop(1).map { it.node!!.id })
            assertTrue(state.rows.none { it.moreParent != null })
        } finally { Dispatchers.resetMain() }
    }

    @Test fun sourceScrollingKeepsLoadedTextOnCancellationAndRejectsStaleChunks() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            var suspendPage = false
            var sourceId = 1
            var requested = CompletableDeferred<Unit>()
            var resumePage: (() -> Unit)? = null
            val fixture = object : WebView(RuntimeEnvironment.getApplication()) {
                override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
                    val json = if (script.contains("a.sourceInfo(")) {
                        JSONObject().put("totalChars", 30).put("totalLines", 1).put("sourceId", sourceId)
                    } else {
                        val offset = Regex("a.sourcePage\\((\\d+),").find(script)!!.groupValues[1].toInt()
                        JSONObject().put("offset", offset).put("end", offset + 10)
                            .put("text", ('a' + offset / 10).toString().repeat(10)).put("continued", offset > 0)
                            .put("totalChars", 30).put("totalLines", 1).put("sourceId", sourceId)
                            .put("next", if (offset < 20) offset + 10 else JSONObject.NULL)
                    }
                    val deliver = { resultCallback?.onReceiveValue(JSONObject.quote(json.toString())); Unit }
                    if (suspendPage && script.contains("a.sourcePage(")) {
                        resumePage = deliver
                        requested.complete(Unit)
                    } else deliver()
                }
            }
            val session = DevToolsSession(fixture)
            mapOf("enabled" to true, "namespace" to "__fixture", "documentId" to 1L).forEach { (name, value) ->
                DevToolsSession::class.java.getDeclaredField(name).apply { isAccessible = true }.set(session, value)
            }
            val state = SourceViewerState(session)
            fun text() = state.blocks.joinToString("") { it.text }
            runBlocking {
                state.loadIfNeeded()
                assertEquals("a".repeat(10), text())
                suspendPage = true
                val next = launch { state.loadMore() }
                requested.await()
                next.cancelAndJoin()
                assertFalse(state.loading)
                assertEquals(10, state.nextOffset)
                assertEquals("a".repeat(10), text())
                suspendPage = false
                state.loadMore()
                assertEquals("a".repeat(10) + "b".repeat(10), text())
                assertTrue(state.blocks.last().continuation)

                // A cache change must not append a chunk from a different DOM snapshot.
                sourceId++
                state.loadMore()
                assertTrue(state.error)
                assertEquals(20, state.nextOffset)
                assertEquals("a".repeat(10) + "b".repeat(10), text())
                sourceId--
                state.loadMore()
                assertFalse(state.error)
                assertNull(state.nextOffset)
                assertEquals("a".repeat(10) + "b".repeat(10) + "c".repeat(10), text())
                state.loadIfNeeded()
                assertEquals(30, text().length)

                state.reset()
                state.loadIfNeeded()
                suspendPage = true
                requested = CompletableDeferred()
                val stale = launch { state.loadMore() }
                requested.await()
                state.reset()
                suspendPage = false
                state.loadIfNeeded()
                resumePage!!()
                stale.join()
                assertEquals("a".repeat(10), text())
                assertEquals(10, state.nextOffset)
            }
        } finally { Dispatchers.resetMain() }
    }

    private class SourceFixture : WebView(RuntimeEnvironment.getApplication()) {
        var sourceId = 1
        override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
            val response = if (script.contains("a.sourceInfo(")) {
                JSONObject().put("totalChars", 8).put("totalLines", 1).put("sourceId", sourceId)
                    .put("url", "https://example.com/source-$sourceId")
            } else {
                val offset = Regex("a.sourcePage\\((\\d+),").find(script)!!.groupValues[1].toInt()
                JSONObject().put("offset", offset).put("end", offset + 4)
                    .put("text", if (sourceId == 1) "page" else "other")
                    .put("totalChars", 8).put("totalLines", 1).put("sourceId", sourceId)
                    .put("next", if (offset == 0) 4 else JSONObject.NULL)
            }
            resultCallback?.onReceiveValue(JSONObject.quote(response.toString()))
        }
    }

    @Test fun sourceExportKeepsThePickerTargetAndDoesNotOpenAFileAfterItChanges() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val context = RuntimeEnvironment.getApplication()
            for (change in listOf("none", "document", "source", "session")) {
                val fixture = SourceFixture()
                val session = DevToolsSession(fixture)
                mapOf("enabled" to true, "namespace" to "__fixture", "documentId" to 1L).forEach { (name, value) ->
                    DevToolsSession::class.java.getDeclaredField(name).apply { isAccessible = true }.set(session, value)
                }
                val file = java.io.File.createTempFile("source-export", ".html", context.cacheDir).apply { writeText("keep existing file") }
                val provider = object : android.content.ContentProvider() {
                    var opens = 0
                    override fun onCreate() = true
                    override fun openFile(uri: android.net.Uri, mode: String): android.os.ParcelFileDescriptor {
                        opens++
                        return android.os.ParcelFileDescriptor.open(file,
                            android.os.ParcelFileDescriptor.MODE_WRITE_ONLY or android.os.ParcelFileDescriptor.MODE_TRUNCATE)
                    }
                    override fun getType(uri: android.net.Uri) = "text/html"
                    override fun query(uri: android.net.Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?) = null
                    override fun insert(uri: android.net.Uri, values: android.content.ContentValues?): android.net.Uri? = null
                    override fun update(uri: android.net.Uri, values: android.content.ContentValues?, selection: String?, args: Array<out String>?) = 0
                    override fun delete(uri: android.net.Uri, selection: String?, args: Array<out String>?) = 0
                }
                val authority = "source-export.test"
                provider.attachInfo(context, android.content.pm.ProviderInfo().apply { this.authority = authority })
                org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(authority, provider)
                var state = SourceViewerState(session)
                var otherSession: DevToolsSession? = null
                var otherFixture: SourceFixture? = null
                try {
                    runBlocking {
                        state.loadIfNeeded()
                        val target = requireNotNull(state.exportTarget())
                        // Simulate a page/cache change while the system CreateDocument picker is open.
                        if (change == "session") {
                            val other = SourceFixture().also { otherFixture = it }
                            val replacement = DevToolsSession(other).also { otherSession = it }
                            mapOf("enabled" to true, "namespace" to "__fixture", "documentId" to 1L).forEach { (name, value) ->
                                DevToolsSession::class.java.getDeclaredField(name).apply { isAccessible = true }.set(replacement, value)
                            }
                            state = SourceViewerState(replacement)
                            state.loadIfNeeded()
                        } else if (change != "none") {
                            fixture.sourceId++
                            if (change == "document") session.onDocumentStarted("https://example.com/other")
                            state.reset(); state.loadIfNeeded()
                        }
                        val ok = state.export(context, android.net.Uri.parse("content://$authority/export"), target)
                        assertEquals(change, change == "none", ok)
                    }
                    assertEquals(change, if (change == "none") 1 else 0, provider.opens)
                    if (change == "none") {
                        assertTrue(file.readText().contains("URL: https://example.com/source-1"))
                        assertTrue(file.readText().endsWith("pagepage"))
                    } else assertEquals("keep existing file", file.readText())
                    assertFalse(state.exporting)
                } finally {
                    otherSession?.close(); otherFixture?.destroy()
                    session.close(); fixture.destroy(); file.delete()
                }
            }
        } finally { Dispatchers.resetMain() }
    }

    @Test fun sourceExportStreamingUsesTheOriginalDocumentAndSourceIdentity() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            for (changeDocument in listOf(false, true)) {
                val fixture = SourceFixture()
                val session = DevToolsSession(fixture)
                mapOf("enabled" to true, "namespace" to "__fixture", "documentId" to 1L).forEach { (name, value) ->
                    DevToolsSession::class.java.getDeclaredField(name).apply { isAccessible = true }.set(session, value)
                }
                try {
                    runBlocking {
                        val text = StringBuilder()
                        assertFalse(session.source.forEachPage(1L, 1) { page ->
                            text.append(page.text)
                            if (changeDocument) session.onDocumentStarted("https://example.com/other")
                            fixture.sourceId++
                        })
                        assertEquals("page", text.toString())
                    }
                } finally { session.close(); fixture.destroy() }
            }
        } finally { Dispatchers.resetMain() }
    }

    @Test fun cancelledInitialChildrenLoadCanBeOpenedAgain() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val fixture = Fixture().apply { suspendChildren = true }
            val session = DevToolsSession(fixture)
            mapOf("enabled" to true, "namespace" to "__fixture", "documentId" to 1L).forEach { (name, value) ->
                DevToolsSession::class.java.getDeclaredField(name).apply { isAccessible = true }.set(session, value)
            }
            val state = DomTreeState(session)
            runBlocking {
                val opening = launch { state.load() }
                fixture.childRequested.await()
                opening.cancelAndJoin()
                assertFalse(state.loading)
                fixture.suspendChildren = false
                state.load()
                assertEquals("root", state.rows.first().node?.id)
                assertEquals(50, state.rows.count { it.node?.id?.startsWith("child-") == true })
            }
        } finally { Dispatchers.resetMain() }
    }

    @Test fun editingSelectedTextToWhitespaceClearsTheHiddenSelection() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val fixture = Fixture().apply { textValue = "visible text" }
            val session = DevToolsSession(fixture)
            mapOf("enabled" to true, "namespace" to "__fixture", "documentId" to 1L).forEach { (name, value) ->
                DevToolsSession::class.java.getDeclaredField(name).apply { isAccessible = true }.set(session, value)
            }
            val state = DomTreeState(session)
            runBlocking {
                state.load()
                state.select(state.rows.first { it.node?.id == "child-0" }.node!!)
                val siblings = state.rows.filter { it.node?.id != "child-0" }
                fixture.textValue = "\n "
                state.refreshEditedNode("child-0")
                assertNull(state.selectedId)
                assertEquals("", state.selectedName)
                assertEquals(siblings, state.rows.toList())
                state.setWhitespaceVisible(true)
                assertEquals("\n ", state.rows.first { it.node?.id == "child-0" }.node!!.text)
            }
        } finally { Dispatchers.resetMain() }
    }

    @Test fun hiddenRowsDoNotChangeLoadMoreOrSearchOffsetsAndTogglingPreservesNodes() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val fixture = Fixture()
            val session = DevToolsSession(fixture)
            mapOf("enabled" to true, "namespace" to "__fixture", "documentId" to 1L).forEach { (name, value) ->
                DevToolsSession::class.java.getDeclaredField(name).apply { isAccessible = true }.set(session, value)
            }
            val state = DomTreeState(session)
            runBlocking {
                state.load()
                assertEquals(50, state.rows.count { it.node?.id?.startsWith("child-") == true })
                assertEquals(100, state.rows.last().loaded)
                state.loadMore("root")
                assertEquals(listOf(0, 100), fixture.offsets)
                val index = state.reveal(DomSearchResult("child-211", "p", "", "selector",
                    listOf(DomPathEntry("root", 0), DomPathEntry("child-211", 211))))!!
                assertEquals("child-211", state.rows[index].node?.id)
                assertEquals(listOf(0, 100, 200), fixture.offsets)
                // Reentering Elements must keep the loaded branch and selection.
                val rowsBeforeReentry = state.rows.toList()
                val revisionBeforeReentry = state.revision
                state.load()
                assertEquals(rowsBeforeReentry, state.rows.toList())
                assertEquals("child-211", state.selectedId)
                assertEquals(revisionBeforeReentry, state.revision)
                assertEquals(listOf(0, 100, 200), fixture.offsets)
                fixture.attributeValue = "after"
                state.refreshEditedNode("child-211")
                assertEquals("after", state.rows.first { it.node?.id == "child-211" }.node!!.attributes.single().value)
                assertEquals("child-211", state.selectedId)
                assertEquals(110, state.rows.count { it.node?.id?.startsWith("child-") == true })
                assertEquals(listOf(0, 100, 200, 211), fixture.offsets)
                state.refreshEditedNode("root")
                assertEquals("after", state.root!!.attributes.single().value)
                assertEquals("after", state.rows.first().node!!.attributes.single().value)
                assertEquals("child-211", state.selectedId)
                assertEquals(110, state.rows.count { it.node?.id?.startsWith("child-") == true })
            }
            state.setWhitespaceVisible(true)
            assertEquals(221, state.rows.size)
            val blank = state.rows.first { it.node?.id == "child-0" }.node!!
            state.select(blank)
            state.setWhitespaceVisible(false)
            assertNull(state.selectedId)
            assertEquals(111, state.rows.size)
            state.setWhitespaceVisible(true)
            assertEquals(blank.id, state.rows[1].node?.id)
            assertEquals(listOf(0, 100, 200, 211), fixture.offsets)
        } finally { Dispatchers.resetMain() }
    }
}
