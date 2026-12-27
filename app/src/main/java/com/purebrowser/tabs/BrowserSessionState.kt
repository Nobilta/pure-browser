package com.purebrowser.tabs

import android.app.Application
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.purebrowser.privacy.clearNormalBrowsingData
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.purebrowser.update.UpdateRepository
import androidx.lifecycle.AndroidViewModel
import com.purebrowser.App
import com.purebrowser.download.DownloadRequestCoordinator
import com.purebrowser.data.BrowserPreferencesRepository
import com.purebrowser.data.PrivateHistoryStore
import com.purebrowser.site.SiteSettingsRepository
import com.purebrowser.text.LocalHtmlDocument
import android.net.Uri
import java.io.IOException
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import com.purebrowser.privacy.BrowsingDataCleaner
import com.purebrowser.privacy.ClearDataRequest
import com.purebrowser.privacy.ClearDataType
import com.purebrowser.privacy.DataProfile
import com.purebrowser.R

/** Retains normal/private tabs across Activity recreation; private state never enters a Bundle. */
class BrowserSessionState(application: Application) : AndroidViewModel(application) {
    private val app = application as App
    val privacy = app.privacyMode
    var pendingPrivateStart = false
    internal val preferences = BrowserPreferencesRepository(app)

    /** The current window alone may replace WebViews. The write and its outcome survive it. */
    internal sealed interface IncognitoResult {
        data class Saved(val target: Boolean, val previousWish: Boolean) : IncognitoResult
        data class Finished(val message: Int?) : IncognitoResult
    }
    private val incognitoResult = MutableStateFlow<IncognitoResult?>(null)
    internal val incognitoResults = incognitoResult.asStateFlow()
    private var incognitoWrite: Job? = null

