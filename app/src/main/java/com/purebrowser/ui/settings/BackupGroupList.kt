package com.purebrowser.ui.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.purebrowser.backup.SettingsBackup
import com.purebrowser.ui.shell.localizedResources

/**
 * One name per line for the backup precheck, export result and restore preview. The order is the
 * shared [SettingsBackup.ALL_GROUPS] order; localized names are de-duplicated and an empty
 * section is not shown.
 */
@Composable
internal fun BackupGroupNames(titleRes: Int, groups: Collection<String>) {
    val resources = localizedResources()
    val names = SettingsBackup.ALL_GROUPS
        .filter { it in groups }
        .mapNotNull { settingsGroupTitle(it)?.let(resources::getString) }
        .distinct()
    if (names.isEmpty()) return
    Text(
        stringResource(titleRes),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
    )
    names.forEach { name ->
        Text(name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 2.dp))
    }
}
