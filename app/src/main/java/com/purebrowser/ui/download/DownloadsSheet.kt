package com.purebrowser.ui.download

import com.purebrowser.ui.components.BrowserDropdownMenuItem
import com.purebrowser.ui.components.BrowserTextButton
import androidx.activity.compose.BackHandler

import com.purebrowser.download.localizeDownloadDirectory
import com.purebrowser.download.DownloadItem
import com.purebrowser.download.DownloadStatus
import com.purebrowser.download.DownloadFailure
import com.purebrowser.ui.components.BrowserActionPill
import com.purebrowser.ui.components.BrowserTextField
import com.purebrowser.ui.theme.BrowserColors
import com.purebrowser.ui.shell.LibrarySearchField
import com.purebrowser.ui.shell.BrowserDropdownMenu
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.saveable.rememberSaveable
import com.purebrowser.ui.components.BrowserListItem
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.core.formatBytes
import com.purebrowser.ui.shell.BrowserBottomSheet
import com.purebrowser.ui.shell.BrowserMotion
import com.purebrowser.ui.shell.userItemMotion
import com.purebrowser.ui.shell.BrowserIconAction
import com.purebrowser.ui.shell.BrowserSheetHeader
import com.purebrowser.ui.shell.LibrarySelectAllRow
import com.purebrowser.ui.shell.libraryItemSelection
import com.purebrowser.ui.shell.LibraryItemTrailingSlot
import com.purebrowser.ui.shell.localizedResources
import com.purebrowser.ui.shell.BrowserAlertDialog
import kotlinx.coroutines.launch

