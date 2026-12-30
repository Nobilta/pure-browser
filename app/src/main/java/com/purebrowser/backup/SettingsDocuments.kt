package com.purebrowser.backup

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.purebrowser.App
import com.purebrowser.R
import com.purebrowser.ui.components.BrowserGroupDivider
import com.purebrowser.ui.components.BrowserIconButton
import com.purebrowser.ui.components.BrowserTextButton
import com.purebrowser.ui.components.browserFocusRing
import com.purebrowser.ui.components.browserRowToggleable
import com.purebrowser.ui.settings.BackupGroupNames
import com.purebrowser.ui.settings.ImportPreviewDialog
import com.purebrowser.ui.settings.backupCategories
import com.purebrowser.ui.settings.backupItemTitle
import com.purebrowser.ui.settings.settingsGroupTitle
import com.purebrowser.ui.shell.BrowserAlertDialog
import kotlinx.coroutines.*

/** Owns the document pickers and their previews; application-scoped imports survive rotation. */
internal class SettingsDocuments(
    private val activity: ComponentActivity,
    private val scope: CoroutineScope,
    private val snapshotTabs: suspend () -> Bundle,
    private val message: (String) -> Unit,
    private val passwords: com.purebrowser.password.PasswordAccess,
    private val onExported: (suspend (ExportNotice) -> Unit)? = null,
) {
    private val app get() = activity.application as App
    private val feedback = SettingsExportFeedback(activity)
    private var candidate by mutableStateOf<Pair<SettingsBackup, ImportPreview>?>(null)
    private var selectingGroups by mutableStateOf(false)
    private var draftSelectedGroups by mutableStateOf<Set<String>>(emptySet())
    private var pendingSelectedGroups: List<String>? = null
    private var exportUri by mutableStateOf<Uri?>(null)
    private var precheck by mutableStateOf<ExportPrecheck?>(null)
    private var exportError by mutableStateOf(false)
    private var pendingExport: MigrationExport? = null
    private var encryptedInput by mutableStateOf<Uri?>(null)
    private var encryptedCloudFile by mutableStateOf<java.io.File?>(null)
    private var importJob: Job? = null
    private var exportJob: Job? = null
    private var writing = false
    private var unlockingExport by mutableStateOf(false)
    private var pendingUnlockUri: Uri? = null
    private var collectingUri: Uri? = null
    private val importRunning: Boolean get() = (activity.application as? App)?.importInProgress?.value == true
    private val busy get() = writing || unlockingExport || importJob?.isActive == true || exportJob?.isActive == true || importRunning
    internal val hasActiveExport: Boolean
        get() = selectingGroups || pendingSelectedGroups != null || unlockingExport || collectingUri != null || exportUri != null || precheck != null || writing || exportJob?.isActive == true

    private data class ExportPrecheck(val uri: Uri, val export: MigrationExport)

    init {
        activity.savedStateRegistry.consumeRestoredStateForKey(SELECTION_STATE_KEY)?.let { state ->
            val valid = SettingsBackup.ALL_GROUPS.toSet()
            if (state.getBoolean(KEY_SELECTING, false)) {
                selectingGroups = true
                draftSelectedGroups = state.getStringArray(KEY_DRAFT)?.filterTo(linkedSetOf()) { it in valid }.orEmpty()
            }
            val pending = state.getStringArray(KEY_PENDING)?.filter { it in valid }?.distinct()
            if (!pending.isNullOrEmpty()) {
                pendingSelectedGroups = pending
            }
        }
        activity.savedStateRegistry.registerSavedStateProvider(SELECTION_STATE_KEY) {
            Bundle().apply {
                if (selectingGroups) {
                    putBoolean(KEY_SELECTING, true)
                    putStringArray(KEY_DRAFT, SettingsBackup.ALL_GROUPS.filter { it in draftSelectedGroups }.toTypedArray())
                }
                pendingSelectedGroups?.takeIf { it.isNotEmpty() }?.let { pending ->
                    putStringArray(KEY_PENDING, pending.toTypedArray())
                }
            }
        }
        activity.lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) {
                cleanupUnwrittenExport()
                encryptedCloudFile?.delete()
                encryptedCloudFile = null
            }
        })
        (activity.application as? App)?.let { application ->
            activity.lifecycleScope.launch {
                application.importBusyNotices.collect {
                    message(activity.getString(R.string.ui_in_progress))
                }
            }
        }
    }

    private val create = activity.registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val selected = pendingSelectedGroups?.filterTo(linkedSetOf()) { it in SettingsBackup.ALL_GROUPS }
        pendingSelectedGroups = null
        if (uri == null) return@registerForActivityResult
        if (selected.isNullOrEmpty()) {
            // Never expand a lost or stale selection context into a full export.
            deleteExport(uri)
            return@registerForActivityResult
        }
        if ("passwords" in selected) {
            unlockingExport = true
            pendingUnlockUri = uri
            passwords.run(
                onCancel = {
                    val abandoned = pendingUnlockUri
                    pendingUnlockUri = null
                    unlockingExport = false
                    if (abandoned != null) deleteExport(abandoned)
                },
                allowUnreadable = true,
            ) {
                val activeUri = pendingUnlockUri
                pendingUnlockUri = null
                unlockingExport = false
                if (activeUri != null) beginExport(activeUri, selected)
            }
        } else {
            beginExport(uri, selected)
        }
    }
    private val open = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runJob(R.string.settings_import_invalid) {
            val encrypted = withContext(Dispatchers.IO) {
                requireNotNull(activity.contentResolver.openInputStream(uri)).use { EncryptedBackup.isEnvelope(it) }
            }
            if (encrypted) encryptedInput = uri
            else {
                val backup = withContext(Dispatchers.IO) {
                    SettingsBackupCodec.decode { requireNotNull(activity.contentResolver.openInputStream(uri)) }
                }
                require(backup.passwords == null) { "Password backups must be encrypted" }
                require(backup.schemaVersion != SettingsBackup.PARTIAL_VERSION) {
                    "Partial backups are only accepted in an authenticated encrypted envelope"
                }
                preview(backup)
            }
        }
    }

    private suspend fun preview(backup: SettingsBackup) {
        if (backup.migration != null && "downloadRecords" !in backup.missingGroups &&
            !withContext(Dispatchers.IO) { app.downloadHandler.canImportRecords() }) {
            message(activity.getString(R.string.migration_downloads_active))
            return
        }
        try {
            candidate = backup to withContext(Dispatchers.IO) { app.settingsTransfer.preview(backup) }
        } catch (error: SettingsBackupException) {
            if (error.groups.isEmpty()) throw error
            message(groupMessage(R.string.settings_import_invalid_groups, error.groups))
        }
    }

    private fun groupMessage(template: Int, groups: List<String>): String {
        val names = groups.joinToString { id -> settingsGroupTitle(id)?.let { activity.getString(it) } ?: id }
        return activity.getString(template, names)
    }

    private fun discardExport() {
        val uri = exportUri ?: return
        exportUri = null
        pendingExport = null
        if (!writing) deleteExport(uri)
    }

    private fun deleteExport(uri: Uri) {
        app.deleteDocumentAsync(uri)
    }

    /**
     * Removes any empty SAF document that has not entered [writeExport] yet when the Activity is
     * destroyed (e.g. configuration / dark-mode recreation). Never deletes an in-flight or completed
     * write, and never clears [pendingSelectedGroups] saved for an open system picker.
     */
    private fun cleanupUnwrittenExport() {
        exportJob?.cancel()
        exportJob = null
        val abandoned = linkedSetOf<Uri>()
        pendingUnlockUri?.let { abandoned += it }
        pendingUnlockUri = null
        unlockingExport = false
        collectingUri?.let { abandoned += it }
        collectingUri = null
        precheck?.let { abandoned += it.uri }
        precheck = null
        val uri = exportUri
        exportUri = null
        pendingExport = null
        if (!writing && uri != null) abandoned += uri
        abandoned.forEach(::deleteExport)
    }

    /** Collects first: an unreadable selected group must be shown before the user confirms a partial write. */
    private fun beginExport(uri: Uri, selectedGroups: Set<String>) {
        if (busy) { deleteExport(uri); return }
        collectingUri = uri
        exportJob = scope.launch {
            try {
                val (tabs, tabsUnavailable) = if ("tabs" in selectedGroups) {
                    try {
                        snapshotTabs() to false
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w("SettingsDocuments", "Tab snapshot failed for manual export", error)
                        Bundle() to true
                    }
                } else {
                    Bundle() to false
                }
                val version = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName.orEmpty()
                val export = withContext(Dispatchers.IO) {
                    app.settingsTransfer.collectMigration(
                        version, tabs, partial = true, selectedGroups = selectedGroups, tabsUnavailable = tabsUnavailable,
                    )
                }
                collectingUri = null
                when {
                    export.writtenGroups.isEmpty() -> { deleteExport(uri); exportError = true }
                    export.failedGroups.isEmpty() -> { pendingExport = export; exportUri = uri }
                    else -> precheck = ExportPrecheck(uri, export)
                }
            } catch (cancelled: CancellationException) {
                if (collectingUri == uri) {
                    collectingUri = null
                    deleteExport(uri)
                }
                throw cancelled
            } catch (error: Exception) {
                Log.w("SettingsDocuments", "Backup collection failed (" + error.javaClass.simpleName + ")")
                if (collectingUri == uri) {
                    collectingUri = null
                    deleteExport(uri)
                }
                exportError = true
            } finally {
                exportJob = null
            }
        }
    }

    private suspend fun writeExport(uri: Uri, password: CharArray, export: MigrationExport) = withContext(NonCancellable) {
        try {
            withContext(Dispatchers.IO) {
                requireNotNull(app.contentResolver.openOutputStream(uri, "wt")).use {
                    EncryptedBackup.encode(export, password, it)
                }
            }
        } catch (error: Exception) {
            deleteExport(uri)
            throw error
        }
    }

    private fun viewExport(uri: Uri) {
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/json")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { activity.startActivity(intent) }
        catch (_: ActivityNotFoundException) { message(activity.getString(R.string.settings_backup_failed)) }
        catch (_: SecurityException) { message(activity.getString(R.string.settings_backup_failed)) }
    }

    fun clearSensitiveState() {
        importJob?.cancel()
        selectingGroups = false
        draftSelectedGroups = emptySet()
        candidate = null
        cleanupUnwrittenExport()
        exportError = false
        encryptedInput = null
        encryptedCloudFile?.delete()
        encryptedCloudFile = null
        feedback.dismiss()
    }

    /** The export whose result may still be shown; clearing the window or a newer request drops it. */
    internal val currentExport: MigrationExport? get() = pendingExport
    internal fun isCurrentExport(export: MigrationExport?): Boolean = export != null && pendingExport === export

    fun exportFile() {
        if (!busy) {
            pendingSelectedGroups = null
            draftSelectedGroups = SettingsBackup.ALL_GROUPS.toSet()
            selectingGroups = true
        }
    }

    private fun launchCreateDocument(selected: Set<String>) {
        val ordered = SettingsBackup.ALL_GROUPS.filter { it in selected }
        if (ordered.isEmpty()) return
        selectingGroups = false
        unlockingExport = false
        draftSelectedGroups = emptySet()
        pendingSelectedGroups = ordered
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
        try {
            create.launch("PureBrowser-backup-$stamp.json")
        } catch (error: ActivityNotFoundException) {
            pendingSelectedGroups = null
            Log.w("SettingsDocuments", "Backup document picker unavailable", error)
            message(activity.getString(R.string.settings_backup_failed))
        }
    }

    internal fun canImportCloudSnapshot(): Boolean {
        val otherDialogOpen = candidate != null || encryptedInput != null || exportUri != null ||
            selectingGroups || precheck != null || encryptedCloudFile != null
        return !busy && !otherDialogOpen
    }

    /** Opens a cloud-downloaded snapshot in the private cache with the exact local encrypted import preview flow. */
    fun importFromCloudSnapshot(file: java.io.File): Boolean {
        if (!canImportCloudSnapshot() || !file.isFile) {
            file.delete()
            return false
        }
        encryptedCloudFile = file
        return true
    }

    fun importFile() {
        if (!busy) {
            try {
                open.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
            } catch (error: ActivityNotFoundException) {
                Log.w("SettingsDocuments", "Import document picker unavailable", error)
                message(activity.getString(R.string.settings_import_invalid))
            }
        }
    }

    @Composable
    fun Dialogs() {
        if (selectingGroups) {
            BackupGroupSelectionDialog(
                selected = draftSelectedGroups,
                onSelectedChange = { draftSelectedGroups = it },
                onConfirm = { launchCreateDocument(draftSelectedGroups) },
                onDismiss = {
                    selectingGroups = false
                    draftSelectedGroups = emptySet()
                },
            )
        }
        exportUri?.let { uri ->
            com.purebrowser.ui.password.SecretDialog(activity.getString(R.string.password_backup_create), true,
                onDismiss = ::discardExport, message = activity.getString(R.string.password_backup_notice),
                failureText = R.string.settings_export_failed,
                onSubmit = { password ->
                    val export = pendingExport
                    writing = true
                    try {
                        requireNotNull(export) { "Missing prepared backup" }
                        writeExport(uri, password, export)
                        // The write finishes even after the window was cleared; only a still current
                        // request may report its result.
                        if (pendingExport === export) {
                            val notice = ExportNotice(uri, export.backup.missingGroups, export.failedGroups)
                            if (onExported == null) feedback.show(notice) else onExported.invoke(notice)
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        Log.w("SettingsDocuments", "Backup export failed (" + error.javaClass.simpleName + ")")
                        if (export != null && pendingExport === export) exportError = true
                    } finally {
                        writing = false
                        // A newer request may already own the prepared state; only this one clears it.
                        if (pendingExport === export) { exportUri = null; pendingExport = null }
                    }
                })
        }
        precheck?.let { pending ->
            BrowserAlertDialog(
                onDismissRequest = {
                    precheck = null
                    deleteExport(pending.uri)
                },
                title = { Text(stringResource(R.string.backup_precheck_title)) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text(stringResource(R.string.backup_partial_notice), style = MaterialTheme.typography.bodySmall)
                        BackupGroupNames(R.string.backup_cannot_save, pending.export.failedGroups)
                        BackupGroupNames(R.string.backup_can_save, pending.export.writtenGroups)
                    }
                },
                confirmButton = {
                    BrowserTextButton(onClick = {
                        precheck = null
                        pendingExport = pending.export
                        exportUri = pending.uri
                    }) { Text(stringResource(R.string.backup_partial_action)) }
                },
                dismissButton = {
                    BrowserTextButton(onClick = {
                        precheck = null
                        deleteExport(pending.uri)
                    }) { Text(stringResource(R.string.action_cancel)) }
                },
            )
        }
        if (exportError) BrowserAlertDialog(
            onDismissRequest = { exportError = false },
            title = { Text(stringResource(R.string.settings_backup_failed)) },
            text = { Text(stringResource(R.string.settings_backup_not_saved)) },
            confirmButton = { BrowserTextButton(onClick = { exportError = false }) { Text(stringResource(R.string.ui_ok)) } },
        )
        encryptedInput?.let { uri ->
            com.purebrowser.ui.password.SecretDialog(activity.getString(R.string.password_backup_open), false,
                failureText = R.string.settings_import_invalid,
                onDismiss = { encryptedInput = null }, onSubmit = { password ->
                    val backup = withContext(Dispatchers.IO) {
                        EncryptedBackup.decode({ requireNotNull(activity.contentResolver.openInputStream(uri)) }, password)
                    }
                    preview(backup)
                    encryptedInput = null
                })
        }
        encryptedCloudFile?.let { file ->
            com.purebrowser.ui.password.SecretDialog(activity.getString(R.string.password_backup_open), false,
                failureText = R.string.settings_import_invalid,
                onDismiss = {
                    if (encryptedCloudFile === file) encryptedCloudFile = null
                    file.delete()
                }, onSubmit = { password ->
                    val backup = withContext(Dispatchers.IO) {
                        EncryptedBackup.decode({ file.inputStream() }, password)
                    }
                    preview(backup)
                    encryptedCloudFile = null
                    file.delete()
                })
        }
        candidate?.let { (backup, summary) ->
            ImportPreviewDialog(backup, summary, onApply = { confirmImport(backup) }, onCancel = { candidate = null })
        }
        feedback.result?.let { notice ->
            SettingsExportResultDialog(notice, onViewFile = { viewExport(notice.output) }, onDismiss = feedback::dismiss)
        }
    }

    internal fun confirmImport(backup: SettingsBackup) {
        if (busy) {
            message(activity.getString(R.string.ui_in_progress))
            return
        }
        candidate = null
        val apply: suspend () -> Unit = applyBlock@{
            // Password unlock or window recreation can yield; re-check right before applying.
            if ((activity.application as? App)?.importInProgress?.value == true) {
                message(activity.getString(R.string.ui_in_progress))
                return@applyBlock
            }
            val prepared = backup.passwords?.let { app.passwords.prepareImport(it) }
            app.runSettingsImport(backup.copy(passwords = null), backup.settings.browser?.browserFullscreenEnabled != null, prepared)
        }
        if (backup.passwords != null) passwords.run(action = apply) else passwords.perform(apply)
    }

    private fun runJob(errorText: Int, block: suspend () -> Unit) {
        if (busy) return
        importJob = scope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                Log.w("SettingsDocuments", "Backup transfer failed (" + error.javaClass.simpleName + ")")
                message(activity.getString(errorText))
            }
        }
    }

    private companion object {
        const val SELECTION_STATE_KEY = "settings_export_selection"
        const val KEY_SELECTING = "selecting"
        const val KEY_DRAFT = "draft"
        const val KEY_PENDING = "pending"
    }
}

