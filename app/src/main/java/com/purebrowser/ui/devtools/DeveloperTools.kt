package com.purebrowser.ui.devtools

import com.purebrowser.ui.components.BrowserTextButton
import com.purebrowser.ui.components.browserFocusRing
import android.content.res.Resources
import android.webkit.WebView
import android.view.ViewParent
import android.view.WindowManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import com.purebrowser.ui.components.BrowserActionPill
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.core.ConsoleLogEntry
import com.purebrowser.core.ConsoleLogLevel
import com.purebrowser.core.NetworkRequestLog
import com.purebrowser.devtools.CaptureNotice
import com.purebrowser.devtools.DevToolsController
import com.purebrowser.devtools.EnhancedCaptureState
import com.purebrowser.ui.shell.BrowserFullscreenSheet
import com.purebrowser.ui.shell.browserSheetInsets
import com.purebrowser.ui.shell.sheetInsetsPadding
import com.purebrowser.ui.shell.BrowserMotion
import com.purebrowser.ui.shell.BrowserSheetHeader
import com.purebrowser.ui.shell.BrowserIconAction
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.core.net.toUri
import com.purebrowser.ui.shell.localizedResources
import com.purebrowser.ui.theme.BrowserColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONTokener
import kotlin.coroutines.resume

private val EMPTY_CAPTURE: StateFlow<EnhancedCaptureState> = MutableStateFlow(EnhancedCaptureState())
private val EMPTY_NETWORK: StateFlow<List<NetworkRequestLog>> = MutableStateFlow(emptyList())

