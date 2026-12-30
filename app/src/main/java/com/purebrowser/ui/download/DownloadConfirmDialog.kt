package com.purebrowser.ui.download

import com.purebrowser.ui.components.BrowserTextButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.RadioButton
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import com.purebrowser.ui.components.BrowserDropdownMenuItem
import com.purebrowser.ui.components.BrowserErrorMessage
import com.purebrowser.ui.components.BrowserListItem
import com.purebrowser.ui.shell.BrowserDropdownMenu
import com.purebrowser.download.localizeDownloadDirectory
import com.purebrowser.ui.components.BrowserGroupCard
import androidx.compose.material3.MaterialTheme
import com.purebrowser.ui.components.BrowserTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import com.purebrowser.download.DownloadDestination
import com.purebrowser.download.FilenameParser
import com.purebrowser.download.DownloadValidation
import com.purebrowser.download.DownloadSettings
import com.purebrowser.download.DownloadSettingsRepository
import com.purebrowser.download.DownloadDestinationMode
import com.purebrowser.download.ExternalDownloaderMode
import com.purebrowser.download.ExternalDownloaderIntentBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.download.DownloadRequestCoordinator
import com.purebrowser.ui.shell.BrowserAlertDialog
import com.purebrowser.ui.shell.localizedResources

/**
 * The confirmation for a new task. Nothing starts until the user picks 下载;
 * the request context behind it lives in memory only.
 */
