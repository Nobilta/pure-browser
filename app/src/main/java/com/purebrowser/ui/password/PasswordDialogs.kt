package com.purebrowser.ui.password

import com.purebrowser.ui.components.BrowserIconButton
import androidx.compose.ui.res.painterResource
import com.purebrowser.ui.components.BrowserTextButton
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.purebrowser.R
import com.purebrowser.password.*
import com.purebrowser.ui.components.BrowserTextField
import com.purebrowser.ui.components.BrowserListItem
import com.purebrowser.ui.shell.BrowserAlertDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun SecretDialog(title: String, confirm: Boolean, onDismiss: () -> Unit,
    onSubmit: suspend (CharArray) -> Unit, message: String? = null, failureText: Int = R.string.password_operation_failed,
    confirmLabel: Int = R.string.ui_ok, dismissLabel: Int = R.string.action_cancel) {
    var password by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    BrowserAlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text(title) },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        text = { Column(Modifier.verticalScroll(rememberScrollState()).padding(4.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            SecretField(password, stringResource(R.string.password_label), { password = it; error = null }, !busy,
                errorMessage = error?.takeIf { it == R.string.password_secret_failed }?.let { stringResource(it) })
            if (confirm) SecretField(repeat, stringResource(R.string.password_repeat), { repeat = it; error = null }, !busy,
                errorMessage = error?.takeIf { it == R.string.password_mismatch }?.let { stringResource(it) })
            error?.takeUnless { it == R.string.password_secret_failed || it == R.string.password_mismatch }
                ?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        } },
        confirmButton = { BrowserTextButton(enabled = !busy && password.isNotEmpty() && (!confirm || repeat.isNotEmpty()), onClick = {
            if (confirm && password != repeat) {
                error = R.string.password_mismatch
                return@BrowserTextButton
            }
            busy = true
            scope.launch {
                val chars = password.toCharArray()
                try { onSubmit(chars) }
                catch (failure: CancellationException) { throw failure }
                catch (failure: Exception) { error = if (failure is javax.crypto.AEADBadTagException)
                    R.string.password_secret_failed else failureText }
                finally { chars.fill('\u0000'); busy = false }
            }
        }) { Text(stringResource(confirmLabel)) } },
        dismissButton = { BrowserTextButton(enabled = !busy, onClick = onDismiss) { Text(stringResource(dismissLabel)) } })
}

@Composable
internal fun SecretField(value: String, label: String, onChange: (String) -> Unit, enabled: Boolean = true, errorMessage: String? = null) {
    var shown by remember { mutableStateOf(false) }
    BrowserTextField(value, label, onChange, Modifier.fillMaxWidth(), enabled = enabled, errorMessage = errorMessage,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = { BrowserIconButton(onClick = { shown = !shown }, enabled = enabled, insetFocus = true) {
            Icon(painterResource(if (shown) R.drawable.ic_ui_eye_off else R.drawable.ic_ui_eye),
                stringResource(if (shown) R.string.password_hide else R.string.password_show), Modifier.size(20.dp))
        } })
}

@Composable
internal fun PasswordEntryDialog(entry: SavedPassword, title: String, onDismiss: () -> Unit,
    onSave: suspend (SavedPassword) -> Unit, onDelete: (() -> Unit)? = null,
    onNever: (() -> Unit)? = null, fixedOrigin: Boolean = false,
    notice: String? = null, onCopy: ((String, Boolean) -> Boolean)? = null) {
    val resources = com.purebrowser.ui.shell.localizedResources()
    var url by remember(entry) { mutableStateOf(entry.origin) }
    var username by remember(entry) { mutableStateOf(entry.username) }
    var password by remember(entry) { mutableStateOf(entry.password) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var duplicate by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    BrowserAlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text(title) },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        text = {
            val feedback = com.purebrowser.ui.shell.LocalSnackbarHostState.current
            fun copyValue(value: String, secret: Boolean) {
                val copied = onCopy?.invoke(value, secret) == true
                scope.launch { feedback?.showSnackbar(resources.getString(if (copied) R.string.plain_text_copied else R.string.dev_copy_failed)) }
            }
            Column(Modifier.verticalScroll(rememberScrollState()).padding(4.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            notice?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            if (fixedOrigin) Text(url, style = MaterialTheme.typography.bodyMedium)
            else BrowserTextField(url, stringResource(R.string.password_website), { url = it; duplicate = false; error = false }, enabled = !busy)
            BrowserTextField(username, stringResource(R.string.password_username), { username = it; duplicate = false; error = false }, enabled = !busy)
            SecretField(password, stringResource(R.string.password_label), { password = it; duplicate = false; error = false }, !busy)
            if (duplicate) Text(stringResource(R.string.password_duplicate), color = MaterialTheme.colorScheme.error)
            else if (error) Text(stringResource(R.string.password_operation_failed), color = MaterialTheme.colorScheme.error)
            onCopy?.let {
                BrowserTextButton(onClick = { copyValue(username, false) }) { Text(stringResource(R.string.password_copy_username)) }
                BrowserTextButton(onClick = { copyValue(password, true) }) { Text(stringResource(R.string.password_copy_password)) }
            }
            onDelete?.let { BrowserTextButton(onClick = it, enabled = !busy, destructive = true) { Text(stringResource(R.string.cd_delete)) } }
            onNever?.let { BrowserTextButton(onClick = it, enabled = !busy, destructive = true) { Text(stringResource(R.string.password_never)) } }
        } }, confirmButton = { BrowserTextButton(
            enabled = !busy && PasswordDataCodec.origin(url) != null && username.length <= 1024 && password.length in 1..4096,
            onClick = { busy = true; duplicate = false; error = false; scope.launch {
                try { onSave(entry.copy(origin = requireNotNull(PasswordDataCodec.origin(url)), username = username, password = password)) }
                catch (failure: CancellationException) { throw failure }
                catch (_: DuplicatePasswordException) { duplicate = true }
                catch (_: Exception) { error = true }
                finally { busy = false }
            } }) { Text(stringResource(R.string.bookmark_save)) } },
        dismissButton = { BrowserTextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.action_cancel)) } })
}

