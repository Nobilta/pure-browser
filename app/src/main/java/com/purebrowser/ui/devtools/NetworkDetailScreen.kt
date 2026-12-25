package com.purebrowser.ui.devtools

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.core.NetworkCategory
import com.purebrowser.core.NetworkRequestLog
import com.purebrowser.core.formatBytes
import com.purebrowser.devtools.BodyPreview
import com.purebrowser.devtools.BodyReason
import com.purebrowser.devtools.DevToolsSession
import com.purebrowser.devtools.NetworkRequestDetail
import com.purebrowser.devtools.NetworkSource
import com.purebrowser.devtools.QueryParameter
import com.purebrowser.ui.shell.BrowserSheetHeader
import com.purebrowser.ui.shell.localizedResources
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun NetworkDetailScreen(
    session: DevToolsSession,
    requestId: Long,
    onBack: () -> Unit,
    explanation: @Composable (NetworkRequestLog) -> Unit,
) {
    val resources = localizedResources()
    val revision by session.details.revision.collectAsState()
    val detail = remember(revision, requestId) { session.details.get(requestId) }
    val entry = remember(revision, requestId) {
        session.network.snapshot().firstOrNull { it.id == requestId }
    }
    Column(Modifier.fillMaxSize()) {
        BrowserSheetHeader(stringResource(R.string.dev_network_detail_title), onBack = onBack)
        if (detail == null) {
            EmptyState(stringResource(R.string.dev_network_record_gone))
            return@Column
        }
        val status = networkDetailStatusText(detail, entry, resources)
        val duration = detail.durationMs ?: entry?.durationMs
        val size = detail.sizeBytes ?: entry?.sizeBytes
        val failure = failureText(detail, entry, resources)
        val query = detail.queryParameters
        val requestJson = isJson(detail.requestBody)
        val responseJson = isJson(detail.responseBody)
        var requestFormatted by rememberSaveable(detail.id) { mutableStateOf(true) }
        var responseFormatted by rememberSaveable(detail.id) { mutableStateOf(true) }
        val requestDocument = if (requestJson) rememberJsonDocument(detail.requestBody.text) else null
        val responseDocument = if (responseJson) rememberJsonDocument(detail.responseBody.text) else null
        val requestExpanded = rememberExpanded(requestDocument)
        val responseExpanded = rememberExpanded(responseDocument)
        val requestRows = rememberJsonRows(requestDocument, requestExpanded)
        val responseRows = rememberJsonRows(responseDocument, responseExpanded)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                SectionCard(
                    title = stringResource(R.string.dev_network_overview),
                ) {
                    DetailRow(stringResource(R.string.dev_network_full_url), detail.url)
                    DetailRow(
                        stringResource(R.string.dev_network_method),
                        if (detail.methodKnown) detail.method else stringResource(R.string.dev_storage_unknown),
                    )
                    DetailRow(stringResource(R.string.dev_network_type),
                        resources.getString(NetworkCategory.of(entry ?: nativeEntry(detail)).label))
                    DetailRow(stringResource(R.string.dev_network_status), status)
                    if (detail.blocked) detail.statusCode?.let {
                        DetailRow(stringResource(R.string.dev_network_status_source), it.toString())
                    }
                    DetailRow(stringResource(R.string.dev_network_duration), duration?.let { "$it ms" }
                        ?: stringResource(R.string.dev_duration_unknown))
                    detail.pageLoadMs?.let {
                        DetailRow(stringResource(R.string.dev_network_page_load), "$it ms")
                    }
                    DetailRow(stringResource(R.string.dev_network_size),
                        size?.let(::formatBytes) ?: stringResource(R.string.ui_unknown_size))
                    failure?.let { DetailRow(stringResource(R.string.dev_network_failure), it) }
                    if (shouldShowNetworkCaptureProgress(detail)) {
                        LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 4.dp))
                    }

                }
            }
            if (entry != null && (detail.blocked || !entry.isForMainFrame)) item {
                SectionCard(title = stringResource(R.string.dev_network_filter)) { explanation(entry) }
            }
            item {
                SectionCard(
                    title = stringResource(R.string.dev_network_request),
                ) {
                    if (query.isNotEmpty()) {
                        Text(stringResource(R.string.dev_network_query), style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        query.forEach { parameter -> QueryRow(parameter) }
                        Spacer(Modifier.height(8.dp))
                    }
                    Text(stringResource(R.string.dev_network_request_headers),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    HeaderList(
                        detail.requestHeaders,
                        when {
                            !detail.requestHeadersCollected && detail.requestHeadersReason != BodyReason.NONE ->
                                stringResource(if (detail.requestHeadersReason == BodyReason.NOT_ATTEMPTED)
                                    R.string.dev_network_no_headers else R.string.dev_reason_header_unavailable)
                            detail.source == NetworkSource.PAGE_SCRIPT ->
                                stringResource(R.string.dev_network_headers_page_note)
                            else -> null
                        },
                    )
                    Spacer(Modifier.height(12.dp))
                    BodyHeader(
                        title = stringResource(R.string.dev_network_request_body),
                        body = detail.requestBody,
                        showFormat = requestDocument != null,
                        formatted = requestFormatted,
                        onToggleFormat = { requestFormatted = !requestFormatted },
                    )
                    BodyContent(detail.requestBody, requestJson && requestFormatted, requestRows, requestExpanded)
                }
            }
            item {
                SectionCard(
                    title = stringResource(R.string.dev_network_response),
                ) {
                    Text(stringResource(R.string.dev_network_response_headers),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    HeaderList(
                        detail.responseHeaders,
                        when {
                            !detail.responseHeadersCollected && detail.responseHeadersReason != BodyReason.NONE ->
                                stringResource(if (detail.responseHeadersReason == BodyReason.NOT_ATTEMPTED)
                                    R.string.dev_network_no_headers else R.string.dev_reason_header_unavailable)
                            detail.source == NetworkSource.PAGE_SCRIPT ->
                                stringResource(R.string.dev_network_headers_page_note)
                            else -> null
                        },
                    )
                    Spacer(Modifier.height(12.dp))
                    BodyHeader(
                        title = stringResource(R.string.dev_network_response_body),
                        body = detail.responseBody,
                        showFormat = responseDocument != null,
                        formatted = responseFormatted,
                        onToggleFormat = { responseFormatted = !responseFormatted },
                    )
                    BodyContent(detail.responseBody, responseJson && responseFormatted, responseRows, responseExpanded)
                }
            }

        }
    }
}

