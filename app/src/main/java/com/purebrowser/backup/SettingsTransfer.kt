package com.purebrowser.backup

import android.content.Context
import android.util.Log
import com.purebrowser.BuildConfig
import com.purebrowser.core.VideoFit
import com.purebrowser.data.BookmarkManager
import com.purebrowser.data.BrowserPreferencesRepository
import com.purebrowser.data.HistoryManager
import com.purebrowser.data.ImportedBookmark
import com.purebrowser.data.ImportedHistory
import com.purebrowser.data.ThemeMode
import com.purebrowser.download.DownloadDestinationMode
import com.purebrowser.download.DownloadSettingsRepository
import com.purebrowser.filter.FilterController
import com.purebrowser.filter.FilterSnapshots
import com.purebrowser.filter.FilterSubscriptions
import com.purebrowser.home.HomeRepository
import com.purebrowser.home.HomepageMode
import com.purebrowser.search.SearchEngine
import com.purebrowser.search.SearchEngineManager
import com.purebrowser.search.SearchEngineKind
import com.purebrowser.site.SiteSettings
import com.purebrowser.site.SiteSettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** What the user sees before applying an import: groups and change counts, no storage writes. */
data class ImportPreview(
    val appVersion: String,
    val exportedAt: String,
    /** Group ids present in the file: browser, home, search, downloads, filtering, sites, bookmarks, history. */
    val groups: List<String>,
    /** Non-null when the import would switch the incognito wish to this value. */
    val incognitoSwitch: Boolean?,
    /** (new, old) custom engine counts when the file replaces the list. */
    val engineReplaces: Pair<Int, Int>?,
    /** (new, old) custom subscription counts when the file replaces the list. */
    val subscriptionReplaces: Pair<Int, Int>?,
    /** (new, old) hand-written rule counts when the file replaces them. */
    val ruleReplaces: Pair<Int, Int>?,
    /** (new, old) site counts when the file replaces migratable site preferences. */
    val siteReplaces: Pair<Int, Int>?,
    val unknownBuiltInIds: List<String>,
    val directoryHintCustom: Boolean,
    /** The normal-mode site store is unreadable; the sites group must not be applied. */
    val siteStoreUnreadable: Boolean,
    /** (in file, already here) bookmark counts; the merge keeps existing URLs. */
    val bookmarksMerge: Pair<Int, Int>?,
    /** (in file, already here) history counts; existing URLs keep the newer visit. */
    val historyMerge: Pair<Int, Int>?,
    /** Android 10–12 has no per-app LocaleManager; the language group will be skipped. */
    val languageUnsupported: Boolean = false,
)

/**
 * A completed export plus the groups whose on-disk store was unreadable and were deliberately
 * left out.
 */
data class ExportResult(
    val backup: SettingsBackup,
    /** Groups whose on-disk store was unreadable and were deliberately left out. */
    val skippedGroups: List<String> = emptyList(),
)

/**
 * A validated migration and the document the export streams, kept only for the active export.
 * [failedGroups] lists only selected groups that failed to read or validate; unselected groups
 * appear in [SettingsBackup.missingGroups] alongside failures and are not failures themselves.
 */
class MigrationExport internal constructor(
    val backup: SettingsBackup,
    internal val root: org.json.JSONObject,
    val failedGroups: List<String>,
) {
    val writtenGroups: List<String> get() = SettingsBackup.ALL_GROUPS.filter { it !in backup.missingGroups }
}

/** Honest per-group outcome: exactly what was written and what failed. */
internal data class ApplyResult(
    val applied: List<String>,
    val failed: List<String>,
    val pendingFilterUpdates: Int = 0,
    val importedBookmarks: Int = 0,
    val importedHistory: Int = 0,
    /** Groups the file carries that were not written; what an uninstall would still cost. */
    val unmigrated: List<String> = failed,
    /** Only a rejection before applyValidated guarantees that no group started writing. */
    val rejectedBeforeWrite: Boolean = false,
    /**
     * Group names for the restore report: [applied] and [failed] keep the underlying write units
     * (one combined `search` write feeds the migration receipt), while the user-facing list
     * expands `search` into the `webSearch` / `imageSearch` halves the file actually carries, so
     * the count matches [SettingsBackup.ALL_GROUPS], the backup details and the restore preview.
     */
    val displayApplied: List<String> = applied,
    val displayFailed: List<String> = failed,
    /** Immutable tabs written by this import, when its tabs group applied. */
    val importedTabs: com.purebrowser.tabs.TabManager.StoredTabs? = null,
    /** Refused by the single-import lock before validation or any write. */
    val importBusy: Boolean = false,
    /** Language group was carried by the backup but skipped on Android 10–12 (API < 33). */
    val skippedLanguage: Boolean = false,
)

/**
 * What a finished import has to tell whichever window reports it.
 *
 * [carriedFullscreenSetting] travels with the result because the report can be shown by a window
 * created after the import started, which no longer holds the parsed file. [importedTabs] is the
 * exact tab snapshot of this import so a later import can never detach it from its outcome.
 */
internal data class ImportOutcome(
    val result: ApplyResult,
    val carriedFullscreenSetting: Boolean,
    val previousIncognitoWish: Boolean? = null,
    val importedTabs: com.purebrowser.tabs.TabManager.StoredTabs? = null,
)

