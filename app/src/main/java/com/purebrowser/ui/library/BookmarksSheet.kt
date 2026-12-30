package com.purebrowser.ui.library

import androidx.compose.ui.draw.alpha
import com.purebrowser.ui.components.browserCombinedClickable
import com.purebrowser.ui.components.BrowserDropdownMenuItem
import com.purebrowser.ui.components.browserFocusRing
import androidx.compose.ui.semantics.Role

import com.purebrowser.ui.components.BrowserTextButton
import com.purebrowser.ui.components.BrowserTextField
import com.purebrowser.ui.components.LibrarySheetLayout
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.zIndex
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.data.Bookmark
import com.purebrowser.data.BookmarkFolder
import com.purebrowser.data.BookmarkFolders
import com.purebrowser.ui.shell.BrowserDropdownMenu
import com.purebrowser.ui.shell.BrowserFullscreenSheet
import com.purebrowser.ui.shell.BrowserIconAction
import com.purebrowser.ui.shell.BrowserSheetHeader
import com.purebrowser.ui.shell.LibraryFooter
import com.purebrowser.ui.shell.LibrarySearchField
import com.purebrowser.ui.shell.LibrarySelectAllRow
import com.purebrowser.ui.shell.libraryItemSelection
import com.purebrowser.ui.shell.LibraryItemTrailingSlot
import com.purebrowser.ui.shell.sheetInsetsPadding
import com.purebrowser.ui.shell.BrowserAlertDialog

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BookmarksSheet(
    bookmarks: List<Bookmark>, query: String, loading: Boolean, hasMore: Boolean, error: Boolean,
    onQueryChange: (String) -> Unit, onLoadMore: () -> Unit,
    onSelectBookmark: (String) -> Unit, onOpenNewTab: (String) -> Unit,
    homepageUrls: Set<String>, onAddToHome: (Bookmark) -> Unit,
    onEditBookmark: (Bookmark) -> Unit, onCopy: (String) -> Unit,
    onDeleteBookmark: (Bookmark) -> Unit,
    onDeleteBookmarks: (Set<Long>) -> Unit,
    onDismiss: () -> Unit,
    onImport: () -> Unit, onExport: () -> Unit, transferBusy: Boolean,
    library: BookmarkLibrary,
) {
    var actions by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var selecting by remember { mutableStateOf(false) }
    var editingFolderId by rememberSaveable { mutableStateOf<Long?>(null) }
    var folderEditor by rememberSaveable { mutableStateOf(false) }
    var folderName by rememberSaveable(editingFolderId, folderEditor) {
        mutableStateOf(library.folders.firstOrNull { it.id == editingFolderId }?.title.orEmpty())
    }
    val editingFolder = editingFolderId?.let { id -> library.folders.firstOrNull { it.id == id } }
    fun closeFolderEditor() { folderEditor = false; editingFolderId = null; folderName = "" }
    var movingBookmarks by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var copying by remember { mutableStateOf<Bookmark?>(null) }
    var movingFolder by remember { mutableStateOf<BookmarkFolder?>(null) }
    copying?.let { source ->
        BookmarkFolderPicker(library.folders, library.folders, onSelect = { target ->
            copying = null
            if (target != source.folderId) library.mutate {
                check(copyBookmark(source.id, target))
            }
        }, onDismiss = { copying = null }, title = stringResource(R.string.bookmark_copy_to))
    }
    var deleteFolder by remember { mutableStateOf<BookmarkFolder?>(null) }
    val folders = library.folders
    // Selection is checked against the currently loaded bookmarks: a restore or refresh may
    // remove rows without changing the query, while scrolling never drops loaded rows.
    val bookmarkIds = remember(bookmarks) { bookmarks.mapTo(HashSet()) { it.id } }
    val selectedIds = remember(selected, bookmarkIds) { selected.filterTo(HashSet()) { it in bookmarkIds } }
    var deleteSelected by remember(selectedIds) { mutableStateOf(false) }
    LaunchedEffect(bookmarkIds) {
        if (selected.any { it !in bookmarkIds }) selected = selected.filterTo(HashSet()) { it in bookmarkIds }
    }
    // Search results span folders. Resolve every path once per folder list rather than walking
    // the parent chain for each visible row; with a 50-row page that was quadratic.
    val folderPaths = remember(folders) { BookmarkFolders.paths(folders) }
    val parentId = library.path.lastOrNull()?.parentId ?: 0L
    val listState = rememberLazyListState()
    val drag = remember(listState) { BookmarkDragState(listState) }
    val haptic = LocalHapticFeedback.current
    val edge = with(LocalDensity.current) { 64.dp.toPx() }
    // These maps are read on every frame of a drag; rebuilding them from the list on each
    // recomposition made a long bookmark folder quadratic while a row was being moved.
    val folderRows = remember(folders, library.folderId, query) {
        if (query.isBlank()) folders.filter { it.parentId == library.folderId } else emptyList()
    }
    val bookmarksById = remember(bookmarks) { bookmarks.associateBy { it.id } }
    val keys = remember(folderRows, bookmarks) { folderRows.map { -it.id } + bookmarks.map { it.id } }
    val keySet = remember(keys) { keys.toSet() }
    val visibleOrder = remember(drag.order, keySet) { drag.order.filter { it in keySet } }
    val foldersById = remember(folderRows) { folderRows.associateBy { -it.id } }
    LaunchedEffect(keys, library.busy) { drag.sync(keys, library.busy) }
    LaunchedEffect(library.folderId, query) {
        drag.cancel(keys); selected = emptySet(); selecting = false
        listState.scrollToItem(0)
    }
    val canLoadMore by rememberUpdatedState(hasMore && !loading && !error)
    val loadMore by rememberUpdatedState(onLoadMore)
    LaunchedEffect(drag.active) {
        if (drag.active != null) drag.scrollAtEdge(edge) {
            if (canLoadMore) loadMore()
        }
    }
    DisposableEffect(drag) { onDispose { drag.cancel() } }
    fun finishDrag() {
        drag.finish()?.let { library.moveRelative(kotlin.math.abs(it.key), it.key < 0, kotlin.math.abs(it.anchor), it.after) }
    }
    fun accessibleMove(key: Long, direction: Int): Boolean {
        if (library.busy || drag.active != null) return false
        val peers = keys.filter { (it < 0) == (key < 0) }
        val anchor = peers.getOrNull(peers.indexOf(key) + direction) ?: return false
        library.moveRelative(kotlin.math.abs(key), key < 0, kotlin.math.abs(anchor), direction > 0)
        return true
    }
    val back = {
        if (drag.active != null) drag.cancel(keys)
        else if (selecting) { selecting = false; selected = emptySet() }
        else if (library.folderId != 0L) {
            if (!library.busy) library.openFolder(parentId)
        }
        else onDismiss()
    }
    BrowserFullscreenSheet(onDismissRequest = back,
        dismissEnabled = !library.busy || library.folderId == 0L) {
    androidx.activity.compose.BackHandler(enabled = selecting || drag.active != null || library.folderId != 0L, onBack = back)
    val dismiss = com.purebrowser.ui.shell.browserSheetDismiss()
    Surface(Modifier.fillMaxSize()) {
        LibrarySheetLayout(Modifier.fillMaxSize().sheetInsetsPadding().padding(horizontal = 12.dp), controls = {
            BrowserSheetHeader(stringResource(R.string.bookmarks_title),
                onBack = if (selecting || drag.active != null || library.folderId != 0L) back else dismiss) {
                if (selecting) {
                    BrowserTextButton(onClick = { movingBookmarks = selectedIds },
                        enabled = selectedIds.isNotEmpty() && !library.busy && drag.active == null) { Text(stringResource(R.string.bookmarks_move)) }
                    BrowserTextButton(onClick = { deleteSelected = true },
                        enabled = selectedIds.isNotEmpty() && !library.busy && drag.active == null, destructive = true) { Text(stringResource(R.string.cd_delete)) }
                } else {
                    Box {
                        BrowserIconAction(R.drawable.ic_ui_more, stringResource(R.string.bookmarks_transfer), !transferBusy && !library.busy && drag.active == null) { actions = true }
                        BrowserDropdownMenu(actions, onDismissRequest = { actions = false }) {
                            BrowserDropdownMenuItem(text = { Text(stringResource(R.string.bookmarks_new_folder)) }, onClick = {
                                actions = false; editingFolderId = null; folderName = ""; folderEditor = true
                            })
                            BrowserDropdownMenuItem(text = { Text(stringResource(R.string.bookmarks_import)) }, onClick = { actions = false; onImport() })
                            BrowserDropdownMenuItem(text = { Text(stringResource(R.string.bookmarks_export)) }, onClick = { actions = false; onExport() })
                        }
                    }
                }
            }
            if (library.path.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                library.path.forEachIndexed { index, folder ->
                    if (index > 0) Text("›")
                    BrowserTextButton(onClick = { drag.cancel(keys); library.openFolder(folder.id) }, enabled = !library.busy) { Text(folder.title) }
                }
            }
            LibrarySearchField(query, stringResource(R.string.bookmarks_search), enabled = !library.busy, onQueryChange = {
                if (!library.busy) { drag.cancel(keys); onQueryChange(it) }
            })
            if (selecting) LibrarySelectAllRow(
                allSelected = bookmarks.isNotEmpty() && bookmarks.all { it.id in selectedIds },
                onToggleSelectAll = {
                    if (drag.active == null && !library.busy) selected = if (it) bookmarks.map { bookmark -> bookmark.id }.toSet() else emptySet()
                },
                enabled = !library.busy && drag.active == null,
            )
            if (library.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }) {
            val largeText = androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f
            LazyColumn(Modifier.fillMaxSize(), state = listState, userScrollEnabled = drag.active == null,
                contentPadding = PaddingValues(bottom = 16.dp)) {
                items(visibleOrder, key = { it }) { key ->
                    val folder = foldersById[key]
                    val bookmark = bookmarksById[key]
                    val dragging = drag.active == key
                    var menu by remember { mutableStateOf(false) }
                    val rowMotion = Modifier.animateItem(
                        fadeInSpec = com.purebrowser.ui.shell.BrowserMotion.itemFadeIn(),
                        placementSpec = if (dragging) null else com.purebrowser.ui.shell.BrowserMotion.chromeSpatial(),
                        fadeOutSpec = com.purebrowser.ui.shell.BrowserMotion.itemFadeOut(),
                    )
                        .zIndex(if (dragging) 1f else 0f)
                        .graphicsLayer { translationY = drag.translation(key); shadowElevation = if (dragging) 8.dp.toPx() else 0f }
                        .background(if (dragging) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surface)
                    if (folder != null) {
                        val openFolder = if (selecting) Modifier else Modifier
                            .browserFocusRing(MaterialTheme.shapes.small, !library.busy, inset = true).browserCombinedClickable(
                            enabled = !library.busy,
                            role = Role.Button,
                            onClick = { if (!selecting && !library.busy) library.openFolder(folder.id) },
                            onLongClick = { if (!library.busy) { selecting = true; haptic.performHapticFeedback(HapticFeedbackType.LongPress) } },
                            onLongClickLabel = stringResource(R.string.bookmarks_organize),
                        )
                        Row(rowMotion.fillMaxWidth().heightIn(min = 56.dp).then(openFolder)
                            .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            BookmarkDragHandle(key, drag, !library.busy,
                                onStart = { haptic.performHapticFeedback(HapticFeedbackType.LongPress) },
                                onEnd = ::finishDrag, onMove = { accessibleMove(key, it) })
                            Icon(painterResource(R.drawable.ic_ui_folder), null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (library.busy) 0.38f else 1f))
                            Spacer(Modifier.width(12.dp))
                            Text(folder.title, Modifier.weight(1f).alpha(if (library.busy) 0.38f else 1f),
                                maxLines = if (largeText) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
                            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                                // Folder actions conflict with a bookmark selection; the slot keeps its size.
                                if (!selecting) BrowserIconAction(R.drawable.ic_ui_more, stringResource(R.string.library_item_actions), !library.busy && drag.active == null) { menu = true }
                                BrowserDropdownMenu(menu, { menu = false }) {
                                    BrowserDropdownMenuItem(text = { Text(stringResource(R.string.bookmarks_rename_folder)) }, onClick = {
                                        menu = false; editingFolderId = folder.id; folderName = folder.title; folderEditor = true
                                    })
                                    BrowserDropdownMenuItem(text = { Text(stringResource(R.string.bookmarks_move)) }, onClick = { menu = false; movingFolder = folder })
                                    BrowserDropdownMenuItem(text = { Text(stringResource(R.string.cd_delete), color = MaterialTheme.colorScheme.error) }, onClick = { menu = false; deleteFolder = folder })
                                }
                            }
                        }
                    } else if (bookmark != null) {
                        Row(rowMotion.fillMaxWidth().libraryItemSelection(
                            selecting = selecting, selected = bookmark.id in selectedIds,
                            selectionLabel = stringResource(R.string.bookmarks_select),
                            enabled = !library.busy,
                            onOpen = { if (!library.busy) onSelectBookmark(bookmark.url) },
                            onToggleSelection = {
                                if (!library.busy && drag.active == null) {
                                    if (!selecting) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    selecting = true
                                    selected = if (bookmark.id in selectedIds) selected - bookmark.id else selected + bookmark.id
                                }
                            }).padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (query.isBlank()) BookmarkDragHandle(key, drag, !library.busy,
                                onStart = { haptic.performHapticFeedback(HapticFeedbackType.LongPress) },
                                onEnd = ::finishDrag, onMove = { accessibleMove(key, it) })
                            Box(Modifier.alpha(if (library.busy) 0.38f else 1f)) { BookmarkIcon(bookmark.url) }
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f).alpha(if (library.busy) 0.38f else 1f)) {
                                Text(bookmark.title, style = MaterialTheme.typography.bodyLarge,
                                    maxLines = if (largeText) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
                                Text(bookmark.url, style = MaterialTheme.typography.bodySmall, maxLines = if (largeText) Int.MAX_VALUE else 1,
                                    overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (query.isNotBlank() && bookmark.folderId != 0L) Text(
                                    folderPaths[bookmark.folderId].orEmpty().joinToString(" / ") { it.title },
                                    style = MaterialTheme.typography.bodySmall, maxLines = if (largeText) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
                            }
                            LibraryItemTrailingSlot(selecting, bookmark.id in selectedIds, enabled = !library.busy) {
                                Box {
                                    BrowserIconAction(R.drawable.ic_ui_more, stringResource(R.string.library_item_actions), !library.busy) { menu = true }
                                    BrowserDropdownMenu(menu, { menu = false }) {
                                        BrowserDropdownMenuItem(text = { Text(stringResource(R.string.context_open_new_tab)) }, onClick = { menu = false; onOpenNewTab(bookmark.url) })
                                        BrowserDropdownMenuItem(text = { Text(stringResource(R.string.library_edit_bookmark)) }, onClick = { menu = false; onEditBookmark(bookmark) })
                                        val onHome = bookmark.url in homepageUrls
                                        BrowserDropdownMenuItem(
                                            text = { Text(stringResource(if (onHome) R.string.bookmark_on_home else R.string.bookmark_send_home)) },
                                            enabled = !onHome && com.purebrowser.core.UrlUtils.isHttpUrl(bookmark.url),
                                            onClick = { menu = false; onAddToHome(bookmark) },
                                        )
                                        BrowserDropdownMenuItem(text = { Text(stringResource(R.string.bookmarks_move)) }, onClick = { menu = false; movingBookmarks = setOf(bookmark.id) })
                                        BrowserDropdownMenuItem(text = { Text(stringResource(R.string.bookmark_copy_to)) }, onClick = { menu = false; copying = bookmark })
                                        BrowserDropdownMenuItem(text = { Text(stringResource(R.string.context_copy_link)) }, onClick = { menu = false; onCopy(bookmark.url) })
                                        BrowserDropdownMenuItem(text = { Text(stringResource(R.string.cd_delete), color = MaterialTheme.colorScheme.error) }, onClick = { menu = false; onDeleteBookmark(bookmark) })
                                    }
                                }
                            }
                        }
                    }
                }
                if (keys.isEmpty() && !loading) item {
                    Text(stringResource(if (error) R.string.library_load_failed else if (query.isBlank()) R.string.bookmarks_empty else R.string.library_no_results),
                        modifier = Modifier.padding(vertical = 40.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                item { LibraryFooter(loading, hasMore, onLoadMore, error, enabled = !library.busy) }
            }
        }
    }
    }
    if (folderEditor) BrowserAlertDialog(onDismissRequest = ::closeFolderEditor,
        title = { Text(stringResource(if (editingFolderId == null) R.string.bookmarks_new_folder else R.string.bookmarks_rename_folder)) },
        text = { BrowserTextField(folderName, stringResource(R.string.bookmarks_folder_name),
            { folderName = it.take(BookmarkFolders.MAX_NAME) }) },
        confirmButton = { BrowserTextButton(enabled = folderName.isNotBlank() && (editingFolderId == null || editingFolder != null), onClick = {
            val folder = editingFolder; val name = folderName; val target = library.folderId
            val isNew = editingFolderId == null
            library.mutate { if (isNew) addFolder(name, target) else if (folder != null) updateFolder(folder.id, name, folder.parentId) }
            closeFolderEditor()
        }) { Text(stringResource(R.string.bookmark_save)) } },
        dismissButton = { BrowserTextButton(onClick = ::closeFolderEditor) { Text(stringResource(R.string.action_cancel)) } })
    fun dismissMove() { movingBookmarks = emptySet(); movingFolder = null }
    if (movingBookmarks.isNotEmpty() || movingFolder != null) BookmarkFolderPicker(folders.filter { folder ->
        movingFolder?.let { parent -> folderPaths[folder.id].orEmpty().none { it.id == parent.id } } ?: true
    }, folders, onSelect = { target ->
        val folder = movingFolder; val ids = movingBookmarks
        library.mutate { if (folder == null) moveBookmarks(ids, target) else updateFolder(folder.id, folder.title, target) }
        dismissMove(); selected = emptySet(); selecting = false
    }, onDismiss = ::dismissMove)
    if (deleteSelected) com.purebrowser.ui.shell.BrowserConfirmDialog(destructive = true,
        title = stringResource(R.string.bookmarks_delete_selected),
        message = stringResource(R.string.bookmarks_selected, selectedIds.size),
        confirmText = stringResource(R.string.cd_delete),
        onConfirm = {
            val ids = selectedIds
            selected = emptySet(); selecting = false; deleteSelected = false
            onDeleteBookmarks(ids)
        },
        onDismiss = { deleteSelected = false },
    )
    deleteFolder?.let { folder -> com.purebrowser.ui.shell.BrowserConfirmDialog(destructive = true,
        title = folder.title,
        message = stringResource(R.string.bookmarks_remove_folder_note),
        confirmText = stringResource(R.string.cd_delete),
        onConfirm = { library.mutate { removeFolder(folder.id) }; deleteFolder = null },
        onDismiss = { deleteFolder = null },
    ) }
}

@Composable
private fun BookmarkDragHandle(key: Long, drag: BookmarkDragState, enabled: Boolean,
    onStart: () -> Unit, onEnd: () -> Unit, onMove: (Int) -> Boolean) {
    val label = stringResource(R.string.bookmarks_drag)
    val up = stringResource(R.string.bookmarks_move_up)
    val down = stringResource(R.string.bookmarks_move_down)
    val end by rememberUpdatedState(onEnd)
    val start by rememberUpdatedState(onStart)
    Box(Modifier.size(48.dp).semantics {
        contentDescription = label
        customActions = if (enabled) listOf(CustomAccessibilityAction(up) { onMove(-1) }, CustomAccessibilityAction(down) { onMove(1) }) else emptyList()
    }.pointerInput(key, enabled) {
        if (enabled) detectDragGestures(
            onDragStart = { if (drag.start(key)) start() },
            onDrag = { change, amount -> change.consume(); drag.drag(amount.y) },
            onDragEnd = { end() },
            onDragCancel = { if (drag.active == key) drag.cancel() },
        )
    }, contentAlignment = Alignment.Center) {
        Icon(painterResource(R.drawable.ic_ui_drag_handle), null, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f))
    }
}

@Composable
internal fun BookmarkFolderPicker(choices: List<BookmarkFolder>, all: List<BookmarkFolder>, onSelect: (Long) -> Unit, onDismiss: () -> Unit, title: String = stringResource(R.string.bookmarks_move_to), root: String = stringResource(R.string.bookmarks_root)) {
    val rows = remember(choices, all) {
        val paths = BookmarkFolders.paths(all)
        choices.map { it to paths.getValue(it.id).joinToString(" / ") { folder -> folder.title } }
            .sortedBy { it.second }
    }
    BrowserAlertDialog(onDismissRequest = onDismiss, title = { Text(title) },
        text = { LazyColumn(Modifier.heightIn(max = 400.dp), contentPadding = PaddingValues(vertical = 4.dp)) {
            item { BrowserTextButton(onClick = { onSelect(0) }) { Text(root) } }
            items(rows, key = { it.first.id }) { (folder, path) ->
                BrowserTextButton(onClick = { onSelect(folder.id) }) { Text(path) }
            }
        } }, confirmButton = {}, dismissButton = { BrowserTextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } })
}

@Composable
fun BookmarkImportDialog(data: com.purebrowser.data.BookmarkImport, busy: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    BrowserAlertDialog(onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.bookmarks_import)) },
        text = { Column {
            Text(stringResource(R.string.bookmarks_import_preview, data.entries.size, data.skipped))
            Text(pluralStringResource(R.plurals.bookmarks_folder_count, data.folders.size, data.folders.size))
        } },
        confirmButton = { BrowserTextButton(onClick = onConfirm, enabled = !busy) { Text(stringResource(R.string.bookmarks_import)) } },
        dismissButton = { BrowserTextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.action_cancel)) } })
}

@Composable
fun BookmarkExportDialog(result: com.purebrowser.data.BookmarkExportResult, onDismiss: () -> Unit) {
    BrowserAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.bookmarks_exported, result.count)) },
        text = if (result.unsupported > 0 || result.omitted > 0) {
            {
                Column(
                    Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()).padding(4.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (result.unsupported > 0) {
                        Text(pluralStringResource(R.plurals.bookmarks_export_unsupported, result.unsupported, result.unsupported))
                    }
                    if (result.omitted > 0) {
                        Text(pluralStringResource(R.plurals.bookmarks_exported_partial, result.count, result.count, result.omitted))
                    }
                }
            }
        } else null,
        confirmButton = {
            BrowserTextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_ok)) }
        },
    )
}
