package com.purebrowser.ui.devtools

import com.purebrowser.ui.components.BrowserErrorMessage

import com.purebrowser.ui.components.BrowserSecondaryButton
import com.purebrowser.ui.components.BrowserTextButton
import androidx.compose.ui.res.pluralStringResource
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.devtools.CookieResult
import com.purebrowser.devtools.CookieRow
import com.purebrowser.devtools.DevToolsSession
import com.purebrowser.devtools.PageResult
import com.purebrowser.devtools.StorageEntry
import com.purebrowser.devtools.StorageReader
import com.purebrowser.devtools.StorageSnapshot
import com.purebrowser.ui.shell.BrowserAlertDialog
import com.purebrowser.ui.shell.BrowserSheetHeader
import com.purebrowser.ui.shell.BrowserIconAction
import com.purebrowser.ui.components.BrowserActionPill
import com.purebrowser.ui.shell.LibrarySelectAllRow
import com.purebrowser.ui.shell.libraryItemSelection
import com.purebrowser.ui.shell.LibraryItemTrailingSlot
import com.purebrowser.ui.shell.localizedResources
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

private const val COOKIE_TAB = 0
private const val LOCAL_TAB = 1
private const val SESSION_TAB = 2
private const val MAX_COPY_CHARS = 8 * 1024 * 1024

private class StorageDeletion(
    val label: Int,
    val message: String,
    val perform: suspend () -> PageResult<Unit>,
)

/** Identity for a cookie; the row key adds an index because this can repeat. */
private fun cookieKey(cookie: CookieRow) =
    "${cookie.name}/${cookie.domain.orEmpty()}/${cookie.path.orEmpty()}"

/** One row's selection identity is the list key, so repeated name/domain/path stay apart. */
internal fun cookieRowKey(index: Int, cookie: CookieRow) = "${cookieKey(cookie)}/$index"

/** A cookie without both attributes cannot be turned into a removal header. */
private fun CookieRow.removable() = domain != null && path != null

private fun cookieMatchesQuery(cookie: CookieRow, query: String): Boolean =
    query.isBlank() || cookie.name.contains(query, true) || cookie.value.contains(query, true) ||
        cookie.domain.orEmpty().contains(query, true)

/** Resolves visible-index selection keys against the latest snapshot, keeping selection indices aligned. */
internal fun selectedRemovableCookieRows(
    cookies: List<CookieRow>?,
    query: String,
    selectedKeys: Set<String>,
): List<CookieRow> = cookies.orEmpty().filter { cookieMatchesQuery(it, query) }
    .mapIndexedNotNull { index, cookie ->
        cookie.takeIf { cookieRowKey(index, cookie) in selectedKeys && cookie.removable() }
    }

/** Rematch selected identities because removing an earlier cookie shifts every later row key. */
internal fun reconcileCookieSelection(
    previous: List<CookieRow>,
    current: List<CookieRow>,
    selectedKeys: Set<String>,
): Set<String> {
    val previousCounts = previous.groupingBy { it }.eachCount()
    val currentCounts = current.groupingBy { it }.eachCount()
    val selected = previous.mapIndexedNotNullTo(HashSet()) { index, cookie ->
        cookie.takeIf { cookieRowKey(index, cookie) in selectedKeys && previousCounts[cookie] == 1 }
    }
    return current.mapIndexedNotNullTo(HashSet()) { index, cookie ->
        // Identical duplicate rows have no stable identity after a removal; never guess which one failed.
        cookieRowKey(index, cookie).takeIf {
            cookie in selected && currentCounts[cookie] == 1 && cookie.removable()
        }
    }
}

/** Long-press and selection toggles accept only keys currently in [selectableKeys]. */
internal fun toggleStorageKey(
    selectedKeys: Set<String>,
    selectableKeys: Set<String>,
    key: String,
): Set<String>? {
    if (key !in selectableKeys) return null
    return if (key in selectedKeys) selectedKeys - key else selectedKeys + key
}

/** Kept by the tool while switching tabs; replaced when the page document changes. */
internal class StorageTabState {
    var cookies by mutableStateOf<CookieResult?>(null)
    var snapshot by mutableStateOf<StorageSnapshot?>(null)
    var selectedCookie by mutableStateOf<CookieRow?>(null)
    var selectedEntry by mutableStateOf<StorageEntry?>(null)
    var loadedRequest: List<Any?>? = null
}