/**
 * Collects a whitelist export and applies an import through the existing repositories.
 *
 * Groups are independent: each commits one preference-file edit and confirms the disk
 * result before being reported as applied. There is no cross-group transaction; the
 * result explicitly reports partial success when another group fails.
 */
class SettingsTransfer(
    context: Context,
    private val filter: FilterController,
    private val filterSubscriptions: FilterSubscriptions,
    private val sites: SiteSettingsRepository,
    private val bookmarks: BookmarkManager,
    private val history: HistoryManager,
    private val onPendingFilterUpdates: () -> Unit = {
        (context.applicationContext as? com.purebrowser.App)?.updateImportedFilters()
    },
) {
    private val appContext = context.applicationContext

    internal class ImportInProgress : IllegalStateException("Import in progress")

    companion object {
        private const val TAG = "SettingsTransfer"
        private val MIGRATION_GROUPS = listOf("library", "shortcuts", "scripts", "preferences", "tabs", "downloadRecords", "language")

        /** One import at a time, across every SettingsTransfer instance. */
        private val importLock = Mutex()
        // A confirmed import waits for a cloud write that already owns the library.
        private val libraryLock = Mutex()
        @Volatile internal var importGeneration = 0L
            private set
        internal val importing get() = importLock.isLocked

        internal suspend fun <T : Any> withCloudLibrary(afterUpload: Boolean = false, action: suspend () -> T): T {
            // A completed remote write needs its identity mapping even after a settings-only import.
            // The caller verifies the library revision and target while holding this same lock.
            if (afterUpload) return libraryLock.withLock { action() }
            val generation = importGeneration
            if (importLock.isLocked) throw ImportInProgress()
            return libraryLock.withLock {
                if (importLock.isLocked || importGeneration != generation) throw ImportInProgress()
                action()
            }
        }

        internal suspend fun <T : Any> tryWithCloudLibrary(action: suspend () -> T): T? {
            if (importLock.isLocked || !libraryLock.tryLock()) return null
            return try { action() } finally { libraryLock.unlock() }
        }
    }

    /** Only persisted normal tabs can be read by a job without a window. Absent is not empty. */
    internal suspend fun collectScheduledBackup(version: String): MigrationExport {
        if (!HomeRepository(appContext).loadSettings().restoreLastSession) {
            return collectMigration(version, android.os.Bundle(), partial = true,
                selectedGroups = SettingsBackup.ALL_GROUPS.toSet() - "tabs").also {
                check(it.failedGroups.isEmpty() && it.backup.missingGroups == listOf("tabs"))
            }
        }
        val prefs = appContext.getSharedPreferences("normal_tabs", Context.MODE_PRIVATE).all
        val tabs = android.os.Bundle().apply {
            putString("tabs", requireNotNull(prefs["tabs"] as? String))
            putInt("current", requireNotNull(prefs["current"] as? Int))
        }
        return collectMigration(version, tabs)
    }

    /**
     * Collects the complete migration. With [partial] the manual backup may export a chosen subset
     * ([selectedGroups]) and continue after named selected groups were unreadable: both unselected
     * and failed selected ids are authenticated in `missingGroups` (A - W), while [MigrationExport.failedGroups]
     * records only failed selected groups (F ⊆ S). The automatic package migration always calls
     * this without [partial] and still requires every group.
     */
    suspend fun collectMigration(
        appVersion: String,
        tabs: android.os.Bundle,
        partial: Boolean = false,
        selectedGroups: Set<String>? = null,
        tabsUnavailable: Boolean = false,
    ): MigrationExport {
        val app = appContext as com.purebrowser.App
        if (!partial) {
            val filterSnapshot = readBackupGroup("filtering") { filterSubscriptions.exportBackupSnapshot(includePayloads = true) }
            val base = collect(appVersion, preloadedFilter = filterSnapshot)
            val passwords = readBackupGroup("passwords") { app.passwords.snapshot() }
            if (base.skippedGroups.isNotEmpty()) {
                throw SettingsBackupException("Saved settings could not be read", base.skippedGroups)
            }
            val migration = BrowserMigrationCodec.collect(
                appContext, app.userScripts, app.downloadHandler, tabs, filterSnapshot.payloads, tabsUnavailable = tabsUnavailable,
            )
            val backup = base.backup.copy(schemaVersion = SettingsBackup.PASSWORD_VERSION, migration = migration, passwords = passwords)
            return SettingsBackupCodec.prepareExport(backup)
        }

        val selected = (selectedGroups ?: SettingsBackup.ALL_GROUPS.toSet())
            .filterTo(linkedSetOf()) { it in SettingsBackup.ALL_GROUPS }
        if (selected.isEmpty()) {
            throw SettingsBackupException("No backup groups selected")
        }
        val failed = linkedSetOf<String>()
        val filterSnapshot = if ("filtering" !in selected) {
            null
        } else {
            try {
                filterSubscriptions.exportBackupSnapshot(includePayloads = true)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Unreadable export group: filtering", error)
                failed += "filtering"
                null
            }
        }
        val base = collect(
            appVersion,
            selectedGroups = if ("filtering" in failed) selected - "filtering" else selected,
            preloadedFilter = filterSnapshot,
        )
        failed += base.skippedGroups
        var settings = base.backup.settings
        val payloads = filterSnapshot?.payloads ?: FilterSnapshots(emptyMap())
        val passwords = if ("passwords" !in selected) {
            null
        } else {
            try {
                app.passwords.snapshot()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Unreadable export group: passwords", error)
                failed += "passwords"
                null
            }
        }
        val migration = BrowserMigrationCodec.collect(
            appContext, app.userScripts, app.downloadHandler, tabs, payloads, failed,
            selectedGroups = selected, tabsUnavailable = tabsUnavailable,
        )
        fun currentMissing(): List<String> = SettingsBackup.ALL_GROUPS.filter { it !in selected || it in failed }
        fun currentFailed(): List<String> = SettingsBackup.ALL_GROUPS.filter { it in failed }
        val initialMissing = currentMissing()
        if (initialMissing.size >= SettingsBackup.ALL_GROUPS.size) {
            throw SettingsBackupException("Selected backup groups could not be read", currentFailed())
        }
        val schema = if (initialMissing.isEmpty()) SettingsBackup.PASSWORD_VERSION else SettingsBackup.PARTIAL_VERSION
        var backup = base.backup.copy(
            schemaVersion = schema, settings = settings, migration = migration, passwords = passwords,
            missingGroups = initialMissing,
        )
        // A group can be readable but fail its strict export validation (for example an empty
        // history URL). On the explicit partial path that group is simply unavailable: drop it,
        // record it in the authenticated manifest, and validate the remaining complete groups.
        repeat(SettingsBackup.ALL_GROUPS.size + 1) {
            try {
                val prepared = SettingsBackupCodec.prepareExport(backup)
                return MigrationExport(
                    backup = prepared.backup,
                    root = prepared.root,
                    failedGroups = currentFailed(),
                )
            } catch (error: SettingsBackupException) {
                val invalid = error.groups.filter { it in selected && it !in failed }.toSet()
                if (invalid.isEmpty()) throw error
                failed += invalid
                Log.w(TAG, "Validation failed for partial export group(s): " + invalid.joinToString(","))
                val missing = currentMissing()
                if (missing.size >= SettingsBackup.ALL_GROUPS.size) {
                    throw SettingsBackupException("Selected backup groups failed validation", currentFailed(), error)
                }
                var s = backup.settings
                if ("browser" in missing) s = s.copy(browser = null)
                if ("home" in missing) s = s.copy(home = null)
                if ("downloads" in missing) s = s.copy(downloads = null)
                if ("filtering" in missing) s = s.copy(filtering = null)
                if ("sites" in missing) s = s.copy(sites = null)
                val webMissing = "webSearch" in missing
                val imageMissing = "imageSearch" in missing
                if (webMissing && imageMissing) s = s.copy(search = null)
                else if (webMissing) s = s.copy(search = s.search?.copy(currentEngineId = null, customEngines = null))
                else if (imageMissing) s = s.copy(search = s.search?.copy(currentImageEngineId = null, customImageEngines = null))
                val rebuiltMigration = withoutMigrationGroups(requireNotNull(backup.migration), missing.toSet())
                backup = backup.copy(
                    schemaVersion = SettingsBackup.PARTIAL_VERSION,
                    settings = s,
                    migration = rebuiltMigration,
                    passwords = if ("passwords" in missing) null else backup.passwords,
                    missingGroups = missing,
                )
            }
        }
        throw SettingsBackupException("Partial backup could not exclude unreadable groups")
    }

    suspend fun collect(
        appVersion: String,
        selectedGroups: Set<String>? = null,
        preloadedFilter: FilterSubscriptions.BackupSnapshot? = null,
    ): ExportResult {
        val wanted = selectedGroups ?: SettingsBackup.ALL_GROUPS.toSet()
        val skipped = mutableListOf<String>()
        val filterSnapshot = if ("filtering" in wanted) {
            preloadedFilter ?: try {
                filterSubscriptions.exportBackupSnapshot(includePayloads = false)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Unreadable export group: filtering", error)
                skipped += "filtering"
                null
            }
        } else null
        fun <T> group(id: String, read: () -> T): T? {
            if (id !in wanted) return null
            return try {
                read()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Unreadable export group: $id", error)
                if (id !in skipped) skipped += id
                null
            }
        }
        fun search(kind: SearchEngineKind): Pair<List<SearchEngine>, SearchEngine> {
            val manager = SearchEngineManager(appContext, kind)
            // Reading the list is what detects a corrupt custom-engine store.
            val available = manager.getAvailableEngines()
            val current = manager.getCurrentEngine()
            if (manager.loadFailed) throw java.io.IOException("Search engine store unreadable")
            return available to current
        }
        val preferences = group("browser") {
            val repository = BrowserPreferencesRepository(appContext)
            if (repository.clearScopeDamaged) throw java.io.IOException("Clear scope store unreadable")
            repository.load()
        }
        val home = group("home") { HomeRepository(appContext).loadSettings() }
        val web = group("webSearch") { search(SearchEngineKind.WEB) }
        val image = group("imageSearch") { search(SearchEngineKind.IMAGE) }
        val downloads = group("downloads") { DownloadSettingsRepository(appContext).load() }
        val sitesCorrupt = "sites" in wanted && sites.needsRepair.value
        if (sitesCorrupt && "sites" !in skipped) skipped += "sites"

        val backup = SettingsBackup(
            format = SettingsBackup.FORMAT_ID,
            schemaVersion = SettingsBackup.SCHEMA_VERSION,
            appVersion = appVersion,
            exportedAt = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
                .format(java.time.Instant.now().atZone(java.time.ZoneOffset.UTC)),
            settings = BackupSettings(
                browser = preferences?.let { value -> BackupBrowser(
                    theme = value.theme.name,
                    bottomAddressBar = value.bottomAddressBar,
                    fixedTopBar = value.fixedTopBar,
                    swipeTabs = value.swipeTabs,
                    pullToRefresh = value.pullToRefresh,
                    dohEnabled = value.secureDns.enabled,
                    dohProvider = value.secureDns.provider.name,
                    dohCustomUrl = value.secureDns.customUrl,
                    dohCustomBootstrap = value.secureDns.customBootstrap,
                    dohScope = value.secureDns.scope.name,
                    dohDomains = value.secureDns.domains,
                    autoCheckUpdates = value.autoCheckUpdates,
                    incognitoEnabled = value.incognitoEnabled,
                    bookmarkSuggestionsEnabled = value.bookmarkSuggestionsEnabled,
                    historySuggestionsEnabled = value.historySuggestionsEnabled,
                    searchSuggestionsEnabled = value.searchSuggestionsEnabled,
                    privateSearchSuggestionsEnabled = value.privateSearchSuggestionsEnabled,
                    clearOnExit = value.clearOnExit,
                    clearScope = value.clearScope,
                    crashAndStatsEnabled = value.crashAndStatsEnabled,
                    blockThirdPartyCookies = value.blockThirdPartyCookies,
                    browserFullscreenEnabled = value.browserFullscreenEnabled,
                    video = BackupVideo(
                        backgroundPlayback = value.video.backgroundPlayback,
                        enhancedControls = value.video.enhancedControls,
                        verticalGestures = value.video.verticalGestures,
                        horizontalSeek = value.video.horizontalSeek,
                        holdToBoost = value.video.holdToBoost,
                        boostRate = value.video.boostRate,
                        preferredSpeed = value.video.preferredSpeed,
                    ),
                ) },
                home = home?.let { value -> BackupHome(
                    mode = value.mode.name,
                    fixedUrl = value.fixedUrl,
                    restoreLastSession = value.restoreLastSession,
                ) },
                search = if (web == null && image == null) null else BackupSearch(
                    currentEngineId = web?.second?.id,
                    customEngines = web?.first?.filter { it.isCustom }?.map {
                        BackupCustomEngine(it.id, it.name, it.searchUrlTemplate, it.suggestUrl)
                    },
                    currentImageEngineId = image?.second?.id,
                    customImageEngines = image?.first?.filter { it.isCustom }?.map {
                        BackupCustomEngine(it.id, it.name, it.searchUrlTemplate)
                    },
                ),
                downloads = downloads?.let { value -> BackupDownloads(
                    threadCount = value.threadCount,
                    unmeteredOnly = value.unmeteredOnly,
                    directoryModeHint = value.destinationMode.name,
                    maxConcurrentDownloads = value.maxConcurrentDownloads,
                    speedLimitKib = value.speedLimitKib,
                    externalMode = value.externalMode.name,
                    externalPackageName = value.externalPackageName,
                    externalActivityName = value.externalActivityName,
                    externalAppLabel = value.externalAppLabel,
                    externalProtocol = value.externalProtocol.name,
                    externalSkipConfirm = value.externalSkipConfirm,
                    externalPassHeaders = value.externalPassHeaders,
                    externalPassCookies = value.externalPassCookies,
                ) },
                filtering = filterSnapshot?.let { snapshot ->
                    val subscriptions = snapshot.subscriptions
                    BackupFiltering(
                        enabled = filter.enabled.value,
                        autoUpdate = snapshot.autoUpdate,
                        builtIns = subscriptions
                            .filter { it.builtIn }.map { BackupBuiltInSubscription(it.id, it.enabled) },
                        customSubscriptions = subscriptions
                            .filter { !it.builtIn }.map { BackupCustomSubscription(it.name, it.url, it.enabled) },
                        // Always written, even when empty: an export is a full picture of the settings,
                        // and a rule the user wrote by hand is the one thing here they cannot rebuild
                        // from a subscription list.
                        userRules = snapshot.userRules,
                    )
                },
                sites = if (sitesCorrupt) null else group("sites") { sites.entries.value.map { (origin, settings) ->
                    BackupSite(
                        origin = origin,
                        preferences = BackupSitePreferences(
                            filtering = settings.filtering,
                            javaScript = settings.javaScript,
                            images = settings.images,
                            thirdPartyCookies = settings.thirdPartyCookies,
                            desktop = settings.desktop,
                            textZoom = settings.textZoom,
                            webDarkening = settings.webDarkening,
                            desktopWidth = settings.desktopWidth,
                            enhancedPlayback = BackupOptional.Present(settings.enhancedPlayback),
                            videoMirror = BackupOptional.Present(settings.videoMirror),
                            videoFit = BackupOptional.Present(settings.videoFit?.name),
                            userAgent = BackupOptional.Present(settings.userAgent),
                        ),
                    )
                } },
            ),
        )

        return ExportResult(backup, skippedGroups = skipped.toList())
    }

    private fun importGroups(backup: SettingsBackup, hasPasswords: Boolean = backup.passwords != null) = buildList {
        val settings = backup.settings
        val missing = backup.missingGroups.toSet()
        settings.browser?.let { add("browser") }
        settings.home?.let { add("home") }
        settings.search?.let { add("search") }
        settings.downloads?.let { add("downloads") }
        settings.filtering?.let { add("filtering") }
        settings.sites?.let { add("sites") }
        settings.bookmarks?.let { add("bookmarks") }
        settings.history?.let { add("history") }
        backup.migration?.let { addAll(MIGRATION_GROUPS.filter { it !in missing }) }
        if (hasPasswords) add("passwords")
    }

    suspend fun preview(backup: SettingsBackup): ImportPreview {
        if (backup.settings.filtering != null) filterSubscriptions.initialize()
        val invalid = validateForApply(backup)
        if (invalid.isNotEmpty()) throw SettingsBackupException("Invalid settings: " + invalid.joinToString(), invalid)

        val preferences = BrowserPreferencesRepository(appContext).load()
        val engines = SearchEngineManager(appContext)
        val settings = backup.settings
        val knownBuiltIns = FilterSubscriptions.BUILT_INS.map { it.id }.toSet()

        return ImportPreview(
            appVersion = backup.appVersion,
            exportedAt = backup.exportedAt,
            groups = importGroups(backup),
            incognitoSwitch = settings.browser?.incognitoEnabled
                ?.takeIf { it != preferences.incognitoEnabled },
            engineReplaces = settings.search?.let { search ->
                if (search.customEngines == null && search.customImageEngines == null) null else {
                    val imageEngines = SearchEngineManager(appContext, SearchEngineKind.IMAGE)
                    (search.customEngines.orEmpty().size + search.customImageEngines.orEmpty().size) to
                        ((if (search.customEngines != null) engines.getAvailableEngines().count { it.isCustom } else 0) +
                            (if (search.customImageEngines != null) imageEngines.getAvailableEngines().count { it.isCustom } else 0))
                }
            },
            subscriptionReplaces = settings.filtering?.customSubscriptions?.let { new ->
                new.size to filterSubscriptions.subscriptions.value.count { !it.builtIn }
            },
            ruleReplaces = settings.filtering?.userRules?.let { new ->
                new.size to filterSubscriptions.userRules.value.size
            },
            siteReplaces = settings.sites?.let { new ->
                new.size to sites.entries.value.size
            },
            unknownBuiltInIds = settings.filtering?.builtIns.orEmpty()
                .map { it.id }.filter { it !in knownBuiltIns },
            directoryHintCustom = settings.downloads?.directoryModeHint == DownloadDestinationMode.CUSTOM_DIRECTORY.name,
            siteStoreUnreadable = sites.needsRepair.value,
            bookmarksMerge = settings.bookmarks?.let { it.entries.size to bookmarks.countBookmarks() },
            historyMerge = settings.history?.let { it.size to history.countHistory() },
            languageUnsupported = android.os.Build.VERSION.SDK_INT < 33 &&
                backup.migration != null && "language" !in backup.missingGroups,
        )
    }

    /**
     * Everything the file asks for that pure validation can decide, checked before any
     * storage is touched: engine list rules, the final current-engine reference, and
     * subscription list rules. Returns the group ids that would fail; an empty list
     * means the file is consistent and the writes may begin.
     */
    private fun validateForApply(backup: SettingsBackup): List<String> {
        val invalid = mutableListOf<String>()
        val settings = backup.settings

        settings.search?.let { search ->
            runCatching {
                SearchEngineManager(appContext).importValues(search.customEngines?.map { it.toEngine() }, search.currentEngineId)
                SearchEngineManager(appContext, SearchEngineKind.IMAGE).importValues(
                    search.customImageEngines?.map { it.toEngine() }, search.currentImageEngineId)
            }.onFailure {
                invalid += "search"
                Log.w(TAG, "Settings import rejected: search", it)
            }
        }

        settings.filtering?.let { filtering ->
            // apply() is not transactional across groups, so an invalid file is refused here before
            // the browser, home or search groups are written.
            runCatching {
                val customs = filtering.customSubscriptions ?: return@runCatching
                FilterSubscriptions.validateCustomLists(customs.map { Triple(it.name, it.url, it.enabled) })
            }.onFailure {
                invalid += "filtering"
                Log.w(TAG, "Settings import rejected: filtering", it)
            }
        }
        if (backup.migration != null && "downloadRecords" !in backup.missingGroups &&
            !(appContext as com.purebrowser.App).downloadHandler.canImportRecords()
        ) {
            invalid += "downloadRecords"
        }
        return invalid
    }

    internal suspend fun apply(backup: SettingsBackup, passwords: com.purebrowser.password.PasswordStore.PreparedImport? = null): ApplyResult {
        // One import at a time: a second confirmation racing the first must not interleave
        // group writes from two files.
        if (!importLock.tryLock()) {
            val carried = importGroups(backup, passwords != null || backup.passwords != null)
            return ApplyResult(applied = emptyList(), failed = carried,
                rejectedBeforeWrite = true, importBusy = true,
                displayApplied = emptyList(), displayFailed = displayGroups(carried, backup))
        }
        return try {
            libraryLock.withLock {
                try {
                    validateAndApply(backup, passwords)
                } finally { importGeneration++ }
            }
        } finally { importLock.unlock() }
    }

    private suspend fun validateAndApply(
        backup: SettingsBackup, passwords: com.purebrowser.password.PasswordStore.PreparedImport?,
    ): ApplyResult = withContext(NonCancellable + Dispatchers.IO) {
        // Nothing is written until every group passes validation: a file with a good
        // browser group and a bad search template must not apply half of itself.
        val invalid = validateForApply(backup) + if (backup.passwords != null && passwords == null) listOf("passwords") else emptyList()
        if (invalid.isNotEmpty()) {
            // Nothing was written, so every group the file carries is still unmigrated.
            ApplyResult(applied = emptyList(), failed = invalid,
                unmigrated = importGroups(backup, passwords != null || backup.passwords != null),
                rejectedBeforeWrite = true,
                displayApplied = emptyList(), displayFailed = displayGroups(invalid, backup))
        } else {
            // Once a file has been validated its groups are written to completion, even if
            // the caller's scope is cancelled: cancellation is observed at the first
            // suspension point inside a group, which is after earlier groups have
            // committed, and the caller then never receives an ApplyResult to explain what
            // happened. Finishing is only safe because the repositories this writes through
            // outlive the caller — see App.bookmarks — and because the lock above
            // serialises imports.
            applyValidated(backup, passwords)
        }
    }

    private suspend fun applyValidated(backup: SettingsBackup, passwords: com.purebrowser.password.PasswordStore.PreparedImport?): ApplyResult {
        val applied = mutableListOf<String>()
        val failed = mutableListOf<String>()
        var pendingFilterUpdates = 0
        var importedBookmarks = 0
        var importedHistory = 0
        var importedTabs: com.purebrowser.tabs.TabManager.StoredTabs? = null
        val settings = backup.settings

        // The result carries only the group id, because that is all the user can act on. The
        // exception is what a bug report needs, and without it a failed group is indistinguishable
        // from a write that silently did nothing.
        fun noteFailure(group: String, error: Throwable) {
            failed += group
            Log.w(TAG, "Settings import group failed: $group", error)
        }

        settings.browser?.let { browser ->
            runCatching {
                val repository = BrowserPreferencesRepository(appContext)
                val explicitClearScope = browser.clearOnExit != null || browser.clearScope != null
                repository.update({ currentPreferences ->
                    var next = currentPreferences
                    browser.theme?.let { next = next.copy(theme = ThemeMode.valueOf(it)) }
                    browser.bottomAddressBar?.let { next = next.copy(bottomAddressBar = it) }
                    browser.fixedTopBar?.let { next = next.copy(fixedTopBar = it) }
                    browser.swipeTabs?.let { next = next.copy(swipeTabs = it) }
                    browser.pullToRefresh?.let { next = next.copy(pullToRefresh = it) }
                    browser.dohCustomUrl?.let { next = next.copy(secureDns = next.secureDns.copy(customUrl = it)) }
                    browser.dohCustomBootstrap?.let { next = next.copy(secureDns = next.secureDns.copy(customBootstrap = it)) }
                    browser.dohScope?.let { next = next.copy(secureDns = next.secureDns.copy(scope = com.purebrowser.network.SecureDnsScope.valueOf(it))) }
                    browser.dohDomains?.let { next = next.copy(secureDns = next.secureDns.copy(domains = it)) }
                    browser.dohEnabled?.let { next = next.copy(secureDns = next.secureDns.copy(enabled = it)) }
                    browser.dohProvider?.let { next = next.copy(secureDns = next.secureDns.copy(provider = com.purebrowser.network.SecureDnsProvider.valueOf(it))) }
                    browser.autoCheckUpdates?.let { next = next.copy(autoCheckUpdates = it) }
                    browser.incognitoEnabled?.let { next = next.copy(incognitoEnabled = it) }
                    browser.bookmarkSuggestionsEnabled?.let { next = next.copy(bookmarkSuggestionsEnabled = it) }
                    browser.historySuggestionsEnabled?.let { next = next.copy(historySuggestionsEnabled = it) }
                    browser.searchSuggestionsEnabled?.let { next = next.copy(searchSuggestionsEnabled = it) }
                    browser.privateSearchSuggestionsEnabled?.let { next = next.copy(privateSearchSuggestionsEnabled = it) }
                    browser.clearOnExit?.let { enabled ->
                        // Before scopes existed an enabled exit switch always cleared websites and all history.
                        val legacyScope = if (enabled && browser.clearScope == null) com.purebrowser.privacy.ClearDataRequest() else next.clearScope
                        next = next.copy(clearOnExit = enabled, clearScope = legacyScope)
                    }
                    browser.clearScope?.let { next = next.copy(clearScope = it) }
                    browser.crashAndStatsEnabled?.let { next = next.copy(crashAndStatsEnabled = it) }
                    browser.blockThirdPartyCookies?.let { next = next.copy(blockThirdPartyCookies = it) }
                    browser.browserFullscreenEnabled?.let { next = next.copy(browserFullscreenEnabled = it) }
                    browser.video?.let { video ->
                        val current = next.video
                        next = next.copy(video = current.copy(
                            backgroundPlayback = video.backgroundPlayback ?: current.backgroundPlayback,
                            enhancedControls = video.enhancedControls ?: current.enhancedControls,
                            verticalGestures = video.verticalGestures ?: current.verticalGestures,
                            horizontalSeek = video.horizontalSeek ?: current.horizontalSeek,
                            holdToBoost = video.holdToBoost ?: current.holdToBoost,
                            boostRate = video.boostRate ?: current.boostRate,
                            preferredSpeed = video.preferredSpeed ?: current.preferredSpeed,
                        ))
                    }
                    next
                }, confirmed = true, clearDamagedScope = explicitClearScope)
            }.onSuccess { applied += "browser" }.onFailure { noteFailure("browser", it) }
        }

        settings.home?.let { home ->
            runCatching {
                val repository = HomeRepository(appContext)
                repository.importSettings(
                    home.mode?.let(HomepageMode::valueOf), home.fixedUrl, home.restoreLastSession,
                )
            }.onSuccess { applied += "home" }.onFailure { noteFailure("home", it) }
        }

        settings.search?.let { search ->
            runCatching {
                val manager = SearchEngineManager(appContext)
                manager.importSettings(
                    search.customEngines?.map { it.toEngine() }, search.currentEngineId,
                    search.customImageEngines?.map { it.toEngine() }, search.currentImageEngineId,
                )
            }.onSuccess { applied += "search" }.onFailure { noteFailure("search", it) }
        }

        settings.downloads?.let { downloads ->
            runCatching {
                val repository = DownloadSettingsRepository(appContext)
                repository.importSettings(
                    downloads.threadCount, downloads.unmeteredOnly,
                    downloads.directoryModeHint == DownloadDestinationMode.SYSTEM_DOWNLOADS.name,
                    downloads.maxConcurrentDownloads, downloads.speedLimitKib,
                    externalMode = downloads.externalMode,
                    externalPackageName = downloads.externalPackageName,
                    externalActivityName = downloads.externalActivityName,
                    externalAppLabel = downloads.externalAppLabel,
                    externalProtocol = downloads.externalProtocol,
                    externalSkipConfirm = downloads.externalSkipConfirm,
                    externalPassHeaders = downloads.externalPassHeaders,
                    externalPassCookies = downloads.externalPassCookies,
                )
            }.onSuccess { applied += "downloads" }.onFailure { noteFailure("downloads", it) }
        }

        settings.filtering?.let { filtering ->
            runCatching {
                // List and switches share a single confirmed preference-file edit.
                val known = FilterSubscriptions.BUILT_INS.map { it.id }.toSet()
                val builtInStates = filtering.builtIns.orEmpty()
                    .filter { it.id in known }.associate { it.id to it.enabled }
                // Null (absent in the file) keeps the current custom subscriptions;
                // only an explicit list replaces or clears them.
                val customs = filtering.customSubscriptions
                    ?.map { Triple(it.name, it.url, it.enabled) }
                val outcome = filterSubscriptions.importConfiguration(
                    builtInStates, customs, filtering.enabled, filtering.autoUpdate,
                    // Absent in the file means an older export: keep what is here rather than
                    // clearing rules this device wrote and the file never knew about.
                    userRules = filtering.userRules,
                    payloads = backup.migration?.filterPayloads,
                )
                require(outcome.ok) { "Unable to import filter configuration" }
                pendingFilterUpdates = outcome.pendingUpdates
            }.onSuccess {
                applied += "filtering"
                // A scheduler failure cannot turn a committed configuration into a
                // reported write failure. Missing payloads stay visible for manual retry.
                if (pendingFilterUpdates > 0) runCatching { onPendingFilterUpdates() }
            }.onFailure { noteFailure("filtering", it) }
        }

        settings.sites?.takeIf { !sites.needsRepair.value }?.let { siteList ->
            runCatching {
                val transforms = siteList.associate { site ->
                    val p = site.preferences
                    site.origin to { current: SiteSettings ->
                        current.copy(
                            filtering = p.filtering ?: current.filtering,
                            javaScript = p.javaScript ?: current.javaScript,
                            images = p.images ?: current.images,
                            thirdPartyCookies = p.thirdPartyCookies ?: current.thirdPartyCookies,
                            desktop = p.desktop ?: current.desktop,
                            textZoom = p.textZoom ?: current.textZoom,
                            webDarkening = p.webDarkening ?: current.webDarkening,
                            desktopWidth = p.desktopWidth ?: current.desktopWidth,
                            enhancedPlayback = when (val enhanced = p.enhancedPlayback) {
                                is BackupOptional.Present -> enhanced.value
                                BackupOptional.Absent -> current.enhancedPlayback
                            },
                            videoMirror = when (val mirror = p.videoMirror) {
                                is BackupOptional.Present -> mirror.value
                                BackupOptional.Absent -> current.videoMirror
                            },
                            videoFit = when (val fit = p.videoFit) {
                                is BackupOptional.Present -> fit.value
                                    ?.takeIf { name -> VideoFit.entries.any { it.name == name } }
                                    ?.let(VideoFit::valueOf)
                                BackupOptional.Absent -> current.videoFit
                            },
                            userAgent = when (val agent = p.userAgent) {
                                is BackupOptional.Present -> agent.value
                                BackupOptional.Absent -> current.userAgent
                            },
                        )
                    }
                }
                sites.applyImported(transforms)
            }.onSuccess { applied += "sites" }.onFailure { noteFailure("sites", it) }
        } ?: settings.sites?.let { noteFailure("sites", IllegalStateException("Site settings need repair")) }

        settings.bookmarks?.let { library ->
            runCatching {
                // A merge, never a replace: bookmarks the device already has keep their
                // identity and title, and nothing the file omits is deleted.
                importedBookmarks = bookmarks.importBookmarks(
                    library.entries.map { ImportedBookmark(it.title, it.url, it.folderPath) },
                    // Legacy backups identify a folder by path alone, even when listed twice.
                    library.folders.distinct(),
                )
            }.onSuccess { applied += "bookmarks" }.onFailure { noteFailure("bookmarks", it) }
        }

        settings.history?.let { entries ->
            runCatching {
                // Same merge rule: existing URLs keep the later visit and the larger count.
                importedHistory = history.importHistory(
                    entries.map { ImportedHistory(it.title, it.url, it.visitTime, it.visitCount) },
                )
            }.onSuccess { applied += "history" }.onFailure { noteFailure("history", it) }
        }

        // A format-4 backup containing only the password group has no migration container.
        // The password group must still apply on its own instead of being reported unmigrated.
        if (passwords != null && "passwords" !in backup.missingGroups) {
            try {
                (appContext as com.purebrowser.App).passwords.applyImport(passwords)
                applied += "passwords"
            } catch (error: Exception) { noteFailure("passwords", error) }
        }
        var skippedLanguage = false
        backup.migration?.let { data ->
            val app = appContext as com.purebrowser.App
            val missing = backup.missingGroups.toSet()
            suspend fun restore(group: String, action: suspend () -> Unit) {
                if (group in missing) return
                try { action(); applied += group }
                catch (error: Exception) { noteFailure(group, error) }
            }
            restore("library") {
                com.purebrowser.cloud.CloudSyncCoordinator.saveMutex.withLock {
                    LibraryBackup.restore(appContext, data.library)
                }
            }
            restore("shortcuts") { HomeRepository(appContext).importShortcuts(data.shortcuts) }
            restore("scripts") { app.userScripts.importScripts(data.scripts) }
            restore("preferences") {
                BrowserMigrationCodec.restorePreferences(appContext, data,
                    hasTelemetryChoice = settings.browser?.crashAndStatsEnabled != null && "browser" in applied)
            }
            restore("tabs") { importedTabs = BrowserMigrationCodec.restoreTabs(appContext, data) }
            restore("downloadRecords") { app.downloadHandler.importRecords(data.downloads) }
            if ("language" !in missing) {
                try {
                    if (BrowserMigrationCodec.restoreLanguage(appContext, data)) applied += "language"
                    else skippedLanguage = true
                } catch (error: Exception) { noteFailure("language", error) }
            }
        }
        val skipped = if (skippedLanguage) setOf("language") else emptySet()
        return ApplyResult(applied, failed, pendingFilterUpdates, importedBookmarks, importedHistory,
            unmigrated = importGroups(backup, passwords != null || backup.passwords != null) - applied.toSet() - skipped,
            displayApplied = displayGroups(applied, backup), displayFailed = displayGroups(failed, backup),
            importedTabs = if ("tabs" in applied) importedTabs else null,
            skippedLanguage = skippedLanguage)
    }
}

