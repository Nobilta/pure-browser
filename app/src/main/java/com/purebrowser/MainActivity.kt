package com.purebrowser

import androidx.core.content.edit
import androidx.core.graphics.createBitmap
import com.purebrowser.core.observedReferer

import com.purebrowser.R
import com.purebrowser.site.*
import com.purebrowser.data.BookmarkDocuments
import com.purebrowser.ui.library.BookmarkImportDialog
import com.purebrowser.ui.library.BookmarkExportDialog
import kotlin.coroutines.resume
import com.purebrowser.ui.settings.SiteSettingsSheet
import com.purebrowser.ui.settings.ManagedSitesSheet
import com.purebrowser.ui.settings.WebsitePermissionDialog
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import android.Manifest
import android.app.ActivityManager
import android.content.Intent
import android.content.res.Configuration
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.net.http.SslError
import android.util.Log
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import com.purebrowser.ui.translate.TranslationResultDialog
import com.purebrowser.ui.translate.TranslationSheetMode
import com.purebrowser.ui.translate.TranslationSheet
import com.purebrowser.ui.menu.MoreToolsSheet
import com.purebrowser.ui.shell.WelcomeDialog
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.JsResult
import android.webkit.JsPromptResult
import android.webkit.ConsoleMessage
import android.webkit.PermissionRequest
import android.webkit.SafeBrowsingResponse
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnAttach
import androidx.core.view.doOnDetach
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.purebrowser.core.BrowserChromeClient
import com.purebrowser.core.BrowserWebViewClient
import com.purebrowser.core.ConsoleLogLevel
import com.purebrowser.core.ConsoleLogStore
import com.purebrowser.core.ExternalIntentHandler
import com.purebrowser.core.ExternalTargets
import com.purebrowser.print.PagePrinter
import com.purebrowser.reader.ReaderMode
import com.purebrowser.core.ExternalNavigationGate
import com.purebrowser.core.RendererRecovery
import com.purebrowser.core.PageFailure
import com.purebrowser.core.NavigationPolicy
import com.purebrowser.core.NavigationTarget
import com.purebrowser.core.PageFailureKind
import com.purebrowser.ui.shell.ExternalAppDialog
import com.purebrowser.ui.shell.DownloadBlockDialog
import com.purebrowser.ui.shell.BackHistoryDialog
import com.purebrowser.ui.shell.FeedbackMessage
import com.purebrowser.ui.shell.FeedbackQueue
import com.purebrowser.core.NavigationReadiness
import com.purebrowser.ui.shell.PageNavigator
import com.purebrowser.tabs.BrowserSessionState.PendingLaunch
import com.purebrowser.tabs.BrowserSessionState.IncognitoResult
import com.purebrowser.download.DownloadTransferService
import com.purebrowser.ui.shell.PageNavigator.Companion.intentNavigationText
import com.purebrowser.core.UrlUtils
import com.purebrowser.core.classifyResourceType
import com.purebrowser.core.WebViewConfig
import com.purebrowser.core.BrowserPageHost.ParkedPage
import com.purebrowser.core.WorkerDocument
import com.purebrowser.core.ParkedWebViewClient
import com.purebrowser.core.DefaultBrowser
import com.purebrowser.core.PageContextTarget
import com.purebrowser.core.PageContextMenuController
import com.purebrowser.dlna.CastController
import com.purebrowser.filter.BlockRules
import com.purebrowser.filter.ElementPicker
import com.purebrowser.filter.FilterController
import com.purebrowser.filter.FilterSubscriptions
import com.purebrowser.filter.PageHide
import com.purebrowser.userscript.UserScriptStore
import com.purebrowser.media.MediaCandidateStore
import com.purebrowser.media.MediaPlaybackTracker
import com.purebrowser.media.FullscreenVideoView
import com.purebrowser.data.BrowserPreferences
import com.purebrowser.data.ThemeMode
import com.purebrowser.data.BrowserPreferencesRepository
import com.purebrowser.core.PlaybackSpeed
import com.purebrowser.search.SearchEngine
import com.purebrowser.search.SearchEngineManager
import com.purebrowser.search.SearchEngineKind
import com.purebrowser.search.UrlOrSearch
import com.purebrowser.media.MediaSniffer
import com.purebrowser.privacy.PrivacyMode
import com.purebrowser.privacy.BrowsingDataCleaner
import com.purebrowser.privacy.ClearDataRequest
import com.purebrowser.privacy.ClearDataType
import com.purebrowser.privacy.DataProfile
import com.purebrowser.ui.shell.ClearBrowsingDataDialog
import com.purebrowser.home.HomeRepository
import com.purebrowser.home.HomeShortcut
import com.purebrowser.home.ShortcutIconChange
import com.purebrowser.home.ShortcutSaveResult
import com.purebrowser.home.HomepageMode
import com.purebrowser.security.SecurityChecker
import com.purebrowser.ui.shell.SiteInformationSnapshot
import com.purebrowser.tabs.TabManager
import com.purebrowser.tabs.TabState
import com.purebrowser.text.LocalHtmlDocument
import com.purebrowser.text.PlainTextActivity
import com.purebrowser.text.textDocumentIntent
import com.purebrowser.text.acceptsIncomingDocument
import com.purebrowser.text.canReselectHtml
import com.purebrowser.text.isExternalDocument
import com.purebrowser.text.PlainTextMimeTypes
import com.purebrowser.data.BookmarkManager
import com.purebrowser.data.HistoryManager
import com.purebrowser.download.DownloadHandler
import com.purebrowser.download.DownloadSettings
import com.purebrowser.download.DownloadSettingsRepository
import com.purebrowser.data.Bookmark
import com.purebrowser.data.HistoryEntry
import com.purebrowser.ui.shell.BrowserScreen
import com.purebrowser.ui.shell.ElementPickerState
import com.purebrowser.ui.shell.BrowserState
import com.purebrowser.ui.shell.BrowserSheetNavigation
import com.purebrowser.ui.shell.BrowserSheetNavigation.Destination as Sheet
import com.purebrowser.ui.shell.BrowserSheetHost
import com.purebrowser.ui.shell.BrowserExitConfirmation
import com.purebrowser.ui.library.BookmarksSheet
import com.purebrowser.ui.library.HistorySheet
import com.purebrowser.ui.player.CastSheet
import com.purebrowser.ui.menu.MenuSheet
import com.purebrowser.ui.menu.TabsSheet
import com.purebrowser.ui.download.DownloadsSheet
import com.purebrowser.ui.settings.SettingsSheet
import com.purebrowser.ui.settings.FilterSettingsSheet
import com.purebrowser.ui.settings.ScriptEditorExit.Target as ScriptTarget
import com.purebrowser.ui.settings.UserScriptsSheet
import com.purebrowser.ui.shell.BookmarkEditDialog
import com.purebrowser.ui.library.LibraryPager
import com.purebrowser.ui.shell.PageContextSheet
import com.purebrowser.ui.theme.PureBrowserTheme
import com.purebrowser.ui.shell.Dialogs
import java.io.ByteArrayInputStream
import com.purebrowser.ui.devtools.DeveloperTools
import com.purebrowser.ui.devtools.FilterExplanation
import com.purebrowser.ui.library.BookmarkLibrary
import com.purebrowser.ui.qr.QrScannerSheet
import com.purebrowser.ui.shell.Omnibar
import com.purebrowser.ui.shell.SSLErrorDialog
import com.purebrowser.ui.shell.SecurityInfoDialog

/**
 * Hosts the browser.
 *
 * Coordinates navigation, permissions, media, intents and Compose presentation.
 * BrowserPageHost owns WebViews and their document channels; TranslationController
 * owns translation state and asynchronous work. Compose reads [BrowserState] and
 * attaches the current page without taking over its lifecycle.
 *
 * The page host exposes snapshot state. When the renderer dies and the pool hands
 * over a replacement, assigning it to the host updates the UI: the
 * assignment recomposes [BrowserScreen], whose holder reconciliation swaps the instance
 * in. No view manipulation at this level.
 */

