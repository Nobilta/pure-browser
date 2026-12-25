package com.purebrowser.ui.password

import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import com.purebrowser.ui.components.BrowserTextButton
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.password.*
import com.purebrowser.ui.components.*
import com.purebrowser.ui.settings.SettingsToggle
import com.purebrowser.ui.shell.*

@Composable
internal fun PasswordManagerSheet(access: PasswordAccess, currentUrl: String, isIncognito: Boolean = false, onSaveForm: (() -> Unit)?, onDismiss: () -> Unit) {
    val state by access.store.state.collectAsState()
    val context = LocalContext.current
    val resources = localizedResources()
    val firstUse = remember { FirstUsePreferences(context) }
    var query by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<SavedPassword?>(null) }
    var deletingBusy by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<SavedPassword?>(null) }
    var protection by remember { mutableStateOf<String?>(null) }
    var removingProtection by remember { mutableStateOf(false) }
    var suggest by remember { mutableStateOf(!firstUse.seen("password_manager_seen")) }
    var showExcluded by remember { mutableStateOf(false) }
    val entries = remember(state.data, query) { state.data?.entries.orEmpty().filter {
        it.origin.contains(query, true) || it.username.contains(query, true)
    }.sortedWith(compareBy({ it.origin }, { it.username })) }
    LaunchedEffect(Unit) { access.run {} }
    LaunchedEffect(access.generation) { editing = null; deleting = null; protection = null }
    ThumbZoneLibrarySheet(title = stringResource(R.string.password_manager), query = query,
        titleStyle = MaterialTheme.typography.headlineSmall,
        searchLabel = stringResource(R.string.password_search), onQueryChange = { query = it },
        primaryActionText = stringResource(if (state.data == null) R.string.password_unlock else R.string.password_add),
        primaryActionIconRes = if (state.data == null) R.drawable.ic_ui_unlock else R.drawable.ic_ui_add,
        onPrimaryAction = {
            if (state.data == null) access.run {}
            else editing = SavedPassword(origin = PasswordDataCodec.origin(currentUrl).orEmpty(), username = "", password = "")
        },
        onDismiss = onDismiss, fullscreen = true, isLoading = !state.ready && !access.loadFailed,
        errorText = if (access.loadFailed) stringResource(R.string.password_operation_failed) else null,
        onRetry = { access.run {} }, canExecutePrimaryAction = state.ready,
        isEmpty = false) {
        LazyColumn(Modifier.fillMaxSize()) {
            item {
                if (state.ready) BrowserGroupCard(Modifier.padding(vertical = 8.dp)) {
                    if (onSaveForm != null) {
                        BrowserListItem(title = stringResource(R.string.password_save_form), onClick = onSaveForm)
                        BrowserGroupDivider()
                    }
                    SettingsToggle(title = stringResource(R.string.password_autofill), checked = state.enabled,
                        onChange = { enabled -> access.run { access.store.update { it.copy(enabled = enabled) } } })
                    BrowserGroupDivider()
                    BrowserListItem(title = stringResource(R.string.password_protection),
                        subtitle = if (state.protected) stringResource(R.string.password_protected) else "",
                        onClick = { protection = if (state.protected) "verify" else "create" })
                    if (!state.data?.excludedOrigins.isNullOrEmpty()) {
                    BrowserGroupDivider()
                    BrowserListItem(
                        title = stringResource(R.string.password_excluded), onClick = { showExcluded = !showExcluded })
                    }
                }
            }
            if (state.data != null && entries.isEmpty()) item {
                Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(painterResource(R.drawable.ic_ui_lock), null, Modifier.size(40.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(stringResource(if (state.data?.entries.isNullOrEmpty()) R.string.password_empty else R.string.library_no_results), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (state.data == null && state.ready) item { Text(stringResource(R.string.password_locked), Modifier.padding(16.dp)) }
            if (showExcluded) items(state.data?.excludedOrigins.orEmpty().toList(), key = { "excluded:$it" }) { origin ->
                BrowserListItem(modifier = userItemMotion(), title = origin, trailing = {
                    Text(stringResource(R.string.password_allow_saving), Modifier.widthIn(max = 112.dp),
                        style = MaterialTheme.typography.labelMedium, textAlign = androidx.compose.ui.text.style.TextAlign.End)
                }, onClick = {
                    access.run { access.store.update { it.copy(excludedOrigins = it.excludedOrigins - origin) } }
                })
            }
            items(entries, key = { "password:${it.id}" }) { entry ->
                BrowserGroupCard(userItemMotion().padding(vertical = 4.dp)) {
                    BrowserListItem(title = entry.origin, subtitle = entry.username.ifEmpty { stringResource(R.string.password_no_username) },
                        onClick = { editing = entry })
                }
            }
        }
    }
    if (suggest && state.ready && !state.protected) BrowserAlertDialog(
        onDismissRequest = { suggest = false; firstUse.markSeen("password_manager_seen") },
        title = { Text(stringResource(R.string.password_create_master)) }, text = { Text(stringResource(R.string.password_master_intro)) },
        confirmButton = { BrowserTextButton(onClick = { suggest = false; firstUse.markSeen("password_manager_seen"); protection = "create" }) {
            Text(stringResource(R.string.password_create_master))
        } }, dismissButton = { BrowserTextButton(onClick = { suggest = false; firstUse.markSeen("password_manager_seen") }) {
            Text(stringResource(R.string.onboarding_skip))
        } })
    if (state.protected) LaunchedEffect(Unit) { firstUse.markSeen("password_manager_seen"); suggest = false }
    when (protection) {
        "create", "change" -> SecretDialog(stringResource(if (protection == "change") R.string.password_change_master else R.string.password_create_master), true, { protection = null }, { password ->
            access.store.initialize()
            access.store.protect(password)
            firstUse.markSeen("password_manager_seen")
            protection = null
        })
        "verify" -> SecretDialog(stringResource(R.string.password_verify_master), false, { protection = null }, { password ->
            access.store.unlock(password); protection = "options"
        })
        "options" -> BrowserAlertDialog(onDismissRequest = { if (!removingProtection) protection = null }, title = { Text(stringResource(R.string.password_protection)) },
            confirmButton = { BrowserTextButton(enabled = !removingProtection, onClick = { protection = "change" }) { Text(stringResource(R.string.password_change_master)) } },
            dismissButton = { BrowserTextButton(enabled = !removingProtection,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                    disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                ), onClick = {
                removingProtection = true
                access.perform {
                    try { access.store.protect(null); protection = null }
                    finally { removingProtection = false }
                }
            }) {
                Text(stringResource(R.string.password_remove_master))
            } })
    }
    editing?.let { entry ->
        val saved = state.data?.entries?.any { it.id == entry.id } == true
        PasswordEntryDialog(entry, stringResource(R.string.password_manager), { editing = null },
        notice = if (isIncognito && !saved) stringResource(R.string.password_private_save) else null,
        onSave = { value ->
            access.store.update { it.saveManualEntry(value) }
            editing = null
        }, onCopy = if (!saved) null else { value, secret ->
            val clip = android.content.ClipData.newPlainText(resources.getString(R.string.password_manager), value)
            if (secret) clip.description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
            val copied = try {
                context.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(clip)
                true
            } catch (_: RuntimeException) { false }
            copied
        }, onDelete = if (saved) ({ deleting = entry }) else null)
    }
    deleting?.let { entry -> BrowserConfirmDialog(destructive = true,title = stringResource(R.string.password_delete),
        message = entry.origin + "\n" + entry.username, confirmText = stringResource(R.string.cd_delete),
        enabled = !deletingBusy,
        onConfirm = {
            deletingBusy = true
            access.perform {
                try {
                    access.store.update { it.copy(entries = it.entries.filterNot { row -> row.id == entry.id }) }
                    deleting = null; editing = null
                } finally { deletingBusy = false }
            }
        },
        onDismiss = { deleting = null }) }
    LaunchedEffect(state.data) { if (state.ready && state.data == null) { editing = null; deleting = null; protection = null } }
}