/** The search halves the file actually carries, as named by [SettingsBackup.ALL_GROUPS]. */
private fun searchHalves(backup: SettingsBackup): List<String> {
    val search = backup.settings.search ?: return emptyList()
    return buildList {
        if (search.currentEngineId != null || search.customEngines != null) add("webSearch")
        if (search.currentImageEngineId != null || search.customImageEngines != null) add("imageSearch")
    }
}

/**
 * Expands the combined `search` write unit into the halves present in the file for display;
 * outputs that do not carry search stay untouched. A search group with neither half present
 * carries nothing restorable and contributes no displayed unit.
 */
private fun displayGroups(groups: List<String>, backup: SettingsBackup): List<String> {
    if ("search" !in groups) return groups
    val halves = searchHalves(backup)
    val expanded = groups.flatMap { group -> if (group == "search") halves else listOf(group) }.toSet()
    // Shared group order, exactly like the backup details and restore preview lists.
    return SettingsBackup.ALL_GROUPS.filter { it in expanded } + expanded.filter { it !in SettingsBackup.ALL_GROUPS }
}

/**
 * Drop the named migration groups without running validation on the remaining data: a second
 * readable-but-invalid group must still reach the next fallback round. The empty defaults come
 * from the regular partial decoder, which never materialises a missing group.
 */