@Composable
internal fun PasswordPageDialogs(controller: PasswordController, access: PasswordAccess, allowSuggestions: Boolean) {
    val state by access.store.state.collectAsState()
    val target = controller.target
    var suggestionEvaluated by remember(target) { mutableStateOf(false) }
    var suggestionRunning by remember(target) { mutableStateOf(false) }
    val candidate = controller.candidate
    if (candidate != null) {
        val existing = state.data?.entries?.firstOrNull { it.origin == candidate.origin && it.username == candidate.username }
        PasswordEntryDialog(candidate,
            stringResource(if (existing == null) R.string.password_save_question else R.string.password_update_question),
            onDismiss = {
                suggestionEvaluated = true
                controller.dismissSave()
            }, fixedOrigin = true,
            notice = if (controller.privateCandidate) stringResource(R.string.password_private_save) else null,
            onSave = { value ->
                val submittedCandidate = candidate
                if (access.store.state.value.data == null) {
                    if (!access.awaitUnlocked()) return@PasswordEntryDialog
                }
                // Unlocking can suspend while a newer page suggestion replaces this dialog.
                // Never write the old form into the new page's password state.
                if (controller.candidate !== submittedCandidate) return@PasswordEntryDialog
                access.store.update { data -> data.copy(entries = data.entries.filterNot {
                    it.origin == value.origin && it.username == value.username
                } + value) }
                controller.dismissSave()
            }, onNever = {
                suggestionEvaluated = true
                access.run {
                    access.store.update { it.copy(excludedOrigins = it.excludedOrigins + candidate.origin) }
                    controller.dismissSave()
                }
            })
    }
    val pageVisible by rememberUpdatedState(allowSuggestions)
    LaunchedEffect(target, allowSuggestions, candidate != null) {
        if (target == null || !target.suggest || !allowSuggestions || candidate != null ||
            suggestionEvaluated || suggestionRunning) return@LaunchedEffect
        suggestionRunning = true
        access.run(onCancel = {
            suggestionRunning = false
            suggestionEvaluated = true
        }) {
            if (suggestionEvaluated || controller.candidate != null) {
                suggestionRunning = false
                return@run
            }
            if (!pageVisible || controller.target != target || !controller.isCurrent(target.view)) {
                suggestionRunning = false
                return@run
            }
            suggestionRunning = false
            suggestionEvaluated = true
            if (target.kind == "new") controller.choosing = true
            else when (val suggestion = loginSuggestion(access.store.state.value.data?.entries.orEmpty(),
                target.origin, target.username, target.allowAutomaticFill)) {
                LoginSuggestion.None -> controller.choosing = false
                LoginSuggestion.Ask -> controller.choosing = true
                is LoginSuggestion.Fill -> controller.fill(suggestion.entry, automatic = true)
            }
        }
    }
    if (controller.choosing && allowSuggestions && candidate == null && target != null && state.data != null) {
        if (target.kind == "new") {
            com.purebrowser.ui.shell.BrowserConfirmDialog(title = stringResource(R.string.password_generate), message = target.origin,
                confirmText = stringResource(R.string.password_generate), onConfirm = { controller.generate() },
                onDismiss = { controller.choosing = false })
            return
        }
        val entries = remember(state.data, target.origin, target.username) {
            state.data!!.entries.filter { it.origin == target.origin }.sortedBy { it.username != target.username }
        }
        val passwordOnly = entries.singleOrNull()?.takeIf { it.username.isEmpty() }
        if (passwordOnly != null) {
            com.purebrowser.ui.shell.BrowserConfirmDialog(
                title = stringResource(R.string.password_confirm_fill),
                message = target.origin,
                confirmText = stringResource(R.string.password_fill),
                onConfirm = { controller.fill(passwordOnly) },
                onDismiss = { controller.choosing = false },
            )
            return
        }
        BrowserAlertDialog(onDismissRequest = { controller.choosing = false },
            title = { Text(stringResource(R.string.password_fill)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()).padding(4.dp)) {
                Text(target.origin, style = MaterialTheme.typography.bodyMedium)
                entries.forEach { entry -> BrowserListItem(title = entry.username.ifEmpty { stringResource(R.string.password_no_username) },
                    onClick = { controller.fill(entry) }) }
            } }, confirmButton = {}, dismissButton = { BrowserTextButton(onClick = { controller.choosing = false }) { Text(stringResource(R.string.action_cancel)) } })
    }
}
