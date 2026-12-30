package com.purebrowser

import androidx.core.content.edit
import android.app.Application
import android.os.StrictMode
import android.webkit.WebView
import com.purebrowser.download.DownloadHandler
import com.purebrowser.filter.FilterController
import com.purebrowser.filter.FilterSubscriptions
import com.purebrowser.filter.FilterUpdateJob
import com.purebrowser.userscript.UserScriptStore
import com.purebrowser.privacy.IncognitoProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

class App : Application() {

    val passwords by lazy { com.purebrowser.password.PasswordStore(this).also { cloudTasks.observe(it) } }
    fun lockPasswords() { appScope.launch { passwords.lock() } }

    val secureDns by lazy { com.purebrowser.network.SecureDnsController(this, appScope) }

    val normalCertificateWarnings = com.purebrowser.security.CertificateWarnings()
    val privateCertificateWarnings = com.purebrowser.security.CertificateWarnings()
    val certificateWarnings get() = if (privacyMode.isIncognito) privateCertificateWarnings else normalCertificateWarnings
    internal val normalMediaAccessSession = com.purebrowser.media.MediaRequestAccess.Session()
    internal val privateMediaAccessSession = com.purebrowser.media.MediaRequestAccess.Session()
    internal val mediaAccessSession get() = if (privacyMode.isIncognito) privateMediaAccessSession else normalMediaAccessSession
    val mediaSession by lazy { com.purebrowser.media.BrowserMediaSession(this) }

    private var webEnginePrepared = false

    /**
     * Process-scoped: the rule set is expensive to parse and the blocked counter has to
     * survive Activity recreation, so neither can live on the Activity.
     */
    lateinit var filterController: FilterController
        private set
    lateinit var filterSubscriptions: FilterSubscriptions
        private set
    lateinit var userScripts: UserScriptStore
        private set


    /** Process-scoped so Activity recreation never cancels an in-flight download. */
    val downloadHandler by lazy { DownloadHandler(applicationContext, loadAsync = true) }
    // Cleanup outlives both configuration changes and closing/reopening the window.
    val privacyMode by lazy { com.purebrowser.privacy.PrivacyMode(this) }
    lateinit var castController: com.purebrowser.dlna.CastController
        private set
    internal val updates by lazy { com.purebrowser.update.UpdateRepository(this) }
    internal val telemetry by lazy {
        com.purebrowser.telemetry.TelemetryManager(
            appContext = applicationContext,
            scope = appScope,
            isIncognito = { privacyMode.isIncognito || privacyMode.isTransitioning },
        )
    }
    // One writer per persisted store, including during Activity recreation.
    val siteSettings by lazy { com.purebrowser.site.SiteSettingsRepository(this) }

    /**
     * Process-scoped so the incognito suggestion cache outlives Activity recreation and
     * can be wiped exactly once when the private session ends.
     */
    val searchSuggestionProvider by lazy { com.purebrowser.search.SearchSuggestionProvider() }