class MainActivity : ComponentActivity(),
    BrowserWebViewClient.Listener,
    BrowserChromeClient.Listener,
    com.purebrowser.media.BrowserMediaSession.Owner {

    private lateinit var pages: com.purebrowser.core.BrowserPageHost
    private lateinit var sessionState: com.purebrowser.tabs.BrowserSessionState
    private val dialogs = Dialogs()
    private val rendererRecovery = RendererRecovery()
    private val externalGate = ExternalNavigationGate()
    private data class ExternalPrompt(
        val url: String,
        val origin: String?,
        val epoch: Long,
        val appLabel: String?,
    )
    private var externalPrompt by mutableStateOf<ExternalPrompt?>(null)
    /** The origin whose second consecutive cancel is asking whether to stop asking about its downloads. */
    private var blockPromptOrigin by mutableStateOf<String?>(null)
    private lateinit var filter: FilterController
    private lateinit var customFilter: FilterSubscriptions
    private lateinit var userScripts: UserScriptStore
    private lateinit var privacy: PrivacyMode
    private val dataCleaner by lazy { BrowsingDataCleaner(this) }
    private var showClearData by mutableStateOf(false)
    private val clearingData get() = sessionState.clearingSiteData || sessionState.clearingBrowsingData

    // Two separate tab managers: one for normal mode, one for incognito.
    // tabManager points to whichever is active.
    private lateinit var normalTabManager: TabManager
    private var resumedExternalNavigation: Long? = null
    private lateinit var incognitoTabManager: TabManager
    private lateinit var tabManager: TabManager

    // Bookmarks and history managers
    private lateinit var bookmarkManager: BookmarkManager
    private lateinit var historyManager: HistoryManager
    private lateinit var downloadHandler: DownloadHandler
    private lateinit var downloadFileOpener: com.purebrowser.download.DownloadFileOpener
    /** Download presentation: results become strings here, and a page starts transfers here. */
    private val downloadPresenter by lazy {
        com.purebrowser.download.DownloadPresenter(this, downloadHandler, downloadFileOpener) { message ->
            toast(message)
        }
    }
    /** Confirmation gate for every download request; survives rotation with the session. */
    private val downloadRequests get() = sessionState.downloadRequests
    private lateinit var downloadSettingsRepository: DownloadSettingsRepository
    private var downloadSettings by mutableStateOf(DownloadSettings())
    private lateinit var preferencesRepository: BrowserPreferencesRepository
    private var browserPreferences by mutableStateOf(BrowserPreferences())
    private var readerSession by mutableStateOf<com.purebrowser.reader.ReaderSession?>(null)
    private var readerRequest = 0L
    private var showWelcome by mutableStateOf(false)
    private val translation by lazy {
        com.purebrowser.translate.TranslationController(this, lifecycleScope,
            object : com.purebrowser.translate.TranslationController.Host {
                override val view get() = pages.current
                override val url get() = state.currentUrl
                override val documentEpoch get() = permissionEpoch
                override val ownerTabId get() = pages.ownerTabId
                override val selectedTabId get() = tabManager.currentTab?.id
                override val panelVisible get() = sheet == Sheet.TRANSLATION
                override fun message(text: String) { toast(text) }
                override fun documentAvailable(view: WebView): () -> Boolean {
                    val session = pages.devTools.sessionFor(view)
                    val document = session?.documentId
                    return { document != null && session.isCurrentDocument(document) }
                }
            })
    }
    private val pageArchiveSaver by lazy {
        com.purebrowser.download.PageArchiveSaver(this, downloadRequests, ::toast, ::handleDownloadSubmission)
    }
    private var showUserScripts by mutableStateOf(false)
    private val scriptEditorExit get() = sessionState.scriptEditor
    private lateinit var normalSites: SiteSettingsRepository
    private var privateSites: SiteSettingsRepository?
        get() = sessionState.privateSites
        set(value) { sessionState.privateSites = value }
    private val activeSites get() = if (privacy.isIncognito) privateSites ?: normalSites else normalSites
    private var showSiteOrigin: String?
        get() = sessionState.siteSettingsOrigin
        set(value) { sessionState.siteSettingsOrigin = value }
    private var showManagedSites by mutableStateOf(false)
    private var siteSettingsBusy by mutableStateOf(false)
    private var permissionEpoch by androidx.compose.runtime.mutableLongStateOf(0L)
    private val websitePermissions by lazy {
        WebsitePermissions(lifecycleScope,
            isGranted = { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED },
            launchRuntime = { runtimePermissionLauncher.launch(it) },
            onSaveError = { toast(getString(R.string.site_permission_not_remembered)) })
    }

    private lateinit var bookmarkDocuments: BookmarkDocuments
    private lateinit var bookmarkLibrary: com.purebrowser.ui.library.BookmarkLibrary
    private lateinit var historyLibrary: LibraryPager<HistoryEntry>
    private var currentPageBookmarked by mutableStateOf(false)

    private val state = BrowserState()
    private val navigationReadiness by lazy {
        NavigationReadiness(
            scope = lifecycleScope,
            privacyReady = { !privacy.isTransitioning && !clearingData && !sessionState.pendingPrivateStart && !profileUnavailable },
            preparePrivacy = {
                do {
                    privacy.awaitReady()
                    androidx.compose.runtime.snapshotFlow { clearingData }.first { !it }
                    if (sessionState.pendingPrivateStart) sessionState.awaitIncognitoWrite()
                } while (privacy.isTransitioning || clearingData)
                if (isFinishing || isDestroyed) false else {
                    if (sessionState.pendingPrivateStart) {
                        // A later preference change (import or manual toggle) supersedes the
                        // deferred cold-start intent; only a still-enabled wish enters incognito.
                        if (preferencesRepository.load().incognitoEnabled) {
                            if (performIncognitoSwitch(true, coldStart = true)) sessionState.pendingPrivateStart = false
                        } else sessionState.pendingPrivateStart = false
                    }
                    // Attachment failure shows a retry surface. Keep the accepted launch
                    // queued until retry, replacement, or a manual switch.
                    if (profileUnavailable) androidx.compose.runtime.snapshotFlow { profileUnavailable }.first { !it }
                    !isFinishing && !isDestroyed && !sessionState.pendingPrivateStart
                }
            },
            scriptsReady = { userScripts.initialized && filter.isReady && (application as App).secureDns.settled },
            prepareScripts = {
                (application as App).secureDns.awaitApplied()
                userScripts.initialize()
                if (filter.enabled.value) {
                    customFilter.initialize()
                    filter.awaitReady()
                }
            },
            refreshScripts = { pages.current?.let { pages.scriptsFor(it)?.refresh() } },
        )
    }
    private val navigator by lazy {
        PageNavigator(
            state = state,
            webView = { webView },
            tabs = { tabManager },
            searchEngine = { searchEngine },
            homeUrl = { if (homepageMode == HomepageMode.NAVIGATION) ABOUT_BLANK else homeUrl },
            documentEpoch = { permissionEpoch },
            readiness = navigationReadiness,
            prepareNavigation = { url ->
                prepareForNavigation()
                applySiteSettings(webView, url)
            },
            importUserScript = ::onUserScriptUrl,
            openExternal = { handleExternalNavigation(it, sourcePage = null, hasGesture = true, isMainFrame = true) },
            startDownload = { url ->
                submitDownloadRequest(url, webView.settings.userAgentString, null, null, fromUser = true)
            },
            openNewTab = { openUrlInNewTab(it) },
            clearHistoryAfterNavigation = { clearHistoryOnNextFinish = true },
            onRequestContextChanged = {
                workerDocument = documentFor(it)
                publishOwnership()
                mediaResponseHandoff.retain(workerDocument.mediaNavigation)
            },
            isCurrentPage = { pages.current?.let(::isCurrentWebView) == true },
        )
    }

    /** Video candidates for the current page; cleared on every main-frame navigation. */
    private val media = MediaCandidateStore()
    private var mediaProbeJob: Job? = null
    private val consoleLogs = ConsoleLogStore()
    private val cast: CastController get() = (application as App).castController

    private val sheetNavigation = BrowserSheetNavigation()
    private val sheet get() = sheetNavigation.current?.destination
    private val exitConfirmation = BrowserExitConfirmation(EXIT_CONFIRM_WINDOW_MS)

    /** Non-null while the add-bookmark editor is visible. */
    private var bookmarkDraft: BookmarkDraft? by mutableStateOf(null)

    private data class BookmarkDraft(
        val title: String,
        val url: String,
        val id: Long? = null,
        val addToHome: Boolean = false,
    )

    private var pageContextTarget by mutableStateOf<PageContextTarget?>(null)
    private val pageContextMenu = PageContextMenuController({ it === pages.current }) { target ->
        if (fullscreenView == null) {
            sheetNavigation.clear()
            pageContextTarget = target
        }
    }
    // Homepage settings and user-created navigation tiles.
    private lateinit var homeRepository: HomeRepository
    private val bookmarkHome by lazy { com.purebrowser.data.BookmarkHomeOperations(this, bookmarkManager, homeRepository) }
    private var homepageMode by mutableStateOf(HomepageMode.NAVIGATION)
    private var homeUrl by mutableStateOf("https://www.bing.com")
    private var homeShortcuts by mutableStateOf<List<HomeShortcut>>(emptyList())
    private var restoreLastSession by mutableStateOf(false)
    private var isDefaultBrowser by mutableStateOf(false)
    private lateinit var defaultBrowserLauncher: ActivityResultLauncher<Intent>

    // Search engine setting
    private lateinit var imageSearchEngineManager: SearchEngineManager
    private var imageSearchEngine by mutableStateOf(SearchEngine.IMAGE_BING)
    private var availableImageSearchEngines by mutableStateOf<List<SearchEngine>>(emptyList())
    private lateinit var searchEngineManager: SearchEngineManager
    private var searchEngine by mutableStateOf(SearchEngine.BAIDU)
    private var availableSearchEngines by mutableStateOf<List<SearchEngine>>(emptyList())

    /** In-app feedback; ships to BrowserScreen so the host sits above the toolbar. */
    private val snackbarHostState = SnackbarHostState()
    private val snackbarWindows = com.purebrowser.ui.shell.SnackbarWindows(managedTimeout = true)

    private val feedbackQueue = FeedbackQueue()
    private var feedbackDraining = false
    private val removeparamGuard = com.purebrowser.filter.RemoveparamNavigationGuard()
    private var clearHistoryOnNextFinish = false
    private val popupPages = com.purebrowser.tabs.PopupSessionStore<ParkedPage>()
    private val foregroundClient = BrowserWebViewClient(this)

    private fun residentPage(tab: TabState, view: WebView, document: WorkerDocument) =
        ParkedPage(tab, view, document, activeSites.get(document.url), document.filtering && filter.enabled.value)

    private fun disposePopupPage(page: ParkedPage) {
        page.background = false
        pages.discard(page.view)
    }

    /** HTTP and document state continue while only foreground UI/media ownership is suspended. */
    private fun continueBackgroundLoad(page: ParkedPage) {
        page.background = true
        ReaderMode.onPageStarted(page.view)
        val view = page.view
        (view as? com.purebrowser.core.BrowserWebView)?.keepMediaOnWindowHidden = false
        pages.media.trackerOf(view)?.let { it.pauseAll(); it.setSuspended(true) }
        view.webViewClient = com.purebrowser.core.PopupWebViewClient(object : com.purebrowser.core.PopupWebViewClient.Listener {
            override fun isAlive() = page.background
            override fun onStarted(url: String) {
                if (!page.acceptsDocumentCallback(url)) return
                // Chromium can emit a late onPageStarted for its own error document after onError.
                if (page.failure != null && UrlUtils.sameNavigationUrl(url, page.failure?.url)) return
                page.pendingPrevious = null
                ReaderMode.onPageStarted(view)
                downloadRequests.startDocument(page.tab.id)
                // The popup’s old document is going away with its blob: addresses, so a
                // transfer reading one of them has to end here just as it does for the main frame.
                pages.onDocumentChanged(view, url)
                pages.devTools.sessionFor(view)?.onDocumentStarted(url)
                page.loading = true
                page.failure = null
                page.certificateError = false
                if (url != ABOUT_BLANK) page.tab.suppressHomeDashboard = false
                updateBackgroundDocument(page, url)
            }
            override fun onHistory(url: String) {
                if (page.acceptsDocumentCallback(url)) updateBackgroundDocument(page, url)
            }
            override fun onFinished(url: String) {
                if (url != view.url || !page.acceptsDocumentCallback(url)) return
                page.pendingPrevious = null
                if (page.document.url != url) updateBackgroundDocument(page, url)
                page.loading = false
                if (page.clearHistory) { view.clearHistory(); page.clearHistory = false }
                page.tab.title = LocalHtmlDocument.displayTitle(url, view.title)
                tabManager.notifyChanged()
                val settings = activeSites.get(url)
                if (settings.desktop) WebViewConfig.applyDesktopViewport(view, settings.desktopWidth)
                if (page.failure == null && pages.markHistoryRecorded(view)) addToHistory(url, view.title ?: url)
                // Cleared at the start of the load; see the main frame path.
                pages.devTools.sessionFor(view)?.onPageFinished(url)
                pages.onPageFinished(view, url)
                if (pages.parked.peek(page.tab.id) === page) {
                    if (page.failure == null) {
                        tabManager.saveState(page.tab, view)
                        captureParkedThumbnail(page)
                    } else view.onPause()
                }
            }
            override fun onError(url: String, code: Int, description: String) {
                if (!page.acceptsDocumentCallback(url)) return
                val error = com.purebrowser.core.backgroundLoadError(url, code, description)
                if (error == null) {
                    if (UrlUtils.sameNavigationUrl(url, page.document.url)) page.loading = false
                    return
                }
                page.loading = false
                val newDocument = !UrlUtils.sameNavigationUrl(url, page.document.url)
                if (newDocument) {
                    page.tab.suppressHomeDashboard = false
                    page.certificateError = false
                    updateBackgroundDocument(page, url)
                }
                page.failure = error.failure
                page.certificateError = page.certificateError || error.certificateError
            }
            override fun onIntercept(request: WebResourceRequest): WebResourceResponse? {
                val document = page.document
                pages.localResponse(view, request, document.url)?.let { return it }
                val type = classifyResourceType(request)
                val session = pages.devTools.sessionFor(view)
                val id = session?.recordNativeRequest(request, document.url, type)
                val action = filter.evaluate(request, document.url, document.filtering, type, countForPage = false)
                if (action == com.purebrowser.filter.FilterController.FilterAction.ALLOW) return null
                id?.let { session?.markNativeBlocked(it) }
                return filter.stubResponse(action) ?: BLOCKED_RESPONSE
            }
            override fun onGone(view: WebView, crashed: Boolean) = onRenderProcessGone(view, crashed)
        }, foregroundClient)
        // Chrome callbacks retain their source view; foreground-only prompts stay guarded.
        view.webChromeClient = BrowserChromeClient(this, view)
        view.onResume()
        (view.parent as? ViewGroup)?.removeView(view)
    }

    private fun updateBackgroundDocument(page: ParkedPage, url: String) {
        page.document = documentFor(url, page.tab)
        page.settings = activeSites.get(url)
        page.filtering = page.document.filtering && filter.enabled.value
        WebViewConfig.applySiteSettings(page.view, page.settings, browserPreferences.blockThirdPartyCookies)
        page.tab.discardSnapshotsForNavigation(url)
        page.tab.url = url
        tabManager.notifyChanged()
        if (!privacy.isIncognito && restoreLastSession) normalTabManager.scheduleSaveMetadata(this, NORMAL_TABS_PREFS)
    }

    private fun clearResidentTabs() {
        popupPages.clear().forEach { page ->
            page.background = false
            if (page.view !== pages.current) disposePopupPage(page)
        }
        pages.parked.clear()
    }
    private fun pruneResidentTabs() {
        val ids = tabManager.tabs.mapTo(HashSet()) { it.id }
        downloadRequests.retainTabs(ids)
        pages.parked.retain(ids)
        popupPages.retain(ids).forEach(::disposePopupPage)
    }

    /** Frees the least recently parked page. */
    private fun evictOldestParkedPage(): Boolean = pages.parked.evictOldestId() != null

    private var profileUnavailable by mutableStateOf(false)

    private fun retryPrivateProfile() {
        pages.current = acquireFreshPage()
        if (!profileUnavailable) navigationReadiness.restoreAfterProfileRetry(::loadCurrentTab)
    }

    private fun acquireFreshPage(): WebView? = try {
        pages.acquire(::configure, ::evictOldestParkedPage).also { profileUnavailable = false }
    } catch (error: com.purebrowser.privacy.IncognitoProfile.AttachmentException) {
        Log.w("MainActivity", "Private page could not be isolated", error)
        pages.ownerTabId = null
        publishOwnership()
        pages.readyTabId = null
        profileUnavailable = true
        null
    }

    @Volatile private var workerDocument = WorkerDocument()
    private val requestOwnership = com.purebrowser.core.RequestOwnership()
    private fun publishOwnership() {
        if (!::pages.isInitialized || !::tabManager.isInitialized) return
        requestOwnership.publish(pages.current, pages.ownerTabId, tabManager.currentTab?.id, workerDocument)
    }
    private val mediaResponseHandoff = com.purebrowser.media.MediaResponseHandoff()
    private fun documentFor(url: String, tab: TabState? = if (::tabManager.isInitialized) tabManager.currentTab else null): WorkerDocument {
        val navigation = tab?.mediaNavigation?.takeIf { it.matches(url) }
        return WorkerDocument(url, activeSites.get(url).filtering,
            navigation, if (navigation != null) privacy.cookieManagerForCurrentProfile() else null,
            navigation != null && activeSites.get(url).thirdPartyCookies && !browserPreferences.blockThirdPartyCookies,
            (application as App).mediaAccessSession)
    }

    private val webView: WebView
        get() = checkNotNull(pages.current) { "WebView read before onCreate acquired it" }

    /** Fullscreen video state. */
    private var fullscreenView by mutableStateOf<FullscreenVideoView?>(null)
    private var deferredFullscreenExit = false
    private var fullscreenExitJob: Job? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null
    private var pictureInPictureSession = false
    private lateinit var pipController: com.purebrowser.media.PictureInPictureController
    private val systemMedia get() = (application as App).mediaSession

    // Security dialog state
    private var currentCertificateError by mutableStateOf(false)
    private val certificateWarnings get() = (application as App).certificateWarnings
    private val hasCertificateWarning get() = currentCertificateError || certificateWarnings.contains(state.currentUrl)
    private var siteInformation by mutableStateOf<SiteInformationSnapshot?>(null)
    /** The page QR code, shown as a dialog over the browser. */
    private var showPageQr by mutableStateOf(false)
    /** Reader typography; the page itself carries the copy, this one drives the bar and keeps it. */
    private lateinit var readerSpeech: com.purebrowser.reader.ReaderSpeechController
    private var returningFromSpeechSettings = false
    private var speechRequest = 0L
    private var readerStyle by mutableStateOf(com.purebrowser.reader.ReaderStyle())
    private val certificateChallenge = com.purebrowser.security.CertificateChallenge()

    // WebView callbacks that outlive a single stack frame. They are cleared on replacement
    // and teardown so a page cannot receive a result after its tab has gone away.
    private lateinit var fileChooser: com.purebrowser.core.WebFileChooser
    private lateinit var notificationPermissionLauncher: ActivityResultLauncher<String>
    private lateinit var runtimePermissionLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var downloadDirectoryLauncher: ActivityResultLauncher<Uri?>
    private var downloadDirectoryJob: Job? = null
    // The system picker belongs to the window. Only its target tab ID goes into saved state.
    private var pendingLocalHtmlRestoreTabId by mutableStateOf<String?>(null)
    private lateinit var localHtmlFileLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var localHtmlDirectoryLauncher: ActivityResultLauncher<Uri?>
    private lateinit var passwordAccess: com.purebrowser.password.PasswordAccess
    private lateinit var passwordController: com.purebrowser.password.PasswordController
    private lateinit var settingsDocuments: com.purebrowser.backup.SettingsDocuments

    // Developer tools state

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        passwordAccess = com.purebrowser.password.PasswordAccess(this, lifecycleScope, (application as App).passwords, ::toast)
        passwordController = com.purebrowser.password.PasswordController(passwordAccess.store,
            { view -> ::pages.isInitialized && isCurrentWebView(view) && !hasCertificateWarning && !showWelcome && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) },
            { ::privacy.isInitialized && privacy.isIncognito })
        passwordAccess.perform { passwordAccess.initialize() }
        settingsDocuments = com.purebrowser.backup.SettingsDocuments(this, lifecycleScope, {
            if (!privacy.isIncognito && pages.readyTabId == normalTabManager.currentTab?.id) {
                pages.current?.let { view -> normalTabManager.currentTab?.let { normalTabManager.refreshMetadata(it, view) } }
            }
            val snapshot = normalTabManager.captureMetadata()
            withContext(Dispatchers.Default) { normalTabManager.snapshotMetadata(snapshot) }
        }, { toast(it) }, passwordAccess)
        // onResume() is still STARTED while it runs on some APIs. The lifecycle event is the
        // only safe point to deliver an undo that arrived while the window was paused.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                startFeedbackIfResumed()
            }
        }
        registerActivityLaunchers()

        // Edge-to-edge is enforced at targetSdk 35+; opting out is deprecated, so we
        // handle insets rather than fight them. Compose applies them per-bar inside
        // BrowserScreen via WindowInsets.safeDrawing.
        enableEdgeToEdge()

        val app = application as App
        sessionState = androidx.lifecycle.ViewModelProvider(this)[com.purebrowser.tabs.BrowserSessionState::class.java]
        pendingLocalHtmlRestoreTabId = savedInstanceState?.getString(STATE_LOCAL_HTML_RESTORE_TAB)
        app.prepareWebEngine()
        pages = com.purebrowser.core.BrowserPageHost(this, { app.secureDns.detach(it) }, ::onPageReleased)
        filter = app.filterController
        customFilter = app.filterSubscriptions
        userScripts = app.userScripts
        privacy = sessionState.privacy
        normalSites = app.siteSettings
        preferencesRepository = sessionState.preferences
        browserPreferences = loadBrowserPreferences()
        readerStyle = com.purebrowser.reader.ReaderStyle.load(this)
        readerSpeech = com.purebrowser.reader.ReaderSpeechController(applicationContext, systemMedia)
        val welcomePending = com.purebrowser.ui.shell.FirstUsePreferences(this).shouldWelcome(intent)
        showWelcome = savedInstanceState?.getBoolean("welcome_open", welcomePending) ?: welcomePending
        downloadNotificationsEnabled = com.purebrowser.download.DownloadNotificationGuide.isEnabled(this)
        // A persisted incognito wish applies only on a fresh process. An Activity
        // recreation keeps its live session; a cold start always opens a brand-new
        // incognito session — private tabs, cookies and temporary grants are never
        // restored, and the normal tab metadata stays available for the next normal start.
        if (!sessionState.initialized && browserPreferences.incognitoEnabled) {
            if (privacy.isTransitioning) sessionState.pendingPrivateStart = true
            else {
                privateSites = normalSites.privateSession()
                sessionState.beginPrivateSession()
            }
        }

        // Initialize search engine manager
        imageSearchEngineManager = SearchEngineManager(this, SearchEngineKind.IMAGE)
        searchEngineManager = SearchEngineManager(this)
        if (welcomePending) searchEngineManager.initializeWelcomeEngine()
        searchEngine = searchEngineManager.getCurrentEngine()
        availableSearchEngines = searchEngineManager.getAvailableEngines()
        imageSearchEngine = imageSearchEngineManager.getCurrentEngine()
        availableImageSearchEngines = imageSearchEngineManager.getAvailableEngines()

        homeRepository = HomeRepository(this)
        homeRepository.loadSettings().let { settings ->
            homepageMode = settings.mode
            homeUrl = settings.fixedUrl
            restoreLastSession = settings.restoreLastSession
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val shortcuts = homeRepository.loadShortcuts()
            withContext(Dispatchers.Main) { homeShortcuts = shortcuts }
        }

        // Initialize both tab managers
        normalTabManager = sessionState.normalTabs
        val initialIntent = intent
        val restore = if (sessionState.initialized) null else lifecycleScope.async {
            val migrationPrefs = getSharedPreferences("package_migration", MODE_PRIVATE)
            val migratedTabs = migrationPrefs.getBoolean("restore_tabs", false)
            normalTabManager.restoreMetadata(this@MainActivity, NORMAL_TABS_PREFS, restore = restoreLastSession || migratedTabs)
            if (migratedTabs) migrationPrefs.edit { remove("restore_tabs") }
            sessionState.initialized = true
        }
        // A recreated Activity in this process retains its tabs. A fresh process follows
        // the startup preference even when Android retained the task's old saved state.
        if (savedInstanceState?.getString(STATE_PROCESS_SESSION) == PROCESS_SESSION) {
            val names = savedInstanceState.getStringArrayList(STATE_SHEET_ROUTES).orEmpty()
            val keys = savedInstanceState.getLongArray(STATE_SHEET_KEYS) ?: longArrayOf()
            val routes = if (names.size == keys.size) names.mapIndexedNotNull { index, name ->
                runCatching { BrowserSheetNavigation.Route(keys[index], Sheet.valueOf(name)) }.getOrNull()
            } else emptyList()
            sheetNavigation.restore(routes.takeIf { it.size == names.size }.orEmpty())
            showUserScripts = sheet != Sheet.USER_SCRIPTS && savedInstanceState.getBoolean(STATE_USER_SCRIPTS_OPEN)
            showManagedSites = savedInstanceState.getBoolean(STATE_MANAGED_SITES_OPEN)
        }
        incognitoTabManager = sessionState.privateTabs
        tabManager = if (privacy.isIncognito) incognitoTabManager else normalTabManager

        // Bookmark and history storage is process-scoped: a settings import writes into it after
        // this window may be gone, and closing the repositories here released the database under
        // the running import. See App.bookmarks.
        bookmarkManager = (application as App).bookmarks
        historyManager = (application as App).history
        bookmarkLibrary = com.purebrowser.ui.library.BookmarkLibrary(lifecycleScope, bookmarkManager) {
            toast(getString(R.string.library_update_failed))
        }
        historyLibrary = LibraryPager(lifecycleScope, HistoryEntry::id) { query, limit, offset ->
            // Incognito lists this session's own visits; the database is never read there.
            if (privacy.isIncognito) {
                val sessionHistory = sessionState.privateHistory
                if (query.isBlank()) sessionHistory.getAllHistory(limit, offset)
                else sessionHistory.searchHistory(query, limit, offset)
            } else if (query.isBlank()) historyManager.getAllHistory(limit, offset)
            else historyManager.searchPage(query, limit, offset)
        }
        // A restored sheet is composed from the saved route, not by the menu click that normally
        // performs the first page load. Without this it shows an empty library until the user
        // closes and reopens it or types a query.
        val restoredDestinations = sheetNavigation.routes.mapTo(HashSet()) { it.destination }
        if (Sheet.BOOKMARKS in restoredDestinations) bookmarkLibrary.search("")
        if (Sheet.HISTORY in restoredDestinations) historyLibrary.search("")
        downloadSettingsRepository = DownloadSettingsRepository(this)
        downloadSettings = downloadSettingsRepository.load()
        // The retained browser session owns the request and unanswered offer.
        sessionState.checkForStartupUpdate(browserPreferences.autoCheckUpdates)
        pipController = com.purebrowser.media.PictureInPictureController(this,
            { pages.current?.let(pages.media::trackerOf) }, { fullscreenView },
            { browserPreferences.video.backgroundPlayback })
        downloadHandler = app.downloadHandler

        pages.current = acquireFreshPage()
        publishOwnership()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                sessionState.incognitoResults.collect { result ->
                    if (result == null || isFinishing || isDestroyed) return@collect
                    sessionState.consumeIncognitoResult()
                    browserPreferences = loadBrowserPreferences()
                    when (result) {
                        is IncognitoResult.Saved -> {
                            // A later settings import may have superseded the saved wish.
                            if (browserPreferences.incognitoEnabled == result.target) {
                                applyIncognitoWish(result.target, result.previousWish, imported = false)
                            }
                        }
                        is IncognitoResult.Finished -> result.message?.let { toast(getString(it)) }
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                sessionState.exitResults.collect { result ->
                    when (result) {
                        null -> Unit
                        com.purebrowser.tabs.BrowserSessionState.ExitResult.FAILED -> {
                            sessionState.consumeExitResult()
                            exiting = false
                            toast(getString(R.string.clear_data_failed))
                        }
                        com.purebrowser.tabs.BrowserSessionState.ExitResult.FINISH -> {
                            sessionState.consumeExitResult()
                            finishExitWindow()
                        }
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                // A picker result can arrive on start, before a cold session has restored its tab IDs.
                restore?.await()
                sessionState.localHtmlOpenResults.collect {
                    val results = sessionState.consumeLocalHtmlOpenResults()
                    if (results.any { it.userInitiated && it.owner !== tabManager }) toast(getString(R.string.local_html_open_cancelled))
                    for (result in results) {
                        val targetId = result.targetTabId
                        if (tabManager !== result.owner) continue
                        val document = result.document
                        if (document == null) {
                            if (result.userInitiated) toast(getString(R.string.local_html_open_failed))
                            continue
                        }
                        if (targetId != null) {
                            val target = normalTabManager.tabs.firstOrNull {
                                it.id == targetId && it.pinned && it.localDocumentUri != null
                            } ?: continue
                            // Renew persistable permission on every accepted user reselection, even
                            // when another pinned tab already references the same URI.
                            if (result.userInitiated && restoreLastSession) {
                                TabManager.retainLocalHtmlGrant(this@MainActivity, document.uri)
                            }
                            val targetUrl = result.subpagePath?.let { document.subpageUrl(it) } ?: document.url
                            target.localHtml = document
                            target.localDocumentUri = null
                            target.localSubpagePath = null
                            target.url = targetUrl
                            target.title = LocalHtmlDocument.displayName(targetUrl).ifBlank { document.name }
                            target.savedState = null
                            target.favicon = null
                            target.thumbnail = null
                            target.mediaNavigation = null
                            tabManager.notifyChanged()
                            if (tabManager.currentTab?.id == targetId) loadCurrentTab()
                            if (restoreLastSession) persistNormalSession(savePageHistory = false)
                            continue
                        }
                        val current = tabManager.currentTab
                        val reuseHome = current != null && current.localDocumentUri == null &&
                            (current.url.isBlank() || navigator.isHomeDocument(current.url))
                        if (reuseHome) {
                            current!!.url = document.url
                            current.title = document.name
                            current.savedState = null
                            current.favicon = null
                            current.thumbnail = null
                            current.mediaNavigation = null
                            tabManager.notifyChanged()
                        } else {
                            saveCurrentTab()
                            tabManager.createTab(document.url, title = document.name)
                        }
                        tabManager.currentTab!!.localHtml = document
                        dismissIncomingNavigationSurfaces()
                        loadCurrentTab()
                    }
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                sessionState.localHtmlDirectoryResult.collect { result ->
                    if (result == null) return@collect
                    sessionState.consumeLocalHtmlDirectoryResult()
                    val current = tabManager.currentTab
                    val opened = current?.localHtml
                    if (result.saved && current?.reloadOnSelect == true && opened?.uri == result.document.uri &&
                        opened.sameOrigin(state.currentUrl)) {
                        current.reloadOnSelect = false
                        if (current.url != state.currentUrl) {
                            if (!webView.canGoBack()) clearHistoryOnNextFinish = true
                            state.onPageStarted(current.url)
                            applySiteSettings(webView, current.url)
                            navigator.load(current.url)
                        } else {
                            navigator.reload()
                        }
                    }
                    if (tabManager.tabs.none { it.localHtml === result.document }) return@collect
                    when (result.failure) {
                        null -> toast(getString(R.string.local_html_folder_selected))
                        LocalHtmlDocument.DirectoryFailure.NOT_FOUND -> if (isLocalHtmlOwner(result.document)) {
                            snackbar(
                                getString(R.string.local_html_folder_not_found),
                                actionLabel = getString(R.string.local_html_retry_folder),
                                ownerTabId = tabManager.currentTab?.id,
                            ) { requestLocalHtmlDirectory(result.document) }
                        }
                        LocalHtmlDocument.DirectoryFailure.TOO_SHALLOW -> if (isLocalHtmlOwner(result.document)) {
                            snackbar(
                                getString(R.string.local_html_folder_too_shallow),
                                actionLabel = getString(R.string.local_html_retry_folder),
                                ownerTabId = tabManager.currentTab?.id,
                            ) { requestLocalHtmlDirectory(result.document) }
                        }
                        LocalHtmlDocument.DirectoryFailure.UNAVAILABLE -> toast(getString(R.string.local_html_folder_unavailable))
                    }
                }
            }
        }

        // Register the fallback before Compose, including when restoring open settings.
        setUpBackHandling()
        lifecycleScope.launch {
            restore?.await()
            // Restore before exposing an editable stack or handling an incoming URL.
            navigationReadiness.restoreInitialTab(::loadCurrentTab)
            setContent { BrowserContent() }
            val pending = sessionState.pendingLaunch
            sessionState.pendingLaunch = null
            // A newer intent delivered while the tabs were restoring supersedes the launch URL.
            when {
                pending != null -> openValidatedIntent(pending)
                sessionState.pendingExternalNavigation != null -> resumePendingExternalNavigation()
                savedInstanceState == null || (restore != null &&
                    savedInstanceState.getString(STATE_PROCESS_SESSION) == PROCESS_SESSION) -> handleIntent(initialIntent)
            }
            // Import can finish with no window. Only the resumed owner may consume it,
            // after its startup read can no longer replace the imported tabs.
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                app.importOutcome.collect { outcome ->
                    if (outcome == null) return@collect
                    if (profileUnavailable) androidx.compose.runtime.snapshotFlow { profileUnavailable }.first { !it }
                    val tabs = if ("tabs" in outcome.result.applied) {
                        outcome.importedTabs ?: normalTabManager.readMetadata(this@MainActivity, NORMAL_TABS_PREFS)
                    } else null
                    if (app.importOutcome.value !== outcome) return@collect
                    app.consumeImportOutcome(outcome)
                    reportImportedSettings(outcome, tabs)
                }
            }
        }
    }

    /** Composition stays in the Activity window; repositories and presentations keep their owners. */
    @androidx.compose.runtime.Composable
    private fun BrowserContent() {
        val app = application as App

        PureBrowserTheme(themeMode = browserPreferences.theme) {
        androidx.compose.runtime.CompositionLocalProvider(
            com.purebrowser.ui.shell.LocalSnackbarHostState provides snackbarHostState,
            com.purebrowser.ui.shell.LocalSnackbarWindows provides snackbarWindows,
        ) {
            com.purebrowser.ui.shell.SnackbarAutoDismiss(snackbarHostState)
            val localOriginDocument = tabManager.currentTab?.localHtml?.takeIf { it.sameOrigin(state.currentUrl) }
            val localDocument = localOriginDocument?.takeIf { it.matches(state.currentUrl) }
            LaunchedEffect(localOriginDocument, sessionState.pendingLocalHtmlDirectory) {
                val document = localOriginDocument ?: return@LaunchedEffect
                if (document.directoryPrompted || document.resourceTree != null || sessionState.pendingLocalHtmlDirectory != null) return@LaunchedEffect
                repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    document.needsDirectory.first { it != null }
                    delay(120)
                    if (!document.directoryPrompted && sessionState.pendingLocalHtmlDirectory == null &&
                        isLocalHtmlOwner(document, automatic = true)) {
                        document.directoryPrompted = true
                        val needsParent = document.neededUpLevels.value > 0
                        val ownerTabId = tabManager.currentTab?.id
                        snackbar(
                            message = getString(if (needsParent) R.string.local_html_needs_parent_folder else R.string.local_html_needs_folder),
                            actionLabel = getString(if (needsParent) R.string.local_html_choose_parent_action else R.string.local_html_choose_folder_action),
                            ownerTabId = ownerTabId,
                            onAction = { requestLocalHtmlDirectory(document, automatic = true) },
                        )
                    }
                }
            }
            val lightSystemBars = MaterialTheme.colorScheme.surface.luminance() > 0.5f
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = lightSystemBars
                    isAppearanceLightNavigationBars = lightSystemBars
                }
            }
            if (profileUnavailable) {
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()) {
                    com.purebrowser.ui.shell.PrivateProfileRecovery(
                        onRetry = ::retryPrivateProfile,
                        onLeave = { setIncognitoEnabled(false) },
                    )
                    com.purebrowser.ui.shell.SwipeDismissSnackbarHost(snackbarHostState,
                        modifier = androidx.compose.ui.Modifier.align(androidx.compose.ui.Alignment.BottomCenter)
                            .safeDrawingPadding().padding(16.dp))
                }
                return@CompositionLocalProvider
            }
            dialogs.Render()
            if (showWelcome) {
                WelcomeDialog(
                    isDefaultBrowser = isDefaultBrowser,
                    searchEngine = searchEngine,
                    searchEngines = availableSearchEngines,
                    bottomAddressBar = browserPreferences.bottomAddressBar,
                    onSearchEngine = { engine ->
                        searchEngineManager.setCurrentEngine(engine)
                        searchEngine = engine
                    },
                    onBottomAddressBar = { bottom ->
                        browserPreferences = saveChangedBrowserPreferences(
                            browserPreferences, browserPreferences.copy(bottomAddressBar = bottom),
                        )
                    },
                    onImportSettings = settingsDocuments::importFile,
                    onSetDefaultBrowser = ::requestDefaultBrowser,
                    onDismiss = ::dismissWelcome,
                    passwords = passwordAccess,
                )
            }
            translation.selectionOriginal?.let { original ->
                TranslationResultDialog(
                    original = original,
                    translated = translation.selectionTranslated,
                    busy = translation.selectionBusy,
                    error = translation.selectionError,
                    onCopy = { copyToClipboard(it) },
                    onDismiss = translation::dismissSelection,
                )
            }
            LaunchedEffect(Unit) {
                if (preferencesRepository.clearScopeDamaged) toast(getString(R.string.clear_scope_damaged), important = true)
            }
            val cleanupState by privacy.cleanupState.collectAsState()
            if (cleanupState == com.purebrowser.privacy.PrivacyCleanupBarrier.State.FAILED) {
                com.purebrowser.ui.shell.PrivacyCleanupRecovery(
                    recovery = privacy.recovery,
                    attempt = privacy.cleanupAttempt,
                    modernDeletion = dataCleaner.supportsCompleteDeletion,
                    onRetry = privacy::retryCleanup,
                    onRepairSites = privacy::repairSites,
                    onReplaceScope = privacy::replaceCleanupScope,
                    onExitBrowser = ::finish,
                )
            }
            val startupOffer by sessionState.startupUpdateOffer.collectAsState()
            startupOffer?.let { offered ->
                com.purebrowser.ui.settings.UpdatePanel(
                    onDismiss = { sessionState.dismissStartupUpdateOffer() },
                    offered = offered,
                    installAfterDownload = true,
                )
            }
            LaunchedEffect(sessionState.siteDataResult) {
                sessionState.siteDataResult?.let { (origin, success) ->
                    sessionState.consumeSiteDataResult()
                    if (success && showSiteOrigin == origin) {
                        showSiteOrigin = null
                        sheetNavigation.current?.takeIf { it.destination == Sheet.SITE_SETTINGS }?.let(::dismissSheet)
                    }
                    toast(getString(if (success) R.string.clear_data_done else R.string.clear_data_failed))
                }
            }
            LaunchedEffect(sessionState.browsingDataResult) {
                sessionState.browsingDataResult?.let { message ->
                    sessionState.consumeBrowsingDataResult()
                    historyLibrary.refresh()
                    showClearData = false
                    toast(getString(message))
                }
            }
            if (showClearData) ClearBrowsingDataDialog(privacy.isIncognito && !privacy.hasRealIsolation,
                dataCleaner.supportsCompleteDeletion, clearingData, browserPreferences.clearScope, browserPreferences.clearOnExit,
                onSettingsChange = { scope, onExit ->
                    browserPreferences = saveChangedBrowserPreferences(browserPreferences,
                        browserPreferences.copy(clearScope = scope, clearOnExit = onExit))
                }, onClear = ::clearBrowsingData, onDismiss = { showClearData = false })
            if (showPageQr) {
                com.purebrowser.ui.shell.QrCodeDialog(
                    url = state.currentUrl,
                    onCopy = ::copyToClipboard,
                    onDismiss = { showPageQr = false },
                )
            }
            // The download confirmation; the request behind it lives in memory only.
            downloadRequests.pending.collectAsState().value?.let { confirmation ->
                androidx.compose.runtime.key(confirmation) {
                    val cancel: () -> Unit = {
                        if (downloadRequests.pending.value === confirmation) {
                            downloadRequests.rejectPending()?.let { blockPromptOrigin = it }
                        }
                    }
                    if (confirmation.isDuplicate) {
                        com.purebrowser.ui.download.DownloadAgainDialog(
                            onConfirm = {
                                if (downloadRequests.pending.value === confirmation) {
                                    confirmDownloadRequest(
                                        retryResponse = confirmation.request.response?.unavailable?.value != null,
                                        filename = confirmation.request.filename,
                                    )
                                }
                            },
                            onCancel = cancel,
                        )
                    } else {
                        com.purebrowser.ui.download.DownloadConfirmDialog(
                            request = confirmation.request,
                            isNewCopy = confirmation.isNewCopy,
                            directory = confirmation.directory,
                            settings = downloadSettings,
                            onConfirm = { retryResponse, filename, destination ->
                                if (downloadRequests.pending.value === confirmation) {
                                    confirmDownloadRequest(retryResponse, filename, destination)
                                }
                            },
                            onCancel = cancel,
                        )
                    }
                }
            }
            // Asked on the cancel path itself, never inside a download dialog.
            blockPromptOrigin?.let { origin ->
                DownloadBlockDialog(origin, privacy.isIncognito) { block ->
                    blockPromptOrigin = null
                    if (block) blockDownloadsFor(origin) else downloadRequests.forgetCancelledOrigin(origin)
                }
            }
            externalPrompt?.let { prompt ->
                ExternalAppDialog(prompt.origin, prompt.appLabel, UrlUtils.schemeOf(prompt.url), privacy.isIncognito) { allow, remember ->
                    externalPrompt = null
                    val repository = activeSites
                    lifecycleScope.launch {
                        if (prompt.epoch != permissionEpoch) return@launch
                        if (remember && prompt.origin != null) try {
                            repository.update(prompt.origin) { it.copy(externalApps = if (allow) SitePermission.ALLOW else SitePermission.BLOCK) }
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            toast(getString(R.string.site_save_failed))
                        }
                        if (allow && prompt.epoch == permissionEpoch) launchExternalUrl(prompt.url)
                    }
                }
            }
            navigator.backHistory?.let { entries ->
                BackHistoryDialog(entries, onSelect = navigator::selectBackHistory,
                    onExitSite = navigator::exitSite, onDismiss = navigator::dismissBackHistory)
            }
            val speechState by readerSpeech.state.collectAsState()
            val speechControls: @androidx.compose.runtime.Composable () -> Unit = {
                if (speechState.documentId != null) com.purebrowser.ui.shell.ReaderSpeechBar(speechState,
                    onOpen = { sheetNavigation.open(Sheet.READER_SPEECH) },
                    onPlayingChange = readerSpeech::setPlaying, onStop = readerSpeech::clear)
            }
            val mediaSnapshot by media.state.collectAsState()
            val activeSheetEntry = sheetNavigation.current
            // The window policy follows exactly the state that decides it; the
            // effect runs on a change of any of these, never per recomposition.
            LaunchedEffect(
                browserPreferences.browserFullscreenEnabled,
                state.isChromeRevealed,
                state.isOmnibarFocused,
                state.isFindBarVisible,
                fullscreenView,
                activeSheetEntry,
            ) { applyWindowInsetsPolicy() }
            val activeSheet = activeSheetEntry?.destination
            androidx.compose.runtime.DisposableEffect(activeSheet) {
                cast.setVisible(activeSheet == Sheet.CAST)
                onDispose {
                    pages.devTools.sessionFor(pages.current)?.setNetworkVisible(false)
                    consoleLogs.setVisible(false)
                    if (activeSheet == Sheet.CAST) { cast.setVisible(false); cast.cancel() }
                }
            }
            LaunchedEffect(pages.current) { passwordController.clearPage() }
            LaunchedEffect(Unit) {
                passwordAccess.store.state.map { it.ready && it.enabled }.distinctUntilChanged()
                    .collect(pages::applyPasswordAutofill)
            }
            val pendingFile = tabManager.currentTab?.takeIf { it.localDocumentUri != null }
            val openingFile = pendingFile != null && (pendingFile.id in sessionState.openingLocalHtmlTabs ||
                pendingLocalHtmlRestoreTabId == pendingFile.id)
            BrowserScreen(
                state = state,
                webView = webView,
                webViewAttachmentRevision = pages.attachmentRevision,
                onNavigate = navigator::navigate,
                onBack = { navigateBackAcrossTabs() },
                onBackLongPress = navigator::showBackHistory,
                onForward = { navigator.navigateHistory(1) },
                onHome = navigator::goHome,
                onReloadOrStop = {
                    if (state.isLoading) {
                        tabManager.currentTab?.mediaNavigation?.loadId?.cancelled = true
                        webView.stopLoading()
                        state.onLoadStopped()
                    } else navigator.reload()
                },
                onMenu = { if (sheet == null) openSheet(Sheet.MENU) },
                onScanQr = { openSheet(Sheet.QR_SCANNER) },
                onTabs = {
                    if (pages.readyTabId != null || (visiblePreviewTab != null && visiblePreviewTab == pages.ownerTabId)) {
                        captureCurrentThumbnail()
                    }
                    openSheet(Sheet.TABS)
                },
                tabCount = tabManager.count,
                isCurrentTabPinned = tabManager.isCurrentTabPinned,
                localHtmlRestoring = openingFile,
                localHtmlNeedsReselection = pendingFile != null && !openingFile,
                onReselectLocalHtml = ::reselectPinnedLocalHtml,
                isVideoFullscreen = fullscreenView != null,
                translationVisible = !translation.closing &&
                    (translation.sessionActive || translation.pageTranslated || translation.hasPending),
                translationTranslating = translation.sessionActive && !translation.complete,
                onStopTranslation = translation::restore,
                onRestoreTranslation = translation::restore,
                mediaCount = mediaSnapshot.count,
                onCast = {
                    pages.media.trackerOf(webView)?.probe()
                    openSheet(Sheet.CAST)
                    cast.search()
                },
                showHomeDashboard = pendingFile == null && homepageMode == HomepageMode.NAVIGATION &&
                    state.currentUrl == ABOUT_BLANK && !tabManager.isCurrentTabHomeSuppressed,
                homeShortcuts = homeShortcuts,
                onOpenHomeShortcut = { shortcut -> navigator.navigate(shortcut.url) },
                onSaveHomeShortcut = ::saveHomeShortcut,
                onRemoveHomeShortcut = ::removeHomeShortcut,
                onAddHomeShortcut = { openBookmarkEditor(addToHome = true) },
                onFindQueryChange = { query ->
                    if (query.isEmpty()) {
                        webView.clearMatches()
                    } else {
                        webView.findAllAsync(query)
                    }
                },
                onFindNext = { webView.findNext(true) },
                onFindPrevious = { webView.findNext(false) },
                onFindClose = {
                    webView.clearMatches()
                    state.hideFindBar()
                },
                elementPicker = elementPicker,
                onPickerParent = { pickerOwner?.let { view -> pages.pickerFor(view)?.step(towardsParent = true) } },
                onPickerChild = { pickerOwner?.let { view -> pages.pickerFor(view)?.step(towardsParent = false) } },
                onPickerBlock = { if (inspectPicking) inspectPickedElement() else blockPickedElement(it) },
                inspectPicking = inspectPicking,
                onPickerCancel = ::stopElementPicker,
                isIncognito = privacy.isIncognito,
                onRetryPage = ::retryFailedPage,
                onNewTab = { createNewTab() },
                bottomAddressBar = browserPreferences.bottomAddressBar,
                fixedTopBar = browserPreferences.fixedTopBar,
                swipeTabs = browserPreferences.swipeTabs,
                pullToRefresh = browserPreferences.pullToRefresh && sheet == null &&
                    fullscreenView == null && readerSession == null && !showWelcome,
                onPullRefreshStart = { navigator.pullRefreshStart() },
                onPullToRefresh = { navigator.reloadFromPull(it as? PageNavigator.PullRefreshStart) },
                isBrowserFullscreen = browserPreferences.browserFullscreenEnabled,
                onContinueFullscreen = { applyWindowInsetsPolicy() },
                onExitBrowserFullscreen = { setBrowserFullscreenEnabled(false) },
                onSwitchTab = { delta -> switchToTab(tabManager.currentIndex + delta) },
                onSecurityClick = ::showSiteInformation,
                onOpenSiteSettings = SiteOrigin.of(state.currentUrl)?.let { origin -> ({ showSiteOrigin = origin }) },
                bookmarkManager = bookmarkManager,
                historyManager = historyManager,
                searchEngine = searchEngine,
                onlineSuggestionsEnabled = browserPreferences.onlineSuggestionsEnabled(privacy.isIncognito),
                suggestionProvider = (application as App).searchSuggestionProvider,
                onOmnibarSearch = { query -> navigator.navigate(searchEngine.buildSearchUrl(query)) },
                certificateError = hasCertificateWarning,
                snackbarHostState = snackbarHostState,
                suppressSnackbar = readerSession != null || (sheet != null && !inspectPicking),
                speechControls = speechControls.takeIf { speechState.documentId != null },
            )

            readerSession?.let { session ->
                com.purebrowser.ui.shell.ReaderScreen(session, readerStyle, isDarkUi(),
                    onStyleChange = ::changeReaderStyle, onSpeech = ::openReaderSpeech,
                    onShare = { shareUrl(session.url) },
                    onSave = {
                        pageArchiveSaver.save(session.view, session.document.title, privacy.isIncognito) { readerSession === session }
                    },
                    onPrint = {
                        if (!PagePrinter.print(this, session.view, session.document.title)) toast(getString(R.string.print_unavailable))
                    }, onDismiss = ::closeReader, speech = speechState, speechControls = speechControls)
            }

            BrowserSheetHost(
                sheetNavigation,
                snackbarHostState = snackbarHostState,
                hidden = inspectPicking,
                onDismissStack = ::dismissSheetStack,
            ) { entry ->
                // The outline the page draws is the app's own accent, so a pick reads as part of
                // the browser rather than as something the page put there. Both of these have to
                // be read while a composition is available: the action they belong to runs later,
                // from a click, with no composition to read the theme or the density from.
                val pickerAccent = MaterialTheme.colorScheme.primary.toArgb()
                // Dp, not pixels: the page measures itself in CSS pixels, which are dp, while the
                // device is measured in pixels — the two differ by the screen density.
                val pickerInset = PICKER_BAR_INSET.value.toInt()
                when (entry.destination) {
                    Sheet.MENU -> MenuSheet(
                        mediaCount = mediaSnapshot.count,
                        hasCastSession = cast.state.collectAsState().value.connected != null,
                        siteTitle = state.pageTitle.orEmpty(),
                        siteUrl = state.currentUrl,
                        hasCertificate = { webView.certificate != null },
                        onOpenSiteSettings = SiteOrigin.of(state.currentUrl)?.let { origin -> ({ if (sheetNavigation.push(entry, Sheet.SITE_SETTINGS)) showSiteOrigin = origin }) },
                        siteIcon = androidx.compose.runtime.remember(tabManager, tabManager.currentIndex, tabManager.revision) {
                            tabManager.currentTab?.favicon
                        },
                        siteHost = if (LocalHtmlDocument.isLocalUrl(state.currentUrl)) getString(R.string.local_html_file)
                            else UrlUtils.hostOf(state.currentUrl).orEmpty(),
                        securityLevel = SecurityChecker.getSecurityLevel(state.currentUrl, hasCertificateWarning),
                        onToggleReader = { sheetAction(entry, ::toggleReaderMode) },
                        onShowSiteInfo = { sheetAction(entry, ::showSiteInformation) },
                        onOpenMedia = {
                            if (sheetNavigation.push(entry, Sheet.CAST)) {
                                pages.media.trackerOf(webView)?.probe()
                                cast.search()
                            }
                        },
                        onBlockElement = { sheetAction(entry) { startElementPicker(accent = pickerAccent, bottomInset = pickerInset) } },
                        onShowPageQr = { sheetAction(entry) { showPageQr = true } },
                        isIncognito = privacy.isIncognito,
                        isFilterEnabled = currentSiteFilteringEnabled(),
                        globalFilterEnabled = filter.enabled.collectAsState().value,
                        blockedCount = filter.blockedCount.collectAsState().value,
                        isDesktopMode = state.isDesktopMode,
                        isBrowserFullscreen = browserPreferences.browserFullscreenEnabled,
                        isCurrentPageBookmarked = currentPageBookmarked,
                        canUsePageActions = UrlUtils.isHttpUrl(state.currentUrl),
                        isLocalPage = LocalHtmlDocument.isLocalUrl(state.currentUrl),
                        isTranslateActive = translation.pageActive,
                        onSharePage = { if (UrlUtils.isHttpUrl(state.currentUrl)) shareUrl(state.currentUrl) },
                        onToggleIncognito = { sheetAction(entry, ::toggleIncognito) },
                        onToggleFilter = { enabled ->
                            if (sheetNavigation.isCurrent(entry)) {
                                if (!filter.enabled.value) sheetNavigation.push(entry, Sheet.FILTER_SETTINGS)
                                else SiteOrigin.of(state.currentUrl)?.let { origin ->
                                    saveSiteSettings(origin) { it.copy(filtering = enabled) }
                                }
                            }
                        },
                        onToggleDesktopMode = { sheetAction(entry, ::toggleDesktopMode) },
                        onToggleBrowserFullscreen = { target ->
                            // The menu closes first, then the immersive state takes the screen.
                            sheetAction(entry) { setBrowserFullscreenEnabled(target) }
                        },
                        onOpenFind = { sheetAction(entry) { state.showFindBar() } },
                        onOpenTranslation = {
                            if (sheetNavigation.push(entry, Sheet.TRANSLATION)) translation.clearError()
                        },
                        onOpenMoreTools = { sheetNavigation.push(entry, Sheet.MORE_TOOLS) },
                        onOpenBookmarks = {
                            if (sheetNavigation.push(entry, Sheet.BOOKMARKS) && bookmarkLibrary.query.isNotEmpty()) {
                                bookmarkLibrary.search("")
                            }
                        },
                        onOpenHistory = {
                            if (sheetNavigation.push(entry, Sheet.HISTORY) && historyLibrary.query.isNotEmpty()) {
                                historyLibrary.search("")
                            }
                        },
                        onOpenDownloads = {
                            sheetNavigation.push(entry, Sheet.DOWNLOADS)
                        },
                        onOpenSettings = {
                            sheetNavigation.push(entry, Sheet.SETTINGS)
                        },
                        onToggleBookmark = {
                            if (!sheetNavigation.isCurrent(entry)) Unit
                            else if (currentPageBookmarked) {
                                removeCurrentPageFromBookmarks()
                            } else {
                                openBookmarkEditor()
                            }
                        },
                        onExit = { sheetAction(entry, ::exitBrowser) },
                        onDismiss = { dismissSheet(entry) },
                    )

                    Sheet.CAST -> CurrentCastPicker(onDismiss = { dismissSheet(entry) })

                    Sheet.TABS -> TabsSheet(
                        tabs = tabManager.tabs,
                        currentIndex = tabManager.currentIndex,
                        isIncognito = privacy.isIncognito,
                        incognitoFallback = privacy.isIncognito && !privacy.hasRealIsolation,
                        revision = tabManager.revision,
                        onSelectTab = { id ->
                            sheetAction(entry) { switchToTab(tabManager.tabs.indexOfFirst { it.id == id }) }
                        },
                        onCloseTab = { id ->
                            closeTab(tabManager.tabs.indexOfFirst { it.id == id })
                        },
                        onTogglePin = { id ->
                            togglePinTab(tabManager.tabs.indexOfFirst { it.id == id })
                        },
                        onNewTab = { sheetAction(entry, ::createNewTab) },
                        onCloseAll = { sheetAction(entry, ::closeAllTabs) },
                        onCloseFiltered = ::closeFilteredTabs,
                        onDismiss = { dismissSheet(entry) },
                    )

                    Sheet.BOOKMARKS -> BookmarksSheet(
                        library = bookmarkLibrary,
                        onImport = bookmarkDocuments::importFile,
                        onExport = bookmarkDocuments::exportFile,
                        transferBusy = bookmarkDocuments.busy,
                        bookmarks = bookmarkLibrary.entries,
                        query = bookmarkLibrary.query,
                        loading = bookmarkLibrary.loading,
                        hasMore = bookmarkLibrary.hasMore,
                        error = bookmarkLibrary.error,
                        onQueryChange = bookmarkLibrary::search,
                        onLoadMore = bookmarkLibrary::loadMore,
                        onOpenNewTab = { url -> sheetAction(entry) { openUrlInNewTab(url) } },
                        onCopy = ::copyToClipboard,
                        homepageUrls = homeShortcuts.mapTo(mutableSetOf()) { it.url },
                        onAddToHome = ::addBookmarkToHome,
                        onEditBookmark = { bookmark ->
                            if (sheetNavigation.isCurrent(entry)) {
                                bookmarkDraft = BookmarkDraft(bookmark.title, bookmark.url, bookmark.id)
                            }
                        },
                        onSelectBookmark = { url ->
                            sheetAction(entry) { navigator.navigate(url) }
                        },
                        onDeleteBookmark = ::removeBookmark,
                        onDeleteBookmarks = ::deleteBookmarks,
                        onDismiss = { dismissSheet(entry) },
                    )

                    Sheet.HISTORY -> HistorySheet(
                        history = historyLibrary.entries,
                        query = historyLibrary.query,
                        loading = historyLibrary.loading,
                        hasMore = historyLibrary.hasMore,
                        error = historyLibrary.error,
                        onQueryChange = historyLibrary::search,
                        onLoadMore = historyLibrary::loadMore,
                        onOpenNewTab = { url -> sheetAction(entry) { openUrlInNewTab(url) } },
                        onCopy = ::copyToClipboard,
                        onSelectHistory = { url ->
                            sheetAction(entry) { navigator.navigate(url) }
                        },
                        onDeleteHistory = { ids ->
                            val sessionHistory = sessionState.privateHistory
                            val incognito = privacy.isIncognito
                            updateLibrary({
                                if (incognito) sessionHistory.removeHistory(ids) else historyManager.removeHistory(ids)
                            }, ::loadHistory)
                        },
                        onClearAll = {
                            dialogs.confirm(this, getString(R.string.history_clear),
                                getString(R.string.history_clear_confirm), destructive = true) { confirmed ->
                                if (confirmed) {
                                    // The list the user confirmed belongs to this mode: a private
                                    // session clears its own visits and never the database.
                                    val sessionHistory = sessionState.privateHistory
                                    val incognito = privacy.isIncognito
                                    updateLibrary({
                                        if (incognito) sessionHistory.clearAll() else historyManager.clearAll()
                                    }, ::loadHistory)
                                }
                            }
                        },
                        onDismiss = { dismissSheet(entry) },
                    )

                    Sheet.DOWNLOADS -> DownloadsSheet(
                        downloads = downloadPresenter.downloads.collectAsState().value,
                        focusedId = sessionState.downloadFocusId,
                        onFocusConsumed = { sessionState.downloadFocusId = null },
                        onDismiss = { dismissSheet(entry) },
                        onOpenFile = downloadPresenter::openFile,
                        onCancelDownload = downloadPresenter::cancel,
                        onPauseDownload = downloadPresenter::pause,
                        onRetryDownload = downloadPresenter::retry,
                        onCanUpdateLink = downloadPresenter::canUpdateLink,
                        onUpdateLink = { id, url ->
                            downloadPresenter.updateLink(id, url) { target ->
                                val manager = if (privacy.isIncognito) privacy.cookieManagerForCurrentProfile() else null
                                withContext(Dispatchers.IO) { runCatching { checkNotNull(manager).getCookie(target) } }
                            }
                        },
                        onDeleteDownload = downloadPresenter::delete,
                    )

                    Sheet.SETTINGS -> CurrentSettings(entry)

                    Sheet.SITE_SETTINGS -> CurrentSiteSettings(entry)
                    Sheet.READER_SPEECH -> com.purebrowser.ui.shell.ReaderSpeechSheet(readerSpeech,
                        onSystemSettings = { openSpeechSettings(false) },
                        onInstallVoices = { openSpeechSettings(true) }, onDismiss = { dismissSheet(entry) })
                    Sheet.FILTER_SETTINGS -> FilterSettingsSheet(customFilter, filter,
                        onDismiss = { dismissSheet(entry) })
                    Sheet.USER_SCRIPTS -> CurrentUserScripts { dismissSheet(entry) }
                    Sheet.PASSWORDS -> com.purebrowser.ui.password.PasswordManagerSheet(passwordAccess, state.currentUrl, isIncognito = privacy.isIncognito,
                        onSaveForm = passwordController.target?.takeIf { it.kind != "username" }?.let { { passwordController.requestSave() } },
                        onDismiss = { dismissSheet(entry) })
                    Sheet.TRANSLATION -> {
                        val settingsMode = sheetNavigation.routes.dropLast(1).any { it.destination == Sheet.SETTINGS }
                        TranslationSheet(
                            mode = if (settingsMode)
                                TranslationSheetMode.SETTINGS else TranslationSheetMode.PAGE,
                            settings = if (settingsMode)
                                translation.settings else translation.appliedSettings ?: translation.settings,
                            busy = translation.busy || (translation.sessionActive && !translation.complete),
                            progress = translation.progress,
                            pageTranslated = translation.pageTranslated,
                            pageActive = translation.pageActive,
                            error = translation.errorMessage,
                            canResume = translation.canResume,
                            keyStorageError = translation.keyStorageError,
                            settingsReady = translation.settingsReady,
                            onClearUnreadableKeys = translation::clearUnreadableKeys,
                            onSettingsChange = translation::updateSettings,
                            onTranslatePage = translation::translatePage,
                            onResumeTranslation = translation::resumeTranslation,
                            onRestorePage = translation::restore,
                            onCancel = translation::restore,
                            onDismiss = { dismissSheet(entry) },
                            onTranslated = {
                                if (sheetNavigation.close(entry)) exitConfirmation.reset()
                            },
                        )
                    }
                    Sheet.MORE_TOOLS -> MoreToolsSheet(
                        onViewLocalSource = localDocument?.let { document -> {
                            sheetAction(entry) { openTextDocument(document.uri, "text/html", returnToPage = true) }
                        } },
                        hasLocalFolder = localOriginDocument?.resourceTree != null,
                        onChooseLocalFolder = localOriginDocument?.let { document -> {
                            sheetAction(entry) { requestLocalHtmlDirectory(document) }
                        } },
                        canUsePageActions = UrlUtils.isHttpUrl(state.currentUrl),
                        userScriptStatus = currentUserScriptStatus(),
                        onPinWebsite = { sheetAction(entry) {
                            if (LocalHtmlDocument.isLocalUrl(state.currentUrl)) toast(getString(R.string.local_html_session_only))
                            else if (!com.purebrowser.core.WebsiteShortcuts.pin(this, state.currentUrl, state.pageTitle.orEmpty(), tabManager.currentTab?.favicon))
                                toast(getString(R.string.shortcut_unavailable))
                        } },
                        onManageUserScripts = { sheetNavigation.push(entry, Sheet.USER_SCRIPTS) },
                        onScanQr = { sheetNavigation.push(entry, Sheet.QR_SCANNER) },
                        onOpenDeveloperTools = { sheetNavigation.push(entry, Sheet.DEVELOPER_TOOLS) },
                        onClearData = { sheetAction(entry) { showClearData = true } },
                        onPrintPage = { sheetAction(entry, ::printCurrentPage) },
                        onReadAloud = { sheetAction(entry, ::openReaderSpeech) },
                        canReadAloud = UrlUtils.isHttpUrl(state.currentUrl) && !state.isLoading,
                        onSavePage = { sheetAction(entry) {
                            val view = webView
                            val epoch = permissionEpoch
                            pageArchiveSaver.save(view, state.pageTitle.orEmpty(), privacy.isIncognito) {
                                pages.current === view && permissionEpoch == epoch
                            }
                        } },
                        onDismiss = { dismissSheet(entry) },
                    )
                    Sheet.QR_SCANNER -> com.purebrowser.ui.qr.QrScannerSheet(
                        onOpenUrl = { url -> sheetAction(entry) { navigator.navigate(url) } },
                        onDismiss = { dismissSheet(entry) },
                    )
                    Sheet.DEVELOPER_TOOLS -> {
                        // The panel only controls publishing; capture keeps running when it closes.
                        val consoleOwner = pages.current
                        val consoleEntries by consoleLogs.entriesFor(consoleOwner).collectAsState()
                        com.purebrowser.ui.devtools.DeveloperTools(
                            webView = pages.current,
                            devTools = pages.devTools,
                            consoleEntries = consoleEntries,
                            onClearConsole = { consoleLogs.clear(consoleOwner) },
                            onReloadPage = { navigator.reload() },
                            onInspectNode = { startElementPicker(pickerAccent, pickerInset, inspect = true) },
                            filterExplanation = { FilterExplanation(it, filter) },
                            pageUrl = state.currentUrl,
                            onConsoleVisibility = { consoleLogs.setVisible(consoleOwner, it) },
                            onFeedback = { toast(it) },
                            onDismiss = { dismissSheet(entry) }
                        )
                    }
                }
            }

            if (showUserScripts) CurrentUserScripts { showUserScripts = false }

            userScripts.interaction.connections.collectAsState().value.firstOrNull()?.let { request ->
                com.purebrowser.ui.shell.BrowserConfirmDialog(
                    title = getString(R.string.script_connection_title),
                    message = getString(R.string.script_connection_message, request.script, request.host),
                    confirmText = getString(R.string.site_allow),
                    onConfirm = { request.answer(true) }, onDismiss = { request.answer(false) },
                )
            }

            bookmarkDraft?.let { draft ->
                BookmarkEditDialog(
                    initialTitle = draft.title,
                    initialUrl = draft.url,
                    initialAddToHome = draft.addToHome,
                    alreadyOnHome = { input ->
                        val url = UrlOrSearch.resolve(input, searchEngine)
                        homeShortcuts.any { it.url == url }
                    },
                    onSave = ::saveBookmark,
                    isEditing = draft.id != null,
                    onDismiss = {
                        bookmarkDraft = null
                    },
                )
            }

            pageContextTarget?.let { target ->
                PageContextSheet(target,
                    onOpen = { url, background -> openUrlInNewTab(url, background) },
                    onCopy = { url -> copyToClipboard(url) },
                    onShare = { url -> shareUrl(url) },
                    onSaveImage = { url -> downloadImage(url) },
                    onShareImage = { url -> shareImage(url) },
                    onSearchImage = { url -> searchImage(url) },
                    onBlockResource = { rule ->
                        addUserRule(rule, getString(R.string.filter_user_rule_added, subjectOf(rule)))
                    },
                    onBlockHost = { rule ->
                        addUserRule(rule, getString(R.string.filter_user_rule_added, subjectOf(rule)))
                    },
                    onHideHere = { url -> hideImageForNow(url) },
                    onDismiss = { pageContextTarget = null })
            }

            // Every field belongs to the document that was visible when the dialog opened.
            siteInformation?.let { snapshot ->
                com.purebrowser.ui.shell.SecurityInfoDialog(
                    url = snapshot.url,
                    certificate = snapshot.certificate,
                    certificateErrors = snapshot.certificateErrors,
                    certificateError = snapshot.certificateError,
                    onDismiss = ::dismissSiteInformation,
                )
            }

            certificateChallenge.pending?.let { request ->
                val (handler, url, certificate) = request
                com.purebrowser.ui.shell.SSLErrorDialog(
                    url = url,
                    onProceed = {
                        if (certificateChallenge.take(request) != null) {
                            currentCertificateError = true
                            certificateWarnings.remember(url, request.errors)
                            if (certificate != null) app.mediaAccessSession.approveCertificate(url, certificate)
                            val navigation = tabManager.currentTab?.mediaNavigation?.takeIf { it.matches(url) }
                            if (certificate != null && navigation != null) {
                                // Restart through the interceptor to preserve the selected media's headers.
                                handler.cancel()
                                navigation.loadId.nativeRequests = false
                                navigator.load(navigation.url)
                            } else handler.proceed()
                        }
                    },
                    onCancel = { certificateChallenge.cancel(request) },
                )
            }

            // Developer Tools
            if (showManagedSites) {
                val sites by activeSites.entries.collectAsState()
                val sharedSites by normalSites.entries.collectAsState()
                val displayedSites = androidx.compose.runtime.remember(sites, sharedSites, privacy.isIncognito) {
                    activeSites.managedSites()
                }
                val needsRepair by activeSites.needsRepair.collectAsState()
                ManagedSitesSheet(displayedSites, onSelect = { showSiteOrigin = it }, onDismiss = { showManagedSites = false },
                    needsRepair = needsRepair, busy = siteSettingsBusy, onRepair = ::repairSiteSettings)
            }
            if (sheet != Sheet.SITE_SETTINGS) {
                androidx.compose.runtime.key(showSiteOrigin) { CurrentSiteSettings() }
            }
            bookmarkDocuments.preview?.let {
                BookmarkImportDialog(it, bookmarkDocuments.busy, bookmarkDocuments::confirmImport, bookmarkDocuments::dismissPreview)
            }
            bookmarkDocuments.exportResult?.let {
                BookmarkExportDialog(it, bookmarkDocuments::dismissExportResult)
            }
            // Restored sheet windows must be created before the result dialog, or they cover it.
            com.purebrowser.ui.password.PasswordPageDialogs(passwordController, passwordAccess,
                allowSuggestions = sheet == null && fullscreenView == null && !state.isOmnibarFocused)
            settingsDocuments.Dialogs()
            passwordAccess.Dialogs()
            websitePermissions.prompt?.let { WebsitePermissionDialog(it, websitePermissions::respond) }
        }
        }
    }

    @androidx.compose.runtime.Composable
    private fun CurrentUserScripts(onDismiss: () -> Unit) {
        androidx.compose.runtime.key(privacy.isIncognito) {
            UserScriptsSheet(userScripts, scriptEditorExit, ::openAfterScriptEditor, onDismiss,
                pageUrl = state.currentUrl, isIncognito = privacy.isIncognito,
                runningHere = currentUserScriptStatus()?.runningIds.orEmpty(),
                runtime = pages.current?.let { pages.scriptsFor(it) },
                onCommandDismiss = { showUserScripts = false; scriptEditorExit.clear(); sheetNavigation.clear() })
        }
    }

    @androidx.compose.runtime.Composable
    private fun CurrentSettings(entry: BrowserSheetNavigation.Presentation) {
        val secureDnsState by (application as App).secureDns.state.collectAsState()
        SettingsSheet(
            onOpenProject = { url -> sheetAction(entry) { openUrlInNewTab(url) } },
            childOpen = showUserScripts || showManagedSites || showSiteOrigin != null || showClearData,
            restoreLastSession = restoreLastSession,
            onRestoreLastSessionChange = { enabled ->
                restoreLastSession = enabled
                homeRepository.saveRestoreLastSession(enabled)
                persistNormalSession()
            },
            isDefaultBrowser = isDefaultBrowser,
            onSetDefaultBrowser = ::requestDefaultBrowser,
            currentSearchEngine = searchEngine,
            availableSearchEngines = availableSearchEngines,
            onSearchEngineChange = { engine ->
                searchEngine = engine
                searchEngineManager.setCurrentEngine(engine)
                toast(getString(R.string.ui_search_engine_changed_to, engine.displayName(resources)))
            },
            onAddCustomSearchEngine = { name, template, suggestTemplate ->
                runCatching {
                    searchEngineManager.addCustomEngine(name, template, suggestTemplate)
                }.fold(
                    onSuccess = { added ->
                        availableSearchEngines = searchEngineManager.getAvailableEngines()
                        toast(getString(R.string.ui_search_engine_added, added.displayName(resources)))
                        true
                    },
                    onFailure = { error ->
                        Log.w("MainActivity", "invalid custom search engine", error)
                        toast(getString(R.string.ui_invalid_search_engine_format_or_engine_limit_reached))
                        false
                    },
                )
            },
            onRemoveCustomSearchEngine = { engine ->
                searchEngineManager.removeCustomEngine(engine.id)
                availableSearchEngines = searchEngineManager.getAvailableEngines()
                if (searchEngine.id == engine.id) {
                    searchEngine = searchEngineManager.getCurrentEngine()
                }
                toast(getString(R.string.ui_search_engine_removed, engine.displayName(resources)))
            },
            currentImageSearchEngine = imageSearchEngine,
            availableImageSearchEngines = availableImageSearchEngines,
            onImageSearchEngineChange = { engine ->
                imageSearchEngineManager.setCurrentEngine(engine)
                imageSearchEngine = engine
            },
            onAddCustomImageSearchEngine = { name, template ->
                runCatching { imageSearchEngineManager.addCustomEngine(name, template) }.fold(
                    onSuccess = {
                        availableImageSearchEngines = imageSearchEngineManager.getAvailableEngines()
                        true
                    },
                    onFailure = {
                        toast(getString(R.string.ui_invalid_search_engine_format_or_engine_limit_reached))
                        false
                    },
                )
            },
            onRemoveCustomImageSearchEngine = { engine ->
                imageSearchEngineManager.removeCustomEngine(engine.id)
                availableImageSearchEngines = imageSearchEngineManager.getAvailableEngines()
                imageSearchEngine = imageSearchEngineManager.getCurrentEngine()
            },
            currentHomepageMode = homepageMode,
            currentHomepage = homeUrl,
            onHomepageModeChange = { mode ->
                homepageMode = mode
                homeRepository.saveMode(mode)
                if (state.currentUrl == ABOUT_BLANK && !tabManager.isCurrentTabHomeSuppressed && mode == HomepageMode.FIXED_URL) {
                    navigator.goHome()
                }
                toast(
                    if (mode == HomepageMode.NAVIGATION) getString(R.string.ui_using_the_shortcuts_homepage)
                    else getString(R.string.ui_using_a_custom_homepage_url),
                )
            },
            onHomepageChange = { newHomepage ->
                val cleanHomepage = newHomepage.trim()
                val normalized = UrlOrSearch.resolve(newHomepage, searchEngine)
                val scheme = UrlUtils.schemeOf(normalized)
                if (UrlUtils.isNavigableInput(cleanHomepage) &&
                    (scheme == "http" || scheme == "https") &&
                    UrlUtils.isHttpUrl(normalized)
                ) {
                    homeUrl = normalized
                    homeRepository.saveFixedUrl(normalized)
                    toast(getString(R.string.ui_homepage_updated))
                    true
                } else {
                    toast(getString(R.string.ui_the_homepage_must_use_an_http_or_https))
                    false
                }
            },
            onManageCustomFilters = { sheetNavigation.push(entry, Sheet.FILTER_SETTINGS) },
            onManageUserScripts = { sheetNavigation.push(entry, Sheet.USER_SCRIPTS) },
            onManagePasswords = { sheetNavigation.push(entry, Sheet.PASSWORDS) },
            onManageSites = { showManagedSites = true },
            onOpenTranslation = {
                if (sheetNavigation.push(entry, Sheet.TRANSLATION)) translation.clearError()
            },
            downloadSettings = downloadSettings,
            onUseSystemDownloadDirectory = { changeDownloadDirectory(null) },
            onChooseDownloadDirectory = {
                val initial = downloadSettings.customTreeUri
                    ?.toUri()
                downloadDirectoryLauncher.launch(initial)
            },
            onDownloadThreadCountChange = { count ->
                downloadSettings = downloadSettingsRepository.setThreadCount(count)
                toast(getString(R.string.ui_download_connections_set_to, downloadSettings.threadCount))
            },
            onDownloadNetworkChange = { downloadSettings = downloadSettingsRepository.setUnmeteredOnly(it) },
            onDownloadConcurrencyChange = { downloadSettings = downloadSettingsRepository.setMaxConcurrentDownloads(it) },
            onDownloadSpeedLimitChange = { downloadSettings = downloadSettingsRepository.setSpeedLimitKib(it) },
            downloadNotificationsEnabled = downloadNotificationsEnabled,
            onDownloadNotifications = ::openDownloadNotificationGuide,
            preferences = browserPreferences,
            secureDnsState = secureDnsState,
            onPreferencesChange = {
                // Turning private suggestions off ends their cache
                // lifetime: nothing typed under the old setting may
                // resurface if it is turned back on.
                val previous = browserPreferences
                val privateSuggestionsOff = privacy.isIncognito &&
                    previous.privateSearchSuggestionsEnabled && !it.privateSearchSuggestionsEnabled
                val fullscreenTarget = it.browserFullscreenEnabled
                val fullscreenChanged = fullscreenTarget != previous.browserFullscreenEnabled
                // Fullscreen has its own confirmed-save path; keep it out of the
                // snapshot so this write cannot undo a concurrent settings import.
                browserPreferences = saveChangedBrowserPreferences(
                    previous,
                    it.copy(browserFullscreenEnabled = previous.browserFullscreenEnabled),
                )
                if (fullscreenChanged) setBrowserFullscreenEnabled(fullscreenTarget)
                if (browserPreferences.blockThirdPartyCookies != previous.blockThirdPartyCookies) {
                    applyCookiePolicy()
                }
                if (it.video.backgroundPlayback != previous.video.backgroundPlayback) {
                    syncBackgroundPlayback()
                }
                if (privateSuggestionsOff) {
                    (application as App).searchSuggestionProvider.rotatePrivateSession()
                }
            },
            isIncognito = privacy.isIncognito,
            onIncognitoChange = ::setIncognitoEnabled,
            onClearData = {
                showClearData = true
            },
            onExportSettings = settingsDocuments::exportFile,
            onImportSettings = settingsDocuments::importFile,
            onDismiss = { dismissSheet(entry) },
        )
    }

    @androidx.compose.runtime.Composable
    private fun CurrentCastPicker(onDismiss: () -> Unit, embedded: Boolean = false, showMedia: Boolean = true) {
        val mediaSnapshot by media.state.collectAsState()
        val castSnapshot by cast.state.collectAsState()
        val target = if (showMedia) mediaSnapshot.preferredCandidate else mediaSnapshot.fullscreenCandidate
        if (embedded) {
            androidx.compose.runtime.DisposableEffect(Unit) {
                cast.setVisible(true)
                cast.search()
                onDispose { cast.setVisible(false); cast.cancel() }
            }
        }
        CastSheet(
            candidates = if (showMedia) mediaSnapshot.candidates else listOfNotNull(target),
            devices = castSnapshot.devices,
            isSearching = castSnapshot.isSearching,
            onSearch = cast::search,
            onCast = castTarget@{ candidate, device ->
                // The renderer starts from zero unless it is told otherwise, and the phone may be
                // half an hour into the same video. Only that video's own position is handed over:
                // the page can offer several candidates, and seeking a different one to where another
                // is playing would skip its content or run past its end.
                val signal = pages.media.trackerOf(webView)?.current
                if (!showMedia && candidate.url != media.state.value.fullscreenCandidate?.url) return@castTarget
                val playing = !showMedia || candidate.url == mediaSnapshot.playingCandidateUrl
                cast.cast(candidate, device,
                    if (playing) cast.startPositionFor(signal?.position ?: 0.0, signal?.duration ?: 0.0) else null,
                    ::toast)
            },
            onPlay = ::playMediaCandidate,
            onDownload = { downloadMediaCandidate(it) },
            onDismiss = onDismiss,
            preferredCandidate = target,
            playingCandidateUrls = mediaSnapshot.playingCandidateUrls,
            isCasting = castSnapshot.isCasting,
            pendingDevice = castSnapshot.pendingDevice,
            connectedDevice = castSnapshot.connected,
            lastError = castSnapshot.lastError,
            playback = castSnapshot.playback,
            statusUnavailable = castSnapshot.statusUnavailable,
            isControlling = castSnapshot.isControlling,
            playbackRevision = castSnapshot.playbackRevision,
            onPause = { cast.pause(::toast) }, onResume = { cast.resume(::toast) },
            onStop = { cast.stop(::toast) }, onVolume = { cast.setVolume(it, ::toast) },
            onSeek = { cast.seek(it, ::toast) }, onSkip = { cast.skip(it, ::toast) },
            onRefreshStatus = cast::refreshStatus,
            onDisconnect = cast::disconnect,
            embedded = embedded,
            showMedia = showMedia,
        )
    }

    private fun showSiteInformation() {
        // Chromium can keep the departing document's URL/certificate until the next main frame
        // starts. Never combine that certificate with the already-requested destination URL.
        val url = webView.url ?: state.currentUrl
        val sameDocument = UrlUtils.sameNavigationUrl(url, state.currentUrl)
        siteInformation = SiteInformationSnapshot(
            url = url,
            certificate = if (sameDocument && !state.hasOngoingNavigation) {
                SecurityChecker.certificateDetails(webView.certificate)
            } else null,
            certificateErrors = certificateWarnings.errors(url).toList(),
            certificateError = (sameDocument && currentCertificateError) || certificateWarnings.contains(url),
        )
    }

    private fun dismissSiteInformation() {
        siteInformation = null
    }

    @androidx.compose.runtime.Composable
    private fun currentSiteFilteringEnabled(): Boolean {
        val sites by activeSites.entries.collectAsState()
        val sharedSites by normalSites.entries.collectAsState()
        return androidx.compose.runtime.remember(sites, sharedSites, state.currentUrl) { activeSites.get(state.currentUrl).filtering }
    }

    @androidx.compose.runtime.Composable
    private fun CurrentSiteSettings(siteOwner: BrowserSheetNavigation.Presentation? = null) {
        val origin = (if (siteOwner == null) showSiteOrigin else
            androidx.compose.runtime.remember(siteOwner) { showSiteOrigin }) ?: return
        val sites by activeSites.entries.collectAsState()
        val sharedSites by normalSites.entries.collectAsState()
        val needsRepair by activeSites.needsRepair.collectAsState()
        val settings = androidx.compose.runtime.remember(sites, sharedSites, origin) { activeSites.get(origin) }
        SiteSettingsSheet(origin, settings, siteSettingsBusy || clearingData,
            needsRepair = needsRepair, onRepair = ::repairSiteSettings,
            defaultEnhancedPlayback = browserPreferences.video.enhancedControls,
            blockThirdPartyCookies = browserPreferences.blockThirdPartyCookies,
            onSave = { transform, close -> saveSiteSettings(origin, close, transform) },
            onReset = { close -> saveSiteSettings(origin, close) { SiteSettings() } },
            onClearSiteData = { confirmClearSite(origin) },
            onDismiss = {
                if (siteOwner == null || sheetNavigation.isCurrent(siteOwner)) {
                    showSiteOrigin = null
                    siteOwner?.let(::dismissSheet)
                }
            })
    }

    private fun registerActivityLaunchers() {
        // Only the settings "开启通知" action reaches this launcher; downloads never ask.
        // A refusal is a valid end state: it refreshes the row and changes nothing else.
        notificationPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            downloadNotificationsEnabled = com.purebrowser.download.DownloadNotificationGuide.isEnabled(this)
        }

        downloadFileOpener = com.purebrowser.download.DownloadFileOpener(this, { downloadHandler }, ::toast)
        bookmarkDocuments = BookmarkDocuments(this, lifecycleScope, { bookmarkManager },
            onChanged = { loadBookmarks(); refreshBookmarkStatus(state.currentUrl) },
            message = { important, text -> toast(text, important) })
        defaultBrowserLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult(),
        ) {
            isDefaultBrowser = DefaultBrowser.isDefault(this)
        }
        fileChooser = com.purebrowser.core.WebFileChooser(this, { pages.current to permissionEpoch },
            { privacy.isIncognito }) {
            toast(getString(R.string.capture_failed))
        }
        runtimePermissionLauncher = registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions(),
        ) { websitePermissions.onRuntimeResult() }
        downloadDirectoryLauncher = registerForActivityResult(
            ActivityResultContracts.OpenDocumentTree(),
        ) { uri ->
            if (uri != null && ::downloadSettingsRepository.isInitialized) changeDownloadDirectory(uri)
        }
        localHtmlDirectoryLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            val document = sessionState.pendingLocalHtmlDirectory
            if (uri == null || document == null || tabManager.tabs.none { it.localHtml === document }) {
                sessionState.pendingLocalHtmlDirectory = null
                return@registerForActivityResult
            }
            // Keep the picker occupied through the save so another opening cannot ask twice.
            sessionState.saveLocalHtmlDirectory(document, uri)
        }
        localHtmlFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val restoreTabId = pendingLocalHtmlRestoreTabId
            pendingLocalHtmlRestoreTabId = null
            if (restoreTabId != null) {
                if (uri != null && isExternalDocument(uri) && !privacy.isIncognito) {
                    sessionState.openLocalHtml(uri.normalizeScheme(), restoreTabId)
                }
            } else if (uri != null && isExternalDocument(uri)) {
                dispatchLaunch(PendingLaunch(Intent.ACTION_VIEW, uri.normalizeScheme(), "text/html", null, null))
            }
        }
    }

    private fun configure(view: WebView) {
        (view as? com.purebrowser.core.BrowserWebView)?.onSelection = { page, mode ->
            if (isCurrentWebView(page) && UrlUtils.isHttpUrl(state.currentUrl)) {
                addSelectionTranslation(mode) {
                    if (isCurrentWebView(page)) translation.translateSelection(mode, page)
                }
            }
        }
        view.webViewClient = foregroundClient
        view.webChromeClient = BrowserChromeClient(this, view)
        pageContextMenu.attach(view)
        view.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            if (isCurrentWebView(view)) {
                if (browserPreferences.bottomAddressBar || browserPreferences.fixedTopBar) state.revealToolbar()
                else state.onPageScroll(scrollY, oldScrollY, resources.displayMetrics.density)
                translation.onScroll()
            }
        }

        view.setDownloadListener { url, userAgent, contentDisposition, mimeType, contentLength ->
            if (!isCurrentWebView(view)) return@setDownloadListener
            if (onUserScriptUrl(url)) return@setDownloadListener
            // A blob: address is a file the page is holding in its own memory. Nothing can fetch it and
            // its name means nothing outside the document that made it, so the page is asked what it
            // has; the ordinary confirmation follows from that answer instead of from this callback.
            if (url.startsWith(BLOB_SCHEME) &&
                pages.filesFor(view)?.inspect(url, state.currentUrl, mimeType) == true
            ) {
                return@setDownloadListener
            }
            submitDownloadRequest(url, userAgent, contentDisposition, mimeType, contentLength,
                referer = tabManager.currentTab?.mediaNavigation?.downloadRefererFor(url))
        }

        // Find in page listener
        view.setFindListener { activeMatchOrdinal, numberOfMatches, isDoneCounting ->
            if (isDoneCounting && isCurrentWebView(view)) {
                state.onFindResultUpdate(activeMatchOrdinal + 1, numberOfMatches)
            }
        }

        // Re-applied on every acquire, including the post-crash replacement: a fresh
        // instance defaults to the normal profile, which would silently drop an incognito
        // session back onto persistent storage.
        privacy.applyTo(view)
        // BFCache is enabled in both modes; a private document survives only until the WebView
        // itself is discarded at the session boundary, which is what removes it from memory.
        com.purebrowser.core.WebViewConfig.applyBackForwardCache(view)

        // A newly acquired view does not own the selected tab yet. Configuring it must
        // not replace the opener's worker document or publish a partially bound page.
        WebViewConfig.applySiteSettings(view, activeSites.get(state.currentUrl), browserPreferences.blockThirdPartyCookies)

        pages.install(view, lifecycleScope, userScripts, filter, activeSites,
            isPrivate = { privacy.isIncognito },
            fileListener = pageFileListener, passwords = passwordController, onMediaSignal = ::applyMediaSignal,
            scriptHost = userScriptHost)
    }

    private val userScriptHost = object : com.purebrowser.userscript.UserScriptHost {
        private fun tabIdFor(view: WebView): String? = when {
            pages.current === view -> pages.ownerTabId
            else -> pages.parked.idOf { it.view === view } ?: popupPages.idOf { it.view === view }
        }

        override fun openTab(opener: WebView, url: String, active: Boolean, insert: Boolean): String? {
            if (isFinishing || isDestroyed || !UrlUtils.isHttpUrl(url)) return null
            val openerId = tabIdFor(opener) ?: return null
            if (active) saveCurrentTab()
            val tabId = tabManager.createTab(
                url = url,
                select = active,
                title = UrlUtils.hostOf(url).orEmpty(),
                openerTabId = openerId,
                insertAfterTabId = if (insert) openerId else null,
            )
            if (!active) {
                persistNormalSession()
            } else {
                loadCurrentTab()
            }
            return tabId
        }

        override fun closeTabById(tabId: String): Boolean {
            if (isFinishing || isDestroyed) return false
            val index = tabManager.tabs.indexOfFirst { it.id == tabId }
            return if (index >= 0) closeTab(index) else false
        }

        override fun closeTabForView(view: WebView): Boolean {
            val tabId = tabIdFor(view) ?: return false
            return closeTabById(tabId)
        }

        override fun focusTabForView(view: WebView): Boolean {
            if (isFinishing || isDestroyed) return false
            val tabId = tabIdFor(view) ?: return false
            val index = tabManager.tabs.indexOfFirst { it.id == tabId }
            if (index < 0) return false
            if (index == tabManager.currentIndex) return true
            return switchToTab(index)
        }

        override fun requestDownload(
            view: WebView,
            url: String,
            filename: String?,
            referer: String?,
            sourcePageUrl: String,
            expectedPrivate: Boolean,
        ): Boolean {
            if (isFinishing || isDestroyed || privacy.isIncognito != expectedPrivate) return false
            if (pages.current !== view || tabIdFor(view) != tabManager.currentTab?.id) return false
            if (!UrlUtils.isHttpUrl(url) || LocalHtmlDocument.isLocalUrl(url)) return false
            val cleanName = filename?.let(com.purebrowser.download.DownloadValidation::sanitizeFilename)
                ?.takeIf { it.isNotBlank() }
            return submitDownloadRequest(
                url = url,
                userAgent = view.settings.userAgentString,
                contentDisposition = null,
                mimeType = null,
                fromUser = false,
                referer = referer,
                sourcePageUrl = sourcePageUrl.takeIf { UrlUtils.isHttpUrl(it) },
                suggestedFilename = cleanName,
            )
        }

        override fun showNotification(
            view: WebView,
            scriptName: String,
            title: String,
            text: String,
            hasOnClick: Boolean,
            onClick: () -> Unit,
            onDone: (Boolean) -> Unit,
        ): Boolean {
            if (isFinishing || isDestroyed) return false
            if (tabIdFor(view) == null) return false
            val cleanScript = scriptName.trim()
            val cleanTitle = title.trim()
            val attributedTitle = when {
                cleanScript.isEmpty() -> cleanTitle
                cleanTitle.isEmpty() || cleanTitle.equals(cleanScript, ignoreCase = true) -> cleanScript
                else -> "$cleanScript · $cleanTitle"
            }
            val message = listOf(attributedTitle, text.trim()).filter { it.isNotEmpty() }.joinToString(": ").take(240)
            if (message.isEmpty()) return false
            return enqueueSnackbar(
                message = message,
                actionLabel = if (hasOnClick) getString(R.string.script_notification_open) else null,
                important = true,
                onAction = if (hasOnClick) onClick else null,
                onDone = onDone,
            )
        }
    }

    /** Saves the choice and applies it to the page that is playing now, without waiting for a probe. */
    private fun setBackgroundPlayback(enabled: Boolean) {
        browserPreferences = sessionState.fullscreenPreference.effective(
            preferencesRepository.update(transform = { current: BrowserPreferences ->
                current.copy(video = current.video.copy(backgroundPlayback = enabled))
            }),
        )
        syncBackgroundPlayback()
    }

    private fun syncBackgroundPlayback() {
        val view = pages.current ?: return
        val signal = pages.media.trackerOf(view)?.current ?: return
        updateMediaSession(view, signal)
    }

    private fun updateMediaSession(view: WebView, signal: MediaPlaybackTracker.Signal) {
        val enabled = browserPreferences.video.backgroundPlayback
        setMediaWindowVisibilityPolicy(view, signal.isPlaying && enabled)
        systemMedia.update(this, signal, state.pageTitle.orEmpty(), privacy.isIncognito, enabled)
        pipController.update()
    }

    private fun setMediaWindowVisibilityPolicy(view: WebView, keepPlaying: Boolean) {
        (view as? com.purebrowser.core.BrowserWebView)?.keepMediaOnWindowHidden = keepPlaying
        fullscreenView?.keepMediaOnWindowHidden = keepPlaying
    }

    /** What one probe signal means here: media store, system session, fullscreen host, speed. */
    private fun applyMediaSignal(
        view: WebView,
        tracker: MediaPlaybackTracker,
        signal: MediaPlaybackTracker.Signal,
    ) {
        runOnUiThread {
            // A popup installs its tracker before the previous tab is released.
            // Disposing that other WebView must not invalidate this view's signals.
            if (!isCurrentWebView(view) || pages.media.trackerOf(view) !== tracker) {
                return@runOnUiThread
            }
            media.updatePlayback(signal)
            updateMediaSession(view, signal)
            fullscreenView?.update(signal)
            val preferences = browserPreferences.video
            if (signal.isPlaying && signal.hasMedia && !signal.isBoosting) {
                tracker.setDefaultPlaybackRate(preferences.preferredSpeed)
            }
        }
    }

    private fun onPageReleased(view: WebView) {
        consoleLogs.release(view)
        (application as App).secureDns.detach(view)
        popupPages.idOf { it.view === view }?.let { popupPages.remove(it)?.background = false }
        if (pages.current === view) {
            endArticle()
            systemMedia.detach(this)
            leaveFullscreen()
        }
        if (pickerOwner === view) {
            pickerOwner = null
            elementPicker = null
            inspectPicking = false
        }
    }

    private fun applyPlaybackSpeed(speed: Float) {
        val view = pages.current
        val tracker = view?.let(pages.media::trackerOf)
        if (view == null || tracker == null) {
            toast(getString(R.string.playback_speed_failed))
            return
        }
        tracker.setPlaybackRate(speed) { applied ->
            runOnUiThread {
                if (!isCurrentWebView(view) || pages.media.trackerOf(view) !== tracker) return@runOnUiThread
                if (applied) {
                    val host = fullscreenView
                    if (host != null) host.announceSpeed(speed)
                    else toast(
                        getString(
                            R.string.playback_speed_applied,
                            PlaybackSpeed.label(speed),
                        ),
                    )
                } else {
                    tracker.probe()
                    toast(getString(R.string.playback_speed_failed))
                }
            }
        }
    }

    private fun handleFileChooser(
        callback: ValueCallback<Array<Uri>?>,
        params: WebChromeClient.FileChooserParams,
    ): Boolean = fileChooser.show(callback, params)

    private fun handlePermissionRequest(request: PermissionRequest) {
        val capabilities = request.resources.mapNotNull {
            when (it) {
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> SiteCapability.CAMERA
                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> SiteCapability.MICROPHONE
                PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> SiteCapability.PROTECTED_MEDIA
                else -> null
            }
        }
        if (capabilities.size != request.resources.size) { request.deny(); return }
        val view = pages.current
        val epoch = permissionEpoch
        websitePermissions.request(request, request.origin.toString(), capabilities, privacy.isIncognito, activeSites,
            isCurrent = { !isFinishing && !isDestroyed && pages.current === view && permissionEpoch == epoch },
            reply = { allowed -> if (allowed) request.grant(request.resources) else request.deny() })
    }

    private fun handleGeolocationRequest(origin: String, callback: GeolocationPermissions.Callback) {
        val view = pages.current
        val epoch = permissionEpoch
        websitePermissions.request("geolocation", origin, listOf(SiteCapability.LOCATION), privacy.isIncognito, activeSites,
            isCurrent = { !isFinishing && !isDestroyed && pages.current === view && permissionEpoch == epoch },
            reply = { allowed -> callback.invoke(origin, allowed, false) })
        // WebView must ask our gate every time; its own remembered grant would bypass
        // later revocation in the website settings screen.
    }

    private fun cancelWebsitePermissions() {
        if (::fileChooser.isInitialized) fileChooser.cancelDocument()
        permissionEpoch++
        dialogs.dismissCredentials()
        externalPrompt = null
        navigator.dismissBackHistory()
        websitePermissions.cancel()
    }

    private fun applySiteSettings(view: WebView, url: String) {
        val settings = activeSites.get(url)
        state.isDesktopMode = settings.desktop
        workerDocument = documentFor(url)
        publishOwnership()
        WebViewConfig.applySiteSettings(view, settings, browserPreferences.blockThirdPartyCookies)
    }

    private fun applyCookiePolicy() {
        tabManager.tabs.forEach { tab ->
            val resident = popupPages[tab.id] ?: pages.parked.peek(tab.id)
            val view = if (tab.id == pages.ownerTabId) pages.current else resident?.view
            view?.let {
                WebViewConfig.cookiesFor(it).setAcceptThirdPartyCookies(it,
                    activeSites.get(tab.url).thirdPartyCookies && !browserPreferences.blockThirdPartyCookies)
            }
            resident?.let {
                it.document = it.document.copy(thirdPartyCookies =
                    activeSites.get(it.document.url).thirdPartyCookies && !browserPreferences.blockThirdPartyCookies)
            }
        }
        workerDocument = documentFor(state.currentUrl)
        publishOwnership()
    }

    private fun runSiteSettingsMutation(
        failureLogMessage: String,
        onSuccess: () -> Unit = {},
        block: suspend (SiteSettingsRepository) -> Unit,
    ) {
        if (siteSettingsBusy) return
        val repository = activeSites
        siteSettingsBusy = true
        lifecycleScope.launch {
            try {
                block(repository)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("MainActivity", failureLogMessage, error)
                toast(getString(R.string.site_save_failed))
                return@launch
            } finally {
                siteSettingsBusy = false
            }
            onSuccess()
        }
    }

    private fun repairSiteSettings() {
        runSiteSettingsMutation("Unable to repair website settings") { repository ->
            repository.repair()
            if (repository === activeSites) {
                cancelWebsitePermissions()
                pages.current?.let { applySiteSettings(it, state.currentUrl) }
                navigator.reload()
            }
        }
    }

    private fun saveSiteSettings(origin: String, onSaved: (() -> Unit)? = null, transform: (SiteSettings) -> SiteSettings) {
        val owner = sheetNavigation.current?.takeIf { it.destination == Sheet.SITE_SETTINGS }
        runSiteSettingsMutation("Unable to save website settings", onSuccess = {
            if (showSiteOrigin == origin && (owner == null || sheetNavigation.isCurrent(owner))) {
                if (owner == null && onSaved != null) onSaved()
                else {
                    showSiteOrigin = null
                    // Save returns to the refreshed page; Back keeps the parent menu.
                    if (owner != null) sheetAction(owner) {}
                }
            }
        }) { repository ->
            repository.update(origin, transform)
            if (repository === activeSites && (SiteOrigin.of(state.currentUrl) == origin ||
                repository.get(state.currentUrl).desktop != state.isDesktopMode)) {
                cancelWebsitePermissions()
                applySiteSettings(webView, state.currentUrl)
                navigator.reload()
            }
        }
    }

    private fun handleJsDialog(
        type: BrowserChromeClient.JsDialogType,
        origin: String,
        message: String,
        defaultValue: String?,
        result: JsResult,
    ): Boolean {
        if (isFinishing || isDestroyed) {
            runCatching { result.cancel() }
            return true
        }
        val title = if (origin.isBlank()) getString(R.string.ui_webpage_message) else getString(R.string.ui_message_from, origin)
        when (type) {
            BrowserChromeClient.JsDialogType.ALERT -> dialogs.alert(
                this,
                title,
                message,
            ) { runCatching { result.confirm() } }
            BrowserChromeClient.JsDialogType.CONFIRM -> dialogs.confirm(
                this,
                title,
                message,
            ) { accepted -> runCatching { if (accepted) result.confirm() else result.cancel() } }
            BrowserChromeClient.JsDialogType.PROMPT -> dialogs.prompt(
                this,
                title,
                message,
                defaultValue,
            ) { value ->
                val prompt = result as? JsPromptResult
                runCatching {
                    if (value == null) {
                        result.cancel()
                    } else if (prompt != null) {
                        prompt.confirm(value)
                    } else {
                        result.confirm()
                    }
                }
            }
            BrowserChromeClient.JsDialogType.BEFORE_UNLOAD -> dialogs.confirm(
                this,
                title,
                message.ifBlank { getString(R.string.ui_leave_this_page) },
                positiveText = getString(R.string.ui_leave),
                negativeText = getString(R.string.ui_stay),
            ) { leave -> runCatching { if (leave) result.confirm() else result.cancel() } }
        }
        return true
    }

    private fun createPopupTab(isUserGesture: Boolean): WebView? {
        if (privacy.isTransitioning) return null
        if (!isUserGesture) return null
        val old = pages.current ?: return null
        val openerTab = tabManager.currentTab ?: return null
        val openerId = openerTab.id
        saveCurrentTab()
        val openerClearHistory = clearHistoryOnNextFinish
        // Chromium rejects a popup transport whose target has ever navigated, including
        // about:blank used when returning an old instance to the pool.
        val popup = try {
            pages.acquire(::configure, ::evictOldestParkedPage)
        } catch (error: com.purebrowser.privacy.IncognitoProfile.AttachmentException) {
            toast(getString(R.string.incognito_profile_unavailable))
            return null
        }
        pages.prepareForPopup(popup)
        cancelWebsitePermissions()
        cancelPendingSslError()
        dismissPageContext()
        leaveFullscreen()
        endArticle()
        systemMedia.detach(this)
        mediaProbeJob?.cancel()
        media.clear()
        tabManager.createTab(openerTabId = openerId)
        dismissOtherTabFeedback()
        tabManager.currentTab?.let { tab ->
            tab.suppressHomeDashboard = true
            tabManager.notifyChanged()
            translation.onTabChanging(tab.id, tabManager.tabs.mapTo(HashSet()) { it.id })
        }
        lastMainFrameNavigationUrl = null
        pages.bindLocalDocument(popup, tabManager.currentTab?.localHtml)
        exitConfirmation.reset()
        pages.ownerTabId = tabManager.currentTab?.id
        pages.ownerTabId?.let(downloadRequests::selectTab)
        pages.readyTabId = null
        clearHistoryOnNextFinish = true
        val opener = popupPages[openerId] ?: residentPage(openerTab, old, workerDocument)
        opener.document = documentFor(state.currentUrl, openerTab)
        opener.clearHistory = openerClearHistory
        opener.pendingPrevious = state.pendingPreviousDocumentUrl
        opener.loading = state.hasOngoingNavigation
        opener.failure = state.pageFailure
        opener.certificateError = currentCertificateError
        val child = residentPage(checkNotNull(tabManager.currentTab), popup, documentFor(ABOUT_BLANK))
        child.clearHistory = true
        popupPages.connect(openerId, opener, child.tab.id, child)
        pages.holdForPopup(old, popup)
        workerDocument = child.document
        pages.current = popup
        publishOwnership()
        continueBackgroundLoad(opener)
        currentCertificateError = false
        state.onPageStarted(ABOUT_BLANK)
        state.onTitleChanged("")
        persistNormalSession()
        return popup
    }

    private fun toggleDesktopMode() {
        if (LocalHtmlDocument.isLocalUrl(state.currentUrl)) return
        val origin = SiteOrigin.of(state.currentUrl) ?: return
        saveSiteSettings(origin) { it.copy(desktop = !it.desktop) }
    }

    /**
     * Switching modes destroys the WebView and switches to the other tab group.
     * Normal and incognito modes maintain completely separate tab systems.
     */
    private fun toggleIncognito() {
        endArticle()
        setIncognitoEnabled(!privacy.isIncognito)
    }

    /**
     * The single mode-switch entry for the menu, the settings toggle and settings import.
     * Idempotent: asking for the mode already active changes nothing, so an import that
     * repeats the current value never wipes the private tabs being used. The persistent
     * wish is written first with a confirmed result — a failed save aborts the switch.
     */
    private fun setIncognitoEnabled(target: Boolean, imported: Boolean = false, previousWish: Boolean = browserPreferences.incognitoEnabled) {
        if (target == privacy.isIncognito) {
            if (sessionState.pendingPrivateStart && !imported && previousWish != target) {
                sessionState.saveIncognitoWish(target, previousWish)
            }
            return
        }
        if (imported) applyIncognitoWish(target, previousWish, imported = true)
        else if (!clearingData && !privacy.isTransitioning && !isInPictureInPictureMode) {
            sessionState.saveIncognitoWish(target, previousWish)
        }
    }

    private fun applyIncognitoWish(target: Boolean, previousWish: Boolean, imported: Boolean) {
        // The preference is committed, but cleanup or PiP may have started during the write.
        if (target == privacy.isIncognito || !isInPictureInPictureMode && performIncognitoSwitch(target)) {
            sessionState.pendingPrivateStart = false
        } else {
            sessionState.restoreIncognitoWish(target, previousWish, imported)
        }
    }

    private fun loadBrowserPreferences() = sessionState.fullscreenPreference.effective(preferencesRepository.load())

    private fun saveChangedBrowserPreferences(
        previous: BrowserPreferences,
        updated: BrowserPreferences,
    ): BrowserPreferences = sessionState.fullscreenPreference.effective(
        preferencesRepository.saveChanged(previous, updated),
    )

    /** Shared entry: enable after confirmed save; exit immediately, even if saving fails. */
    private fun setBrowserFullscreenEnabled(target: Boolean) {
        val controller = sessionState.fullscreenPreference
        val token = controller.request(target)
        if (!target) {
            browserPreferences = browserPreferences.copy(browserFullscreenEnabled = false)
            state.revealChrome()
            applyWindowInsetsPolicy()
        }
        lifecycleScope.launch {
            val saved = controller.persist(token, target, preferencesRepository::saveBrowserFullscreenEnabled) ?: return@launch
            browserPreferences = loadBrowserPreferences()
            applyWindowInsetsPolicy()
            if (!saved) toast(getString(if (target) R.string.browser_fullscreen_save_failed else R.string.browser_fullscreen_exit_unsaved))
        }
    }

    private fun performIncognitoSwitch(entering: Boolean, coldStart: Boolean = false): Boolean {
        if (clearingData || privacy.isTransitioning) return false
        if (entering == privacy.isIncognito) {
            // Idempotent: the session already shows the requested mode; never rebuild it twice.
            if (entering && !coldStart) loadCurrentTab()
            return true
        }
        // At cold start the waiting link belongs to the profile we are preparing.
        if (!coldStart) {
            navigationReadiness.cancelPrivacy()
            sessionState.discardExternalNavigation()
            resumedExternalNavigation = null
        }
        navigationReadiness.cancelScripts()
        endArticle()
        translation.onPageStarted()
        clearResidentTabs()
        pages.ownerTabId = null
        publishOwnership()
        cancelWebsitePermissions()
        showSiteOrigin = null
        showManagedSites = false
        // The pending download's cookie context belongs to the session being left; drop
        // it rather than let the new session download with the old credentials.
        downloadRequests.resetTransientState()
        // Entering starts a fresh private session and leaving ends one; either way the
        // incognito suggestion cache must not survive the boundary.
        (application as App).searchSuggestionProvider.rotatePrivateSession()
        // Clear every WebView's buffer before the other mode can display a restored page.
        consoleLogs.clear()
        // BrowserSessionState scopes private downloads on every session start/end,
        // including a persisted private startup and closing/reopening this window.
        // Do not retain a private session's certificate choices in the normal session.
        currentCertificateError = false
        cancelPendingSslError()

        // Save current tab state before switching
        saveCurrentTab()
        // Immediately drop the outgoing page's readiness and chrome state so an early return
        // in awaitTabPrivacy/awaitTabScripts never leaves old URL/title/dialogs on screen or
        // lets the fresh blank WebView overwrite the outgoing tab's saved history.
        pages.readyTabId = null
        dismissPageContext()
        dismissSiteInformation()
        showPageQr = false
        state.resetForModeSwitch()

        pages.current?.let { old ->
            pages.detach(old)
            old.webViewClient = ParkedWebViewClient.Detached
            old.webChromeClient = null
            (old.parent as? ViewGroup)?.removeView(old)
            if (!entering) privacy.wipeInstanceState(old)
            // Discarded, not returned to the pool: a profile-bound instance must never be
            // handed to a later normal session, and discard also fixes pool bookkeeping.
            pages.discard(old)
        }
        pages.current = null
        publishOwnership()

        // Switch to the other tab manager. The incognito stack is discarded on exit;
        // no URL, thumbnail or saved WebView bundle survives the session.
        if (entering) {
            persistNormalSession()
            privateSites = normalSites.privateSession()
            // The session owns the script values too: it drops them on the way in and on the way
            // out, so every path that opens incognito — this one, a cold start, the ViewModel
            // going away — is covered in one place instead of each caller remembering.
            sessionState.beginPrivateSession()
            tabManager = incognitoTabManager
            publishOwnership()
        } else {
            privateSites = null
            incognitoTabManager.tabs.forEach { removeparamGuard.onTabClosed(it.id) }
            incognitoTabManager.clearAllTabs()
            tabManager = normalTabManager
            publishOwnership()
            // The fallback mode shares the normal cookie jar while open. Keep the new
            // WebView blank until the asynchronous cookie wipe has completed.
            sessionState.endPrivateSession()
        }

        // The page the panel holds was read from the mode being left. Drop it before the other
        // mode's first load, so neither mode can show the other's visits even while loading.
        historyLibrary.replaceLoaded(emptyList(), hasMore = false)
        historyLibrary.refresh()

        media.clear()
        filter.resetPageCount()

        // A profile-bound WebView must be completely unused before attachment. Never
        // borrow an idle normal-profile instance for a mode transition.
        pages.current = acquireFreshPage()
        publishOwnership()
        if (profileUnavailable) return true
        if (!entering) {
            if (!coldStart) loadCurrentTab()
            sessionState.reportIncognitoExit()
        }
        if (entering && !coldStart) {
            loadCurrentTab()
            toast(
                if (privacy.hasRealIsolation) getString(R.string.incognito_on)
                // Honest about the difference: without WebView 114+ multi-profile the
                // session is wipe-on-exit rather than truly isolated.
                else getString(R.string.incognito_fallback),
            )
        }
        return true
    }

    // --- Tab management ---

    private fun dismissOtherTabFeedback() {
        val current = snackbarHostState.currentSnackbarData ?: return
        val owner = (current.visuals as? FeedbackMessage)?.ownerTabId ?: return
        if (owner != tabManager.currentTab?.id) current.dismiss()
    }

    /**
     * Loads the current tab's state into the WebView.
     * If the tab has saved state, restore it; otherwise load its URL.
     */
    private fun loadCurrentTab() {
        dismissOtherTabFeedback()
        if (pages.ownerTabId != tabManager.currentTab?.id) requestOwnership.clear()
        dismissSiteInformation()
        endArticle()
        mediaResponseHandoff.close()
        if (profileUnavailable) return
        if (navigationReadiness.awaitTabPrivacy { loadCurrentTab(); translation.refresh() }) return
        systemMedia.detach(this)
        cancelWebsitePermissions()
        cancelPendingSslError()
        if (navigationReadiness.awaitTabScripts { loadCurrentTab(); translation.refresh() }) return
        val tab = tabManager.currentTab ?: return
        filter.resetPageCount()
        val previousCertificateError = currentCertificateError
        currentCertificateError = false
        val reloadLocalResources = tab.reloadOnSelect && tab.localHtml?.sameOrigin(tab.url) == true
        tab.reloadOnSelect = false
        val ids = tabManager.tabs.mapTo(HashSet()) { it.id }
        translation.onTabChanging(tab.id, ids)
        downloadRequests.retainTabs(ids)
        downloadRequests.selectTab(tab.id)
        val oldId = pages.ownerTabId
        val wasReady = pages.readyTabId
        visiblePreviewTab = null
        lastMainFrameNavigationUrl = null
        pages.readyTabId = null
        dismissPageContext()
        // The pick belongs to the page it was started on, and that page is about to stop being the
        // one on screen. Stopping it here rather than when the next pick starts is what keeps a
        // parked tab from going on ignoring every touch until it is looked at again.
        stopElementPicker()
        leaveFullscreen()
        state.revealToolbar()
        mediaProbeJob?.cancel()
        media.clear()
        if (oldId != tab.id) {
            val parked = pages.parked.take(tab.id)
            val target = popupPages[tab.id] ?: parked
            // Finish can precede visible commit. Don't park the old retry overlay as this
            // document's error or discard its live WebView between the two callbacks.
            val previousFailure = state.pageFailure.takeUnless {
                oldId != null && wasReady == oldId && state.isLiveDocumentCallback(state.currentUrl)
            }
            state.pageFailure = null
            if (oldId != null) pages.current?.let { old ->
                // A parked WebView retains find highlights even after the search bar closes.
                if (state.isFindBarVisible) old.clearMatches()
                val popup = popupPages[oldId]
                val oldTab = tabManager.tabs.firstOrNull { it.id == oldId }
                val loading = state.hasOngoingNavigation
                val ready = wasReady == oldId && previousFailure == null
                if (popup != null || oldTab != null && (loading || ready)) {
                    // Stopping a navigation before its headers arrive can leave the previous
                    // document ready in this WebView, with a different last-requested URL.
                    val document = if (!loading && popup == null) documentFor(old.url ?: workerDocument.url, oldTab) else workerDocument
                    val previous = popup ?: residentPage(checkNotNull(oldTab), old, document)
                    if (ready && old.isShown && sheet != Sheet.TABS) snapshotTab(previous.tab, old)
                    previous.document = document
                    previous.pendingPrevious = state.pendingPreviousDocumentUrl
                    previous.loading = loading
                    if (previous.loading && !previous.tab.reloadOnSelect && previous.tab.url != previous.document.url) {
                        previous.tab.url = previous.document.url
                        previous.tab.savedState = null
                        previous.tab.thumbnail = null
                    }
                    previous.failure = previousFailure
                    previous.certificateError = previousCertificateError
                    previous.clearHistory = clearHistoryOnNextFinish && (loading || wasReady != oldId)
                    if (popup == null) pages.parked.put(oldId, previous)
                    if (popup != null || loading) continueBackgroundLoad(previous)
                    else pages.suspend(old) { onRenderProcessGone(it, true) }
                } else pages.discard(old)

            } else if (target != null) {
                pages.current?.let { if (it !== target.view) pages.discard(it) }
            }
            if (oldId != null || target != null || pages.current == null) {
                pages.current = target?.view ?: acquireFreshPage()
                if (profileUnavailable) return
                pages.ownerTabId = tab.id
                if (target != null) {
                    val url = target.document.url
                    state.onPageStarted(url, target.pendingPrevious)
                    // Publish the target document before queued background callbacks
                    // start using the foreground interception path or onResume runs.
                    applySiteSettings(webView, url)
                    target.background = false
                    attachForegroundWebView(webView)
                    currentCertificateError = target.certificateError
                    clearHistoryOnNextFinish = target.clearHistory
                    state.pageFailure = target.failure
                    if (!target.loading) {
                        state.onPageFinished(url, webView.canGoBack(), webView.canGoForward())
                        if (target.failure != null) state.onPageError()
                        pages.readyTabId = tab.id.takeIf { target.failure == null }
                    }
                    state.onTitleChanged(LocalHtmlDocument.displayTitle(url, webView.title ?: tab.title))
                    refreshBookmarkStatus(url)
                    startPlayingVideoDetection()
                    if (reloadLocalResources && tab.url != url) {
                        state.onPageStarted(tab.url)
                        applySiteSettings(webView, tab.url)
                        navigator.load(tab.url)
                    } else if (reloadLocalResources || (parked != null && (parked.settings != activeSites.get(url) ||
                            parked.filtering != (workerDocument.filtering && filter.enabled.value)))) navigator.reload()
                    else if (pages.readyTabId == tab.id && tab.thumbnail == null) captureCurrentThumbnail()
                    popupPages.releaseIfUnlinked(tab.id)
                    return
                }
            }
        }
        pages.ownerTabId = tab.id
        val localDocumentUri = tab.localDocumentUri?.takeIf { tab.localHtml == null }
        if (localDocumentUri != null) {
            pages.readyTabId = null
            state.pageFailure = null
            state.onPageStarted(ABOUT_BLANK)
            state.onPageFinished(ABOUT_BLANK, false, false)
            state.onTitleChanged(tab.title)
            if (tabManager === normalTabManager && !privacy.isIncognito &&
                tab.id != pendingLocalHtmlRestoreTabId) {
                sessionState.openLocalHtml(
                    localDocumentUri,
                    tab.id,
                    userInitiated = false,
                    subpagePath = tab.localSubpagePath,
                )
            }
            return
        }
        // WebView.restoreState is only supported before the instance builds history.
        // Reusing a loaded instance loses restored navigation entries on older providers.
        if (tab.savedState != null && webView.copyBackForwardList().size > 0) {
            val old = webView
            requestOwnership.clear()
            pages.discard(old)
            pages.current = acquireFreshPage()
            if (profileUnavailable) return
        }
        pages.current?.let { pages.media.trackerOf(it)?.reset() }
        pages.bindLocalDocument(webView, tab.localHtml)
        applySiteSettings(webView, tab.url)
        val restored = tabManager.loadCurrentState(webView)
        clearHistoryOnNextFinish = !restored
        if (!restored) {
            val url = tab.url.takeIf { it.isNotBlank() && it != ABOUT_BLANK }
                ?: if (homepageMode == HomepageMode.NAVIGATION) ABOUT_BLANK else homeUrl
            state.onPageStarted(url)
            state.onTitleChanged(tab.title)
            applySiteSettings(webView, url)
            navigator.load(url)
        } else {
            // restoreState starts an asynchronous navigation. Older providers briefly
            // report about:blank, so neither display nor persist that intermediate page.
            state.onPageStarted(tab.url)
            state.onTitleChanged(tab.title)
        }
    }

    private fun attachForegroundWebView(view: WebView) {
        view.webViewClient = foregroundClient
        view.webChromeClient = BrowserChromeClient(this, view)
        view.onResume()
        pages.media.trackerOf(view)?.setSuspended(false)
    }

    /**
     * Saves the current WebView state into the current tab before switching away.
     */
    private fun saveCurrentTab() {
        if (pages.readyTabId != tabManager.currentTab?.id) return
        pages.current?.let(tabManager::saveCurrentState)
    }

    private var visiblePreviewTab: String? = null
    private var lastMainFrameNavigationUrl: String? = null
    private var thumbnailRequest = 0L

    // A detached WebView can finish loading before Chromium has painted its first frame.
    // Keep it invisible until the visual callback, then draw and detach in the same UI turn.
    private fun captureParkedThumbnail(page: ParkedPage) {
        val view = page.view
        if (view.parent != null) return
        if (view.width == 0 || view.height == 0 || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            view.onPause()
            return
        }
        val document = page.document
        val root = findViewById<ViewGroup>(android.R.id.content)
        var attached = true
        view.visibility = View.INVISIBLE
        root.addView(view, 0, ViewGroup.LayoutParams(view.width, view.height))
        val detach = Runnable {
            root.removeView(view)
            if (page.background && !page.loading && page.document === document) view.onPause()
        }
        view.doOnDetach {
            attached = false
            root.removeCallbacks(detach)
            view.visibility = View.VISIBLE
        }
        root.postDelayed(detach, PARKED_PREVIEW_TIMEOUT_MS)
        view.postVisualStateCallback(0L, object : WebView.VisualStateCallback() {
            override fun onComplete(requestId: Long) {
                if (!attached) return
                if (page.background && !page.loading && page.document === document &&
                    pages.parked.peek(page.tab.id) === page && view.url == document.url) {
                    view.visibility = View.VISIBLE
                    snapshotTab(page.tab, view)
                }
                detach.run()
            }
        })
    }

    // Only draw the owning WebView. A window copy here would capture the selected tab.
    private fun snapshotTab(tab: TabState, view: WebView) {
        if (tab.reloadOnSelect || view.width <= 0 || view.height <= 0 || view.url == ABOUT_BLANK) return
        val crop = com.purebrowser.tabs.tabPreviewCapture(view.width, view.height,
            resources.displayMetrics.density, resources.configuration.fontScale,
            resources.configuration.screenWidthDp)
        val image = createBitmap(crop.width, crop.height)
        val canvas = android.graphics.Canvas(image)
        canvas.scale(crop.width.toFloat() / crop.sourceWidth, crop.height.toFloat() / crop.sourceHeight)
        canvas.translate((crop.sourceWidth - view.width) / 2f - view.scrollX,
            (crop.sourceHeight - view.height) / 2f - view.scrollY)
        view.draw(canvas)
        tab.thumbnail = image
    }

    private fun captureCurrentThumbnail() {
        val owner = tabManager
        val tab = owner.currentTab ?: return
        val view = pages.current ?: return
        if (pages.ownerTabId != tab.id || state.pageFailure != null || view.url == ABOUT_BLANK) return
        val epoch = permissionEpoch
        val request = ++thumbnailRequest
        // The tab grid has its own Dialog window. PixelCopy reads the Activity underneath it.
        fun isCurrent() = !tab.reloadOnSelect && request == thumbnailRequest && permissionEpoch == epoch &&
            tabManager === owner && owner.currentTab === tab && isCurrentWebView(view) &&
            (sheet == null || sheet == Sheet.TABS) && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

        if (!isCurrent()) return
        view.doOnAttach {
            if (!isCurrent()) return@doOnAttach
            view.postVisualStateCallback(request, object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) {
                    if (!isCurrent() || !view.isAttachedToWindow) return
                    // Chromium is ready for the next draw. Wait until that frame reaches the
                    // Activity surface before reading pixels from it.
                    view.viewTreeObserver.registerFrameCommitCallback {
                        if (isCurrent() && view.isShown) copyTabThumbnail(view) { bitmap ->
                            if (isCurrent()) tab.thumbnail = bitmap else bitmap.recycle()
                        }
                    }
                    view.invalidate()
                }
            })
        }
    }

    private fun copyTabThumbnail(view: WebView, deliver: (Bitmap) -> Unit) {
        if (view.width <= 0 || view.height <= 0) return
        val location = IntArray(2)
        view.getLocationInWindow(location)
        val capture = com.purebrowser.tabs.tabPreviewCapture(view.width, view.height,
            resources.displayMetrics.density, resources.configuration.fontScale,
            resources.configuration.screenWidthDp)
        val left = location[0] + (view.width - capture.sourceWidth) / 2
        val top = location[1] + (view.height - capture.sourceHeight) / 2
        val source = Rect(left, top, left + capture.sourceWidth, top + capture.sourceHeight)
        val thumbnail = createBitmap(capture.width, capture.height)
        try {
            PixelCopy.request(window, source, thumbnail, { result ->
                if (result == PixelCopy.SUCCESS) deliver(thumbnail) else thumbnail.recycle()
            }, Handler(Looper.getMainLooper()))
        } catch (_: IllegalArgumentException) {
            // The Activity surface may already be gone when another Activity covers it.
            thumbnail.recycle()
        }
    }

    private fun createNewTab() {
        saveCurrentTab()
        tabManager.createTab()
        loadCurrentTab()
    }

    private fun switchToTab(index: Int): Boolean {
        if (index !in tabManager.tabs.indices || index == tabManager.currentIndex) return false
        saveCurrentTab()
        tabManager.switchToIndex(index)
        loadCurrentTab()
        translation.refresh()
        return true
    }

    private fun togglePinTab(index: Int) {
        val tab = tabManager.tabs.getOrNull(index) ?: return
        val pinned = !tab.pinned
        val returnHome = !pinned && tab === tabManager.currentTab && tab.localDocumentUri != null
        if (!tabManager.setPinned(index, pinned)) return
        if (returnHome) loadCurrentTab()
        if (tabManager === normalTabManager) persistNormalSession(savePageHistory = false)
        toast(getString(if (pinned) R.string.tab_pinned else R.string.tab_unpinned))
    }

    private fun reselectPinnedLocalHtml() {
        val tab = tabManager.currentTab?.takeIf { it.pinned && it.localDocumentUri != null && it.localHtml == null } ?: return
        if (pendingLocalHtmlRestoreTabId != null) return
        pendingLocalHtmlRestoreTabId = tab.id
        try {
            localHtmlFileLauncher.launch(arrayOf("text/html"))
        } catch (_: android.content.ActivityNotFoundException) {
            pendingLocalHtmlRestoreTabId = null
            toast(getString(R.string.local_html_open_failed))
        }
    }

    private fun closeTab(index: Int): Boolean {
        if (index !in tabManager.tabs.indices || tabManager.tabs[index].pinned) return false
        exitConfirmation.reset()
        val closedId = tabManager.tabs[index].id
        removeparamGuard.onTabClosed(closedId)
        pages.onTabClosed(closedId)
        popupPages.remove(closedId)?.let { page ->
            page.background = false
            if (page.view !== pages.current) disposePopupPage(page)
        }
        val wasCurrent = index == tabManager.currentIndex
        tabManager.closeTab(index)
        pruneResidentTabs()
        if (wasCurrent) {
            webView.stopLoading()
            loadCurrentTab()
            translation.refresh()
        } else {
            pages.ownerTabId?.let { popupPages.releaseIfUnlinked(it)?.background = false }
        }
        persistNormalSession()
        return true
    }

    private fun closeAllTabs() {
        if (tabManager.tabs.none { it.pinned }) {
            tabManager.tabs.forEach {
                removeparamGuard.onTabClosed(it.id)
                pages.onTabClosed(it.id)
            }
            clearResidentTabs()
            downloadRequests.resetTransientState()
            tabManager.clearAllTabs()
            webView.stopLoading()
            loadCurrentTab()
            translation.refresh()
            persistNormalSession()
            return
        }
        val wasCurrentPinned = tabManager.currentTab?.pinned == true
        val removedIds = tabManager.clearUnpinnedTabs()
        if (removedIds.isEmpty()) return
        exitConfirmation.reset()
        removedIds.forEach { id ->
            removeparamGuard.onTabClosed(id)
            pages.onTabClosed(id)
            popupPages.remove(id)?.let { page ->
                page.background = false
                if (page.view !== pages.current) disposePopupPage(page)
            }
        }
        pruneResidentTabs()
        if (!wasCurrentPinned) {
            webView.stopLoading()
            loadCurrentTab()
            translation.refresh()
        } else {
            pages.ownerTabId?.let { popupPages.releaseIfUnlinked(it)?.background = false }
        }
        persistNormalSession()
    }

    private fun closeFilteredTabs(ids: Set<String>) {
        if (ids.isEmpty()) return
        val selectedBefore = tabManager.currentTab?.id
        val removedIds = tabManager.clearUnpinnedTabs(ids)
        if (removedIds.isEmpty()) return
        exitConfirmation.reset()
        removedIds.forEach { id ->
            removeparamGuard.onTabClosed(id)
            pages.onTabClosed(id)
            popupPages.remove(id)?.let { page ->
                page.background = false
                if (page.view !== pages.current) disposePopupPage(page)
            }
        }
        pruneResidentTabs()
        if (selectedBefore in removedIds) {
            webView.stopLoading()
            loadCurrentTab()
            translation.refresh()
        } else {
            pages.ownerTabId?.let { popupPages.releaseIfUnlinked(it)?.background = false }
        }
        persistNormalSession()
    }

    private fun openUrlInNewTab(url: String, background: Boolean = false, mediaNavigation: com.purebrowser.tabs.MediaNavigation? = null) {
        if (navigationReadiness.awaitPrivacy { openUrlInNewTab(url, background, mediaNavigation) }) return
        val target = NavigationPolicy.resolve(url, searchEngine)
        // Anything that is not a plain web address is the navigator's to hand off: it performs the
        // same external-app, download and unsafe-scheme routing this function used to repeat.
        if (target !is NavigationTarget.Load || !UrlUtils.isHttpUrl(target.url)) {
            navigator.navigate(url)
            return
        }
        val loadUrl = target.url
        if (!background) saveCurrentTab()
        tabManager.createTab(loadUrl, select = !background, title = UrlUtils.hostOf(loadUrl).orEmpty(),
            openerTabId = tabManager.currentTab?.id,
            mediaNavigation = mediaNavigation)
        if (background) {
            persistNormalSession()
            toast(getString(R.string.context_opened_background))
        } else {
            loadCurrentTab()
        }
    }

    private fun dismissPageContext() {
        pageContextMenu.invalidate()
        pageContextTarget = null
    }

    private fun shareUrl(url: String) {
        if (LocalHtmlDocument.isLocalUrl(url)) {
            val document = tabManager.currentTab?.localHtml?.takeIf { it.matches(url) }
            if (document == null) { toast(getString(R.string.context_share_unavailable)); return }
            val send = Intent(Intent.ACTION_SEND).setType("text/html").putExtra(Intent.EXTRA_STREAM, document.uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = ClipData.newRawUri(document.name, document.uri)
            try { startActivity(Intent.createChooser(send, getString(R.string.context_share_link))) }
            catch (_: SecurityException) { toast(getString(R.string.context_share_unavailable)) }
            return
        }
        if (!UrlUtils.isHttpUrl(url)) return
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
        runCatching { startActivity(Intent.createChooser(send, getString(R.string.context_share_link))) }
            .onFailure { toast(getString(R.string.context_share_unavailable)) }
    }

    private fun downloadAdded(id: Long?) {
        toast(getString(if (id != null) R.string.download_started else R.string.ui_unable_to_start_the_download))
    }

    private fun changeDownloadDirectory(uri: Uri?) {
        downloadDirectoryJob?.cancel()
        downloadDirectoryJob = lifecycleScope.launch {
            val updated = try {
                downloadHandler.setDefaultDirectory(uri)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("MainActivity", "Unable to change download directory", error)
                toast(getString(R.string.ui_unable_to_use_the_selected_download_folder))
                return@launch
            }
            // The user may have changed other download settings while the provider was queried.
            downloadSettings = downloadSettings.copy(
                destinationMode = updated.destinationMode,
                customTreeUri = updated.customTreeUri,
                customDirectoryLabel = updated.customDirectoryLabel,
            )
            when {
                uri == null -> toast(getString(R.string.ui_downloads_will_be_saved_to_the_system_downloads))
                updated.customTreeUri == uri.toString() && updated.destinationMode ==
                    com.purebrowser.download.DownloadDestinationMode.CUSTOM_DIRECTORY ->
                    toast(getString(R.string.ui_download_folder_set_to, updated.displayDestinationLabel(resources)))
                else -> toast(getString(R.string.ui_folder_access_is_unavailable_using_the_system_downloads))
            }
        }
    }

    /** Real system state of download notifications, for the settings row. */
    private var downloadNotificationsEnabled by mutableStateOf(true)

    /** The settings entry: the only place that asks for notification permission. */
    private fun openDownloadNotificationGuide() {
        when (com.purebrowser.download.DownloadNotificationGuide.route(this)) {
            com.purebrowser.download.DownloadNotificationGuide.Route.PermissionRequest -> {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    com.purebrowser.download.DownloadNotificationGuide.markPermissionRequested(this)
                    notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            com.purebrowser.download.DownloadNotificationGuide.Route.ChannelSettings ->
                com.purebrowser.download.DownloadNotificationGuide.safeStart(
                    this, com.purebrowser.download.DownloadNotificationGuide.channelSettingsIntent(this))
            com.purebrowser.download.DownloadNotificationGuide.Route.AppSettings ->
                com.purebrowser.download.DownloadNotificationGuide.safeStart(
                    this, com.purebrowser.download.DownloadNotificationGuide.appSettingsIntent(this))
        }
        downloadNotificationsEnabled = com.purebrowser.download.DownloadNotificationGuide.isEnabled(this)
    }

    /** Shares the picture itself: an image URL often answers with a login page, not the bytes. */
    private fun shareImage(url: String) {
        if (LocalHtmlDocument.isLocalUrl(url)) {
            toast(getString(R.string.context_share_image_failed))
            return
        }
        val page = state.currentUrl.takeIf { UrlUtils.isHttpUrl(it) && !LocalHtmlDocument.isLocalUrl(it) && it != url }
        val observed = pages.devTools.sessionFor(webView)?.observedImageReferer(url)
        val navigation = com.purebrowser.tabs.MediaNavigation.create(url, page, observed)
        val cookieResult = privacy.cookiesFor(url)
        if (cookieResult.isFailure) {
            toast(getString(R.string.private_cookie_read_failed))
            return
        }
        val cookie = cookieResult.getOrNull()
        val epoch = privacy.sessionEpoch
        val privateSession = privacy.isIncognito
        val userAgent = webView.settings.userAgentString
        val sessionActive = { !privateSession || privacy.isIncognito && privacy.sessionEpoch == epoch }
        lifecycleScope.launch {
            val shared = com.purebrowser.download.ImageSharing.share(
                context = this@MainActivity,
                url = url,
                userAgent = userAgent,
                navigation = navigation,
                cookie = cookie,
                chooserTitle = getString(R.string.context_share_image),
                privateSession = privateSession,
                engine = downloadHandler.engine,
                sessionActive = sessionActive,
            )
            if (!shared && sessionActive()) toast(getString(R.string.context_share_image_failed))
        }
    }

    /** Opens the selected provider with the encoded image address. */
    private fun searchImage(url: String) {
        openUrlInNewTab(imageSearchEngine.buildSearchUrl(url))
    }

    private fun downloadImage(url: String) {
        // An explicit save is independent of page popup limits and prior rejections.
        // It confirms a new copy locally or reports an unfinished task without opening a sheet.
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(MimeTypeMap.getFileExtensionFromUrl(url))
        submitDownloadRequest(url, webView.settings.userAgentString, null, mime, fromUser = true)
    }

    /**
     * The one entry every download request passes through. Nothing touches the engine
     * before the user confirms; repeats collapse into the existing task or the blocked
     * list instead of stacking dialogs.
     *
     * [referer] is the page the address was found on, which is not always the page on screen:
     * a sniffed candidate carries the frame it was seen in, and a server that checks it must see
     * that frame rather than the tab's current document.
     */
    private fun submitDownloadRequest(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        contentLength: Long = -1,
        fromUser: Boolean = false,
        referer: String? = null,
        sourcePageUrl: String? = null,
        response: com.purebrowser.download.DownloadResponse? = null,
        suggestedFilename: String? = null,
    ): Boolean {
        releasePopupHomeSuppressionIfBlank()
        // Virtual local resources are served only inside WebView, never by the HTTP engine.
        val filename = when {
            LocalHtmlDocument.isLocalUrl(url) -> null
            !suggestedFilename.isNullOrBlank() -> suggestedFilename
            else -> downloadHandler.previewFilename(url, contentDisposition, mimeType)
        }
        if (filename == null) {
            response?.close()
            toast(getString(R.string.ui_unable_to_start_the_download))
            return false
        }
        val httpReferer = com.purebrowser.download.DownloadValidation.validHttpUrl(referer ?: state.currentUrl)
            ?.takeUnless(LocalHtmlDocument::isLocalUrl)
        val policyOriginUrl = com.purebrowser.download.DownloadValidation
            .validHttpUrl(sourcePageUrl ?: referer ?: state.currentUrl)
            ?.takeUnless(LocalHtmlDocument::isLocalUrl)
        val sourceOrigin = policyOriginUrl?.let(com.purebrowser.site.SiteOrigin::of)
        if (!fromUser && downloadsBlockedFor(policyOriginUrl)) {
            response?.close()
            return false
        }
        val cookie = privacy.cookiesFor(url)
        // A taken-over response already owns its bytes and keeps its one submission-time capture;
        // only a new network request is blocked when the isolated private jar cannot be read.
        if (response == null && cookie.isFailure) {
            toast(getString(R.string.private_cookie_read_failed))
            return false
        }
        val request = com.purebrowser.download.DownloadRequestCoordinator.Request(
            url = url,
            filename = filename,
            mimeType = mimeType,
            userAgent = userAgent,
            contentDisposition = contentDisposition,
            referer = httpReferer,
            isPrivate = privacy.isIncognito,
            cookieHeader = cookie.getOrNull(),
            sourceOrigin = sourceOrigin,
            contentLength = contentLength.takeIf { it >= 0 },
            response = response,
        )
        val result = if (fromUser) downloadRequests.submitFromUser(request) else downloadRequests.submit(request)
        handleDownloadSubmission(result)
        return result is com.purebrowser.download.DownloadRequestCoordinator.SubmitResult.Confirm
    }

    /** A page the user blocked cannot start a download on its own; only a direct action can. */
    private fun downloadsBlockedFor(origin: String?): Boolean =
        origin != null && activeSites.get(origin).downloads == DownloadPermission.BLOCK

    private fun blockDownloadsFor(origin: String?) {
        if (origin == null) return
        val repository = activeSites
        lifecycleScope.launch {
            try {
                repository.update(origin) { it.copy(downloads = DownloadPermission.BLOCK) }
                downloadRequests.forgetCancelledOrigin(origin)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                toast(getString(R.string.site_save_failed))
            }
        }
    }

    /**
     * Starts the byte transfer for a confirmed page file.
     *
     * The page half that reported the offer is looked up by URL rather than assumed to be the visible
     * tab: a confirmation can outlive a tab switch, and the bytes belong to the document that made
     * them.
     */
    private fun startPageFile(id: Long, offer: com.purebrowser.download.PageFileOffer): Boolean {
        val source = pageFileSourceFor(offer) ?: return false
        if (!source.isOwnedBy(pages.current)) {
            // The tab changed between the confirmation and this start. Nothing has been handed over
            // yet, and a background document's blob address is not the one the user confirmed.
            return false
        }
        // The handler binds the source itself, before its pump can run; see startPageFile.
        return downloadHandler.startPageFile(id, offer, source)
    }

    /**
     * What the page half of the page-file channel reports.
     *
     * Every callback arrives on the WebView's callback thread, so anything touching the UI is posted.
     * A page file follows the same privacy rules as any other download: inside a private session the
     * record is scoped to that session and its URL is not persisted, which the handler already
     * applies through the request's identity.
     */
    private val pageFileListener = object : com.purebrowser.download.PageFileDownload.Listener {
        override fun onOffer(offer: com.purebrowser.download.PageFileOffer) {
            runOnUiThread { submitPageFileRequest(offer) }
        }

        override fun onUnavailable() {
            runOnUiThread { toast(getString(R.string.download_page_file_unavailable)) }
        }

        override fun onReady() = Unit

        override fun onFailed(id: Long, reason: String) {
            // The writer owns the partial file, so it cleans up; this records the failure reason
            // for the pump and reports that the task ended in failure rather than completing.
            downloadHandler.onPageFileFailed(id, reason)
            runOnUiThread { toast(getString(R.string.download_page_file_failed)) }
        }
    }

    /**
     * The handler that owns [offer]: whichever configured WebView's channel reported it.
     *
     * The listener is shared, so the reporting instance has to be found by identity rather than
     * assumed to be the one on screen; a background tab's channel can legitimately answer.
     */
    private fun pageFileSourceFor(offer: com.purebrowser.download.PageFileOffer): com.purebrowser.download.PageFileDownload? =
        pages.fileOwner(offer.url)

    /**
     * A page built a file in memory and clicked a link to it.
     *
     * There is nothing to fetch, so the ordinary request path cannot describe it: the confirmation is
     * fed from the page's own answer instead of from a response. The download engine's length is not
     * known yet, and the page's own progress display is what the user has already seen.
     */
    private fun submitPageFileRequest(offer: com.purebrowser.download.PageFileOffer) {
        val source = pageFileSourceFor(offer) ?: return
        // Inspection is asynchronous; submit() would otherwise assign a late offer to the new tab.
        if (!source.isOwnedBy(pages.current)) return
        if (downloadsBlockedFor(offer.pageUrl)) return
        val placeholder = com.purebrowser.download.DownloadValidation.PAGE_FILE_PREFIX + offer.url
        val request = com.purebrowser.download.DownloadRequestCoordinator.Request(
            url = placeholder,
            filename = downloadHandler.previewFilename(placeholder, null, offer.mimeType)
                ?: offer.name?.takeIf { it.isNotBlank() } ?: getString(R.string.download_file),
            mimeType = offer.mimeType,
            userAgent = null,
            contentDisposition = null,
            referer = offer.pageUrl,
            isPrivate = privacy.isIncognito,
            cookieHeader = null,
            sourceOrigin = com.purebrowser.site.SiteOrigin.of(offer.pageUrl),
            contentLength = offer.size,
            pageFile = offer,
        )
        handleDownloadSubmission(downloadRequests.submit(request))
    }

    /** Open a still-current media candidate in a foreground tab, keeping its full URL. */
    private fun playMediaCandidate(candidate: MediaSniffer.Candidate) {
        if (candidate !in media.candidates) return
        sheetNavigation.clear()
        leaveFullscreen()
        openUrlInNewTab(candidate.url, mediaNavigation = mediaNavigationFor(candidate))
    }

    private fun mediaNavigationFor(candidate: MediaSniffer.Candidate): com.purebrowser.tabs.MediaNavigation? =
        tabManager.currentTab?.mediaNavigation?.takeIf { it.matches(candidate.url) && candidate.pageUrl?.let(it::matches) == true }
            ?.forLoad() ?: com.purebrowser.tabs.MediaNavigation.create(candidate.url, candidate.pageUrl, candidate.requestReferer)

    private fun mediaSourcePage(candidate: MediaSniffer.Candidate): String =
        mediaNavigationFor(candidate)?.headersFor(candidate.url)?.get("Referer").orEmpty()

    private fun downloadMediaCandidate(candidate: com.purebrowser.media.MediaSniffer.Candidate) {
        submitDownloadRequest(
            url = candidate.url,
            userAgent = webView.settings.userAgentString,
            contentDisposition = null,
            mimeType = candidate.downloadMimeType,
            fromUser = true,
            referer = mediaSourcePage(candidate),
        )
    }

    private fun handleDownloadSubmission(result: com.purebrowser.download.DownloadRequestCoordinator.SubmitResult) {
        when (result) {
            is com.purebrowser.download.DownloadRequestCoordinator.SubmitResult.Confirm -> Unit
            com.purebrowser.download.DownloadRequestCoordinator.SubmitResult.ConfirmationBusy ->
                toast(getString(R.string.download_blocked_limit))
            com.purebrowser.download.DownloadRequestCoordinator.SubmitResult.Suppressed -> Unit
            is com.purebrowser.download.DownloadRequestCoordinator.SubmitResult.Intercepted ->
                if (result.firstNotice) {
                    // Notify for the first interception only; later events stay quiet.
                    toast(if (result.awaitingConfirmation) getString(R.string.download_intercepted_awaiting_confirmation)
                        else resources.getQuantityString(R.plurals.download_requests_intercepted, result.count, result.count))
                }
        }
    }

    private fun confirmDownloadRequest(retryResponse: Boolean, filename: String? = null,
        destination: com.purebrowser.download.DownloadDestination? = null) {
        val request = downloadRequests.pending.value?.request
        val offer = request?.pageFile
        when (val outcome = downloadRequests.confirmPending(retryResponse, filename, destination)) {
            is com.purebrowser.download.DownloadHandler.EnqueueOutcome.Started -> {
                if (offer != null && !(request.pageFileSource?.let { downloadHandler.startPageFile(outcome.id, offer, it) }
                        ?: startPageFile(outcome.id, offer))) {
                    request.pageFileSource?.cancel()
                    // The bytes could not start moving: fail and drop the task now rather than leave
                    // a row that would sit at zero forever.
                    downloadHandler.cancel(outcome.id)
                    toast(getString(R.string.download_page_file_failed))
                } else {
                    downloadAdded(outcome.id)
                }
            }
            is com.purebrowser.download.DownloadHandler.EnqueueOutcome.Existing -> {
                sessionState.downloadFocusId = outcome.id
                toast(getString(R.string.download_already_known))
            }
            com.purebrowser.download.DownloadHandler.EnqueueOutcome.Rejected ->
                toast(getString(R.string.ui_unable_to_start_the_download))
        }
    }

    // --- Bookmarks and History ---

    private fun loadBookmarks() = bookmarkLibrary.refresh()

    private fun loadHistory() = historyLibrary.refresh()

    /** Opens the editor with the URL and title currently shown by the WebView. */
    private fun openBookmarkEditor(addToHome: Boolean = false) {
        val url = state.currentUrl.takeUnless { it == ABOUT_BLANK }.orEmpty()
        if (LocalHtmlDocument.isLocalUrl(url)) { toast(getString(R.string.local_html_session_only)); return }
        val title = state.pageTitle?.trim().orEmpty()
            .ifBlank { webView.title?.trim().orEmpty() }
            .ifBlank { UrlUtils.hostOf(url).orEmpty() }
            .ifBlank { url }

        bookmarkDraft = BookmarkDraft(title = title, url = url, addToHome = addToHome)
        // The editor is a separate modal surface. Dismiss the menu first so two modal windows
        // never compete for focus or leave the sheet's scrim above the text fields.
        sheetNavigation.clear()
    }

    private fun addBookmarkToHome(bookmark: Bookmark) {
        lifecycleScope.launch {
            val shortcuts = withContext(Dispatchers.IO) {
                val icon = com.purebrowser.data.SiteIcons.read(this@MainActivity, bookmark.url)
                addHomeShortcut(bookmark.title, bookmark.url, icon)
            }
            if (shortcuts != null) homeShortcuts = shortcuts
            toast(getString(if (shortcuts?.any { it.url == bookmark.url } == true)
                R.string.bookmark_on_home else R.string.bookmark_home_add_failed))
        }
    }

    private fun addHomeShortcut(title: String, url: String, icon: Bitmap?): List<HomeShortcut>? =
        bookmarkHome.addHome(title, url, icon)

    /** Saves edited bookmark data after normalising a schemeless host. */
    private fun saveBookmark(title: String, rawUrl: String, addToHome: Boolean) {
        val draft = bookmarkDraft ?: return
        val input = bookmarkHome.prepare(title, rawUrl, addToHome, searchEngine)
        if (input == null) {
            toast(getString(R.string.bookmark_invalid_url))
            return
        }
        val normalized = input.url
        val shouldAddToHome = input.addToHome
        // Give the background encoder its own bitmap, and only reuse the site's icon
        // when the edited URL still identifies the current page.
        val faviconCopy = if (normalized == state.currentUrl) {
            runCatching {
                tabManager.currentTab?.favicon
                    ?.takeUnless(Bitmap::isRecycled)
                    ?.copy(Bitmap.Config.ARGB_8888, false)
            }.getOrNull()
        } else {
            null
        }

        lifecycleScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            val (rowId, updatedShortcuts) = try {
                withContext(Dispatchers.IO) { bookmarkHome.save(draft.id, input, faviconCopy) }
            } finally { faviconCopy?.recycle() }
            run {
                if (rowId < 0L) {
                    toast(getString(if (draft.id == null) R.string.bookmark_save_failed else R.string.library_edit_failed))
                    return@run
                }
                if (updatedShortcuts != null) homeShortcuts = updatedShortcuts
                if (bookmarkDraft == draft) {
                    bookmarkDraft = null
                }
                if (state.currentUrl == normalized) {
                    bookmarkStatus.setKnown(normalized, true)
                } else {
                    refreshBookmarkStatus(state.currentUrl)
                }
                loadBookmarks()
                toast(
                    when {
                        shouldAddToHome && updatedShortcuts?.any { it.url == normalized } == true ->
                            getString(R.string.bookmark_added_to_home)
                        shouldAddToHome -> getString(R.string.bookmark_home_add_failed)
                        draft.id != null -> getString(R.string.library_bookmark_saved)
                        else -> getString(R.string.bookmark_added)
                    },
                )
            }
        }
    }

    private suspend fun saveHomeShortcut(id: String, title: String, url: String, icon: ShortcutIconChange): ShortcutSaveResult {
        val (result, updated) = withContext(Dispatchers.IO) {
            bookmarkHome.editHome(id, title, url, icon)
        }
        if (updated != null) homeShortcuts = updated
        return result
    }

    private suspend fun removeHomeShortcut(shortcut: HomeShortcut): Boolean {
        val updated = withContext(Dispatchers.IO) {
            bookmarkHome.removeHome(shortcut.id)
        } ?: return false
        homeShortcuts = updated
        toast(getString(R.string.home_shortcut_removed))
        return true
    }

    /** Apply UI changes only after the database has confirmed the mutation. */
    private fun updateLibrary(write: () -> Unit, onSuccess: () -> Unit) {
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { write() }
                onSuccess()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("MainActivity", "Library update failed", error)
                toast(getString(R.string.library_update_failed))
            }
        }
    }

    private fun removeBookmark(url: String) {
        var removed: com.purebrowser.data.Bookmark? = null
        updateLibrary({
            removed = bookmarkManager.findBookmark(url)
            bookmarkManager.removeBookmark(url)
        }) {
            bookmarkStatus.setKnown(url, false)
            loadBookmarks()
            snackbar(getString(R.string.bookmark_removed), getString(R.string.action_undo)) {
                val bookmark = removed ?: return@snackbar
                updateLibrary({
                    check(bookmarkManager.restoreBookmark(bookmark) != -1L) {
                        "bookmark restore failed"
                    }
                }) {
                    bookmarkStatus.setKnown(url, true)
                    loadBookmarks()
                    toast(getString(R.string.bookmark_restored))
                }
            }
        }
    }

    private fun deleteBookmarks(ids: Set<Long>) {
        if (ids.isEmpty()) return
        var removed = 0
        updateLibrary({
            removed = bookmarkManager.deleteBookmarks(ids)
        }) {
            refreshBookmarkStatus(state.currentUrl)
            loadBookmarks()
            if (removed > 0) {
                toast(resources.getQuantityString(R.plurals.bookmarks_deleted, removed, removed))
            }
        }
    }

    private fun removeCurrentPageFromBookmarks() {
        state.currentUrl.takeIf(String::isNotBlank)?.let(::removeBookmark)
    }

    /** Whether the visible page is bookmarked; owns the read and the staleness check. */
    private val bookmarkStatus by lazy {
        com.purebrowser.data.BookmarkStatusTracker(
            lookup = { bookmarkManager.isBookmarked(it) },
            scope = lifecycleScope,
            visibleUrl = { state.currentUrl },
            isHome = { url -> navigator.isHomeDocument(url) },
            onChange = { currentPageBookmarked = it },
        )
    }

    private fun refreshBookmarkStatus(url: String) = bookmarkStatus.refresh(url)

    private fun addToHistory(url: String, title: String) {
        if (!UrlUtils.isHttpUrl(url)) return
        // Special URLs never enter either list.
        if (LocalHtmlDocument.isLocalUrl(url)) return
        if (navigator.isHomeDocument(url)) return
        // The mode and the session's own list are read here, so a switch while the write is
        // queued cannot send a private visit to the database.
        val sessionHistory = sessionState.privateHistory
        val incognito = privacy.isIncognito

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val id = if (incognito) sessionHistory.addHistory(title, url)
                else historyManager.addHistory(title, url)
                if (id != -1L) withContext(Dispatchers.Main) {
                    historyLibrary.reloadLoadedPrefix()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // An unavailable history database must not interrupt page browsing.
                Log.w("MainActivity", "Unable to record page visit", error)
            }
        }
    }

    /** Global cleanup always targets normal browsing; private sessions clean up on exit. */
    private fun clearBrowsingData(request: ClearDataRequest) {
        if (clearingData) return
        if (request.types.any { it == ClearDataType.WEBSITE_DATA || it == ClearDataType.COOKIES }) {
            if (!privacy.isIncognito || !privacy.hasRealIsolation) {
                resetPageForDataRemoval()
            }
        }
        sessionState.clearBrowsingData(request)
    }

    private fun resetPageForDataRemoval(clearAll: Boolean = true) {
        pages.readyTabId = null
        if (clearAll) clearResidentTabs()
        downloadRequests.resetTransientState()
        cancelWebsitePermissions()
        cancelPendingSslError()
        currentCertificateError = false
        leaveFullscreen()
        val old = webView
        requestOwnership.clear()
        pages.discard(old)
        tabManager.currentTab?.apply { savedState = null; thumbnail = null; url = ABOUT_BLANK; title = ""; suppressHomeDashboard = false }
        pages.current = acquireFreshPage()
        if (profileUnavailable) return
        applySiteSettings(webView, ABOUT_BLANK)
        state.pageFailure = null
        state.onPageStarted(ABOUT_BLANK)
        navigator.load(ABOUT_BLANK)
    }

    private fun confirmClearSite(origin: String) {
        val sessionProfile = if (privacy.isIncognito) DataProfile.PRIVATE else DataProfile.NORMAL
        val profile = if (privacy.isIncognito && privacy.hasRealIsolation) DataProfile.PRIVATE else DataProfile.NORMAL
        val epoch = permissionEpoch
        val domain = origin.toUri().host?.let(UrlUtils::registrableDomain) ?: origin
        dialogs.confirm(this, getString(R.string.clear_this_site), getString(
            if (dataCleaner.supportsCompleteDeletion) R.string.clear_site_message else R.string.clear_site_legacy, domain),
            positiveText = getString(R.string.action_clear), destructive = true) { confirmed ->
            if (confirmed && epoch == permissionEpoch && !clearingData) {
                fun matches(url: String) = SiteOrigin.of(url) == origin ||
                    (dataCleaner.supportsCompleteDeletion && url.toUri().host?.let(UrlUtils::registrableDomain) == domain)
                val current = tabManager.currentTab
                for (tab in tabManager.tabs) {
                    val resident = popupPages[tab.id] ?: pages.parked.peek(tab.id)
                    val url = if (tab === current) state.currentUrl else resident?.view?.url ?: tab.url
                    if (!matches(url)) continue
                    pages.parked.removeWhere { it.tab.id == tab.id }
                    popupPages.remove(tab.id)?.let { page ->
                        page.background = false
                        if (page.view !== pages.current) disposePopupPage(page)
                    }
                    tab.savedState = null
                    tab.thumbnail = null
                    if (tab === current) resetPageForDataRemoval(clearAll = false)
                }
                sessionState.clearSiteData(profile, origin, sessionProfile)
            }
        }
    }

    // --- BrowserWebViewClient.Listener ---

    override fun isCurrentWebView(view: WebView): Boolean =
        pages.current === view && pages.ownerTabId != null && pages.ownerTabId == tabManager.currentTab?.id

    override fun onMainFrameNavigation(request: WebResourceRequest): Boolean {
        val url = request.url.toString()
        val tab = tabManager.currentTab
        val mediaNavigation = tab?.mediaNavigation
        // shouldOverrideUrlLoading is a policy decision. A download or a 204 leaves the
        // current document, its prompts and its settings in place.
        dismissSiteInformation()
        if (request.isRedirect && mediaNavigation != null && UrlUtils.isHttpUrl(url)) {
            if (!mediaNavigation.canFollowRedirect) {
                tab.mediaNavigation = null
                state.onNavigationRequested(url)
                onPageError(url, android.webkit.WebViewClient.ERROR_REDIRECT_LOOP, "Too many redirects")
                return true
            }
            val referer = request.observedReferer()
            tab.mediaNavigation = mediaNavigation.followNativeRedirect(url, referer)
        }
        if (mediaNavigation == null && request.method.equals("GET", ignoreCase = true) &&
            UrlUtils.isHttpUrl(url) && !LocalHtmlDocument.isLocalUrl(url)) {
            val siteFiltering = activeSites.get(url).filtering
            // Evaluate $removeparam against the destination document itself (not the referring page).
            val cleaned = filter.cleanUrl(url, url, siteFiltering)
            if (cleaned != null && cleaned != url && UrlUtils.isHttpUrl(cleaned)) {
                val tabId = tab?.id.orEmpty()
                val now = android.os.SystemClock.elapsedRealtime()
                if (removeparamGuard.shouldRewrite(tabId, cleaned, request.hasGesture(), now)) {
                    navigator.loadObserved(cleaned, request.observedReferer())
                    return true
                }
            }
        }
        if (UrlUtils.isHttpUrl(url)) lastMainFrameNavigationUrl = url
        return false
    }

    override fun onPageStarted(url: String) {
        visiblePreviewTab = null
        thumbnailRequest++
        if (!state.acceptsDocumentCallback(url)) return
        // Chromium may emit a late onPageStarted for its built-in error document after onPageError.
        // Ignoring it keeps navigationTerminated=true so onPageCommitVisible cannot clear pageFailure.
        if (state.isErrorDocumentCallback(url)) return
        lastMainFrameNavigationUrl = null
        dismissSiteInformation()
        tabManager.currentTab?.let { tab ->
            tab.mediaNavigation = tab.mediaNavigation?.follow(url, isRedirect = false)
        }
        mediaResponseHandoff.retain(tabManager.currentTab?.mediaNavigation)
        endArticle()
        ReaderMode.onPageStarted(webView)
        pages.devTools.sessionFor(pages.current)?.onDocumentStarted(url)
        translation.onPageStarted()
        systemMedia.detach(this)
        pages.ownerTabId = tabManager.currentTab?.id
        cancelWebsitePermissions()
        applySiteSettings(webView, url)
        cancelPendingSslError()
        currentCertificateError = false
        pages.readyTabId = null
        dismissPageContext()
        leaveFullscreen()
        // The document the pick was started on is gone, and the pick went with it: what would be
        // left otherwise is a bar over a page that no longer has anything selected.
        stopElementPicker()
        state.onPageStarted(url)
        applyMediaRequestFailure()
        consoleLogs.clear(webView)
        mediaProbeJob?.cancel()
        pages.current?.let { pages.media.trackerOf(it)?.reset() }
        // Per-page counters. Both are scoped to the document, so a new main frame resets
        // them; subresources of the same page keep accumulating.
        media.clear()
        filter.resetPageCount()
        // A new document invalidates the old one's download answers: pending
        // confirmations and per-page rejections die here, confirmed tasks keep running.
        pages.ownerTabId?.let { downloadRequests.selectTab(it); downloadRequests.startDocument(it) }
        pages.onDocumentChanged(webView, url)
        // Update current tab URL
        tabManager.currentTab?.let { tab ->
            // WebView-driven links and POSTs reach this point without going through PageNavigator.
            // Wait for a document start: a request alone may turn into a download.
            tab.discardSnapshotsForNavigation(url)
            if (!LocalHtmlDocument.isLocalUrl(url)) {
                tab.localDocumentUri = null
                tab.localSubpagePath = null
            }
            tab.favicon = null
            tab.url = url
            if (url != ABOUT_BLANK) tab.suppressHomeDashboard = false
        }
        tabManager.notifyChanged()
        refreshBookmarkStatus(url)
        if (!privacy.isIncognito && restoreLastSession) {
            normalTabManager.scheduleSaveMetadata(this, NORMAL_TABS_PREFS)
        }
    }

    override fun onPageCommitVisible(url: String) {
        if (!state.acceptsDocumentCallback(url)) return
        state.onPageCommitVisible(url)
        recordReadyDocument(url)
        visiblePreviewTab = pages.ownerTabId
        pages.cosmeticFor(webView)?.onPageCommitVisible(url)
        translation.refresh()
        captureCurrentThumbnail()
    }

    /**
     * Marks the current tab ready and records one history visit once its own load succeeds.
     * [BrowserState.pageFailure] may still hold the previous error overlay until commit; only
     * this document's failed/stopped state (`navigationTerminated`) disqualifies it.
     */
    private fun recordReadyDocument(url: String) {
        val tab = tabManager.currentTab ?: return
        if (!state.isLiveDocumentCallback(url)) return
        pages.readyTabId = tab.id
        if (pages.markHistoryRecorded(webView)) {
            addToHistory(url, webView.title ?: url)
        }
    }

    override fun onPageFinished(url: String, canGoBack: Boolean, canGoForward: Boolean) {
        // The WebView's own URL is the authority. `state.currentUrl` can lag a server redirect
        // until doUpdateVisitedHistory. BrowserWebViewClient already filters the source view;
        // only a finish for the document still displayed can mark this tab ready.
        if (url != webView.url || !state.acceptsDocumentCallback(url)) return
        lastMainFrameNavigationUrl = null
        workerDocument = documentFor(url)
        publishOwnership()
        val resetHistory = clearHistoryOnNextFinish
        if (resetHistory) {
            webView.clearHistory()
            clearHistoryOnNextFinish = false
        }
        state.onPageFinished(url, !resetHistory && canGoBack, !resetHistory && canGoForward)
        recordReadyDocument(url)
        val title = LocalHtmlDocument.displayTitle(url, webView.title)
        state.onTitleChanged(if (LocalHtmlDocument.isLocalUrl(url)) title else webView.title)
        pages.devTools.sessionFor(pages.current)?.onPageFinished(url)
        if (state.isDesktopMode) WebViewConfig.applyDesktopViewport(webView, activeSites.get(url).desktopWidth)
        // Update current tab URL and title
        tabManager.currentTab?.let { tab ->
            tab.url = url
            tab.title = title
            tabManager.notifyChanged()
        }
        if (!privacy.isIncognito && restoreLastSession) {
            normalTabManager.scheduleSaveMetadata(this, NORMAL_TABS_PREFS)
        }

        // Detect the active media element for cast preference. The document-start tracker
        // handles cross-origin iframes; older providers use the one-shot polling fallback.
        startPlayingVideoDetection()
        // The status was cleared when this load started; this is what fills it in from the
        // registrations that existed then. Calling onDocumentChanged here as well would retake the
        // snapshot after any registration made during the load, crediting a script that never ran.
        pages.onPageFinished(webView, url)
        if (pages.readyTabId != null && (sheet == Sheet.TABS || tabManager.currentTab?.thumbnail == null)) {
            captureCurrentThumbnail()
        }
        translation.refresh()
    }

    override fun onHistoryUpdated(url: String, canGoBack: Boolean, canGoForward: Boolean) {
        if (!state.acceptsDocumentCallback(url)) return
        workerDocument = documentFor(url)
        publishOwnership()
        state.onHistoryUpdated(url, canGoBack, canGoForward)
        tabManager.currentTab?.url = url
        tabManager.notifyChanged()
        refreshBookmarkStatus(url)
        if (!privacy.isIncognito && restoreLastSession) {
            normalTabManager.scheduleSaveMetadata(this, NORMAL_TABS_PREFS)
        }
    }

    private fun startPlayingVideoDetection() {
        mediaProbeJob?.cancel()
        val view = pages.current ?: return
        val tracker = pages.media.trackerOf(view) ?: return

        // Probe once after the load even when the bridge is available. This covers a player
        // that was already playing before its first event listener was attached.
        tracker.probe()
        if (tracker.isInstalled) return

        val pageUrl = state.currentUrl
        mediaProbeJob = lifecycleScope.launch {
            while (isActive && pages.current === view && state.currentUrl == pageUrl) {
                if (fullscreenView == null && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) tracker.probe()
                delay(MEDIA_PROBE_INTERVAL_MS)
            }
        }
    }

    override fun onPageError(url: String, code: Int, description: String, isPost: Boolean) {
        val matchesCurrent = UrlUtils.sameNavigationUrl(url, state.currentUrl)
        val matchesUpgrade = UrlUtils.isHttpsUpgrade(url, state.currentUrl)
        val matchesPendingNav = lastMainFrameNavigationUrl != null &&
            UrlUtils.sameNavigationUrl(url, lastMainFrameNavigationUrl)
        val matchesView = pages.current?.url?.let { UrlUtils.sameNavigationUrl(url, it) } == true
        val isAwaitingPopup = state.currentUrl == ABOUT_BLANK && tabManager.currentTab?.suppressHomeDashboard == true
        val accepts = matchesCurrent || matchesUpgrade || matchesPendingNav || isAwaitingPopup ||
            (state.acceptsDocumentCallback(url) && (matchesView || (isPost && !state.isAwaitingDocumentFinish)))
        if (!accepts) return
        // Empty descriptions are cancelled navigations regardless of code; showing recovery
        // for them would flash an error page on every fast tap.
        val isCancelled = description.isEmpty()
        if (isCancelled && !matchesCurrent) return
        lastMainFrameNavigationUrl = null
        state.onPageError(if (isCancelled) null else url)
        pages.devTools.sessionFor(pages.current)?.onPageError(url, code, description)
        if (!isCancelled) {
            dismissSiteInformation()
            cancelWebsitePermissions()
            cancelPendingSslError()
            currentCertificateError = false
            dismissPageContext()
            leaveFullscreen()
            stopElementPicker()
            pages.readyTabId = null
            state.pageFailure = PageFailure(url, PageFailureKind.NETWORK, "$code: $description")
            if (!matchesCurrent) {
                tabManager.currentTab?.let { tab ->
                    tab.discardSnapshotsForNavigation(url)
                    tab.url = url
                    tab.suppressHomeDashboard = false
                    tabManager.notifyChanged()
                }
            }
        }
    }

    private fun releasePopupHomeSuppressionIfBlank() {
        if (state.currentUrl == ABOUT_BLANK) {
            tabManager.currentTab?.takeIf { it.suppressHomeDashboard }?.let {
                it.suppressHomeDashboard = false
                tabManager.notifyChanged()
            }
        }
    }

    /** Reading preferences are shared; article content belongs only to this window. */
    private fun changeReaderStyle(style: com.purebrowser.reader.ReaderStyle) {
        readerStyle = style
        com.purebrowser.reader.ReaderStyle.save(this, style)
    }

    private fun openReaderSpeech() {
        val source = pages.current ?: return
        val tabId = tabManager.currentTab?.id ?: return
        if (readerSpeech.state.value.documentId == tabId) { sheetNavigation.open(Sheet.READER_SPEECH); return }
        val request = ++speechRequest
        fun prepare(document: com.purebrowser.reader.ReaderDocument?) {
            if (request != speechRequest || pages.current !== source || tabManager.currentTab?.id != tabId) return
            if (document == null) { toast(getString(R.string.speech_no_text)); return }
            readerSpeech.prepare(tabId, document.speechArticle(), privacy.isIncognito)
            sheetNavigation.open(Sheet.READER_SPEECH)
        }
        val session = readerSession
        if (session != null) prepare(session.document)
        else ReaderMode.extract(
            source, lifecycleScope,
            isCurrent = { request == speechRequest && pages.current === source && tabManager.currentTab?.id == tabId },
            result = ::prepare,
        )
    }

    private fun openSpeechSettings(install: Boolean) {
        readerSpeech.pause()
        val target = if (install) Intent(android.speech.tts.TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).apply {
            readerSpeech.state.value.engine.takeIf { it.isNotBlank() }?.let(::setPackage)
        } else Intent("com.android.settings.TTS_SETTINGS")
        try { startActivity(target); returningFromSpeechSettings = true }
        catch (_: android.content.ActivityNotFoundException) { toast(getString(R.string.speech_settings_unavailable)) }
        catch (_: SecurityException) { toast(getString(R.string.speech_settings_unavailable)) }
    }

    /** Source navigation, tab/mode switches and window destruction end article playback. */
    private fun endArticle() {
        speechRequest++
        if (::readerSpeech.isInitialized) readerSpeech.clear()
        if (sheet == Sheet.READER_SPEECH) sheetNavigation.clear()
        closeReader()
    }

    private fun closeReader() {
        readerRequest++
        val previous = readerSession
        readerSession = null
        if (previous != null) translation.dismissSelection()
        previous?.close()
    }

    private fun toggleReaderMode() {
        if (readerSession != null) { closeReader(); return }
        val source = pages.current ?: return
        val tabId = tabManager.currentTab?.id ?: return
        val request = ++readerRequest
        ReaderMode.extract(
            source, lifecycleScope,
            isCurrent = { request == readerRequest && pages.current === source && tabManager.currentTab?.id == tabId },
            result = readerResult@{ document ->
                if (request != readerRequest || pages.current !== source || tabManager.currentTab?.id != tabId) return@readerResult
                if (document == null) { toast(getString(R.string.reader_unavailable)); return@readerResult }
                try {
                    val sourceDocument = workerDocument
                    val session = com.purebrowser.reader.ReaderSession(source, tabId, document,
                        configurePrivacy = { privacy.applyTo(it) },
                        onRequest = { request ->
                            val action = filter.evaluate(request, sourceDocument.url, sourceDocument.filtering)
                            if (action != com.purebrowser.filter.FilterController.FilterAction.ALLOW) {
                                filter.stubResponse(action) ?: BLOCKED_RESPONSE
                            } else null
                        },
                        onSelection = { view, mode ->
                            addSelectionTranslation(mode) { translation.translateSelection(mode, view) { readerSession?.view === view } }
                        },
                        onLink = { url -> closeReader(); navigator.navigate(url) },
                        onFailure = { closeReader(); toast(getString(R.string.reader_unavailable)) })
                    readerSession = session
                    session.load(readerStyle, isDarkUi())
                } catch (_: com.purebrowser.privacy.IncognitoProfile.AttachmentException) {
                    toast(getString(R.string.incognito_profile_unavailable))
                }
            },
        )
    }

    /** Reader follows the app theme, including a forced light/dark preference. */
    private fun isDarkUi(): Boolean = when (browserPreferences.theme) {
        ThemeMode.SYSTEM ->
            resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

    private fun printCurrentPage() {
        val view = pages.current ?: return
        val job = state.pageTitle?.takeIf { it.isNotBlank() } ?: getString(R.string.app_name)
        if (!PagePrinter.print(this, view, job)) toast(getString(R.string.print_unavailable))
    }

    override fun onExternalUrl(url: String): Boolean {
        return onExternalNavigation(url, hasGesture = true, isMainFrame = true)
    }

    override fun onExternalNavigation(url: String, hasGesture: Boolean, isMainFrame: Boolean): Boolean =
        handleExternalNavigation(url, state.currentUrl, hasGesture, isMainFrame)

    private fun handleExternalNavigation(url: String, sourcePage: String?, hasGesture: Boolean, isMainFrame: Boolean): Boolean {
        if (isMainFrame) releasePopupHomeSuppressionIfBlank()
        // FTP is the browser's own: another app is not the point of a link to a file, and a page
        // that navigates there without a tap does not get to start one.
        if (url.startsWith("ftp://", ignoreCase = true)) {
            if (hasGesture) submitDownloadRequest(
                url, webView.settings.userAgentString, null, null, fromUser = false, referer = state.currentUrl,
            )
            return true
        }
        if (!UrlUtils.isExternalHandoff(url)) return true
        // Validate the wrapped intent before asking the user: a file:/javascript: target or a
        // malformed intent:// cannot launch anything, so a consent dialog would only be noise.
        val prepared = ExternalIntentHandler.prepare(url)
        if (prepared == null) {
            if (hasGesture) toast(getString(R.string.external_open_failed))
            return true
        }
        val origin = sourcePage?.let(SiteOrigin::of)
        val decision = externalGate.decide(
            sourcePage?.let { activeSites.get(it).externalApps }, hasGesture, isMainFrame,
            externalPrompt != null, SystemClock.elapsedRealtime(),
        )
        // A refused outer intent may still carry a web fallback. That fallback is a top-level
        // navigation requested by the page, so it must obey the same gesture/frame/site gate as
        // an external launch; otherwise a sandboxed ad iframe could replace the tab.
        if (prepared is ExternalIntentHandler.Prepared.Refused) {
            if (decision != ExternalNavigationGate.Decision.BLOCK && (isMainFrame || hasGesture)) {
                if (prepared.fallbackUrl != null) navigator.load(prepared.fallbackUrl)
                else if (hasGesture) toast(getString(R.string.external_open_failed))
            }
            return true
        }
        val ready = prepared as ExternalIntentHandler.Prepared.Ready
        when (decision) {
            ExternalNavigationGate.Decision.OPEN -> launchExternalUrl(url)
            ExternalNavigationGate.Decision.ASK -> {
                // PackageManager resolution is a binder call. Show the prompt immediately (the
                // scheme is already known) and fill the app name off the main thread; the
                // identity check keeps a late result from replacing a newer prompt.
                val prompt = ExternalPrompt(url, origin, permissionEpoch, appLabel = null)
                externalPrompt = prompt
                lifecycleScope.launch {
                    val label = withContext(Dispatchers.IO) {
                        ExternalTargets.labelOf(this@MainActivity, ready.intent)
                    }
                    if (externalPrompt === prompt) externalPrompt = prompt.copy(appLabel = label)
                }
            }
            ExternalNavigationGate.Decision.BLOCK -> Unit
        }
        return true
    }

    private fun launchExternalUrl(url: String) {
        when (val result = ExternalIntentHandler.handle(this, url)) {
            ExternalIntentHandler.Result.Launched -> Unit
            ExternalIntentHandler.Result.Rejected -> toast(getString(R.string.external_open_failed))
            is ExternalIntentHandler.Result.Fallback -> navigator.load(result.url)
        }
        // Always true: the URL is consumed here either way, and returning false would let
        // the WebView also try to load a scheme it cannot handle.
    }

    private fun retryFailedPage() {
        val failed = state.pageFailure ?: return navigator.reload()
        rendererRecovery.retry(tabManager.currentTab?.id.orEmpty())
        pages.readyTabId = null
        // Recovery remains visible until this attempt commits a successful document.
        navigator.load(failed.url)
    }

    override fun onSslError(handler: SslErrorHandler, error: SslError, url: String?) {
        val certificate = error.certificate?.x509Certificate
        val errors = listOf(SslError.SSL_NOTYETVALID, SslError.SSL_EXPIRED, SslError.SSL_IDMISMATCH,
            SslError.SSL_UNTRUSTED, SslError.SSL_DATE_INVALID, SslError.SSL_INVALID).filter(error::hasError)
        if (certificate != null && (application as App).mediaAccessSession.acceptsCertificate(url.orEmpty(), certificate)) {
            currentCertificateError = true
            certificateWarnings.remember(url.orEmpty(), errors)
            handler.proceed()
            return
        }
        // Keep the handler pending until the user makes an explicit choice. A previous
        // request cannot remain alive when navigation races to a second certificate error.
        val failedUrl = url.orEmpty()
        if (failedUrl == state.currentUrl) currentCertificateError = true
        certificateChallenge.request(handler, failedUrl, certificate, errors)
    }

    private fun cancelPendingSslError() = certificateChallenge.cancel()

    override fun onHttpAuthRequest(handler: HttpAuthHandler, host: String, realm: String) {
        val navigation = tabManager.currentTab?.mediaNavigation
        val loginUrl = state.currentUrl.takeIf { it.toUri().host.equals(host, true) }
        val challenge = navigation?.loadId?.access?.challengeFor(host, realm)
        dialogs.credentials(
            this,
            host,
            realm,
            onResult = { username, password ->
                loginUrl?.let { (application as App).mediaAccessSession.rememberLogin(it, realm, username, password) }
                val lifetime = navigation?.loadId?.takeUnless { it.cancelled }
                val authenticated = lifetime?.takeIf { tabManager.currentTab?.mediaNavigation?.loadId === it }
                    ?.access?.authenticate(challenge, username, password)
                if (navigation != null && lifetime != null && authenticated != null) {
                    lifetime.nativeRequests = false
                    if (authenticated == com.purebrowser.media.MediaRequestAccess.AuthenticatedRequest.SUBRESOURCE) {
                        // Chromium's direct retry can replace the media element's source
                        // policy with the media URL itself. Reload only that element so the
                        // interceptor can supply the original page Referer; the document stays.
                        retryMediaElement(navigation.url, challenge?.url) { retriedInPlace ->
                            if (retriedInPlace) handler.cancel()
                            else runCatching { handler.proceed(username, password) }
                        }
                    } else {
                        // Only a document challenge is restarted. The interceptor retains the
                        // source after a cross-origin redirect.
                        handler.cancel()
                        navigator.load(navigation.url)
                    }
                } else runCatching { handler.proceed(username, password) }
            },
            onCancel = { runCatching { handler.cancel() } },
        )
    }

    private fun retryMediaElement(mediaUrl: String, challengeUrl: String?, done: (Boolean) -> Unit) {
        val encoded = org.json.JSONArray(listOfNotNull(mediaUrl, challengeUrl)).toString()
        val script = """(function(targets){
            targets=targets.map(function(value){return String(value).split('#')[0];});
            var elements=Array.prototype.slice.call(document.querySelectorAll('video,audio'));
            var element=elements.find(function(item){
                return [item.currentSrc,item.src].some(function(value){ return value && targets.indexOf(String(value).split('#')[0])>=0; });
            });
            if(!element)return false;
            var position=Number(element.currentTime)||0, playing=!element.paused;
            var restore=function(){
                try{if(Number.isFinite(position))element.currentTime=position;}catch(_){ }
                if(playing)element.play().catch(function(){});
            };
            element.addEventListener('loadedmetadata',restore,{once:true});
            element.load();
            return true;
        })($encoded)"""
        val view = pages.current
        if (view == null) done(false)
        else view.evaluateJavascript(script) { result -> done(result == "true") }
    }

    override fun onSafeBrowsingHit(
        view: WebView,
        request: WebResourceRequest,
        threatType: Int,
        callback: SafeBrowsingResponse,
    ) {
        // Never silently continue a known phishing/malware URL. The WebView callback is
        // answered immediately so Chromium can show its own interstitial and the app does
        // not hold a network thread while a Compose surface is being created.
        runCatching { callback.backToSafety(true) }
        toast(getString(R.string.ui_unsafe_webpage_blocked))
    }

    override fun onRenderProcessGone(webView: WebView, crashed: Boolean) {
        if (isDestroyed) {
            // Disposal is idempotent, including callbacks after this host was closed.
            pages.discard(webView)
            return
        }
        // A late callback from a view that has already been detached must not replace the
        // currently visible tab. It is still safe to discard that corpse.
        if (pages.current !== webView) {
            popupPages.idOf { it.view === webView }?.let { popupPages.remove(it)?.background = false }
            pages.parked.removeWhere { it.view === webView }
            pages.discard(webView)
            return
        }
        // The instance is dead. Replacing the state value is the whole fix: it recomposes
        // BrowserScreen, whose holder reconciliation detaches the corpse and attaches the
        // replacement.
        val recoveringSelectedTab = pages.ownerTabId == tabManager.currentTab?.id
        val lastUrl = state.currentUrl
        requestOwnership.clear()
        popupPages.idOf { it.view === webView }?.let { popupPages.remove(it)?.background = false }
        pages.readyTabId = null
        cancelWebsitePermissions()
        leaveFullscreen()
        pages.discard(webView)
        pages.current = acquireFreshPage()
        if (profileUnavailable) return
        if (!recoveringSelectedTab) {
            pages.ownerTabId = null
            loadCurrentTab()
            return
        }
        pages.bindLocalDocument(this.webView, tabManager.currentTab?.localHtml)
        applySiteSettings(this.webView, lastUrl)
        if (lastUrl != ABOUT_BLANK && rendererRecovery.shouldReload(tabManager.currentTab?.id.orEmpty(), SystemClock.elapsedRealtime())) {
            navigator.load(lastUrl)
        } else if (lastUrl != ABOUT_BLANK) {
            state.onPageError()
            state.pageFailure = PageFailure(lastUrl, PageFailureKind.RENDERER)
        }
        toast(if (crashed) getString(R.string.ui_the_page_process_crashed_and_was_restarted) else getString(R.string.ui_the_system_closed_the_page_process_it_was))
    }

    /**
     * Runs on a Chromium worker thread. Ordinary resources only pass through filtering and
     * discovery; the selected media may perform scoped HTTP I/O here to preserve its request
     * context. UI failure callbacks must still belong to the same active load.
     */
    override fun requestDocument(view: WebView): com.purebrowser.core.RequestDocument? =
        requestOwnership.documentFor(view)

    override fun onInterceptRequest(view: WebView, request: WebResourceRequest, snapshot: com.purebrowser.core.RequestDocument): WebResourceResponse? {
        val document = snapshot.document
        pages.localResponse(view, request, document.url)?.let { return it }
        val mediaGeneration = media.pageGeneration
        val resourceType = classifyResourceType(request)
        val session = pages.devTools.sessionFor(view)
        val requestId = session?.recordNativeRequest(request, document.url, resourceType)
        val documentUrl = document.url

        val action = filter.evaluate(request, documentUrl, document.filtering, resourceType)
        if (action != com.purebrowser.filter.FilterController.FilterAction.ALLOW) {
            requestId?.let { session?.markNativeBlocked(it) }
            return filter.stubResponse(action) ?: BLOCKED_RESPONSE
        }

        // Chromium can reuse an SSL exception without another challenge. The warning belongs
        // to this document only; do not record its URL as the failing resource's origin.
        if (document.accessSession?.hasCertificateDecision(request.url.toString()) == true) view.post {
            if (requestOwnership.isCurrent(view, document)) currentCertificateError = true
        }
        MediaSniffer.inspect(request, documentUrl)?.let { media.add(it, mediaGeneration) }
        mediaResponseHandoff.take(request, document.mediaNavigation)?.let { return it }
        val mediaNavigation = document.mediaNavigation ?: return null
        // Without the owning profile's jar, let its WebView fetch the resource itself.
        val cookies = document.cookies ?: return null
        val stillActive = { requestOwnership.isCurrentMediaLoad(view, mediaNavigation) }
        document.accessSession?.let { mediaNavigation.loadId.access.session = it }
        val mediaNetwork = if (mediaNavigation.matches(request.url.toString()))
            getSystemService(android.net.ConnectivityManager::class.java).activeNetwork else null
        return com.purebrowser.media.MediaRequestInterceptor.intercept(request, mediaNavigation, cookies,
            allowThirdPartyCookies = document.thirdPartyCookies,
            network = mediaNetwork,
            onNativeNavigation = { navigation ->
                stillActive() && view.post {
                    if (stillActive()) {
                        tabManager.currentTab?.mediaNavigation = navigation
                        navigator.load(navigation.url, isRedirect = true)
                    }
                }
            },
            onDownloadResponse = { navigation, response ->
                val disposition = response.responseHeaders.entries.firstOrNull { it.key.equals("Content-Disposition", true) }?.value
                val download = com.purebrowser.download.DownloadResponse.fromWebResource(response, mediaNetwork)
                val length = download.length
                val posted = view.post {
                    if (stillActive()) submitDownloadRequest(navigation.url, view.settings.userAgentString,
                        disposition, response.mimeType, length, referer = navigation.referer, response = download)
                    else download.close()
                }
                if (!posted) download.close()
                posted
            },
            onRedirectResponse = { navigation, response ->
                if (!stillActive()) false else {
                    mediaResponseHandoff.offer(navigation, response)
                    val posted = view.post {
                        if (stillActive()) {
                            tabManager.currentTab?.mediaNavigation = navigation
                            navigator.load(navigation.url, isRedirect = true)
                        } else mediaResponseHandoff.discard(response)
                    }
                    if (!posted) mediaResponseHandoff.discard(response)
                    else view.postDelayed({ mediaResponseHandoff.discard(response) }, 30_000)
                    posted
                }
            },
            onFailure = { failure ->
                if (stillActive()) {
                    mediaNavigation.loadId.failure = failure
                    view.post { if (stillActive()) applyMediaRequestFailure() }
                }
            }, isActive = stillActive)
    }

    /** A failure may arrive before onPageStarted; retain it for that load's error document. */
    private fun applyMediaRequestFailure() {
        val lifetime = tabManager.currentTab?.mediaNavigation?.loadId ?: return
        val failure = lifetime.failure?.takeUnless { lifetime.cancelled } ?: return
        val details = when (failure.kind) {
            com.purebrowser.media.MediaRequestInterceptor.FailureKind.CERTIFICATE -> getString(R.string.ui_ssl_certificate_verification_failed)
            com.purebrowser.media.MediaRequestInterceptor.FailureKind.TIMEOUT -> getString(R.string.media_request_timeout)
            com.purebrowser.media.MediaRequestInterceptor.FailureKind.REDIRECT -> getString(R.string.media_request_redirect)
            com.purebrowser.media.MediaRequestInterceptor.FailureKind.HTTP -> getString(R.string.media_request_http, failure.status)
            com.purebrowser.media.MediaRequestInterceptor.FailureKind.NETWORK -> getString(R.string.media_request_network)
        }
        state.onPageError()
        state.pageFailure = PageFailure(state.currentUrl, PageFailureKind.NETWORK, details)
        if (failure.kind == com.purebrowser.media.MediaRequestInterceptor.FailureKind.CERTIFICATE) currentCertificateError = true
        pages.readyTabId = null
    }

    override fun onNetworkHttpError(
        view: WebView,
        request: WebResourceRequest,
        statusCode: Int,
        reasonPhrase: String?,
        responseHeaders: Map<String, String>?,
    ) {
        pages.devTools.sessionFor(view)?.recordNativeHttpError(request, statusCode, reasonPhrase, responseHeaders)
    }

    override fun onNetworkResourceError(
        view: WebView,
        request: WebResourceRequest,
        code: Int,
        description: String,
    ) {
        pages.devTools.sessionFor(view)?.recordNativeResourceError(request, code, description)
    }

    // --- BrowserChromeClient.Listener ---

    override fun onProgressChanged(progress: Int) = state.onProgressChanged(progress)

    override fun onConsoleMessage(message: ConsoleMessage): Boolean {
        val owner = pages.current ?: return true
        val level = when (message.messageLevel()) {
            ConsoleMessage.MessageLevel.ERROR -> ConsoleLogLevel.ERROR
            ConsoleMessage.MessageLevel.WARNING -> ConsoleLogLevel.WARNING
            ConsoleMessage.MessageLevel.DEBUG -> ConsoleLogLevel.DEBUG
            ConsoleMessage.MessageLevel.TIP -> ConsoleLogLevel.TIP
            else -> ConsoleLogLevel.LOG
        }
        consoleLogs.add(
            owner,
            level = level,
            message = message.message(),
            sourceId = message.sourceId(),
            lineNumber = message.lineNumber(),
        )
        return true
    }

    override fun onTitleChanged(title: String?) {
        val tab = tabManager.currentTab ?: return
        val url = webView.url ?: return
        if (url != tab.url || url != state.currentUrl || !state.acceptsDocumentCallback(url)) return
        val displayTitle = LocalHtmlDocument.displayTitle(url, title)
        state.onTitleChanged(if (LocalHtmlDocument.isLocalUrl(url)) displayTitle else title)
        tab.title = displayTitle
        tabManager.notifyChanged()
    }

    override fun onIconChanged(icon: Bitmap?) {
        if (webView.url != tabManager.currentTab?.url) return
        // Update current tab favicon
        tabManager.currentTab?.let { tab ->
            // Chromium and pending Compose frames may still hold the previous bitmap.
            tab.favicon = icon
            tabManager.notifyChanged()
            if (!privacy.isIncognito && icon != null && !icon.isRecycled) {
                val url = tab.url
                val copy = runCatching { icon.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                if (copy != null) lifecycleScope.launch(Dispatchers.IO) {
                    persistSiteIcon(url, copy)
                }
            }
        }
    }

    internal suspend fun persistSiteIcon(url: String, copy: Bitmap) {
        try {
            val onHome = homeRepository.usesSiteIcon(url)
            if (bookmarkManager.isBookmarked(url) || onHome) {
                val saved = com.purebrowser.data.SiteIcons.write(this@MainActivity, url, copy)
                if (saved && onHome) {
                    val updatedIcon = homeRepository.loadSiteIcon(url)
                    if (updatedIcon != null) withContext(Dispatchers.Main) {
                        // Merge into the current list so a delayed icon does not undo an edit or removal.
                        homeShortcuts = homeShortcuts.map { shortcut ->
                            if (shortcut.url == url && !shortcut.customIcon) shortcut.copy(icon = updatedIcon)
                            else shortcut
                        }
                    }
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: android.database.SQLException) {
            // A non-essential favicon must not interrupt browsing when its database is unavailable.
            Log.w("MainActivity", "Unable to update site icon", error)
        } finally { copy.recycle() }
    }

    override fun onPermissionRequestCanceled(request: PermissionRequest) {
        websitePermissions.cancel(request)
    }

    override fun onGeolocationRequestCanceled() { websitePermissions.cancel("geolocation") }

    override fun onEnterFullscreen(view: View, callback: WebChromeClient.CustomViewCallback) {
        val tracker = pages.current?.let(pages.media::trackerOf)
        if (fullscreenView != null || tracker == null) {
            callback.onCustomViewHidden()
            return
        }
        fullscreenCallback = callback
        val site = activeSites.get(state.currentUrl)
        val host = FullscreenVideoView(
            activity = this,
            videoView = view,
            preferences = browserPreferences.video,
            enhancedPlayback = site.useEnhancedPlayback(browserPreferences.video.enhancedControls),
            tracker = tracker,
            titleProvider = { tracker.pageTitle.orEmpty() },
            canCast = { media.state.collectAsState().value.fullscreenCandidate != null },
            onExit = ::leaveFullscreen,
            onChooseSpeed = ::applyPlaybackSpeed,
            castContent = { CurrentCastPicker(onDismiss = {}, embedded = true, showMedia = false) },
            backgroundPlayback = { browserPreferences.video.backgroundPlayback },
            onBackgroundPlaybackChange = ::setBackgroundPlayback,
            onPictureInPicture = if (pipController.isAvailable) ({ pipController.enter(); Unit }) else null,
        )
        fullscreenView = host
        // DecorView manages its own children during PiP/window resize. Keep the
        // video in the Activity content container so it is measured with the new
        // bounds instead of retaining an off-screen fullscreen surface.
        findViewById<ViewGroup>(android.R.id.content).addView(host, ViewGroup.LayoutParams(-1, -1))
        host.requestFocus()
        applyWindowInsetsPolicy()
        pipController.update()
    }

    private fun leaveFullscreen() {
        val callback = fullscreenCallback
        exitFullscreenNow()
        runCatching { callback?.onCustomViewHidden() }
    }

    private fun deferFullscreenExitForBackgroundPlayback(): Boolean {
        if (fullscreenView == null || !browserPreferences.video.backgroundPlayback || isFinishing || isDestroyed ||
            isInPictureInPictureMode ||
            (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) && hasWindowFocus()) ||
            pages.current?.let(pages.media::trackerOf)?.current?.isPlaying != true
        ) return false
        deferredFullscreenExit = true
        return true
    }

    override fun onExitFullscreen() {
        if (deferFullscreenExitForBackgroundPlayback()) return
        exitFullscreenNow()
    }

    private fun exitFullscreenNow() {
        fullscreenExitJob?.cancel()
        fullscreenExitJob = null
        deferredFullscreenExit = false
        val host = fullscreenView ?: return
        fullscreenView = null
        fullscreenCallback = null
        host.release()
        (host.parent as? ViewGroup)?.removeView(host)
        // Returning from video fullscreen must land back in whatever mode was active
        // before it — browser fullscreen included — instead of unconditionally showing bars.
        applyWindowInsetsPolicy()
        if (::pipController.isInitialized) pipController.update()
    }

    override fun onShowFileChooser(
        callback: ValueCallback<Array<Uri>?>,
        params: WebChromeClient.FileChooserParams,
    ): Boolean = handleFileChooser(callback, params)

    override fun onPermissionRequest(request: PermissionRequest) {
        handlePermissionRequest(request)
    }

    override fun onGeolocationRequest(
        origin: String,
        callback: GeolocationPermissions.Callback,
    ) {
        handleGeolocationRequest(origin, callback)
    }

    override fun onCreateWindow(isDialog: Boolean, isUserGesture: Boolean): WebView? =
        createPopupTab(isUserGesture)

    override fun onPopupContentsAttached(view: WebView, opener: WebView) {
        pages.onPopupContentsAttached(view, attach = !isDestroyed && !isFinishing)
    }

    override fun onBackgroundTitleChanged(view: WebView, title: String?) {
        val tab = tabManager.tabs.firstOrNull { (popupPages[it.id] ?: pages.parked.peek(it.id))?.view === view }
        if (tab?.url != view.url) return
        tab?.let {
            it.title = LocalHtmlDocument.displayTitle(it.url, title)
            tabManager.notifyChanged()
        }
    }

    override fun onCloseWindow(window: WebView) {
        if (window === pages.current) onCloseWindow()
        else {
            val id = popupPages.idOf { it.background && it.view === window } ?: return
            closeTab(tabManager.tabs.indexOfFirst { it.id == id })
        }
    }

    override fun onCloseWindow() {
        if (tabManager.count > 1) closeTab(tabManager.currentIndex)
    }

    override fun onJsDialog(
        type: BrowserChromeClient.JsDialogType,
        origin: String,
        message: String,
        defaultValue: String?,
        result: JsResult,
    ): Boolean = handleJsDialog(type, origin, message, defaultValue, result)

    // --- Navigation ---

    override fun onUserScriptUrl(url: String): Boolean {
        val uri = url.toUri()
        if (uri.scheme?.lowercase(java.util.Locale.ROOT) !in listOf("http", "https") || uri.path?.endsWith(".user.js", true) != true) return false
        releasePopupHomeSuppressionIfBlank()
        scriptEditorExit.beforeLeaving(ScriptTarget.Import(url), ::openAfterScriptEditor)
        return true
    }

    /** Clears page-scoped work before a new URL starts, closing the old-request race window. */
    private fun prepareForNavigation() {
        lastMainFrameNavigationUrl = null
        dismissSiteInformation()
        cancelWebsitePermissions()
        cancelPendingSslError()
        dialogs.dismiss()
        dismissPageContext()
        state.revealToolbar()
        mediaProbeJob?.cancel()
        mediaProbeJob = null
        media.clear()
        pages.current?.let { view ->
            pages.media.trackerOf(view)?.reset()
            view.stopLoading()
        }
    }

    // --- Intents ---

    /** An incoming page must be visible even when a settings dialog was left open. */
    private fun dismissIncomingNavigationSurfaces() {
        sheetNavigation.clear()
        showUserScripts = false
        passwordController.clearPage()
        showSiteOrigin = null
        showManagedSites = false
        dismissSiteInformation()
        bookmarkDocuments.dismissPreview()
        scriptEditorExit.clear()
        bookmarkDraft = null
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        showWelcome = com.purebrowser.ui.shell.FirstUsePreferences(this).shouldWelcome(intent)
        handleIntent(intent, newIntent = true)
    }

    /**
     * VIEW intents are how we act as the default browser. On the initial launch with no
     * URL we load the home page; on a later intent with no URL we leave the current page
     * alone, because that is a task switch rather than a request to navigate.
     */
    private fun openTextDocument(uri: Uri, type: String?, returnToPage: Boolean = false) {
        try {
            startActivity(textDocumentIntent(uri, type).putExtra(PlainTextActivity.RETURN_TO_PAGE, returnToPage))
        } catch (_: SecurityException) {
            toast(getString(R.string.plain_text_open_failed))
        }
    }

    private fun isLocalHtmlOwner(document: LocalHtmlDocument, automatic: Boolean = false): Boolean =
        !privacy.isTransitioning &&
            tabManager.currentTab?.localHtml === document &&
            document.sameOrigin(state.currentUrl) &&
            (!automatic || document.resourceTree == null)

    private fun requestLocalHtmlDirectory(document: LocalHtmlDocument, automatic: Boolean = false) {
        if (sessionState.pendingLocalHtmlDirectory != null || !isLocalHtmlOwner(document, automatic)) return
        sessionState.pendingLocalHtmlDirectory = document
        try {
            localHtmlDirectoryLauncher.launch(document.uri)
        } catch (_: android.content.ActivityNotFoundException) {
            sessionState.pendingLocalHtmlDirectory = null
            toast(getString(R.string.local_html_folder_unavailable))
        }
    }

    private fun handleIntent(intent: Intent, newIntent: Boolean = false) {
        @Suppress("DEPRECATION")
        val fileUri = if (intent.action == Intent.ACTION_VIEW) intent.data
            else if (intent.action == Intent.ACTION_SEND) intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri else null
        if (fileUri != null && !acceptsIncomingDocument(intent, fileUri, newIntent)) {
            // A resolver may not carry the sender's URI grant through to us.
            // Ask for a fresh file selection, never read the unverified URI or a raw path.
            if (canReselectHtml(intent, fileUri)) {
                try {
                    localHtmlFileLauncher.launch(arrayOf("text/html"))
                } catch (_: android.content.ActivityNotFoundException) {
                    toast(getString(R.string.local_html_open_failed))
                }
                return
            }
            // Only content documents use this boundary; ordinary web URLs continue below.
            if (fileUri.scheme.equals("content", ignoreCase = true)) {
                val msg = if (LocalHtmlDocument.accepts(intent.type)) R.string.local_html_open_failed else R.string.plain_text_open_failed
                toast(getString(msg))
                return
            }
        }
        // Android exposes currentCaller only during onNewIntent. Defer opening, never validation.
        val downloadId = if (intent.action == DownloadTransferService.ACTION_SHOW_DOWNLOAD)
            intent.getLongExtra(DownloadTransferService.EXTRA_DOWNLOAD_ID, 0L) else null
        dispatchLaunch(PendingLaunch(intent.action, fileUri, intent.type, intentNavigationText(intent), downloadId))
    }

    private fun dispatchLaunch(request: PendingLaunch) {
        if (!sessionState.initialized) {
            val fileUri = request.fileUri
            val downloadId = request.downloadId
            // Keep only the latest actionable request, without retaining this Activity or the Intent.
            val localDocument = fileUri?.scheme?.lowercase(java.util.Locale.ROOT) in setOf("content", "file")
            when {
                localDocument || downloadId != null -> {
                    sessionState.discardExternalNavigation()
                    sessionState.pendingLaunch = request
                }
                request.text != null -> sessionState.retainExternalNavigation(request.text)
            }
            return
        }
        openValidatedIntent(request)
    }

    private fun openValidatedIntent(request: PendingLaunch) {
        val fileUri = request.fileUri
        val rawType = request.mimeType?.substringBefore(';')?.trim()?.lowercase(java.util.Locale.ROOT)
        val fileType = if (rawType.isNullOrEmpty() || rawType == "application/octet-stream" || rawType == "*/*") {
            fileUri?.takeIf { it.scheme.equals("content", ignoreCase = true) }?.let {
                try { contentResolver.getType(it) } catch (_: SecurityException) { null }
            } ?: request.mimeType
        } else request.mimeType
        if (fileUri != null && fileUri.scheme.equals("content", ignoreCase = true) && LocalHtmlDocument.accepts(fileType)) {
            scriptEditorExit.beforeLeaving(ScriptTarget.Html(request), ::openAfterScriptEditor)
            return
        }
        if (request.downloadId != null) {
            scriptEditorExit.beforeLeaving(ScriptTarget.Download(request.downloadId), ::openAfterScriptEditor)
            return
        }
        // A shared text file has a stream, not EXTRA_TEXT. Send it to the local reader; the
        // browser itself keeps WebView's file/content access off.
        if (request.action == Intent.ACTION_SEND) {
            if (fileUri != null && PlainTextMimeTypes.accepts(fileType)) {
                openTextDocument(fileUri, fileType)
                return
            }
        }
        if (request.action == Intent.ACTION_VIEW && fileUri != null && fileUri.scheme?.lowercase() in setOf("content", "file")) {
            if (PlainTextMimeTypes.accepts(fileType)) openTextDocument(fileUri, fileType)
            else toast(getString(R.string.plain_text_open_failed))
            return
        }
        val url = request.text
        if (!url.isNullOrBlank()) scriptEditorExit.beforeLeaving(ScriptTarget.Link(url), ::openAfterScriptEditor)
    }

    /** Only approved requests may enter the queues resumed automatically by a replacement window. */
    private fun openAfterScriptEditor(target: ScriptTarget) {
        when (target) {
            ScriptTarget.Back -> Unit
            is ScriptTarget.Import -> {
                scriptEditorExit.importUrl = target.url
                // A settings route already owns the editor and its back stack.
                showUserScripts = sheet != Sheet.USER_SCRIPTS
            }
            is ScriptTarget.Link -> resumePendingExternalNavigation(sessionState.retainExternalNavigation(target.text).id)
            is ScriptTarget.Download -> {
                showUserScripts = false
                showSiteOrigin = null
                showManagedSites = false
                sessionState.downloadFocusId = target.id.takeIf { it != 0L }
                openSheet(Sheet.DOWNLOADS)
            }
            is ScriptTarget.Html -> {
                val request = target.launch
                sessionState.discardExternalNavigation()
                sessionState.pendingLaunch = request
                fun discard() {
                    if (sessionState.pendingLaunch === request) sessionState.pendingLaunch = null
                }
                fun open() {
                    if (sessionState.pendingLaunch !== request) return
                    sessionState.pendingLaunch = null
                    sessionState.openLocalHtml(requireNotNull(request.fileUri))
                }
                if (!navigationReadiness.awaitPrivacy(onDiscard = ::discard, action = ::open)) open()
            }
        }
    }

    private fun resumePendingExternalNavigation(expectedId: Long? = null) {
        val request = sessionState.pendingExternalNavigation ?: run {
            resumedExternalNavigation = null
            return
        }
        if (expectedId != null && request.id != expectedId) return
        if (resumedExternalNavigation == request.id) return
        resumedExternalNavigation = request.id
        dismissIncomingNavigationSurfaces()
        navigator.openIncoming(request.text) {
            sessionState.finishExternalNavigation(request.id)
            if (resumedExternalNavigation == request.id) resumedExternalNavigation = null
        }
    }

    // --- Back handling ---

    // This is Activity's public input hook. AndroidX marks its forwarding override
    // restricted, but dispatch must run before Chromium consumes browser shortcuts.
    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        // Chromium can consume a Back key before our full-screen view sees it.
        // The current activity window owns this key; modal dialogs have their own window.
        if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK && fullscreenView != null) {
            return fullscreenView!!.dispatchKeyEvent(event)
        }
        // Hardware keyboard: F11 toggles browser fullscreen; Esc walks the overlay
        // priority like back but never steps page history.
        if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            when (event.keyCode) {
                android.view.KeyEvent.KEYCODE_F11 -> {
                    setBrowserFullscreenEnabled(!browserPreferences.browserFullscreenEnabled)
                    return true
                }
                android.view.KeyEvent.KEYCODE_ESCAPE -> if (handleEscapeKey()) return true
            }
        }
        // Chromium consumes some Ctrl combinations before Activity.onKeyShortcut.
        // Browser commands own the key-down; ordinary text keys still reach the page.
        if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
            event.isCtrlPressed && event.keyCode in setOf(android.view.KeyEvent.KEYCODE_L,
                android.view.KeyEvent.KEYCODE_T, android.view.KeyEvent.KEYCODE_W, android.view.KeyEvent.KEYCODE_R,
                android.view.KeyEvent.KEYCODE_F, android.view.KeyEvent.KEYCODE_TAB)) {
            return onKeyShortcut(event.keyCode, event)
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * Esc walks the same overlay priority as the back gesture — video fullscreen, sheet,
     * find bar, omnibar editing, browser fullscreen — but stops there: it never
     * navigates page history or triggers the exit confirmation.
     */
    private fun handleEscapeKey(): Boolean {
        readerRequest++
        speechRequest++
        when {
            profileUnavailable -> { setIncognitoEnabled(false); return true }
            fullscreenView != null -> {
                if (fullscreenView?.handleBack() != true) leaveFullscreen()
                return true
            }
            inspectPicking -> { stopElementPicker(); return true }
            sheetNavigation.current != null -> {
                dismissSheet(sheetNavigation.current!!)
                return true
            }
            elementPicker != null -> {
                stopElementPicker()
                return true
            }
            state.isFindBarVisible -> {
                webView.clearMatches()
                state.hideFindBar()
                return true
            }
            state.isOmnibarFocused -> {
                // Reuse the back chain so Compose clears focus and hides the keyboard
                // properly instead of only flipping the state flag.
                onBackPressedDispatcher.onBackPressed()
                return true
            }
            readerSession != null -> { closeReader(); return true }
            isBrowserFullscreenImmersive -> {
                setBrowserFullscreenEnabled(false)
                return true
            }
            else -> return false
        }
    }

    override fun onKeyShortcut(keyCode: Int, event: android.view.KeyEvent): Boolean {
        // The recovery surface owns input until a page is attached again. Browser shortcuts
        // cannot operate on the deliberately absent WebView or change its pending tab state.
        if (profileUnavailable && event.isCtrlPressed) return true
        if (event.isCtrlPressed) {
            when (keyCode) {
                android.view.KeyEvent.KEYCODE_L -> { state.revealToolbar(); state.onOmnibarFocusChange(true) }
                android.view.KeyEvent.KEYCODE_T -> { if (state.isOmnibarFocused) state.onOmnibarFocusChange(false); createNewTab() }
                android.view.KeyEvent.KEYCODE_W -> {
                    if (state.isOmnibarFocused) state.onOmnibarFocusChange(false)
                    if (!closeTab(tabManager.currentIndex) && tabManager.currentTab?.pinned == true) {
                        toast(getString(R.string.tab_pinned_close_hint))
                    }
                }
                android.view.KeyEvent.KEYCODE_R -> if (state.pageFailure != null) retryFailedPage() else navigator.reload()
                android.view.KeyEvent.KEYCODE_F -> { if (state.isOmnibarFocused) state.onOmnibarFocusChange(false); state.showFindBar() }
                android.view.KeyEvent.KEYCODE_TAB -> {
                    if (state.isOmnibarFocused) state.onOmnibarFocusChange(false)
                    switchToTab((tabManager.currentIndex + (if (event.isShiftPressed) -1 else 1) + tabManager.count) % tabManager.count)
                }
                else -> return super.onKeyShortcut(keyCode, event)
            }
            return true
        }
        return super.onKeyShortcut(keyCode, event)
    }

    /**
     * The cases Compose cannot own, in priority order. Omnibar focus is handled by a
     * BackHandler inside the composition, which registers later and therefore runs first.
     */
    private fun setUpBackHandling() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                readerRequest++ // A late extraction must not reopen reading after Back.
                speechRequest++
                when {
                    profileUnavailable -> setIncognitoEnabled(false)
                    fullscreenView != null -> {
                        if (fullscreenView?.handleBack() != true) leaveFullscreen()
                    }
                    inspectPicking -> stopElementPicker()
                    sheetNavigation.current != null -> dismissSheet(sheetNavigation.current!!)
                    // A pick is the last thing put over the page and has no other way out: the page
                    // cannot be touched while it is running, so cancel it before anything the page
                    // itself would answer.
                    elementPicker != null -> stopElementPicker()
                    // Find is an overlay like the picker: Back closes it before it can step
                    // page history, exactly as Escape already does.
                    state.isFindBarVisible -> {
                        webView.clearMatches()
                        state.hideFindBar()
                    }
                    // Every overlay is closed and the chrome is hidden: back is the user's
                    // way out of immersion, not a page-history step.
                    readerSession != null -> closeReader()
                    isBrowserFullscreenImmersive -> setBrowserFullscreenEnabled(false)
                    navigateBackAcrossTabs() -> Unit
                    else -> confirmExit()
                }
            }
        })
    }

    /** A child tab is not a root task: exhaust its own history before closing it. */
    private fun navigateBackAcrossTabs(): Boolean {
        if (isCurrentWebView(webView) && webView.canGoBack()) {
            exitConfirmation.reset()
            navigator.navigateHistory(-1)
            return true
        }
        if (tabManager.count > 1 && tabManager.currentTab?.pinned != true) {
            closeTab(tabManager.currentIndex)
            return true
        }
        return false
    }

    private fun confirmExit() {
        if (exitConfirmation.onBack(SystemClock.uptimeMillis())) {
            exitBrowser()
        } else {
            toast(getString(R.string.press_back_again))
        }
    }

    private fun openSheet(destination: Sheet) {
        exitConfirmation.reset()
        sheetNavigation.open(destination)
        // A library page must not re-query while its own transition runs, so the menu refreshes
        // them before any of them is opened.
        if (destination == Sheet.MENU) {
            historyLibrary.refresh()
            bookmarkLibrary.refresh()
        }
    }

    private fun dismissSheet(owner: BrowserSheetNavigation.Presentation) {
        // A page translation continues after its sheet is dismissed. The floating page control
        // owns stopping/restoring it, so closing the sheet no longer silently kills a job.
        if (sheetNavigation.back(owner)) exitConfirmation.reset()
    }

    /** Outside dismissal removes the whole route stack and any Activity-owned child-page state. */
    private fun dismissSheetStack() {
        showSiteOrigin = null
        sheetNavigation.clear()
        exitConfirmation.reset()
    }

    private fun sheetAction(owner: BrowserSheetNavigation.Presentation, action: () -> Unit) {
        if (sheetNavigation.close(owner)) {
            exitConfirmation.reset()
            action()
        }
    }

    // --- System bars ---

    private fun setSystemBarsVisible(visible: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (visible) {
            controller.show(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    /** Immersive and nothing revealed on top: back leaves fullscreen instead of history. */
    private val isBrowserFullscreenImmersive: Boolean
        get() = browserPreferences.browserFullscreenEnabled && !state.isChromeRevealed &&
            !state.isOmnibarFocused && !state.isFindBarVisible

    /**
     * The one place that decides system-bar visibility, so no branch calls show/hide on
     * its own. Video fullscreen keeps its own immersive policy; browser fullscreen hides
     * the bars only while its chrome is fully hidden, so a revealed omnibar or find bar
     * brings them back, and any native sheet showing keeps them visible. In PiP the
     * system owns the window and the activity must not fight it.
     */
    private fun applyWindowInsetsPolicy() {
        if (isFinishing || isDestroyed || isInPictureInPictureMode) return
        setSystemBarsVisible(shouldShowSystemBars())
    }

    private fun shouldShowSystemBars(): Boolean {
        if (fullscreenView != null) return false
        if (!browserPreferences.browserFullscreenEnabled) return true
        if (sheetNavigation.current != null) return true
        if (state.isChromeRevealed || state.isOmnibarFocused || state.isFindBarVisible) return true
        return false
    }

    // --- Lifecycle ---

    override fun setPlaying(playing: Boolean) {
        if (playing && !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) &&
            !isInPictureInPictureMode && !browserPreferences.video.backgroundPlayback) return
        pages.current?.let { view ->
            setMediaWindowVisibilityPolicy(view, playing && browserPreferences.video.backgroundPlayback)
            if (playing) pages.media.trackerOf(view)?.setSuspended(false)
            if (playing) pages.media.trackerOf(view)?.setPlaying(true) else pages.media.trackerOf(view)?.pauseAll()
        }
    }

    override fun seek(positionMs: Long) { pages.current?.let { pages.media.trackerOf(it)?.seekTo(positionMs / 1000.0) } }
    override fun openIntent(): Intent = Intent(this, javaClass).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    override fun onUserLeaveHint() {
        if (android.os.Build.VERSION.SDK_INT < 31 && ::pipController.isInitialized) {
            pipController.enterAutomatically()
        }
        super.onUserLeaveHint()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (::pipController.isInitialized) pipController.modeChanged(isInPictureInPictureMode)
        if (isInPictureInPictureMode) pictureInPictureSession = true
        else if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
            pictureInPictureSession = false
        } else if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            stopHiddenMedia()
            leaveFullscreen()
        }
    }

    private fun stopHiddenMedia() {
        pages.current?.let { view ->
            setMediaWindowVisibilityPolicy(view, false)
            pages.media.trackerOf(view)?.setSuspended(true)
            view.onPause()
        }
        systemMedia.detach(this)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            resolveDeferredFullscreenExit()
            // Dialog windows can clear immersive flags on older Android versions. Only the
            // video host may steal focus here; browser fullscreen must never grab it away
            // from the WebView or a half-typed omnibar draft.
            fullscreenView?.requestFocus()
            applyWindowInsetsPolicy()
        }
    }

    private fun requestDefaultBrowser() {
        runCatching {
            defaultBrowserLauncher.launch(DefaultBrowser.requestIntent(this))
        }.recoverCatching {
            defaultBrowserLauncher.launch(DefaultBrowser.settingsIntent())
        }.onFailure { toast(getString(R.string.ui_unable_to_open_default_app_settings)) }
    }

    private fun persistNormalSession(savePageHistory: Boolean = true): Job? {
        if (!::normalTabManager.isInitialized || !sessionState.initialized) return null
        if (savePageHistory && !privacy.isIncognito && pages.readyTabId == normalTabManager.currentTab?.id) {
            pages.current?.let { normalTabManager.saveCurrentState(it) }
        }
        return if (restoreLastSession) normalTabManager.saveMetadata(this, NORMAL_TABS_PREFS)
        else normalTabManager.clearMetadata(this, NORMAL_TABS_PREFS)
    }

    private var exiting = false

    private fun exitBrowser() {
        if (exiting) return
        exiting = true
        // One preference snapshot decides both the persistent cleanup marker and this session's
        // finish. The retained job has no Activity callback; whichever window is current finishes.
        sessionState.requestExit(
            clearOnExit = browserPreferences.clearOnExit,
            clearScope = browserPreferences.clearScope,
            restoreLastSession = restoreLastSession,
            preferenceName = NORMAL_TABS_PREFS,
        )
    }

    private fun finishExitWindow() {
        sheetNavigation.clear()
        pages.current?.let {
            it.stopLoading()
            it.onPause()
        }
        // After process death a system picker can be the task's surviving root.
        // Finish only our current AppTask so Exit also removes that stale child UI.
        val currentTask = runCatching {
            getSystemService(ActivityManager::class.java).appTasks.firstOrNull { it.taskInfo?.taskId == taskId }
        }.getOrNull()
        if (currentTask == null || runCatching { currentTask.finishAndRemoveTask() }.isFailure) {
            finishAndRemoveTask()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // Complete tab metadata belongs to the retained ViewModel and optional disk session, not Binder.
        outState.putString(STATE_PROCESS_SESSION, PROCESS_SESSION)
        pendingLocalHtmlRestoreTabId?.let { outState.putString(STATE_LOCAL_HTML_RESTORE_TAB, it) }
        outState.putStringArrayList(STATE_SHEET_ROUTES, ArrayList(sheetNavigation.routes.map { it.destination.name }))
        outState.putLongArray(STATE_SHEET_KEYS, sheetNavigation.routes.map { it.key }.toLongArray())
        outState.putBoolean("welcome_open", showWelcome)
        outState.putBoolean(STATE_USER_SCRIPTS_OPEN, showUserScripts)
        outState.putBoolean(STATE_MANAGED_SITES_OPEN, showManagedSites)
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        if (!isChangingConfigurations) {
            passwordController.clearPage()
            if (::pages.isInitialized) pages.clearPasswordSession()
            passwordAccess.clear()
            settingsDocuments.clearSensitiveState()
            (application as App).lockPasswords()
        }
        // Save on backgrounding and recreation even when the user did not choose Exit.
        persistNormalSession(savePageHistory = false)
        // A visible PiP Activity normally stays STARTED, but some OEMs call onStop while the
        // window is still pinned. Only a PiP that has actually gone away may silence the player,
        // otherwise background-playback preference must not revive a closed PiP.
        if (::privacy.isInitialized) {
            val pipVisible = pictureInPictureSession && isInPictureInPictureMode
            when {
                pipVisible -> Unit
                pictureInPictureSession -> {
                    stopHiddenMedia()
                    leaveFullscreen()
                }
                !browserPreferences.video.backgroundPlayback -> stopHiddenMedia()
            }
        }
        super.onStop()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!::pages.isInitialized) return
        // UI_HIDDEN (20) and BACKGROUND (40) occur in normal hidden/cached lifecycle and keep
        // documents and thumbnails. RUNNING_LOW (10) and RUNNING_CRITICAL (15) evict one oldest
        // parked page in the current mode per callback. COMPLETE (80) clears
        // normal and private thumbnails and releases background WebViews. No resident-tab cap.
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> {
                thumbnailRequest++
                normalTabManager.tabs.forEach { it.thumbnail = null }
                incognitoTabManager.tabs.forEach { it.thumbnail = null }
                releaseBackgroundWindowsForMemory()
            }
            level == ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> Unit
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> Unit
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> evictOldestParkedPage()
        }
    }

    /** Extreme pressure may end window communication, but keeps tabs/URLs recoverable. */
    private fun releaseBackgroundWindowsForMemory() {
        pages.parked.clear()
        val released = popupPages.clear()
        released.forEach { page ->
            page.background = false
            if (page.view !== pages.current) {
                // Do not allocate a large WebView state bundle while under memory pressure.
                tabManager.tabs.firstOrNull { it.id == page.tab.id }?.let { tab ->
                    if (!tab.reloadOnSelect) tab.url = page.document.url
                    tab.savedState = null
                }
                downloadRequests.startDocument(page.tab.id)
                disposePopupPage(page)
            }
        }
        if (released.any { it.view !== pages.current }) {
            tabManager.notifyChanged()
            persistNormalSession(savePageHistory = false)
        }
    }

    override fun onPause() {
        fullscreenExitJob?.cancel()
        fullscreenExitJob = null
        cast.setVisible(false)
        dismissPageContext()
        fullscreenView?.cancelTransientControls()
        super.onPause()
        // onStop applies the explicit media/background policy; Chromium owns its timers.
    }

    override fun onResume() {
        if (::preferencesRepository.isInitialized) lifecycleScope.launch {
            // A recreated window can resume before the old window's confirmed write finishes.
            val current = sessionState.fullscreenPreference.effective(preferencesRepository.loadAfterChange())
            val fullscreenChanged = current.browserFullscreenEnabled != browserPreferences.browserFullscreenEnabled
            browserPreferences = current
            if (fullscreenChanged) applyWindowInsetsPolicy()
        }
        cast.setVisible(sheet == Sheet.CAST)
        super.onResume()
        if (returningFromSpeechSettings && ::readerSpeech.isInitialized) {
            returningFromSpeechSettings = false
            readerSpeech.refreshEngine()
        }
        if (!isInPictureInPictureMode) pictureInPictureSession = false
        isDefaultBrowser = DefaultBrowser.isDefault(this)
        // Returning from the system permission dialog or notification pages must be
        // reflected by the settings row without re-asking for anything.
        if (::preferencesRepository.isInitialized) {
            downloadNotificationsEnabled = com.purebrowser.download.DownloadNotificationGuide.isEnabled(this)
        }
        downloadHandler.resumeInterrupted()
        pages.current?.onResume()
        val currentTracker = pages.current?.let(pages.media::trackerOf)
        currentTracker?.setSuspended(false)
        resolveDeferredFullscreenExit()
    }

    private fun resolveDeferredFullscreenExit() {
        if (!deferredFullscreenExit || fullscreenExitJob?.isActive == true || !hasWindowFocus() ||
            !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        val tracker = pages.current?.let(pages.media::trackerOf)
        if (tracker == null) {
            leaveFullscreen()
            return
        }
        tracker.probe()
        fullscreenExitJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(750)
            if (!hasWindowFocus()) return@launch
            val signal = tracker.current
            if (signal.isFullscreen && signal.isPlaying && browserPreferences.video.backgroundPlayback) {
                deferredFullscreenExit = false
                fullscreenView?.update(signal)
                applyWindowInsetsPolicy()
            } else leaveFullscreen()
        }
    }

    override fun onDestroy() {
        requestOwnership.clear()
        endArticle()
        if (!::pages.isInitialized) {
            super.onDestroy()
            return
        }
        mediaResponseHandoff.close()
        if (isChangingConfigurations && ::tabManager.isInitialized) saveCurrentTab()
        dialogs.dismiss()
        if (::pipController.isInitialized) pipController.close()
        systemMedia.detach(this)
        clearResidentTabs()
        cast.setVisible(false)
        cast.cancel()
        dismissPageContext()
        mediaProbeJob?.cancel()
        mediaProbeJob = null
        leaveFullscreen()
        if (::fileChooser.isInitialized) fileChooser.close()
        cancelWebsitePermissions()
        certificateChallenge.cancel()

        // The pool defers native teardown only until pending Chromium transports finish.
        if (::pages.isInitialized) pages.close()

        // ViewModel clears tab resources and private storage only when this window ends.
        // The bookmark and history repositories are process-scoped (App.bookmarks); closing
        // them here is what throttled a running settings import into a silent partial apply.

        super.onDestroy()
    }

    // --- Helpers ---

    /** Refreshes runtime state from the repositories an import has just updated, then reports. */
    private fun reportImportedSettings(outcome: com.purebrowser.backup.ImportOutcome, importedTabs: TabManager.StoredTabs?) {
        val result = outcome.result
        val previousWish = outcome.previousIncognitoWish ?: browserPreferences.incognitoEnabled
        // A successful explicit import replaces any session-only exit fallback.
        if ("browser" in result.applied && outcome.carriedFullscreenSetting) {
            sessionState.fullscreenPreference.acceptImport()
        }
        // One coherent runtime refresh; the repositories are now the source of truth.
        browserPreferences = loadBrowserPreferences()
        syncBackgroundPlayback()
        applyCookiePolicy()
        readerStyle = com.purebrowser.reader.ReaderStyle.load(this)
        readerSpeech.reloadRate()
        translation.reloadSettings(discardPendingSave = true)
        searchEngine = searchEngineManager.getCurrentEngine()
        availableSearchEngines = searchEngineManager.getAvailableEngines()
        imageSearchEngine = imageSearchEngineManager.getCurrentEngine()
        availableImageSearchEngines = imageSearchEngineManager.getAvailableEngines()
        homeRepository.loadSettings().let { settings ->
            homepageMode = settings.mode
            homeUrl = settings.fixedUrl
            restoreLastSession = settings.restoreLastSession
        }
        downloadSettings = downloadSettingsRepository.load()
        loadBookmarks()
        loadHistory()
        refreshBookmarkStatus(state.currentUrl)
        if ("sites" in result.applied) {
            pages.current?.let { applySiteSettings(it, state.currentUrl) }
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val shortcuts = homeRepository.loadShortcuts()
            withContext(Dispatchers.Main) { homeShortcuts = shortcuts }
        }
        if (importedTabs != null) {
            if (!privacy.isIncognito) {
                pages.current?.stopLoading()
                clearResidentTabs()
                pages.ownerTabId = null
                publishOwnership()
                pages.readyTabId = null
            }
            normalTabManager.cleanup()
            if (!normalTabManager.restoreMetadata(importedTabs)) normalTabManager.createTab()
            // The queued startup restore already uses the latest stack. Replacing that wait
            // would discard the incoming link queued behind it.
            if (!privacy.isIncognito && !sessionState.pendingPrivateStart) loadCurrentTab()
            persistNormalSession()
        }
        if ("browser" in result.applied) {
            if (sessionState.pendingPrivateStart) {
                // Keep startup's queued navigation and silent entry even if cleanup just
                // completed and the waiting coroutine has not resumed yet.
                if (!browserPreferences.incognitoEnabled) sessionState.pendingPrivateStart = false
            } else if (browserPreferences.incognitoEnabled != privacy.isIncognito) {
                endArticle()
                setIncognitoEnabled(browserPreferences.incognitoEnabled, imported = true, previousWish = previousWish)
            }
        }
        val appliedGroups = result.displayApplied
        val languageNote = if (result.skippedLanguage) {
            "\n" + getString(R.string.settings_import_language_skipped)
        } else ""
        if (result.failed.isEmpty()) {
            toast(
                resources.getQuantityString(R.plurals.settings_imported, appliedGroups.size, appliedGroups.size) +
                    (if (result.pendingFilterUpdates > 0) {
                        "\n" + getString(R.string.settings_import_filter_updates, result.pendingFilterUpdates)
                    } else "") + languageNote,
            )
            // Say how much browsing data actually landed: a merge can add nothing.
            if (result.importedBookmarks > 0 || result.importedHistory > 0) {
                toast(
                    getString(
                        R.string.settings_import_library_added,
                        result.importedBookmarks, result.importedHistory,
                    ),
                )
            }
        } else {
            // Name the failing groups: a count alone cannot tell the user what to re-check.
            val names = result.displayFailed.map(::settingsGroupName).joinToString("、")
            toast(
                resources.getQuantityString(R.plurals.settings_import_partial, appliedGroups.size, appliedGroups.size, names) +
                    languageNote,
            )
        }
    }

    private fun settingsGroupName(groupId: String): String =
        com.purebrowser.ui.settings.settingsGroupTitle(groupId)?.let(::getString) ?: groupId

    /**
     * Transient feedback. Material 3 has no toast: an in-app message is a snackbar, which can
     * carry an action and reaches TalkBack. Before the UI is resumed an ordinary message uses
     * the platform toast, while actions and important results wait for RESUMED: a toast
     * cannot carry the button, and silently dropping an undo is worse than showing it late.
     */
    private fun toast(message: String, important: Boolean = false) =
        snackbar(message, important = important)

    private fun snackbar(
        message: String,
        actionLabel: String? = null,
        important: Boolean = false,
        ownerTabId: String? = null,
        onAction: (() -> Unit)? = null,
    ) {
        enqueueSnackbar(message, actionLabel, important, ownerTabId, onAction, null)
    }

    private fun enqueueSnackbar(
        message: String,
        actionLabel: String? = null,
        important: Boolean = false,
        ownerTabId: String? = null,
        onAction: (() -> Unit)? = null,
        onDone: ((Boolean) -> Unit)? = null,
    ): Boolean {
        if (isFinishing || isDestroyed) {
            onDone?.invoke(false)
            return false
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread { enqueueSnackbar(message, actionLabel, important, ownerTabId, onAction, onDone) }
            return true
        }
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            if (actionLabel == null && !important && onDone == null) {
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                return true
            }
            // Actions and important results wait for the RESUMED lifecycle observer;
            // platform toasts cannot preserve an undo button or a complete result.
            val accepted = feedbackQueue.add(FeedbackMessage(message, actionLabel, onAction, important, ownerTabId, onDone), null, null)
            if (!accepted) onDone?.invoke(false)
            return accepted
        }
        val current = snackbarHostState.currentSnackbarData
        val accepted = feedbackQueue.add(
            FeedbackMessage(message, actionLabel, onAction, important, ownerTabId, onDone),
            current?.visuals?.message,
            current?.visuals?.actionLabel,
        )
        if (!accepted) {
            onDone?.invoke(false)
            return false
        }
        startFeedbackIfResumed()
        return true
    }

    /**
     * Starts the queue only while the window can host a snackbar. A paused Activity leaves
     * queued action messages intact; the RESUMED lifecycle observer calls this again.
     */
    private fun startFeedbackIfResumed() {
        if (feedbackQueue.isEmpty()) return
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val current = snackbarHostState.currentSnackbarData
        if (current != null && current.visuals.actionLabel == null && feedbackQueue.hasAction()) {
            // An undo is time-sensitive and may replace an ordinary status. Check importance
            // explicitly and re-queue the result before dismissal, so it reappears afterwards.
            (current.visuals as? FeedbackMessage)
                ?.takeIf { it.important }
                ?.let {
                    if (feedbackQueue.restoreInterrupted(it)) it.requeued = true
                }
            current.dismiss()
        }
        if (feedbackDraining) return
        feedbackDraining = true
        lifecycleScope.launch { drainFeedback() }
    }

    private suspend fun drainFeedback() {
        try {
            while (true) {
                // Never consume a queued undo while the window cannot show it. Any message
                // already on screen keeps its own timeout; the rest wait for onResume.
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) break
                val next = feedbackQueue.removeFirst() ?: break
                next.requeued = false
                if (next.ownerTabId != null && next.ownerTabId != tabManager.currentTab?.id) {
                    runCatching { next.onDone?.invoke(false) }
                    continue
                }
                val result = snackbarHostState.showSnackbar(next)
                val clicked = result == SnackbarResult.ActionPerformed
                val sameOwner = next.ownerTabId == null || next.ownerTabId == tabManager.currentTab?.id
                val invokedAction = clicked && sameOwner
                if (invokedAction) {
                    runCatching { next.onAction?.invoke() }
                        .onFailure { Log.w(TAG, "Snackbar action failed", it) }
                }
                if (!next.requeued) {
                    runCatching { next.onDone?.invoke(invokedAction) }
                        .onFailure { Log.w(TAG, "Snackbar completion callback failed", it) }
                }
            }
        } finally {
            feedbackDraining = false
            // Every caller and this loop run on the main thread, so a message added while the
            // loop was unwinding would otherwise sit here until the next one arrives.
            startFeedbackIfResumed()
        }
    }

    /**
     * Stores one rule the user built by hand, says what became of it, and hands its outcome to
     * [then] on the main thread.
     *
     * The store is the only thing that knows whether a rule was new, already there, or refused, so
     * every outcome gets its own message: a tap that blocked nothing must not be reported as a
     * block, and a rule the app would not keep must not be reported as saved. [added] is the one
     * message that differs between the ways a rule is made, because where to undo it from depends
     * on what was blocked.
     */
    private fun addUserRule(rule: String, added: String, then: (Boolean) -> Unit = {}) {
        lifecycleScope.launch {
            when (customFilter.addUserRule(rule)) {
                // The rule is in the list either way, so the element is hidden either way; only the
                // message differs. A rule that was refused never hides anything, so the picker does
                // not leave the user with an element gone and nothing stored to bring it back.
                FilterSubscriptions.RuleChange.ADDED -> {
                    toast(if (filter.enabled.value) added else getString(R.string.filter_user_rule_saved_disabled))
                    then(true)
                }
                FilterSubscriptions.RuleChange.ALREADY_PRESENT -> {
                    toast(getString(if (filter.enabled.value) R.string.filter_user_rule_present else R.string.filter_user_rule_saved_disabled))
                    then(true)
                }
                FilterSubscriptions.RuleChange.INVALID -> { toast(getString(R.string.filter_user_rule_invalid)); then(false) }
                FilterSubscriptions.RuleChange.FULL -> { toast(getString(R.string.filter_user_rule_full)); then(false) }
                FilterSubscriptions.RuleChange.TOO_LARGE -> { toast(getString(R.string.filter_user_rule_too_large)); then(false) }
                FilterSubscriptions.RuleChange.SAVE_FAILED -> { toast(getString(R.string.filter_user_rule_failed)); then(false) }
            }
        }
    }

    /**
     * The rule itself is written for the engine, not for reading: the message names what the user
     * pointed at instead, which is what they can still recognise.
     */
    private fun subjectOf(rule: String): String = rule.removePrefix("||").removeSuffix("^")

    /**
     * Hides one image in the document that is open right now, without storing anything.
     *
     * The image keeps its own address, so it is matched by that: the same file served from the same
     * address elsewhere on this page goes away with it, which is usually the same ad in a second
     * slot. The hiding lives in the document and dies with it, so a reload brings the image back —
     * that is the point of this action rather than a limitation, and the message says so.
     */
    private fun hideImageForNow(url: String) {
        val target = pages.current ?: return
        // evaluateJavascript runs against whatever document the WebView holds when the script is
        // executed, and that is asynchronous. A navigation started in between would hide the image
        // at this address in the *new* page — a document the user asked nothing about — so the
        // document is captured and re-checked before the script is sent.
        val epoch = permissionEpoch
        val documentUrl = target.url
        if (!isSameDocument(target, epoch, documentUrl)) return
        // The message follows what happened: an address that names no image on the page is said out
        // loud rather than reported as a hide that did not occur.
        PageHide.hideMatchingImage(target, url) { hidden ->
            if (!isSameDocument(target, epoch, documentUrl)) return@hideMatchingImage
            toast(getString(if (hidden > 0) R.string.filter_user_rule_hidden else R.string.filter_user_rule_hidden_none))
        }
    }

    /**
     * Whether [view] is still showing the document a deferred action was started on.
     *
     * The epoch advances on every navigation, and the URL catches a reload that reuses the same
     * WebView without the epoch having moved. Both halves are needed: one names the document, the
     * other names what it contains.
     */
    private fun isSameDocument(view: WebView, epoch: Long, url: String?): Boolean =
        !isFinishing && !isDestroyed && permissionEpoch == epoch &&
            isCurrentWebView(view) && view.url == url

    /**
     * The picker for the WebView it was started on, and what it has to say for itself.
     *
     * A pick belongs to one document: the page's own copy of it is gone the moment that document
     * is, so nothing about it is kept past a page change.
     */
    private var elementPicker by mutableStateOf<ElementPickerState?>(null)
    private var pickerOwner: WebView? = null
    private var inspectPicking by mutableStateOf(false)

    /** Null for a WebView that was never configured, which is what [ElementPicker.start] refuses. */
    private fun pickerFor(view: WebView): ElementPicker? = pages.pickerFor(view)

    /**
     * What the userscript layer is doing for the page on screen, as Compose state.
     *
     * Reading `.value` from a composable subscribes to nothing: the runtime publishes through a
     * StateFlow, and a snapshot taken during composition only changes when something *else*
     * recomposes this scope. Disabling or enabling a script from the panel is exactly such an
     * update, and it used to leave the sheet showing the state before the tap. Collecting the flow
     * makes the runtime's own publications the thing that recomposes.
     *
     * The WebView is read through [pages.current], which is Compose state, so the answer also
     * follows a tab switch to a runtime that was not the one last read.
     */
    @androidx.compose.runtime.Composable
    private fun currentUserScriptStatus(): com.purebrowser.userscript.UserScriptStatus? {
        val view = pages.current ?: return null
        val runtime = pages.scriptsFor(view) ?: return null
        return runtime.status.collectAsState().value
    }

    /** Starts a pick: the page outlines what a finger is over, and the bar writes the rule. */
    private fun startElementPicker(accent: Int, bottomInset: Int, inspect: Boolean = false) {
        val target = pages.current ?: return
        if (elementPicker != null) return
        pickerOwner = target
        inspectPicking = inspect
        val started = pickerFor(target)?.start(
            accent, bottomInset,
            onSelection = { selection ->
                // No selection means the pick ended: either the page refused it or it was stopped
                // from this side, and in both cases the bar has nothing left to say.
                elementPicker = selection?.let {
                    ElementPickerState.Chosen(it.selector, it.matchCount, it.canParent, it.canChild)
                }
            },
            onEnd = { reason ->
                // The page can refuse after start() has already answered true — an embedded frame
                // looks like a page until its own script runs. This is the only place the reason is
                // known; without it the bar would vanish with no explanation.
                inspectPicking = false
                if (reason == ElementPicker.End.REFUSED) toast(getString(R.string.picker_unavailable))
            },
            inspect = inspect,
        )
        if (started != true) {
            inspectPicking = false
            pickerOwner = null
            toast(getString(R.string.picker_unavailable))
            return
        }
        elementPicker = ElementPickerState.Picking
    }

    private fun stopElementPicker() {
        pickerOwner?.let { pages.pickerFor(it)?.stop() }
        elementPicker = null
        pickerOwner = null
        inspectPicking = false
    }

    private fun inspectPickedElement() {
        val target = pickerOwner ?: return
        val session = pages.devTools.sessionFor(target) ?: return
        lifecycleScope.launch {
            val result = session.dom.picked()
            if (pickerOwner !== target || !inspectPicking) return@launch
            stopElementPicker()
            if (result is com.purebrowser.devtools.PageResult.Ok) session.inspectedNode = result.value
            else toast(getString(R.string.dev_dom_stale))
        }
    }

    /**
     * Writes the rule for the chosen element, and takes it off the page at once.
     *
     * The rule is stored first, and the page is told to hide the element separately rather than
     * waiting for the engine's next stylesheet: the bar is gone by the time the element disappears,
     * so what the user sees is the element going away after they asked for it, with nothing left on
     * screen suggesting they have to ask twice.
     */
    private fun blockPickedElement(allSites: Boolean) {
        val chosen = elementPicker as? ElementPickerState.Chosen ?: return
        val target = pages.current ?: return
        // The rule is written asynchronously, and the element it hides belongs to this document.
        // Navigating in between would apply the selector to the page that replaced it.
        val epoch = permissionEpoch
        val documentUrl = target.url
        val rule = BlockRules.elementRule(BlockRules.hostOf(state.currentUrl), chosen.selector, allSites)
        stopElementPicker()
        if (rule == null) {
            // The engine would drop it without a word, so an element this app will not write a rule
            // for is said out loud instead of being left on screen as though it were blocked.
            toast(getString(R.string.filter_user_rule_invalid))
            return
        }
        // Hiding is tied to the rule being stored, not to the gesture having happened: the picker
        // can report a selector the engine would drop (a page can post whatever it likes to the
        // channel), and hiding that element anyway would show the user an element that went away,
        // with a toast saying no rule was written and an empty list where the rule should be. The
        // same applies to a write that failed — the element must not disappear until the rule that
        // would keep it hidden is actually in the list.
        addUserRule(
            rule,
            getString(
                if (allSites) R.string.filter_user_rule_element_added_all
                else R.string.filter_user_rule_element_added
            ),
            then = { stored ->
                if (stored && BlockRules.isUsableElementSelector(chosen.selector) &&
                    isSameDocument(target, epoch, documentUrl)
                ) {
                    PageHide.apply(target, chosen.selector)
                }
            },
        )
    }

    /**
     * Adds one row to the WebView's text-selection action mode. WebView owns the rest of the menu;
     * the added item only reads the current selection and never changes Chromium's selection state.
     */
    private fun addSelectionTranslation(mode: ActionMode, translate: () -> Unit) {
        mode.menu.removeItem(TRANSLATE_SELECTION_ACTION_ID)
        val item = mode.menu.add(Menu.NONE, TRANSLATE_SELECTION_ACTION_ID, Menu.NONE,
            getString(R.string.translate_selection))
        item.setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        item.setOnMenuItemClickListener {
            translate()
            true
        }
    }

    private fun dismissWelcome() {
        showWelcome = false
        com.purebrowser.ui.shell.FirstUsePreferences(this).markSeen("welcome_seen")
    }

    private fun copyToClipboard(text: String) {
        getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText(null, text))
        // Android 13+ displays its own clipboard confirmation.
    }

    private companion object {
        const val PARKED_PREVIEW_TIMEOUT_MS = 2_000L
        const val TAG = "PureBrowser"
        /** The scheme a page uses to hand its own memory out as a download. */
        const val BLOB_SCHEME = "blob:"
        const val ABOUT_BLANK = "about:blank"
        /**
         * How much of the bottom of the page the picker's own bar covers, so the element being
         * outlined can be brought up from behind it. An estimate on purpose: it is a nudge to keep
         * the selection visible, and being a few dp out costs nothing but a slightly larger gap.
         */
        val PICKER_BAR_INSET = 176.dp
        const val EXIT_CONFIRM_WINDOW_MS = 2_000L
        const val TRANSLATE_SELECTION_ACTION_ID = 0x5452414e
        const val NORMAL_TABS_PREFS = "normal_tabs"
        const val STATE_PROCESS_SESSION = "process_session"
        const val STATE_LOCAL_HTML_RESTORE_TAB = "local_html_restore_tab"
        const val STATE_SHEET_ROUTES = "sheet_routes"
        const val STATE_SHEET_KEYS = "sheet_keys"
        const val STATE_USER_SCRIPTS_OPEN = "user_scripts_open"
        const val STATE_MANAGED_SITES_OPEN = "managed_sites_open"
        val PROCESS_SESSION = java.util.UUID.randomUUID().toString()
        const val MEDIA_PROBE_INTERVAL_MS = 1_200L

        /**
         * Returned for every blocked request. HTTP 200 with an empty body, not 403: some
         * scripts retry or surface a visible error on a failure status, and an empty OK is
         * what the mainstream blockers settled on for the same reason. A fresh instance per
         * call rather than a shared one: Chromium takes ownership of the stream and closes
         * it, so a single reused response would hand out an already-closed stream.
         */
        val BLOCKED_RESPONSE: WebResourceResponse
            get() = WebResourceResponse(
                "text/plain",
                "utf-8",
                200,
                "OK",
                emptyMap(),
                ByteArrayInputStream(ByteArray(0)),
            )
    }
}
