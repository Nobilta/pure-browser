package com.purebrowser.translate

import android.app.Application
import android.os.SystemClock
import android.webkit.ValueCallback
import android.webkit.WebView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TranslationControllerTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before fun prepare() {
        Dispatchers.setMain(StandardTestDispatcher())
        context.getSharedPreferences("translation_settings", 0).edit().clear().commit()
    }
    @After fun cleanup() { Dispatchers.resetMain() }

    private class Page : WebView(RuntimeEnvironment.getApplication()) {
        val applied = mutableListOf<String>()
        val requeued = mutableListOf<String>()
        var mode = "none"
        var heldMode: ValueCallback<String>? = null
        var holdMode = false
        override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
            if (script.startsWith("window.__pureTranslateReplaceRequeue")) {
                requeued += script
                return // A discarded WebView may never invoke a result callback.
            }
            val value = when {
                script.startsWith("window.__pureTranslateTranslatedMode") -> {
                    if (holdMode) { heldMode = callback; return }
                    JSONObject.quote(mode)
                }
                script.startsWith("window.__pureTranslateCollect ?") ->
                    JSONObject.quote("""{"items":[{"id":1,"text":"Hello world","version":0}],"total":11}""")
                script.startsWith("window.__pureTranslateReplaceCollectNew") ->
                    JSONObject.quote("""{"items":[],"total":11}""")
                script.startsWith("window.__pureTranslateVisibleIds") -> JSONObject.quote("[1]")
                script.startsWith("window.__pureTranslateApply &&") -> {
                    applied += script; mode = "replace"; "1"
                }
                script.startsWith("window.__pureTranslateRestore &&") -> { mode = "none"; "null" }
                else -> "null"
            }
            callback?.onReceiveValue(value)
        }
    }
    private class DynamicPage(private val mode: TranslationPageMode) : WebView(RuntimeEnvironment.getApplication()) {
        var paragraphs = 1
        var truncated = false
        var dropNextTakeReadyCallback = false
        var dropTakeReadyCallbacks = false
        var dropNextReplaceCallback = false
        var takeReadyCalls = 0
        var resumeCalls = 0
        private val offered = mutableSetOf<Int>()
        val applied = linkedMapOf<Int, String>()
        private fun items(ids: Iterable<Int>) = org.json.JSONArray().apply {
            ids.forEach { put(JSONObject().put("id", it).put("text", "paragraph-$it").put("version", 0)) }
        }
        private fun takeItems(): org.json.JSONArray {
            val ready = (1..paragraphs).filter { it !in offered }
            offered.addAll(ready)
            return items(ready)
        }
        private fun status() = JSONObject().put("totalCharacters", paragraphs * 11)
            .put("doneCharacters", applied.size * 11).put("totalGroups", paragraphs)
            .put("doneGroups", applied.size).put("pending", paragraphs - applied.size)
            .put("complete", applied.size == paragraphs).put("truncated", truncated)

        override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
            if (script.startsWith("window.__pureTranslateReplaceCollectNew") && dropNextReplaceCallback) {
                dropNextReplaceCallback = false
                takeItems() // The JS scan consumed these nodes before losing its response.
                return
            }
            if (script.startsWith("window.__pureTranslateTakeReady")) {
                takeReadyCalls++
                if (dropNextTakeReadyCallback || dropTakeReadyCallbacks) {
                    dropNextTakeReadyCallback = false
                    // JS marks the remaining ready paragraphs pending before the callback is lost.
                    takeItems()
                    return
                }
            }
            val value = when {
                script.startsWith("window.__pureTranslateRequeue") -> {
                    val ids = org.json.JSONArray(script.substringAfter('[').substringBefore(']').let { "[$it]" })
                    repeat(ids.length()) {
                        val id = ids.getInt(it)
                        if (id !in applied) offered.remove(id)
                    }
                    "null"
                }
                script.startsWith("window.__pureTranslateReplaceRequeue") -> {
                    val batch = org.json.JSONArray(script.substringAfter('[').substringBefore(']').let { "[$it]" })
                    repeat(batch.length()) {
                        val id = batch.getJSONObject(it).getInt("id")
                        if (id !in applied) offered.remove(id)
                    }
                    "null"
                }
                script.startsWith("window.__pureTranslateResume") -> {
                    resumeCalls++
                    offered.retainAll(applied.keys)
                    "null"
                }
                script.startsWith("window.__pureTranslateCollect ?") ||
                    script.startsWith("window.__pureTranslateReplaceCollectNew") ->
                    JSONObject.quote(JSONObject().put("items", takeItems()).put("total", paragraphs * 11)
                        .put("truncated", truncated).toString())
                script.startsWith("window.__pureTranslateVisibleIds") -> JSONObject.quote((1..paragraphs).toList().toString())
                script.startsWith("window.__pureTranslateCompareStart") -> JSONObject.quote(status().toString())
                script.startsWith("window.__pureTranslateTakeReady") -> JSONObject.quote(status().put("items", takeItems()).toString())
                script.startsWith("window.__pureTranslateCompareStatus") -> JSONObject.quote(status().toString())
                script.startsWith("window.__pureTranslateApply &&") || script.startsWith("window.__pureTranslateCompareApply &&") -> {
                    val batch = org.json.JSONArray(script.substringAfter('[').substringBefore(']').let { "[$it]" })
                    repeat(batch.length()) {
                        val item = batch.getJSONObject(it)
                        applied[item.getInt("id")] = item.getString("text")
                    }
                    batch.length().toString()
                }
                script.startsWith("window.__pureTranslateTranslatedMode") ->
                    JSONObject.quote(if (applied.isEmpty()) "none" else if (mode == TranslationPageMode.COMPARE) "compare" else "replace")
                else -> "null"
            }
            callback?.onReceiveValue(value)
        }
    }

    private class Host(override var view: WebView?) : TranslationController.Host {
        override var url = "https://example.com/a"
        override var documentEpoch = 1L
        override var ownerTabId: String? = "A"
        override var selectedTabId: String? = "A"
        override var panelVisible = true
        val messages = mutableListOf<String>()
        override fun message(text: String) { messages += text }
    }

        private fun actionMode(page: WebView, finished: () -> Unit = {}) = object : android.view.ActionMode() {
            override fun setTitle(title: CharSequence?) = Unit
            override fun setTitle(resId: Int) = Unit
            override fun setSubtitle(subtitle: CharSequence?) = Unit
            override fun setSubtitle(resId: Int) = Unit
            override fun setCustomView(view: android.view.View?) = Unit
            override fun invalidate() = Unit
            override fun finish() { finished() }
            override fun getMenu(): android.view.Menu = android.widget.PopupMenu(context, page).menu
            override fun getTitle(): CharSequence = ""
            override fun getSubtitle(): CharSequence = ""
            override fun getCustomView(): android.view.View? = null
            override fun getMenuInflater() = android.view.MenuInflater(context)
        }

    @Test fun emptyPageReportsOnceAfterThePanelCloses() = runTest {
        for (mode in TranslationPageMode.entries) {
            val page = DynamicPage(mode).apply { paragraphs = 0 }
            val host = Host(page)
            val controller = TranslationController(context, backgroundScope, host)
            controller.updateSettings(TranslationSettings(pageMode = mode))
            assertTrue(controller.translatePage())
            host.panelVisible = false
            runCurrent()
            assertEquals(listOf(context.getString(com.purebrowser.R.string.translate_no_text)), host.messages)
            assertFalse(controller.sessionActive)
            assertFalse(controller.busy)
            page.destroy()
        }
    }

    @Test fun navigationCancelsSelectionWithoutAnEmptySelectionMessage() = runTest {
        var callback: ValueCallback<String>? = null
        var captures = 0
        val page = object : WebView(context) {
            override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
                captures++
                callback = resultCallback
            }
        }
        val host = Host(page)
        var finished = false
        val mode = actionMode(page) { finished = true }
        val controller = TranslationController(context, backgroundScope, host)
        try {
            controller.translateSelection(mode)
            runCurrent()
            assertNotNull(callback)
            controller.translateSelection(mode)
            runCurrent()
            assertEquals(1, captures)
            assertFalse(finished)
            host.documentEpoch++
            controller.onPageStarted()
            runCurrent()
            assertTrue(finished)
            assertTrue(host.messages.isEmpty())
            callback!!.onReceiveValue(JSONObject.quote("old document selection"))
            runCurrent()
            assertNull(controller.selectionOriginal)
            assertTrue(host.messages.isEmpty())
        } finally { controller.onPageStarted(); page.destroy() }
    }

    @Test fun selectionWaitsForSavedProviderAndClearingBrokenKeysKeepsNewEdits() = runTest {
        val prefs = context.getSharedPreferences("translation_settings", 0)
        prefs.edit().putString("provider", TranslationProvider.DEEPL.name)
            .putString("deepl_key", "saved").putString(TranslationSettingsRepository.ENC_AZURE_KEY, "broken").commit()
        val page = object : WebView(context) {
            override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
                callback?.onReceiveValue(JSONObject.quote("selected text"))
            }
        }
        val storage = ArrayDeque<Runnable>()
        val dispatcher = java.util.concurrent.Executor { storage.addLast(it) }.asCoroutineDispatcher()
        var used: TranslationSettings? = null
        val controller = TranslationController(context, backgroundScope, Host(page), dispatcher) { settings, texts ->
            used = settings
            texts
        }
        try {
            controller.translateSelection(actionMode(page))
            runCurrent()
            assertNull(used)
            storage.removeFirst().run()
            runCurrent()
            assertEquals(TranslationProvider.DEEPL, used?.provider)
            assertEquals("saved", used?.deeplKey)
            assertTrue(controller.keyStorageError)
            controller.updateSettings(controller.settings.copy(targetLanguage = "fr"))
            controller.updateSettings(controller.settings.copy(targetLanguage = "ja"))
            controller.clearUnreadableKeys()
            controller.reloadSettings()
            runCurrent()
            // Save, explicit removal, then reload each complete on the storage dispatcher.
            repeat(3) { storage.removeFirst().run(); runCurrent() }
            assertTrue(controller.settingsReady)
            assertFalse(controller.keyStorageError)
            assertFalse(prefs.contains(TranslationSettingsRepository.ENC_AZURE_KEY))
            assertEquals("ja", TranslationSettingsRepository(context).load().targetLanguage)
            assertEquals("saved", controller.settings.deeplKey)
        } finally { controller.onPageStarted(); page.destroy() }
    }

    @Test fun cancelledSelectionCannotClearTheBusyStateOfItsReplacement() = runTest {
        val page = object : WebView(context) {
            override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
                callback?.onReceiveValue(JSONObject.quote("selected text"))
            }
        }
        val first = CompletableDeferred<List<String>>()
        val second = CompletableDeferred<List<String>>()
        var calls = 0
        val controller = TranslationController(context, backgroundScope, Host(page), StandardTestDispatcher(testScheduler)) { _, _ ->
            val result = if (calls++ == 0) first else second
            withContext(NonCancellable) { result.await() }
        }
        try {
            controller.translateSelection(actionMode(page)); runCurrent()
            assertTrue(controller.selectionBusy)
            controller.dismissSelection()
            controller.translateSelection(actionMode(page)); runCurrent()
            first.complete(listOf("obsolete")); runCurrent()
            assertTrue(controller.selectionBusy)
            assertNull(controller.selectionTranslated)
            second.complete(listOf("current")); runCurrent()
            assertFalse(controller.selectionBusy)
            assertEquals("current", controller.selectionTranslated)
        } finally { controller.onPageStarted(); page.destroy() }
    }

    @Test fun stoppedProviderResultCannotWriteIntoARestartedSessionOrClearItsBusyState() = runTest {
        val page = Page(); val host = Host(page)
        val first = CompletableDeferred<List<String>>()
        val second = CompletableDeferred<List<String>>()
        var calls = 0
        val controller = TranslationController(context, backgroundScope, host) { _, _ ->
            val result = if (calls++ == 0) first else second
            withContext(NonCancellable) { result.await() }
        }
        try {
            assertTrue(controller.translatePage()); runCurrent()
            controller.restore(); runCurrent()
            assertTrue(controller.translatePage()); runCurrent()
            first.complete(listOf("obsolete")); runCurrent()
            assertTrue(page.applied.isEmpty())
            assertTrue(controller.busy)
            second.complete(listOf("current")); runCurrent()
            advanceTimeBy(150); runCurrent()
            assertEquals(1, page.applied.size)
            assertTrue(page.applied.single().contains("current"))
            assertTrue(controller.pageTranslated)
            assertFalse(controller.busy)
        } finally { controller.onPageStarted(); page.destroy() }
    }

    @Test fun cancellationRequeuesLiveDocumentsWithoutWaitingForJavascriptAndSkipsGoneDocuments() = runTest {
        for (gone in listOf(false, true)) {
            val page = Page(); val host = Host(page)
            val owner = kotlinx.coroutines.SupervisorJob()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val ownedScope = kotlinx.coroutines.CoroutineScope(owner + dispatcher)
            val controller = TranslationController(context, ownedScope, host, dispatcher) { _, _ -> kotlinx.coroutines.awaitCancellation() }
            try {
                controller.translatePage(); runCurrent()
                if (gone) host.view = null
                controller.onTabChanging("B", setOf("A", "B")); runCurrent()
                assertEquals(if (gone) 0 else 1, page.requeued.size)
                assertTrue("Cancellation is still waiting for a WebView callback", owner.children.none { it.isActive })
            } finally { owner.cancel(); page.destroy() }
        }
    }

    @Test fun historyRestoredDocumentRefreshesItsTranslationState() = runTest {
        val page = Page(); val host = Host(page)
        val controller = TranslationController(context, backgroundScope, host) { _, _ -> listOf("translated") }
        try {
            controller.translatePage(); runCurrent(); advanceTimeBy(150); runCurrent()
            assertTrue(controller.pageTranslated)
            controller.onPageStarted()
            assertFalse(controller.pageTranslated)
            controller.refresh(); runCurrent()
            assertTrue(controller.pageTranslated)
            assertTrue(controller.complete)
        } finally { controller.onPageStarted(); page.destroy() }
    }

    @Test fun retainedTabResumesButReloadedDocumentDoesNotInheritItsSnapshot() = runTest {
        val page = Page(); val other = Page(); val host = Host(page)
        var calls = 0
        val controller = TranslationController(context, backgroundScope, host) { _, _ -> calls++; listOf("translated") }
        fun select(id: String, view: Page) {
            controller.onTabChanging(id, setOf("A", "B"))
            host.selectedTabId = id; host.ownerTabId = id; host.view = view
            host.url = "https://example.com/" + id.lowercase()
            controller.refresh()
        }
        try {
            controller.translatePage(); runCurrent(); advanceTimeBy(150); runCurrent()
            select("B", other); runCurrent()
            assertFalse(controller.pageTranslated)
            select("A", page); runCurrent()
            assertTrue(controller.pageTranslated)
            assertTrue(controller.sessionActive)
            assertEquals(1, calls)
            select("B", other); runCurrent()
            page.mode = "none" // Same URL loaded into a fresh document without translation observers.
            select("A", page); runCurrent()
            assertFalse(controller.pageTranslated)
            assertFalse(controller.sessionActive)
        } finally { controller.onPageStarted(); page.destroy(); other.destroy() }
    }

    @Test fun pageConfigurationStaysFixedAcrossViewportsAndTabResumption() = runTest {
        for (mode in TranslationPageMode.entries) {
            val page = object : WebView(context) {
                var visible = 1
                var translatedMode = "none"
                val taken = mutableSetOf<Int>()
                val applied = mutableSetOf<Int>()
                fun items(ids: Iterable<Int>) = org.json.JSONArray().apply {
                    ids.forEach { put(JSONObject().put("id", it).put("text", "paragraph-$it").put("version", 0)) }
                }
                fun status() = JSONObject().put("totalCharacters", 33).put("doneCharacters", applied.size * 11)
                    .put("totalGroups", 3).put("doneGroups", applied.size).put("pending", 3 - applied.size)
                    .put("complete", applied.size == 3)
                override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
                    val value = when {
                        script.startsWith("window.__pureTranslateTranslatedMode") -> JSONObject.quote(translatedMode)
                        script.startsWith("window.__pureTranslateCollect ?") ->
                            JSONObject.quote(JSONObject().put("items", items(1..3)).put("total", 33).toString())
                        script.startsWith("window.__pureTranslateReplaceCollectNew") -> JSONObject.quote("{\"items\":[],\"total\":33}")
                        script.startsWith("window.__pureTranslateVisibleIds") -> JSONObject.quote((1..visible).toList().toString())
                        script.startsWith("window.__pureTranslateCompareStart") -> JSONObject.quote(status().toString())
                        script.startsWith("window.__pureTranslateTakeReady") -> {
                            val ready = (1..visible).filter { it !in taken }; taken.addAll(ready)
                            JSONObject.quote(status().put("items", items(ready)).toString())
                        }
                        script.startsWith("window.__pureTranslateCompareStatus") -> JSONObject.quote(status().toString())
                        script.startsWith("window.__pureTranslateApply &&") || script.startsWith("window.__pureTranslateCompareApply &&") -> {
                            val batch = org.json.JSONArray(script.substringAfter('[').substringBefore(']').let { "[$it]" })
                            repeat(batch.length()) { applied += batch.getJSONObject(it).getInt("id") }
                            translatedMode = if (mode == TranslationPageMode.COMPARE) "compare" else "replace"
                            batch.length().toString()
                        }
                        script.startsWith("window.__pureTranslateRestore &&") || script.startsWith("window.__pureTranslateCompareRestore &&") -> {
                            translatedMode = "none"; taken.clear(); applied.clear(); "null"
                        }
                        else -> "null"
                    }
                    callback?.onReceiveValue(value)
                }
            }
            val other = Page(); val host = Host(page)
            val requests = mutableListOf<TranslationSettings>()
            val controller = TranslationController(context, backgroundScope, host) { settings, texts ->
                requests += settings; texts.map { "translated $it" }
            }
            val original = TranslationSettings(provider = TranslationProvider.GOOGLE, targetLanguage = "zh-CN", pageMode = mode)
            val next = original.copy(provider = TranslationProvider.MYMEMORY, targetLanguage = "ja")
            try {
                controller.updateSettings(original); assertTrue(controller.translatePage())
                runCurrent(); advanceTimeBy(300); runCurrent()
                assertEquals(listOf(original), requests)
                controller.updateSettings(next)
                page.visible = 2; controller.onScroll(); advanceTimeBy(1_000); runCurrent()
                assertEquals(listOf(original, original), requests)
                controller.onTabChanging("B", setOf("A", "B"))
                host.view = other; host.ownerTabId = "B"; host.selectedTabId = "B"; host.url = "https://example.com/b"
                controller.refresh(); runCurrent()
                controller.onTabChanging("A", setOf("A", "B"))
                host.view = page; host.ownerTabId = "A"; host.selectedTabId = "A"; host.url = "https://example.com/a"
                controller.refresh(); runCurrent()
                page.visible = 3; controller.onScroll(); advanceTimeBy(1_000); runCurrent()
                assertEquals(listOf(original, original, original), requests)
                assertEquals(original, controller.appliedSettings)
                controller.restore(); runCurrent()
                assertTrue(controller.translatePage()); runCurrent()
                assertEquals(next, requests.last())
            } finally { controller.onPageStarted(); page.destroy(); other.destroy() }
        }
    }

    @Test fun sameDocumentUrlChangesKeepInFlightResultsAndDynamicTranslationAlive() = runTest {
        for (mode in TranslationPageMode.entries) for (inFlight in listOf(false, true)) {
            val page = DynamicPage(mode)
            val host = Host(page)
            val first = CompletableDeferred<List<String>>()
            var calls = 0
            val controller = TranslationController(context, backgroundScope, host) { _, texts ->
                if (calls++ == 0) first.await() else texts.map { "translated $it" }
            }
            try {
                controller.updateSettings(TranslationSettings(pageMode = mode))
                assertTrue(controller.translatePage()); runCurrent()
                if (!inFlight) {
                    first.complete(listOf("translated paragraph-1")); runCurrent()
                    advanceTimeBy(200); runCurrent()
                    assertEquals(setOf(1), page.applied.keys)
                }
                // MainActivity.onHistoryUpdated changes the URL without changing the document epoch.
                host.url = "https://example.com/next?view=2#more"
                if (inFlight) {
                    first.complete(listOf("translated paragraph-1")); runCurrent()
                    advanceTimeBy(200); runCurrent()
                }
                page.paragraphs = 2
                advanceTimeBy(1_500); runCurrent()
                assertEquals("$mode, inFlight=$inFlight", setOf(1, 2), page.applied.keys)
                assertEquals(2, calls)
                assertTrue(controller.pageTranslated)
                assertTrue(controller.sessionActive)
            } finally { controller.onPageStarted(); page.destroy() }
        }
    }

    @Test fun truncationPromptIsSharedByInitialAndDynamicUpdatesInBothModes() = runTest {
        val prompt = context.getString(com.purebrowser.R.string.translate_truncated)
        for (mode in TranslationPageMode.entries) for (initiallyTruncated in listOf(false, true)) {
            val page = DynamicPage(mode).apply { truncated = initiallyTruncated }
            val host = Host(page)
            val controller = TranslationController(context, backgroundScope, host) { _, texts ->
                texts.map { "translated $it" }
            }
            val label = "$mode, initiallyTruncated=$initiallyTruncated"
            fun promptCount() = host.messages.count { it == prompt }
            try {
                controller.updateSettings(TranslationSettings(pageMode = mode))
                assertTrue(controller.translatePage())
                runCurrent()
                advanceTimeBy(200); runCurrent()
                assertEquals(label, if (initiallyTruncated) 1 else 0, promptCount())

                page.truncated = true
                page.paragraphs = 2
                advanceTimeBy(1_500); runCurrent()
                assertEquals(label, setOf(1, 2), page.applied.keys)
                assertEquals("$label must report dynamic truncation", 1, promptCount())

                page.paragraphs = 3
                advanceTimeBy(1_500); runCurrent()
                assertEquals(label, setOf(1, 2, 3), page.applied.keys)
                assertEquals("$label must not repeat the session prompt", 1, promptCount())
            } finally {
                controller.onPageStarted()
                page.destroy()
            }
        }
    }

    @Test fun newDocumentEpochStillRejectsAnInFlightResultAtTheSameUrl() = runTest {
        for (mode in TranslationPageMode.entries) for (cancelOnNavigation in listOf(false, true)) {
            val page = DynamicPage(mode)
            val host = Host(page)
            val first = CompletableDeferred<List<String>>()
            val controller = TranslationController(context, backgroundScope, host) { _, _ ->
                withContext(NonCancellable) { first.await() }
            }
            try {
                controller.updateSettings(TranslationSettings(pageMode = mode))
                assertTrue(controller.translatePage()); runCurrent()
                host.documentEpoch++
                if (cancelOnNavigation) controller.onPageStarted()
                first.complete(listOf("obsolete document result")); runCurrent()
                advanceTimeBy(1_500); runCurrent()
                assertTrue("$mode, cancelOnNavigation=$cancelOnNavigation", page.applied.isEmpty())
                assertFalse(controller.pageTranslated)
            } finally { controller.onPageStarted(); page.destroy() }
        }
    }

    @Test fun lateModeReadCannotUpdateADifferentDocumentAtTheSameUrl() = runTest {
        val page = Page().apply { holdMode = true }; val host = Host(page)
        val controller = TranslationController(context, backgroundScope, host)
        try {
            controller.refresh(); runCurrent()
            assertNotNull(page.heldMode)
            host.documentEpoch++
            page.heldMode!!.onReceiveValue(JSONObject.quote("replace")); runCurrent()
            assertFalse(controller.pageTranslated)
            assertFalse(controller.complete)
        } finally { controller.onPageStarted(); page.destroy() }
    }

    @Test fun cancelledModeReadCannotConsumeTheRetainedTabSnapshot() = runTest {
        val page = Page(); val other = Page(); val host = Host(page)
        val controller = TranslationController(context, backgroundScope, host) { _, _ -> listOf("translated") }
        try {
            controller.translatePage(); runCurrent(); advanceTimeBy(150); runCurrent()
            controller.onTabChanging("B", setOf("A", "B"))
            host.ownerTabId = "B"; host.selectedTabId = "B"; host.view = other
            controller.onTabChanging("A", setOf("A", "B"))
            host.ownerTabId = "A"; host.selectedTabId = "A"; host.view = page
            page.holdMode = true
            controller.refresh(); runCurrent()
            controller.refresh(); runCurrent() // Supersede the first pending JS query.
            page.heldMode!!.onReceiveValue(JSONObject.quote("replace")); runCurrent()
            assertTrue(controller.pageTranslated)
            assertTrue(controller.sessionActive)
        } finally { controller.onPageStarted(); page.destroy(); other.destroy() }
    }

    @Test fun evaluateTimeoutEntersFailureBranchAndAllowsRetry() = runTest {
        for (mode in TranslationPageMode.entries) {
            var hang = true
            val page = object : WebView(context) {
                override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
                    if (hang && (script.startsWith("window.__pureTranslateCollect ?") ||
                            script.startsWith("window.__pureTranslateCompareStart"))) {
                        return // Never invoke callback -> triggers internal 12s timeout.
                    }
                    val value = when {
                        script.startsWith("window.__pureTranslateCollect ?") ->
                            JSONObject.quote("""{"items":[{"id":1,"text":"Hello","version":0}],"total":5}""")
                        script.startsWith("window.__pureTranslateReplaceCollectNew") ->
                            JSONObject.quote("""{"items":[],"total":5}""")
                        script.startsWith("window.__pureTranslateVisibleIds") -> JSONObject.quote("[1]")
                        script.startsWith("window.__pureTranslateApply &&") -> "1"
                        script.startsWith("window.__pureTranslateCompareStart") ->
                            JSONObject.quote("""{"totalCharacters":5,"totalGroups":1,"truncated":false}""")
                        script.startsWith("window.__pureTranslateTakeReady") ->
                            JSONObject.quote("""{"items":[{"id":1,"text":"Hello","version":0}],"totalCharacters":5,"doneCharacters":0,"totalGroups":1,"doneGroups":0,"pending":1,"complete":false}""")
                        script.startsWith("window.__pureTranslateCompareApply &&") -> "1"
                        script.startsWith("window.__pureTranslateCompareStatus") ->
                            JSONObject.quote("""{"totalCharacters":5,"doneCharacters":5,"totalGroups":1,"doneGroups":1,"pending":0,"complete":true}""")
                        else -> "null"
                    }
                    callback?.onReceiveValue(value)
                }
            }
            val host = Host(page)
            val controller = TranslationController(context, backgroundScope, host) { _, texts -> texts.map { "T:$it" } }
            try {
                controller.updateSettings(TranslationSettings(pageMode = mode))
                assertTrue(controller.translatePage()); runCurrent()
                advanceTimeBy(PageTranslator.EVALUATE_TIMEOUT_MS + 100); runCurrent()
                assertFalse("$mode must leave busy after timeout", controller.busy)
                assertFalse("$mode must leave sessionActive after first-batch timeout", controller.sessionActive)
                assertFalse(controller.pageTranslated)
                assertFalse(controller.complete)
                assertNotNull("$mode must report timeout error", controller.errorMessage)
                // User can retry cleanly once the page responds again.
                hang = false
                assertTrue("$mode must allow retry after timeout", controller.translatePage())
                runCurrent(); advanceTimeBy(200); runCurrent()
                assertTrue(controller.pageTranslated)
                assertTrue(controller.complete)
                assertEquals(100, controller.progress)
            } finally { controller.onPageStarted(); page.destroy() }
        }
    }

    @Test fun failedLastBatchInReplaceNeverReportsCompleteOr100Percent() = runTest {
        var failCollectNew = false
        var showSecond = false
        var calls = 0
        val page = object : WebView(context) {
            override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
                val value = when {
                    script.startsWith("window.__pureTranslateCollect ?") ->
                        JSONObject.quote("""{"items":[{"id":1,"text":"First","version":0},{"id":2,"text":"Second","version":0}],"total":11}""")
                    script.startsWith("window.__pureTranslateReplaceCollectNew") -> {
                        if (failCollectNew) return // Simulate timeout so rescan fails too.
                        JSONObject.quote("""{"items":[],"total":11}""")
                    }
                    script.startsWith("window.__pureTranslateVisibleIds") ->
                        JSONObject.quote(if (!showSecond) "[1]" else "[2]")
                    script.startsWith("window.__pureTranslateApply &&") -> "1"
                    else -> "null"
                }
                callback?.onReceiveValue(value)
            }
        }
        val host = Host(page)
        val controller = TranslationController(context, backgroundScope, host) { _, texts ->
            if (++calls == 2) {
                failCollectNew = true
                throw TranslationException("network timeout on last batch")
            }
            texts.map { "T:$it" }
        }
        try {
            controller.updateSettings(TranslationSettings(pageMode = TranslationPageMode.REPLACE))
            assertTrue(controller.translatePage()); runCurrent()
            advanceTimeBy(200); runCurrent()
            // Batch 1 succeeded, batch 2 still pending -> not complete, < 100%.
            assertTrue(controller.pageTranslated)
            assertFalse(controller.complete)
            assertTrue(controller.hasPending)
            assertTrue(controller.progress < 100)

            // Trigger batch 2 (the last remaining batch) which fails AND rescan times out.
            showSecond = true
            controller.onScroll(); advanceTimeBy(300); runCurrent()
            advanceTimeBy(PageTranslator.EVALUATE_TIMEOUT_MS + 100); runCurrent()
            assertFalse("unapplied last batch must never mark complete", controller.complete)
            assertTrue("unapplied last batch must remain pending", controller.hasPending)
            assertTrue("unapplied last batch must stay below 100%: ${controller.progress}", controller.progress < 100)
            assertFalse(controller.busy)
            assertNotNull(controller.errorMessage)
        } finally { controller.onPageStarted(); page.destroy() }
    }

    @Test fun restoreTimeoutReportsErrorAndClearsBusyState() = runTest {
        var hangRestore = false
        val page = object : WebView(context) {
            override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
                if (hangRestore && script.startsWith("window.__pureTranslateRestore")) return
                val value = when {
                    script.startsWith("window.__pureTranslateCollect ?") ->
                        JSONObject.quote("""{"items":[{"id":1,"text":"Hello","version":0}],"total":5}""")
                    script.startsWith("window.__pureTranslateReplaceCollectNew") ->
                        JSONObject.quote("""{"items":[],"total":5}""")
                    script.startsWith("window.__pureTranslateVisibleIds") -> JSONObject.quote("[1]")
                    script.startsWith("window.__pureTranslateApply &&") -> "1"
                    else -> "null"
                }
                callback?.onReceiveValue(value)
            }
        }
        val host = Host(page)
        val controller = TranslationController(context, backgroundScope, host) { _, texts -> texts }
        try {
            assertTrue(controller.translatePage()); runCurrent(); advanceTimeBy(200); runCurrent()
            assertTrue(controller.pageTranslated)
            hangRestore = true
            controller.restore(); runCurrent()
            assertTrue(controller.busy)
            advanceTimeBy(PageTranslator.EVALUATE_TIMEOUT_MS + 100); runCurrent()
            assertFalse(controller.busy)
            assertFalse(controller.sessionActive)
            assertFalse(controller.pageTranslated)
            assertNotNull(controller.errorMessage)
        } finally { controller.onPageStarted(); page.destroy() }
    }

    @Test fun selectionTimeoutReportsMessageWithoutCrashing() = runTest {
        val page = object : WebView(context) {
            override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
                // Never invoke callback -> triggers PageTranslator.EVALUATE_TIMEOUT_MS
            }
        }
        val host = Host(page)
        val uncaught = mutableListOf<Throwable>()
        val handler = kotlinx.coroutines.CoroutineExceptionHandler { _, t -> uncaught += t }
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + StandardTestDispatcher(testScheduler) + handler)
        val controller = TranslationController(context, scope, host) { _, texts -> texts }
        var modeFinished = false
        val mode = object : android.view.ActionMode() {
            override fun setTitle(title: CharSequence?) {}
            override fun setTitle(resId: Int) {}
            override fun setSubtitle(subtitle: CharSequence?) {}
            override fun setSubtitle(resId: Int) {}
            override fun setCustomView(view: android.view.View?) {}
            override fun invalidate() {}
            override fun finish() { modeFinished = true }
            override fun getMenu(): android.view.Menu = throw UnsupportedOperationException()
            override fun getTitle(): CharSequence? = null
            override fun getSubtitle(): CharSequence? = null
            override fun getCustomView(): android.view.View? = null
            override fun getMenuInflater(): android.view.MenuInflater = throw UnsupportedOperationException()
        }
        try {
            controller.translateSelection(mode)
            runCurrent()
            advanceTimeBy(PageTranslator.EVALUATE_TIMEOUT_MS + 100)
            runCurrent()
            assertTrue("ActionMode must still finish on timeout", modeFinished)
            assertTrue("Selection timeout must never throw uncaught exception: $uncaught", uncaught.isEmpty())
            assertTrue("Selection timeout must report user message", host.messages.isNotEmpty())
        } finally {
            kotlinx.coroutines.CoroutineScope(scope.coroutineContext).let { }
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            page.destroy()
        }
    }

    @Test fun comparisonWaitsForNewContentButStopsAfterRepeatedLostCallbacks() = runTest {
        val page = DynamicPage(TranslationPageMode.COMPARE)
        val controller = TranslationController(context, backgroundScope, Host(page)) { _, texts -> texts }
        try {
            controller.updateSettings(TranslationSettings(pageMode = TranslationPageMode.COMPARE))
            assertTrue(controller.translatePage())
            advanceTimeBy(60_000); runCurrent()
            assertTrue(controller.sessionActive)
            assertTrue(controller.complete)
            val calls = page.takeReadyCalls
            page.paragraphs = 2
            page.dropTakeReadyCallbacks = true
            advanceTimeBy(90_000); runCurrent()
            assertEquals(3, page.takeReadyCalls - calls)
            assertFalse(controller.sessionActive)
            assertFalse(controller.busy)
            assertFalse(controller.complete)
            assertTrue(controller.pageTranslated)
            assertNotNull(controller.errorMessage)
            assertEquals(setOf(1), page.applied.keys)
            controller.restore(); runCurrent()
            assertFalse(controller.pageActive)
        } finally { controller.onPageStarted(); page.destroy() }
    }

    @Test fun comparisonBoundsRepeatedProviderFailuresEvenWhenTakingTheBatchSucceeds() = runTest {
        val page = DynamicPage(TranslationPageMode.COMPARE)
        var failures = 0
        val controller = TranslationController(context, backgroundScope, Host(page)) { _, texts ->
            if ("paragraph-2" in texts) {
                failures++
                throw TranslationException("service unavailable")
            }
            texts
        }
        try {
            controller.updateSettings(TranslationSettings(pageMode = TranslationPageMode.COMPARE))
            assertTrue(controller.translatePage()); runCurrent()
            page.paragraphs = 2
            advanceTimeBy(30_000); runCurrent()
            assertEquals(3, failures)
            assertFalse(controller.sessionActive)
            assertTrue(controller.pageTranslated)
            assertFalse(controller.complete)
            assertEquals("service unavailable", controller.errorMessage)
        } finally { controller.onPageStarted(); page.destroy() }
    }

    @Test fun comparisonTakeReadyTimeoutReclaimsUnacknowledgedBatchOnlyForActiveDocument() = runTest {
        val page = DynamicPage(TranslationPageMode.COMPARE)
        val host = Host(page)
        val translatedTexts = mutableListOf<String>()
        val controller = TranslationController(context, backgroundScope, host) { _, texts ->
            translatedTexts += texts
            texts.map { "zh:$it" }
        }
        try {
            controller.updateSettings(TranslationSettings(pageMode = TranslationPageMode.COMPARE))
            assertTrue(controller.translatePage())
            runCurrent()
            advanceTimeBy(200); runCurrent()
            assertEquals(setOf(1), page.applied.keys)
            assertEquals(listOf("paragraph-1"), translatedTexts)

            // Add paragraph 2 and drop the takeReady callback after JS marks it pending.
            page.paragraphs = 2
            page.dropNextTakeReadyCallback = true
            advanceTimeBy(900); runCurrent()
            // Wait past EVALUATE_TIMEOUT_MS + 2s backoff so resumeComparison reclaims paragraph 2.
            advanceTimeBy(PageTranslator.EVALUATE_TIMEOUT_MS + 2_500); runCurrent()
            assertTrue("takeReady recovery must invoke __pureTranslateResume", page.resumeCalls >= 1)
            assertEquals("Only paragraph-2 should be retried without re-translating paragraph-1",
                listOf("paragraph-1", "paragraph-2"), translatedTexts)
            assertEquals(setOf(1, 2), page.applied.keys)
            assertTrue(controller.complete)

            // If the page navigates / cancels during a lost takeReady callback, never resume the old batch.
            val resumesBeforeSwitch = page.resumeCalls
            page.paragraphs = 3
            page.dropNextTakeReadyCallback = true
            advanceTimeBy(900); runCurrent()
            controller.onPageStarted()
            advanceTimeBy(PageTranslator.EVALUATE_TIMEOUT_MS + 2_500); runCurrent()
            assertEquals("Cancelled/switched session must not call resumeComparison", resumesBeforeSwitch, page.resumeCalls)
            assertFalse(3 in page.applied)
        } finally {
            controller.onPageStarted()
            page.destroy()
        }
    }

    @Test fun lostReplacementScanReclaimsNewTextWithoutResubmittingTheActiveBatch() = runTest {
        for (inFlight in listOf(false, true)) {
            val page = DynamicPage(TranslationPageMode.REPLACE)
            val host = Host(page)
            val first = CompletableDeferred<Unit>()
            val requests = mutableListOf<String>()
            val controller = TranslationController(context, backgroundScope, host) { _, texts ->
                requests += texts
                if (inFlight && requests.size == 1) first.await()
                texts.map { "translated $it" }
            }
            try {
                controller.updateSettings(TranslationSettings(pageMode = TranslationPageMode.REPLACE))
                assertTrue(controller.translatePage()); runCurrent()
                advanceTimeBy(200); runCurrent()
                page.paragraphs = 2
                page.dropNextReplaceCallback = true
                advanceTimeBy(PageTranslator.EVALUATE_TIMEOUT_MS + 200); runCurrent()
                assertFalse(controller.complete)
                assertTrue(controller.progress < 100)
                assertEquals(0, page.resumeCalls)
                first.complete(Unit)
                advanceTimeBy(1_500); runCurrent()
                assertEquals(1, page.resumeCalls)
                assertEquals(listOf("paragraph-1", "paragraph-2"), requests)
                assertEquals(setOf(1, 2), page.applied.keys)
                assertTrue(controller.complete)

                page.paragraphs = 3
                page.dropNextReplaceCallback = true
                advanceTimeBy(900); runCurrent()
                controller.onPageStarted()
                advanceTimeBy(PageTranslator.EVALUATE_TIMEOUT_MS + 1_000); runCurrent()
                assertEquals(1, page.resumeCalls)
                assertFalse(3 in page.applied)
            } finally { first.complete(Unit); controller.onPageStarted(); page.destroy() }
        }
    }

    @Test fun replacementPollingDropsProgressBelowHundredUntilNewBatchApplies() = runTest {
        val page = DynamicPage(TranslationPageMode.REPLACE)
        val host = Host(page)
        val second = kotlinx.coroutines.CompletableDeferred<List<String>>()
        var calls = 0
        val controller = TranslationController(context, backgroundScope, host) { _, texts ->
            when (calls++) {
                0 -> texts.map { "translated $it" }
                1 -> second.await()
                else -> texts.map { "translated $it" }
            }
        }
        try {
            controller.updateSettings(TranslationSettings(pageMode = TranslationPageMode.REPLACE))
            assertTrue(controller.translatePage()); runCurrent()
            advanceTimeBy(1_000); runCurrent()
            assertTrue(controller.complete)
            assertEquals(100, controller.progress)

            page.paragraphs = 2
            advanceTimeBy(1_500); runCurrent()
            assertEquals(2, calls)
            second.completeExceptionally(TranslationException("second batch unavailable"))
            advanceTimeBy(100); runCurrent()
            assertFalse("complete must be false while second batch is pending", controller.complete)
            assertTrue("hasPending must remain true", controller.hasPending)
            assertTrue("progress must stay below 100 until applied: ${controller.progress}", controller.progress < 100)

            // Retry succeeds once SystemClock passes retryAt -> returns to complete=true, progress=100.
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(3))
            advanceTimeBy(1_500); runCurrent()
            assertTrue(controller.complete)
            assertEquals(100, controller.progress)
        } finally {
            controller.onPageStarted()
            page.destroy()
        }
    }

    private class LateRescanPage : WebView(RuntimeEnvironment.getApplication()) {
        var secondOffered = false
        var holdNextRescan = false
        var heldRescan: ValueCallback<String>? = null
        var restored = false
        val applied = mutableListOf<String>()
        private val appliedIds = mutableSetOf<Int>()

        override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
            if (script.startsWith("window.__pureTranslateReplaceCollectNew")) {
                if (holdNextRescan) {
                    holdNextRescan = false
                    heldRescan = callback
                    return
                }
                val items = if (secondOffered && 2 !in appliedIds) """[{"id":2,"text":"Second","version":0}]""" else "[]"
                callback?.onReceiveValue(JSONObject.quote("""{"items":$items,"total":22}"""))
                return
            }
            val value = when {
                script.startsWith("window.__pureTranslateCollect ?") ->
                    JSONObject.quote("""{"items":[{"id":1,"text":"First","version":0}],"total":22}""")
                script.startsWith("window.__pureTranslateVisibleIds") ->
                    JSONObject.quote(if (secondOffered && 2 !in appliedIds) "[1,2]" else "[1]")
                script.startsWith("window.__pureTranslateApply &&") -> {
                    val batch = org.json.JSONArray(script.substringAfter('[').substringBefore(']').let { "[$it]" })
                    for (i in 0 until batch.length()) {
                        val obj = batch.getJSONObject(i)
                        appliedIds += obj.getInt("id")
                        applied += obj.getString("text")
                    }
                    batch.length().toString()
                }
                script.startsWith("window.__pureTranslateRestore &&") -> { restored = true; "null" }
                else -> "null"
            }
            callback?.onReceiveValue(value)
        }
    }

    private fun retryAtMillis(controller: TranslationController): Long =
        TranslationController::class.java.getDeclaredField("retryAt").apply { isAccessible = true }.getLong(controller)

    @Test fun lateReplaceRescanFailureAfterPageSwitchOrEpochChangeDoesNotPolluteNewPage() = runTest {
        val rescanJson = """{"items":[{"id":2,"text":"Second","version":0}],"total":22}"""
        for (mode in listOf("tab_switch", "view_without_detach", "epoch_without_detach")) {
            val page = LateRescanPage()
            val other = Page()
            val host = Host(page).apply { panelVisible = false }
            val controller = TranslationController(context, backgroundScope, host) { _, texts ->
                if ("Second" in texts) {
                    page.holdNextRescan = true
                    throw TranslationException("late batch boom")
                } else texts.map { "T:$it" }
            }
            try {
                controller.updateSettings(TranslationSettings(pageMode = TranslationPageMode.REPLACE))
                assertTrue(controller.translatePage()); runCurrent(); advanceTimeBy(200); runCurrent()
                assertTrue(controller.pageTranslated)
                assertTrue(controller.complete)
                assertFalse(controller.busy)

                page.secondOffered = true
                controller.onScroll()
                advanceTimeBy(200); runCurrent()
                assertNotNull("$mode: failure rescan must be held", page.heldRescan)
                assertTrue(controller.busy)

                when (mode) {
                    "tab_switch" -> {
                        controller.onTabChanging("B", setOf("A", "B"))
                        host.view = other; host.ownerTabId = "B"; host.selectedTabId = "B"
                        host.url = "https://example.com/b"; host.documentEpoch++
                    }
                    "view_without_detach" -> host.view = other
                    "epoch_without_detach" -> host.documentEpoch++
                }
                assertEquals("baseline retryAt before releasing", 0L, retryAtMillis(controller))

                page.heldRescan!!.onReceiveValue(JSONObject.quote(rescanJson))
                runCurrent(); advanceTimeBy(100); runCurrent()

                assertNull("$mode must not write old error message", controller.errorMessage)
                assertTrue("$mode must not toast old error", host.messages.isEmpty())
                assertFalse("$mode must not write complete state from old failure", controller.complete)
                assertEquals("$mode must not write retry backoff", 0L, retryAtMillis(controller))
                assertFalse("$mode must release busy when the task finishes", controller.busy)
            } finally { controller.onPageStarted(); page.destroy(); other.destroy() }
        }
    }

    @Test fun lateReplaceRescanFailureAfterRestoreDoesNotPolluteRestoredState() = runTest {
        val rescanJson = """{"items":[{"id":2,"text":"Second","version":0}],"total":22}"""
        val page = LateRescanPage()
        val host = Host(page).apply { panelVisible = false }
        val controller = TranslationController(context, backgroundScope, host) { _, texts ->
            if ("Second" in texts) {
                page.holdNextRescan = true
                throw TranslationException("late batch boom")
            } else texts.map { "T:$it" }
        }
        try {
            controller.updateSettings(TranslationSettings(pageMode = TranslationPageMode.REPLACE))
            assertTrue(controller.translatePage()); runCurrent(); advanceTimeBy(200); runCurrent()
            page.secondOffered = true
            controller.onScroll(); advanceTimeBy(200); runCurrent()
            assertNotNull(page.heldRescan)

            controller.restore(); runCurrent()
            assertTrue(page.restored)
            assertFalse("restore job itself has finished before old rescan resumes", controller.busy)
            assertFalse(controller.pageTranslated)

            page.heldRescan!!.onReceiveValue(JSONObject.quote(rescanJson))
            runCurrent(); advanceTimeBy(100); runCurrent()

            assertNull(controller.errorMessage)
            assertTrue(host.messages.isEmpty())
            assertFalse(controller.complete)
            assertFalse("old finally must not restart completion/pending state", controller.hasPending)
            assertFalse(controller.busy)
            assertEquals(0L, retryAtMillis(controller))
        } finally { controller.onPageStarted(); page.destroy() }
    }

    @Test fun successfulDomPollingDoesNotResetFailedReplacementBatches() = runTest {
        val page = LateRescanPage()
        var failures = 0
        val controller = TranslationController(context, backgroundScope, Host(page)) { _, texts ->
            if ("Second" in texts) {
                failures++
                throw TranslationException("unavailable")
            }
            texts.map { "T:$it" }
        }
        try {
            controller.updateSettings(TranslationSettings(pageMode = TranslationPageMode.REPLACE))
            assertTrue(controller.translatePage())
            advanceTimeBy(200)
            page.secondOffered = true
            repeat(5) {
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(3))
                controller.onScroll()
                advanceTimeBy(1_500)
                runCurrent()
            }
            assertEquals(3, failures)
            assertFalse(controller.sessionActive)
            assertFalse(controller.complete)
            assertTrue(controller.pageTranslated)
        } finally { controller.onPageStarted(); page.destroy() }
    }

    @Test fun lateReplaceRescanSamePageFailureStillReportsAndRetries() = runTest {
        val rescanJson = """{"items":[{"id":2,"text":"Second","version":0}],"total":22}"""
        val page = LateRescanPage()
        val host = Host(page).apply { panelVisible = false }
        var failSecond = true
        val controller = TranslationController(context, backgroundScope, host) { _, texts ->
            if ("Second" in texts && failSecond) {
                page.holdNextRescan = true
                throw TranslationException("late batch boom")
            } else texts.map { "T:$it" }
        }
        try {
            controller.updateSettings(TranslationSettings(pageMode = TranslationPageMode.REPLACE))
            assertTrue(controller.translatePage()); runCurrent(); advanceTimeBy(200); runCurrent()
            page.secondOffered = true
            controller.onScroll(); advanceTimeBy(200); runCurrent()
            assertNotNull(page.heldRescan)

            page.heldRescan!!.onReceiveValue(JSONObject.quote(rescanJson))
            runCurrent(); advanceTimeBy(100); runCurrent()

            assertEquals("late batch boom", controller.errorMessage)
            assertEquals(listOf(context.getString(com.purebrowser.R.string.translate_error, "late batch boom")), host.messages)
            assertFalse(controller.complete)
            assertTrue(controller.hasPending)
            assertTrue(retryAtMillis(controller) > SystemClock.uptimeMillis())
            assertTrue(controller.sessionActive)

            // Once backoff expires, the queued batch is retried on the same page and recovers.
            failSecond = false
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(3))
            controller.onScroll()
            advanceTimeBy(1_500); runCurrent()
            assertTrue(page.applied.contains("T:Second"))
            assertTrue(controller.complete)
            assertEquals(100, controller.progress)
        } finally { controller.onPageStarted(); page.destroy() }
    }

    @Test fun cancellingDuringHeldRescanPreservesCancellationWithoutErrorReport() = runTest {
        val rescanJson = """{"items":[{"id":2,"text":"Second","version":0}],"total":22}"""
        val page = LateRescanPage()
        val host = Host(page).apply { panelVisible = false }
        val controller = TranslationController(context, backgroundScope, host) { _, texts ->
            if ("Second" in texts) {
                page.holdNextRescan = true
                throw TranslationException("late batch boom")
            } else texts.map { "T:$it" }
        }
        try {
            controller.updateSettings(TranslationSettings(pageMode = TranslationPageMode.REPLACE))
            assertTrue(controller.translatePage()); runCurrent(); advanceTimeBy(200); runCurrent()
            page.secondOffered = true
            controller.onScroll(); advanceTimeBy(200); runCurrent()
            assertNotNull(page.heldRescan)

            controller.onPageStarted()
            page.heldRescan!!.onReceiveValue(JSONObject.quote(rescanJson))
            runCurrent(); advanceTimeBy(3_000); runCurrent()

            assertNull(controller.errorMessage)
            assertTrue(host.messages.isEmpty())
            assertFalse(controller.sessionActive)
            assertFalse(controller.busy)
            assertEquals(0L, retryAtMillis(controller))
        } finally { controller.onPageStarted(); page.destroy() }
    }

    @Test fun replacePostApplyRescanFailureKeepsTranslatedStateAndRecoversViaPolling() = runTest {
        var failNextRescan = false
        val applied = linkedMapOf<Int, String>()
        var offered = false
        var resumeCalls = 0
        val page = object : WebView(context) {
            override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
                val value = when {
                    script.startsWith("window.__pureTranslateCollect ?") -> {
                        offered = true
                        JSONObject.quote("""{"items":[{"id":1,"text":"paragraph-1","version":0}],"total":11}""")
                    }
                    script.startsWith("window.__pureTranslateReplaceCollectNew") -> {
                        if (failNextRescan) {
                            failNextRescan = false
                            JSONObject.quote("not-json")
                        } else {
                            val items = org.json.JSONArray()
                            if (!offered) {
                                offered = true
                                items.put(JSONObject().put("id", 1).put("text", "paragraph-1").put("version", 0))
                            }
                            JSONObject.quote(JSONObject().put("items", items).put("total", 11).put("truncated", false).toString())
                        }
                    }
                    script.startsWith("window.__pureTranslateResume") -> {
                        resumeCalls++
                        if (1 !in applied) offered = false
                        "null"
                    }
                    script.startsWith("window.__pureTranslateVisibleIds") -> JSONObject.quote("[1]")
                    script.startsWith("window.__pureTranslateApply &&") -> {
                        applied[1] = "T:paragraph-1"
                        "1"
                    }
                    script.startsWith("window.__pureTranslateTranslatedMode") ->
                        JSONObject.quote(if (applied.isEmpty()) "none" else "replace")
                    else -> "null"
                }
                callback?.onReceiveValue(value)
            }
        }
        val host = Host(page).apply { panelVisible = false }
        var translateCalls = 0
        val controller = TranslationController(context, backgroundScope, host) { _, texts ->
            translateCalls++
            failNextRescan = true
            texts.map { "T:$it" }
        }
        try {
            controller.updateSettings(TranslationSettings(pageMode = TranslationPageMode.REPLACE))
            assertTrue(controller.translatePage())
            runCurrent()
            // Apply succeeded and collectNewReplace failed immediately; pageTranslated and Restore survive.
            assertEquals(1, applied.size)
            assertTrue(controller.pageTranslated)
            assertTrue(controller.sessionActive)
            assertFalse(controller.complete)
            assertTrue(controller.hasPending)
            assertEquals(1, translateCalls)
            assertTrue(host.messages.isEmpty())
            assertTrue(controller.progress < 100)

            // Polling recovers via resumeUnacknowledged + collectNewReplace and finishes cleanly.
            advanceTimeBy(500); runCurrent()
            assertTrue(resumeCalls > 0)
            assertTrue(controller.complete)
            assertEquals(100, controller.progress)
        } finally { controller.onPageStarted(); page.destroy() }
    }

    @Test fun comparePostApplyStatusFailureNeverRequeuesAppliedBatchAndBoundsErrors() = runTest {
        var failStatusCount = 1
        val requeued = mutableListOf<String>()
        var resumeCalls = 0
        val page = object : WebView(context) {
            val applied = mutableSetOf<Int>()
            private fun status() = JSONObject().put("totalCharacters", 11)
                .put("doneCharacters", applied.size * 11).put("totalGroups", 1)
                .put("doneGroups", applied.size).put("pending", 1 - applied.size)
                .put("complete", applied.size == 1).put("truncated", false)

            override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
                if (script.startsWith("window.__pureTranslateCompareStatus") && failStatusCount > 0) {
                    failStatusCount--
                    callback?.onReceiveValue(JSONObject.quote("not-json"))
                    return
                }
                if (script.startsWith("window.__pureTranslateRequeue")) {
                    requeued += script
                    callback?.onReceiveValue("1")
                    return
                }
                if (script.startsWith("window.__pureTranslateResume")) {
                    resumeCalls++
                    callback?.onReceiveValue("null")
                    return
                }
                val value = when {
                    script.startsWith("window.__pureTranslateCompareStart") -> JSONObject.quote(status().toString())
                    script.startsWith("window.__pureTranslateTakeReady") -> {
                        val items = org.json.JSONArray()
                        if (1 !in applied) items.put(JSONObject().put("id", 1).put("text", "Hello").put("version", 0))
                        JSONObject.quote(status().put("items", items).toString())
                    }
                    script.startsWith("window.__pureTranslateCompareStatus") -> JSONObject.quote(status().toString())
                    script.startsWith("window.__pureTranslateCompareApply &&") -> {
                        applied += 1
                        "1"
                    }
                    script.startsWith("window.__pureTranslateTranslatedMode") ->
                        JSONObject.quote(if (applied.isEmpty()) "none" else "compare")
                    else -> "null"
                }
                callback?.onReceiveValue(value)
            }
        }
        val host = Host(page).apply { panelVisible = false }
        val controller = TranslationController(context, backgroundScope, host) { _, texts ->
            texts.map { "T:$it" }
        }
        try {
            controller.updateSettings(TranslationSettings(pageMode = TranslationPageMode.COMPARE))
            assertTrue(controller.translatePage())
            runCurrent()
            // After comparisonStatus fails once, loop continues after 800ms without requeue/resume.
            assertNotNull(controller.errorMessage)
            advanceTimeBy(1_000); runCurrent()
            assertEquals(setOf(1), page.applied)
            assertTrue(controller.pageTranslated)
            assertTrue(requeued.isEmpty())
            assertEquals(0, resumeCalls)
            assertTrue(controller.complete)
            assertEquals(100, controller.progress)
            assertNull(controller.errorMessage)
        } finally { controller.onPageStarted(); page.destroy() }
    }
}
