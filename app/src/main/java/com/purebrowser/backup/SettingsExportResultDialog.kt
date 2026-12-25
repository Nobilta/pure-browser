package com.purebrowser.backup

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.purebrowser.R
import com.purebrowser.ui.components.BrowserTextButton
import com.purebrowser.ui.settings.BackupGroupNames
import com.purebrowser.ui.shell.BrowserAlertDialog

/** The groups present in an export, in the shared display order. */
internal fun presentGroups(missingGroups: List<String>): List<String> =
    SettingsBackup.ALL_GROUPS.filter { it !in missingGroups }

/**
 * The ordinary export result, shared with the migration bridge's manual save.
 * - Full selection with no failures shows the standard summary and a Details toggle.
 * - Selective export with no failures shows success and the backed-up group list directly,
 *   without reporting intentionally unselected groups as failures.
 * - Any failed selected group shows partial backup with failed groups before backed-up groups.
 */
@Composable
internal fun SettingsExportResultDialog(notice: ExportNotice, onViewFile: () -> Unit, onDismiss: () -> Unit) {
    val partialFailure = notice.hasFailures
    val complete = !partialFailure && notice.missingGroups.isEmpty()
    val written = notice.writtenGroups
    var details by remember(notice) { mutableStateOf(false) }
    if (details) {
        BrowserAlertDialog(
            onDismissRequest = { details = false },
            title = { Text(stringResource(R.string.backup_details)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    BackupGroupNames(R.string.backup_backed_up, written)
                }
            },
            confirmButton = { BrowserTextButton(onClick = onDismiss) { Text(stringResource(R.string.backup_done)) } },
            dismissButton = { BrowserTextButton(onClick = onViewFile) { Text(stringResource(R.string.backup_view_file)) } },
        )
    } else {
        BrowserAlertDialog(
            onDismissRequest = onDismiss,
            title = {
                Text(stringResource(if (partialFailure) R.string.backup_partial_title else R.string.settings_exported))
            },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    when {
                        partialFailure -> {
                            BackupGroupNames(R.string.backup_not_backed_up, notice.failedGroups)
                            BackupGroupNames(R.string.backup_backed_up, written)
                        }
                        complete -> Text(stringResource(R.string.migration_contents))
                        else -> BackupGroupNames(R.string.backup_backed_up, written)
                    }
                }
            },
            confirmButton = {
                BrowserTextButton(onClick = onDismiss) { Text(stringResource(R.string.backup_done)) }
            },
            dismissButton = {
                Row {
                    BrowserTextButton(onClick = onViewFile) { Text(stringResource(R.string.backup_view_file)) }
                    if (complete) BrowserTextButton(onClick = { details = true }) {
                        Text(stringResource(R.string.backup_show_details))
                    }
                }
            },
        )
    }
}
