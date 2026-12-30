package com.purebrowser

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.toArgb
import androidx.core.net.toUri
import com.purebrowser.data.HistoryEntry
import com.purebrowser.home.HomepageMode
import com.purebrowser.media.MediaCandidateStore
import com.purebrowser.security.SecurityChecker
import com.purebrowser.site.SiteOrigin
import com.purebrowser.site.SiteSettings
import com.purebrowser.text.LocalHtmlDocument
import com.purebrowser.ui.devtools.DeveloperTools
import com.purebrowser.ui.devtools.FilterExplanation
import com.purebrowser.ui.download.DownloadsSheet
import com.purebrowser.ui.library.BookmarksSheet
import com.purebrowser.ui.library.HistorySheet
import com.purebrowser.ui.menu.MenuSheet
import com.purebrowser.ui.menu.MoreToolsSheet
import com.purebrowser.ui.menu.TabsSheet
import com.purebrowser.ui.password.PasswordManagerSheet
import com.purebrowser.ui.player.CastSheet
import com.purebrowser.ui.qr.QrScannerSheet
import com.purebrowser.ui.settings.CloudSyncSheet
import com.purebrowser.ui.settings.ExternalDownloaderActions
import com.purebrowser.ui.settings.FilterSettingsSheet
import com.purebrowser.ui.settings.SettingsSheet
import com.purebrowser.ui.settings.SiteSettingsSheet
import com.purebrowser.ui.settings.UserScriptsSheet
import com.purebrowser.ui.shell.BrowserSheetNavigation
import com.purebrowser.ui.shell.ReaderSpeechSheet
import com.purebrowser.ui.shell.BrowserSheetNavigation.Destination as Sheet
import com.purebrowser.ui.translate.TranslationSheet
import com.purebrowser.ui.translate.TranslationSheetMode
import com.purebrowser.search.UrlOrSearch
import com.purebrowser.core.UrlUtils
import com.purebrowser.userscript.UserScriptStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun MainActivity.BrowserSheetRoute(
    entry: BrowserSheetNavigation.Presentation,
    mediaSnapshot: MediaCandidateStore.Snapshot,
    localOriginDocument: LocalHtmlDocument?,
    localDocument: LocalHtmlDocument?,
    pickerAccent: Int,
    pickerInset: Int,
) {
    when (entry.destination) {
        Sheet.MENU -> MenuSheet(
            mediaCount = mediaSnapshot.count,
            hasCastSession = cast.state.collectAsState().value.connected != null,
            siteTitle = state.pageTitle.orEmpty(),
            siteUrl = state.currentUrl,
            hasCertificate = { webView.certificate != null },
            onOpenSiteSettings = SiteOrigin.of(state.currentUrl)?.let { origin ->
                ({ if (sheetNavigation.push(entry, Sheet.SITE_SETTINGS)) showSiteOrigin = origin })
            },
            siteIcon = remember(tabManager, tabManager.currentIndex, tabManager.revision) {
                tabManager.currentTab?.favicon
            },
            siteHost = if (LocalHtmlDocument.isLocalUrl(state.currentUrl)) getString(R.string.local_html_file)
                else UrlUtils.hostOf(state.currentUrl).orEmpty(),
            securityLevel = SecurityChecker.getSecurityLevel(state.currentUrl, hasCertificateWarning),
            onToggleReader = { sheetAction(entry, ::toggleReaderMode) },
            onShowSiteInfo = { sheetAction(entry, ::showSiteInformation) },
            onOpenMedia = {
                if (sheetNavigation.push(entry, Sheet.CAST)) {
                    selectedWebView?.let(pages.media::trackerOf)?.probe()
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
                    bookmarkDraft = MainActivity.BookmarkDraft(bookmark.title, bookmark.url, bookmark.id)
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
                dialogs.confirm(
                    this, getString(R.string.history_clear),
                    getString(R.string.history_clear_confirm), destructive = true,
                ) { confirmed ->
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

        Sheet.CLOUD_SYNC -> CloudSyncSheet(
            coordinator = cloudSyncCoordinator,
            onBack = { dismissSheet(entry) },
        )

        Sheet.SITE_SETTINGS -> CurrentSiteSettings(entry)

        Sheet.READER_SPEECH -> ReaderSpeechSheet(
            readerSpeech,
            onSystemSettings = { openSpeechSettings(false) },
            onInstallVoices = { openSpeechSettings(true) },
            onDismiss = { dismissSheet(entry) },
        )

        Sheet.FILTER_SETTINGS -> FilterSettingsSheet(
            customFilter, filter,
            onDismiss = { dismissSheet(entry) },
        )

        Sheet.USER_SCRIPTS -> CurrentUserScripts { dismissSheet(entry) }

        Sheet.PASSWORDS -> PasswordManagerSheet(
            passwordAccess, state.currentUrl, isIncognito = privacy.isIncognito,
            onSaveForm = passwordController.target?.takeIf { it.kind != "username" }?.let {
                { passwordController.requestSave() }
            },
            onDismiss = { dismissSheet(entry) },
        )

        Sheet.TRANSLATION -> {
            val settingsMode = sheetNavigation.routes.dropLast(1).any { it.destination == Sheet.SETTINGS }
            TranslationSheet(
                mode = if (settingsMode) TranslationSheetMode.SETTINGS else TranslationSheetMode.PAGE,
                settings = if (settingsMode) translation.settings else translation.appliedSettings ?: translation.settings,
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
            onViewLocalSource = localDocument?.let { document ->
                { sheetAction(entry) { openTextDocument(document.uri, "text/html", returnToPage = true) } }
            },
            hasLocalFolder = localOriginDocument?.resourceTree != null,
            onChooseLocalFolder = localOriginDocument?.let { document ->
                { sheetAction(entry) { requestLocalHtmlDirectory(document) } }
            },
            canUsePageActions = UrlUtils.isHttpUrl(state.currentUrl),
            userScriptStatus = currentUserScriptStatus(),
            onPinWebsite = {
                sheetAction(entry) {
                    if (LocalHtmlDocument.isLocalUrl(state.currentUrl)) toast(getString(R.string.local_html_session_only))
                    else if (!com.purebrowser.core.WebsiteShortcuts.pin(this, state.currentUrl, state.pageTitle.orEmpty(), tabManager.currentTab?.favicon))
                        toast(getString(R.string.shortcut_unavailable))
                }
            },
            onManageUserScripts = { sheetNavigation.push(entry, Sheet.USER_SCRIPTS) },
            onScanQr = { sheetNavigation.push(entry, Sheet.QR_SCANNER) },
            onOpenDeveloperTools = { sheetNavigation.push(entry, Sheet.DEVELOPER_TOOLS) },
            onClearData = { sheetAction(entry) { showClearData = true } },
            onPrintPage = { sheetAction(entry, ::printCurrentPage) },
            onReadAloud = { sheetAction(entry, ::openReaderSpeech) },
            canReadAloud = UrlUtils.isHttpUrl(state.currentUrl) && !state.isLoading,
            onSavePage = {
                sheetAction(entry) {
                    val view = selectedWebView ?: return@sheetAction
                    val epoch = permissionEpoch
                    pageArchiveSaver.save(view, state.pageTitle.orEmpty(), privacy.isIncognito) {
                        isCurrentWebView(view) && permissionEpoch == epoch
                    }
                }
            },
            onDismiss = { dismissSheet(entry) },
        )

        Sheet.QR_SCANNER -> QrScannerSheet(
            onOpenUrl = { url -> sheetAction(entry) { navigator.navigate(url) } },
            onDismiss = { dismissSheet(entry) },
        )

        Sheet.DEVELOPER_TOOLS -> {
            // The panel only controls publishing; capture keeps running when it closes.
            val consoleOwner = selectedWebView
            val consoleEntries by consoleLogs.entriesFor(consoleOwner).collectAsState()
            DeveloperTools(
                webView = consoleOwner,
                devTools = pages.devTools,
                consoleEntries = consoleEntries,
                onClearConsole = { consoleLogs.clear(consoleOwner) },
                onReloadPage = { navigator.reload() },
                onInspectNode = { startElementPicker(pickerAccent, pickerInset, inspect = true) },
                filterExplanation = { FilterExplanation(it, filter) },
                pageUrl = state.currentUrl,
                onConsoleVisibility = { consoleLogs.setVisible(consoleOwner, it) },
                onFeedback = { toast(it) },
                onDismiss = { dismissSheet(entry) },
            )
        }
    }
}

@Composable
internal fun MainActivity.CurrentUserScripts(onDismiss: () -> Unit) {
    key(privacy.isIncognito) {
        UserScriptsSheet(
            userScripts, scriptEditorExit, ::openAfterScriptEditor, onDismiss,
            pageUrl = state.currentUrl, isIncognito = privacy.isIncognito,
            runningHere = currentUserScriptStatus()?.runningIds.orEmpty(),
            runtime = selectedWebView?.let { pages.scriptsFor(it) },
            onCommandDismiss = { showUserScripts = false; scriptEditorExit.clear(); sheetNavigation.clear() },
        )
    }
}

@Composable
internal fun MainActivity.CurrentSettings(entry: BrowserSheetNavigation.Presentation) {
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
            if (state.currentUrl == MainActivity.ABOUT_BLANK && !tabManager.isCurrentTabHomeSuppressed && mode == HomepageMode.FIXED_URL) {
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
        onOpenCloudSync = { sheetNavigation.push(entry, Sheet.CLOUD_SYNC) },
        downloadSettings = downloadSettings,
        onUseSystemDownloadDirectory = { changeDownloadDirectory(null) },
        onChooseDownloadDirectory = {
            val initial = downloadSettings.customTreeUri?.toUri()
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
        externalDownloaderActions = ExternalDownloaderActions(
            loadCandidates = { withContext(Dispatchers.IO) { externalDownloadCoordinator.loadCandidates() } },
            onModeChange = { downloadSettings = downloadSettingsRepository.setExternalMode(it) },
            onTargetSelect = { candidate ->
                downloadSettings = downloadSettingsRepository.setExternalTarget(
                    candidate.packageName, candidate.activityName,
                )
            },
            onPassCookiesChange = { downloadSettings = downloadSettingsRepository.setExternalPassCookies(it) },
        ),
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
            if (browserPreferences.crashAndStatsEnabled != previous.crashAndStatsEnabled) {
                refreshTelemetry()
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

@Composable
internal fun MainActivity.CurrentCastPicker(onDismiss: () -> Unit, embedded: Boolean = false, showMedia: Boolean = true) {
    val mediaSnapshot by media.state.collectAsState()
    val castSnapshot by cast.state.collectAsState()
    val target = if (showMedia) mediaSnapshot.preferredCandidate else mediaSnapshot.fullscreenCandidate
    if (embedded) {
        DisposableEffect(Unit) {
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
            val source = selectedWebView ?: return@castTarget
            val signal = pages.media.trackerOf(source)?.current
            if (!showMedia && candidate.url != media.state.value.fullscreenCandidate?.url) return@castTarget
            val playing = !showMedia || candidate.url == mediaSnapshot.playingCandidateUrl
            cast.cast(
                candidate, device,
                if (playing) cast.startPositionFor(signal?.position ?: 0.0, signal?.duration ?: 0.0) else null,
                ::toast,
            )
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

@Composable
internal fun MainActivity.currentSiteFilteringEnabled(): Boolean {
    val sites by activeSites.entries.collectAsState()
    val sharedSites by normalSites.entries.collectAsState()
    return remember(sites, sharedSites, state.currentUrl) { activeSites.get(state.currentUrl).filtering }
}

@Composable
internal fun MainActivity.CurrentSiteSettings(siteOwner: BrowserSheetNavigation.Presentation? = null) {
    val origin = (if (siteOwner == null) showSiteOrigin else
        remember(siteOwner) { showSiteOrigin }) ?: return
    val sites by activeSites.entries.collectAsState()
    val sharedSites by normalSites.entries.collectAsState()
    val needsRepair by activeSites.needsRepair.collectAsState()
    val settings = remember(sites, sharedSites, origin) { activeSites.get(origin) }
    SiteSettingsSheet(
        origin, settings, siteSettingsBusy || clearingData,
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
        },
    )
}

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
@Composable
internal fun MainActivity.currentUserScriptStatus(): UserScriptStatus? {
    val view = pages.current ?: return null
    val runtime = pages.scriptsFor(view) ?: return null
    return runtime.status.collectAsState().value
}
