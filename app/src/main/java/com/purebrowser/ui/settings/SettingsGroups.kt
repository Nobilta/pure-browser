package com.purebrowser.ui.settings

import com.purebrowser.R

/**
 * One spelling of the settings-group ids shared by import preview, import results and export
 * warnings. Unknown ids return null so a newer file can still be displayed verbatim.
 */
internal fun settingsGroupTitle(id: String): Int? = when (id) {
    "passwords" -> R.string.password_manager
    "browser" -> R.string.settings_group_browser
    "home" -> R.string.settings_group_home
    "webSearch" -> R.string.search_engine_web
    "imageSearch" -> R.string.context_search_image
    "search" -> R.string.settings_group_search
    "downloads" -> R.string.settings_group_downloads
    "filtering" -> R.string.settings_group_filtering
    "sites" -> R.string.settings_group_sites
    "bookmarks" -> R.string.settings_group_bookmarks
    "history" -> R.string.settings_group_history
    "library" -> R.string.migration_group_library
    "shortcuts" -> R.string.migration_group_shortcuts
    "scripts" -> R.string.migration_group_scripts
    "preferences" -> R.string.migration_group_preferences
    "tabs" -> R.string.migration_group_tabs
    "downloadRecords" -> R.string.migration_group_download_records
    "language" -> R.string.migration_group_language
    else -> null
}
