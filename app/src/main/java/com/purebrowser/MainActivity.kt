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
import com.purebrowser.core.BrowserPageHost.RendererLoss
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

    internal lateinit var pages: com.purebrowser.core.BrowserPageHost
    internal lateinit var sessionState: com.purebrowser.tabs.BrowserSessionState
    internal val dialogs = Dialogs()
    private val rendererRecovery = RendererRecovery()
    private val externalGate = ExternalNavigationGate()
    internal data class ExternalPrompt(
        val url: String,
        val origin: String?,
        val epoch: Long,
        val appLabel: String?,
    )
    internal var externalPrompt by mutableStateOf<ExternalPrompt?>(null)
    /** The origin whose second consecutive cancel is asking whether to stop asking about its downloads. */
    internal var blockPromptOrigin by mutableStateOf<String?>(null)
    internal lateinit var filter: FilterController
    internal lateinit var customFilter: FilterSubscriptions
    internal lateinit var userScripts: UserScriptStore
    internal lateinit var privacy: PrivacyMode
    internal val dataCleaner by lazy { BrowsingDataCleaner(this) }
    internal var showClearData by mutableStateOf(false)
    internal val clearingData get() = sessionState.clearingSiteData || sessionState.clearingBrowsingData

    // Two separate tab managers: one for normal mode, one for incognito.
    // tabManager points to whichever is active.
    private lateinit var normalTabManager: TabManager
    private var resumedExternalNavigation: Long? = null
    private lateinit var incognitoTabManager: TabManager
    internal lateinit var tabManager: TabManager

    // Bookmarks and history managers
    private lateinit var bookmarkManager: BookmarkManager
    internal lateinit var historyManager: HistoryManager
    private lateinit var downloadHandler: DownloadHandler
    private lateinit var downloadFileOpener: com.purebrowser.download.DownloadFileOpener
    /** Download presentation: results become strings here, and a page starts transfers here. */
    internal val downloadPresenter by lazy {
        com.purebrowser.download.DownloadPresenter(this, downloadHandler, downloadFileOpener) { message ->
            toast(message)
        }
    }
    /** Confirmation gate for every download request; survives rotation with the session. */
    internal val downloadRequests get() = sessionState.downloadRequests
    internal lateinit var downloadSettingsRepository: DownloadSettingsRepository
    internal lateinit var cloudSyncCoordinator: com.purebrowser.cloud.CloudSyncCoordinator
    internal var downloadSettings by mutableStateOf(DownloadSettings())
    private val downloadChooserLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        downloadRequests.onChooserReturned()
    }
    internal val externalDownloadCoordinator by lazy {
        com.purebrowser.download.ExternalDownloadCoordinator(this) { msg -> toast(msg) }
    }
    private lateinit var preferencesRepository: BrowserPreferencesRepository
    internal var browserPreferences by mutableStateOf(BrowserPreferences())
    private var readerSession by mutableStateOf<com.purebrowser.reader.ReaderSession?>(null)
    private var readerRequest = 0L
    internal var showWelcome by mutableStateOf(false)
    internal val translation by lazy {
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
    internal val pageArchiveSaver by lazy {
        com.purebrowser.download.PageArchiveSaver(this, downloadRequests, ::toast, ::handleDownloadSubmission)
    }
    internal var showUserScripts by mutableStateOf(false)
    internal val scriptEditorExit get() = sessionState.scriptEditor
    internal lateinit var normalSites: SiteSettingsRepository
    private var privateSites: SiteSettingsRepository?
        get() = sessionState.privateSites
        set(value) { sessionState.privateSites = value }
    internal val activeSites get() = if (privacy.isIncognito) privateSites ?: normalSites else normalSites
    internal var showSiteOrigin: String?
        get() = sessionState.siteSettingsOrigin
        set(value) { sessionState.siteSettingsOrigin = value }
    internal var showManagedSites by mutableStateOf(false)
    internal var siteSettingsBusy by mutableStateOf(false)
    internal var permissionEpoch by androidx.compose.runtime.mutableLongStateOf(0L)
    private val websitePermissions by lazy {
        WebsitePermissions(lifecycleScope,
            isGranted = { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED },
            launchRuntime = { runtimePermissionLauncher.launch(it) },
            onSaveError = { toast(getString(R.string.site_permission_not_remembered)) })
    }

    internal lateinit var bookmarkDocuments: BookmarkDocuments
    internal lateinit var bookmarkLibrary: com.purebrowser.ui.library.BookmarkLibrary
    internal lateinit var historyLibrary: LibraryPager<HistoryEntry>
    internal var currentPageBookmarked by mutableStateOf(false)

    internal val state = BrowserState()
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
                        } else {
                            sessionState.pendingPrivateStart = false
                            refreshTelemetry()
                        }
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
    internal val navigator by lazy {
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
            isCurrentPage = { selectedWebView != null },
        )
    }

    /** Video candidates for the current page; cleared on every main-frame navigation. */
    internal val media = MediaCandidateStore()
    private var mediaProbeJob: Job? = null
    internal val consoleLogs = ConsoleLogStore()
    internal val cast: CastController get() = (application as App).castController

    internal val sheetNavigation = BrowserSheetNavigation()
    internal val sheet get() = sheetNavigation.current?.destination
    internal val exitConfirmation = BrowserExitConfirmation(EXIT_CONFIRM_WINDOW_MS)

    /** Non-null while the add-bookmark editor is visible. */
    internal var bookmarkDraft: BookmarkDraft? by mutableStateOf(null)

    internal data class BookmarkDraft(
        val title: String,
        val url: String,
        val id: Long? = null,
        val addToHome: Boolean = false,
    )

    internal var pageContextTarget by mutableStateOf<PageContextTarget?>(null)
    private val pageContextMenu = PageContextMenuController(::isCurrentWebView) { target ->
        if (fullscreenView == null) {
            sheetNavigation.clear()
            pageContextTarget = target
        }
    }
    // Homepage settings and user-created navigation tiles.
    internal lateinit var homeRepository: HomeRepository
    private val bookmarkHome by lazy { com.purebrowser.data.BookmarkHomeOperations(this, bookmarkManager, homeRepository) }
    internal var homepageMode by mutableStateOf(HomepageMode.NAVIGATION)
    internal var homeUrl by mutableStateOf("https://www.bing.com")
    internal var homeShortcuts by mutableStateOf<List<HomeShortcut>>(emptyList())
    internal var restoreLastSession by mutableStateOf(false)
    internal var isDefaultBrowser by mutableStateOf(false)
    private lateinit var defaultBrowserLauncher: ActivityResultLauncher<Intent>

    // Search engine setting
    internal lateinit var imageSearchEngineManager: SearchEngineManager
    internal var imageSearchEngine by mutableStateOf(SearchEngine.IMAGE_BING)
    internal var availableImageSearchEngines by mutableStateOf<List<SearchEngine>>(emptyList())
    internal lateinit var searchEngineManager: SearchEngineManager
    internal var searchEngine by mutableStateOf(SearchEngine.BAIDU)
    internal var availableSearchEngines by mutableStateOf<List<SearchEngine>>(emptyList())

    /** In-app feedback; ships to BrowserScreen so the host sits above the toolbar. */
    private val snackbarHostState = SnackbarHostState()
    private val snackbarWindows = com.purebrowser.ui.shell.SnackbarWindows(managedTimeout = true)

    private val feedbackQueue = FeedbackQueue()
    private var feedbackDraining = false
    private val removeparamGuard = com.purebrowser.filter.RemoveparamNavigationGuard()
    private var clearHistoryOnNextFinish = false
    private val foregroundClient = BrowserWebViewClient(this)

    private fun residentPage(tab: TabState, view: WebView, document: WorkerDocument) =
        ParkedPage(tab, view, document, activeSites.get(document.url), document.filtering && filter.enabled.value)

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

    private fun pruneResidentTabs() {
        val ids = tabManager.tabs.mapTo(HashSet()) { it.id }
        downloadRequests.retainTabs(ids)
        pages.retainTabs(ids)
    }

    /** Frees the least recently parked page. */
    private fun evictOldestParkedPage(): Boolean = pages.parked.evictOldestId() != null

    private var profileUnavailable by mutableStateOf(false)

    private fun retryPrivateProfile() {
        pages.setForeground(acquireFreshPage(), null)
        if (!profileUnavailable) navigationReadiness.restoreAfterProfileRetry(::loadCurrentTab)
    }

    private fun acquireFreshPage(): WebView? = try {
        pages.acquire(::configure, ::evictOldestParkedPage).also { profileUnavailable = false }
    } catch (error: com.purebrowser.privacy.IncognitoProfile.AttachmentException) {
        Log.w("MainActivity", "Private page could not be isolated", error)
        profileUnavailable = true
        null
    }

    @Volatile private var workerDocument = WorkerDocument()
    private fun publishOwnership() {
        if (!::pages.isInitialized || !::tabManager.isInitialized) return
        pages.publishDocument(tabManager.currentTab?.id, workerDocument)
    }
    private val mediaResponseHandoff = com.purebrowser.media.MediaResponseHandoff()
    private fun documentFor(url: String, tab: TabState? = if (::tabManager.isInitialized) tabManager.currentTab else null): WorkerDocument {
        val navigation = tab?.mediaNavigation?.takeIf { it.matches(url) }
        return WorkerDocument(url, activeSites.get(url).filtering,
            navigation, if (navigation != null) privacy.cookieManagerForCurrentProfile() else null,
            navigation != null && activeSites.get(url).thirdPartyCookies && !browserPreferences.blockThirdPartyCookies,
            (application as App).mediaAccessSession)
    }

    internal val selectedWebView: WebView? get() = pages.selectedView(tabManager.currentTab?.id)
    internal val webView: WebView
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
    internal var currentCertificateError by mutableStateOf(false)
    internal val certificateWarnings get() = (application as App).certificateWarnings
    internal val hasCertificateWarning get() = currentCertificateError || certificateWarnings.contains(state.currentUrl)
    internal var siteInformation by mutableStateOf<SiteInformationSnapshot?>(null)
    /** The page QR code, shown as a dialog over the browser. */
    internal var showPageQr by mutableStateOf(false)
    /** Reader typography; the page itself carries the copy, this one drives the bar and keeps it. */
    internal lateinit var readerSpeech: com.purebrowser.reader.ReaderSpeechController
    private var returningFromSpeechSettings = false
    private var speechRequest = 0L
    private var readerStyle by mutableStateOf(com.purebrowser.reader.ReaderStyle())
    internal val certificateChallenge = com.purebrowser.security.CertificateChallenge()

    // WebView callbacks that outlive a single stack frame. They are cleared on replacement
    // and teardown so a page cannot receive a result after its tab has gone away.
    private lateinit var fileChooser: com.purebrowser.core.WebFileChooser
    private lateinit var notificationPermissionLauncher: ActivityResultLauncher<String>
    private lateinit var runtimePermissionLauncher: ActivityResultLauncher<Array<String>>
    internal lateinit var downloadDirectoryLauncher: ActivityResultLauncher<Uri?>
    private var downloadDirectoryJob: Job? = null
    // The system picker belongs to the window. Only its target tab ID goes into saved state.
    private var pendingLocalHtmlRestoreTabId by mutableStateOf<String?>(null)
    private lateinit var localHtmlFileLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var localHtmlDirectoryLauncher: ActivityResultLauncher<Uri?>
    internal lateinit var passwordAccess: com.purebrowser.password.PasswordAccess
    internal lateinit var passwordController: com.purebrowser.password.PasswordController
    internal lateinit var settingsDocuments: com.purebrowser.backup.SettingsDocuments

    // Developer tools state

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        passwordAccess = com.purebrowser.password.PasswordAccess(this, lifecycleScope, (application as App).passwords, ::toast)
        passwordController = com.purebrowser.password.PasswordController(passwordAccess.store,
            { view -> ::pages.isInitialized && isCurrentWebView(view) && !hasCertificateWarning && !showWelcome && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) },
            { ::privacy.isInitialized && privacy.isIncognito })
        passwordAccess.perform { passwordAccess.initialize() }
        val snapshotTabsForExport: suspend () -> android.os.Bundle = {
            if (!privacy.isIncognito && pages.readyTabId == normalTabManager.currentTab?.id) {
                pages.current?.let { view -> normalTabManager.currentTab?.let { normalTabManager.refreshMetadata(it, view) } }
            }
            val snapshot = normalTabManager.captureMetadata()
            withContext(Dispatchers.Default) { normalTabManager.snapshotMetadata(snapshot) }
        }
        settingsDocuments = com.purebrowser.backup.SettingsDocuments(this, lifecycleScope, snapshotTabsForExport, { toast(it) }, passwordAccess)
        cloudSyncCoordinator = com.purebrowser.cloud.CloudSyncCoordinator(
            context = this, scope = lifecycleScope, settingsDocuments = settingsDocuments,
            snapshotTabs = snapshotTabsForExport, passwords = passwordAccess, message = { toast(it) },
            onBookmarksChanged = { loadBookmarks(); refreshBookmarkStatus(state.currentUrl) },
            isForeground = { lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) },
        )
        lifecycleScope.launch {
            val cloud = (application as App).cloudTasks
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                cloud.changes.collect { version ->
                    if (version > 0L) {
                        cloudSyncCoordinator.refreshStatus()
                        loadBookmarks()
                        refreshBookmarkStatus(state.currentUrl)
                    }
                }
            }
        }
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
        bookmarkLibrary = com.purebrowser.ui.library.BookmarkLibrary(lifecycleScope, bookmarkManager,
            onDuplicate = { toast(getString(R.string.bookmark_folder_duplicate)) }) {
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
            { selectedWebView?.let(pages.media::trackerOf) }, { fullscreenView },
            { browserPreferences.video.backgroundPlayback })
        downloadHandler = app.downloadHandler
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                kotlinx.coroutines.flow.combine(privacy.cleanupState, app.importInProgress) { _, _ -> Unit }
                    .collect { refreshTelemetry() }
            }
        }

        pages.setForeground(acquireFreshPage(), null)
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
                    refreshTelemetry()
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
            LaunchedEffect(Unit) {
                if (preferencesRepository.clearScopeDamaged) toast(getString(R.string.clear_scope_damaged), important = true)
            }
            val cleanupState by privacy.cleanupState.collectAsState()
            val startupOffer by sessionState.startupUpdateOffer.collectAsState()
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
            BrowserTopOverlays(cleanupState, startupOffer)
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
            val screen = telemetryScreen()
            LaunchedEffect(screen) { app.telemetry.updateScreen(screen) }
            androidx.compose.runtime.DisposableEffect(activeSheet) {
                cast.setVisible(activeSheet == Sheet.CAST)
                onDispose {
                    consoleLogs.setVisible(false)
                    if (activeSheet == Sheet.CAST) { cast.setVisible(false); cast.cancel() }
                }
            }
            LaunchedEffect(tabManager.currentTab?.id, pages.attachmentRevision) { passwordController.clearPage() }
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
                navigation = com.purebrowser.ui.shell.BrowserNavigationActions(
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
                    onRetryPage = ::retryFailedPage,
                    onMenu = { if (sheet == null) openSheet(Sheet.MENU) },
                    onTabs = {
                        if (pages.readyTabId != null || (visiblePreviewTab != null && visiblePreviewTab == pages.ownerTabId)) {
                            captureCurrentThumbnail()
                        }
                        openSheet(Sheet.TABS)
                    },
                    onNewTab = { createNewTab() },
                    onSwitchTab = { delta -> switchToTab(tabManager.currentIndex + delta) },
                    onSecurityClick = ::showSiteInformation,
                    onOpenSiteSettings = SiteOrigin.of(state.currentUrl)?.let { origin -> ({ showSiteOrigin = origin }) },
                    onScanQr = { openSheet(Sheet.QR_SCANNER) },
                ),
                chrome = com.purebrowser.ui.shell.BrowserChromeConfig(
                    tabCount = tabManager.count,
                    isCurrentTabPinned = tabManager.isCurrentTabPinned,
                    isIncognito = privacy.isIncognito,
                    bottomAddressBar = browserPreferences.bottomAddressBar,
                    fixedTopBar = browserPreferences.fixedTopBar,
                    swipeTabs = browserPreferences.swipeTabs,
                    certificateError = hasCertificateWarning,
                    isVideoFullscreen = fullscreenView != null,
                    isBrowserFullscreen = browserPreferences.browserFullscreenEnabled,
                    onContinueFullscreen = { applyWindowInsetsPolicy() },
                    onExitBrowserFullscreen = { setBrowserFullscreenEnabled(false) },
                    pullToRefresh = browserPreferences.pullToRefresh && sheet == null &&
                        fullscreenView == null && readerSession == null && !showWelcome,
                    onPullRefreshStart = { navigator.pullRefreshStart() },
                    onPullToRefresh = { navigator.reloadFromPull(it as? PageNavigator.PullRefreshStart) },
                ),
                find = com.purebrowser.ui.shell.BrowserFindActions(
                    onQueryChange = { query ->
                        if (query.isEmpty()) webView.clearMatches() else webView.findAllAsync(query)
                    },
                    onNext = { webView.findNext(true) },
                    onPrevious = { webView.findNext(false) },
                    onClose = {
                        webView.clearMatches()
                        state.hideFindBar()
                    },
                ),
                pageTools = com.purebrowser.ui.shell.BrowserPageToolsConfig(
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
                    localHtmlRestoring = openingFile,
                    localHtmlNeedsReselection = pendingFile != null && !openingFile,
                    onReselectLocalHtml = ::reselectPinnedLocalHtml,
                    elementPicker = elementPicker,
                    inspectPicking = inspectPicking,
                    onPickerParent = { pickerOwner?.let { view -> pages.pickerFor(view)?.step(towardsParent = true) } },
                    onPickerChild = { pickerOwner?.let { view -> pages.pickerFor(view)?.step(towardsParent = false) } },
                    onPickerBlock = { if (inspectPicking) inspectPickedElement() else blockPickedElement(it) },
                    onPickerCancel = ::stopElementPicker,
                    speechControls = speechControls.takeIf { speechState.documentId != null },
                ),
                home = com.purebrowser.ui.shell.HomeDashboardConfig(
                    show = pendingFile == null && homepageMode == HomepageMode.NAVIGATION &&
                        state.currentUrl == ABOUT_BLANK && !tabManager.isCurrentTabHomeSuppressed,
                    shortcuts = homeShortcuts,
                    onOpenShortcut = { shortcut -> navigator.navigate(shortcut.url) },
                    onSaveShortcut = ::saveHomeShortcut,
                    onRemoveShortcut = ::removeHomeShortcut,
                    onAddShortcut = { openBookmarkEditor(addToHome = true) },
                    searchEngine = searchEngine,
                    availableSearchEngines = availableSearchEngines,
                    onSearchEngineChange = ::changeSearchEngine,
                ),
                suggestions = com.purebrowser.ui.shell.OmnibarSuggestionsConfig(
                    bookmarkManager = bookmarkManager,
                    historyManager = historyManager,
                    bookmarkSuggestionsEnabled = browserPreferences.bookmarkSuggestionsEnabled,
                    historySuggestionsEnabled = browserPreferences.historySuggestionsEnabled,
                    onlineSuggestionsEnabled = browserPreferences.onlineSuggestionsEnabled(privacy.isIncognito),
                    suggestionProvider = (application as App).searchSuggestionProvider,
                    onOmnibarSearch = { query -> navigator.navigate(searchEngine.buildSearchUrl(query)) },
                ),
                snackbarHostState = snackbarHostState,
                suppressSnackbar = readerSession != null || (sheet != null && !inspectPicking),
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
                BrowserSheetRoute(entry, mediaSnapshot, localOriginDocument, localDocument, pickerAccent, pickerInset)
            }

            BrowserSecondaryOverlays()
            // Restored sheet windows must be created before the result dialog, or they cover it.
            com.purebrowser.ui.password.PasswordPageDialogs(passwordController, passwordAccess,
                allowSuggestions = sheet == null && fullscreenView == null && !state.isOmnibarFocused)
            settingsDocuments.Dialogs()
            passwordAccess.Dialogs()
            websitePermissions.prompt?.let { WebsitePermissionDialog(it, websitePermissions::respond) }
        }
        }
    }

    @JvmName("showSiteInformation")
    internal fun showSiteInformation() {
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

    internal fun dismissSiteInformation() {
        siteInformation = null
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
        fileChooser = com.purebrowser.core.WebFileChooser(this, { selectedWebView to permissionEpoch },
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
            fileListener = pageFileListener(view), passwords = passwordController, onMediaSignal = ::applyMediaSignal,
            scriptHost = userScriptHost)
    }

    private val userScriptHost = object : com.purebrowser.userscript.UserScriptHost {
        override fun openTab(opener: WebView, url: String, active: Boolean, insert: Boolean): String? {
            if (isFinishing || isDestroyed || !UrlUtils.isHttpUrl(url)) return null
            val openerId = pages.tabIdOf(opener) ?: return null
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
            val tabId = pages.tabIdOf(view) ?: return false
            return closeTabById(tabId)
        }

        override fun focusTabForView(view: WebView): Boolean {
            if (isFinishing || isDestroyed) return false
            val tabId = pages.tabIdOf(view) ?: return false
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
            if (!isCurrentWebView(view)) return false
            if (com.purebrowser.download.DownloadValidation.validHttpUrl(url) != url || LocalHtmlDocument.isLocalUrl(url)) return false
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
                allowDirectExternal = false,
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
            if (pages.tabIdOf(view) == null) return false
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

    internal fun syncBackgroundPlayback() {
        val view = selectedWebView ?: return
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
        val view = selectedWebView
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
            isCurrent = { !isFinishing && !isDestroyed && view != null && isCurrentWebView(view) && permissionEpoch == epoch },
            reply = { allowed -> if (allowed) request.grant(request.resources) else request.deny() })
    }

    private fun handleGeolocationRequest(origin: String, callback: GeolocationPermissions.Callback) {
        val view = pages.current
        val epoch = permissionEpoch
        websitePermissions.request("geolocation", origin, listOf(SiteCapability.LOCATION), privacy.isIncognito, activeSites,
            isCurrent = { !isFinishing && !isDestroyed && view != null && isCurrentWebView(view) && permissionEpoch == epoch },
            reply = { allowed -> callback.invoke(origin, allowed, false) })
        // WebView must ask our gate every time; its own remembered grant would bypass
        // later revocation in the website settings screen.
    }

    private fun cancelWebsitePermissions() {
        if (::fileChooser.isInitialized) fileChooser.cancelDocument()
        permissionEpoch++
        dialogs.dismissCredentials()
        externalPrompt = null
        blockPromptOrigin = null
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

    internal fun applyCookiePolicy() {
        tabManager.tabs.forEach { tab ->
            val resident = pages.resident(tab.id)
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

    internal fun repairSiteSettings() {
        runSiteSettingsMutation("Unable to repair website settings") { repository ->
            repository.repair()
            if (repository === activeSites) {
                cancelWebsitePermissions()
                pages.current?.let { applySiteSettings(it, state.currentUrl) }
                navigator.reload()
            }
        }
    }

    internal fun saveSiteSettings(origin: String, onSaved: (() -> Unit)? = null, transform: (SiteSettings) -> SiteSettings) {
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
        stopElementPicker()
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
        clearHistoryOnNextFinish = true
        val opener = pages.popups[openerId] ?: residentPage(openerTab, old, workerDocument)
        opener.document = documentFor(state.currentUrl, openerTab)
        opener.clearHistory = openerClearHistory
        opener.pendingPrevious = state.pendingPreviousDocumentUrl
        opener.loading = state.hasOngoingNavigation
        opener.failure = state.pageFailure
        opener.certificateError = currentCertificateError
        val child = residentPage(checkNotNull(tabManager.currentTab), popup, documentFor(ABOUT_BLANK))
        child.clearHistory = true
        pages.popups.connect(openerId, opener, child.tab.id, child)
        pages.holdForPopup(old, popup)
        workerDocument = child.document
        pages.setForeground(popup, child.tab.id)
        downloadRequests.selectTab(child.tab.id)
        publishOwnership()
        continueBackgroundLoad(opener)
        currentCertificateError = false
        state.onPageStarted(ABOUT_BLANK)
        state.onTitleChanged("")
        persistNormalSession()
        return popup
    }

    internal fun toggleDesktopMode() {
        if (LocalHtmlDocument.isLocalUrl(state.currentUrl)) return
        val origin = SiteOrigin.of(state.currentUrl) ?: return
        saveSiteSettings(origin) { it.copy(desktop = !it.desktop) }
    }

    /**
     * Switching modes destroys the WebView and switches to the other tab group.
     * Normal and incognito modes maintain completely separate tab systems.
     */
    @JvmName("toggleIncognito")
    internal fun toggleIncognito() {
        endArticle()
        setIncognitoEnabled(!privacy.isIncognito)
    }

    /**
     * The single mode-switch entry for the menu, the settings toggle and settings import.
     * Idempotent: asking for the mode already active changes nothing, so an import that
     * repeats the current value never wipes the private tabs being used. The persistent
     * wish is written first with a confirmed result — a failed save aborts the switch.
     */
    internal fun setIncognitoEnabled(target: Boolean, imported: Boolean = false, previousWish: Boolean = browserPreferences.incognitoEnabled) {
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

    internal fun saveChangedBrowserPreferences(
        previous: BrowserPreferences,
        updated: BrowserPreferences,
    ): BrowserPreferences = sessionState.fullscreenPreference.effective(
        preferencesRepository.saveChanged(previous, updated),
    )

    /** Shared entry: enable after confirmed save; exit immediately, even if saving fails. */
    internal fun setBrowserFullscreenEnabled(target: Boolean) {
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
        if (entering) (application as App).telemetry.pause()
        // At cold start the waiting link belongs to the profile we are preparing.
        if (!coldStart) {
            navigationReadiness.cancelPrivacy()
            sessionState.discardExternalNavigation()
            resumedExternalNavigation = null
        }
        navigationReadiness.cancelScripts()
        endArticle()
        translation.onPageStarted()
        saveCurrentTab()
        pages.clearResidents()
        pages.setForeground(pages.current, null)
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
        } else {
            privateSites = null
            incognitoTabManager.tabs.forEach { removeparamGuard.onTabClosed(it.id) }
            incognitoTabManager.clearAllTabs()
            tabManager = normalTabManager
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
        pages.setForeground(acquireFreshPage(), null)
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
        if (selectedWebView == null) pages.requests.clear()
        dismissSiteInformation()
        endArticle()
        mediaResponseHandoff.close()
        val tab = tabManager.currentTab ?: return
        downloadRequests.selectTab(tab.id)
        if (profileUnavailable) return
        if (navigationReadiness.awaitTabPrivacy { loadCurrentTab(); translation.refresh() }) return
        systemMedia.detach(this)
        cancelWebsitePermissions()
        cancelPendingSslError()
        if (navigationReadiness.awaitTabScripts { loadCurrentTab(); translation.refresh() }) return
        filter.resetPageCount()
        val previousCertificateError = currentCertificateError
        currentCertificateError = false
        val reloadLocalResources = tab.reloadOnSelect && tab.localHtml?.sameOrigin(tab.url) == true
        tab.reloadOnSelect = false
        val ids = tabManager.tabs.mapTo(HashSet()) { it.id }
        translation.onTabChanging(tab.id, ids)
        downloadRequests.retainTabs(ids)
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
            val target = pages.popups[tab.id] ?: parked
            // Finish can precede visible commit. Don't park the old retry overlay as this
            // document's error or discard its live WebView between the two callbacks.
            val previousFailure = state.pageFailure.takeUnless {
                oldId != null && wasReady == oldId && state.isLiveDocumentCallback(state.currentUrl)
            }
            state.pageFailure = null
            if (oldId != null) pages.current?.let { old ->
                // A parked WebView retains find highlights even after the search bar closes.
                if (state.isFindBarVisible) old.clearMatches()
                val popup = pages.popups[oldId]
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
                    else pages.suspend(old, ::onRenderProcessGone)
                } else pages.discard(old)

            } else if (target != null) {
                pages.current?.let { if (it !== target.view) pages.discard(it) }
            }
            if (oldId != null || target != null || pages.current == null) {
                pages.setForeground(target?.view ?: acquireFreshPage(), tab.id)
                if (profileUnavailable) return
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
                    pages.popups.releaseIfUnlinked(tab.id)
                    return
                }
            }
        }
        pages.setForeground(webView, tab.id)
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
            pages.discard(old)
            pages.setForeground(acquireFreshPage(), tab.id)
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
        val view = pages.selectedView(tab.id) ?: return
        if (state.pageFailure != null || view.url == ABOUT_BLANK) return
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

    internal fun createNewTab() {
        saveCurrentTab()
        tabManager.createTab()
        loadCurrentTab()
    }

    @JvmName("switchToTab")
    internal fun switchToTab(index: Int): Boolean {
        if (index !in tabManager.tabs.indices || index == tabManager.currentIndex) return false
        saveCurrentTab()
        tabManager.switchToIndex(index)
        loadCurrentTab()
        translation.refresh()
        return true
    }

    @JvmName("togglePinTab")
    internal fun togglePinTab(index: Int) {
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

    internal fun closeTab(index: Int): Boolean {
        if (index !in tabManager.tabs.indices || tabManager.tabs[index].pinned) return false
        exitConfirmation.reset()
        val closedId = tabManager.tabs[index].id
        removeparamGuard.onTabClosed(closedId)
        pages.onTabClosed(closedId)
        val wasCurrent = index == tabManager.currentIndex
        tabManager.closeTab(index)
        pruneResidentTabs()
        if (wasCurrent) {
            webView.stopLoading()
            loadCurrentTab()
            translation.refresh()
        } else {
            pages.ownerTabId?.let { pages.popups.releaseIfUnlinked(it)?.background = false }
        }
        persistNormalSession()
        return true
    }

    @JvmName("closeAllTabs")
    internal fun closeAllTabs() {
        if (tabManager.tabs.none { it.pinned }) {
            tabManager.tabs.forEach {
                removeparamGuard.onTabClosed(it.id)
                pages.onTabClosed(it.id)
            }
            pages.clearResidents()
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
        }
        pruneResidentTabs()
        if (!wasCurrentPinned) {
            webView.stopLoading()
            loadCurrentTab()
            translation.refresh()
        } else {
            pages.ownerTabId?.let { pages.popups.releaseIfUnlinked(it)?.background = false }
        }
        persistNormalSession()
    }

    internal fun closeFilteredTabs(ids: Set<String>) {
        if (ids.isEmpty()) return
        val selectedBefore = tabManager.currentTab?.id
        val removedIds = tabManager.clearUnpinnedTabs(ids)
        if (removedIds.isEmpty()) return
        exitConfirmation.reset()
        removedIds.forEach { id ->
            removeparamGuard.onTabClosed(id)
            pages.onTabClosed(id)
        }
        pruneResidentTabs()
        if (selectedBefore in removedIds) {
            webView.stopLoading()
            loadCurrentTab()
            translation.refresh()
        } else {
            pages.ownerTabId?.let { pages.popups.releaseIfUnlinked(it)?.background = false }
        }
        persistNormalSession()
    }

    internal fun openUrlInNewTab(url: String, background: Boolean = false, mediaNavigation: com.purebrowser.tabs.MediaNavigation? = null) {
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

    internal fun shareUrl(url: String) {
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

    internal fun changeDownloadDirectory(uri: Uri?) {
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
    internal var downloadNotificationsEnabled by mutableStateOf(true)

    /** The settings entry: the only place that asks for notification permission. */
    internal fun openDownloadNotificationGuide() {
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
    internal fun shareImage(url: String) {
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
    internal fun searchImage(url: String) {
        openUrlInNewTab(imageSearchEngine.buildSearchUrl(url))
    }

    internal fun downloadImage(url: String) {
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
        allowDirectExternal: Boolean = true,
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
        val externalConfig = downloadSettings.externalConfig()
        val requestParams = externalDownloadCoordinator.paramsOf(request)
        if (allowDirectExternal && !fromUser && externalConfig.mode != com.purebrowser.download.ExternalDownloaderMode.INTERNAL &&
            externalConfig.skipConfirmDialog &&
            !com.purebrowser.download.ExternalDownloaderIntentBuilder.shouldAutoFallback(externalConfig, requestParams)
        ) {
            val chooser = externalConfig.mode == com.purebrowser.download.ExternalDownloaderMode.CHOOSER
            val recipient = externalConfig.packageName + "/" + externalConfig.activityName
            val result = downloadRequests.submitDirectExternal(request, chooser, recipient, canLaunch = {
                !isFinishing && !isDestroyed && !privacy.isIncognito &&
                    lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
                    downloadSettings.externalConfig() == externalConfig
            }) { target ->
                val launched = externalDownloadCoordinator.tryLaunch(
                    externalDownloadCoordinator.paramsOf(target), externalConfig,
                ) { intent -> if (chooser) downloadChooserLauncher.launch(intent) else startActivity(intent) }
                if (!launched) toast(getString(R.string.external_downloader_unavailable_fallback))
                launched
            }
            handleDownloadSubmission(result)
            return result is com.purebrowser.download.DownloadRequestCoordinator.SubmitResult.Confirm
        }
        val result = if (fromUser) downloadRequests.submitFromUser(request) else downloadRequests.submit(request)
        handleDownloadSubmission(result)
        return result is com.purebrowser.download.DownloadRequestCoordinator.SubmitResult.Confirm
    }

    /** A page the user blocked cannot start a download on its own; only a direct action can. */
    private fun downloadsBlockedFor(origin: String?): Boolean =
        origin != null && activeSites.get(origin).downloads == DownloadPermission.BLOCK

    internal fun blockDownloadsFor(origin: String?) {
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

    private fun startPageFile(id: Long, offer: com.purebrowser.download.PageFileOffer): Boolean {
        val source = selectedWebView?.let(pages::filesFor) ?: return false
        return source.owns(offer) && downloadHandler.startPageFile(id, offer, source)
    }

    /**
     * What the page half of the page-file channel reports.
     *
     * Every callback arrives on the WebView's callback thread, so anything touching the UI is posted.
     * A page file follows the same privacy rules as any other download: inside a private session the
     * record is scoped to that session and its URL is not persisted, which the handler already
     * applies through the request's identity.
     */
    private fun pageFileListener(view: WebView) = object : com.purebrowser.download.PageFileDownload.Listener {
        override fun onOffer(offer: com.purebrowser.download.PageFileOffer) {
            runOnUiThread {
                if (isCurrentWebView(view)) submitPageFileRequest(offer)
            }
        }

        override fun onUnavailable() {
            runOnUiThread {
                if (isCurrentWebView(view)) toast(getString(R.string.download_page_file_unavailable))
            }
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
     * A page built a file in memory and clicked a link to it.
     *
     * There is nothing to fetch, so the ordinary request path cannot describe it: the confirmation is
     * fed from the page's own answer instead of from a response. The download engine's length is not
     * known yet, and the page's own progress display is what the user has already seen.
     */
    private fun submitPageFileRequest(offer: com.purebrowser.download.PageFileOffer) {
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
        val result = downloadRequests.submit(request)
        val directExternalConfigured = !privacy.isIncognito &&
            (downloadSettings.externalMode == com.purebrowser.download.ExternalDownloaderMode.CHOOSER ||
                (downloadSettings.externalMode == com.purebrowser.download.ExternalDownloaderMode.SPECIFIC_APP &&
                    downloadSettings.externalPackageName.isNotBlank()))
        if (result is com.purebrowser.download.DownloadRequestCoordinator.SubmitResult.Confirm && directExternalConfigured) {
            toast(getString(R.string.external_fallback_page_file))
        }
        handleDownloadSubmission(result)
    }

    internal fun launchExternalFromDialog(filename: String, useSystemChooser: Boolean) {
        val current = downloadRequests.pending.value?.request ?: return
        externalDownloadCoordinator.launchExplicitFromPending(
            requestCoordinator = downloadRequests,
            request = current,
            filename = filename,
            useSystemChooser = useSystemChooser,
            settings = downloadSettings,
        )
    }

    private fun changeSearchEngine(engine: SearchEngine) {
        searchEngine = engine
        searchEngineManager.setCurrentEngine(engine)
        toast(getString(R.string.ui_search_engine_changed_to, engine.displayName(resources)))
    }

    /** Open a still-current media candidate in a foreground tab, keeping its full URL. */
    internal fun playMediaCandidate(candidate: MediaSniffer.Candidate) {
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

    internal fun downloadMediaCandidate(candidate: com.purebrowser.media.MediaSniffer.Candidate) {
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

    internal fun confirmDownloadRequest(retryResponse: Boolean, filename: String? = null,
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

    internal fun loadHistory() = historyLibrary.refresh()

    /** Opens the editor with the URL and title currently shown by the WebView. */
    internal fun openBookmarkEditor(addToHome: Boolean = false) {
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

    internal fun addBookmarkToHome(bookmark: Bookmark) {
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
    internal fun saveBookmark(title: String, rawUrl: String, addToHome: Boolean) {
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
    internal fun updateLibrary(write: () -> Unit, onSuccess: () -> Unit) {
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

    internal fun removeBookmark(bookmark: com.purebrowser.data.Bookmark) =
        removeBookmark(bookmark.url, bookmark.id)

    private fun removeBookmark(url: String, selected: Long? = null) {
        var removed: com.purebrowser.data.Bookmark? = null
        updateLibrary({
            removed = if (selected == null) bookmarkManager.findBookmark(url)
                else bookmarkManager.findBookmarks(setOf(selected)).singleOrNull()
            removed?.let { check(bookmarkManager.deleteBookmarks(setOf(it.id)) == 1) }
        }) {
            refreshBookmarkStatus(state.currentUrl)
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

    internal fun deleteBookmarks(ids: Set<Long>) {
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

    internal fun removeCurrentPageFromBookmarks() {
        state.currentUrl.takeIf(String::isNotBlank)?.let { removeBookmark(it) }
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
    internal fun clearBrowsingData(request: ClearDataRequest) {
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
        if (clearAll) pages.clearResidents()
        downloadRequests.resetTransientState()
        cancelWebsitePermissions()
        cancelPendingSslError()
        currentCertificateError = false
        leaveFullscreen()
        val old = webView
        pages.discard(old)
        tabManager.currentTab?.apply { savedState = null; thumbnail = null; url = ABOUT_BLANK; title = ""; suppressHomeDashboard = false }
        pages.setForeground(acquireFreshPage(), tabManager.currentTab?.id)
        if (profileUnavailable) return
        applySiteSettings(webView, ABOUT_BLANK)
        state.pageFailure = null
        state.onPageStarted(ABOUT_BLANK)
        navigator.load(ABOUT_BLANK)
    }

    internal fun confirmClearSite(origin: String) {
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
                    val resident = pages.resident(tab.id)
                    val url = if (tab === current) state.currentUrl else resident?.view?.url ?: tab.url
                    if (!matches(url)) continue
                    pages.parked.remove(tab.id)
                    pages.removePopup(tab.id)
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
        selectedWebView === view

    override fun onMainFrameNavigation(view: WebView, request: WebResourceRequest): Boolean {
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
                onPageError(view, url, android.webkit.WebViewClient.ERROR_REDIRECT_LOOP, "Too many redirects")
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

    override fun onPageStarted(view: WebView, url: String) {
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
        ReaderMode.onPageStarted(view)
        pages.devTools.sessionFor(view)?.onDocumentStarted(url)
        translation.onPageStarted()
        systemMedia.detach(this)
        cancelWebsitePermissions()
        applySiteSettings(view, url)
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
        consoleLogs.clear(view)
        mediaProbeJob?.cancel()
        pages.media.trackerOf(view)?.reset()
        // Per-page counters. Both are scoped to the document, so a new main frame resets
        // them; subresources of the same page keep accumulating.
        media.clear()
        filter.resetPageCount()
        // A new document invalidates the old one's download answers: pending
        // confirmations and per-page rejections die here, confirmed tasks keep running.
        pages.ownerTabId?.let { downloadRequests.selectTab(it); downloadRequests.startDocument(it) }
        pages.onDocumentChanged(view, url)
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

    override fun onPageCommitVisible(view: WebView, url: String) {
        if (!state.acceptsDocumentCallback(url)) return
        state.onPageCommitVisible(url)
        recordReadyDocument(view, url)
        visiblePreviewTab = pages.ownerTabId
        pages.cosmeticFor(view)?.onPageCommitVisible(url)
        translation.refresh()
        captureCurrentThumbnail()
    }

    /**
     * Marks the current tab ready and records one history visit once its own load succeeds.
     * [BrowserState.pageFailure] may still hold the previous error overlay until commit; only
     * this document's failed/stopped state (`navigationTerminated`) disqualifies it.
     */
    private fun recordReadyDocument(view: WebView, url: String) {
        val tab = tabManager.currentTab ?: return
        if (!state.isLiveDocumentCallback(url)) return
        pages.readyTabId = tab.id
        if (pages.markHistoryRecorded(view)) {
            addToHistory(url, view.title ?: url)
        }
    }

    override fun onPageFinished(view: WebView, url: String, canGoBack: Boolean, canGoForward: Boolean) {
        // The WebView's own URL is the authority. `state.currentUrl` can lag a server redirect
        // until doUpdateVisitedHistory. BrowserWebViewClient already filters the source view;
        // only a finish for the document still displayed can mark this tab ready.
        if (url != view.url || !state.acceptsDocumentCallback(url)) return
        lastMainFrameNavigationUrl = null
        workerDocument = documentFor(url)
        publishOwnership()
        val resetHistory = clearHistoryOnNextFinish
        if (resetHistory) {
            view.clearHistory()
            clearHistoryOnNextFinish = false
        }
        state.onPageFinished(url, !resetHistory && canGoBack, !resetHistory && canGoForward)
        recordReadyDocument(view, url)
        val title = LocalHtmlDocument.displayTitle(url, view.title)
        state.onTitleChanged(if (LocalHtmlDocument.isLocalUrl(url)) title else view.title)
        pages.devTools.sessionFor(view)?.onPageFinished(url)
        if (state.isDesktopMode) WebViewConfig.applyDesktopViewport(view, activeSites.get(url).desktopWidth)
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
        pages.onPageFinished(view, url)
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
        val view = selectedWebView ?: return
        val tracker = pages.media.trackerOf(view) ?: return

        // Probe once after the load even when the bridge is available. This covers a player
        // that was already playing before its first event listener was attached.
        tracker.probe()
        if (tracker.isInstalled) return

        val pageUrl = state.currentUrl
        mediaProbeJob = lifecycleScope.launch {
            while (isActive && isCurrentWebView(view) && state.currentUrl == pageUrl) {
                if (fullscreenView == null && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) tracker.probe()
                delay(MEDIA_PROBE_INTERVAL_MS)
            }
        }
    }

    override fun onPageError(view: WebView, url: String, code: Int, description: String, isPost: Boolean) {
        val matchesCurrent = UrlUtils.sameNavigationUrl(url, state.currentUrl)
        val matchesUpgrade = UrlUtils.isHttpsUpgrade(url, state.currentUrl)
        val matchesPendingNav = lastMainFrameNavigationUrl != null &&
            UrlUtils.sameNavigationUrl(url, lastMainFrameNavigationUrl)
        val matchesView = UrlUtils.sameNavigationUrl(url, view.url)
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
        pages.devTools.sessionFor(view)?.onPageError(url, code, description)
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

    @JvmName("openReaderSpeech")
    internal fun openReaderSpeech() {
        val tabId = tabManager.currentTab?.id ?: return
        val source = pages.selectedView(tabId) ?: return
        if (readerSpeech.state.value.documentId == tabId) { sheetNavigation.open(Sheet.READER_SPEECH); return }
        val request = ++speechRequest
        fun isCurrent() = request == speechRequest && tabManager.currentTab?.id == tabId && pages.selectedView(tabId) === source
        fun prepare(document: com.purebrowser.reader.ReaderDocument?) {
            if (!isCurrent()) return
            if (document == null) { toast(getString(R.string.speech_no_text)); return }
            readerSpeech.prepare(tabId, document.speechArticle(), privacy.isIncognito)
            sheetNavigation.open(Sheet.READER_SPEECH)
        }
        val session = readerSession
        if (session != null) prepare(session.document)
        else ReaderMode.extract(
            source, lifecycleScope,
            isCurrent = ::isCurrent,
            result = ::prepare,
        )
    }

    internal fun openSpeechSettings(install: Boolean) {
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

    @JvmName("toggleReaderMode")
    internal fun toggleReaderMode() {
        if (readerSession != null) { closeReader(); return }
        val tabId = tabManager.currentTab?.id ?: return
        val source = pages.selectedView(tabId) ?: return
        val request = ++readerRequest
        fun isCurrent() = request == readerRequest && tabManager.currentTab?.id == tabId && pages.selectedView(tabId) === source
        ReaderMode.extract(
            source, lifecycleScope,
            isCurrent = ::isCurrent,
            result = readerResult@{ document ->
                if (!isCurrent()) return@readerResult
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

    internal fun printCurrentPage() {
        val view = selectedWebView ?: return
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

    internal fun launchExternalUrl(url: String) {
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
        val view = selectedWebView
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
        val tabId = tabManager.currentTab?.id
        val loss = pages.releaseRenderer(webView, tabId, ::cancelWebsitePermissions)
        if (loss == RendererLoss.RELEASED || isFinishing || isDestroyed) return
        if (crashed) (application as App).telemetry.recordRendererCrash()
        if (loss == RendererLoss.BACKGROUND) return

        val replacement = acquireFreshPage() ?: return
        if (loss == RendererLoss.AWAITING_SELECTION) {
            pages.setForeground(replacement, null)
            loadCurrentTab()
            return
        }

        pages.setForeground(replacement, tabId)
        val lastUrl = state.currentUrl
        pages.bindLocalDocument(replacement, tabManager.currentTab?.localHtml)
        applySiteSettings(replacement, lastUrl)
        if (lastUrl != ABOUT_BLANK && rendererRecovery.shouldReload(tabId.orEmpty(), SystemClock.elapsedRealtime())) {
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
        pages.requests.documentFor(view)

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
            if (pages.requests.isCurrent(view, document)) currentCertificateError = true
        }
        MediaSniffer.inspect(request, documentUrl)?.let { media.add(it, mediaGeneration) }
        mediaResponseHandoff.take(request, document.mediaNavigation)?.let { return it }
        val mediaNavigation = document.mediaNavigation ?: return null
        // Without the owning profile's jar, let its WebView fetch the resource itself.
        val cookies = document.cookies ?: return null
        val stillActive = { pages.requests.isCurrentMediaLoad(view, mediaNavigation) }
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

    override fun onConsoleMessage(view: WebView, message: ConsoleMessage): Boolean {
        val level = when (message.messageLevel()) {
            ConsoleMessage.MessageLevel.ERROR -> ConsoleLogLevel.ERROR
            ConsoleMessage.MessageLevel.WARNING -> ConsoleLogLevel.WARNING
            ConsoleMessage.MessageLevel.DEBUG -> ConsoleLogLevel.DEBUG
            ConsoleMessage.MessageLevel.TIP -> ConsoleLogLevel.TIP
            else -> ConsoleLogLevel.LOG
        }
        consoleLogs.add(
            view,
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
        val tracker = selectedWebView?.let(pages.media::trackerOf)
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
            selectedWebView?.let(pages.media::trackerOf)?.current?.isPlaying != true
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
        val id = pages.tabIdOf(view) ?: return
        val tab = pages.resident(id)?.takeIf { it.view === view }?.tab ?: return
        if (tab.url != view.url) return
        tab.title = LocalHtmlDocument.displayTitle(tab.url, title)
        tabManager.notifyChanged()
    }

    override fun onCloseWindow(window: WebView) {
        if (isCurrentWebView(window)) onCloseWindow()
        else {
            val id = pages.popups.idOf { it.background && it.view === window } ?: return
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
        stopElementPicker()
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
        blockPromptOrigin = null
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
        refreshTelemetry()
        handleIntent(intent, newIntent = true)
    }

    /**
     * VIEW intents are how we act as the default browser. On the initial launch with no
     * URL we load the home page; on a later intent with no URL we leave the current page
     * alone, because that is a task switch rather than a request to navigate.
     */
    internal fun openTextDocument(uri: Uri, type: String?, returnToPage: Boolean = false) {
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

    internal fun requestLocalHtmlDirectory(document: LocalHtmlDocument, automatic: Boolean = false) {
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
    internal fun openAfterScriptEditor(target: ScriptTarget) {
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

    internal fun dismissSheet(owner: BrowserSheetNavigation.Presentation) {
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

    internal fun sheetAction(owner: BrowserSheetNavigation.Presentation, action: () -> Unit) {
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
        selectedWebView?.let { view ->
            setMediaWindowVisibilityPolicy(view, playing && browserPreferences.video.backgroundPlayback)
            if (playing) pages.media.trackerOf(view)?.setSuspended(false)
            if (playing) pages.media.trackerOf(view)?.setPlaying(true) else pages.media.trackerOf(view)?.pauseAll()
        }
    }

    override fun seek(positionMs: Long) { selectedWebView?.let { pages.media.trackerOf(it)?.seekTo(positionMs / 1000.0) } }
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

    internal fun requestDefaultBrowser() {
        runCatching {
            defaultBrowserLauncher.launch(DefaultBrowser.requestIntent(this))
        }.recoverCatching {
            defaultBrowserLauncher.launch(DefaultBrowser.settingsIntent())
        }.onFailure { toast(getString(R.string.ui_unable_to_open_default_app_settings)) }
    }

    internal fun persistNormalSession(savePageHistory: Boolean = true): Job? {
        if (!::normalTabManager.isInitialized || !sessionState.initialized) return null
        if (savePageHistory && !privacy.isIncognito && pages.readyTabId == normalTabManager.currentTab?.id) {
            pages.current?.let { normalTabManager.saveCurrentState(it) }
        }
        return if (restoreLastSession) normalTabManager.saveMetadata(this, NORMAL_TABS_PREFS)
        else normalTabManager.clearMetadata(this, NORMAL_TABS_PREFS)
    }

    private var exiting = false

    internal fun exitBrowser() {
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
        var releasedPopup = false
        pages.clearResidents { page ->
            // Do not allocate a large WebView state bundle while under memory pressure.
            tabManager.tabs.firstOrNull { it.id == page.tab.id }?.let { tab ->
                if (!tab.reloadOnSelect) tab.url = page.document.url
                tab.savedState = null
            }
            downloadRequests.startDocument(page.tab.id)
            releasedPopup = true
        }
        if (releasedPopup) {
            tabManager.notifyChanged()
            persistNormalSession(savePageHistory = false)
        }
    }

    override fun onPause() {
        (application as App).telemetry.pause()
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
            refreshTelemetry()
        }
        cast.setVisible(sheet == Sheet.CAST)
        super.onResume()
        if (::privacy.isInitialized && !privacy.isIncognito && !sessionState.pendingPrivateStart) {
            (application as App).cloudTasks.foreground()
        }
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
        downloadRequests.onBrowserResumed()
        pages.current?.onResume()
        val currentTracker = pages.current?.let(pages.media::trackerOf)
        currentTracker?.setSuspended(false)
        resolveDeferredFullscreenExit()
    }

    private fun resolveDeferredFullscreenExit() {
        if (!deferredFullscreenExit || fullscreenExitJob?.isActive == true || !hasWindowFocus() ||
            !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        val tracker = selectedWebView?.let(pages.media::trackerOf)
        if (tracker == null) {
            leaveFullscreen()
            return
        }
        tracker.probe()
        fullscreenExitJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(750)
            if (!hasWindowFocus() || selectedWebView?.let(pages.media::trackerOf) !== tracker) return@launch
            val signal = tracker.current
            if (signal.isFullscreen && signal.isPlaying && browserPreferences.video.backgroundPlayback) {
                deferredFullscreenExit = false
                fullscreenView?.update(signal)
                applyWindowInsetsPolicy()
            } else leaveFullscreen()
        }
    }

    override fun onDestroy() {
        endArticle()
        if (!::pages.isInitialized) {
            super.onDestroy()
            return
        }
        pages.requests.clear()
        mediaResponseHandoff.close()
        if (isChangingConfigurations && ::tabManager.isInitialized) saveCurrentTab()
        dialogs.dismiss()
        if (::pipController.isInitialized) pipController.close()
        systemMedia.detach(this)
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
        pages.close()

        // ViewModel clears tab resources and private storage only when this window ends.
        // The bookmark and history repositories are process-scoped (App.bookmarks); closing
        // them here is what throttled a running settings import into a silent partial apply.

        super.onDestroy()
    }

    // --- Helpers ---

    /** Refreshes runtime state from the repositories an import has just updated, then reports. */
    private fun reportImportedSettings(outcome: com.purebrowser.backup.ImportOutcome, importedTabs: TabManager.StoredTabs?) {
        val result = outcome.result
        if ("library" in result.applied) cloudSyncCoordinator.libraryRestored()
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
                pages.clearResidents()
                pages.setForeground(pages.current, null)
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
        refreshTelemetry()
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
    internal fun toast(message: String, important: Boolean = false) =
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
    /**
     * The picker for the WebView it was started on, and what it has to say for itself.
     *
     * A pick belongs to one document: the page's own copy of it is gone the moment that document
     * is, so nothing about it is kept past a page change.
     */
    internal var elementPicker by mutableStateOf<ElementPickerState?>(null)
    internal var pickerOwner: WebView? = null
    internal var inspectPicking by mutableStateOf(false)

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

    internal fun dismissWelcome() {
        showWelcome = false
        com.purebrowser.ui.shell.FirstUsePreferences(this).markSeen("welcome_seen")
        refreshTelemetry()
    }

    internal fun refreshTelemetry() {
        val app = application as App
        // External intents can bypass the welcome screen. Only a completed setup counts.
        val normalForeground = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            !isFinishing && !showWelcome && !sessionState.pendingPrivateStart &&
            !privacy.isIncognito && !privacy.isTransitioning && !browserPreferences.incognitoEnabled &&
            !app.importInProgress.value && app.importOutcome.value == null &&
            com.purebrowser.ui.shell.FirstUsePreferences(this).seen("welcome_seen")
        app.telemetry.updateEligibility(browserPreferences.crashAndStatsEnabled, normalForeground)
        if (normalForeground && browserPreferences.crashAndStatsEnabled) app.telemetry.updateScreen(telemetryScreen())
    }

    private fun telemetryScreen(): String {
        val activeSheet = sheetNavigation.current?.destination
        return when {
            showUserScripts || activeSheet == Sheet.USER_SCRIPTS -> "scripts"
            readerSession != null -> "reader"
            activeSheet == Sheet.CLOUD_SYNC -> "cloud_sync"
            activeSheet == Sheet.SETTINGS || activeSheet == Sheet.SITE_SETTINGS -> "settings"
            activeSheet == Sheet.DOWNLOADS -> "downloads"
            activeSheet == Sheet.BOOKMARKS -> "bookmarks"
            activeSheet == Sheet.HISTORY -> "history"
            activeSheet == Sheet.TABS -> "tabs"
            activeSheet == Sheet.TRANSLATION -> "translation"
            activeSheet == Sheet.DEVELOPER_TOOLS -> "devtools"
            activeSheet == Sheet.PASSWORDS -> "passwords"
            activeSheet == Sheet.FILTER_SETTINGS -> "filters"
            state.currentUrl == ABOUT_BLANK -> "home"
            else -> "browser"
        }
    }

    internal fun copyToClipboard(text: String) {
        getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText(null, text))
        // Android 13+ displays its own clipboard confirmation.
    }

    internal companion object {
        const val PARKED_PREVIEW_TIMEOUT_MS = 2_000L
        const val TAG = "PureBrowser"
        /** The scheme a page uses to hand its own memory out as a download. */
        const val BLOB_SCHEME = "blob:"
        internal const val ABOUT_BLANK = "about:blank"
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
