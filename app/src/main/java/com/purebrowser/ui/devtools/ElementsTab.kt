package com.purebrowser.ui.devtools

import com.purebrowser.ui.components.BrowserErrorMessage

import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import com.purebrowser.ui.components.browserFocusRing
import com.purebrowser.ui.components.BrowserSecondaryButton
import com.purebrowser.ui.components.BrowserDropdownMenuItem
import com.purebrowser.ui.components.BrowserIconButton
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.ui.components.BrowserActionPill
import com.purebrowser.devtools.DevToolsSession
import com.purebrowser.devtools.DomNode
import com.purebrowser.devtools.DomNodeKind
import com.purebrowser.devtools.DomSearchResult
import com.purebrowser.devtools.DomSearchResults
import com.purebrowser.devtools.EnhancedCaptureState
import com.purebrowser.devtools.PageResult
import com.purebrowser.devtools.SourceInfo
import com.purebrowser.devtools.SourcePage
import com.purebrowser.ui.shell.BrowserDropdownMenu
import com.purebrowser.ui.shell.BrowserIconAction
import com.purebrowser.ui.shell.localizedResources
import com.purebrowser.ui.theme.BrowserColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

internal fun domTextPreview(text: String): String = buildString {
    text.forEach { character ->
        append(when (character) {
            '\n' -> "\\n"
            '\r' -> "\\r"
            '\t' -> "\\t"
            '\u000c' -> "\\f"
            '\\' -> "\\\\"
            else -> character.toString()
        })
    }
    if (text.isNotEmpty() && text.all { it == ' ' }) {
        clear()
        repeat(text.length) { append('·') }
    }
}

internal enum class DomNotice { NONE, UNAVAILABLE, STALE, FAILED, EMPTY }

/** Deep nodes share a capped gutter so their text stays inside the phone viewport. */
private fun domIndent(depth: Int) = (depth.coerceIn(0, 16) * 10).dp

internal data class DomRow(
    val node: DomNode?,
    val depth: Int,
    val expanded: Boolean = false,
    val moreParent: String? = null,
    val loaded: Int = 0,
    val total: Int = 0,
)

/** Paged DOM expansion state. Only expanded branches are requested and flattened. */
internal class DomTreeState(private val session: DevToolsSession) {
    var root by mutableStateOf<DomNode?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    var notice by mutableStateOf(DomNotice.NONE)
        private set
    var selectedId by mutableStateOf<String?>(null)
        private set
    var selectedName by mutableStateOf("")
        private set
    var showWhitespace by mutableStateOf(false)
        private set
    var truncated by mutableStateOf(false)
        private set
    val rows = mutableStateListOf<DomRow>()

    fun setWhitespaceVisible(visible: Boolean) {
        showWhitespace = visible
        rebuild()
        if (rows.none { it.node?.id == selectedId }) {
            selectedId = null
            selectedName = ""
        }
    }

    private val children = mutableStateMapOf<String, List<DomNode>>()
    private val totals = mutableStateMapOf<String, Int>()
    private val expanded = mutableStateMapOf<String, Boolean>()
    private var documentId = -1L
    var revision by mutableIntStateOf(0)
        private set

    fun reset() {
        revision++
        root = null
        rows.clear()
        children.clear()
        totals.clear()
        expanded.clear()
        selectedId = null
        selectedName = ""
        truncated = false
        notice = DomNotice.NONE
        documentId = session.documentId
    }

    suspend fun load(force: Boolean = false) {
        if (!session.dom.isAvailable()) {
            notice = DomNotice.UNAVAILABLE
            return
        }
        if (documentId != session.documentId) reset()
        if (root != null && !force) return
        val expectedDocument = documentId
        val ownerRevision = revision
        loading = true
        notice = DomNotice.NONE
        try {
            val result = session.dom.root()
            if (!isCurrentLoad(expectedDocument, ownerRevision)) return
            when (result) {
                is PageResult.Ok -> {
                    val node = result.value
                    if (!loadChildren(node.id, 0, expectedDocument, ownerRevision)) return
                    if (!isCurrentLoad(expectedDocument, ownerRevision)) return
                    root = node
                    expanded[node.id] = true
                    rebuild()
                    if (node.childCount == 0) notice = DomNotice.EMPTY
                }
                PageResult.Invalid -> notice = DomNotice.STALE
                PageResult.Unavailable -> notice = DomNotice.UNAVAILABLE
                is PageResult.Failed -> notice = DomNotice.FAILED
            }
        } finally {
            if (revision == ownerRevision) loading = false
        }
    }

