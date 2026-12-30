package com.purebrowser.backup

/** Version 1 imports merge libraries; version 2 is a complete portable browser migration. */
data class SettingsBackup(
    val format: String,
    val schemaVersion: Int,
    val appVersion: String,
    val exportedAt: String,
    val settings: BackupSettings,
    val migration: BrowserMigration? = null,
    val passwords: com.purebrowser.password.PasswordData? = null,
    /**
     * Groups deliberately left out of a partial backup (schema [PARTIAL_VERSION]). The ids are
     * authenticated with the rest of the file; the remaining [ALL_GROUPS] are exactly the groups
     * the file carries.
     */
    val missingGroups: List<String> = emptyList(),
) {
    companion object {
        const val FORMAT_ID = "pure-browser-settings"
        const val SCHEMA_VERSION = 1
        const val MIGRATION_VERSION = 2
        const val PASSWORD_VERSION = 3
        /** A migration that explicitly names unreadable groups instead of requiring all of them. */
        const val PARTIAL_VERSION = 4

        /**
         * The units a complete migration can independently back up and restore, in the order
         * shared by export precheck, export results and import preview. `webSearch` and
         * `imageSearch` are the two halves of the search group; the stable ids match the existing
         * skipped-group names shown by [com.purebrowser.ui.settings.settingsGroupTitle].
         */
        val ALL_GROUPS: List<String> = listOf(
            "passwords", "browser", "home", "webSearch", "imageSearch", "downloads", "filtering",
            "sites", "library", "shortcuts", "scripts", "preferences", "tabs", "downloadRecords",
            "language",
        )
    }
}

data class BackupSettings(
    val browser: BackupBrowser? = null,
    val home: BackupHome? = null,
    val search: BackupSearch? = null,
    val downloads: BackupDownloads? = null,
    val filtering: BackupFiltering? = null,
    /** Null = keep current sites; an empty list clears only migratable site preferences. */
    val sites: List<BackupSite>? = null,
    /** Null = leave the target's bookmarks alone; a list merges by URL. */
    val bookmarks: BackupBookmarks? = null,
    /** Null = leave the target's history alone; a list merges by URL. */
    val history: List<BackupHistoryEntry>? = null,
)

/** Folder paths are listed separately so empty folders survive a round trip. */
data class BackupBookmarks(
    val folders: List<List<String>> = emptyList(),
    val entries: List<BackupBookmark> = emptyList(),
)

data class BackupBookmark(
    val title: String,
    val url: String,
    val folderPath: List<String> = emptyList(),
)

data class BackupHistoryEntry(
    val title: String,
    val url: String,
    val visitTime: Long,
    val visitCount: Int,
)

data class BackupBrowser(
    val theme: String? = null,
    val bottomAddressBar: Boolean? = null,
    val fixedTopBar: Boolean? = null,
    val swipeTabs: Boolean? = null,
    val pullToRefresh: Boolean? = null,
    val autoCheckUpdates: Boolean? = null,
    val incognitoEnabled: Boolean? = null,
    val bookmarkSuggestionsEnabled: Boolean? = null,
    val historySuggestionsEnabled: Boolean? = null,
    val searchSuggestionsEnabled: Boolean? = null,
    val privateSearchSuggestionsEnabled: Boolean? = null,
    val clearOnExit: Boolean? = null,
    val clearScope: com.purebrowser.privacy.ClearDataRequest? = null,
    val crashAndStatsEnabled: Boolean? = null,
    val blockThirdPartyCookies: Boolean? = null,
    val browserFullscreenEnabled: Boolean? = null,
    val video: BackupVideo? = null,
    val dohEnabled: Boolean? = null,
    val dohProvider: String? = null,
    val dohCustomUrl: String? = null,
    val dohCustomBootstrap: String? = null,
    val dohScope: String? = null,
    val dohDomains: String? = null,
)

data class BackupVideo(
    val backgroundPlayback: Boolean? = null,
    val enhancedControls: Boolean? = null,
    val verticalGestures: Boolean? = null,
    val horizontalSeek: Boolean? = null,
    val holdToBoost: Boolean? = null,
    val boostRate: Float? = null,
    val preferredSpeed: Float? = null,
)