@Composable
fun DownloadConfirmDialog(
    request: DownloadRequestCoordinator.Request,
    isNewCopy: Boolean,
    settings: DownloadSettings,
    directory: com.purebrowser.download.DownloadHandler.DirectorySelection,
    externalUnavailable: Boolean = false,
    onConfirm: (retryResponse: Boolean, filename: String, destination: DownloadDestination) -> Unit,
    onCancel: () -> Unit,
    onExternalDownload: ((filename: String, useSystemChooser: Boolean) -> Unit)? = null,
) {
    val textResources = localizedResources()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var filename by rememberSaveable(request.identity) { mutableStateOf(request.filename) }
    var mode by rememberSaveable(request.identity) { mutableStateOf(directory.destination?.mode ?: settings.destinationMode) }
    var treeUri by rememberSaveable(request.identity) { mutableStateOf(directory.destination?.treeUri ?: settings.customTreeUri) }
    var treeLabel by rememberSaveable(request.identity) { mutableStateOf(directory.destination?.label ?: settings.customDirectoryLabel) }
    var requestedTreeUri by rememberSaveable(request.identity) { mutableStateOf(treeUri) }
    var pendingDirectoryChoice by rememberSaveable(request.identity) { mutableStateOf(false) }
    // Only the current custom-directory choice can show this error; switching to system Downloads
    // clears a stale error from a previous folder or an expired grant.
    var directoryError by remember(request.identity) { mutableStateOf(false) }
    var customDirectoryAvailable by remember(request.identity) { mutableStateOf(false) }
    var checkingDirectory by remember(request.identity) { mutableStateOf(true) }
    var confirming by remember(request.identity) { mutableStateOf(false) }
    var directoryChoice by remember { mutableIntStateOf(0) }
    LaunchedEffect(request.identity, requestedTreeUri, directoryChoice) {
        checkingDirectory = true
        try {
            val chosen = requestedTreeUri?.let { directory.select(it.toUri()) }
            if (chosen != null) {
                treeUri = chosen.treeUri
                treeLabel = chosen.label
                customDirectoryAvailable = true
                if (pendingDirectoryChoice) mode = DownloadDestinationMode.CUSTOM_DIRECTORY
                directoryError = false
            } else {
                directoryError = pendingDirectoryChoice || mode == DownloadDestinationMode.CUSTOM_DIRECTORY
            }
        } catch (_: SecurityException) {
            // A rejected replacement must not erase the previous valid destination, and an
            // expired old grant must not show an error while system Downloads is selected.
            val writable = withContext(Dispatchers.IO) {
                DownloadSettingsRepository.hasWritableGrant(context, treeUri)
            }
            customDirectoryAvailable = writable
            directoryError = pendingDirectoryChoice ||
                (mode == DownloadDestinationMode.CUSTOM_DIRECTORY && !writable)
        } finally {
            if (isActive) { checkingDirectory = false; pendingDirectoryChoice = false }
        }
    }
    val destination = DownloadDestination(
        mode,
        treeUri.takeIf { mode == DownloadDestinationMode.CUSTOM_DIRECTORY },
        DownloadDestination.labelFor(mode, treeLabel),
    )
    val directoryPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            checkingDirectory = true
            requestedTreeUri = uri.toString()
            pendingDirectoryChoice = true
            directoryChoice++ // Reauthorizing the same URI must also check its new grant.
        }
    }
    val responseUnavailable = request.response?.unavailable?.collectAsState()?.value
    val canOfferExternal = onExternalDownload != null && request.pageFile == null &&
        request.pageFileSource == null && ExternalDownloaderIntentBuilder.isSafeExternalScheme(request.url)
    val hasConfiguredExternalTarget = settings.externalMode != ExternalDownloaderMode.INTERNAL &&
        (settings.externalMode != ExternalDownloaderMode.SPECIFIC_APP || settings.externalPackageName.isNotBlank())
    val mainExternalOffer = canOfferExternal && !externalUnavailable && hasConfiguredExternalTarget
    val lightExternalOffer = canOfferExternal && !mainExternalOffer
    val canConfirmInternal = filename.isNotBlank() && !confirming && !checkingDirectory &&
        (mode == DownloadDestinationMode.SYSTEM_DOWNLOADS || customDirectoryAvailable)
    val externalTargetLabel = when (settings.externalMode) {
        ExternalDownloaderMode.CHOOSER -> stringResource(R.string.external_downloader_system_choice)
        ExternalDownloaderMode.SPECIFIC_APP -> settings.externalAppLabel.ifBlank { settings.externalPackageName }
        ExternalDownloaderMode.INTERNAL -> ""
    }
    val runInternalConfirm: () -> Unit = {
        confirming = true
        scope.launch {
            try {
                val writable = destination.mode != DownloadDestinationMode.CUSTOM_DIRECTORY ||
                    withContext(Dispatchers.IO) {
                        DownloadSettingsRepository.hasWritableGrant(context, destination.treeUri)
                    }
                if (writable) onConfirm(responseUnavailable != null, filename, destination)
                else {
                    customDirectoryAvailable = false
                    directoryError = true
                }
            } finally { confirming = false }
        }
    }
    BrowserAlertDialog(
        onDismissRequest = { if (!confirming) onCancel() },
        scrollStackedActionsWhenCompact = true,
        modifier = Modifier.imePadding(),
        properties = androidx.compose.ui.window.DialogProperties(decorFitsSystemWindows = false),
        title = { Text(textResources.getString(if (isNewCopy) R.string.download_copy_title else R.string.download_confirm_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                BrowserTextField(
                    value = filename,
                    onValueChange = {
                        filename = if (it.length > FilenameParser.MAX_LENGTH) FilenameParser.sanitize(it) else it
                    },
                    enabled = !confirming,
                    label = stringResource(R.string.download_filename),
                    modifier = Modifier.fillMaxWidth(),
                )
                responseUnavailable?.let { reason ->
                    Text(textResources.getString(when (reason) {
                        com.purebrowser.download.DownloadResponse.Unavailable.NETWORK -> R.string.download_response_network
                        com.purebrowser.download.DownloadResponse.Unavailable.EXPIRED -> R.string.download_response_expired
                    }), style = MaterialTheme.typography.bodySmall)
                }
                BrowserGroupCard {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = textResources.getString(R.string.download_confirm_source),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = DownloadValidation.displaySource(request.sourceOrigin, request.referer, request.url),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                        Text(
                            text = request.contentLength?.let {
                                textResources.getString(R.string.download_confirm_size,
                                    com.purebrowser.core.formatBytes(it))
                            } ?: textResources.getString(R.string.download_confirm_size_unknown),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.download_location), style = MaterialTheme.typography.labelLarge)
                    Box(Modifier.fillMaxWidth()) {
                        var expanded by remember { mutableStateOf(false) }
                        BrowserListItem(
                            title = localizeDownloadDirectory(textResources, destination.label),
                            onClick = { expanded = true },
                            enabled = !checkingDirectory && !confirming,
                            role = Role.Button,
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            shape = MaterialTheme.shapes.medium,
                            trailing = {
                                Icon(painterResource(R.drawable.ic_ui_arrow_down), null,
                                    Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            },
                        )
                        BrowserDropdownMenu(expanded, { expanded = false }) {
                            DownloadDestinationMode.entries.forEach { option ->
                                if (option == DownloadDestinationMode.SYSTEM_DOWNLOADS || treeUri != null) {
                                    val active = mode == option
                                    BrowserDropdownMenuItem(text = { Text(localizeDownloadDirectory(textResources,
                                        DownloadDestination.labelFor(option, treeLabel))) },
                                        leadingIcon = { RadioButton(selected = active, onClick = null) },
                                        modifier = Modifier.semantics { selected = active; role = Role.RadioButton },
                                        onClick = {
                                            expanded = false
                                            mode = option
                                            directoryError = option == DownloadDestinationMode.CUSTOM_DIRECTORY && !customDirectoryAvailable
                                        })
                                }
                            }
                            BrowserDropdownMenuItem(text = { Text(stringResource(R.string.download_choose_folder)) },
                                onClick = {
                                    expanded = false
                                    directoryPicker.launch(treeUri?.toUri())
                                })
                        }
                    }
                }
                if (directoryError) BrowserErrorMessage(
                    stringResource(R.string.ui_unable_to_keep_write_access_to_this_folder),
                )
                if ((mainExternalOffer || lightExternalOffer) && request.isPrivate) {
                    Text(
                        stringResource(R.string.external_incognito_notice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        buttonsInColumn = true,
        confirmButton = {
            // Capture the displayed action; expiry between rendering Download and the tap
            // must not silently authorize a new request.
            if (mainExternalOffer) {
                BrowserTextButton(
                    enabled = filename.isNotBlank() && !confirming,
                    onClick = { onExternalDownload?.invoke(filename, false) },
                ) {
                    Text(
                        if (settings.externalMode == ExternalDownloaderMode.CHOOSER) {
                            stringResource(R.string.download_with_chooser)
                        } else {
                            stringResource(R.string.download_with_external_app, externalTargetLabel)
                        },
                    )
                }
            } else {
                BrowserTextButton(enabled = canConfirmInternal, onClick = runInternalConfirm) {
                    Text(stringResource(when {
                        responseUnavailable != null -> R.string.ui_retry
                        isNewCopy -> R.string.download_copy_action
                        else -> R.string.download_confirm_action
                    }))
                }
            }
        },
        dismissButton = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (mainExternalOffer) {
                    BrowserTextButton(enabled = canConfirmInternal, onClick = runInternalConfirm) {
                        Text(stringResource(if (responseUnavailable != null) R.string.ui_retry else R.string.download_with_builtin))
                    }
                }
                if (lightExternalOffer) {
                    BrowserTextButton(enabled = filename.isNotBlank() && !confirming, onClick = {
                        onExternalDownload?.invoke(filename, true)
                    }) {
                        Text(stringResource(R.string.download_use_external))
                    }
                }
                BrowserTextButton(enabled = !confirming, onClick = { onCancel() }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        },
    )
}

/** A file that is still transferring offers nothing to edit, so it asks the question alone. */
@Composable
fun DownloadAgainDialog(onConfirm: () -> Unit, onCancel: () -> Unit) {
    val textResources = localizedResources()
    BrowserAlertDialog(
        onDismissRequest = onCancel,
        title = { Text(textResources.getString(R.string.download_again_title)) },
        confirmButton = {
            BrowserTextButton(onClick = onConfirm) {
                Text(textResources.getString(R.string.download_again_action))
            }
        },
        dismissButton = {
            BrowserTextButton(onClick = onCancel) {
                Text(textResources.getString(R.string.download_again_skip))
            }
        },
    )
}