    suspend fun refresh() {
        reset()
        session.dom.reset()
        load(force = true)
    }

    suspend fun toggle(node: DomNode) {
        if (node.childCount == 0) return
        if (expanded[node.id] == true) {
            expanded[node.id] = false
        } else {
            expanded[node.id] = true
            if (children[node.id].isNullOrEmpty()) loadChildren(node.id, 0, session.documentId, revision)
        }
        rebuild()
    }

    suspend fun loadMore(parentId: String) {
        loadChildren(parentId, children[parentId]?.size ?: 0)
        rebuild()
    }

    fun select(node: DomNode) {
        selectedId = node.id
        selectedName = node.displayName
    }

    /** Attribute/text edits update one cached row without collapsing unrelated branches. */
    suspend fun refreshEditedNode(id: String) {
        val expectedDocument = session.documentId
        val ownerRevision = revision
        if (root?.id == id) {
            val result = session.dom.root()
            if (!isCurrentLoad(expectedDocument, ownerRevision)) return
            when (result) {
                is PageResult.Ok -> {
                    root = result.value
                    rebuild()
                }
                PageResult.Invalid -> notice = DomNotice.STALE
                PageResult.Unavailable -> notice = DomNotice.UNAVAILABLE
                is PageResult.Failed -> notice = DomNotice.FAILED
            }
            return
        }
        val parent = children.entries.firstOrNull { (_, nodes) -> nodes.any { it.id == id } } ?: return
        val index = parent.value.indexOfFirst { it.id == id }
        val result = session.dom.children(parent.key, index)
        if (!isCurrentLoad(expectedDocument, ownerRevision)) return
        when (result) {
            is PageResult.Ok -> {
                val updated = result.value.nodes.firstOrNull { it.id == id }
                if (updated == null) notice = DomNotice.STALE
                else {
                    children[parent.key] = children[parent.key].orEmpty().map { if (it.id == id) updated else it }
                    rebuild()
                    if (selectedId == id && !showWhitespace && updated.formattingWhitespace) {
                        selectedId = null
                        selectedName = ""
                    }
                }
            }
            PageResult.Invalid -> notice = DomNotice.STALE
            PageResult.Unavailable -> notice = DomNotice.UNAVAILABLE
            is PageResult.Failed -> notice = DomNotice.FAILED
        }
    }

    suspend fun copyHtml(id: String): Pair<String, Boolean>? {
        return when (val result = session.dom.html(id)) {
            is PageResult.Ok -> result.value
            PageResult.Invalid -> {
                notice = DomNotice.STALE
                null
            }
            PageResult.Unavailable -> {
                notice = DomNotice.UNAVAILABLE
                null
            }
            is PageResult.Failed -> {
                notice = DomNotice.FAILED
                null
            }
        }
    }

    /** Expands ancestors and returns the row index to scroll to, or null when it is gone. */
    suspend fun reveal(result: DomSearchResult): Int? {
        val expectedDocument = session.documentId
        val ownerRevision = revision
        val path = result.path
        if (path.isEmpty()) return null
        for (index in 0 until path.size - 1) {
            val parent = path[index]
            val childIndex = path[index + 1].index.coerceAtLeast(0)
            expanded[parent.id] = true
            if (!ensureChildLoaded(parent.id, childIndex, expectedDocument, ownerRevision)) return null
        }
        if (!isCurrentLoad(expectedDocument, ownerRevision)) return null
        // Searching an explicitly requested whitespace node must still reveal it.
        if (children.values.any { nodes -> nodes.any { it.id == result.id && it.formattingWhitespace } }) {
            showWhitespace = true
        }
        selectedId = result.id
        selectedName = result.name
        rebuild()
        return rows.indexOfFirst { it.node?.id == result.id }.takeIf { it >= 0 }
    }