/**
 * Downloads management sheet showing active and completed downloads.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun DownloadsSheet(
    downloads: List<DownloadItem>,
    onDismiss: () -> Unit,
    onCancelDownload: (Long) -> Unit = {},
    onPauseDownload: (List<Long>) -> Unit = {},
    onRetryDownload: (List<Long>) -> Unit = {},
    onCanUpdateLink: suspend (Long) -> Boolean = { false },
    onUpdateLink: suspend (Long, String) -> Int? = { _, _ -> R.string.download_update_link_invalid },
    onOpenFile: (Long) -> Unit = {},
    onDeleteDownload: (List<Long>, deleteFile: Boolean) -> Unit = { _, _ -> },
    onClearCompleted: (deleteFiles: Boolean) -> Unit = {},
    focusedId: Long? = null,
    onFocusConsumed: () -> Unit = {},
) {
    val textResources = localizedResources()
    var pendingDeleteId by rememberSaveable { mutableStateOf<Long?>(null) }
    var confirmClearCompleted by rememberSaveable { mutableStateOf(false) }
    var selecting by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf<Set<Long>>(emptySet()) }
    var confirmDeleteSelected by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(DownloadFilter.ALL) }
    var detailId by rememberSaveable { mutableStateOf<Long?>(null) }
    var updateLinkId by rememberSaveable { mutableStateOf<Long?>(null) }
    val visible = remember(downloads, query, filter) {
        if (filter == DownloadFilter.ALL && query.isBlank()) downloads
        else downloads.filter { filter.matches(it.status) && (query.isBlank() || it.filename.contains(query.trim(), ignoreCase = true)) }
    }
    val chosen = remember(downloads, selected) { if (selected.isEmpty()) emptyList() else downloads.filter { it.id in selected } }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val visibleIds = remember(visible) { visible.map { it.id } }
    // A record can disappear while it is selected (cancelled, retried, deleted elsewhere).
    LaunchedEffect(visibleIds) {
        selected = selected.intersect(visibleIds.toSet())
        if (selected.isEmpty()) {
            selecting = false
            confirmDeleteSelected = false
        }
    }
    val leaveSelection = { selecting = false; selected = emptySet() }

    BrowserBottomSheet(
        onDismissRequest = onDismiss,
    ) {
        val dismiss = com.purebrowser.ui.shell.browserSheetDismiss()
        BackHandler(enabled = selecting, onBack = leaveSelection)
        val title = textResources.getString(R.string.ui_download_manager)
        val hasTerminal = remember(downloads) { downloads.any {
            it.status == DownloadStatus.COMPLETED || it.status == DownloadStatus.FAILED
        } }
        val count = textResources.getString(R.string.ui_items, downloads.size)
        val measurer = rememberTextMeasurer()
        val type = MaterialTheme.typography
        val density = LocalDensity.current
        fun width(text: String, style: androidx.compose.ui.text.TextStyle): Dp =
            with(density) { measurer.measure(text, style, softWrap = false).size.width.toDp() }
        val labels = when {
            selecting -> listOf(stringResource(R.string.download_pause), stringResource(R.string.ui_retry), stringResource(R.string.cd_delete))
            hasTerminal -> listOf(stringResource(R.string.cd_clear))
            else -> emptyList()
        }
        val padding = ButtonDefaults.TextButtonContentPadding
        val buttonPadding = padding.calculateLeftPadding(LayoutDirection.Ltr) + padding.calculateRightPadding(LayoutDirection.Ltr)
        val buttons = labels.fold(0.dp) { sum, label ->
            sum + maxOf(ButtonDefaults.MinWidth, width(label, type.labelLarge) + buttonPadding)
        }
        val counter = if (!selecting && downloads.isNotEmpty()) width(count, type.bodySmall) else 0.dp
        val inlineWidth = 4.dp + 48.dp + width(title, type.titleLarge) + 8.dp + counter + buttons + 12.dp
        val actions: @Composable () -> Unit = {
            if (selecting) {
                BrowserTextButton(
                    onClick = { onPauseDownload(chosen.filter { it.status.active && it.canPause }.map { it.id }) },
                    enabled = chosen.any { it.status.active && it.canPause },
                ) { Text(stringResource(R.string.download_pause)) }
                BrowserTextButton(
                    onClick = { onRetryDownload(chosen.filter { it.canResume && (it.status == DownloadStatus.PAUSED || it.status == DownloadStatus.FAILED) }.map { it.id }) },
                    enabled = chosen.any { it.canResume && (it.status == DownloadStatus.PAUSED || it.status == DownloadStatus.FAILED) },
                ) { Text(stringResource(R.string.ui_retry)) }
                BrowserTextButton(onClick = { confirmDeleteSelected = true }, enabled = selected.isNotEmpty(), destructive = true) {
                    Text(stringResource(R.string.cd_delete))
                }
            } else if (downloads.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = count,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    if (hasTerminal) {
                        BrowserTextButton(onClick = { confirmClearCompleted = true }, destructive = true) { Text(stringResource(R.string.cd_clear)) }
                    }
                }
            }
        }
        val controls: @Composable () -> Unit = {
            Spacer(Modifier.height(8.dp))

            if (downloads.isNotEmpty()) {
                LibrarySearchField(query, stringResource(R.string.download_search), {
                    query = it; leaveSelection()
                }, Modifier.padding(horizontal = 16.dp))
                if (selecting) LibrarySelectAllRow(
                    allSelected = visible.isNotEmpty() && visible.all { it.id in selected },
                    onToggleSelectAll = { checked -> selected = if (checked) visible.map { it.id }.toSet() else emptySet() },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                Row(
                    Modifier.fillMaxWidth().selectableGroup().horizontalScroll(rememberScrollState())
                        .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DownloadFilter.entries.forEach { option ->
                        BrowserActionPill(stringResource(option.label), {
                            filter = option; leaveSelection()
                        }, selected = filter == option)
                    }
                }
            }
        }

        BoxWithConstraints(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            val inline = maxWidth >= inlineWidth
            val largeText = LocalDensity.current.fontScale > 1.3f
            // Keep enough height for scrolling records even when the toolbar itself wraps.
            val scrollControls = maxHeight < if (largeText) 480.dp else 360.dp
            val scrollHeader = maxHeight < if (largeText && !inline) 272.dp else 160.dp
            val header: @Composable () -> Unit = {
                BrowserSheetHeader(title, onBack = { if (selecting) leaveSelection() else dismiss() }) {
                    if (inline) actions()
                }
                if (!inline) FlowRow(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.End,
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) { actions() }
            }
            LaunchedEffect(focusedId, query, filter, visibleIds, scrollControls) {
                val target = focusedId ?: return@LaunchedEffect
                val index = visible.indexOfFirst { it.id == target }
                if (index >= 0) {
                    listState.scrollToItem(if (scrollControls) index + 1 else index)
                    onFocusConsumed()
                } else if (downloads.any { it.id == target }) {
                    // Hidden by the current search or filter: clear both to reach the record.
                    query = ""
                    filter = DownloadFilter.ALL
                } else {
                    // The record is gone (deleted or expired). A pending focus would otherwise wipe every
                    // search keystroke, because this effect re-runs on each query change.
                    onFocusConsumed()
                }
            }
            Column(Modifier.fillMaxWidth()) {
                if (!scrollHeader) header()
                if (!scrollControls) controls()
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                ) {
                    if (scrollControls) item(key = "controls") {
                        Column {
                            if (scrollHeader) header()
                            controls()
                        }
                    }
                    if (visible.isEmpty()) item(key = "empty") {
                        // Empty state
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 200.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_ui_download),
                                    contentDescription = null,
                                    modifier = Modifier.size(48.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(modifier = Modifier.height(16.dp))
                                Text(
                                    text = textResources.getString(if (downloads.isEmpty()) R.string.ui_no_download_tasks else R.string.download_no_matches),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    items(visible, key = { it.id }) { download ->
                        Column(userItemMotion()) {
                            DownloadItemRow(
                                download = download,
                                selecting = selecting,
                                selected = download.id in selected,
                                onToggleSelection = {
                                    selecting = true
                                    selected = if (download.id in selected) selected - download.id
                                    else selected + download.id
                                },
                                onCancel = { onCancelDownload(download.id) },
                                onPause = { onPauseDownload(listOf(download.id)) },
                                onRetry = { onRetryDownload(listOf(download.id)) },
                                onOpen = { onOpenFile(download.id) },
                                onDelete = { pendingDeleteId = download.id },
                                onDetails = { detailId = download.id },
                            )
                            Spacer(Modifier.height(8.dp))
                        }
                    }
                }
            }
        }
    }

    downloads.firstOrNull { it.id == detailId }?.let { download ->
        DownloadDetailsDialog(download, onCanUpdateLink, onUpdateLink = { detailId = null; updateLinkId = download.id }) { detailId = null }
    }

    downloads.firstOrNull { it.id == updateLinkId }?.let { download ->
        UpdateDownloadLinkDialog(download, onApply = { onUpdateLink(download.id, it) }, onDismiss = { updateLinkId = null })
    }

    downloads.firstOrNull { it.id == pendingDeleteId }?.let { download ->
        DeleteDownloadDialog(
            stateKey = download.id,
            title = textResources.getString(R.string.ui_delete_download_record),
            message = download.filename,
            onConfirm = { deleteFile ->
                pendingDeleteId = null
                onDeleteDownload(listOf(download.id), deleteFile)
            },
            onDismiss = { pendingDeleteId = null },
        )
    }

    if (confirmClearCompleted) {
        DeleteDownloadDialog(
            stateKey = "completed",
            title = textResources.getString(R.string.ui_clear_finished_records),
            message = textResources.getString(R.string.ui_completed_and_failed_download_records_will_be_cleared),
            onConfirm = { deleteFiles ->
                confirmClearCompleted = false
                onClearCompleted(deleteFiles)
            },
            onDismiss = { confirmClearCompleted = false },
        )
    }

    if (confirmDeleteSelected) {
        val count = selected.size
        DeleteDownloadDialog(
            stateKey = selected.toSet(),
            title = textResources.getString(R.string.ui_delete_download_record),
            message = textResources.getString(R.string.ui_selected_count, count),
            onConfirm = { deleteFiles ->
                confirmDeleteSelected = false
                onDeleteDownload(selected.toList(), deleteFiles)
                leaveSelection()
            },
            onDismiss = { confirmDeleteSelected = false },
        )
    }
}

private enum class DownloadFilter(val label: Int) {
    ALL(R.string.download_filter_all), ACTIVE(R.string.download_filter_active),
    PAUSED(R.string.download_filter_paused), FAILED(R.string.download_filter_failed),
    COMPLETED(R.string.download_filter_completed);

    fun matches(status: DownloadStatus): Boolean = when (this) {
        ALL -> true
        ACTIVE -> status.active
        PAUSED -> status == DownloadStatus.PAUSED
        FAILED -> status == DownloadStatus.FAILED
        COMPLETED -> status == DownloadStatus.COMPLETED
    }
}

@Composable
private fun DownloadDetailsDialog(download: DownloadItem, onCanUpdateLink: suspend (Long) -> Boolean, onUpdateLink: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var canUpdateLink by remember(download.id, download.status, download.canResume) { mutableStateOf(false) }
    LaunchedEffect(download.id, download.status, download.canResume) {
        canUpdateLink = onCanUpdateLink(download.id)
    }
    var copied by remember(download.id, download.sourceUrl) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) { kotlinx.coroutines.delay(1500); copied = false }
    }
    val resources = localizedResources()
    val locale = resources.configuration.locales[0]
    val date = remember(download.timestamp, locale) {
        java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT, locale)
            .format(java.util.Date(download.timestamp))
    }
    BrowserAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.download_details)) },
        scrollableContent = true,
        text = {
            Column(Modifier.padding(4.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(download.filename, style = MaterialTheme.typography.titleMedium)
                if (download.recordOnly) Text(stringResource(R.string.download_record_only))
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    color = BrowserColors.recessedWell,
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(stringResource(when (download.status) {
                            DownloadStatus.DOWNLOADING -> R.string.download_filter_active
                            DownloadStatus.COMPLETED -> R.string.download_filter_completed
                            DownloadStatus.PAUSED -> R.string.download_filter_paused
                            DownloadStatus.FAILED -> R.string.download_filter_failed
                            DownloadStatus.QUEUED -> R.string.download_queued
                            DownloadStatus.WAITING_NETWORK -> R.string.download_waiting_network
                            DownloadStatus.SAVING -> R.string.download_saving
                        }), style = MaterialTheme.typography.bodySmall)
                        if (download.status == DownloadStatus.FAILED) Text(stringResource(when (download.failure) {
                            DownloadFailure.AUTHORIZATION -> R.string.download_error_authorization
                            DownloadFailure.NOT_FOUND -> R.string.download_error_not_found
                            DownloadFailure.SERVER -> R.string.download_error_server
                            DownloadFailure.STORAGE -> R.string.download_error_storage
                            DownloadFailure.SOURCE_UNAVAILABLE -> R.string.download_error_source
                            DownloadFailure.NETWORK -> R.string.download_error_network
                            DownloadFailure.UNSUPPORTED -> R.string.download_error_unsupported
                            DownloadFailure.CANNOT_RESUME -> R.string.download_link_cannot_resume
                            // A record from before the field existed, or a legacy system task
                            // whose reason only the platform manager knows.
                            null -> R.string.download_error_unknown
                        }), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        Text(stringResource(R.string.download_detail_progress, formatBytes(download.bytesDownloaded),
                            if (download.totalBytes > 0) formatBytes(download.totalBytes) else "—", download.threadCount),
                            style = MaterialTheme.typography.bodySmall)
                        Text(stringResource(R.string.download_confirm_destination, localizeDownloadDirectory(resources, download.destinationLabel)),
                            style = MaterialTheme.typography.bodySmall)
                        Text(stringResource(R.string.download_created, date), style = MaterialTheme.typography.bodySmall)
                    }
                }
                download.sourceUrl?.let { url ->
                    Text(stringResource(R.string.download_confirm_source), style = MaterialTheme.typography.labelMedium)
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.small,
                        color = BrowserColors.recessedWell,
                    ) {
                        Text(url, maxLines = 4, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(12.dp))
                    }
                }
                if (canUpdateLink) BrowserActionPill(stringResource(R.string.download_update_link), onUpdateLink)
            }
        },
        confirmButton = {
            download.sourceUrl?.let { url ->
                BrowserTextButton(onClick = {
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(
                        ClipData.newPlainText(resources.getString(R.string.download_confirm_source), url))
                    copied = true
                }) { Text(stringResource(if (copied) R.string.plain_text_copied else R.string.download_copy_source)) }
            }
        },
        dismissButton = {
            BrowserTextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_close)) }
        },
    )
}

@Composable
private fun UpdateDownloadLinkDialog(download: DownloadItem, onApply: suspend (String) -> Int?, onDismiss: () -> Unit) {
    var url by rememberSaveable(download.id) { mutableStateOf("") }
    var error by remember { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    BrowserAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.download_update_link)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(download.filename, style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.download_update_link_hint), style = MaterialTheme.typography.bodySmall)
                BrowserTextField(url, stringResource(R.string.download_new_link), { url = it; error = null },
                    enabled = !busy,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri),
                    errorMessage = error?.let { stringResource(it) })
            }
        },
        confirmButton = {
            BrowserTextButton(onClick = {
                busy = true
                scope.launch {
                    try {
                        error = onApply(url)
                        if (error == null) onDismiss()
                    } finally {
                        busy = false
                    }
                }
            }, enabled = url.isNotBlank() && !busy && download.canResume &&
                download.status in setOf(DownloadStatus.PAUSED, DownloadStatus.FAILED)) {
                Text(stringResource(R.string.download_update_and_resume))
            }
        },
        dismissButton = { BrowserTextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.action_cancel)) } },
        scrollableContent = true,
    )
}

@Composable
private fun DownloadItemRow(
    download: DownloadItem,
    selecting: Boolean,
    selected: Boolean,
    onToggleSelection: () -> Unit,
    onCancel: () -> Unit,
    onPause: () -> Unit,
    onRetry: () -> Unit,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
    onDetails: () -> Unit,
) {
    val textResources = localizedResources()
    var expanded by rememberSaveable { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .libraryItemSelection(
                selecting = selecting,
                selected = selected,
                selectionLabel = stringResource(R.string.ui_select_downloads),
                onOpen = { if (download.status == DownloadStatus.COMPLETED && !download.recordOnly) onOpen() else onDetails() },
                onToggleSelection = onToggleSelection,
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // The status glyph: a download moving from running to done, or failing, changes what this
        // row means. Fading the glyph and its tint across says that happened, where swapping both on
        // one frame made the row look replaced.
        val statusIcon = when (download.status) {
            DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED, DownloadStatus.WAITING_NETWORK, DownloadStatus.SAVING -> R.drawable.ic_ui_download
            DownloadStatus.COMPLETED -> downloadFileIcon(download.filename, download.mimeType)
            DownloadStatus.FAILED -> R.drawable.ic_ui_close
            DownloadStatus.PAUSED -> R.drawable.ic_ui_pause
        }
        AnimatedContent(
            targetState = statusIcon,
            transitionSpec = {
                fadeIn(BrowserMotion.contentCross()) togetherWith fadeOut(BrowserMotion.contentCross())
            },
            label = "downloadStatusIcon",
        ) { icon ->
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = animateColorAsState(
                    targetValue = when (download.status) {
                        DownloadStatus.FAILED -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    animationSpec = BrowserMotion.contentCross(),
                    label = "downloadStatusTint",
                ).value,
            )
        }

        Spacer(modifier = Modifier.width(16.dp))

        // Content
        Column(
            modifier = Modifier.weight(1f)
        ) {
            Text(
                text = download.filename,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = if (androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f) Int.MAX_VALUE else 3,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(modifier = Modifier.height(4.dp))

            if (download.recordOnly) Text(stringResource(R.string.download_record_only),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            else when (download.status) {
                DownloadStatus.DOWNLOADING -> {
                    Text(
                        text = if (download.totalBytes > 0) textResources.getString(R.string.ui_connections, download.progress, download.threadCount, formatBytes(download.bytesDownloaded), formatBytes(download.totalBytes))
                        else textResources.getString(R.string.download_progress_unknown, formatBytes(download.bytesDownloaded), download.threadCount),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Spacer(modifier = Modifier.height(4.dp))

                    if (download.bytesPerSecond > 0) {
                        val speed = formatBytes(download.bytesPerSecond)
                        val label = if (download.totalBytes > 0) {
                            val seconds = (download.totalBytes - download.bytesDownloaded).coerceAtLeast(0) / download.bytesPerSecond
                            textResources.getString(R.string.download_speed_eta, speed, seconds.toString())
                        } else textResources.getString(R.string.ui_player_network_speed, speed)
                        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    if (download.totalBytes <= 0) LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) else LinearProgressIndicator(
                        progress = { download.progress / 100f },
                        modifier = Modifier.fillMaxWidth(),
                        gapSize = 0.dp,
                        drawStopIndicator = {},
                    )
                }
                DownloadStatus.QUEUED, DownloadStatus.WAITING_NETWORK, DownloadStatus.SAVING -> {
                    Text(stringResource(when(download.status) {
                        DownloadStatus.SAVING -> R.string.download_saving
                        DownloadStatus.WAITING_NETWORK -> R.string.download_waiting_network
                        else -> R.string.download_queued
                    }), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(modifier = Modifier.height(4.dp))
                    if (download.status == DownloadStatus.SAVING) LinearProgressIndicator(
                        progress = { download.savingProgress / 100f },
                        modifier = Modifier.fillMaxWidth(),
                        gapSize = 0.dp,
                        drawStopIndicator = {},
                    )
                    else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                DownloadStatus.COMPLETED -> {
                    Text(
                        text = textResources.getString(R.string.ui_completed, formatBytes(download.totalBytes), localizeDownloadDirectory(textResources, download.destinationLabel)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                DownloadStatus.FAILED -> {
                    Text(
                        text = textResources.getString(R.string.ui_download_failed, localizeDownloadDirectory(textResources, download.destinationLabel)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                DownloadStatus.PAUSED -> {
                    Text(
                        text = textResources.getString(
                            if (download.canResume) R.string.ui_download_interrupted_retry_available
                            else R.string.download_paused_unavailable,
                            download.progress,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // A finished file opens from a tap on the row itself; the row keeps only the actions
        // that have no equivalent gesture (pause, resume) and the overflow menu.
        val rowAction = download.status.active && download.canPause ||
            download.canResume && (download.status == DownloadStatus.PAUSED || download.status == DownloadStatus.FAILED)
        if (rowAction) {
            if (selecting) Spacer(Modifier.size(48.dp))
            else if (download.status.active && download.canPause) {
                BrowserIconAction(R.drawable.ic_ui_pause, stringResource(R.string.download_row_pause, download.filename), onClick = onPause)
            } else {
                val action = if (download.status == DownloadStatus.PAUSED && !download.requiresNewRequest) {
                    R.string.download_row_resume
                } else {
                    R.string.download_row_retry
                }
                BrowserIconAction(R.drawable.ic_ui_play, stringResource(action, download.filename), onClick = onRetry)
            }
        }
        LibraryItemTrailingSlot(selecting, selected) {
            Box {
                BrowserIconAction(R.drawable.ic_ui_more, stringResource(R.string.download_row_more, download.filename)) { expanded = true }
                BrowserDropdownMenu(expanded, { expanded = false }) {
                    BrowserDropdownMenuItem(text = { Text(stringResource(R.string.download_details)) }, onClick = { expanded = false; onDetails() })
                    if (download.status == DownloadStatus.COMPLETED && download.canResume) {
                        BrowserDropdownMenuItem(text = { Text(stringResource(R.string.download_redownload)) }, onClick = { expanded = false; onRetry() })
                    }
                    BrowserDropdownMenuItem(text = { Text(stringResource(if (download.status.active) R.string.ui_cancel_download else R.string.download_delete), color = MaterialTheme.colorScheme.error) },
                        onClick = { expanded = false; if (download.status.active) onCancel() else onDelete() })
                }
            }
        }
    }
}

@Composable
private fun DeleteDownloadDialog(
    stateKey: Any,
    title: String,
    message: String,
    onConfirm: (deleteFiles: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val textResources = localizedResources()
    var deleteFiles by rememberSaveable(stateKey) { mutableStateOf(false) }
    BrowserAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(message)
                listOf(false, true).forEach { files ->
                    BrowserListItem(
                        title = textResources.getString(if (files) R.string.ui_delete_records_and_files else R.string.ui_delete_records_only),
                        onClick = { deleteFiles = files },
                        selected = deleteFiles == files,
                        role = androidx.compose.ui.semantics.Role.RadioButton,
                        contentPadding = PaddingValues(vertical = 4.dp),
                        leading = { RadioButton(selected = deleteFiles == files, onClick = null) },
                    )
                }
            }
        },
        confirmButton = {
            BrowserTextButton(onClick = { onConfirm(deleteFiles) },
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                Text(textResources.getString(R.string.cd_delete))
            }
        },
        dismissButton = {
            BrowserTextButton(onClick = onDismiss) { Text(textResources.getString(R.string.action_cancel)) }
        },
    )
}
