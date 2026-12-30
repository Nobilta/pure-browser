package com.purebrowser.core

import android.app.Activity
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.purebrowser.devtools.DevToolsController
import com.purebrowser.download.PageFileDownload
import com.purebrowser.filter.CosmeticFilterRuntime
import com.purebrowser.filter.ElementPicker
import com.purebrowser.filter.FilterController
import com.purebrowser.media.MediaPlaybackTracker
import com.purebrowser.media.MediaTrackerRegistry
import com.purebrowser.site.SiteSettings
import com.purebrowser.site.SiteSettingsRepository
import com.purebrowser.site.SiteOrigin
import com.purebrowser.tabs.PopupSessionStore
import com.purebrowser.tabs.RecentTabStore
import com.purebrowser.userscript.UserScriptRuntime
import com.purebrowser.userscript.UserScriptStore
import kotlinx.coroutines.CoroutineScope

/** Immutable request context read by Chromium's interception thread. */
internal data class WorkerDocument(
    val url: String = com.purebrowser.tabs.TabManager.ABOUT_BLANK,
    val filtering: Boolean = true,
    val mediaNavigation: com.purebrowser.tabs.MediaNavigation? = null,
    val cookies: android.webkit.CookieManager? = null,
    val thirdPartyCookies: Boolean = false,
    val accessSession: com.purebrowser.media.MediaRequestAccess.Session? = null,
)