    private suspend fun ensureChildLoaded(
        parentId: String,
        childIndex: Int,
        expectedDocument: Long = session.documentId,
        expectedRevision: Int = revision,
    ): Boolean {
        var total = totals[parentId]
        var guard = 0
        while (guard++ < 100) {
            val loaded = children[parentId] ?: emptyList()
            if (loaded.size > childIndex) return true
            if (total != null && loaded.size >= total) return false
            val result = session.dom.children(parentId, loaded.size)
            if (!isCurrentLoad(expectedDocument, expectedRevision)) return false
            val page = when (result) {
                is PageResult.Ok -> result.value
                PageResult.Invalid -> {
                    notice = DomNotice.STALE
                    return false
                }
                PageResult.Unavailable -> {
                    notice = DomNotice.UNAVAILABLE
                    return false
                }
                is PageResult.Failed -> {
                    notice = DomNotice.FAILED
                    return false
                }
            }
            if (page.nodes.isEmpty()) return false
            children[parentId] = loaded + page.nodes
            totals[parentId] = page.total
            total = page.total
        }
        return false
    }

    private suspend fun loadChildren(
        parentId: String,
        start: Int,
        expectedDocument: Long = session.documentId,
        expectedRevision: Int = revision,
    ): Boolean {
        val result = session.dom.children(parentId, start)
        if (!isCurrentLoad(expectedDocument, expectedRevision)) return false
        val page = when (result) {
            is PageResult.Ok -> result.value
            PageResult.Invalid -> {
                notice = DomNotice.STALE
                return false
            }
            PageResult.Unavailable -> {
                notice = DomNotice.UNAVAILABLE
                return false
            }
            is PageResult.Failed -> {
                notice = DomNotice.FAILED
                return false
            }
        }
        val existing = if (start == 0) emptyList() else children[parentId] ?: emptyList()
        val merged = (existing + page.nodes).distinctBy { it.id }
        children[parentId] = merged
        totals[parentId] = page.total
        return true
    }

    private fun isCurrentLoad(expectedDocument: Long, expectedRevision: Int): Boolean =
        !session.closed && session.documentId == expectedDocument &&
            documentId == expectedDocument && revision == expectedRevision

    private fun rebuild() {
        val rootNode = root ?: run { rows.clear(); truncated = false; return }
        val next = ArrayList<DomRow>()
        val seen = HashSet<String>()
        var hitLimit = false
        fun add(node: DomNode, depth: Int) {
            if (!showWhitespace && node.formattingWhitespace) return
            if (depth > MAX_DOM_DEPTH || next.size >= MAX_DOM_ROWS) {
                hitLimit = true
                return
            }
            if (node.id.isBlank()) return
            // A live node can move between separately cached branches. Keep list keys
            // unique and request a refresh instead of rendering the old and new locations.
            if (!seen.add(node.id)) { notice = DomNotice.STALE; return }
            val isExpanded = expanded[node.id] == true && node.childCount > 0
            val loaded = children[node.id] ?: emptyList()
            val total = totals[node.id] ?: node.childCount
            next += DomRow(node, depth, isExpanded, loaded = loaded.size, total = total)
            if (isExpanded) {
                loaded.forEach { child -> add(child, depth + 1) }
                if (loaded.size < total) {
                    if (depth + 1 > MAX_DOM_DEPTH || next.size >= MAX_DOM_ROWS) {
                        hitLimit = true
                    } else {
                        next += DomRow(null, depth + 1, moreParent = node.id, loaded = loaded.size, total = total)
                    }
                }
            }
        }
        add(rootNode, 0)
        truncated = hitLimit
        rows.clear()
        rows.addAll(next)
    }

    private companion object {
        const val MAX_DOM_DEPTH = 512
        const val MAX_DOM_ROWS = 100_000
    }
}

/** Source blocks accumulated as the user scrolls; layout stays lazy. */
internal class SourceViewerState(private val session: DevToolsSession) {
    var info by mutableStateOf<SourceInfo?>(null)
        private set
    var page by mutableStateOf<SourcePage?>(null)
        private set
    val blocks = mutableStateListOf<SourceBlock>()
    var nextOffset by mutableStateOf<Int?>(0)
        private set
    var revision by mutableIntStateOf(0)
        private set
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf(false)
        private set
    var exporting by mutableStateOf(false)
        private set
    private var documentId = -1L

    fun reset() {
        revision++
        info = null
        page = null
        blocks.clear()
        nextOffset = 0
        loading = false
        error = false
        documentId = session.documentId
    }

    suspend fun loadIfNeeded() {
        if (documentId != session.documentId) reset()
        if (page == null) loadMore()
    }