@Composable
private fun BackupGroupSelectionDialog(
    selected: Set<String>,
    onSelectedChange: (Set<String>) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val total = backupCategories.size
    val full = backupCategories.count { selected.containsAll(it.ids) }
    val partial = backupCategories.count { category -> category.ids.any { it in selected } } - full
    val selectAllState = when {
        full == total -> ToggleableState.On
        selected.isEmpty() -> ToggleableState.Off
        else -> ToggleableState.Indeterminate
    }
    BrowserAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.backup_select_title)) },
        text = {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .browserFocusRing(MaterialTheme.shapes.small, inset = true)
                        .triStateToggleable(
                            state = selectAllState,
                            role = Role.Checkbox,
                            onClick = {
                                onSelectedChange(
                                    if (selectAllState == ToggleableState.On) emptySet()
                                    else SettingsBackup.ALL_GROUPS.toSet(),
                                )
                            },
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TriStateCheckbox(state = selectAllState, onClick = null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (partial == 0) stringResource(R.string.backup_select_all, full, total)
                        else stringResource(R.string.backup_select_partial, full, partial),
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
                BrowserGroupDivider(inset = 0.dp)
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    backupCategories.forEach { category ->
                        val title = stringResource(category.title)
                        val count = category.ids.count { it in selected }
                        val state = when (count) {
                            0 -> ToggleableState.Off
                            category.ids.size -> ToggleableState.On
                            else -> ToggleableState.Indeterminate
                        }
                        var expanded by rememberSaveable { mutableStateOf(false) }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Row(
                                Modifier.weight(1f).heightIn(min = 48.dp)
                                    .browserFocusRing(MaterialTheme.shapes.small, inset = true)
                                    .triStateToggleable(state, role = Role.Checkbox) {
                                        onSelectedChange(
                                            if (state == ToggleableState.On) selected - category.ids
                                            else selected + category.ids,
                                        )
                                    },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TriStateCheckbox(state, onClick = null)
                                Spacer(Modifier.width(8.dp))
                                Column(Modifier.padding(vertical = 4.dp)) {
                                    Text(title, style = MaterialTheme.typography.bodyMedium)
                                    val note = if (state == ToggleableState.Indeterminate) {
                                        stringResource(R.string.backup_items_selected, count, category.ids.size)
                                    } else category.note?.let { stringResource(it) }
                                    if (note != null) Text(note, style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            if (category.ids.size > 1) {
                                BrowserIconButton(onClick = { expanded = !expanded }, modifier = Modifier.size(48.dp)) {
                                    Icon(
                                        painterResource(R.drawable.ic_ui_chevron),
                                        stringResource(if (expanded) R.string.dev_dom_collapse else R.string.dev_dom_expand, title),
                                        Modifier.size(24.dp).rotate(if (expanded) -90f else 90f),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        if (expanded) category.ids.forEach { id ->
                            val checked = id in selected
                            Row(
                                Modifier.fillMaxWidth().padding(start = 28.dp)
                                    .browserRowToggleable(checked, role = Role.Checkbox, minHeight = 48.dp) { next ->
                                        onSelectedChange(if (next) selected + id else selected - id)
                                    },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(checked, onCheckedChange = null)
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(backupItemTitle(id)), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            BrowserTextButton(onClick = onConfirm, enabled = selected.isNotEmpty()) {
                Text(stringResource(R.string.backup_select_next))
            }
        },
        dismissButton = {
            BrowserTextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}
