package com.purebrowser.ui.settings

import com.purebrowser.ui.components.BrowserTextButton
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.ui.shell.BrowserAlertDialog
import com.purebrowser.backup.ImportPreview
import com.purebrowser.backup.ImportPreviewText
import com.purebrowser.backup.SettingsBackupCodec
import com.purebrowser.backup.SettingsBackup

/**
 * Import confirmation. Shows what the file would change before anything is written;
 * "应用设置" is the product's own confirmation, so no further prompt follows.
 */
@Composable
fun ImportPreviewDialog(
    backup: SettingsBackup,
    summary: ImportPreview,
    onApply: () -> Unit,
    onCancel: () -> Unit,
) {
    var showScripts by rememberSaveable(backup) { mutableStateOf(false) }
    BrowserAlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.settings_import)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                if (backup.migration != null) Text(stringResource(R.string.migration_replace_notice),
                    style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 8.dp))
                if (backup.appVersion.isNotEmpty()) {
                    Note(stringResource(R.string.settings_import_source_version,
                        ImportPreviewText.limit(backup.appVersion, SettingsBackupCodec.MAX_APP_VERSION_CHARS)))
                }
                if (backup.exportedAt.isNotEmpty()) {
                    Note(stringResource(R.string.settings_import_exported_at,
                        ImportPreviewText.limit(backup.exportedAt, SettingsBackupCodec.MAX_EXPORTED_AT_CHARS)))
                }
                if (backup.missingGroups.isNotEmpty()) {
                    BackupGroupNames(R.string.backup_not_restored, backup.missingGroups)
                    BackupGroupNames(R.string.backup_will_restore,
                        SettingsBackup.ALL_GROUPS.filter { it !in backup.missingGroups })
                    Note(stringResource(R.string.backup_missing_restore_note))
                }
                if (backup.migration == null) Note(stringResource(R.string.settings_import_groups, groupLabels(summary)))
                summary.incognitoSwitch?.let { target ->
                    Note(
                        stringResource(
                            if (target) R.string.settings_import_incognito_on_note
                            else R.string.settings_import_incognito_off_note,
                        ),
                    )
                }
                if (backup.migration == null) {
                    summary.engineReplaces?.let { (new, old) ->
                        Note(stringResource(R.string.settings_import_engines_note, new, old))
                    }
                    summary.subscriptionReplaces?.let { (new, old) ->
                        Note(stringResource(R.string.settings_import_subscriptions_note, new, old))
                    }
                    summary.ruleReplaces?.let { (new, old) ->
                        Note(stringResource(R.string.settings_import_rules_note, new, old))
                    }
                    summary.siteReplaces?.let { (new, old) ->
                        Note(stringResource(R.string.settings_import_sites_note, new, old))
                    }
                    summary.bookmarksMerge?.let { (incoming, here) ->
                        Note(stringResource(R.string.settings_import_bookmarks_note, incoming, here))
                    }
                    summary.historyMerge?.let { (incoming, here) ->
                        Note(stringResource(R.string.settings_import_history_note, incoming, here))
                    }
                }
                if (summary.unknownBuiltInIds.isNotEmpty()) {
                    Note(stringResource(R.string.settings_import_unknown_builtins_note,
                        ImportPreviewText.unknownIds(summary.unknownBuiltInIds)))
                }
                if (summary.directoryHintCustom) {
                    Note(stringResource(R.string.settings_import_directory_note))
                }
                if (summary.languageUnsupported) {
                    Note(stringResource(R.string.settings_import_language_unsupported))
                }
                if (summary.siteStoreUnreadable) {
                    Note(stringResource(R.string.settings_import_site_store_unreadable_note))
                }
                backup.passwords?.let { Note(pluralStringResource(R.plurals.password_import_count, it.entries.size, it.entries.size)) }
                if (backup.passwords == null) Note(stringResource(R.string.password_import_legacy))
                if (backup.migration != null) {
                    // The full-coverage sentence names passwords/API keys. A partial file's real
                    // groups are already listed above; do not contradict its missing password group.
                    if (backup.missingGroups.isEmpty()) {
                        if (backup.passwords != null) {
                            Text(stringResource(R.string.migration_contents), style = MaterialTheme.typography.bodySmall)
                        }
                        // Schema 2 was complete without the password group.
                        val groups = if (backup.passwords == null) SettingsBackup.ALL_GROUPS - "passwords"
                            else SettingsBackup.ALL_GROUPS
                        BackupGroupNames(R.string.backup_will_restore, groups)
                    }
                    if (backup.migration.scripts.isNotEmpty()) {
                        val count = backup.migration.scripts.size
                        Text(pluralStringResource(R.plurals.migration_scripts_notice, count, count),
                            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 8.dp))
                        BrowserTextButton(onClick = { showScripts = !showScripts }) {
                            Text(stringResource(if (showScripts) R.string.migration_hide_scripts else R.string.migration_show_scripts))
                        }
                        if (showScripts) backup.migration.scripts.forEach { Text(ImportPreviewText.limit(it.metadata.name), style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        },
        confirmButton = {
            val replacesExisting = listOfNotNull(summary.engineReplaces, summary.subscriptionReplaces,
                summary.ruleReplaces, summary.siteReplaces).any { (_, old) -> old > 0 }
            BrowserTextButton(onClick = onApply, destructive = backup.migration != null || replacesExisting) {
                Text(stringResource(if (backup.migration != null) R.string.migration_replace_action else R.string.settings_import_apply))
            }
        },
        dismissButton = {
            BrowserTextButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
private fun Note(text: String) {
    Text(
        text = ImportPreviewText.limit(text),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
    )
}

@Composable
private fun groupLabels(summary: ImportPreview): String {
    val resources = com.purebrowser.ui.shell.localizedResources()
    return summary.groups.joinToString(", ") { id ->
        settingsGroupTitle(id)?.let(resources::getString) ?: id
    }
}
