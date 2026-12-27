package com.purebrowser.ui.shell

import android.app.Application
import android.content.Intent
import android.webkit.WebView
import androidx.core.net.toUri
import com.purebrowser.core.NavigationReadiness
import com.purebrowser.search.SearchEngine
import com.purebrowser.tabs.TabManager
import com.purebrowser.tabs.MediaNavigation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class PageNavigatorTest {
    private class HistoryView : WebView(RuntimeEnvironment.getApplication()) {
        var requestHeaders = emptyMap<String, String>()
        var reloads = 0
        override fun reload() {
            reloads++
            super.reload()
        }
        override fun loadUrl(url: String) {
            requestHeaders = emptyMap()
            super.loadUrl(url)
        }
        override fun loadUrl(url: String, additionalHttpHeaders: MutableMap<String, String>) {
            requestHeaders = additionalHttpHeaders.toMap()
            super.loadUrl(url, additionalHttpHeaders)
        }
        override fun canGoBackOrForward(steps: Int): Boolean = copyBackForwardList().let {
            it.currentIndex + steps in 0 until it.size
        }
        override fun canGoBack(): Boolean = canGoBackOrForward(-1)
        override fun canGoForward(): Boolean = canGoBackOrForward(1)
        override fun clearHistory() {
            // Android keeps the current document; Robolectric's shadow removes it as well.
            val currentUrl = copyBackForwardList().currentItem?.url
            super.clearHistory()
            currentUrl?.let { shadowOf(this).pushEntryToHistory(it) }
        }
    }

    @Test fun mediaLoadRefreshAndRendererReplacementRetainOnlyTheirOwnReferrer() {
        val f = Fixture()
        val url = "https://cdn.example/video.mp4?token=a%2Bb"
        val referer = "https://site.example/watch"
        f.tabs.createTab(url, mediaNavigation = MediaNavigation.create(url, referer, referer))
        f.navigator.load(url)
        assertEquals(mapOf("Referer" to referer), (f.view as HistoryView).requestHeaders)
        f.navigator.reload()
        assertEquals(mapOf("Referer" to referer), (f.view as HistoryView).requestHeaders)
        f.tabs.saveCurrentState(f.view)
        f.view = HistoryView()
        assertFalse(f.tabs.loadCurrentState(f.view))
        f.navigator.load(f.tabs.currentTab!!.url)
        assertEquals(mapOf("Referer" to referer), (f.view as HistoryView).requestHeaders)
        f.navigator.navigate("https://cdn.example/article")
        assertTrue((f.view as HistoryView).requestHeaders.isEmpty())
        assertNull(f.tabs.currentTab!!.mediaNavigation)
    }

    @Test fun rewrittenNavigationForwardsObservedRefererAndStartsNavigationState() {
        val f = Fixture()
        val referer = "https://site.example/article"
        f.navigator.loadObserved("https://shop.example/item?item=42", referer)
        assertEquals(mapOf("Referer" to referer), (f.view as HistoryView).requestHeaders)
        assertEquals("https://shop.example/item?item=42", f.state.currentUrl)
        assertTrue(f.state.isLoading)
        assertEquals(listOf("https://shop.example/item?item=42"), f.prepared)
    }

    private class Fixture(
        readiness: NavigationReadiness = NavigationReadiness(TestScope(), { true }, { true }, { true }, {}, {}),
    ) {
        val state = BrowserState()
        var view: WebView = HistoryView()
        var tabs = TabManager()
        var engine = SearchEngine.BAIDU
        var home = "about:blank"
        var epoch = 0L
        val prepared = mutableListOf<String>()
        val external = mutableListOf<String>()
        val downloads = mutableListOf<String>()
        val newTabs = mutableListOf<String>()
        val imports = mutableListOf<String>()
        var pageAttached = true
        private var clearOnFinish = false
        val navigator = PageNavigator(
            state, { view }, { tabs }, { engine }, { home }, { epoch },
            readiness,
            prepareNavigation = { prepared += it },
            importUserScript = { url ->
                url.endsWith(".user.js").also { if (it) imports += url }
            },
            openExternal = { external += it },
            startDownload = { downloads += it },
            openNewTab = { newTabs += it },
            clearHistoryAfterNavigation = { clearOnFinish = true },
            isCurrentPage = { pageAttached },
        )

        fun finishNavigation() {
            val url = shadowOf(view).lastLoadedUrl!!
            if (view.copyBackForwardList().currentItem?.url != url) shadowOf(view).pushEntryToHistory(url)
            // The host owns this existing page-finished hook, including tab-switch handoff.
            if (clearOnFinish) {
                view.clearHistory()
                clearOnFinish = false
            }
            state.onPageFinished(url, view.canGoBack(), view.canGoForward())
        }
    }

    @Test fun navigationUsesTheCurrentRendererProfileAndSearchEngine() {
        val f = Fixture()
        val oldView = f.view
        val oldTabs = f.tabs
        f.view = HistoryView()
        f.tabs = TabManager()
        f.engine = SearchEngine.BING
        val expected = f.engine.buildSearchUrl("two words")
        f.navigator.navigate("two words")
        assertEquals(expected, shadowOf(f.view).lastLoadedUrl)
        assertEquals(expected, f.tabs.currentTab?.url)
        assertEquals(expected, f.state.currentUrl)
        assertEquals(listOf(expected), f.prepared)
        assertNull(shadowOf(oldView).lastLoadedUrl)
        assertEquals("", oldTabs.currentTab?.url)
    }

    @Test fun scriptsAndExternalSchemesDoNotReplaceTheCurrentPage() {
        val f = Fixture()
        f.navigator.navigate("https://example.com/page")
        val before = f.state.currentUrl
        f.navigator.navigate("https://example.com/install.user.js")
        f.navigator.navigate("mailto:hello@example.com")
        assertEquals(listOf("https://example.com/install.user.js"), f.imports)
        assertEquals(listOf("mailto:hello@example.com"), f.external)
        assertEquals(before, f.state.currentUrl)
        assertEquals(before, f.tabs.currentTab?.url)
        assertEquals(listOf(before), f.prepared)
    }

    @Test fun ftpAddressesBecomeDownloadsInsteadOfPages() {
        val f = Fixture()
        f.navigator.navigate("https://example.com/page")
        val before = f.state.currentUrl
        f.navigator.navigate("ftp://files.example/pub/report.bin")
        f.navigator.openIncoming("ftp://files.example/pub/other.bin")

        assertEquals(
            listOf("ftp://files.example/pub/report.bin", "ftp://files.example/pub/other.bin"),
            f.downloads,
        )
        assertEquals(before, f.state.currentUrl)
        assertEquals(before, f.tabs.currentTab?.url)
        assertTrue(f.external.isEmpty())
    }

    @Test fun incomingLinksDoNotTouchRestoredNormalTabsBeforePrivacyIsReady() = runTest {
        val privacy = CompletableDeferred<Boolean>()
        val f = Fixture(readiness = NavigationReadiness(this, { privacy.isCompleted }, { privacy.await() },
            { true }, {}, {}))
        val normal = f.tabs
        normal.currentTab!!.url = "https://normal.example/article"
        f.navigator.openIncoming("https://private.example/incoming")
        runCurrent()
        assertTrue(f.newTabs.isEmpty())
        assertEquals("https://normal.example/article", normal.currentTab!!.url)
        f.tabs = TabManager()
        privacy.complete(true)
        runCurrent()
        assertEquals("https://private.example/incoming", f.tabs.currentTab!!.url)
        assertEquals("https://normal.example/article", normal.currentTab!!.url)
        normal.cleanup(); f.tabs.cleanup(); f.view.destroy()
    }

    @Test fun incomingLinksReuseHomeButPreserveAnExistingArticle() {
        val f = Fixture()
        f.navigator.openIncoming("https://example.com/first")
        assertEquals("https://example.com/first", shadowOf(f.view).lastLoadedUrl)
        assertTrue(f.newTabs.isEmpty())
        f.navigator.openIncoming("https://example.com/second")
        assertEquals(listOf("https://example.com/second"), f.newTabs)
        assertEquals("https://example.com/first", f.tabs.currentTab?.url)
        f.navigator.openIncoming("https://example.com/install.user.js")
        assertEquals(1, f.newTabs.size)
        assertEquals(1, f.imports.size)
    }

    @Test fun incomingLinksPreservePendingLocalFilesButExplicitNavigationReplacesThem() {
        val f = Fixture()
        val tab = f.tabs.currentTab!!
        val uri = android.net.Uri.parse("content://files.example/report.html")
        tab.title = "report.html"
        tab.localDocumentUri = uri
        f.tabs.setPinned(0, true)
        f.navigator.openIncoming("https://example.com/incoming")
        assertEquals(listOf("https://example.com/incoming"), f.newTabs)
        assertEquals(uri, tab.localDocumentUri)
        val revision = f.tabs.revision
        f.navigator.navigate("https://example.com/typed")
        assertTrue(f.tabs.revision > revision)
        assertEquals("https://example.com/typed", tab.url)
        assertNull(tab.localDocumentUri)
        assertEquals("", tab.title)
        assertTrue(tab.pinned)
    }

    @Test fun incomingLinkOpensANewTabEvenWhenManyTabsExist() {
        val f = Fixture()
        f.navigator.navigate("https://example.com/first")
        repeat(40) { f.tabs.createTab("https://example.com/other$it", select = false) }
        f.navigator.openIncoming("https://example.com/second")
        assertEquals(listOf("https://example.com/second"), f.newTabs)
        assertEquals("https://example.com/first", f.tabs.currentTab?.url)
    }

    @Test fun homepageChangesAreReadAtTheTimeOfNavigation() {
        val f = Fixture()
        f.home = "https://example.com"
        assertTrue(f.navigator.isHomeDocument("https://example.com/"))
        assertFalse(f.navigator.isHomeDocument("https://example.com/home"))
        assertFalse(f.navigator.isHomeDocument("https://example.com/?q=1"))
        f.navigator.goHome()
        assertEquals(f.home, shadowOf(f.view).lastLoadedUrl)
        f.navigator.openIncoming("https://example.com/article")
        assertTrue(f.newTabs.isEmpty())
        f.home = "about:blank"
        assertFalse(f.navigator.isHomeDocument("https://example.com"))
        assertTrue(f.navigator.isHomeDocument("about:blank"))
    }

    @Test fun documentChangesDiscardSnapshotsButFragmentsKeepThem() {
        val f = Fixture()
        val tab = f.tabs.currentTab!!
        val saved = android.os.Bundle()
        val preview = android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            tab.url = "https://example.com/page"
            tab.savedState = saved
            tab.thumbnail = preview
            f.navigator.navigate("https://example.com/page#section")
            assertSame(saved, tab.savedState)
            assertSame(preview, tab.thumbnail)

            f.navigator.navigate("https://example.com/page?q=new")
            assertNull(tab.savedState)
            assertNull(tab.thumbnail)
        } finally {
            f.tabs.cleanup()
            f.view.destroy()
            if (!preview.isRecycled) preview.recycle()
        }
    }

    @Test fun historySelectionCannotApplyToAReplacementDocument() {
        val f = Fixture()
        shadowOf(f.view).pushEntryToHistory("https://example.com/first")
        shadowOf(f.view).pushEntryToHistory("https://example.com/second")
        f.navigator.showBackHistory()
        assertEquals(-1, f.navigator.backHistory?.single()?.offset)
        f.epoch++
        f.navigator.selectBackHistory(-1)
        assertEquals(1, f.view.copyBackForwardList().currentIndex)
        assertNull(f.navigator.backHistory)
        f.navigator.showBackHistory()
        f.navigator.selectBackHistory(-1)
        assertEquals(0, f.view.copyBackForwardList().currentIndex)
        assertEquals("https://example.com/first", f.state.currentUrl)
        f.navigator.navigateHistory(-99)
        assertEquals("https://example.com/first", f.state.currentUrl)
    }

    @Test fun backHistorySelectionRevalidatesTheCapturedTabViewAndRecord() {
        val f = Fixture()
        val view = f.view
        shadowOf(view).pushEntryToHistory("https://example.com/first")
        shadowOf(view).pushEntryToHistory("https://example.com/second")
        shadowOf(view).pushEntryToHistory("https://example.com/second#fragment")
        f.navigator.showBackHistory()
        assertEquals(listOf(-1, -2), f.navigator.backHistory?.map { it.offset })
        // Same-document history movement: the offered offset now addresses another record.
        view.goBackOrForward(-1)
        assertEquals(1, view.copyBackForwardList().currentIndex)
        f.navigator.selectBackHistory(-1)
        assertEquals(1, view.copyBackForwardList().currentIndex)
        assertEquals("https://example.com/second", view.copyBackForwardList().currentItem?.url)
        assertEquals(listOf(-1), f.navigator.backHistory?.map { it.offset })
        assertEquals("https://example.com/first", f.navigator.backHistory?.single()?.url)
        f.navigator.dismissBackHistory()

        // A new record replaces the offered suffix while the current entry stays put, so the
        // offered offset now addresses a different document.
        f.navigator.showBackHistory()
        assertEquals("https://example.com/first", f.navigator.backHistory?.single()?.url)
        shadowOf(view).pushEntryToHistory("https://example.com/replaced")
        assertEquals(2, view.copyBackForwardList().currentIndex)
        f.navigator.selectBackHistory(-1)
        assertEquals(2, view.copyBackForwardList().currentIndex)
        assertEquals("https://example.com/replaced", view.copyBackForwardList().currentItem?.url)
        assertEquals(listOf(-1, -2), f.navigator.backHistory?.map { it.offset })
        // A record that still matches both index and URL navigates normally.
        f.navigator.selectBackHistory(-2)
        assertEquals(0, view.copyBackForwardList().currentIndex)
        assertEquals("https://example.com/first", view.copyBackForwardList().currentItem?.url)
        assertNull(f.navigator.backHistory)

        // The captured tab, WebView and document must still be the ones the dialog came from.
        for (change in listOf("tab", "view", "document")) {
            f.navigator.showBackHistory()
            val original = f.view
            when (change) {
                "tab" -> f.tabs.createTab("https://other.example/")
                "view" -> f.view = HistoryView()
                "document" -> f.epoch++
            }
            val before = original.copyBackForwardList().currentIndex
            f.navigator.selectBackHistory(-1)
            assertNull(change, f.navigator.backHistory)
            assertEquals(change, before, original.copyBackForwardList().currentIndex)
            assertEquals(change, 0, (f.view as HistoryView).reloads)
            when (change) {
                "tab" -> f.tabs.switchToIndex(0)
                "view" -> { (f.view).destroy(); f.view = original }
                "document" -> f.epoch--
            }
        }
    }

    @Test fun deferredBackHistoryChoiceIsRevalidatedAfterSameDocumentHistoryChanges() = runTest {
        val privacy = CompletableDeferred<Boolean>()
        val f = Fixture(readiness = NavigationReadiness(this, { privacy.isCompleted }, { privacy.await() },
            { true }, {}, {}))
        val view = f.view
        try {
            shadowOf(view).pushEntryToHistory("https://example.com/first")
            shadowOf(view).pushEntryToHistory("https://example.com/second")
            f.navigator.showBackHistory()
            assertEquals(-1, f.navigator.backHistory?.single()?.offset)
            f.navigator.selectBackHistory(-1)
            runCurrent()
            // While the privacy barrier holds, a same-document history edit replaces the suffix.
            shadowOf(view).pushEntryToHistory("https://example.com/second#fragment")
            privacy.complete(true)
            runCurrent()
            assertEquals(2, view.copyBackForwardList().currentIndex)
            assertEquals(listOf(-1, -2), f.navigator.backHistory?.map { it.offset })
            assertNull(f.state.isLoading.takeIf { it })
        } finally { view.destroy(); f.tabs.cleanup() }
    }

    @Test fun exitSiteClearsThePreviousSiteOnlyAfterHomeFinishes() {
        val f = Fixture()
        for (url in listOf("https://example.com/first", "https://example.com/second")) {
            f.navigator.navigate(url)
            f.finishNavigation()
        }
        assertTrue(f.view.canGoBack())
        f.navigator.showBackHistory()
        f.navigator.exitSite()
        assertNull(f.navigator.backHistory)
        assertFalse(shadowOf(f.view).wasClearHistoryCalled())
        f.finishNavigation()

        assertEquals(f.home, f.view.copyBackForwardList().currentItem?.url)
        assertEquals(1, f.view.copyBackForwardList().size)
        assertFalse(f.view.canGoBack())
        assertFalse(f.state.canGoBack)
    }

    @Test fun exitSiteWaitsForPrivacyAndScriptsBeforeRequestingHistoryCleanup() = runTest {
        val privacy = CompletableDeferred<Boolean>()
        val scripts = CompletableDeferred<Unit>()
        val f = Fixture(readiness = NavigationReadiness(this, { privacy.isCompleted }, { privacy.await() },
            { scripts.isCompleted }, { scripts.await() }, {}))
        for (url in listOf("https://example.com/first", "https://example.com/second")) {
            f.view.loadUrl(url)
            f.finishNavigation()
        }
        f.navigator.exitSite()
        runCurrent()
        // A finish from the current page while either boundary is pending must keep its history.
        f.finishNavigation()
        assertTrue(f.view.canGoBack())
        privacy.complete(true)
        runCurrent()
        f.finishNavigation()
        assertTrue(f.view.canGoBack())
        scripts.complete(Unit)
        runCurrent()
        f.finishNavigation()

        assertEquals(f.home, f.view.copyBackForwardList().currentItem?.url)
        assertEquals(1, f.view.copyBackForwardList().size)
        assertFalse(f.view.canGoBack())
    }

    @Test fun existingPageNavigationReloadRetryAndHistoryWaitForTheRoute() = runTest {
        for (operation in listOf("navigate", "load", "reload", "history")) {
            val scripts = CompletableDeferred<Unit>()
            val f = Fixture(readiness = NavigationReadiness(this, { true }, { true },
                { scripts.isCompleted }, { scripts.await() }, {}))
            try {
                for (url in listOf("https://example.com/first", "https://example.com/second")) {
                    f.view.loadUrl(url)
                    f.finishNavigation()
                }
                when (operation) {
                    "navigate" -> f.navigator.navigate("https://example.com/next")
                    "load" -> f.navigator.load("https://example.com/next") // Failed-page retry uses this entry.
                    "reload" -> f.navigator.reload()
                    else -> f.navigator.navigateHistory(-1)
                }
                runCurrent()
                assertEquals(operation, "https://example.com/second", shadowOf(f.view).lastLoadedUrl)
                assertEquals(operation, 0, (f.view as HistoryView).reloads)
                assertEquals(operation, 1, f.view.copyBackForwardList().currentIndex)
                scripts.complete(Unit)
                runCurrent()
                when (operation) {
                    "navigate", "load" -> assertEquals(operation, "https://example.com/next", shadowOf(f.view).lastLoadedUrl)
                    "reload" -> assertEquals(1, (f.view as HistoryView).reloads)
                    else -> assertEquals(0, f.view.copyBackForwardList().currentIndex)
                }
            } finally { f.tabs.cleanup(); f.view.destroy() }
        }
    }

    @Test fun deferredReloadAndHistoryNeverApplyToAChangedPage() = runTest {
        for (operation in listOf("reload", "history")) for (change in listOf("view", "tab", "document")) {
            val scripts = CompletableDeferred<Unit>()
            val f = Fixture(readiness = NavigationReadiness(this, { true }, { true },
                { scripts.isCompleted }, { scripts.await() }, {}))
            val original = f.view as HistoryView
            try {
                shadowOf(original).pushEntryToHistory("https://example.com/first")
                shadowOf(original).pushEntryToHistory("https://example.com/second")
                if (operation == "reload") f.navigator.reload() else f.navigator.navigateHistory(-1)
                runCurrent()
                when (change) {
                    "view" -> f.view = HistoryView().also {
                        shadowOf(it).pushEntryToHistory("https://other.com/first")
                        shadowOf(it).pushEntryToHistory("https://other.com/second")
                    }
                    "tab" -> f.tabs.createTab("https://other.com/")
                    else -> f.epoch++
                }
                scripts.complete(Unit)
                runCurrent()
                assertEquals("$operation/$change", 0, original.reloads)
                assertEquals("$operation/$change", 1, original.copyBackForwardList().currentIndex)
                assertEquals("$operation/$change", 0, (f.view as HistoryView).reloads)
                assertEquals("$operation/$change", 1, f.view.copyBackForwardList().currentIndex)
            } finally {
                f.tabs.cleanup()
                if (f.view !== original) f.view.destroy()
                original.destroy()
            }
        }
    }

    @Test fun pullRefreshOnlyReloadsTheDocumentArmedAtPress() = runTest {
        for (change in listOf("tab", "view", "document", "url")) {
            val f = Fixture()
            val original = f.view as HistoryView
            try {
                original.loadUrl("https://example.com/page")
                f.finishNavigation()
                val start = f.navigator.pullRefreshStart()
                assertNotNull(change, start)
                when (change) {
                    "tab" -> f.tabs.createTab("https://other.example/")
                    "view" -> f.view = HistoryView()
                    "document" -> f.epoch++
                    "url" -> f.state.onHistoryUpdated("https://example.com/other", false, false)
                }
                val current = f.view as HistoryView
                f.navigator.reloadFromPull(start)
                assertEquals(change, 0, original.reloads)
                assertEquals(change, 0, current.reloads)
            } finally {
                f.tabs.cleanup()
                if (f.view !== original) f.view.destroy()
                original.destroy()
            }
        }
    }

    @Test fun pullRefreshReloadsOnceAndNeverTakesOverAnOngoingLoad() = runTest {
        val f = Fixture()
        val original = f.view as HistoryView
        try {
            original.loadUrl("https://example.com/page")
            f.finishNavigation()
            val start = f.navigator.pullRefreshStart()
            f.navigator.reloadFromPull(start)
            assertEquals(1, original.reloads)
            // A slow response owns the page: neither a new press nor the old token may replace it.
            f.state.onNavigationRequested("https://example.com/next")
            assertNull(f.navigator.pullRefreshStart())
            f.navigator.reloadFromPull(start)
            assertEquals(1, original.reloads)
            assertEquals("https://example.com/next", f.state.currentUrl)
        } finally { f.tabs.cleanup(); original.destroy() }
    }

    @Test fun typedNavigationWaitsForTheSelectedTabsRendererToBeRestored() = runTest {
        val scripts = CompletableDeferred<Unit>()
        val readiness = NavigationReadiness(this, { true }, { true },
            { scripts.isCompleted }, { scripts.await() }, {})
        val f = Fixture(readiness = readiness)
        val departing = f.view
        try {
            f.tabs.createTab("https://restored.example/")
            f.pageAttached = false
            readiness.awaitTabScripts {
                f.view = HistoryView()
                f.epoch++
                f.pageAttached = true
                f.navigator.load(f.tabs.currentTab!!.url)
            }
            runCurrent()
            f.navigator.navigate("https://requested.example/")
            scripts.complete(Unit)
            runCurrent()
            assertNotSame(departing, f.view)
            assertNull(shadowOf(departing).lastLoadedUrl)
            assertEquals("https://requested.example/", shadowOf(f.view).lastLoadedUrl)
            assertEquals("https://requested.example/", f.tabs.currentTab!!.url)
        } finally {
            if (f.view !== departing) f.view.destroy()
            departing.destroy(); f.tabs.cleanup()
        }
    }

    @Test fun oldPageControlsCannotReplaceThePendingTabRestore() = runTest {
        val scripts = CompletableDeferred<Unit>()
        val readiness = NavigationReadiness(this, { true }, { true },
            { scripts.isCompleted }, { scripts.await() }, {})
        val f = Fixture(readiness = readiness)
        try {
            shadowOf(f.view).pushEntryToHistory("https://old.example/first")
            shadowOf(f.view).pushEntryToHistory("https://old.example/second")
            f.pageAttached = false
            var restored = false
            readiness.awaitTabScripts { restored = true }
            f.navigator.reload()
            f.navigator.navigateHistory(-1)
            f.navigator.showBackHistory()
            scripts.complete(Unit)
            runCurrent()
            assertTrue(restored)
            assertEquals(0, (f.view as HistoryView).reloads)
            assertEquals(1, f.view.copyBackForwardList().currentIndex)
            assertNull(f.navigator.backHistory)
        } finally { f.view.destroy(); f.tabs.cleanup() }
    }

    @Test fun privacyCleanupCannotRetargetOldHistoryToAnotherTab() = runTest {
        for (operation in listOf("reload", "history")) {
            val privacy = CompletableDeferred<Boolean>()
            val f = Fixture(readiness = NavigationReadiness(this, { privacy.isCompleted }, { privacy.await() },
                { true }, {}, {}))
            try {
                shadowOf(f.view).pushEntryToHistory("https://old.example/first")
                shadowOf(f.view).pushEntryToHistory("https://old.example/second")
                if (operation == "reload") f.navigator.reload() else f.navigator.navigateHistory(-1)
                runCurrent()
                f.tabs.createTab("https://selected.example/")
                privacy.complete(true)
                runCurrent()
                assertEquals(0, (f.view as HistoryView).reloads)
                assertEquals(1, f.view.copyBackForwardList().currentIndex)
                assertEquals("https://selected.example/", f.tabs.currentTab!!.url)
            } finally { f.view.destroy(); f.tabs.cleanup() }
        }
    }

    @Test fun aNavigationReplacingADeferredExitKeepsItsHistory() = runTest {
        val scripts = CompletableDeferred<Unit>()
        val f = Fixture(readiness = NavigationReadiness(this, { true }, { true },
            { scripts.isCompleted }, { scripts.await() }, {}))
        for (url in listOf("https://example.com/first", "https://example.com/second")) {
            f.view.loadUrl(url)
            f.finishNavigation()
        }
        f.navigator.exitSite()
        runCurrent()
        f.navigator.navigate("https://example.com/third")
        runCurrent()
        scripts.complete(Unit)
        runCurrent()
        f.finishNavigation()

        val history = f.view.copyBackForwardList()
        assertEquals(listOf("https://example.com/first", "https://example.com/second", "https://example.com/third"),
            (0 until history.size).map { history.getItemAtIndex(it).url })
        assertTrue(f.view.canGoBack())
        assertTrue(f.state.canGoBack)
    }

    @Test fun anUnconsumedIncomingNavigationContinuesOnANewWindowWithoutReplaying() = runTest {
        val url = "https://incoming.example/article"
        var retained: String? = url
        val privacy = CompletableDeferred<Boolean>()
        val oldScope = TestScope(testScheduler)
        val old = Fixture(readiness = NavigationReadiness(oldScope, { privacy.isCompleted }, { privacy.await() },
            { true }, {}, {}))
        old.tabs.currentTab!!.url = "https://existing.example/"
        old.navigator.openIncoming(url) { retained = null }
        runCurrent()
        assertTrue(old.newTabs.isEmpty())
        oldScope.cancel()
        // Host destruction cancels the lambda but not the retained immutable request.
        assertEquals(url, retained)

        val current = Fixture()
        current.tabs.currentTab!!.url = "https://existing.example/"
        try {
            current.navigator.openIncoming(requireNotNull(retained)) { retained = null }
            assertNull(retained)
            assertEquals(listOf(url), current.newTabs)
            runCurrent()
            assertEquals(listOf(url), current.newTabs)
        } finally {
            old.tabs.cleanup(); old.view.destroy()
            current.tabs.cleanup(); current.view.destroy()
        }
    }

    @Test fun onlyViewAndSendIntentsWithNonblankTextNavigate() {
        assertEquals("https://example.com", PageNavigator.intentNavigationText(
            Intent(Intent.ACTION_VIEW, "https://example.com".toUri())))
        assertEquals("shared text", PageNavigator.intentNavigationText(
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "  shared text  ")))
        assertNull(PageNavigator.intentNavigationText(Intent(Intent.ACTION_MAIN)))
        assertNull(PageNavigator.intentNavigationText(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "  ")))
    }
}
