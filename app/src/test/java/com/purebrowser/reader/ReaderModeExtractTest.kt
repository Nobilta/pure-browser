package com.purebrowser.reader

import android.app.Application
import android.content.Context
import android.webkit.ValueCallback
import android.webkit.WebView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReaderModeExtractTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before fun setUp() { Dispatchers.setMain(StandardTestDispatcher()) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private open class FakeReaderPage(
        context: Context,
        var currentUrl: String? = "https://example.com/a",
    ) : WebView(context) {
        val callbacks = ArrayDeque<ValueCallback<String>?>()
        var evalCalls = 0
        var throwOnEval = false
        var dropCallbacks = false

        var afterNextUrlRead: (() -> Unit)? = null

        override fun getUrl(): String? = currentUrl.also {
            val action = afterNextUrlRead
            afterNextUrlRead = null
            action?.invoke()
        }

        override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
            evalCalls++
            if (throwOnEval) throw IllegalStateException("WebView is gone")
            if (!dropCallbacks) callbacks.addLast(resultCallback)
        }
    }

    private fun articleJson(title: String, paragraph: String = "Paragraph body for $title"): String = JSONObject()
        .put("title", title)
        .put("language", "en")
        .put("content", "<p>$paragraph</p>")
        .put("byline", "")
        .put("siteName", "")
        .put("paragraphs", JSONArray().put(paragraph))
        .toString()

    /** Pump short virtual-time slices without jumping onto ReaderMode's 12s JS timeout. */
    private fun TestScope.pumpUntil(condition: () -> Boolean) {
        var iterations = 0
        while (!condition() && iterations++ < 400) {
            testScheduler.advanceTimeBy(20)
            testScheduler.runCurrent()
            Thread.sleep(5)
        }
        testScheduler.runCurrent()
        assertTrue("Timed out waiting for expected extraction state", condition())
    }

    private fun TestScope.pumpBriefly() {
        repeat(10) {
            testScheduler.advanceTimeBy(20)
            testScheduler.runCurrent()
        }
    }

    private fun deliverNext(page: FakeReaderPage, payload: String) {
        val callback = page.callbacks.removeFirst()
        callback?.onReceiveValue(payload)
    }

    // Change the page just after the URL snapshot preceding IO or parsing. A runCurrent()
    // after delivering JS can already drain the result posted by Dispatchers.Default.
    private fun TestScope.changeAtStage(page: FakeReaderPage, stage: String, change: () -> Unit) {
        if (stage != "script") pumpUntil { page.callbacks.isNotEmpty() }
        when (stage) {
            "script", "parse" -> page.afterNextUrlRead = change
            "js" -> change()
            else -> error("Unknown extraction stage $stage")
        }
    }

    /**
     * Mirrors MainActivity's openReaderSpeech / toggleReaderMode currency guards and feedback,
     * with an optional isCurrent hook wired to ReaderMode.extract.
     */
    private class EntryHarness(val scope: TestScope) {
        var currentView: WebView? = null
        var tabId: String? = "A"
        var readerRequest = 0L
        var speechRequest = 0L
        val toasts = mutableListOf<String>()
        val readerOpened = mutableListOf<String>()
        val speechPrepared = mutableListOf<String>()
        val rawResults = mutableListOf<ReaderDocument?>()

        fun openReader(useIsCurrent: Boolean) {
            val source = currentView ?: return
            val capturedTab = tabId ?: return
            val request = ++readerRequest
            val callback: (ReaderDocument?) -> Unit = { document ->
                rawResults += document
                if (request == readerRequest && currentView === source && tabId == capturedTab) {
                    if (document == null) toasts += "reader_unavailable" else readerOpened += document.title
                }
            }
            if (useIsCurrent) {
                ReaderMode.extract(source, scope, isCurrent = {
                    request == readerRequest && currentView === source && tabId == capturedTab
                }, result = callback)
            } else {
                ReaderMode.extract(source, scope, callback)
            }
        }

        fun openSpeech(useIsCurrent: Boolean) {
            val source = currentView ?: return
            val capturedTab = tabId ?: return
            val request = ++speechRequest
            val callback: (ReaderDocument?) -> Unit = { document ->
                rawResults += document
                if (request == speechRequest && currentView === source && tabId == capturedTab) {
                    if (document == null) toasts += "speech_no_text" else speechPrepared += document.title
                }
            }
            if (useIsCurrent) {
                ReaderMode.extract(source, scope, isCurrent = {
                    request == speechRequest && currentView === source && tabId == capturedTab
                }, result = callback)
            } else {
                ReaderMode.extract(source, scope, callback)
            }
        }

        fun endArticle() {
            speechRequest++
            readerRequest++
        }
    }

    private fun runEntry(
        flow: String,
        scope: TestScope,
        harness: EntryHarness,
        useIsCurrent: Boolean,
    ) {
        if (flow == "reader") harness.openReader(useIsCurrent) else harness.openSpeech(useIsCurrent)
    }

    @Test fun hashOnlyChangeCompletesAtEveryStageForReaderAndSpeech() = runTest {
        for (stage in listOf("script", "js", "parse")) for (flow in listOf("reader", "speech")) {
            val page = FakeReaderPage(context)
            val single = EntryHarness(this).apply { currentView = page }
            runEntry(flow, this, single, useIsCurrent = (stage != "script"))

            changeAtStage(page, stage) { page.currentUrl = "https://example.com/a#section-2" }
            pumpUntil { page.callbacks.isNotEmpty() }
            deliverNext(page, articleJson("Hash Article"))
            pumpUntil { single.rawResults.isNotEmpty() }

            assertEquals("$stage/$flow results", 1, single.rawResults.size)
            assertEquals("$stage/$flow title", "Hash Article", single.rawResults.single()?.title)
            assertEquals("$stage/$flow toasts", emptyList<String>(), single.toasts)
            if (flow == "reader") assertEquals(listOf("Hash Article"), single.readerOpened)
            else assertEquals(listOf("Hash Article"), single.speechPrepared)
            page.destroy()
        }
    }

    @Test fun pushStateChangeReextractsOnceOrReportsUnavailableAtEveryStage() = runTest {
        for (stage in listOf("script", "js", "parse")) for (flow in listOf("reader", "speech")) {
            // Case 1: pushState happens mid-extraction, second read sees stable /b content.
            run {
                val page = FakeReaderPage(context)
                val harness = EntryHarness(this).apply { currentView = page }
                runEntry(flow, this, harness, useIsCurrent = true)
                changeAtStage(page, stage) { page.currentUrl = "https://example.com/b" }
                pumpUntil { page.callbacks.isNotEmpty() }
                deliverNext(page, articleJson(if (stage == "script") "Page B" else "Stale A"))

                if (stage != "script") {
                    pumpUntil { page.evalCalls >= 2 && page.callbacks.isNotEmpty() }
                    assertTrue("$stage/$flow must not deliver pre-pushState content", harness.rawResults.isEmpty())
                    deliverNext(page, articleJson("Page B"))
                }
                pumpUntil { harness.rawResults.isNotEmpty() }
                assertEquals("$stage/$flow", listOf("Page B"), harness.rawResults.map { it?.title })
                assertTrue("$stage/$flow toasts", harness.toasts.isEmpty())
                page.destroy()
            }

            // Case 2: a second non-hash URL change arrives during the retry -> callback(null) terminal state.
            run {
                val page = FakeReaderPage(context)
                val harness = EntryHarness(this).apply { currentView = page }
                runEntry(flow, this, harness, useIsCurrent = true)
                changeAtStage(page, stage) { page.currentUrl = "https://example.com/b" }
                pumpUntil { page.callbacks.isNotEmpty() }
                if (stage != "script") {
                    deliverNext(page, articleJson("Stale A"))
                    pumpUntil { page.evalCalls >= 2 && page.callbacks.isNotEmpty() }
                }
                page.currentUrl = "https://example.com/c"
                deliverNext(page, articleJson("Page B"))
                pumpUntil { harness.rawResults.isNotEmpty() }
                assertEquals("$stage/$flow", 1, harness.rawResults.size)
                assertEquals("$stage/$flow", null, harness.rawResults.single())
                val expectedToast = if (flow == "reader") "reader_unavailable" else "speech_no_text"
                assertEquals("$stage/$flow feedback", listOf(expectedToast), harness.toasts)
                assertTrue(harness.readerOpened.isEmpty() && harness.speechPrepared.isEmpty())
                page.destroy()
            }
        }
    }

    @Test fun sameUrlReloadAndRealNavigationDropStaleRequests() = runTest {
        for (stage in listOf("script", "js", "parse")) for (flow in listOf("reader", "speech")) {
            val page = FakeReaderPage(context)
            val harness = EntryHarness(this).apply { currentView = page }
            runEntry(flow, this, harness, useIsCurrent = true)
            changeAtStage(page, stage) { ReaderMode.onPageStarted(page) }
            if (stage == "script") {
                pumpBriefly()
                assertEquals(0, page.evalCalls)
            } else {
                deliverNext(page, articleJson("Old Document Article"))
            }
            pumpBriefly()
            assertTrue("$stage/$flow reload must not surface old document", harness.rawResults.isEmpty())
            assertTrue(harness.readerOpened.isEmpty() && harness.speechPrepared.isEmpty())
            assertTrue(harness.toasts.isEmpty())

            // The next user action on the reloaded document still completes normally.
            runEntry(flow, this, harness, useIsCurrent = true)
            pumpUntil { page.callbacks.isNotEmpty() }
            deliverNext(page, articleJson("Reloaded Document Article"))
            pumpUntil { harness.rawResults.isNotEmpty() }
            assertEquals(listOf("Reloaded Document Article"), harness.rawResults.map { it?.title })
            page.destroy()
        }

        val page = FakeReaderPage(context)
        val results = mutableListOf<ReaderDocument?>()
        ReaderMode.extract(page, backgroundScope) { results += it }
        pumpUntil { page.callbacks.isNotEmpty() }
        ReaderMode.onPageStarted(page)
        page.currentUrl = "https://example.com/other"
        deliverNext(page, articleJson("Navigated Away"))
        pumpBriefly()
        assertTrue(results.isEmpty())
        page.destroy()
    }

    @Test fun repeatedClicksAndTabSwitchNeverShowOldArticles() = runTest {
        // Repeated clicks with caller request tokens: first request is dropped inside ReaderMode itself.
        val page = FakeReaderPage(context)
        val clicks = mutableListOf<ReaderDocument?>()
        var currentClick = 0L
        val firstToken = ++currentClick
        ReaderMode.extract(page, backgroundScope, isCurrent = { firstToken == currentClick }) { clicks += it }
        pumpUntil { page.callbacks.size == 1 }
        val secondToken = ++currentClick
        ReaderMode.extract(page, backgroundScope, isCurrent = { secondToken == currentClick }) { clicks += it }
        pumpUntil { page.callbacks.size == 2 }
        deliverNext(page, articleJson("First Click"))
        runCurrent()
        assertTrue(clicks.isEmpty())
        deliverNext(page, articleJson("Second Click"))
        pumpUntil { clicks.isNotEmpty() }
        assertEquals(listOf("Second Click"), clicks.map { it?.title })

        // Concurrent reader and speech requests on the same WebView are independent.
        var readerToken = 1L
        var speechToken = 1L
        val readerOut = mutableListOf<ReaderDocument?>()
        val speechOut = mutableListOf<ReaderDocument?>()
        ReaderMode.extract(page, backgroundScope, isCurrent = { readerToken == 1L }) { readerOut += it }
        pumpUntil { page.callbacks.size == 1 }
        ReaderMode.extract(page, backgroundScope, isCurrent = { speechToken == 1L }) { speechOut += it }
        pumpUntil { page.evalCalls == 4 }
        deliverNext(page, articleJson("Reader Copy"))
        deliverNext(page, articleJson("Speech Copy"))
        pumpUntil { readerOut.isNotEmpty() && speechOut.isNotEmpty() }
        assertEquals(listOf("Speech Copy"), speechOut.map { it?.title })
        assertEquals(listOf("Reader Copy"), readerOut.map { it?.title })

        // Switching tabs (MainActivity endArticle + active view/tab change) drops both in-flight flows.
        val harness = EntryHarness(this).apply { currentView = page; tabId = "A" }
        harness.openReader(useIsCurrent = true)
        harness.openSpeech(useIsCurrent = true)
        pumpUntil { page.evalCalls >= 6 }
        harness.endArticle()
        harness.tabId = "B"
        harness.currentView = FakeReaderPage(context, "https://example.com/b")
        while (page.callbacks.isNotEmpty()) deliverNext(page, articleJson("Tab A Stale Article"))
        pumpBriefly()
        assertTrue(harness.readerOpened.isEmpty())
        assertTrue(harness.speechPrepared.isEmpty())
        assertTrue(harness.toasts.isEmpty())
        assertTrue(harness.rawResults.isEmpty())
        page.destroy()
    }

    @Test fun currentRequestTerminatesWithNullOnJsExceptionOrMissingCallback() = runTest {
        val throwing = FakeReaderPage(context).apply { throwOnEval = true }
        val throwResults = mutableListOf<ReaderDocument?>()
        ReaderMode.extract(throwing, backgroundScope) { throwResults += it }
        pumpUntil { throwResults.isNotEmpty() }
        assertEquals(listOf(null), throwResults)
        throwing.destroy()

        val silent = FakeReaderPage(context).apply { dropCallbacks = true }
        val silentResults = mutableListOf<ReaderDocument?>()
        ReaderMode.extract(silent, backgroundScope) { silentResults += it }
        pumpUntil { silent.evalCalls == 1 }
        testScheduler.advanceTimeBy(12_500)
        pumpUntil { silentResults.isNotEmpty() }
        assertEquals(listOf(null), silentResults)
        silent.destroy()
    }
}
