package com.purebrowser.ui.settings

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import com.purebrowser.ui.library.BookmarkFolderPicker
import com.purebrowser.ui.shell.BrowserFullscreenSheet
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.cloud.CloudBookmarkEncryption
import com.purebrowser.cloud.CloudBookmarkFormat
import com.purebrowser.cloud.CloudBookmarkStrategy
import com.purebrowser.cloud.CloudSnapshot
import com.purebrowser.cloud.CloudSyncCoordinator
import com.purebrowser.cloud.sameWebDavOrigin
import com.purebrowser.cloud.webDavHttpOrigin
import com.purebrowser.core.formatBytes
import com.purebrowser.ui.components.BrowserDropdownMenuItem
import com.purebrowser.ui.components.BrowserPrimaryButton
import com.purebrowser.ui.components.BrowserSecondaryButton
import com.purebrowser.ui.components.BrowserTextButton
import com.purebrowser.ui.components.BrowserTextField
import com.purebrowser.ui.password.SecretDialog
import com.purebrowser.ui.shell.BrowserAlertDialog
import com.purebrowser.ui.shell.BrowserDropdownMenu
import com.purebrowser.ui.shell.localizedResources
import com.purebrowser.ui.shell.sheetInsetsPadding
import java.text.SimpleDateFormat
import java.util.Date