@Composable
private fun QueryRow(parameter: QueryParameter) {
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        SelectableText(buildString {
            append(parameter.name).append(": ")
            append(when {
                parameter.value == null -> stringResource(R.string.dev_query_no_equals)
                parameter.value.isEmpty() -> stringResource(R.string.dev_query_empty_value)
                else -> parameter.value
            })
        }, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        if (parameter.encodedDiffers) SelectableText(
            stringResource(R.string.dev_query_encoded, parameter.raw),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun BodyHeader(
    title: String,
    body: BodyPreview,
    showFormat: Boolean,
    formatted: Boolean,
    onToggleFormat: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (showFormat) JsonToggle(formatted, onToggleFormat)
        if (body.text.isNotEmpty()) CopyButton(body.text, stringResource(R.string.dev_copy_captured))
        BodyStateLine(body)
        val resources = com.purebrowser.ui.shell.localizedResources()
        if (body.contentType.isNotBlank() || body.bytes > 0) {
            Text(
                buildString {
                    if (body.contentType.isNotBlank()) append(body.contentType)
                    if (body.bytes > 0) {
                        if (isNotEmpty()) append(" · ")
                        append(formatBytes(body.bytes))
                    }
                    if (body.text.isNotEmpty()) {
                        if (isNotEmpty()) append(" · ")
                        append(resources.getQuantityString(R.plurals.dev_body_chars, body.text.length, body.text.length))
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun highlightable(contentType: String): Boolean {
    val type = contentType.substringBefore(';').trim().lowercase()
    return type.contains("html") || type.contains("css") || type.contains("javascript") ||
        type.contains("ecmascript") || type.endsWith("xml") || type.contains("svg")
}

private fun isJson(body: BodyPreview): Boolean {
    val type = body.contentType.substringBefore(';').trim().lowercase()
    if (type.contains("json") || type.contains("graphql")) return true
    val text = body.text.trimStart()
    return text.startsWith("{") || text.startsWith("[")
}

@Composable
private fun rememberJsonDocument(text: String): JsonDocument? = key(text) {
    val document by produceState<JsonDocument?>(null, text) {
        value = withContext(Dispatchers.Default) { JsonDocument.parse(text) }
    }
    document
}

@Composable
private fun rememberExpanded(document: JsonDocument?) = remember(document) {
    val map = mutableStateMapOf<String, Boolean>()
    document?.initialExpanded()?.forEach { map[it] = true }
    map
}

@Composable
private fun rememberJsonRows(document: JsonDocument?, expanded: Map<String, Boolean>): List<JsonRow> {
    val expandedSet by remember(expanded) { derivedStateOf { expanded.filterValues { it }.keys.toSet() } }
    return key(document) {
        val rows by produceState(emptyList<JsonRow>(), expandedSet) {
            value = withContext(Dispatchers.Default) { document?.rows(expandedSet).orEmpty() }
        }
        rows
    }
}

@Composable
private fun BodyContent(
    body: BodyPreview,
    formattedJson: Boolean,
    jsonRows: List<JsonRow>,
    expanded: MutableMap<String, Boolean>,
) {
    if (body.text.isEmpty()) return
    if (formattedJson && jsonRows.isNotEmpty()) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp).padding(top = 8.dp)) {
            items(jsonRows, key = { it.path }) { row ->
                JsonRowView(row) { path -> expanded[path] = !(expanded[path] ?: false) }
            }
        }
    } else PagedSelectableText(body.text,
        Modifier.fillMaxWidth().heightIn(max = 420.dp).padding(top = 8.dp),
        highlight = highlightable(body.contentType))
}

internal fun shouldShowNetworkCaptureProgress(detail: NetworkRequestDetail): Boolean =
    !detail.completed && detail.source == NetworkSource.PAGE_SCRIPT

internal fun networkDetailStatusText(detail: NetworkRequestDetail, entry: NetworkRequestLog?, resources: android.content.res.Resources): String =
    when {
        detail.blocked -> resources.getString(R.string.ui_blocked)
        detail.statusCode != null -> buildString {
            append(detail.statusCode)
            if (detail.statusText.isNotBlank()) append(' ').append(detail.statusText)
        }
        detail.cancelled -> resources.getString(R.string.dev_network_cancelled)
        detail.failed -> resources.getString(R.string.dev_network_failed)
        detail.errorCode != null -> resources.getString(R.string.ui_error, detail.errorCode)
        else -> resources.getString(R.string.dev_network_status_unknown)
    }

internal fun failureText(detail: NetworkRequestDetail, entry: NetworkRequestLog?, resources: android.content.res.Resources): String? {
    if (detail.blocked) return resources.getString(R.string.filter_block_match)
    detail.failure?.takeIf { it.isNotBlank() }?.let { return it }
    if (detail.failed || detail.cancelled) {
        detail.failureReason.labelOrNull?.let { return resources.getString(it) }
    }
    entry?.errorDescription?.takeIf { it.isNotBlank() }?.let { return it }
    return null
}

private fun nativeEntry(detail: NetworkRequestDetail): NetworkRequestLog =
    NetworkRequestLog(
        id = detail.id,
        method = detail.method,
        methodKnown = detail.methodKnown,
        url = detail.url,
        resourceType = detail.resourceType,
        statusCode = detail.statusCode,
        failed = detail.failed,
        cancelled = detail.cancelled,
        blocked = detail.blocked,
        isForMainFrame = detail.isForMainFrame,
    )
