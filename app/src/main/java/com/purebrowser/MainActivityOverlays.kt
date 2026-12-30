package com.purebrowser

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.lifecycle.lifecycleScope
import com.purebrowser.privacy.PrivacyCleanupBarrier
import com.purebrowser.site.SitePermission
import com.purebrowser.ui.download.DownloadOverlayActions
import com.purebrowser.ui.download.DownloadOverlayState
import com.purebrowser.ui.download.DownloadOverlays
import com.purebrowser.ui.shell.BookmarkEditDialog
import com.purebrowser.ui.library.BookmarkExportDialog
import com.purebrowser.ui.library.BookmarkImportDialog
import com.purebrowser.ui.settings.ManagedSitesSheet
import com.purebrowser.ui.settings.UpdatePanel
import com.purebrowser.ui.settings.WebsitePermissionDialog
import com.purebrowser.ui.shell.BackHistoryDialog
import com.purebrowser.ui.shell.BrowserConfirmDialog
import com.purebrowser.ui.shell.ClearBrowsingDataDialog
import com.purebrowser.ui.shell.ExternalAppDialog
import com.purebrowser.ui.shell.PageContextSheet
import com.purebrowser.ui.shell.PrivacyCleanupRecovery
import com.purebrowser.ui.shell.QrCodeDialog
import com.purebrowser.ui.shell.SSLErrorDialog
import com.purebrowser.ui.shell.SecurityInfoDialog
import com.purebrowser.ui.shell.BrowserSheetNavigation.Destination as Sheet
import com.purebrowser.ui.shell.WelcomeDialog
import com.purebrowser.ui.translate.TranslationResultDialog
import com.purebrowser.update.UpdateRepository
import com.purebrowser.search.UrlOrSearch
import com.purebrowser.core.UrlUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun MainActivity.BrowserTopOverlays(
    cleanupState: PrivacyCleanupBarrier.State,
    startupOffer: UpdateRepository.Release?,
) {
    dialogs.Render()
    if (showWelcome) {
        WelcomeDialog(
            isDefaultBrowser = isDefaultBrowser,
            searchEngine = searchEngine,
            searchEngines = availableSearchEngines,
            bottomAddressBar = browserPreferences.bottomAddressBar,
            crashAndStatsEnabled = browserPreferences.crashAndStatsEnabled,
            onSearchEngine = { engine ->
                searchEngineManager.setCurrentEngine(engine)
                searchEngine = engine
            },
            onBottomAddressBar = { bottom ->
                browserPreferences = saveChangedBrowserPreferences(
                    browserPreferences, browserPreferences.copy(bottomAddressBar = bottom),
                )
            },
            onCrashAndStatsChange = { enabled ->
                browserPreferences = saveChangedBrowserPreferences(
                    browserPreferences, browserPreferences.copy(crashAndStatsEnabled = enabled),
                )
                refreshTelemetry()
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
    if (cleanupState == PrivacyCleanupBarrier.State.FAILED) {
        PrivacyCleanupRecovery(
            recovery = privacy.recovery,
            attempt = privacy.cleanupAttempt,
            modernDeletion = dataCleaner.supportsCompleteDeletion,
            onRetry = privacy::retryCleanup,
            onRepairSites = privacy::repairSites,
            onReplaceScope = privacy::replaceCleanupScope,
            onExitBrowser = ::finish,
        )
    }
    startupOffer?.let { offered ->
        UpdatePanel(
            onDismiss = { sessionState.dismissStartupUpdateOffer() },
            offered = offered,
            installAfterDownload = true,
        )
    }
    if (showClearData) ClearBrowsingDataDialog(
        privacy.isIncognito && !privacy.hasRealIsolation,
        dataCleaner.supportsCompleteDeletion, clearingData, browserPreferences.clearScope, browserPreferences.clearOnExit,
        onSettingsChange = { scope, onExit ->
            browserPreferences = saveChangedBrowserPreferences(
                browserPreferences,
                browserPreferences.copy(clearScope = scope, clearOnExit = onExit),
            )
        },
        onClear = ::clearBrowsingData,
        onDismiss = { showClearData = false },
    )
    if (showPageQr) {
        QrCodeDialog(
            url = state.currentUrl,
            onCopy = ::copyToClipboard,
            onDismiss = { showPageQr = false },
        )
    }
    DownloadOverlays(
        downloadRequests = downloadRequests,
        state = DownloadOverlayState(
            settings = downloadSettings,
            blockPromptOrigin = blockPromptOrigin,
            isIncognito = privacy.isIncognito,
        ),
        actions = DownloadOverlayActions(
            onConfirmInternal = { retryResponse, filename, destination ->
                confirmDownloadRequest(retryResponse, filename, destination)
            },
            onExternalDownload = { filename, useSystemChooser ->
                launchExternalFromDialog(filename, useSystemChooser)
            },
            onCancelPending = {
                downloadRequests.rejectPending()?.let { blockPromptOrigin = it }
            },
            onBlockAnswer = { origin, block ->
                if (blockPromptOrigin == origin) {
                    blockPromptOrigin = null
                    if (block) blockDownloadsFor(origin) else downloadRequests.forgetCancelledOrigin(origin)
                }
            },
        ),
    )
    externalPrompt?.let { prompt ->
        ExternalAppDialog(prompt.origin, prompt.appLabel, UrlUtils.schemeOf(prompt.url), privacy.isIncognito) { allow, remember ->
            externalPrompt = null
            val repository = activeSites
            lifecycleScope.launch {
                if (prompt.epoch != permissionEpoch) return@launch
                if (remember && prompt.origin != null) try {
                    repository.update(prompt.origin) { it.copy(externalApps = if (allow) SitePermission.ALLOW else SitePermission.BLOCK) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    toast(getString(R.string.site_save_failed))
                }
                if (allow && prompt.epoch == permissionEpoch) launchExternalUrl(prompt.url)
            }
        }
    }
    navigator.backHistory?.let { entries ->
        BackHistoryDialog(
            entries,
            onSelect = navigator::selectBackHistory,
            onExitSite = navigator::exitSite,
            onDismiss = navigator::dismissBackHistory,
        )
    }
}

@Composable
internal fun MainActivity.BrowserSecondaryOverlays() {
    val app = application as App
    if (showUserScripts) CurrentUserScripts { showUserScripts = false }

    userScripts.interaction.connections.collectAsState().value.firstOrNull()?.let { request ->
        BrowserConfirmDialog(
            title = getString(R.string.script_connection_title),
            message = getString(R.string.script_connection_message, request.script, request.host),
            confirmText = getString(R.string.site_allow),
            onConfirm = { request.answer(true) },
            onDismiss = { request.answer(false) },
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
        PageContextSheet(
            target,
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
            onDismiss = { pageContextTarget = null },
        )
    }

    // Every field belongs to the document that was visible when the dialog opened.
    siteInformation?.let { snapshot ->
        SecurityInfoDialog(
            url = snapshot.url,
            certificate = snapshot.certificate,
            certificateErrors = snapshot.certificateErrors,
            certificateError = snapshot.certificateError,
            onDismiss = ::dismissSiteInformation,
        )
    }

    certificateChallenge.pending?.let { request ->
        val (handler, url, certificate) = request
        SSLErrorDialog(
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

    if (showManagedSites) {
        val sites by activeSites.entries.collectAsState()
        val sharedSites by normalSites.entries.collectAsState()
        val displayedSites = remember(sites, sharedSites, privacy.isIncognito) {
            activeSites.managedSites()
        }
        val needsRepair by activeSites.needsRepair.collectAsState()
        ManagedSitesSheet(
            displayedSites,
            onSelect = { showSiteOrigin = it },
            onDismiss = { showManagedSites = false },
            needsRepair = needsRepair,
            busy = siteSettingsBusy,
            onRepair = ::repairSiteSettings,
        )
    }
    if (sheet != Sheet.SITE_SETTINGS) {
        key(showSiteOrigin) { CurrentSiteSettings() }
    }
    bookmarkDocuments.preview?.let {
        BookmarkImportDialog(it, bookmarkDocuments.busy, bookmarkDocuments::confirmImport, bookmarkDocuments::dismissPreview)
    }
    bookmarkDocuments.exportResult?.let {
        BookmarkExportDialog(it, bookmarkDocuments::dismissExportResult)
    }
}