@Composable
internal fun CloudSyncSheet(
    coordinator: CloudSyncCoordinator,
    onBack: () -> Unit,
) {
    val textResources = localizedResources()
    val initial = coordinator.config
    var serverUrl by rememberSaveable { mutableStateOf(initial.serverUrl) }
    var username by rememberSaveable { mutableStateOf(initial.username) }
    var davPassword by remember { mutableStateOf("") }
    var floccusPass by remember { mutableStateOf("") }
    var confirmedHttpOrigin by rememberSaveable {
        mutableStateOf(if (initial.allowCleartextHttp) webDavHttpOrigin(initial.serverUrl) else null)
    }
    var editingServer by rememberSaveable {
        mutableStateOf(initial.serverUrl.isBlank() || initial.username.isBlank())
    }
    var bookmarkPath by rememberSaveable { mutableStateOf(initial.bookmarkPath) }
    val sourceChanged = serverUrl.trim() != initial.serverUrl || username.trim() != initial.username ||
        bookmarkPath.trim() != initial.bookmarkPath
    val editingDraft = sourceChanged || davPassword.isNotEmpty() || floccusPass.isNotEmpty()
    // Choices made for an unsaved source take effect together when the connection is saved.
    var draftStrategy by rememberSaveable(editingDraft) { mutableStateOf(initial.bookmarkStrategy) }
    // A replacement library can reuse the same numeric folder IDs, including after recreation.
    var draftFolder by key(initial.libraryRevision) { rememberSaveable(editingDraft) { mutableLongStateOf(initial.folderId) } }
    var draftKeep by rememberSaveable(editingDraft) { mutableIntStateOf(initial.keepSnapshots) }
    var draftAuto by key(initial.libraryRevision) { rememberSaveable(editingDraft) { mutableStateOf(initial.autoSyncOnStart) } }
    val strategy = if (editingDraft) draftStrategy else initial.bookmarkStrategy
    val folderId = if (editingDraft) draftFolder else initial.folderId
    val keepCount = if (editingDraft) draftKeep else initial.keepSnapshots
    val autoSync = (if (editingDraft) draftAuto else initial.autoSyncOnStart) &&
        !sourceChanged && strategy != CloudBookmarkStrategy.MIRROR
    var enablingAuto by remember(initial.libraryRevision) { mutableStateOf(false) }
    var folders by remember(initial.libraryRevision) { mutableStateOf(emptyList<com.purebrowser.data.BookmarkFolder>()) }
    var choosingFolder by remember(initial.libraryRevision) { mutableStateOf(false) }
    var authorizeBackup by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    val sameAccount = sameWebDavOrigin(initial.serverUrl, serverUrl) && initial.username == username.trim()
    val passwordInput = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false)
    LaunchedEffect(initial.libraryRevision, initial.lastSyncAt, folderId, choosingFolder) {
        folders = coordinator.folders()
    }

    var confirmCleartext by remember { mutableStateOf(false) }
    var pendingHttpAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var showUploadPassword by remember { mutableStateOf(false) }
    var keepDialog by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<CloudSnapshot?>(null) }

    LaunchedEffect(Unit) {
        coordinator.refreshSecretPresenceAsync { hasPassword ->
            if (!hasPassword) {
                editingServer = true
            } else if (coordinator.config.serverUrl.isNotBlank() && coordinator.config.username.isNotBlank()) {
                coordinator.refreshSnapshots(silent = true)
            }
        }
    }

    fun savePreferences(
        mode: CloudBookmarkStrategy = strategy,
        folder: Long = folderId,
        automatic: Boolean = autoSync,
        keep: Int = keepCount,
    ) {
        if (editingDraft) {
            draftStrategy = mode
            draftFolder = folder
            draftKeep = keep
            draftAuto = automatic && mode != CloudBookmarkStrategy.MIRROR
            return
        }
        coordinator.savePreferencesOnly(
            keepSnapshots = keep,
            bookmarkFormat = initial.bookmarkFormat,
            bookmarkEncryption = initial.bookmarkEncryption,
            respectLock = true,
            strategy = mode,
            autoSync = automatic && mode != CloudBookmarkStrategy.MIRROR,
            folderId = folder,
            libraryRevision = initial.libraryRevision,
        )
    }

    fun saveAll(allowOverride: Boolean? = null, announceSaved: Boolean = true, onDone: (Boolean) -> Unit = {}) {
        val trimmedUrl = serverUrl.trim()
        val httpOrigin = webDavHttpOrigin(trimmedUrl)
        val useHttp = allowOverride ?: (httpOrigin != null && httpOrigin == confirmedHttpOrigin)
        coordinator.saveConnectionAndConfig(
            serverUrl = trimmedUrl, username = username, allowHttp = useHttp,
            backupSubdir = coordinator.config.backupSubdir.ifBlank { "PureBrowser" },
            keepSnapshots = keepCount, bookmarkPath = bookmarkPath,
            bookmarkFormat = CloudBookmarkFormat.AUTO,
            bookmarkEncryption = CloudBookmarkEncryption.FLOCCUS.takeIf { floccusPass.isNotEmpty() },
            respectLock = true, strategy = strategy, autoSync = enablingAuto || autoSync,
            newDavPassword = davPassword.takeIf { it.isNotEmpty() },
            newFloccusPassphrase = floccusPass.takeIf { it.isNotEmpty() },
            announceSaved = announceSaved, folderId = folderId,
            libraryRevision = initial.libraryRevision,
            onDone = { ok ->
                enablingAuto = false
                if (ok) {
                    confirmedHttpOrigin = if (useHttp) httpOrigin else null
                    davPassword = ""
                    floccusPass = ""
                }
                onDone(ok)
            },
        )
    }

    fun saveAndRun(after: (() -> Unit)? = null) {
        val httpOrigin = webDavHttpOrigin(serverUrl)
        if (httpOrigin != null && httpOrigin != confirmedHttpOrigin) {
            pendingHttpAction = after
            confirmCleartext = true
        } else {
            saveAll(announceSaved = after == null) { ok -> if (ok) after?.invoke() }
        }
    }

    fun testServer() {
        val origin = webDavHttpOrigin(serverUrl)
        if (origin != null && confirmedHttpOrigin != origin) {
            testing = true
            confirmCleartext = true
        } else {
            coordinator.testConnection(serverUrl, username, davPassword, allowHttp = origin != null)
        }
    }

    val hasDavCredentials = serverUrl.isNotBlank() && username.isNotBlank() &&
        (davPassword.isNotEmpty() || (sameAccount && coordinator.hasSavedDavPasswordState))
    val canCollapseServer = coordinator.config.serverUrl.isNotBlank() &&
        coordinator.config.username.isNotBlank() &&
        coordinator.hasSavedDavPasswordState &&
        serverUrl.trim() == coordinator.config.serverUrl &&
        username.trim() == coordinator.config.username &&
        davPassword.isEmpty()

    BrowserFullscreenSheet(onDismissRequest = onBack) {
        Box(Modifier.fillMaxSize().sheetInsetsPadding()) {
            SettingsPage(title = textResources.getString(R.string.cloud_sync_title), onBack = onBack) {
                if (coordinator.config.keyStorageError) {
                    SettingsGroupCard {
                        Text(
                            text = textResources.getString(R.string.cloud_password_keystore_error),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(16.dp),
                        )
                        SettingsDivider()
                        SettingsItem(
                            title = textResources.getString(R.string.cloud_clear_corrupted_secrets),
                            subtitle = "",
                            onClick = { coordinator.clearCorruptedSecrets() },
                        )
                    }
                }

                SettingsGroupCard(title = textResources.getString(R.string.webdav_server_section)) {
                    if (!editingServer) {
                        SettingsItem(
                            title = serverUrl.removePrefix("https://").removePrefix("http://").trimEnd('/').ifBlank { serverUrl },
                            subtitle = username,
                            onClick = { editingServer = true },
                            valueAtEnd = true,
                        )
                    } else {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            BrowserTextField(
                                value = serverUrl,
                                onValueChange = { serverUrl = it },
                                label = textResources.getString(R.string.webdav_url_label),
                                placeholder = "https://…",
                                modifier = Modifier.fillMaxWidth().testTag("cloud_server_url"),
                                singleLine = true,
                            )
                            BrowserTextField(
                                value = username,
                                onValueChange = { username = it },
                                label = textResources.getString(R.string.webdav_username_label),
                                modifier = Modifier.fillMaxWidth().testTag("cloud_username"),
                                singleLine = true,
                            )
                            BrowserTextField(
                                value = davPassword,
                                onValueChange = { davPassword = it },
                                label = textResources.getString(R.string.webdav_password_label),
                                placeholder = if (coordinator.hasSavedDavPasswordState && sameAccount) {
                                    textResources.getString(R.string.webdav_password_saved_hint)
                                } else "",
                                keyboardOptions = passwordInput,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth().testTag("cloud_password"),
                                singleLine = true,
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                BrowserSecondaryButton(
                                    onClick = { testServer() },
                                    enabled = !coordinator.busy,
                                    modifier = Modifier.weight(1f).testTag("cloud_test"),
                                ) { Text(textResources.getString(R.string.webdav_test_connection)) }
                                BrowserSecondaryButton(
                                    onClick = { saveAndRun() },
                                    enabled = !coordinator.busy,
                                    modifier = Modifier.weight(1f).testTag("cloud_save"),
                                ) { Text(textResources.getString(R.string.webdav_save_connection)) }
                            }
                            if (canCollapseServer) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                    BrowserTextButton(onClick = { editingServer = false }) {
                                        Text(textResources.getString(R.string.webdav_server_collapse))
                                    }
                                }
                            }
                        }
                    }
                }

                SettingsGroupCard(title = textResources.getString(R.string.cloud_backup_section)) {
                    SettingsToggle(
                        title = textResources.getString(R.string.cloud_auto),
                        checked = initial.backupDays > 0,
                        enabled = !coordinator.busy && (initial.backupDays > 0 || hasDavCredentials),
                        onChange = { enabled ->
                            if (enabled) saveAndRun { authorizeBackup = true } else coordinator.setAutomaticBackup(0)
                        },
                    )
                    if (initial.backupDays > 0) {
                        DropdownChoiceRow(
                            label = textResources.getString(R.string.cloud_interval),
                            value = textResources.getString(if (initial.backupDays == 7) R.string.cloud_weekly else R.string.cloud_daily),
                        ) { close ->
                            listOf(1, 7).forEach { days ->
                                BrowserDropdownMenuItem(
                                    text = { Text(textResources.getString(if (days == 1) R.string.cloud_daily else R.string.cloud_weekly)) },
                                    onClick = { close(); coordinator.setAutomaticBackup(days) },
                                )
                            }
                        }
                        if (initial.lastBackupFailed) {
                            Text(textResources.getString(if (coordinator.vaultLocked) R.string.cloud_unlock_needed else R.string.cloud_backup_retry),
                                modifier = Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error)
                        }
                        if (initial.lastBackup > 0) {
                            Text(textResources.getString(R.string.cloud_last_backup) + "  " +
                                SimpleDateFormat("yyyy-MM-dd HH:mm", LocalLocale.current.platformLocale).format(Date(initial.lastBackup)),
                                modifier = Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    SettingsItem(
                        title = textResources.getString(R.string.cloud_backup_keep_label),
                        subtitle = keepCount.toString(),
                        onClick = { keepDialog = true },
                        valueAtEnd = true,
                    )
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            BrowserPrimaryButton(
                                onClick = { saveAndRun { showUploadPassword = true } },
                                enabled = !coordinator.busy,
                                modifier = Modifier.weight(1f).testTag("cloud_upload"),
                            ) { Text(textResources.getString(R.string.cloud_backup_upload)) }
                            BrowserSecondaryButton(
                                onClick = { saveAndRun { coordinator.refreshSnapshots() } },
                                enabled = !coordinator.busy,
                                modifier = Modifier.weight(1f).testTag("cloud_refresh"),
                            ) { Text(textResources.getString(R.string.cloud_backup_refresh)) }
                        }
                        if (coordinator.snapshots.isEmpty()) {
                            Text(
                                text = textResources.getString(R.string.cloud_backup_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    coordinator.snapshots.forEach { item ->
                        SettingsDivider()
                        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                            Text(item.timeLabel, style = MaterialTheme.typography.titleSmall)
                            Text(formatBytes(item.size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                BrowserTextButton(
                                    onClick = { coordinator.restoreSnapshot(item) },
                                    enabled = !coordinator.busy,
                                    modifier = Modifier.testTag("cloud_restore_snapshot"),
                                ) { Text(textResources.getString(R.string.cloud_backup_restore)) }
                                BrowserTextButton(
                                    onClick = { deleteTarget = item },
                                    enabled = !coordinator.busy,
                                    modifier = Modifier.testTag("cloud_delete_snapshot"),
                                ) { Text(textResources.getString(R.string.cloud_backup_delete)) }
                            }
                        }
                    }
                }

                SettingsGroupCard(title = textResources.getString(R.string.bookmark_sync_section)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        BrowserTextField(
                            value = bookmarkPath,
                            onValueChange = { bookmarkPath = it },
                            label = textResources.getString(R.string.bookmark_sync_path_label),
                            placeholder = textResources.getString(R.string.bookmark_sync_path_hint),
                            modifier = Modifier.fillMaxWidth().testTag("cloud_bookmark_path"),
                            singleLine = true,
                        )
                        BrowserTextField(
                            value = floccusPass,
                            onValueChange = { floccusPass = it },
                            label = textResources.getString(R.string.floccus_passphrase_label),
                            keyboardOptions = passwordInput,
                            placeholder = if (sameAccount && coordinator.hasSavedFloccusPassphrase) textResources.getString(R.string.floccus_passphrase_saved_hint) else "",
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth().testTag("cloud_floccus_passphrase"),
                            singleLine = true,
                        )
                        if (editingDraft && !editingServer) {
                            BrowserTextButton(onClick = { saveAndRun() }, enabled = !coordinator.busy) {
                                Text(textResources.getString(R.string.webdav_save_connection))
                            }
                        }
                        if (sameAccount && (coordinator.hasSavedFloccusPassphrase ||
                                initial.bookmarkEncryption == CloudBookmarkEncryption.FLOCCUS)) {
                            BrowserTextButton(onClick = { coordinator.clearFloccusPassphrase { floccusPass = "" } }) {
                                Text(textResources.getString(R.string.floccus_passphrase_clear))
                            }
                        }
                    }
                    SettingsDivider()
                    DropdownChoiceRow(
                        label = textResources.getString(R.string.bookmark_strategy_label),
                        value = when (strategy) {
                            CloudBookmarkStrategy.TWO_WAY -> textResources.getString(R.string.bookmark_two_way)
                            CloudBookmarkStrategy.MERGE -> textResources.getString(R.string.bookmark_strategy_merge)
                            CloudBookmarkStrategy.MIRROR -> textResources.getString(R.string.bookmark_strategy_mirror)
                        },
                    ) { close ->
                        CloudBookmarkStrategy.entries.filter { folderId == 0L || it != CloudBookmarkStrategy.MIRROR }.forEach { option ->
                            BrowserDropdownMenuItem(text = { Text(when (option) {
                                    CloudBookmarkStrategy.TWO_WAY -> textResources.getString(R.string.bookmark_two_way)
                                    CloudBookmarkStrategy.MERGE -> textResources.getString(R.string.bookmark_strategy_merge)
                                    CloudBookmarkStrategy.MIRROR -> textResources.getString(R.string.bookmark_strategy_mirror)
                                }) }, onClick = { close(); savePreferences(mode = option) })
                        }
                    }
                    SettingsDivider()
                    if (strategy != CloudBookmarkStrategy.MIRROR) {
                        SettingsItem(
                            title = textResources.getString(R.string.bookmark_scope),
                            subtitle = if (folderId == 0L) textResources.getString(R.string.bookmark_scope_all)
                                else folders.find { it.id == folderId }?.title ?: textResources.getString(R.string.bookmark_scope_missing),
                            onClick = { choosingFolder = true },
                            valueAtEnd = true,
                        )
                        SettingsToggle(
                            title = textResources.getString(R.string.bookmark_auto_sync_label),
                            checked = autoSync,
                            enabled = !coordinator.busy && (autoSync ||
                                (hasDavCredentials && bookmarkPath.isNotBlank() && folderId >= 0)),
                            onChange = { enabled ->
                                if (enabled) {
                                    enablingAuto = true
                                    saveAndRun()
                                } else savePreferences(automatic = false)
                            },
                        )
                    }
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val lastText = if (coordinator.config.lastSyncAt <= 0L) {
                            textResources.getString(R.string.cloud_last_sync_never)
                        } else {
                            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", LocalLocale.current.platformLocale).format(Date(coordinator.config.lastSyncAt))
                            textResources.getString(R.string.cloud_last_sync_at, time, coordinator.config.lastSyncNote)
                        }
                        Text(
                            text = lastText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("cloud_last_sync_status"),
                        )
                        BrowserPrimaryButton(
                            onClick = { saveAndRun { coordinator.syncBookmarksNow() } },
                            enabled = !coordinator.busy && folderId >= 0,
                            modifier = Modifier.fillMaxWidth().testTag("cloud_bookmark_sync_now"),
                        ) { Text(textResources.getString(R.string.bookmark_sync_now)) }
                    }
                }
            }
        }
    }

    if (choosingFolder) {
        BookmarkFolderPicker(folders, folders,
            onSelect = { choosingFolder = false; savePreferences(folder = it) },
            onDismiss = { choosingFolder = false },
            title = textResources.getString(R.string.bookmark_scope),
            root = textResources.getString(R.string.bookmark_scope_all),
        )
    }

    if (authorizeBackup) {
        SecretDialog(
            title = textResources.getString(R.string.cloud_backup_password_title),
            confirm = true,
            message = textResources.getString(R.string.cloud_auto_authorize),
            onDismiss = { authorizeBackup = false },
            onSubmit = { password ->
                authorizeBackup = false
                coordinator.setAutomaticBackup(1, password)
            },
        )
    }

    coordinator.removalCount?.let { count ->
        BrowserAlertDialog(
            onDismissRequest = coordinator::cancelRemoval,
            title = { Text(textResources.getString(R.string.bookmark_sync_review)) },
            text = { Text(textResources.getString(R.string.bookmark_sync_many, count)) },
            confirmButton = {
                BrowserTextButton(destructive = true, onClick = coordinator::confirmRemoval) {
                    Text(textResources.getString(R.string.bookmark_sync_now))
                }
            },
            dismissButton = {
                BrowserTextButton(onClick = coordinator::cancelRemoval) { Text(textResources.getString(R.string.action_cancel)) }
            },
        )
    }

    if (confirmCleartext) {
        BrowserAlertDialog(
            onDismissRequest = { confirmCleartext = false; pendingHttpAction = null; testing = false; enablingAuto = false },
            title = { Text(textResources.getString(R.string.webdav_cleartext_confirm_title)) },
            text = { Text(textResources.getString(R.string.webdav_cleartext_confirm_msg)) },
            confirmButton = {
                BrowserTextButton(onClick = {
                    val nextAction = pendingHttpAction
                    pendingHttpAction = null
                    confirmCleartext = false
                    if (testing) {
                        testing = false
                        confirmedHttpOrigin = webDavHttpOrigin(serverUrl)
                        testServer()
                    } else {
                        saveAll(allowOverride = true, announceSaved = nextAction == null) { ok -> if (ok) nextAction?.invoke() }
                    }
                }) { Text(textResources.getString(R.string.ui_ok)) }
            },
            dismissButton = {
                BrowserTextButton(onClick = { confirmCleartext = false; pendingHttpAction = null; testing = false; enablingAuto = false }) {
                    Text(textResources.getString(R.string.action_cancel))
                }
            },
        )
    }

    if (showUploadPassword) {
        SecretDialog(
            title = textResources.getString(R.string.cloud_backup_password_title),
            confirm = true,
            onDismiss = { showUploadPassword = false },
            onSubmit = { password ->
                showUploadPassword = false
                coordinator.uploadEncryptedBackup(password)
            },
            message = textResources.getString(R.string.cloud_backup_password_notice),
        )
    }

    if (keepDialog) {
        BrowserAlertDialog(
            onDismissRequest = { keepDialog = false },
            title = { Text(textResources.getString(R.string.cloud_backup_keep_label)) },
            text = {
                Column {
                    listOf(3, 5, 10, 20).forEach { n ->
                        SettingsRadioItem(
                            title = n.toString(),
                            selected = keepCount == n,
                            onClick = { keepDialog = false; savePreferences(keep = n) },
                        )
                    }
                }
            },
            confirmButton = {
                BrowserTextButton(onClick = { keepDialog = false }) { Text(textResources.getString(R.string.action_cancel)) }
            },
        )
    }

    deleteTarget?.let { item ->
        BrowserAlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(textResources.getString(R.string.cloud_backup_delete)) },
            text = { Text(textResources.getString(R.string.cloud_backup_delete_confirm)) },
            confirmButton = {
                BrowserTextButton(destructive = true, onClick = {
                    deleteTarget = null
                    coordinator.deleteSnapshot(item)
                }) { Text(textResources.getString(R.string.cloud_backup_delete)) }
            },
            dismissButton = {
                BrowserTextButton(onClick = { deleteTarget = null }) { Text(textResources.getString(R.string.action_cancel)) }
            },
        )
    }

    coordinator.pendingMirrorPrompt?.let { prompt ->
        BrowserAlertDialog(
            onDismissRequest = { coordinator.cancelPendingMirror() },
            title = { Text(textResources.getString(R.string.bookmark_mirror_confirm_title)) },
            text = { Text(prompt) },
            confirmButton = {
                BrowserTextButton(enabled = !coordinator.busy, destructive = true, onClick = { coordinator.confirmPendingMirror() }) {
                    Text(textResources.getString(R.string.cloud_mirror_confirm_action))
                }
            },
            dismissButton = {
                BrowserTextButton(onClick = { coordinator.cancelPendingMirror() }) { Text(textResources.getString(R.string.action_cancel)) }
            },
        )
    }
}

@Composable
private fun DropdownChoiceRow(
    label: String,
    value: String,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.(close: () -> Unit) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        SettingsItem(
            title = label,
            subtitle = value,
            onClick = { expanded = true },
            valueAtEnd = true,
        )
        BrowserDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            content { expanded = false }
        }
    }
}
