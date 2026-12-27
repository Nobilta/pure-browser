package com.purebrowser.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.webkit.WebViewFeature
import com.purebrowser.ui.shell.userItemMotion
import com.purebrowser.R
import com.purebrowser.core.TextDownloader
import com.purebrowser.core.UrlUtils
import com.purebrowser.tabs.BrowserSessionState.PendingLaunch
import com.purebrowser.ui.components.BrowserActionPill
import com.purebrowser.ui.components.BrowserGroupCard
import com.purebrowser.ui.components.BrowserSwitch
import com.purebrowser.ui.components.BrowserTextButton
import com.purebrowser.ui.components.BrowserTextField
import com.purebrowser.ui.components.browserFocusRing
import com.purebrowser.userscript.InstalledUserScript
import com.purebrowser.userscript.UserScriptMetadata
import com.purebrowser.userscript.UserScriptStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.purebrowser.ui.shell.BrowserFullscreenSheet
import com.purebrowser.ui.shell.sheetInsetsPadding
import com.purebrowser.ui.shell.browserSheetDismiss
import com.purebrowser.ui.shell.BrowserAlertDialog
import com.purebrowser.ui.shell.BrowserSheetHeader
import com.purebrowser.ui.shell.localizedResources

internal data class ScriptDraft(val source: String, val url: String?, val metadata: UserScriptMetadata, val previewOnly: Boolean = false, val fromCode: Boolean = false, val originalId: String? = null)

private enum class ScriptGroup { RUNNING_HERE, ENABLED, DISABLED }

/** Only data lives in the browser session. The current window supplies the action when leaving. */
internal class ScriptEditorExit {
    sealed interface Target {
        data object Back : Target
        class Link(val text: String) : Target
        class Html(val launch: PendingLaunch) : Target
        class Download(val id: Long) : Target
        class Import(val url: String) : Target
    }

    class Source(val opened: String = "", val url: String? = null, val originalId: String? = null) {
        var text by mutableStateOf(opened)
        var editing by mutableStateOf(opened.isEmpty())
        var reviewing by mutableStateOf(false)
        val position = ScriptPosition()
    }

    var source by mutableStateOf<Source?>(null)
    var draft by mutableStateOf<ScriptDraft?>(null)
    var importUrl by mutableStateOf<String?>(null)
    var operating by mutableStateOf(false)
    val busy get() = operating || source?.reviewing == true
    val changed get() = source?.let { it.text != it.opened } == true
    var pending by mutableStateOf<Target?>(null)
        private set

    fun beforeLeaving(target: Target, open: (Target) -> Unit) {
        if (pending != null) return
        if (busy || changed) pending = target
        else {
            clear()
            open(target)
        }
    }

    fun answer(target: Target, leave: Boolean, open: (Target) -> Unit) {
        if (pending !== target || busy) return
        if (leave) {
            clear()
            open(target)
        } else pending = null
    }

    fun clear() {
        source = null
        draft = null
        importUrl = null
        pending = null
        operating = false
    }
}