private fun withoutMigrationGroups(data: BrowserMigration, missing: Set<String>): BrowserMigration {
    val empty = BrowserMigrationCodec.decode(JSONObject(), SettingsBackup.ALL_GROUPS.toSet())
    return BrowserMigration(
        library = if ("library" in missing) empty.library else data.library,
        shortcuts = if ("shortcuts" in missing) empty.shortcuts else data.shortcuts,
        scripts = if ("scripts" in missing) empty.scripts else data.scripts,
        reader = if ("preferences" in missing) empty.reader else data.reader,
        translation = if ("preferences" in missing) empty.translation else data.translation,
        tabs = if ("tabs" in missing) empty.tabs else data.tabs,
        downloads = if ("downloadRecords" in missing) empty.downloads else data.downloads,
        hints = if ("preferences" in missing) empty.hints else data.hints,
        language = if ("language" in missing) empty.language else data.language,
        filterPayloads = if ("filtering" in missing) empty.filterPayloads else data.filterPayloads,
        speechRate = if ("preferences" in missing) empty.speechRate else data.speechRate,
    )
}

internal fun BackupCustomEngine.toEngine() = SearchEngine(
    id = id, name = name, searchUrlTemplate = template, suggestUrl = suggestUrlTemplate, isCustom = true,
)