    suspend fun loadMore() {
        if (documentId != session.documentId) reset()
        if (loading) return
        val offset = nextOffset ?: return
        val owner = revision
        val expectedDocument = documentId
        loading = true
        error = false
        try {
            if (!session.dom.isAvailable()) { error = true; return }
            val metadata = info ?: (session.source.info() as? PageResult.Ok)?.value
            val loaded = if (metadata != null) (session.source.page(offset) as? PageResult.Ok)?.value else null
            val parsed = loaded?.let {
                withContext(Dispatchers.Default) {
                    SourceHighlighter.parseChunk(it.text, startLine = it.startLine + 1)
                }
            }
            // Refresh/navigation can finish while this chunk is being parsed.
            if (revision != owner || session.documentId != expectedDocument) return
            if (metadata == null || loaded == null || parsed == null ||
                (metadata.sourceId > 0 && loaded.sourceId != metadata.sourceId)) {
                error = true
                return
            }
            val following = if (parsed.characters < loaded.text.length) offset + parsed.characters else loaded.nextOffset
            if (following != null && following <= offset) { error = true; return }
            info = metadata
            page = loaded
            blocks.addAll(if (loaded.continued && parsed.blocks.isNotEmpty()) {
                listOf(parsed.blocks.first().copy(continuation = true)) + parsed.blocks.drop(1)
            } else parsed.blocks)
            nextOffset = following
        } finally {
            if (revision == owner) loading = false
        }
    }

    suspend fun refresh() {
        // Source refresh leaves the page-side node registry intact for the DOM tree.
        reset()
        session.source.resetCache()
        loadMore()
    }

    data class ExportTarget(val owner: DevToolsSession, val documentId: Long, val info: SourceInfo)

    fun exportTarget(): ExportTarget? = info?.takeIf { session.isCurrentDocument(documentId) }
        ?.let { ExportTarget(session, documentId, it) }

    suspend fun export(context: Context, uri: Uri, target: ExportTarget): Boolean {
        exporting = true
        return try {
            // The system picker may outlive this document or the source snapshot being viewed.
            if (target.owner !== session || !session.isCurrentDocument(target.documentId)) return false
            val current = (session.source.info() as? PageResult.Ok)?.value ?: return false
            if (!session.isCurrentDocument(target.documentId) || current.sourceId != target.info.sourceId) return false
            withContext(Dispatchers.IO) {
                if (!session.isCurrentDocument(target.documentId)) return@withContext false
                context.contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { writer ->
                    val exportedAt = DateFormat.getDateTimeInstance().format(Date())
                    writer.write("<!-- Pure Browser: current DOM serialization (document.documentElement.outerHTML), not the original server response.\n")
                    writer.write("URL: ${target.info.url}\nExported: $exportedAt\n-->\n")
                    if (!session.source.forEachPage(target.documentId, target.info.sourceId) { p -> writer.write(p.text) }) return@withContext false
                    true
                } ?: false
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        } finally {
            exporting = false
        }
    }
}


/** Node title for the open details page; a restored id uses the reloaded row when the name was not restored. */
internal fun domNodeTitle(state: DomTreeState, id: String): String =
    state.selectedName.ifBlank { state.rows.firstOrNull { it.node?.id == id }?.node?.displayName.orEmpty() }

@Composable
internal fun ElementsTab(
    session: DevToolsSession?,
    capture: EnhancedCaptureState,
    domState: DomTreeState?,
    sourceState: SourceViewerState?,
    onInspectNode: () -> Unit,
    header: @Composable () -> Unit,
) {
    // DOM node ids, details and loaded source belong to one session's document, even when
    // another tab happens to report the same documentId.
    key(session, capture.documentId) {
        ElementsTabContent(session, capture, domState, sourceState, onInspectNode, header)
    }
}

@Composable
private fun ElementsTabContent(
    session: DevToolsSession?,
    capture: EnhancedCaptureState,
    domState: DomTreeState?,
    sourceState: SourceViewerState?,
    onInspectNode: () -> Unit,
    header: @Composable () -> Unit,
) {
    val resources = localizedResources()
    val scope = rememberCoroutineScope()
    var view by rememberSaveable { mutableIntStateOf(0) }
    var detailsId by remember(session, capture.documentId) { mutableStateOf<String?>(null) }
    val viewStates = rememberSaveableStateHolder()
    var options by remember { mutableStateOf(false) }
    val available = capture.enabled || capture.stopped
    if (session == null || domState == null || sourceState == null || !available) {
        DevToolsPage(controls = header) {
            if (capture.supported && !available) EmptyState(stringResource(R.string.dev_elements_guide))
        }
        return
    }
    if (!capture.ready && capture.enabled) {
        DevToolsPage(controls = header) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                if (capture.notice != com.purebrowser.devtools.CaptureNotice.SCRIPT_MISSING) {
                    EmptyState(resources.getString(R.string.dev_enhanced_document_pending))
                }
            }
        }
        return
    }
    LaunchedEffect(session, capture.documentId, view) {
        if (view == 0) domState.load() else sourceState.loadIfNeeded()
    }
    val toolbar: @Composable () -> Unit = {
        header()
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp).selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BrowserActionPill(resources.getString(R.string.dev_elements_dom), { view = 0 }, selected = view == 0)
                BrowserActionPill(resources.getString(R.string.dev_elements_source), { view = 1 }, selected = view == 1)
            }
            if (view == 0) BrowserIconAction(R.drawable.ic_ui_search, resources.getString(R.string.dev_dom_inspect), onClick = onInspectNode)
            BrowserIconAction(R.drawable.ic_ui_refresh, resources.getString(R.string.dev_dom_refresh),
                enabled = !domState.loading && !sourceState.loading) {
                scope.launch {
                    if (view == 0) { domState.refresh(); sourceState.reset() } else sourceState.refresh()
                }
            }
            if (view == 0) Box {
                BrowserIconAction(R.drawable.ic_ui_more, resources.getString(R.string.dev_more)) { options = true }
                BrowserDropdownMenu(options, { options = false }) {
                    BrowserDropdownMenuItem(text = { Text(resources.getString(R.string.dev_dom_show_whitespace)) },
                        modifier = Modifier.semantics { role = androidx.compose.ui.semantics.Role.Checkbox; toggleableState = ToggleableState(domState.showWhitespace) },
                        trailingIcon = { Checkbox(domState.showWhitespace, onCheckedChange = null) },
                        onClick = { domState.setWhitespaceVisible(!domState.showWhitespace); options = false })
                }
            }
        }
    }
    viewStates.SaveableStateProvider(view) {
        if (view == 0) DomTreeView(domState, session, scope, detailsId,
            onDetailsChange = { detailsId = it }, onChanged = { sourceState.reset() }, header = toolbar)
        else DevToolsPage(controls = toolbar) { SourceView(sourceState, scope) }
    }
}