data class BackupHome(
    val mode: String? = null,
    val fixedUrl: String? = null,
    val restoreLastSession: Boolean? = null,
)

data class BackupSearch(
    val currentEngineId: String? = null,
    /** Null = keep current custom engines; a list (even empty) replaces them all. */
    val customEngines: List<BackupCustomEngine>? = null,
    val currentImageEngineId: String? = null,
    val customImageEngines: List<BackupCustomEngine>? = null,
)

data class BackupCustomEngine(
    val id: String,
    val name: String,
    val template: String,
    val suggestUrlTemplate: String? = null,
)

data class BackupDownloads(
    val threadCount: Int? = null,
    val unmeteredOnly: Boolean? = null,
    /** "SYSTEM_DOWNLOADS" or "CUSTOM_DIRECTORY"; a display hint, never an URI. */
    val directoryModeHint: String? = null,
    val maxConcurrentDownloads: Int? = null,
    val speedLimitKib: Int? = null,
    val externalMode: String? = null,
    val externalPackageName: String? = null,
    val externalActivityName: String? = null,
    val externalAppLabel: String? = null,
    val externalProtocol: String? = null,
    val externalSkipConfirm: Boolean? = null,
    val externalPassHeaders: Boolean? = null,
    val externalPassCookies: Boolean? = null,
)

data class BackupFiltering(
    val enabled: Boolean? = null,
    val autoUpdate: Boolean? = null,
    val builtIns: List<BackupBuiltInSubscription>? = null,
    /** Null = keep current custom subscriptions; a list replaces them all. */
    val customSubscriptions: List<BackupCustomSubscription>? = null,
    /** Null = keep the rules written on this device; a list replaces them all. */
    val userRules: List<String>? = null,
)

data class BackupBuiltInSubscription(val id: String, val enabled: Boolean)

data class BackupCustomSubscription(val name: String, val url: String, val enabled: Boolean)

data class BackupSite(val origin: String, val preferences: BackupSitePreferences)

/**
 * Tri-state wrapper for a nullable site preference: [Absent] keeps the current value,
 * [Present] with a null value restores the "follow the browser default" state, and
 * [Present] with a value overrides it. A plain `T?` cannot tell "not in the file"
 * apart from "explicitly null in the file", and the difference is user-visible.
 */
sealed interface BackupOptional<out T> {
    data object Absent : BackupOptional<Nothing>
    data class Present<T>(val value: T) : BackupOptional<T>
}

/**
 * The migratable subset of [com.purebrowser.site.SiteSettings]. Permission decisions
 * (camera, microphone, location, protected media, external apps) are intentionally
 * absent and can neither be exported nor imported.
 */
data class BackupSitePreferences(
    val filtering: Boolean? = null,
    val javaScript: Boolean? = null,
    val images: Boolean? = null,
    val thirdPartyCookies: Boolean? = null,
    val desktop: Boolean? = null,
    val textZoom: Int? = null,
    val webDarkening: Boolean? = null,
    val desktopWidth: Int? = null,
    /** Null means "inherit the browser default" and is itself a migratable choice. */
    val enhancedPlayback: BackupOptional<Boolean?> = BackupOptional.Absent,
    /** Same tri-state: an unset picture shape is a choice the file may carry back. */
    val videoMirror: BackupOptional<Boolean?> = BackupOptional.Absent,
    val videoFit: BackupOptional<String?> = BackupOptional.Absent,
    /** Same tri-state: an absent key keeps the device's value, null clears the override. */
    val userAgent: BackupOptional<String?> = BackupOptional.Absent,
)

/** Anything wrong with a backup file; shown to the user without stack traces. */
class SettingsBackupException(message: String, val groups: List<String> = emptyList(), cause: Throwable? = null) :
    Exception(message, cause)

internal inline fun <T> readBackupGroup(group: String, read: () -> T): T = try {
    read()
} catch (cancelled: kotlinx.coroutines.CancellationException) {
    throw cancelled
} catch (error: Exception) {
    throw SettingsBackupException("Unable to read $group", listOf(group), error)
}
