package com.purebrowser.ui.devtools

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.purebrowser.R
import com.purebrowser.core.NetworkRequestLog
import com.purebrowser.core.ResourceType
import com.purebrowser.filter.FilterController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun FilterExplanation(request: NetworkRequestLog, filter: FilterController) {
    var result by remember(request.id) { mutableStateOf<FilterController.Explanation?>(null) }
    // The engine reports rules it had to refuse; without that, a rule the cap dropped would be
    // shown as one that should have blocked, which reads as the opposite of what happened.
    val refused by filter.refusedCount.collectAsState()
    var busy by remember(request.id) { mutableStateOf(true) }
    LaunchedEffect(request.id) {
        result = withContext(Dispatchers.Default) { runCatching {
            filter.explain(request.url, request.documentUrl,
                ResourceType.entries.getOrElse(request.resourceType) { ResourceType.OTHER })
        }.getOrNull() }
        busy = false
    }
    Column(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.filter_explain_current), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (refused > 0) Text(stringResource(R.string.filter_explain_truncated),
            color = androidx.compose.material3.MaterialTheme.colorScheme.error)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        else {
            val explanation = result
            val hit = explanation?.exception ?: explanation?.blocking
            Text(stringResource(if (explanation == null) R.string.filter_explain_failed
                else if (explanation.exception != null) R.string.filter_exception_match
                else if (hit != null) R.string.filter_block_match else R.string.filter_no_match))
            hit?.let { (source, rule) -> SelectableText(source); SelectableText(rule) }
        }
    }
}