    internal fun saveIncognitoWish(target: Boolean, previousWish: Boolean) {
        if (incognitoWrite?.isActive == true || incognitoResult.value != null) return
        incognitoWrite = viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) { preferences.saveIncognitoEnabled(target) }
            incognitoResult.value = if (saved) IncognitoResult.Saved(target, previousWish)
                else IncognitoResult.Finished(R.string.incognito_preference_save_failed)
        }
    }

    internal fun restoreIncognitoWish(target: Boolean, previousWish: Boolean, imported: Boolean) {
        incognitoWrite = viewModelScope.launch {
            val restored = target == previousWish || withContext(NonCancellable + Dispatchers.IO) {
                preferences.saveIncognitoEnabled(previousWish)
            }
            incognitoResult.value = IncognitoResult.Finished(when {
                !restored -> R.string.incognito_preference_save_failed
                imported -> R.string.incognito_switch_unavailable
                else -> null
            })
        }
    }

    internal fun reportIncognitoExit() {
        viewModelScope.launch {
            privacy.awaitReady()
            if (!privacy.isIncognito) incognitoResult.value = IncognitoResult.Finished(
                if (privacy.lastCleanupSucceeded) R.string.incognito_off else R.string.clear_data_failed,
            )
        }
    }

    internal fun consumeIncognitoResult() { incognitoResult.value = null }

    internal suspend fun awaitIncognitoWrite() { incognitoWrite?.join() }

    val normalTabs = TabManager()
    val privateTabs = TabManager()
    var privateSites: SiteSettingsRepository? = null
    /**
     * The visits of the current private session, in memory and nowhere else. The history panel
     * reads it while incognito; a new instance at both ends of a session keeps the previous
     * session's pages from reaching the next one or a later launch in this process.
     */
    @Volatile var privateHistory = PrivateHistoryStore()
        private set
    // A visited private origin may survive rotation in memory, but never enter saved state.
    var siteSettingsOrigin by mutableStateOf<String?>(null)
    var clearingBrowsingData by mutableStateOf(false)
        private set
    var browsingDataResult by mutableStateOf<Int?>(null)
        private set
    var initialized = false
    // Armed only by an explicit exit, never by backgrounding or Activity recreation.
    var clearNormalDataOnExit = false
    internal enum class ExitResult { FINISH, FAILED }
    private val exitResult = MutableStateFlow<ExitResult?>(null)
    internal val exitResults = exitResult.asStateFlow()
    private var exitJob: Job? = null

    /** Only immutable request data crosses an Activity recreation; execution stays in the window. */
    internal data class PendingLaunch(
        val action: String?, val fileUri: Uri?, val mimeType: String?, val text: String?, val downloadId: Long?,
    )
    internal val scriptEditor = com.purebrowser.ui.settings.ScriptEditorExit()
    internal var pendingLaunch: PendingLaunch? = null
    internal var downloadFocusId by mutableStateOf<Long?>(null)
    internal data class PendingExternalNavigation(val id: Long, val text: String)
    private var nextExternalNavigationId = 0L
    internal var pendingExternalNavigation by mutableStateOf<PendingExternalNavigation?>(null)
        private set

    internal fun retainExternalNavigation(text: String): PendingExternalNavigation {
        pendingLaunch = null
        val request = PendingExternalNavigation(++nextExternalNavigationId, text)
        pendingExternalNavigation = request
        return request
    }

    internal fun finishExternalNavigation(id: Long) {
        if (pendingExternalNavigation?.id == id) pendingExternalNavigation = null
    }

    internal fun discardExternalNavigation() {
        pendingLaunch = null
        pendingExternalNavigation = null
    }

    var pendingLocalHtmlDirectory by mutableStateOf<LocalHtmlDocument?>(null)
    internal var openingLocalHtmlTabs by mutableStateOf(emptySet<String>())
        private set
    val fullscreenPreference = com.purebrowser.data.FullscreenPreferenceState()

    private var startupUpdateStarted = false
    private val updateOffer = MutableStateFlow<UpdateRepository.Release?>(null)
    val startupUpdateOffer = updateOffer.asStateFlow()

    /** Once per browser session; survives recreation and resets when the window is closed. */
    fun checkForStartupUpdate(enabled: Boolean) {
        if (!enabled || startupUpdateStarted) return
        startupUpdateStarted = true
        viewModelScope.launch {
            try {
                updateOffer.value = app.updates.check()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("App", "Startup update check failed", error)
            }
        }
    }

    fun dismissStartupUpdateOffer() { updateOffer.value = null }

    /** Finish the accepted selection even if the window closes during a WebView callback. */
    fun clearBrowsingData(request: ClearDataRequest) {
        if (clearingBrowsingData || clearingSiteData) return
        clearingBrowsingData = true
        viewModelScope.launch {
            var failed = false
            var siteStorageUnreadable = false
            try {
                withContext(NonCancellable) {
                    app.clearNormalBrowsingData(request) { type, error ->
                        failed = true
                        if (type == ClearDataType.PERMISSIONS && app.siteSettings.needsRepair.value) siteStorageUnreadable = true
                        android.util.Log.w("DataCleanup", "Selected data operation failed", error)
                    }
                }
                browsingDataResult = when {
                    siteStorageUnreadable -> R.string.clear_data_site_storage_unreadable
                    failed -> R.string.clear_data_failed
                    else -> R.string.clear_data_done
                }
            } finally { clearingBrowsingData = false }
        }
    }

    var clearingSiteData by mutableStateOf(false)
        private set
    var siteDataResult by mutableStateOf<Pair<String, Boolean>?>(null)
        private set

    fun clearSiteData(profile: DataProfile, origin: String, sessionProfile: DataProfile): kotlinx.coroutines.Job? {
        if (clearingSiteData || clearingBrowsingData) return null
        clearingSiteData = true
        return viewModelScope.launch {
            try {
                // A provider callback can arrive after the last window has closed. Complete
                // revocation on Main within the cleaner's timeout, then check for a live owner.
                withContext(NonCancellable) {
                    BrowsingDataCleaner(app).clearSite(profile, origin, sessionProfile)
                }
                currentCoroutineContext().ensureActive()
                siteDataResult = origin to true
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                android.util.Log.w("DataCleanup", "Site cleanup failed", error)
                siteDataResult = origin to false
            } finally { clearingSiteData = false }
        }
    }

    fun consumeSiteDataResult() { siteDataResult = null }

    fun consumeBrowsingDataResult() { browsingDataResult = null }

    /**
     * The mandatory marker and optional final tab write belong to the retained session. The
     * current Activity observes the result and performs the window/task finish itself.
     */
    internal fun requestExit(
        clearOnExit: Boolean,
        clearScope: ClearDataRequest,
        restoreLastSession: Boolean,
        preferenceName: String,
    ) {
        if (exitJob?.isActive == true || exitResult.value != null) return
        exitJob = viewModelScope.launch {
            if (clearOnExit) {
                try {
                    privacy.markNormalCleanupOnExit(clearScope)
                } catch (_: IOException) {
                    exitResult.value = ExitResult.FAILED
                    return@launch
                }
            }
            val write = if (restoreLastSession) normalTabs.saveMetadata(app, preferenceName)
            else normalTabs.clearMetadata(app, preferenceName)
            // Only the optional snapshot is bounded. A successful marker remains recoverable cold.
            withTimeoutOrNull(EXIT_SESSION_WAIT_MS) { write.join() }
            clearNormalDataOnExit = clearOnExit
            exitResult.value = ExitResult.FINISH
        }
    }

    internal fun consumeExitResult() {
        exitResult.value = null
    }

    internal data class LocalHtmlOpenResult(
        val owner: TabManager?,
        val document: LocalHtmlDocument?,
        val targetTabId: String? = null,
        val userInitiated: Boolean = true,
        val subpagePath: String? = null,
    ) {
        companion object {
            // A cancellation carries no file name, URI or private-session reference.
            val CANCELLED = LocalHtmlOpenResult(null, null)
        }
    }
    private val htmlOpenResults = MutableStateFlow<List<LocalHtmlOpenResult>>(emptyList())
    internal val localHtmlOpenResults = htmlOpenResults.asStateFlow()

    /** Keep slow provider reads and their results across Activity recreation. */
    internal fun openLocalHtml(
        uri: Uri,
        targetTabId: String? = null,
        userInitiated: Boolean = true,
        subpagePath: String? = null,
    ) {
        val isPrivate = privacy.isIncognito
        if (targetTabId != null) {
            if (isPrivate || targetTabId in openingLocalHtmlTabs) return
            openingLocalHtmlTabs += targetTabId
        }
        val epoch = privacy.sessionEpoch
        val owner = if (isPrivate) privateTabs else normalTabs
        viewModelScope.launch {
            val document = try {
                withContext(Dispatchers.IO) {
                    val opened = LocalHtmlDocument.open(app, uri)
                    if (subpagePath != null && !opened.canOpenSubpage(app, subpagePath)) null else opened
                }
            } catch (_: IOException) { null }
            catch (_: SecurityException) { null }
            catch (_: IllegalArgumentException) { null }
            catch (_: UnsupportedOperationException) { null }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: IllegalStateException) { null }
            catch (_: NullPointerException) { null }
            catch (_: android.database.sqlite.SQLiteException) { null }
            htmlOpenResults.value += if (privacy.isIncognito == isPrivate && privacy.sessionEpoch == epoch) {
                LocalHtmlOpenResult(owner, document, targetTabId, userInitiated, subpagePath)
            } else {
                if (targetTabId != null) openingLocalHtmlTabs -= targetTabId
                if (!userInitiated) return@launch
                LocalHtmlOpenResult.CANCELLED
            }
        }
    }

    internal fun consumeLocalHtmlOpenResults(): List<LocalHtmlOpenResult> =
        htmlOpenResults.value.also { results ->
            results.forEach { it.targetTabId?.let { id -> openingLocalHtmlTabs -= id } }
            htmlOpenResults.value = emptyList()
        }

    private fun cancelQueuedHtmlOpens() {
        if (consumeLocalHtmlOpenResults().any { it.userInitiated }) {
            htmlOpenResults.value = listOf(LocalHtmlOpenResult.CANCELLED)
        }
    }

    internal data class LocalHtmlDirectoryResult(
        val document: LocalHtmlDocument,
        val failure: LocalHtmlDocument.DirectoryFailure? = null,
    ) {
        val saved: Boolean get() = failure == null
    }
    private val htmlDirectoryResult = MutableStateFlow<LocalHtmlDirectoryResult?>(null)
    internal val localHtmlDirectoryResult = htmlDirectoryResult.asStateFlow()

    /** Saving and applying the grant belong to the retained session, including during rotation. */
    internal fun saveLocalHtmlDirectory(document: LocalHtmlDocument, tree: Uri) {
        viewModelScope.launch {
            var locatedDir: String? = null
            var failure: LocalHtmlDocument.DirectoryFailure? = null
            try {
                locatedDir = withContext(Dispatchers.IO) { document.rememberDirectory(app, tree) }
            } catch (e: LocalHtmlDocument.DirectoryException) { failure = e.failure }
            catch (_: IOException) { failure = LocalHtmlDocument.DirectoryFailure.UNAVAILABLE }
            catch (_: SecurityException) { failure = LocalHtmlDocument.DirectoryFailure.UNAVAILABLE }
            catch (_: IllegalArgumentException) { failure = LocalHtmlDocument.DirectoryFailure.UNAVAILABLE }
            catch (_: UnsupportedOperationException) { failure = LocalHtmlDocument.DirectoryFailure.UNAVAILABLE }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: IllegalStateException) { failure = LocalHtmlDocument.DirectoryFailure.UNAVAILABLE }
            catch (_: NullPointerException) { failure = LocalHtmlDocument.DirectoryFailure.UNAVAILABLE }
            catch (_: android.database.sqlite.SQLiteException) { failure = LocalHtmlDocument.DirectoryFailure.UNAVAILABLE }
            finally {
                if (pendingLocalHtmlDirectory === document) pendingLocalHtmlDirectory = null
            }
            val dir = locatedDir
            if (failure == null && dir != null) {
                // Each opening has its own WebView origin. Only the explicit folder grant
                // is shared, keyed by the normalized content URI used by LocalHtmlResources.
                // Compute every URL before changing a shared document's mount. Child tabs can
                // reference the same LocalHtmlDocument, so applying the mount in the first loop
                // iteration must not change the base used to remap the remaining tabs.
                val affected = (normalTabs.tabs + privateTabs.tabs).mapNotNull { tab ->
                    val opened = tab.localHtml?.takeIf { it.uri == document.uri } ?: return@mapNotNull null
                    val onOrigin = opened.sameOrigin(tab.url)
                    val remapped = if (onOrigin) opened.remapUrl(tab.url, dir) else null
                    Triple(tab, opened, remapped to onOrigin)
                }
                affected.map { it.second }.distinct().forEach { it.applyDirectory(tree, dir) }
                for ((tab, opened, remap) in affected) {
                    val (remapped, onOrigin) = remap
                    if (!onOrigin) continue
                    // Never restore the old relative path against a different root.
                    val target = remapped ?: opened.url
                    tab.discardSnapshotsForNavigation(target)
                    tab.url = target
                    tab.reloadOnSelect = true
                }
            }
            if (normalTabs.tabs.any { it.localHtml === document } || privateTabs.tabs.any { it.localHtml === document }) {
                htmlDirectoryResult.value = LocalHtmlDirectoryResult(document, failure)
            }
            if (failure == null && dir != null) {
                withContext(Dispatchers.IO) { app.downloadHandler.releaseUnusedDirectoryGrants() }
            }
        }
    }

    internal fun consumeLocalHtmlDirectoryResult() { htmlDirectoryResult.value = null }

    /**
     * Download confirmations outlive an Activity recreation but no longer:
     * they hold cookies and sign-in context of a live session, so they are dropped with
     * the ViewModel instead of being saved anywhere.
     */
    val downloadRequests = DownloadRequestCoordinator((application as App).downloadHandler)

    /**
     * Every beginning of a private session goes through here, so the in-memory state that belongs to
     * one is dropped at the same moment the session is created rather than only when the user
     * toggles the mode by hand. A cold start that opens straight into incognito, an Activity
     * recreation, and the menu action all arrive at the same place.
     */
    fun beginPrivateSession() {
        check(!privacy.isTransitioning)
        if (privacy.isIncognito) return
        app.privateMediaAccessSession.clear()
        app.privateCertificateWarnings.clear()
        app.downloadHandler.rotatePrivateScope()
        // A script's GM values are the private session's: held in memory and dropped with it. The
        // store is process-scoped, so the session has to say when it begins; a session that starts
        // without this inherits whatever the last one left behind.
        app.userScripts.beginPrivateSession()
        scriptEditor.clear()
        privateHistory = PrivateHistoryStore()
        cancelQueuedHtmlOpens()
        privacy.enter()
    }

    /**
     * The other end: [onCleared] is the only place a session can end without the user toggling the
     * mode — closing the last browser window destroys the Activity and keeps the process — and it
     * has to drop the same values, or the next launch in this process reads them.
     */
    fun endPrivateSession() {
        siteSettingsOrigin = null
        pendingLocalHtmlDirectory = null
        htmlDirectoryResult.value = null
        if (privacy.isIncognito) cancelQueuedHtmlOpens()
        app.privateMediaAccessSession.clear()
        app.privateCertificateWarnings.clear()
        // PrivacyMode includes cache files in its asynchronous cleanup barrier. Delivered shares
        // stay in their separate area until the next launch.
        if (privacy.isIncognito) privacy.exit(wipeSharedStorage = !privacy.hasRealIsolation)
        app.downloadHandler.endPrivateScope()
        app.userScripts.endPrivateSession()
        scriptEditor.clear()
        privateHistory = PrivateHistoryStore()
    }

    override fun onCleared() {
        downloadRequests.resetTransientState()
        // The last session's private suggestions die with it: a later launch in the
        // same process must start from an empty cache, not the previous session's terms.
        (getApplication<App>()).searchSuggestionProvider.rotatePrivateSession()
        normalTabs.cleanup()
        privateTabs.cleanup()
        endPrivateSession()
        if (clearNormalDataOnExit) privacy.resumeNormalCleanup()
    }

    private companion object {
        const val EXIT_SESSION_WAIT_MS = 1_000L
    }
}