/** Console, network, elements and storage for the current tab. */
@Composable
internal fun DeveloperTools(
    webView: WebView?,
    devTools: DevToolsController,
    consoleEntries: List<ConsoleLogEntry>,
    onClearConsole: () -> Unit,
    onReloadPage: () -> Unit,
    onInspectNode: () -> Unit,
    pageUrl: String?,
    onConsoleVisibility: (Boolean) -> Unit,
    filterExplanation: @Composable (NetworkRequestLog) -> Unit,
    onDismiss: () -> Unit,
    onFeedback: (String) -> Unit,
) {
    val resources = localizedResources()
    val session = remember(webView, devTools) { devTools.sessionFor(webView) }
    val capture by (session?.state ?: EMPTY_CAPTURE).collectAsState()
    val networkEntries by (session?.network?.entries ?: EMPTY_NETWORK).collectAsState()
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var command by rememberSaveable { mutableStateOf("") }
    val identity = remember(webView, session, capture.documentId) { Any() }
    val currentIdentity by rememberUpdatedState(identity)
    var evaluations by remember(identity) { mutableStateOf<List<ConsoleLine>>(emptyList()) }
    val scope = rememberCoroutineScope()
    val tabStates = rememberSaveableStateHolder()
    val domState = remember(session) { session?.let { DomTreeState(it) } }
    val sourceState = remember(session) { session?.let { SourceViewerState(it) } }
    val storageState = remember(session, capture.documentId) { StorageTabState() }
    DisposableEffect(selectedTab, session) {
        session?.setNetworkVisible(selectedTab == 1)
        onConsoleVisibility(selectedTab == 0)
        onDispose {
            session?.setNetworkVisible(false)
            onConsoleVisibility(false)
        }
    }
    val execute: () -> Unit = {
        val expression = command.trim()
        if (expression.isNotEmpty() && webView != null) {
            command = ""
            session?.rememberCommand(expression)
            val owner = identity
            val ownerSession = session
            val expectedDocument = capture.documentId
            scope.launch {
                val result = try {
                    val raw = webView.awaitJavascript(expression)
                    withContext(Dispatchers.Default) {
                        "> $expression\n${decodeJavascriptString(raw).take(MAX_RESULT_CHARS)}"
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { resources.getString(R.string.ui_execution_failed, expression, error.message.orEmpty()) }
                if (currentIdentity === owner &&
                    (ownerSession == null || ownerSession.isCurrentDocument(expectedDocument))) {
                    evaluations = (evaluations + ConsoleLine((evaluations.lastOrNull()?.id ?: 0L) + 1, result)).takeLast(100)
                }
            }
        }
    }
    val enableCapture: () -> Unit = {
        session?.let {
            if (it.enable()) onReloadPage()
        }
    }
    CompositionLocalProvider(LocalDevToolsFeedback provides onFeedback) {
    BrowserFullscreenSheet(onDismissRequest = onDismiss) {
        // Compose handles IME insets. Platform auto-pan would additionally move the whole
        // window when the landscape console hides its toolbar as the keyboard opens.
        val dialogView = LocalView.current
        DisposableEffect(dialogView) {
            val window = generateSequence(dialogView as? ViewParent ?: dialogView.parent) { it.parent }
                .filterIsInstance<DialogWindowProvider>().firstOrNull()?.window
            val previousMode = window?.attributes?.softInputMode
            val resize = Runnable { window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE) }
            resize.run()
            dialogView.post(resize)
            onDispose {
                dialogView.removeCallbacks(resize)
                if (previousMode != null) window.setSoftInputMode(previousMode)
            }
        }
        // The parent window's safeDrawing may already include the keyboard. Use the
        // larger bottom inset once, including when only this dialog receives the IME.
        val bottom = browserSheetInsets().only(WindowInsetsSides.Bottom).union(WindowInsets.ime)
        BoxWithConstraints(
            Modifier.fillMaxSize()
                .sheetInsetsPadding(WindowInsetsSides.Horizontal + WindowInsetsSides.Top)
                .windowInsetsPadding(bottom)
        ) {
        // Measure inside the dialog after its insets have been consumed. Activity IME
        // visibility can lag behind this window during rotation or keyboard animation.
        val shortWindow = maxHeight < 260.dp
        val compactInput = selectedTab == 0 && shortWindow && WindowInsets.ime.getBottom(LocalDensity.current) > 0
        val headerWithBack: @Composable (() -> Unit) -> Unit = { onBack ->
            if (!compactInput) {
                CaptureHeader(capture, enableCapture, { session?.disable() }, onBack)
                CaptureNoticeText(capture)
                PrimaryScrollableTabRow(selectedTabIndex = selectedTab, edgePadding = 0.dp,
                    containerColor = MaterialTheme.colorScheme.surface) {
                    listOf(R.string.ui_console, R.string.ui_network, R.string.dev_tab_elements, R.string.dev_tab_storage)
                        .forEachIndexed { index, label ->
                            Tab(selected = selectedTab == index, onClick = { selectedTab = index },
                                modifier = Modifier.heightIn(min = 48.dp).browserFocusRing(MaterialTheme.shapes.small, inset = true),
                                selectedContentColor = MaterialTheme.colorScheme.onSurface,
                                unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                text = { Text(resources.getString(label), fontWeight = if (selectedTab == index) FontWeight.SemiBold else FontWeight.Medium) })
                        }
                }
            }
        }
        val header: @Composable () -> Unit = {
            headerWithBack(com.purebrowser.ui.shell.browserSheetDismiss())
        }
        Column(Modifier.fillMaxSize()) {
            AnimatedContent(
                targetState = selectedTab,
                transitionSpec = {
                    fadeIn(BrowserMotion.contentCross()) togetherWith fadeOut(BrowserMotion.contentCross())
                },
                label = "developerTabContent",
            ) { tab ->
                tabStates.SaveableStateProvider(tab) {
                    when (tab) {
                        0 -> ConsoleTab(consoleEntries, evaluations, command, { command = it.take(MAX_COMMAND_CHARS) }, execute,
                            webView != null, { evaluations = emptyList(); onClearConsole() }, !compactInput,
                            shortWindow, session?.commandHistory.orEmpty(), header)
                        1 -> NetworkLogTab(
                            entries = networkEntries,
                            onClear = { session?.clearNetwork() },
                            explanation = filterExplanation,
                            session = session,
                            header = header,
                        )
                        2 -> key(session, capture.documentId) {
                            ElementsTab(
                                session = session,
                                capture = capture,
                                domState = domState,
                                sourceState = sourceState,
                                onInspectNode = onInspectNode,
                                header = header,
                            )
                        }
                        3 -> key(session, capture.documentId) {
                            StorageTab(session = session, pageUrl = pageUrl, state = storageState, header = headerWithBack)
                        }
                    }
                }
            }
        }
        }
    }

    }
}

@Composable
private fun CaptureHeader(capture: EnhancedCaptureState, onEnable: () -> Unit, onStop: () -> Unit, onBack: () -> Unit) {
    val resources = localizedResources()
    val status = resources.getString(when {
        capture.installing -> R.string.dev_enhanced_installing
        capture.enabled && capture.ready -> R.string.dev_enhanced_ready
        capture.enabled -> R.string.dev_enhanced_document_pending
        capture.stopped -> R.string.dev_enhanced_stopped
        else -> R.string.dev_enhanced_off
    })
    val title = resources.getString(R.string.menu_developer_tools)
    val start = resources.getString(R.string.dev_enhanced_enable)
    val stop = resources.getString(R.string.dev_enhanced_stop)
    val measurer = rememberTextMeasurer()
    val titleWidth = measurer.measure(title, MaterialTheme.typography.titleLarge, softWrap = false).size.width
    val pillTextWidth = listOf(start, stop).maxOf {
        measurer.measure(it, MaterialTheme.typography.labelLarge, softWrap = false).size.width
    }
    val action: @Composable (Modifier) -> Unit = { modifier ->
        BrowserActionPill(
            text = if (capture.enabled) stop else start,
            onClick = if (capture.enabled) onStop else onEnable,
            modifier = modifier.semantics { stateDescription = status },
            enabled = capture.enabled || (capture.supported && !capture.installing),
        )
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Include the back target, header and pill padding, and a gap after the title.
        // Reserve space for both labels so starting capture does not move the tabs.
        val requiredWidth = with(LocalDensity.current) { (titleWidth + pillTextWidth).toDp() } + 48.dp + 16.dp + 32.dp + 8.dp
        val inline = maxWidth >= requiredWidth
        Column {
            BrowserSheetHeader(title, onBack = onBack) {
                if (inline) action(Modifier.padding(start = 8.dp))
            }
            if (!inline) action(Modifier.padding(horizontal = 16.dp))
        }
    }
}

@Composable
private fun CaptureNoticeText(capture: EnhancedCaptureState) {
    val resources = localizedResources()
    val notice = when {
        !capture.supported -> resources.getString(R.string.dev_enhanced_limited)
        capture.notice == CaptureNotice.HTTP_ONLY -> resources.getString(R.string.dev_enhanced_http_only)
        capture.notice == CaptureNotice.SCRIPT_MISSING -> resources.getString(R.string.dev_enhanced_script_missing)
        capture.notice == CaptureNotice.INSTALL_FAILED -> resources.getString(
            R.string.dev_enhanced_install_failed, capture.errorDetail.orEmpty())
        else -> null
    }
    notice?.let {
        Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ConsoleTab(entries: List<ConsoleLogEntry>, evaluations: List<ConsoleLine>, command: String,
    onCommandChange: (String) -> Unit, onExecute: () -> Unit, canExecute: Boolean, onClear: () -> Unit, showHeader: Boolean,
    shortWindow: Boolean, history: List<String>, header: @Composable () -> Unit) {
    val resources = localizedResources()
    val scroll = rememberLazyListState()
    var query by rememberSaveable { mutableStateOf("") }
    var level by rememberSaveable { mutableStateOf<ConsoleLogLevel?>(null) }
    var showHistory by remember { mutableStateOf(false) }
    var searchFocused by remember { mutableStateOf(false) }
    val filtered = remember(entries, query, level, resources) {
        entries.filter { (level == null || it.level == level) &&
            (query.isEmpty() || formatConsoleEntry(it, resources).contains(query, ignoreCase = true)) }
    }
    val filteredEvaluations = remember(evaluations, query) {
        evaluations.filter { it.text.contains(query, ignoreCase = true) }
    }
    var lastEvaluation by rememberSaveable { mutableStateOf<Long?>(null) }
    var followEvaluation by remember { mutableStateOf(false) }
    val dragging by scroll.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(dragging) { if (dragging) followEvaluation = false }
    LaunchedEffect(evaluations.lastOrNull()?.id) {
        val newest = evaluations.lastOrNull()?.id
        if (newest != lastEvaluation) {
            lastEvaluation = newest
            followEvaluation = true
            val index = filteredEvaluations.indexOfLast { it.id == newest }
            if (index >= 0) scroll.scrollToItem(filtered.size + index)
        }
    }
    // The keyboard can temporarily hide the header and enlarge the result viewport.
    // Keep a freshly requested result visible as that viewport settles; a user's drag
    // ends following, and restoring an existing tab never starts it again.
    LaunchedEffect(followEvaluation, filtered.size, filteredEvaluations) {
        if (followEvaluation) snapshotFlow { scroll.layoutInfo.viewportSize }.collect {
            val index = filteredEvaluations.indexOfLast { it.id == lastEvaluation }
            if (index >= 0) scroll.requestScrollToItem(filtered.size + index)
        }
    }
    if (showHistory) com.purebrowser.ui.shell.BrowserAlertDialog(
        onDismissRequest = { showHistory = false },
        title = { Text(resources.getString(R.string.dev_console_history)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(history) { expression ->
                    BrowserActionPill(expression, { onCommandChange(expression); showHistory = false },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
                }
            }
        },
        confirmButton = {}, dismissButton = { BrowserTextButton(onClick = { showHistory = false }) { Text(resources.getString(R.string.ui_close)) } },
    )
    val filters: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup()
            .padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BrowserActionPill(resources.getString(R.string.dev_console_all), { level = null }, selected = level == null)
            ConsoleLogLevel.entries.forEach { item ->
                val label = when (item) {
                    ConsoleLogLevel.LOG -> R.string.dev_console_log
                    ConsoleLogLevel.INFO -> R.string.dev_console_info
                    ConsoleLogLevel.WARNING -> R.string.dev_console_warning
                    ConsoleLogLevel.ERROR -> R.string.dev_console_error
                    ConsoleLogLevel.DEBUG -> R.string.dev_console_debug
                    ConsoleLogLevel.TIP -> R.string.dev_console_tip
                }
                BrowserActionPill(resources.getString(label), { level = item }, selected = level == item)
            }
        }
    }
    DevToolsPage(controlsHeightFraction = if (!showHeader && searchFocused) 1f else 0.5f, controls = {
            header()
            // Keep the active editor mounted when the IME switches to the compact layout.
            if (showHeader || searchFocused) Column {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f).onFocusChanged { searchFocused = it.hasFocus }) {
                        DevToolsSearchField(query, resources.getString(R.string.dev_console_search)) { query = it }
                    }
                    BrowserTextButton(onClick = onClear, enabled = entries.isNotEmpty() || evaluations.isNotEmpty(), destructive = true) { Text(resources.getString(R.string.ui_clear)) }
                }
            }
            if (shortWindow && showHeader) filters()
    }) {
            if (!shortWindow && showHeader) filters()
            Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                LazyColumn(state = scroll,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    contentPadding = PaddingValues(vertical = 8.dp),
                ) {
                    if (filtered.isEmpty() && filteredEvaluations.isEmpty()) item {
                        Text(resources.getString(if (entries.isEmpty() && evaluations.isEmpty()) R.string.ui_no_console_output else R.string.library_no_results), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    items(filtered, key = { "log-${it.id}" }, contentType = { "log" }) { entry ->
                        ConsoleEntry(entry)
                        HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)

                    }
                    items(filteredEvaluations, key = { "eval-${it.id}" }, contentType = { "evaluation" }) { line ->
                        SelectableText(line.text, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(vertical = 2.dp))
                    }
                }
            }
            if (showHeader || !searchFocused) Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                BrowserIconAction(R.drawable.ic_ui_history, resources.getString(R.string.dev_console_history),
                    enabled = history.isNotEmpty()) { showHistory = true }
                com.purebrowser.ui.components.BrowserTextField(
                    value = command, onValueChange = onCommandChange,
                    label = resources.getString(R.string.ui_enter_a_javascript_command),
                    modifier = Modifier.weight(1f),
                    accessibilityLabel = resources.getString(R.string.ui_enter_a_javascript_command),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { onExecute() }),
                )
                Spacer(Modifier.width(8.dp))
                com.purebrowser.ui.components.BrowserActionPill(
                    text = resources.getString(R.string.ui_run),
                    onClick = onExecute,
                    enabled = canExecute && command.isNotBlank(),
                    iconRes = R.drawable.ic_ui_play,
                )
            }
        }
}