@Composable
private fun DomTreeView(state: DomTreeState, session: DevToolsSession, scope: kotlinx.coroutines.CoroutineScope,
                        detailsId: String?, onDetailsChange: (String?) -> Unit, onChanged: () -> Unit, header: @Composable () -> Unit) {
    val resources = localizedResources()
    val context = LocalContext.current
    val feedback = LocalDevToolsFeedback.current
    var query by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf<DomSearchResults?>(null) }
    var searchFailed by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    var editedNode by remember { mutableStateOf<String?>(null) }
    var editRevision by remember { mutableIntStateOf(0) }
    LaunchedEffect(session, editRevision) { editedNode?.let { state.refreshEditedNode(it) } }
    LaunchedEffect(session.inspectedNode) {
        session.inspectedNode?.let { picked ->
            onDetailsChange(null)
            state.reset()
            state.load()
            val index = state.reveal(picked)
            if (index != null) listState.scrollToItem(index)
            session.inspectedNode = null
            if (index != null) onDetailsChange(picked.id)
        }
    }
    androidx.activity.compose.BackHandler(enabled = detailsId != null) { onDetailsChange(null) }
    DevToolsPageTransition(detailsId) { id ->
        if (id != null) {
            val name = domNodeTitle(state, id)
            DomNodeDetails(session, id, name, onBack = { onDetailsChange(null) },
                onCopy = {
                    scope.launch {
                        state.copyHtml(id)?.let { (html, truncated) ->
                            copyText(context, html, feedback, if (truncated) resources.getString(R.string.dev_dom_copied_truncated) else null)
                        }
                    }
                }, onChanged = {
                onChanged()
                editedNode = id
                editRevision++
            })
            return@DevToolsPageTransition
        }
        LaunchedEffect(session, query, state.revision) {
            results = null
            searchFailed = false
            searching = false
            if (query.isBlank()) return@LaunchedEffect
            kotlinx.coroutines.delay(250)
            searching = true
            try {
                when (val result = session.dom.search(query)) {
                    is PageResult.Ok -> results = result.value
                    else -> searchFailed = true
                }
            } finally { searching = false }
        }
        DevToolsPage(controls = {
            header()
            Box(Modifier.padding(horizontal = 16.dp)) {
                DevToolsSearchField(query, stringResource(R.string.dev_dom_search)) { query = it }
            }
            if (searching) LinearProgressIndicator(Modifier.fillMaxWidth())
        }) {
            if (searchFailed) BrowserErrorMessage(
                stringResource(R.string.dev_dom_failed),
                Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
            results?.let { found ->
                if (found.results.isEmpty()) Text(
                    stringResource(R.string.dev_dom_search_empty),
                    Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                ) else LazyColumn(Modifier.weight(0.35f, fill = false).fillMaxWidth().heightIn(max = 160.dp)) {
                    items(found.results, key = { "search-${it.id}" }) { result ->
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 56.dp).browserFocusRing(MaterialTheme.shapes.small, inset = true).clickable(role = androidx.compose.ui.semantics.Role.Button) {
                                scope.launch {
                                    val index = state.reveal(result)
                                    if (index != null) listState.animateScrollToItem(index)
                                }
                            }.padding(horizontal = 16.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("<${result.name}>", fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.labelMedium,
                                color = BrowserColors.syntax)
                            Text(result.preview, Modifier.padding(start = 8.dp).weight(1f),
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            when (state.notice) {
                DomNotice.STALE -> BrowserErrorMessage(stringResource(R.string.dev_dom_stale), Modifier.padding(16.dp))
                DomNotice.UNAVAILABLE -> Text(stringResource(R.string.dev_elements_guide),
                    Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                DomNotice.FAILED -> BrowserErrorMessage(stringResource(R.string.dev_dom_failed), Modifier.padding(16.dp))
                DomNotice.EMPTY -> Text(stringResource(R.string.dev_dom_empty), Modifier.padding(16.dp))
                DomNotice.NONE -> Unit
            }
            if (state.truncated) {
                Text(
                    stringResource(R.string.dev_body_truncated),
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = BrowserColors.warning,
                )
            }
            if (state.loading) {
                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                }
            }
            val palette = rememberSourcePalette()
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, contentPadding = PaddingValues(4.dp)) {
                items(state.rows, key = { row -> row.node?.id ?: "more-${row.moreParent}" }) { row ->
                    if (row.moreParent != null) {
                        BrowserSecondaryButton(
                            onClick = { scope.launch { state.loadMore(row.moreParent) } },
                            modifier = Modifier.padding(start = domIndent(row.depth) + 12.dp),
                        ) { Text(stringResource(R.string.dev_dom_more_children) + " (${row.loaded}/${row.total})") }
                    } else {
                        DomNodeRow(row, state, palette) {
                            state.select(it)
                            onDetailsChange(it.id)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DomNodeRow(row: DomRow, state: DomTreeState, palette: List<androidx.compose.ui.graphics.Color>, onSelect: (DomNode) -> Unit) {
    val node = row.node ?: return
    val scope = rememberCoroutineScope()
    val selected = state.selectedId == node.id
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .browserFocusRing(MaterialTheme.shapes.small)
            .semantics { this.selected = selected }
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else androidx.compose.ui.graphics.Color.Transparent)
            .clickable(role = androidx.compose.ui.semantics.Role.Button) { onSelect(node) }
            .padding(start = domIndent(row.depth), top = 2.dp, bottom = 2.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selected) Icon(painterResource(R.drawable.ic_ui_check), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
        if (node.childCount > 0) {
            Box(Modifier.background(MaterialTheme.colorScheme.surface, MaterialTheme.shapes.small).padding(4.dp)) {
            BrowserIconButton(onClick = { scope.launch { state.toggle(node) } }, modifier = Modifier.size(48.dp)) {
                Icon(
                    painterResource(R.drawable.ic_ui_chevron),
                    stringResource(if (row.expanded) R.string.dev_dom_collapse else R.string.dev_dom_expand, node.displayName),
                    Modifier.size(20.dp).rotate(if (row.expanded) 90f else 0f),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            }
        } else Spacer(Modifier.width(56.dp))
        when (node.kind) {
            DomNodeKind.ELEMENT -> {
                val primary = BrowserColors.syntax
                val tertiary = MaterialTheme.colorScheme.tertiary
                val stringColor = BrowserColors.secure
                val annotated = remember(node.name, node.attributes, primary, tertiary, stringColor) { buildAnnotatedString {
                    withStyle(SpanStyle(color = primary)) { append("<${node.name}") }
                    node.attributes.forEach { attribute ->
                        append(" ")
                        withStyle(SpanStyle(color = tertiary)) { append(attribute.name) }
                        append("=")
                        withStyle(SpanStyle(color = stringColor)) {
                            append("\"${attribute.value.take(120)}\"")
                        }
                    }
                    append(">")
                }
                }
                Column {
                    Text(annotated, fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal))
                    if (node.name == "iframe" || node.name == "frame") Text(
                        stringResource(R.string.dev_dom_frame_boundary),
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            DomNodeKind.TEXT -> Text(
                "\"${domTextPreview(node.text)}\"${if (node.textTruncated) "…" else ""}",
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal),
                color = BrowserColors.secure,
            )
            DomNodeKind.COMMENT -> Text(
                "<!-- ${node.text}${if (node.textTruncated) "…" else ""} -->",
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            DomNodeKind.DOCTYPE -> Text("<!DOCTYPE ${node.name}>",
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            DomNodeKind.OTHER -> Text(node.displayName, fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal))
        }
    }
}

@Composable
private fun SourceView(
    state: SourceViewerState,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    val resources = localizedResources()
    val context = LocalContext.current
    val feedback = LocalDevToolsFeedback.current
    val scroll = rememberLazyListState()
    var previousRevision by rememberSaveable { mutableIntStateOf(state.revision) }
    LaunchedEffect(state.revision) {
        if (previousRevision != state.revision) scroll.scrollToItem(0)
        previousRevision = state.revision
    }
    val exportName = stringResource(R.string.dev_source_export_name)
    var exportTarget by remember { mutableStateOf<SourceViewerState.ExportTarget?>(null) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/html")) { uri ->
        val target = exportTarget
        exportTarget = null
        if (uri != null) scope.launch {
            val ok = target != null && state.export(context, uri, target)
            feedback(resources.getString(if (ok) R.string.dev_source_exported else R.string.dev_source_export_failed))
        }
    }
    Column(Modifier.fillMaxSize()) {
        val page = state.page
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                page?.let {
                    stringResource(
                        R.string.dev_source_range,
                        1,
                        maxOf(1, it.endLine),
                        it.totalLines,
                    )
                } ?: stringResource(R.string.dev_source_title),
                Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            var options by remember { mutableStateOf(false) }
            Box {
                BrowserIconAction(R.drawable.ic_ui_more, stringResource(R.string.dev_more)) { options = true }
                BrowserDropdownMenu(options, { options = false }) {
                    BrowserDropdownMenuItem(text = { Text(stringResource(R.string.dev_source_copy_loaded)) },
                        enabled = state.blocks.isNotEmpty(), onClick = {
                            options = false
                            copyText(context, state.blocks.joinToString("") { it.text }, feedback)
                        })
                    BrowserDropdownMenuItem(text = { Text(stringResource(if (state.exporting) R.string.dev_source_exporting else R.string.dev_source_export)) },
                        enabled = !state.exporting, onClick = {
                            options = false
                            scope.launch {
                                state.loadIfNeeded()
                                state.exportTarget()?.let { target ->
                                    exportTarget = target
                                    exporter.launch(exportName)
                                }
                            }
                        })
                }
            }
        }
        val palette = rememberSourcePalette()
        when {
            state.loading && page == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(28.dp))
            }
            state.error && page == null -> EmptyState(stringResource(R.string.dev_source_read_failed))
            page == null -> EmptyState(stringResource(R.string.dev_source_loading))
            else -> LazyColumn(Modifier.fillMaxSize(), state = scroll) {
                items(state.blocks.size, key = { index -> "source-$index" }) { index ->
                    SourceBlockRow(state.blocks[index], palette)
                }
                if (state.nextOffset != null) item(key = "load-source") {
                    if (state.error) {
                        Column(Modifier.padding(16.dp)) {
                            Text(stringResource(R.string.dev_source_read_failed), style = MaterialTheme.typography.bodySmall)
                            BrowserSecondaryButton(onClick = { scope.launch { state.loadMore() } }) {
                                Text(stringResource(R.string.ui_retry))
                            }
                        }
                    } else {
                        LaunchedEffect(state.revision, state.nextOffset) { state.loadMore() }
                        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(24.dp))
                        }
                    }
                }
            }
        }
    }
}
