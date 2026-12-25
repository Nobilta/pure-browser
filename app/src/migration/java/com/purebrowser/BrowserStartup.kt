package com.purebrowser

import android.content.Intent
import com.purebrowser.migration.PackageMigration
import com.purebrowser.migration.PackageMigrationActivity
import com.purebrowser.tabs.TabManager

internal fun MainActivity.redirectBrowserLaunch(): Boolean {
    if (intent.action == Intent.ACTION_MAIN && PackageMigration.shouldReceiveOnLaunch(this)) {
        startActivity(Intent(this, PackageMigrationActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
        return true
    }
    PackageMigration.markBrowserUsed(this)
    return false
}

internal suspend fun MainActivity.restoreBrowserTabs(tabs: TabManager, prefsName: String, restore: Boolean) {
    val prefs = PackageMigration.preferences(this)
    val migrated = prefs.getBoolean("restore_tabs", false)
    tabs.restoreMetadata(this, prefsName, restore = restore || migrated)
    if (migrated) prefs.edit().remove("restore_tabs").apply()
}
