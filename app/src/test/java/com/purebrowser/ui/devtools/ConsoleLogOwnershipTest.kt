package com.purebrowser.ui.devtools

import android.app.Application
import android.os.Looper
import android.webkit.WebView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.purebrowser.R
import com.purebrowser.core.ConsoleLogLevel
import com.purebrowser.core.ConsoleLogStore
import com.purebrowser.devtools.DevToolsController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w640dp-h1000dp-mdpi")
class ConsoleLogOwnershipTest {
    @Test fun buffersAreBoundedPerWebViewAndClearReleaseAndModeSwitchAreScoped() {
        val logs = ConsoleLogStore(maxEntries = 5)
        val webA = Any()
        val webB = Any()
        logs.setVisible(webA, true)
        logs.add(webA, ConsoleLogLevel.LOG, "a-old", "a.js", 1)
        logs.add(webB, ConsoleLogLevel.LOG, "b-secret", "b.js", 2)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150))
        assertEquals(listOf("a-old"), logs.entriesFor(webA).value.map { it.message })
        assertTrue(logs.entriesFor(webB).value.isEmpty())

        logs.setVisible(webB, true)
        assertEquals(listOf("b-secret"), logs.entriesFor(webB).value.map { it.message })
        assertEquals(listOf("a-old"), logs.entriesFor(webA).value.map { it.message })

        repeat(10) { logs.add(webA, ConsoleLogLevel.INFO, "a-$it", null, 0) }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150))
        assertEquals((5 until 10).map { "a-$it" }, logs.entriesFor(webA).value.map { it.message })
        assertTrue(logs.snapshot(webA).size <= 5)

        // A manual clear only clears A; B's parked buffer stays for B.
        logs.clear(webA)
        assertTrue(logs.entriesFor(webA).value.isEmpty())
        assertEquals(listOf("b-secret"), logs.entriesFor(webB).value.map { it.message })

        // Closing B releases only B; a fresh entry for B starts empty.
        logs.add(webA, ConsoleLogLevel.LOG, "a-after", null, 0)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150))
        logs.release(webB)
        assertTrue(logs.entriesFor(webB).value.isEmpty())
        assertEquals(listOf("a-after"), logs.entriesFor(webA).value.map { it.message })

        // Mode switch clears every owner, including private output.
        logs.add("private", ConsoleLogLevel.LOG, "incognito-line", null, 0)
        logs.clear()
        assertTrue(logs.entriesFor(webA).value.isEmpty())
        assertTrue(logs.entriesFor("private").value.isEmpty())
    }

    @Test fun commandResultsSurviveHashAndPushStateButNotCrossDocumentAndCallbackStaysWithDocument() {
        val context = RuntimeEnvironment.getApplication()
        val harness = DevtoolsComposeHarness(width = 640, height = 1000)
        val manual = mutableMapOf<String, (String?) -> Unit>()
        val page = object : WebView(context) {
            override fun evaluateJavascript(script: String, resultCallback: android.webkit.ValueCallback<String>?) {
                if (script.startsWith("slow")) {
                    manual[script] = { value -> resultCallback?.onReceiveValue(value) }
                } else {
                    resultCallback?.onReceiveValue("\"out-$script\"")
                }
            }
        }
        val devTools = DevToolsController()
        val session = devTools.attach(page)
        session.onDocumentStarted("https://example.test/a")
        val pageUrl = androidx.compose.runtime.mutableStateOf("https://example.test/a")

        fun runCommand(script: String) {
            harness.frame()
            val label = context.getString(R.string.ui_enter_a_javascript_command)
            val field = harness.nodes().first { node ->
                node.config.contains(SemanticsActions.SetText) && generateSequence(node) { it.parent }.any { p ->
                    p.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
                }
            }
            assertTrue(field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(script)))
            harness.frame()
            val run = harness.findClickable(context.getString(R.string.ui_run))
            assertTrue(run.config[SemanticsActions.OnClick].action!!.invoke())
            harness.frame()
        }

        try {
            harness.setContent {
                DeveloperTools(
                    webView = page,
                    devTools = devTools,
                    consoleEntries = emptyList(),
                    onClearConsole = {},
                    onReloadPage = {},
                    onInspectNode = {},
                    pageUrl = pageUrl.value,
                    onConsoleVisibility = {},
                    filterExplanation = {},
                    onDismiss = {},
                    onFeedback = {},
                )
            }
            harness.frame()

            runCommand("one")
            assertTrue(harness.awaitTrue { harness.hasText("out-one") })

            // Hash-only address changes keep the document and must not clear its command results.
            pageUrl.value = "https://example.test/a#changed"
            harness.frame()
            assertTrue(harness.hasText("out-one"))

            runCommand("pushCmd")
            assertTrue(harness.awaitTrue { harness.hasText("out-pushCmd") })
            pageUrl.value = "https://example.test/pushed"
            harness.frame()
            assertTrue(harness.hasText("out-one"))
            assertTrue(harness.hasText("out-pushCmd"))

            // A pending command finishing after another hash edit still belongs to this document.
            runCommand("slowHash")
            assertTrue("slow command should reach WebView: " + manual.keys, harness.awaitTrue { manual.containsKey("slowHash") })
            pageUrl.value = "https://example.test/pushed#next"
            harness.frame()
            manual.remove("slowHash")!!.invoke("\"slow-hash-done\"")
            assertTrue(harness.awaitTrue { harness.hasText("slow-hash-done") })

            // Real navigation changes capture.documentId: previous results reset and late callbacks drop.
            runCommand("slowNav")
            assertTrue(harness.awaitTrue { manual.containsKey("slowNav") })
            session.onDocumentStarted("https://example.test/next")
            harness.frame()
            manual.remove("slowNav")!!.invoke("\"stale-nav-result\"")
            repeat(5) { harness.frame() }
            assertFalse(harness.hasText("stale-nav-result"))
            assertFalse(harness.hasText("out-one"))
        } finally {
            harness.close()
            session.close()
            devTools.close()
            page.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