    /** Outlives every Activity; only used for work that must not be cancelled by rotation. */
    internal val appScope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)

    /** Deletes an abandoned SAF document even if the originating Activity is already being destroyed. */
    internal fun deleteDocumentAsync(uri: android.net.Uri) {
        appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                android.provider.DocumentsContract.deleteDocument(contentResolver, uri)
            } catch (error: Exception) {
                android.util.Log.w("SettingsDocuments", "Could not remove empty export", error)
            }
        }
    }

    /**
     * Bookmark and history storage belongs to the process, not to a window.
     *
     * A settings import writes several groups in turn, and it must be able to finish after the
     * window that started it is gone. Closing these with the Activity released the database
     * underneath the running import, and a closed repository answers a bulk import with zero
     * rows and no error, which is indistinguishable from a merge that added nothing.
     */
    internal val cloudTasks by lazy { com.purebrowser.cloud.CloudTasks(this) }
    val bookmarks by lazy { com.purebrowser.data.BookmarkManager(this).also { cloudTasks.observe(it) } }
    val history by lazy { com.purebrowser.data.HistoryManager(this) }

    /**
     * Process-scoped for the same reason as the storage it writes: every dependency is
     * process-scoped, and one transfer object keeps the import lock meaningful across windows.
     */
    val settingsTransfer by lazy {
        com.purebrowser.backup.SettingsTransfer(
            this, filterController, filterSubscriptions, siteSettings, bookmarks, history,
        )
    }

    private val importOutcomeState =
        kotlinx.coroutines.flow.MutableStateFlow<com.purebrowser.backup.ImportOutcome?>(null)

    /** Non-null from the moment an import finishes until a window reports it. */
    internal val importOutcome: kotlinx.coroutines.flow.StateFlow<com.purebrowser.backup.ImportOutcome?> =
        importOutcomeState

    /**
     * Immutable normal tabs committed by the current unconsumed outcome, derived from that
     * outcome itself so the pair can never be mixed across imports. Startup with
     * `restore_last_session` off can clear `normal_tabs` on disk after `restoreTabs` wrote it;
     * this snapshot is not subject to that clearing.
     */
    internal val importedTabsSnapshot: com.purebrowser.tabs.TabManager.StoredTabs?
        get() = importOutcomeState.value?.importedTabs

    private val importStateLock = Any()
    private var activeImportCount = 0
    private val importInProgressState = kotlinx.coroutines.flow.MutableStateFlow(false)

    /** True for the whole process-scoped execution of one or more overlapping import requests. */
    val importInProgress: kotlinx.coroutines.flow.StateFlow<Boolean> = importInProgressState

    private val importBusyNoticeState = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(
        extraBufferCapacity = 16,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )

    /** Lock-contention rejections, reported separately from [importOutcome] so they never overwrite it. */
    val importBusyNotices: kotlinx.coroutines.flow.SharedFlow<Unit> = importBusyNoticeState

    /**
     * Applies a validated import and publishes its result. The work is process-scoped so the
     * report always reaches a window: an import is one action over several groups, and half of
     * it applied with nobody told is worse than either outcome. Returns the launched Job so
     * callers that need completion can join it.
     */
    fun runSettingsImport(
        backup: com.purebrowser.backup.SettingsBackup,
        carriedFullscreenSetting: Boolean,
        passwords: com.purebrowser.password.PasswordStore.PreparedImport? = null,
    ): kotlinx.coroutines.Job {
        synchronized(importStateLock) {
            activeImportCount++
            importInProgressState.value = true
        }
        return appScope.launch {
            try {
                val previousWish = com.purebrowser.data.BrowserPreferencesRepository(this@App).load().incognitoEnabled
                val result = settingsTransfer.apply(backup, passwords)
                if (result.importBusy) {
                    importBusyNoticeState.tryEmit(Unit)
                } else {
                    importOutcomeState.value = com.purebrowser.backup.ImportOutcome(
                        result, carriedFullscreenSetting, previousWish,
                        if ("tabs" in result.applied) result.importedTabs else null,
                    )
                }
            } finally {
                synchronized(importStateLock) {
                    activeImportCount--
                    if (activeImportCount == 0) importInProgressState.value = false
                }
            }
        }
    }

    /** Marks the outcome as reported, so a later window does not repeat it. */
    internal fun consumeImportOutcome(expected: com.purebrowser.backup.ImportOutcome? = null) {
        if (expected == null) importOutcomeState.value = null
        else importOutcomeState.compareAndSet(expected, null)
    }

    fun updateImportedFilters() {
        appScope.launch { filterSubscriptions.updateMissing() }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        telemetry.installCrashHandler()
        secureDns // Configure native requests before background jobs start.
        appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // These stores are obsolete and no longer participate in startup.
            deleteSharedPreferences("recently_closed_tabs")
            val preferences = getSharedPreferences("browser_preferences", MODE_PRIVATE)
            if (preferences.contains("protect_private_screens")) {
                preferences.edit { remove("protect_private_screens") }
            }
        }
        // Captures from a process that died have no surviving WebView consumer.
        com.purebrowser.core.WebCaptureCache.retirePrevious(this)
        appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            com.purebrowser.core.WebCaptureCache.clearRetired(this@App)
        }

        if (BuildFlags.DEBUG_STRICT_MODE) {
            enableStrictMode()
        }

        castController = com.purebrowser.dlna.CastController(applicationContext, appScope)

        filterController = FilterController(applicationContext)
        // Parsing happens off the main thread; shouldBlock() is a no-op until it lands.
        filterSubscriptions = FilterSubscriptions(applicationContext, filterController)
        appScope.launch {
            filterController.enabled.collectLatest { enabled ->
                if (enabled) filterSubscriptions.updateMissing()
            }
        }
        appScope.launch {
            combine(filterController.enabled, filterSubscriptions.autoUpdate) { enabled, periodic -> enabled && periodic }
                .distinctUntilChanged().collect { FilterUpdateJob.schedule(this@App, it) }
        }
        userScripts = UserScriptStore(applicationContext)
        appScope.launch { userScripts.initialize() }
        cloudTasks.initialize()

    }

    /** Main-thread only. Background download/filter jobs do not need to start Chromium. */
    fun prepareWebEngine() {
        if (webEnginePrepared) return
        secureDns.prepare()
        if (BuildFlags.DEBUG_STRICT_MODE) WebView.setWebContentsDebuggingEnabled(true)
        // Clean an abandoned private profile before the first browser window attaches.
        IncognitoProfile.deleteStaleProfile()
        privacyMode.resumeNormalCleanup()
        webEnginePrepared = true
    }

    private fun enableStrictMode() {
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .detectNetwork()
                .penaltyLog()
                .build(),
        )
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder()
                .detectLeakedSqlLiteObjects()
                .detectLeakedClosableObjects()
                .detectActivityLeaks()
                .penaltyLog()
                .build(),
        )
    }

    companion object {
        lateinit var instance: App
            private set
    }
}

/**
 * Runtime debug checks follow the installed application's debuggable flag.
 */
object BuildFlags {
    val DEBUG_STRICT_MODE: Boolean
        get() = isDebuggable

    private val isDebuggable: Boolean by lazy {
        (App.instance.applicationInfo.flags and
            android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }
}