@Composable
internal fun StorageTab(
    session: DevToolsSession?,
    pageUrl: String?,
    state: StorageTabState = remember { StorageTabState() },
    header: @Composable (() -> Unit) -> Unit = {},
) {
    val resources = localizedResources()
    var tab by rememberSaveable { mutableIntStateOf(COOKIE_TAB) }
    var query by rememberSaveable { mutableStateOf("") }
    var appliedQuery by rememberSaveable { mutableStateOf("") }
    var refresh by rememberSaveable { mutableIntStateOf(0) }
    var loadingMore by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val paginationScope = key(tab, refresh, session, session?.documentId, pageUrl, appliedQuery) {
        rememberCoroutineScope()
    }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var cookies by state::cookies
    var snapshot by state::snapshot
    var selectedCookie by state::selectedCookie
    var selectedEntry by state::selectedEntry
    var adding by remember { mutableStateOf(false) }
    var deletion by remember(state, pageUrl) { mutableStateOf<StorageDeletion?>(null) }
    var writing by remember { mutableStateOf(false) }
    var selecting by remember(query) { mutableStateOf(false) }
    var selectedKeys by remember(query) { mutableStateOf<Set<String>>(emptySet()) }
    val listState = rememberLazyListState()
    LaunchedEffect(query, tab) {
        if (tab == COOKIE_TAB) appliedQuery = "" else {
            delay(250)
            appliedQuery = query
        }
    }
    LaunchedEffect(tab, refresh, session?.documentId, pageUrl, appliedQuery) {
        if (session == null) {
            error = resources.getString(R.string.dev_storage_error, "WebView")
            return@LaunchedEffect
        }
        val request = listOf(tab, refresh, session.documentId, pageUrl, appliedQuery)
        if (state.loadedRequest == request) return@LaunchedEffect
        loading = true
        error = null
        try {
            when (tab) {
                COOKIE_TAB -> {
                    if (pageUrl.isNullOrBlank()) {
                        error = resources.getString(R.string.dev_storage_error, "URL")
                    } else when (val result = session.storage.cookies(pageUrl)) {
                        is PageResult.Ok -> cookies = result.value
                        is PageResult.Failed -> error = result.message ?: resources.getString(R.string.dev_storage_access_denied)
                        PageResult.Invalid, PageResult.Unavailable ->
                            error = resources.getString(R.string.dev_storage_access_denied)
                    }
                }
                else -> {
                    val storageKind = if (tab == LOCAL_TAB) com.purebrowser.devtools.StorageReader.Kind.LOCAL
                        else com.purebrowser.devtools.StorageReader.Kind.SESSION
                    when (val result = session.storage.list(storageKind, query = appliedQuery)) {
                        is PageResult.Ok -> snapshot = result.value
                        is PageResult.Failed -> error = result.message ?: resources.getString(R.string.dev_storage_access_denied)
                        PageResult.Invalid, PageResult.Unavailable ->
                            error = resources.getString(R.string.dev_storage_access_denied)
                    }
                }
            }
            if (error == null) state.loadedRequest = request
        } finally {
            loading = false
        }
    }
    val leaveSelection = { selecting = false; selectedKeys = emptySet<String>() }
    BackHandler(enabled = selectedCookie != null || selectedEntry != null || selecting) {
        if (selecting) leaveSelection()
        else {
            selectedCookie = null
            selectedEntry = null
        }
    }
    val storageKind = if (tab == LOCAL_TAB) StorageReader.Kind.LOCAL else StorageReader.Kind.SESSION
    val currentSnapshot = snapshot
    val currentCookies = cookies
    val visibleCookies = remember(currentCookies, query) {
        currentCookies?.cookies.orEmpty().filter { cookieMatchesQuery(it, query) }
    }
    // Only these can be selected: a cookie without domain and path has no removal header.
    val selectableKeys = remember(tab, visibleCookies, currentSnapshot) {
        if (tab == COOKIE_TAB) visibleCookies.mapIndexedNotNull { index, cookie ->
            cookieRowKey(index, cookie).takeIf { cookie.removable() }
        }.toSet()
        else currentSnapshot?.entries.orEmpty().map { it.name }.toSet()
    }
    var cookieRowsBeforeRefresh by remember(tab, query) { mutableStateOf(visibleCookies) }
    LaunchedEffect(tab, visibleCookies, selectableKeys) {
        selectedKeys = if (tab == COOKIE_TAB && cookieRowsBeforeRefresh !== visibleCookies) {
            reconcileCookieSelection(cookieRowsBeforeRefresh, visibleCookies, selectedKeys).intersect(selectableKeys)
        } else selectedKeys.intersect(selectableKeys)
        cookieRowsBeforeRefresh = visibleCookies
    }
    if (session != null && adding && (if (tab == COOKIE_TAB) currentCookies != null else currentSnapshot != null)) DevToolsEditDialog(
        title = stringResource(R.string.ui_add), initialName = "", initialValue = "",
        invalidMessage = if (tab == COOKIE_TAB) stringResource(R.string.dev_storage_cookie_invalid) else null,
        onApply = { name, value ->
            if (tab == COOKIE_TAB) session.storage.writeCookie(currentCookies!!, name, value)
            else session.storage.write(storageKind, currentSnapshot!!, name, value)
        },
        onApplied = { adding = false; refresh++ }, onDismiss = { adding = false },
    )
    deletion?.let { pending ->
        val feedback = LocalDevToolsFeedback.current
        BrowserAlertDialog(
            onDismissRequest = { if (!writing) deletion = null },
            title = { Text(stringResource(pending.label)) },
            text = { Text(pending.message) },
            confirmButton = {
                BrowserTextButton(destructive = true, enabled = !writing, onClick = {
                    writing = true
                    scope.launch {
                        try {
                            val result = pending.perform()
                            if (result !is PageResult.Ok) {
                                feedback((result as? PageResult.Failed)?.message ?: resources.getString(R.string.dev_edit_failed))
                            } else {
                                selecting = false
                                selectedKeys = emptySet()
                                selectedCookie = null
                                selectedEntry = null
                            }
                            deletion = null
                            refresh++
                        } finally { writing = false }
                    }
                }) { Text(stringResource(pending.label)) }
            },
            dismissButton = {
                BrowserTextButton(enabled = !writing, onClick = { deletion = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
    val selected = selectedCookie ?: selectedEntry
    DevToolsPageTransition(selected.takeIf { session != null }, contentKey = { row ->
        when (row) {
            is CookieRow -> cookieKey(row)
            is StorageEntry -> row.name
            else -> null
        }
    }) { row ->
        if (row is CookieRow && session != null && currentCookies != null) {
            CookieDetail(
                session, currentCookies, row,
                onChanged = { selectedCookie = it; refresh++ },
                onBack = { selectedCookie = null },
                onRemove = {
                    deletion = StorageDeletion(R.string.ui_remove, resources.getString(R.string.dev_storage_remove_confirm, row.name)) {
                        session.storage.writeCookie(currentCookies, row.name, null, row)
                    }
                },
            )
            return@DevToolsPageTransition
        }
        if (row is StorageEntry && session != null && currentSnapshot != null) {
            StorageEntryDetail(
                session = session,
                kind = storageKind,
                entry = row,
                snapshot = currentSnapshot,
                onChanged = { refresh++ },
                onBack = { selectedEntry = null },
                onRemove = {
                    deletion = StorageDeletion(R.string.ui_remove, resources.getString(R.string.dev_storage_remove_confirm, row.name)) {
                        session.storage.write(storageKind, currentSnapshot, row.name)
                    }
                },
            )
            return@DevToolsPageTransition
        }
        DevToolsPage(controls = {
            header(if (selecting) leaveSelection else com.purebrowser.ui.shell.browserSheetDismiss())
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    DevToolsSearchField(query, stringResource(R.string.dev_storage_search)) { query = it }
                }
                if (selecting) {
                    val deletableKeys = selectedKeys.intersect(selectableKeys)
                    BrowserTextButton(
                        onClick = {
                            val targetKeys = selectedKeys.intersect(selectableKeys)
                            if (targetKeys.isEmpty()) return@BrowserTextButton
                            val message = resources.getString(R.string.dev_storage_remove_selected_confirm, targetKeys.size)
                            deletion = if (tab == COOKIE_TAB && currentCookies != null && session != null) {
                                StorageDeletion(R.string.ui_remove, message) {
                                    // Re-check against the latest list and attributes at confirmation time:
                                    // refresh/permission changes while the dialog is open must not submit stale rows.
                                    val latest = state.cookies
                                    val rows = selectedRemovableCookieRows(latest?.cookies, query, selectedKeys)
                                    if (latest == null || rows.isEmpty()) PageResult.Failed(null)
                                    else {
                                        val results = rows.map { session.storage.writeCookie(latest, it.name, null, it) }
                                        if (results.any { it !is PageResult.Ok }) PageResult.Failed(null) else PageResult.Ok(Unit)
                                    }
                                }
                            } else if (currentSnapshot != null && session != null) {
                                StorageDeletion(R.string.ui_remove, message) {
                                    val latest = state.snapshot
                                    val rows = latest?.entries.orEmpty().filter { it.name in selectedKeys }
                                    if (latest == null || rows.isEmpty()) PageResult.Failed(null)
                                    else {
                                        val results = rows.map { session.storage.write(storageKind, latest, it.name) }
                                        if (results.any { it !is PageResult.Ok }) PageResult.Failed(null) else PageResult.Ok(Unit)
                                    }
                                }
                            } else null
                        },
                        enabled = deletableKeys.isNotEmpty() && !loading && session != null,
                        destructive = true,
                    ) { Text(stringResource(R.string.ui_remove)) }
                } else {
                    BrowserIconAction(R.drawable.ic_ui_refresh, stringResource(R.string.dev_storage_refresh), !loading) {
                        selectedKeys = selectedKeys.intersect(selectableKeys)
                        refresh++
                    }
                    BrowserIconAction(R.drawable.ic_ui_add, stringResource(R.string.ui_add),
                        !loading && error == null && (if (tab == COOKIE_TAB) cookies != null else snapshot != null)) { adding = true }
                    if (tab != COOKIE_TAB || currentCookies?.richAttributes == true) {
                        BrowserTextButton(
                            onClick = {
                                if (session != null && tab == COOKIE_TAB && currentCookies != null) {
                                    deletion = StorageDeletion(R.string.ui_clear, resources.getString(R.string.dev_storage_cookie_clear_confirm)) {
                                        session.storage.clearVisibleCookies(currentCookies)
                                    }
                                } else if (session != null && currentSnapshot != null) {
                                    deletion = StorageDeletion(R.string.ui_clear, resources.getString(R.string.dev_storage_clear_confirm, currentSnapshot.origin)) {
                                        session.storage.write(storageKind, currentSnapshot)
                                    }
                                }
                            },
                            enabled = !loading && error == null && session != null && if (tab == COOKIE_TAB) {
                                !currentCookies?.cookies.isNullOrEmpty()
                            } else currentSnapshot != null,
                            destructive = true) { Text(stringResource(R.string.ui_clear)) }
                    }
                }
            }
            if (selecting) LibrarySelectAllRow(
                allSelected = selectableKeys.isNotEmpty() && selectedKeys.containsAll(selectableKeys),
                onToggleSelectAll = { selectedKeys = if (it) selectableKeys else emptySet() },
                enabled = !loading && error == null,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp).selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BrowserActionPill(stringResource(R.string.dev_storage_cookies),
                        { tab = COOKIE_TAB; query = ""; appliedQuery = ""; selectedCookie = null; selectedEntry = null; selecting = false; selectedKeys = emptySet() }, selected = tab == COOKIE_TAB)
                    BrowserActionPill(stringResource(R.string.dev_storage_local),
                        { tab = LOCAL_TAB; query = ""; appliedQuery = ""; selectedCookie = null; selectedEntry = null; selecting = false; selectedKeys = emptySet() }, selected = tab == LOCAL_TAB)
                    BrowserActionPill(stringResource(R.string.dev_storage_session),
                        { tab = SESSION_TAB; query = ""; appliedQuery = ""; selectedCookie = null; selectedEntry = null; selecting = false; selectedKeys = emptySet() }, selected = tab == SESSION_TAB)
                }
            }
        }) {
            when {
                loading -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                }
                error != null -> BrowserErrorMessage(error.orEmpty(), Modifier.padding(16.dp))
                else -> when (tab) {
                    COOKIE_TAB -> Column {
                        if (cookies?.richAttributes == false) Text(stringResource(R.string.dev_storage_cookie_fallback),
                            Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        CookieList(visibleCookies, currentCookies?.cookies.orEmpty().isEmpty(), listState,
                            selecting = selecting,
                            selectedKeys = selectedKeys,
                            selectableKeys = selectableKeys,
                            onOpen = { selectedCookie = it },
                            onToggleSelection = { key ->
                                val next = toggleStorageKey(selectedKeys, selectableKeys, key)
                                if (next != null) {
                                    selecting = true
                                    selectedKeys = next
                                }
                            },
                        )
                    }
                    else -> StorageList(
                        snapshot = snapshot,
                        filtered = appliedQuery.isNotBlank(),
                        listState = listState,
                        loadingMore = loadingMore,
                        onLoadMore = {
                            val current = snapshot
                            val next = current?.nextOffset
                            val active = session
                            if (current != null && next != null && active != null && !loadingMore) {
                                loadingMore = true
                                val storageKind = if (tab == LOCAL_TAB)
                                    com.purebrowser.devtools.StorageReader.Kind.LOCAL
                                else com.purebrowser.devtools.StorageReader.Kind.SESSION
                                val expectedQuery = appliedQuery
                                paginationScope.launch {
                                    try {
                                        when (val result = active.storage.list(storageKind, next, expectedQuery)) {
                                            is PageResult.Ok -> {
                                                val page = result.value
                                                if (page.keysToken != current.keysToken) {
                                                    // Keys changed between pages: appending by offset would
                                                    // duplicate existing entries and skip shifted ones.
                                                    when (val refreshed = active.storage.list(storageKind, 0, expectedQuery)) {
                                                        is PageResult.Ok -> snapshot = refreshed.value
                                                        is PageResult.Failed -> error = refreshed.message
                                                            ?: resources.getString(R.string.dev_storage_access_denied)
                                                        PageResult.Invalid, PageResult.Unavailable ->
                                                            error = resources.getString(R.string.dev_storage_access_denied)
                                                    }
                                                } else {
                                                    snapshot = mergeStoragePage(current, page)
                                                }
                                            }
                                            is PageResult.Failed -> error = result.message
                                                ?: resources.getString(R.string.dev_storage_access_denied)
                                            PageResult.Invalid, PageResult.Unavailable ->
                                                error = resources.getString(R.string.dev_storage_access_denied)
                                        }
                                    } finally {
                                        loadingMore = false
                                    }
                                }
                            }
                        },
                        onOpen = { selectedEntry = it },
                        selecting = selecting,
                        selectedKeys = selectedKeys,
                        onToggleSelection = { entry ->
                            val next = toggleStorageKey(selectedKeys, selectableKeys, entry.name)
                            if (next != null) {
                                selecting = true
                                selectedKeys = next
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun CookieList(
    cookies: List<CookieRow>,
    totalEmpty: Boolean,
    listState: androidx.compose.foundation.lazy.LazyListState,
    selecting: Boolean,
    selectedKeys: Set<String>,
    selectableKeys: Set<String>,
    onOpen: (CookieRow) -> Unit,
    onToggleSelection: (String) -> Unit,
) {
    if (cookies.isEmpty()) {
        Text(stringResource(if (totalEmpty) R.string.dev_storage_empty else R.string.library_no_results),
            Modifier.fillMaxWidth().padding(24.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    LazyColumn(Modifier.fillMaxSize(), state = listState,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
        itemsIndexed(cookies, key = { index, cookie -> cookieRowKey(index, cookie) }) { index, cookie ->
            val key = cookieRowKey(index, cookie)
            val selectable = key in selectableKeys
            Surface(
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .libraryItemSelection(
                        selecting = selecting,
                        selected = key in selectedKeys,
                        selectionLabel = stringResource(R.string.dev_storage_select),
                        enabled = !selecting || selectable,
                        onOpen = { onOpen(cookie) },
                        onToggleSelection = { onToggleSelection(key) },
                    ),
                color = MaterialTheme.colorScheme.surface,
            ) {
                Column(Modifier.padding(horizontal = 4.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(cookie.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        Text(cookie.domain.orEmpty().ifBlank { stringResource(R.string.dev_storage_unknown) },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        LibraryItemTrailingSlot(selecting, key in selectedKeys, size = 24.dp, enabled = selectable)
                    }
                    Text(storageValueText(cookie.value.take(300)),
                        Modifier.padding(top = 2.dp), maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    Row {
                        Text(cookie.path.orEmpty().ifBlank { stringResource(R.string.dev_storage_unknown) },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        cookie.expires?.let {
                            Spacer(Modifier.width(12.dp))
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (cookie.httpOnly.equals("true", ignoreCase = true)) Text(" · HttpOnly", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (cookie.secure != null) Text(" · Secure", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (!selectable) Text(stringResource(R.string.dev_storage_cookie_not_removable),
                        Modifier.padding(top = 2.dp), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            com.purebrowser.ui.components.BrowserGroupDivider()
        }
    }
}

@Composable
private fun StorageList(
    snapshot: StorageSnapshot?,
    filtered: Boolean,
    listState: androidx.compose.foundation.lazy.LazyListState,
    loadingMore: Boolean,
    onLoadMore: () -> Unit,
    selecting: Boolean,
    selectedKeys: Set<String>,
    onOpen: (StorageEntry) -> Unit,
    onToggleSelection: (StorageEntry) -> Unit,
) {
    val entries = snapshot?.entries.orEmpty()
    if (entries.isEmpty() && snapshot?.truncated != true) {
        Text(stringResource(if (filtered) R.string.library_no_results else R.string.dev_storage_empty),
            Modifier.fillMaxWidth().padding(24.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    Column(Modifier.fillMaxSize()) {
        Text(
            pluralStringResource(R.plurals.dev_storage_total, snapshot?.total ?: entries.size, snapshot?.total ?: entries.size) +
                if (snapshot?.truncated == true) " · " + stringResource(R.string.dev_storage_truncated, entries.size) else "",
            Modifier.padding(horizontal = 16.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LazyColumn(Modifier.fillMaxSize(), state = listState,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
            items(entries, key = { it.name }) { entry ->
                Surface(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
                        .libraryItemSelection(
                            selecting = selecting,
                            selected = entry.name in selectedKeys,
                            selectionLabel = stringResource(R.string.dev_storage_select),
                            onOpen = { onOpen(entry) },
                            onToggleSelection = { onToggleSelection(entry) },
                        ),
                    color = MaterialTheme.colorScheme.surface,
                ) {
                    Column(Modifier.padding(horizontal = 4.dp, vertical = 12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(entry.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            LibraryItemTrailingSlot(selecting, entry.name in selectedKeys, size = 24.dp)
                        }
                        Text(storageValueText(entry.value.take(300)),
                            Modifier.padding(top = 2.dp), maxLines = 2, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                }
                com.purebrowser.ui.components.BrowserGroupDivider()
            }
            if (snapshot?.nextOffset != null) {
                item {
                    Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                        if (loadingMore) CircularProgressIndicator(Modifier.size(22.dp))
                        else BrowserSecondaryButton(onClick = onLoadMore) {
                            Text(stringResource(R.string.dev_storage_value_load_more))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CookieDetail(session: DevToolsSession, snapshot: CookieResult, cookie: CookieRow,
    onChanged: (CookieRow) -> Unit, onBack: () -> Unit, onRemove: () -> Unit) {
    val resources = localizedResources()
    val context = LocalContext.current
    val feedback = LocalDevToolsFeedback.current
    val value = cookie.value
    var editing by remember { mutableStateOf(false) }
    val canEdit = snapshot.richAttributes && cookie.domain != null && cookie.path != null
    if (editing) DevToolsEditDialog(
        title = stringResource(R.string.dev_edit), initialName = cookie.name, initialValue = value,
        nameEditable = false,
        invalidMessage = stringResource(R.string.dev_storage_cookie_invalid),
        onApply = { name, edited ->
            session.storage.writeCookie(snapshot, name, edited, cookie).also {
                if (it is PageResult.Ok) onChanged(cookie.copy(value = edited))
            }
        },
        onApplied = { editing = false },
        onDismiss = { editing = false },
    )
    DevToolsPage(controls = {
        BrowserSheetHeader(cookie.name, onBack = onBack, actions = {
            BrowserIconAction(R.drawable.ic_ui_copy, stringResource(R.string.dev_storage_copy_all)) { copyText(context, value, feedback) }
        })
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BrowserActionPill(stringResource(R.string.dev_edit), { editing = true }, enabled = canEdit)
            BrowserActionPill(stringResource(R.string.ui_remove), onRemove, enabled = canEdit, destructive = true)
        }
        if (!canEdit) Text(stringResource(if (snapshot.richAttributes) {
            R.string.dev_storage_cookie_not_removable
        } else R.string.dev_storage_cookie_fallback),
            Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
            DetailRow(stringResource(R.string.dev_storage_name), cookie.name)
            DetailRow(stringResource(R.string.dev_storage_value), storageValueText(value))
            DetailRow(stringResource(R.string.dev_storage_domain), cookie.domain ?: stringResource(R.string.dev_storage_unknown))
            DetailRow(stringResource(R.string.dev_storage_path), cookie.path ?: stringResource(R.string.dev_storage_unknown))
            DetailRow(stringResource(R.string.dev_storage_expires), cookie.expires ?: stringResource(R.string.dev_storage_unknown))
            DetailRow(stringResource(R.string.dev_storage_secure),
                cookie.secure?.let { yesNo(it, resources) } ?: stringResource(R.string.dev_storage_unknown))
            DetailRow(stringResource(R.string.dev_storage_httponly),
                cookie.httpOnly?.let { yesNo(it, resources) } ?: stringResource(R.string.dev_storage_unknown))
            DetailRow(stringResource(R.string.dev_storage_samesite), cookie.sameSite ?: stringResource(R.string.dev_storage_unknown))
        }
    }
}


/** Appends one page to the loaded snapshot; duplicate keys from overlapping pages count once. */
internal fun mergeStoragePage(current: StorageSnapshot, page: StorageSnapshot): StorageSnapshot {
    val merged = (current.entries + page.entries).distinctBy { it.name }
    // `truncated` means the displayed list is incomplete: another page is pending, fewer
    // entries than the origin total arrived, or a page/value preview was itself cut short.
    val truncated = page.nextOffset != null || page.truncated || merged.size < page.total ||
        merged.any { it.truncated }
    return current.copy(
        origin = page.origin,
        entries = merged,
        total = page.total,
        truncated = truncated,
        nextOffset = page.nextOffset,
        keysToken = page.keysToken,
    )
}

private fun storageValueText(value: String): String =
    if (value.isBlank()) org.json.JSONObject.quote(value) else value

private fun yesNo(value: String, resources: android.content.res.Resources): String = when {
    value.equals("true", true) -> resources.getString(R.string.dev_storage_yes)
    value.equals("false", true) -> resources.getString(R.string.dev_storage_no)
    else -> resources.getString(R.string.dev_storage_unknown)
}

@Composable
private fun StorageEntryDetail(
    session: DevToolsSession,
    kind: com.purebrowser.devtools.StorageReader.Kind,
    entry: StorageEntry,
    snapshot: StorageSnapshot,
    onChanged: () -> Unit,
    onBack: () -> Unit,
    onRemove: () -> Unit,
) {
    val resources = localizedResources()
    val context = LocalContext.current
    val feedback = LocalDevToolsFeedback.current
    val scope = rememberCoroutineScope()
    var value by remember { mutableStateOf<String?>(null) }
    var total by remember { mutableIntStateOf(entry.valueChars) }
    var offset by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var loadingMore by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var formatted by rememberSaveable { mutableStateOf(true) }
    var copying by remember { mutableStateOf(false) }
    var editValue by remember { mutableStateOf<String?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    val origin = snapshot.origin
    editValue?.let { full ->
        DevToolsEditDialog(
            title = stringResource(R.string.dev_edit), initialName = entry.name, initialValue = full,
            nameEditable = false,
            onApply = { name, edited -> session.storage.write(kind, snapshot, name, edited) },
            onApplied = { editValue = null; revision++; onChanged() },
            onDismiss = { editValue = null },
        )
    }
    LaunchedEffect(entry.name, revision) {
        loading = true
        error = false
        when (val result = session.storage.value(kind, entry.name, 0)) {
            is PageResult.Ok -> {
                value = result.value.value
                total = result.value.totalChars
                offset = result.value.offset + result.value.value.length
            }
            else -> error = true
        }
        loading = false
    }
    val complete = value?.takeIf { it.length == total }
    var json by remember(complete) { mutableStateOf<String?>(null) }
    LaunchedEffect(complete) {
        if (complete != null) json = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            formatJson(complete)
        }
    }
    DevToolsPage(controls = {
        BrowserSheetHeader(entry.name, onBack = onBack, actions = {
            BrowserIconAction(R.drawable.ic_ui_copy, stringResource(R.string.dev_storage_copy_all),
                enabled = !copying && !loading && !loadingMore && !error) {
                scope.launch {
                    copying = true
                    try {
                        val all = readAll(session, kind, entry.name)
                        if (all != null) copyText(context, all, feedback) else feedback(resources.getString(R.string.dev_copy_failed))
                    } finally { copying = false }
                }
            }
        })
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BrowserActionPill(stringResource(R.string.dev_edit), edit@ {
                if (copying || loading || loadingMore || error) return@edit
                copying = true
                scope.launch {
                    try {
                        editValue = readAll(session, kind, entry.name)
                        if (editValue == null) feedback(resources.getString(R.string.dev_edit_failed))
                    } finally { copying = false }
                }
            }, enabled = !copying && !loading && !loadingMore && !error)
            BrowserActionPill(stringResource(R.string.ui_remove), onRemove,
                enabled = !copying && !loading && !loadingMore && !error, destructive = true)
            if (json != null) BrowserActionPill(if (formatted) stringResource(R.string.dev_storage_json_raw)
                else stringResource(R.string.dev_storage_json_format), { formatted = !formatted })
        }
        if (origin.isNotBlank()) Box(Modifier.padding(horizontal = 16.dp)) {
            DetailRow(stringResource(R.string.dev_storage_origin_label), origin)
        }
        if (!loading && !error && value != null && value!!.length < total) Text(
            stringResource(R.string.dev_storage_value_truncated, value!!.length, total),
            Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }) {
        if (loading) Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(24.dp))
        } else if (error) BrowserErrorMessage(stringResource(R.string.dev_storage_access_denied), Modifier.padding(16.dp))
        else {
            Text(stringResource(R.string.dev_storage_value), Modifier.padding(start = 16.dp, top = 12.dp),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            PagedSelectableText(storageValueText(if (formatted) json ?: value.orEmpty() else value.orEmpty()),
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
            if (offset < total) Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                BrowserSecondaryButton(onClick = loadMore@ {
                    if (loadingMore || copying || loading || error) return@loadMore
                    loadingMore = true
                    scope.launch {
                        try {
                            when (val result = session.storage.value(kind, entry.name, offset, total)) {
                                is PageResult.Ok -> {
                                    total = result.value.totalChars
                                    value = (value.orEmpty().take(result.value.offset) + result.value.value).take(total)
                                    offset = result.value.offset + result.value.value.length
                                }
                                else -> error = true
                            }
                        } finally { loadingMore = false }
                    }
                }, enabled = !loadingMore && !copying) { Text(stringResource(R.string.dev_storage_value_load_more)) }
            }
        }
    }
}

private suspend fun readAll(session: DevToolsSession, kind: com.purebrowser.devtools.StorageReader.Kind, name: String): String? {
    val expected = session.documentId
    val builder = StringBuilder()
    var offset = 0
    var total: Int? = null
    while (builder.length <= MAX_COPY_CHARS) {
        val result = session.storage.value(kind, name, offset, total) as? PageResult.Ok ?: return null
        if (!session.isCurrentDocument(expected)) return null
        val value = result.value
        if (value.offset != offset || value.totalChars > MAX_COPY_CHARS) return null
        total = value.totalChars
        builder.append(value.value)
        if (value.value.isEmpty() && offset < value.totalChars) return null
        offset = value.offset + value.value.length
        if (offset >= value.totalChars) return builder.toString()
    }
    return null
}

internal fun formatJson(text: String): String? {
    if (text.length > 1024 * 1024) return null
    val trimmed = text.trim()
    if (trimmed.isEmpty() || (trimmed[0] != '{' && trimmed[0] != '[')) return null
    return runCatching {
        val tokener = JSONTokener(trimmed)
        val value = tokener.nextValue()
        while (tokener.more()) {
            if (!tokener.next().isWhitespace()) return@runCatching null
        }
        when (value) {
            is JSONObject -> value.toString(2)
            is JSONArray -> value.toString(2)
            else -> null
        }
    }.getOrNull()
}