/** Owns one window's WebViews and their document channels. All lifecycle calls run on main. */
internal class BrowserPageHost(
    activity: Activity,
    onBeforeDestroy: (WebView) -> Unit,
    private val onReleased: (WebView) -> Unit,
) : AutoCloseable {
    constructor(activity: Activity, onReleased: (WebView) -> Unit) : this(activity, {}, onReleased)
    private val pool = WebViewPool(activity, onBeforeDestroy)
    var current by mutableStateOf<WebView?>(null)
        private set
    /** Bumped on every foreground change or suspend detachment so A->B->A within one Compose frame still re-attaches. */
    var attachmentRevision by mutableIntStateOf(0)
        private set
    var ownerTabId by mutableStateOf<String?>(null)
        private set
    var readyTabId: String? = null
    val requests = RequestOwnership()

    /** A fresh view can be on screen while the selected tab is still being restored. */
    fun setForeground(view: WebView?, tabId: String?) {
        val owner = tabId.takeIf { view != null }
        if (view === current && owner == ownerTabId) return
        requests.clear()
        readyTabId = null
        ownerTabId = owner
        current = view
        attachmentRevision++
    }

    fun selectedView(selectedTabId: String?): WebView? =
        current.takeIf { selectedTabId != null && selectedTabId == ownerTabId }

    fun publishDocument(selectedTabId: String?, document: WorkerDocument) {
        requests.publish(selectedView(selectedTabId), document)
    }

    val media = MediaTrackerRegistry()
    val devTools = DevToolsController()
    private val localDocuments = java.util.concurrent.ConcurrentHashMap<WebView, androidx.webkit.WebViewAssetLoader>()

    fun bindLocalDocument(view: WebView, document: com.purebrowser.text.LocalHtmlDocument?) {
        if (document == null) localDocuments.remove(view)
        else localDocuments[view] = document.loader(view.context.applicationContext)
    }

    fun localResponse(view: WebView, request: android.webkit.WebResourceRequest, documentUrl: String): android.webkit.WebResourceResponse? {
        val uri = request.url
        if (!com.purebrowser.text.LocalHtmlDocument.isLocalUrl(uri.toString())) return null
        if (!request.isForMainFrame) {
            // WebView also intercepts iframe requests, without exposing their initiating frame.
            // Require a same-origin source; keeping the binding must only enable local pages/Back.
            val source = request.requestHeaders?.entries?.firstOrNull { it.key.equals("Origin", true) }?.value
                ?: request.observedReferer().orEmpty()
            val origin = SiteOrigin.of(uri.toString())
            if (origin != SiteOrigin.of(documentUrl) || origin != SiteOrigin.of(source)) {
                return com.purebrowser.text.LocalHtmlDocument.missing()
            }
        }
        return localDocuments[view]?.shouldInterceptRequest(uri) ?: com.purebrowser.text.LocalHtmlDocument.missing()
    }

    data class ParkedPage(
        val tab: com.purebrowser.tabs.TabState,
        val view: WebView,
        @Volatile var document: WorkerDocument,
        var settings: SiteSettings,
        var filtering: Boolean,
        var loading: Boolean = true,
        var failure: PageFailure? = null,
        var certificateError: Boolean = false,
        var clearHistory: Boolean = false,
        var pendingPrevious: String? = null,
    ) {
        @Volatile var background = false
        fun acceptsDocumentCallback(url: String) =
            !tab.reloadOnSelect &&
                (!UrlUtils.sameNavigationUrl(url, pendingPrevious) || UrlUtils.sameNavigationUrl(url, document.url))
    }

    val parked = RecentTabStore<ParkedPage> { page ->
        page.background = false
        discard(page.view)
    }
    val popups = PopupSessionStore<ParkedPage>()

    fun resident(tabId: String): ParkedPage? = popups[tabId] ?: parked.peek(tabId)

    fun tabIdOf(view: WebView): String? = if (view === current) ownerTabId
        else parked.idOf { it.view === view } ?: popups.idOf { it.view === view }

    private fun releasePopup(page: ParkedPage) {
        page.background = false
        if (page.view !== current) discard(page.view)
    }

    fun removePopup(tabId: String) { popups.remove(tabId)?.let(::releasePopup) }

    fun retainTabs(ids: Set<String>) {
        parked.retain(ids)
        popups.retain(ids).forEach(::releasePopup)
    }

    fun clearResidents(beforeBackgroundPopupRelease: (ParkedPage) -> Unit = {}) {
        popups.clear().forEach { page ->
            if (page.view !== current) beforeBackgroundPopupRelease(page)
            releasePopup(page)
        }
        parked.clear()
    }

    enum class RendererLoss { SELECTED, AWAITING_SELECTION, BACKGROUND, RELEASED }

    /** One renderer can back several WebViews. Release only the instance named by this callback. */
    fun releaseRenderer(view: WebView, selectedTabId: String?, beforeForegroundRelease: () -> Unit = {}): RendererLoss {
        if (view === current) {
            val selected = selectedView(selectedTabId) === view
            beforeForegroundRelease()
            discard(view)
            return if (selected) RendererLoss.SELECTED else RendererLoss.AWAITING_SELECTION
        }
        val id = tabIdOf(view)
        if (id != null && parked.peek(id)?.view === view) parked.remove(id) else discard(view)
        if (id != null) ownerTabId?.let { popups.releaseIfUnlinked(it)?.background = false }
        return if (id != null) RendererLoss.BACKGROUND else RendererLoss.RELEASED
    }

    // Slots are assigned before installation, so a failed setup closes every channel it created.
    private class Runtime {
        var historyRecorded = false
        var passwords: com.purebrowser.password.PasswordRuntime? = null
        var scripts: UserScriptRuntime? = null
        var cosmetic: CosmeticFilterRuntime? = null
        var picker: ElementPicker? = null
        var files: PageFileDownload? = null
    }
    private val runtimes = mutableMapOf<WebView, Runtime>()
    private val popupTransfers = mutableMapOf<WebView, AutoCloseable>()

    fun acquire(configure: (WebView) -> Unit, evict: () -> Boolean): WebView = acquireWithMemoryRecovery(
        create = pool::acquireFresh,
        configure = { view -> runtimes[view] = Runtime(); configure(view) },
        discard = ::discard,
        evict = evict,
    )

    /** Attach every channel before the first document or Chromium popup transport arrives. */
    fun install(
        view: WebView,
        scope: CoroutineScope,
        scripts: UserScriptStore,
        filter: FilterController,
        sites: SiteSettingsRepository,
        isPrivate: () -> Boolean,
        fileListener: PageFileDownload.Listener,
        passwords: com.purebrowser.password.PasswordController,
        onMediaSignal: (WebView, MediaPlaybackTracker, MediaPlaybackTracker.Signal) -> Unit,
        scriptHost: com.purebrowser.userscript.UserScriptHost = com.purebrowser.userscript.UserScriptHost.NONE,
    ) {
        val runtime = runtimes.getValue(view)
        // Install browser-internal and userscript runtimes before CosmeticFilterRuntime so they
        // capture pristine JSON.parse and setTimeout before adblock scriptlets wrap them.
        val cosmeticRuntime = CosmeticFilterRuntime(view, filter, sites)
        UserScriptRuntime(view, scripts, scope, isPrivate, scriptHost,
            afterRegistrationChange = cosmeticRuntime::refreshBootstrapRegistration).also {
            runtime.scripts = it
            it.install()
        }
        media.install(view, onMediaSignal)
        ElementPicker(view).also { runtime.picker = it; it.install() }
        PageFileDownload(view).also {
            runtime.files = it
            it.listener = fileListener
            it.install()
            it.startScript()
        }
        com.purebrowser.password.PasswordRuntime(view, passwords).also {
            runtime.passwords = it
            it.install()
            it.setEnabled(passwords.enabled)
        }
        cosmeticRuntime.also {
            runtime.cosmetic = it
            it.install()
        }
        devTools.attach(view)
    }

    fun clearPasswordSession() { runtimes.values.forEach { it.passwords?.clearSession() } }

    fun applyPasswordAutofill(enabled: Boolean) {
        runtimes.values.forEach { it.passwords?.setEnabled(enabled) }
    }

    fun scriptsFor(view: WebView) = runtimes[view]?.scripts
    fun cosmeticFor(view: WebView) = runtimes[view]?.cosmetic
    fun pickerFor(view: WebView) = runtimes[view]?.picker
    fun filesFor(view: WebView) = runtimes[view]?.files
    fun onTabClosed(tabId: String) {
        runtimes.values.forEach { it.scripts?.onTabClosed(tabId) }
        removePopup(tabId)
    }

    /** The same document can commit in the foreground and finish in a parked tab. */
    fun markHistoryRecorded(view: WebView): Boolean {
        val runtime = runtimes[view] ?: return false
        if (runtime.historyRecorded) return false
        runtime.historyRecorded = true
        return true
    }

    fun onDocumentChanged(view: WebView, url: String) {
        runtimes[view]?.historyRecorded = false
        runtimes[view]?.passwords?.onDocumentChanged()
        filesFor(view)?.onDocumentChanged()
        scriptsFor(view)?.onDocumentChanged(url)
        cosmeticFor(view)?.onDocumentChanged(url)
    }

    fun onPageFinished(view: WebView, url: String) {
        scriptsFor(view)?.onPageFinished(url)
        cosmeticFor(view)?.refresh(url)
    }

    fun prepareForPopup(view: WebView) {
        runtimes[view]?.passwords?.prepareForPopup()
        media.trackerOf(view)?.prepareForPopup()
        scriptsFor(view)?.prepareForPopup()
        cosmeticFor(view)?.prepareForPopup()
        filesFor(view)?.prepareForPopup()
    }

    fun holdForPopup(opener: WebView, popup: WebView) {
        popupTransfers[popup] = pool.holdForPopup(opener, popup)
    }

    fun onPopupContentsAttached(view: WebView, attach: Boolean) {
        try {
            if (attach && pool.owns(view)) {
                runtimes[view]?.passwords?.onPopupContentsAttached()
                media.trackerOf(view)?.onPopupContentsAttached()
                scriptsFor(view)?.onPopupContentsAttached()
                filesFor(view)?.onPopupContentsAttached()
                cosmeticFor(view)?.onPopupContentsAttached()
            }
        } finally {
            // A destroyed Activity still receives transport completion; native teardown waits for it.
            popupTransfers.remove(view)?.close()
        }
    }

    fun suspend(view: WebView, onRendererGone: (WebView, Boolean) -> Unit) {
        com.purebrowser.reader.ReaderMode.onPageStarted(view)
        (view as? BrowserWebView)?.keepMediaOnWindowHidden = false
        media.trackerOf(view)?.setSuspended(true)
        view.onPause()
        view.webViewClient = ParkedWebViewClient(onRendererGone)
        (view.parent as? ViewGroup)?.removeView(view)
        attachmentRevision++
    }

    /** Detach channels before wiping a private profile or destroying its native contents. */
    fun detach(view: WebView) {
        val runtime = runtimes.remove(view) ?: return
        popups.idOf { it.view === view }?.let { popups.remove(it)?.background = false }
        com.purebrowser.reader.ReaderMode.onPageStarted(view)
        onReleased(view)
        devTools.detach(view)
        localDocuments.remove(view)
        runtime.passwords?.close()
        runtime.scripts?.close()
        runtime.cosmetic?.close()
        media.remove(view)?.close()
        runtime.picker?.dispose()
        runtime.files?.close()
    }

    fun discard(view: WebView) {
        if (current === view) requests.clear()
        detach(view)
        if (current === view) setForeground(null, null)
        pool.discard(view)
    }

    override fun close() {
        requests.clear()
        clearResidents()
        runtimes.keys.toList().forEach(::detach)
        devTools.close()
        pool.close()
        setForeground(null, null)
    }
}
