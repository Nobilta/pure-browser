package com.purebrowser.ui.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.purebrowser.R

/** Categories are for display only. Selection and file contents always use the original group IDs. */
internal class BackupCategory(val title: Int, val ids: List<String>, val note: Int? = null)

internal val backupCategories = listOf(
    BackupCategory(R.string.backup_library, listOf("library")),
    BackupCategory(R.string.backup_tabs, listOf("tabs")),
    BackupCategory(R.string.package_migration_group_passwords, listOf("passwords")),
    BackupCategory(R.string.backup_home, listOf("home", "shortcuts")),
    BackupCategory(R.string.package_migration_group_browser,
        listOf("browser", "language", "webSearch", "imageSearch", "downloads", "sites")),
    BackupCategory(R.string.ui_ad_filtering, listOf("filtering")),
    BackupCategory(R.string.package_migration_group_scripts, listOf("scripts")),
    BackupCategory(R.string.backup_translation_reading, listOf("preferences"), R.string.backup_translation_keys),
    BackupCategory(R.string.migration_group_download_records, listOf("downloadRecords"), R.string.backup_without_files),
)

internal fun backupItemTitle(id: String): Int = when (id) {
    "downloads" -> R.string.ui_download_settings
    "sites" -> R.string.package_migration_group_sites
    else -> requireNotNull(settingsGroupTitle(id))
}

/** A partial category must name only the actual members of this result section. */
internal fun backupGroupTitles(groups: Collection<String>): List<Int> = backupCategories.flatMap { category ->
    if (groups.containsAll(category.ids)) listOf(category.title)
    else category.ids.filter { it in groups }.map(::backupItemTitle)
}

@Composable
internal fun BackupGroupNames(titleRes: Int, groups: Collection<String>) {
    val titles = backupGroupTitles(groups)
    if (titles.isEmpty()) return
    Text(
        stringResource(titleRes),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
    )
    titles.forEach { title ->
        Text(stringResource(title), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 2.dp))
    }
}