@Composable
private fun ConsoleEntry(entry: ConsoleLogEntry) {
    val resources = localizedResources()
    SelectionContainer {
        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            Text(entry.message.ifBlank { resources.getString(R.string.ui_empty_message) },
                fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                color = consoleColor(entry.level))
            val location = entry.sourceId.substringAfterLast('/').ifBlank { entry.sourceId }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(entry.level.name, style = MaterialTheme.typography.labelMedium, color = consoleColor(entry.level))
                if (location.isNotBlank()) {
                    Text("$location:${entry.lineNumber.coerceAtLeast(0)}", Modifier.weight(1f).padding(start = 8.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
internal fun NetworkRequestItem(request: NetworkRequestLog, onOpen: () -> Unit) {
    val resources = localizedResources()
    val name = remember(request.url) {
        val parsed = request.url.toUri()
        parsed.lastPathSegment?.takeIf { it.isNotBlank() } ?: parsed.host ?: request.url
    }
    val statusColor = when {
        request.blocked -> BrowserColors.warning
        request.statusCode != null && request.statusCode in 200..399 -> BrowserColors.secure
        request.statusCode != null || request.errorCode != null || request.failed -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(onClick = onOpen, color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
        .browserFocusRing(MaterialTheme.shapes.small, inset = true).semantics { role = Role.Button }) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(name, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium)
                Text(request.statusText(resources), color = statusColor, style = MaterialTheme.typography.labelMedium)
            }
            Text(listOfNotNull(
                request.method.takeIf { request.methodKnown },
                resources.getString(com.purebrowser.core.NetworkCategory.of(request).label),
                request.durationText(resources).takeIf { request.durationMs != null || (!request.completed && !request.settled) },
                request.sizeBytes?.let { request.sizeText(resources) },
                resources.getString(if (request.pageScript) R.string.dev_enhanced_source_page_script else R.string.dev_enhanced_source_webview),
            ).joinToString(" · "), Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            request.errorDescription?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        }
    }
    com.purebrowser.ui.components.BrowserGroupDivider()
}

private data class ConsoleLine(val id: Long, val text: String)

private fun formatConsoleEntry(entry: ConsoleLogEntry, textResources: Resources): String {
    val prefix = when (entry.level) {
        ConsoleLogLevel.ERROR -> "[ERROR]"
        ConsoleLogLevel.WARNING -> "[WARN]"
        ConsoleLogLevel.DEBUG -> "[DEBUG]"
        ConsoleLogLevel.TIP -> "[TIP]"
        ConsoleLogLevel.INFO -> "[INFO]"
        ConsoleLogLevel.LOG -> "[LOG]"
    }
    val location = entry.sourceId.takeIf { it.isNotBlank() }?.let {
        " ($it:${entry.lineNumber.coerceAtLeast(0)})"
    }.orEmpty()
    return "$prefix$location ${entry.message.ifBlank { textResources.getString(R.string.ui_empty_message) }}"
}

@Composable
private fun consoleColor(level: ConsoleLogLevel): Color = when (level) {
    ConsoleLogLevel.ERROR -> MaterialTheme.colorScheme.error
    ConsoleLogLevel.WARNING -> BrowserColors.warning
    ConsoleLogLevel.DEBUG -> MaterialTheme.colorScheme.tertiary
    ConsoleLogLevel.TIP, ConsoleLogLevel.INFO -> BrowserColors.secure
    ConsoleLogLevel.LOG -> MaterialTheme.colorScheme.onSurface
}

/** Cancellation discards callbacks from a closed tab or an obsolete document. */
private suspend fun WebView.awaitJavascript(script: String): String? = suspendCancellableCoroutine { continuation ->
    evaluateJavascript(script) { raw -> if (continuation.isActive) continuation.resume(raw) }
}

private fun decodeJavascriptString(raw: String?): String {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty() || value == "null") return ""
    return runCatching { JSONTokener(value).nextValue() as? String ?: value }.getOrElse { value.removeSurrounding("\"") }
}

private const val MAX_COMMAND_CHARS = 8_192
private const val MAX_RESULT_CHARS = 8_192
