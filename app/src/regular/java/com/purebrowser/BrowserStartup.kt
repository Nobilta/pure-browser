package com.purebrowser

import com.purebrowser.tabs.TabManager

internal fun MainActivity.redirectBrowserLaunch(): Boolean = false

internal suspend fun MainActivity.restoreBrowserTabs(tabs: TabManager, prefsName: String, restore: Boolean) {
    tabs.restoreMetadata(this, prefsName, restore = restore)
}
