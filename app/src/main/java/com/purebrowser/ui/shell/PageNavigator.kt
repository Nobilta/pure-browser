package com.purebrowser.ui.shell

import android.content.Intent
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.purebrowser.core.NavigationPolicy
import com.purebrowser.core.NavigationReadiness
import com.purebrowser.core.NavigationTarget
import com.purebrowser.core.UrlUtils
import com.purebrowser.search.SearchEngine
import com.purebrowser.tabs.TabManager

/**
 * Coordinates URL/search requests, page history and links handed in by other apps.
 * WebView and tab accessors always resolve the current page/profile; none is retained across
 * a tab switch or renderer replacement. Page cleanup and site configuration remain with the host.
 */
internal class PageNavigator(
    private val state: BrowserState,
    private val webView: () -> WebView,
    private val tabs: () -> TabManager,
    private val searchEngine: () -> SearchEngine,
    private val homeUrl: () -> String,
    private val documentEpoch: () -> Long,
    private val readiness: NavigationReadiness,
    private val prepareNavigation: (String) -> Unit,
    private val importUserScript: (String) -> Boolean,
    private val openExternal: (String) -> Unit,
    private val startDownload: (String) -> Unit,
    private val openNewTab: (String) -> Unit,
    private val clearHistoryAfterNavigation: () -> Unit,
    private val onRequestContextChanged: (String) -> Unit = {},
    private val isCurrentPage: () -> Boolean = { true },
) {
    var backHistory by mutableStateOf<List<BackHistoryEntry>?>(null)
        private set
    private var backHistoryEpoch = 0L
    private var backHistoryTabId: String? = null
    private var backHistoryView: WebView? = null
    /** Absolute history index and URL saved for each offered offset. */
    private var backHistoryTargets: Map<Int, Pair<Int, String>> = emptyMap()

    fun load(url: String, isRedirect: Boolean = false) {
        if (readiness.awaitPrivacy { load(url, isRedirect) }) return
        if (awaitPageScripts(allowTabRestore = true) { load(url, isRedirect) }) return
        loadReady(url, isRedirect)
    }

    /** Continue one rewritten link with Chromium's observed Referer and navigation setup. */
    fun loadObserved(url: String, referer: String?) {
        if (!UrlUtils.isHttpUrl(url)) return
        if (readiness.awaitPrivacy { loadObserved(url, referer) }) return
        if (awaitPageScripts(allowTabRestore = true) { loadObserved(url, referer) }) return
        prepareNavigation(url)
        loadReady(url, referer = referer)
    }

    private fun loadReady(url: String, isRedirect: Boolean = false, referer: String? = null) {
        val tab = tabs().currentTab
        tab?.mediaNavigation = tab?.mediaNavigation?.follow(url, isRedirect = false)
            ?.let { if (isRedirect) it else it.forLoad() }
        val headers = if (referer != null && UrlUtils.isHttpUrl(referer)) mapOf("Referer" to referer)
            else tab?.mediaNavigation?.headersFor(url).orEmpty()
        onRequestContextChanged(url)
        state.onNavigationRequested(url)
        if (headers.isEmpty()) webView().loadUrl(url) else webView().loadUrl(url, headers)
    }

    fun reload() {
        if (!isCurrentPage()) return
        if (awaitPagePrivacy(::reload)) return
        if (awaitPageScripts(action = ::reload)) return
        val view = webView()
        val url = view.url ?: state.currentUrl
        if (tabs().currentTab?.mediaNavigation?.matches(url) == true) {
            loadReady(url)
            return
        }
        state.onNavigationRequested(view.url ?: state.currentUrl)
        view.reload()
    }

    /**
     * The document a pull-to-refresh gesture was armed on. The WebView is compared by identity,
     * so a replacement renderer or another tab cannot be reloaded by the old gesture's release.
     */
    class PullRefreshStart internal constructor(
        internal val tabId: String,
        internal val view: WebView,
        internal val epoch: Long,
        internal val url: String,
    )

    /** Captures the current document when the finger goes down; null while a load is in flight. */
    fun pullRefreshStart(): PullRefreshStart? {
        if (state.hasOngoingNavigation || !isCurrentPage()) return null
        val tab = tabs().currentTab ?: return null
        return PullRefreshStart(tab.id, webView(), documentEpoch(), state.currentUrl)
    }

    /** Reloads only the document captured at press; a late release after any change is dropped. */
    fun reloadFromPull(start: PullRefreshStart?) {
        if (start == null || state.hasOngoingNavigation || !isCurrentPage()) return
        val tab = tabs().currentTab ?: return
        if (tab.id != start.tabId || webView() !== start.view ||
            documentEpoch() != start.epoch || state.currentUrl != start.url) return
        reload()
    }

    fun navigateHistory(offset: Int) = navigateHistory(offset, expectedIndex = null, expectedUrl = null)

    private fun navigateHistory(offset: Int, expectedIndex: Int?, expectedUrl: String?) {
        if (!isCurrentPage()) return
        if (awaitPagePrivacy { navigateHistory(offset, expectedIndex, expectedUrl) }) return
        if (awaitPageScripts { navigateHistory(offset, expectedIndex, expectedUrl) }) return
        val view = webView()
        if (!view.canGoBackOrForward(offset)) return
        val history = view.copyBackForwardList()
        val index = history.currentIndex + offset
        val target = history.getItemAtIndex(index) ?: return
        // A deferred privacy/script wait can allow same-document history edits. Only the
        // record the dialog captured may run; a moved list is refreshed instead.
        if (expectedUrl != null && (index != expectedIndex || target.url.orEmpty() != expectedUrl)) {
            showBackHistory()
            return
        }
        tabs().currentTab?.discardSnapshotsForNavigation(target.url)
        state.onNavigationRequested(target.url)
        view.goBackOrForward(offset)
    }

    fun navigate(input: String) = navigate(input, clearHistory = false)

    private fun navigate(input: String, clearHistory: Boolean, onFinished: (() -> Unit)? = null) {
        if (readiness.awaitPrivacy(onFinished) { navigate(input, clearHistory, onFinished) }) return
        if (awaitPageScripts(allowTabRestore = true, onDiscard = onFinished) {
            navigate(input, clearHistory, onFinished)
        }) return
        when (val target = NavigationPolicy.resolve(input, searchEngine())) {
            is NavigationTarget.Load -> {
                if (importUserScript(target.url)) {
                    onFinished?.invoke()
                    return
                }
                tabs().currentTab?.apply {
                    suppressHomeDashboard = false
                    // A late provider response must not replace the user's new destination.
                    if (localDocumentUri != null) {
                        localDocumentUri = null
                        localSubpagePath = null
                        title = ""
                    }
                    discardSnapshotsForNavigation(target.url)
                }
                prepareNavigation(target.url)
                if (clearHistory) clearHistoryAfterNavigation()
                loadReady(target.url)
                tabs().let { manager ->
                    manager.currentTab?.url = target.url
                    manager.notifyChanged()
                }
                onFinished?.invoke()
            }
            is NavigationTarget.External -> {
                openExternal(target.url)
                onFinished?.invoke()
            }
            is NavigationTarget.Download -> {
                startDownload(target.url)
                onFinished?.invoke()
            }
        }
    }

    private fun awaitPagePrivacy(action: () -> Unit): Boolean {
        val view = webView()
        val tab = tabs().currentTab
        val epoch = documentEpoch()
        val deferred = readiness.awaitPrivacy {
            if (webView() === view && tabs().currentTab === tab && documentEpoch() == epoch) action()
        }
        return deferred || webView() !== view || tabs().currentTab !== tab || documentEpoch() != epoch
    }

    private fun awaitPageScripts(
        allowTabRestore: Boolean = false,
        onDiscard: (() -> Unit)? = null,
        action: () -> Unit,
    ): Boolean {
        val view = webView()
        val tab = tabs().currentTab
        val epoch = documentEpoch()
        val waitingForTab = allowTabRestore && !isCurrentPage()
        fun stillCurrent() = tabs().currentTab === tab &&
            (waitingForTab || (webView() === view && documentEpoch() == epoch))
        val deferred = readiness.awaitScripts(onDiscard) {
            if (stillCurrent()) action() else onDiscard?.invoke()
        }
        val replaced = !stillCurrent()
        if (!deferred && replaced) onDiscard?.invoke()
        return deferred || replaced
    }

    fun goHome() = navigate(homeUrl())

    fun isHomeDocument(url: String): Boolean =
        url == ABOUT_BLANK || UrlUtils.sameNavigationUrl(url, homeUrl())

    /** Reuse an empty/home tab; preserve an existing page otherwise. */
    fun openIncoming(text: String, onFinished: (() -> Unit)? = null) {
        if (readiness.awaitPrivacy(onFinished) { openIncoming(text, onFinished) }) return
        if (importUserScript(text)) {
            onFinished?.invoke()
            return
        }
        val manager = tabs()
        when (val target = NavigationPolicy.resolve(text, searchEngine())) {
            is NavigationTarget.External -> {
                openExternal(target.url)
                onFinished?.invoke()
            }
            is NavigationTarget.Download -> {
                startDownload(target.url)
                onFinished?.invoke()
            }
            is NavigationTarget.Load -> {
                // At cold start the restored tab's URL is already in the manager while the
                // WebView is still catching up, so state.currentUrl alone is not enough to
                // decide whether this is a fresh tab.
                val current = if (isHomeDocument(state.currentUrl)) manager.currentTab?.url.orEmpty()
                else state.currentUrl
                // A pinned local document can still be waiting for its provider at cold start.
                if (manager.currentTab?.localDocumentUri == null && (isHomeDocument(current) || current.isBlank())) {
                    navigate(target.url, clearHistory = false, onFinished = onFinished)
                } else {
                    openNewTab(target.url)
                    onFinished?.invoke()
                }
            }
        }
    }

    fun showBackHistory() {
        if (!isCurrentPage()) return
        val view = webView()
        val history = view.copyBackForwardList()
        backHistoryEpoch = documentEpoch()
        backHistoryTabId = tabs().currentTab?.id
        backHistoryView = view
        backHistoryTargets = (history.currentIndex - 1 downTo 0).take(64).associate { index ->
            val item = history.getItemAtIndex(index)
            (index - history.currentIndex) to (index to item.url.orEmpty())
        }
        backHistory = (history.currentIndex - 1 downTo 0).take(64).map { index ->
            val item = history.getItemAtIndex(index)
            BackHistoryEntry(index - history.currentIndex, item.title.orEmpty(), item.url.orEmpty())
        }
    }

    fun selectBackHistory(offset: Int) {
        val saved = backHistoryTargets[offset]
        val tabId = backHistoryTabId
        val view = backHistoryView ?: return dismissBackHistory()
        val epoch = backHistoryEpoch
        dismissBackHistory()
        saved ?: return
        val tab = tabs().currentTab
        if (tab == null || tab.id != tabId || webView() !== view || documentEpoch() != epoch) return
        val history = view.copyBackForwardList()
        val target = history.getItemAtIndex(history.currentIndex + offset)
        // The dialog shows records captured at open time. Same-document history edits can
        // insert, replace or remove entries while it is up; only a matching record may run.
        if (target == null || history.currentIndex + offset != saved.first || target.url.orEmpty() != saved.second) {
            if (isCurrentPage() && tabs().currentTab?.id == tabId && webView() === view &&
                documentEpoch() == epoch) showBackHistory()
            return
        }
        navigateHistory(offset, expectedIndex = saved.first, expectedUrl = saved.second)
    }

    fun dismissBackHistory() {
        backHistory = null
        backHistoryTargets = emptyMap()
        backHistoryView = null
        backHistoryTabId = null
    }

    fun exitSite() {
        dismissBackHistory()
        navigate(homeUrl(), clearHistory = true)
    }

    companion object {
        private const val ABOUT_BLANK = "about:blank"

        /** A launcher/task switch without text must leave the current page alone. */
        fun intentNavigationText(intent: Intent): String? = when (intent.action) {
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            else -> null
        }?.trim()?.takeIf { it.isNotEmpty() }
    }
}