@Composable
internal fun UserScriptsSheet(
    store: UserScriptStore,
    editorExit: ScriptEditorExit,
    onLeave: (ScriptEditorExit.Target) -> Unit,
    onDismiss: () -> Unit,
    /**
     * The page the sheet was opened from, and whether it is private.
     *
     * The sheet marks scripts actually running on this page; switches show whether scripts are enabled.
     */
    pageUrl: String? = null,
    isIncognito: Boolean = false,
    /**
     * Ids of the scripts the page on screen actually received.
     *
     * Deliberately not recomputed from the match patterns here: a script installed or enabled since
     * the page loaded has not run in it, and the menu already reports that from the recorded set.
     * Two surfaces disagreeing about the same question is worse than one of them saying less.
     */
    runningHere: Set<String> = emptySet(),
    runtime: com.purebrowser.userscript.UserScriptRuntime? = null,
    onCommandDismiss: () -> Unit = onDismiss,
) {
    val res = localizedResources()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scripts by store.scripts.collectAsState()
    val commands = runtime?.commands?.collectAsState()?.value.orEmpty()
    // Page relevance changes display order only; storage and execution keep install order.
    val groupedScripts = remember(scripts, runningHere) {
        scripts.groupBy { script ->
            when {
                !script.enabled -> ScriptGroup.DISABLED
                script.metadata.id in runningHere -> ScriptGroup.RUNNING_HERE
                else -> ScriptGroup.ENABLED
            }
        }
    }
    val busy = editorExit.busy
    var error by remember { mutableStateOf<String?>(null) }
    var needsReload by rememberSaveable { mutableStateOf(false) }
    var showUrlInput by remember { mutableStateOf(false) }
    var draft by editorExit::draft
    val editor = editorExit.source
    fun openSource(source: String, url: String?, originalId: String?) {
        editorExit.source = ScriptEditorExit.Source(source, url, originalId)
        draft = null
        error = null
    }
    var urlInputText by rememberSaveable { mutableStateOf("") }
    var deleting by remember { mutableStateOf<InstalledUserScript?>(null) }
    val fullRuntime = remember {
        WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    }
    suspend fun attempt(showBusy: Boolean = true, failureMessage: String? = null, action: suspend () -> Unit) {
        if (showBusy) editorExit.operating = true
        error = null
        try { action() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = failureMessage ?: res.getString(R.string.script_operation_failed) }
        finally { if (showBusy) editorExit.operating = false }
    }
    suspend fun loadUrl(url: String) {
        attempt {
            val source = TextDownloader().get(url.trim(), UserScriptStore.MAX_TOTAL_BYTES).text ?: error("Empty script")
            val metadata = withContext(Dispatchers.Default) { UserScriptMetadata.parse(source) }
            draft = ScriptDraft(source, url.trim(), metadata)
            showUrlInput = false
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            attempt {
                val source = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use {
                        TextDownloader.readText(it, UserScriptStore.MAX_TOTAL_BYTES)
                    } ?: error("Unable to open script")
                }
                draft = ScriptDraft(source, null, withContext(Dispatchers.Default) { UserScriptMetadata.parse(source) })
            }
        }
    }
    val initialUrl = editorExit.importUrl
    LaunchedEffect(initialUrl) {
        store.initialize()
        if (store.loadFailed) error = res.getString(R.string.script_saved_read_failed)
        if (initialUrl != null) {
            loadUrl(initialUrl)
            if (editorExit.importUrl == initialUrl) editorExit.importUrl = null
        }
    }

    // A cancelled check is safe to restart after recreation. Keep the exit blocked until it finishes.
    if (editor != null && editor.reviewing) LaunchedEffect(editor) {
        val input = editor.text
        attempt(showBusy = false, failureMessage = res.getString(R.string.script_invalid_source)) {
            if (withContext(Dispatchers.Default) { input.toByteArray(Charsets.UTF_8).size } > UserScriptStore.MAX_TOTAL_BYTES) {
                error = res.getString(R.string.script_source_too_large)
                return@attempt
            }
            val metadata = withContext(Dispatchers.Default) { UserScriptMetadata.parse(input) }
            if (editorExit.source === editor) {
                draft = ScriptDraft(input, editor.url, metadata, fromCode = true, originalId = editor.originalId)
            }
        }
        editor.reviewing = false
    }
    BrowserFullscreenSheet(onDismissRequest = { editorExit.clear(); onDismiss() }) {
        Column(Modifier.fillMaxSize().sheetInsetsPadding()) {
            BrowserSheetHeader(res.getString(R.string.script_title), onBack = browserSheetDismiss(),
                titleStyle = MaterialTheme.typography.headlineSmall)
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
                item(key = "script-imports") {
                    if (isIncognito) Text(res.getString(R.string.script_status_incognito),
                        Modifier.padding(vertical = 4.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else if (pageUrl != null && !UrlUtils.isHttpUrl(pageUrl)) Text(res.getString(R.string.script_status_no_page),
                        Modifier.padding(vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!fullRuntime) Text(res.getString(R.string.script_old_webview), Modifier.padding(vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BrowserActionPill(res.getString(R.string.script_import_url), { error = null; showUrlInput = true }, enabled = !busy)
                        BrowserActionPill(res.getString(R.string.script_paste), {
                            error = null
                            editorExit.source = ScriptEditorExit.Source()
                        }, enabled = !busy)
                        BrowserActionPill(res.getString(R.string.script_import_file), { picker.launch(arrayOf("*/*")) }, enabled = !busy)
                    }
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (needsReload) Text(res.getString(R.string.script_reload_hint), Modifier.padding(vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!showUrlInput && editor == null && draft == null) error?.let { Text(it, Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.error) }
                }
                if (scripts.isEmpty()) item { Text(res.getString(R.string.script_empty), Modifier.padding(vertical = 16.dp)) }
                ScriptGroup.entries.forEach { group ->
                    val entries = groupedScripts[group] ?: return@forEach
                    item(key = "script-group:${group.name}") {
                        val title = when (group) {
                            ScriptGroup.RUNNING_HERE -> R.string.script_runs_here
                            ScriptGroup.ENABLED -> if (ScriptGroup.RUNNING_HERE in groupedScripts)
                                R.string.script_other_enabled else R.string.script_enabled
                            ScriptGroup.DISABLED -> R.string.script_disabled
                        }
                        Text(res.getString(title), style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(top = 16.dp, bottom = 6.dp).semantics { heading() })
                    }
                    items(entries, key = { "script:${it.metadata.id}" }) { script ->
                        val metadata = script.metadata
                        val ownTaps = Modifier.pointerInput(Unit) { detectTapGestures(onTap = {}) }
                        // Inspecting, updating and deleting stay available for a script whose switch cannot be used.
                        BrowserGroupCard(modifier = userItemMotion().fillMaxWidth().padding(bottom = 6.dp)
                            .browserFocusRing(MaterialTheme.shapes.large)
                            .clip(MaterialTheme.shapes.large)
                            .clickable(role = Role.Button) {
                                error = null
                                draft = ScriptDraft(script.source, script.sourceUrl, metadata, previewOnly = true)
                            }) {
                            Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                val canToggle = script.enabled || (metadata.supported && (fullRuntime || !metadata.needsBridge))
                                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Row(Modifier.weight(1f).heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text(metadata.name, style = MaterialTheme.typography.titleMedium)
                                        Spacer(Modifier.width(8.dp))
                                    }
                                    Box(ownTaps) {
                                        BrowserSwitch(script.enabled, onCheckedChange = { value ->
                                            scope.launch { attempt(showBusy = false) { store.setEnabled(metadata.id, value); needsReload = true } }
                                        }, modifier = Modifier.semantics { contentDescription = metadata.name }, enabled = canToggle)
                                    }
                                }
                                if (!metadata.supported) Text(res.getString(R.string.script_unsupported, metadata.unsupported.joinToString(", ")),
                                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                val scriptCommands = commands.filter { it.scriptId == metadata.id }
                                if (scriptCommands.isNotEmpty()) FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    scriptCommands.forEach { command ->
                                        Box(ownTaps) {
                                            BrowserActionPill(command.title, {
                                                if (command.autoClose) onCommandDismiss()
                                                runtime?.runCommand(command)
                                            }, enabled = !busy)
                                        }
                                    }
                                }
                                FlowRow(Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Box(ownTaps) {
                                        BrowserActionPill(res.getString(R.string.script_source), {
                                            openSource(script.source, script.sourceUrl, metadata.id)
                                        }, enabled = !busy)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        // The editor owns its window. Only the list publishes this route's back action.
        if (editor != null && draft == null && editorExit.pending != ScriptEditorExit.Target.Back) {
            UserScriptSourceSheet(editor.text, onSourceChange = { editor.text = it; error = null }, busy, error,
                position = editor.position, editing = editor.editing, onEditingChange = { editor.editing = it },
                onDismiss = {
                    if (!busy) {
                        error = null
                        editorExit.beforeLeaving(ScriptEditorExit.Target.Back, onLeave)
                    }
                },
                onReview = { editor.reviewing = true })
        }
        // The standalone sheet creates its own window. Compose the editor and its dialogs
        // in that window's content so recreation cannot put the editor above the prompt.
        if (showUrlInput) {
            fun dismissInput() {
                if (busy) return
                showUrlInput = false
                error = null
            }
            BrowserAlertDialog(onDismissRequest = ::dismissInput,
                scrollableContent = true,
                modifier = Modifier.safeDrawingPadding().padding(horizontal = 24.dp),
                properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
                title = { Text(res.getString(R.string.script_import_url)) },
                text = {
                    BrowserTextField(value = urlInputText, onValueChange = { urlInputText = it; error = null },
                        label = res.getString(R.string.bookmark_edit_url),
                        enabled = !busy, errorMessage = error, modifier = Modifier.fillMaxWidth())
                },
                confirmButton = { BrowserTextButton(enabled = urlInputText.isNotBlank() && !busy,
                    onClick = { scope.launch { loadUrl(urlInputText) } }) { Text(res.getString(R.string.script_review)) } },
                dismissButton = { BrowserTextButton(onClick = ::dismissInput, enabled = !busy) { Text(res.getString(R.string.action_cancel)) } })
        }
        if (editorExit.pending == null) draft?.let { current ->
            val metadata = current.metadata
            val installedScript = scripts.firstOrNull { it.metadata.id == metadata.id }
            val replacing = installedScript != null
            fun leavePreview() {
                draft = null
            }
            BrowserAlertDialog(onDismissRequest = { if (!busy) leavePreview() },
                scrollableContent = true,
                title = { Text(metadata.name) },
                text = {
                    Column {
                        if (metadata.version.isNotBlank()) Text(metadata.version, style = MaterialTheme.typography.bodySmall)
                        if (metadata.description.isNotBlank()) Text(metadata.description)
                        if (!current.previewOnly) Text(res.getString(R.string.script_trust_notice))
                        Text(res.getString(R.string.script_match_sites, (metadata.matches + metadata.includes).joinToString("\n")), Modifier.padding(top = 12.dp))
                        if (metadata.excludes.isNotEmpty() || metadata.excludeMatches.isNotEmpty()) Text(
                            res.getString(R.string.script_excluded_sites, (metadata.excludes + metadata.excludeMatches).joinToString("\n")))
                        Text(res.getString(R.string.script_grants, metadata.grants.joinToString(", ")), Modifier.padding(top = 8.dp))
                        Text(res.getString(R.string.script_timing, metadata.runAt))
                        if (metadata.grants("GM_xmlhttpRequest") || metadata.grants("GM_download")) Text(res.getString(R.string.script_connects,
                            metadata.connects.joinToString(", ").ifEmpty { res.getString(R.string.script_connect_self) }), Modifier.padding(top = 8.dp))
                        if (metadata.requires.isNotEmpty()) Text(res.getString(R.string.script_requires, metadata.requires.joinToString("\n")))
                        if (metadata.resources.isNotEmpty()) Text(res.getString(R.string.script_resources,
                            metadata.resources.entries.joinToString("\n") { "${it.key}: ${it.value}" }))
                        if (!metadata.supported) Text(res.getString(R.string.script_unsupported, metadata.unsupported.joinToString(", ")),
                            color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
                        if (replacing && !current.previewOnly) Text(res.getString(R.string.script_replace_notice), Modifier.padding(top = 8.dp))
                        if (current.originalId != null && current.originalId != metadata.id) Text(
                            res.getString(R.string.script_identity_changed), Modifier.padding(top = 8.dp))
                        if (!current.previewOnly && !current.fromCode) {
                            BrowserActionPill(res.getString(R.string.script_source), {
                                openSource(current.source, current.url, current.originalId)
                            }, enabled = !busy, modifier = Modifier.padding(top = 12.dp))
                        }
                        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    }
                },
                confirmButton = {
                    BrowserTextButton(enabled = !busy, onClick = {
                        if (current.previewOnly) draft = null
                        else scope.launch { attempt {
                            val installed = store.install(current.source, current.url)
                            needsReload = needsReload || installed.enabled || metadata.id in runningHere
                            draft = null
                            if (current.fromCode) editorExit.source = null
                        } }
                    }) { Text(res.getString(if (current.previewOnly) R.string.ui_close else if (replacing) R.string.script_replace else R.string.script_install)) }
                },
                dismissButton = {
                    if (current.previewOnly && installedScript != null) {
                        installedScript.sourceUrl?.let { url ->
                            BrowserTextButton(onClick = { scope.launch { loadUrl(url) } }, enabled = !busy) {
                                Text(res.getString(R.string.script_update))
                            }
                        }
                        BrowserTextButton(onClick = { deleting = installedScript }, enabled = !busy, destructive = true) {
                            Text(res.getString(R.string.cd_delete))
                        }
                    } else BrowserTextButton(onClick = { leavePreview() }, enabled = !busy) {
                        Text(res.getString(if (current.fromCode) R.string.script_continue_editing else R.string.action_cancel))
                    }
                })
        }
        deleting?.let { script ->
            com.purebrowser.ui.shell.BrowserConfirmDialog(destructive = true,
                title = res.getString(R.string.cd_delete),
                message = res.getString(R.string.script_delete_notice, script.metadata.name),
                confirmText = res.getString(R.string.cd_delete),
                dismissText = res.getString(R.string.action_cancel),
                onConfirm = {
                    scope.launch { attempt { store.remove(script.metadata.id); needsReload = true; draft = null } }
                    deleting = null
                },
                onDismiss = { deleting = null },
            )
        }
        // A running review may still produce a preview. Resolve it before allowing discard.
        if (!busy) editorExit.pending?.let { request ->
            if (!editorExit.changed) {
                LaunchedEffect(request) {
                    editorExit.answer(request, leave = true, onLeave)
                }
            } else com.purebrowser.ui.shell.BrowserConfirmDialog(destructive = true,
                title = res.getString(R.string.script_discard_title),
                message = res.getString(R.string.script_discard_message),
                confirmText = res.getString(R.string.script_discard_confirm),
                dismissText = res.getString(R.string.script_keep_editing),
                onConfirm = { editorExit.answer(request, leave = true, onLeave) },
                onDismiss = { editorExit.answer(request, leave = false, onLeave) },
            )
        }
    }
}
