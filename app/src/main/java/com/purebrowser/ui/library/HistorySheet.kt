package com.purebrowser.ui.library

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.purebrowser.ui.components.BrowserGroupDivider
import com.purebrowser.ui.components.BrowserTextButton
import com.purebrowser.ui.components.LibraryListReserve
import com.purebrowser.ui.components.LibrarySheetLayout
import com.purebrowser.R
import com.purebrowser.data.HistoryEntry
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import com.purebrowser.ui.shell.BrowserBottomSheet
import com.purebrowser.ui.shell.BrowserSheetHeader
import com.purebrowser.ui.shell.LibraryFooter
import com.purebrowser.ui.shell.LibraryItemMenu
import com.purebrowser.ui.shell.LibrarySearchField
import com.purebrowser.ui.shell.LibrarySelectAllRow
import com.purebrowser.ui.shell.userItemMotion
import com.purebrowser.ui.shell.libraryItemSelection
import com.purebrowser.ui.shell.LibraryItemTrailingSlot
import com.purebrowser.ui.shell.BrowserConfirmDialog
import com.purebrowser.ui.shell.localizedResources

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun HistorySheet(
    history: List<HistoryEntry>, query: String, loading: Boolean, hasMore: Boolean, error: Boolean,
    onQueryChange: (String) -> Unit, onLoadMore: () -> Unit,
    onSelectHistory: (String) -> Unit, onOpenNewTab: (String) -> Unit, onCopy: (String) -> Unit,
    onDeleteHistory: (Set<Long>) -> Unit, onClearAll: () -> Unit, onDismiss: () -> Unit,
) {
    var selected by remember(query) { mutableStateOf<Set<Long>>(emptySet()) }
    var selecting by remember(query) { mutableStateOf(false) }
    // A page change (search, clear, restore replacement or deletion) can remove rows without a
    // new query. Selections only count and act on IDs present in the current loaded history;
    // scrolling never removes loaded rows, so a row scrolled out of view stays selected.
    val historyIds = remember(history) { history.mapTo(HashSet()) { it.id } }
    val selectedIds = remember(selected, historyIds) { selected.filterTo(HashSet()) { it in historyIds } }
    var deleteSelected by remember(selectedIds) { mutableStateOf(false) }
    LaunchedEffect(historyIds) {
        if (selected.any { it !in historyIds }) selected = selected.filterTo(HashSet()) { it in historyIds }
    }
    val resources = localizedResources()
    val largeText = androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val locale = resources.configuration.locales[0]
    val dateFormatter = remember(locale) {
        DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)
    }
    val timeFormatter = remember(locale) {
        DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale)
    }
    val groups = remember(history, zone) {
        history.groupBy { Instant.ofEpochMilli(it.visitTime).atZone(zone).toLocalDate() }
    }
    BrowserBottomSheet(onDismissRequest = onDismiss) {
        val close = com.purebrowser.ui.shell.browserSheetDismiss()
        val back = { if (selecting) { selecting = false; selected = emptySet() } else close() }
        BackHandler(enabled = selecting, onBack = back)
        LibrarySheetLayout(Modifier.fillMaxWidth().fillMaxHeight(.9f).padding(horizontal = 12.dp), controls = {
            BrowserSheetHeader(stringResource(R.string.history_title), onBack = back) {
                if (selecting) {
                    BrowserTextButton(onClick = { deleteSelected = true }, enabled = selectedIds.isNotEmpty(), destructive = true) {
                        Text(stringResource(R.string.cd_delete))
                    }
                } else {
                    BrowserTextButton(onClick = onClearAll, enabled = history.isNotEmpty(), destructive = true) { Text(stringResource(R.string.ui_clear)) }
                }
            }
            LibrarySearchField(query, stringResource(R.string.history_search), onQueryChange = onQueryChange)
            if (selecting) LibrarySelectAllRow(
                allSelected = history.isNotEmpty() && history.all { it.id in selectedIds },
                onToggleSelectAll = { selected = if (it) history.map { entry -> entry.id }.toSet() else emptySet() },
            )
        }) {
            val pinDates = maxHeight >= LibraryListReserve
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
                if (history.isEmpty() && !loading) item {
                    Text(stringResource(if (error) R.string.library_load_failed else if (query.isBlank()) R.string.history_empty else R.string.library_no_results),
                        modifier = Modifier.padding(vertical = 40.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                groups.forEach { (date, entries) ->
                    val dateLabel: @Composable () -> Unit = {
                        Text(when (date) {
                            today -> resources.getString(R.string.history_today)
                            today.minusDays(1) -> resources.getString(R.string.history_yesterday)
                            else -> dateFormatter.format(date)
                        }, modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer)
                            .padding(vertical = 12.dp), style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (pinDates) stickyHeader(key = date.toString()) { dateLabel() }
                    else item(key = date.toString()) { dateLabel() }
                    items(entries, key = { it.id }) { entry ->
                        Column(userItemMotion()) {
                            Row(Modifier.fillMaxWidth().libraryItemSelection(
                                selecting = selecting, selected = entry.id in selectedIds,
                                selectionLabel = stringResource(R.string.history_select),
                                onOpen = { onSelectHistory(entry.url) },
                                onToggleSelection = {
                                    selecting = true
                                    selected = if (entry.id in selectedIds) selected - entry.id else selected + entry.id
                                },
                            ).padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Icon(painterResource(R.drawable.ic_ui_history), null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(entry.title.ifBlank { entry.url }, style = MaterialTheme.typography.bodyLarge,
                                        maxLines = if (largeText) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
                                    if (entry.title.isNotBlank() && entry.title != entry.url) Text(entry.url, style = MaterialTheme.typography.bodySmall,
                                        maxLines = if (largeText) Int.MAX_VALUE else 1,
                                        overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    if (largeText) Text(timeFormatter.format(Instant.ofEpochMilli(entry.visitTime).atZone(zone)),
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (!largeText) {
                                    Spacer(Modifier.width(8.dp))
                                    Text(timeFormatter.format(Instant.ofEpochMilli(entry.visitTime).atZone(zone)),
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                LibraryItemTrailingSlot(selecting, entry.id in selectedIds) {
                                    LibraryItemMenu(onOpenNewTab = { onOpenNewTab(entry.url) }, onCopy = { onCopy(entry.url) },
                                        onDelete = { onDeleteHistory(setOf(entry.id)) })
                                }
                            }
                            BrowserGroupDivider(inset = 0.dp)
                        }
                    }
                }
                item { LibraryFooter(loading, hasMore, onLoadMore, error) }
            }
        }
    }
    if (deleteSelected) BrowserConfirmDialog(destructive = true,
        title = stringResource(R.string.history_delete_selected),
        message = stringResource(R.string.history_selected, selectedIds.size),
        confirmText = stringResource(R.string.cd_delete),
        onConfirm = {
            onDeleteHistory(selectedIds)
            selected = emptySet(); selecting = false; deleteSelected = false
        },
        onDismiss = { deleteSelected = false },
    )
}
