package com.purebrowser.ui.devtools

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription

import com.purebrowser.ui.components.BrowserDropdownMenuItem
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.ui.components.BrowserActionPill
import com.purebrowser.ui.components.BrowserSecondaryButton
import com.purebrowser.ui.components.BrowserTextButton
import com.purebrowser.core.NetworkCategory
import com.purebrowser.core.NetworkLogQuery
import com.purebrowser.core.NetworkOutcome
import com.purebrowser.core.NetworkRequestLog
import com.purebrowser.devtools.DevToolsSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.purebrowser.ui.shell.BrowserDropdownMenu
import com.purebrowser.ui.shell.localizedResources

@Composable
internal fun NetworkLogTab(
    entries: List<NetworkRequestLog>,
    onClear: () -> Unit,
    explanation: @Composable (NetworkRequestLog) -> Unit,
    session: DevToolsSession?,
    header: @Composable () -> Unit = {},
) {
    val resources = localizedResources()
    var query by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf(NetworkCategory.ALL) }
    var outcome by rememberSaveable { mutableStateOf(NetworkOutcome.ALL) }
    var selectedId by rememberSaveable { mutableStateOf<Long?>(null) }
    var appliedQuery by remember { mutableStateOf(query) }
    var statusMenu by remember { mutableStateOf(false) }
    var filtered by remember { mutableStateOf<List<NetworkRequestLog>>(emptyList()) }
    var counts by remember { mutableStateOf<Map<NetworkCategory, Int>>(emptyMap()) }
    val listState = rememberLazyListState()
    var previousFilter by rememberSaveable { mutableStateOf<String?>(null) }
    val labels = remember(resources.configuration) { NetworkCategory.entries.associateWith { resources.getString(it.label) } }
    val outcomes = remember(resources.configuration) { NetworkOutcome.entries.associateWith { resources.getString(it.label) } }
    LaunchedEffect(query) { delay(150); appliedQuery = query }
    LaunchedEffect(entries, appliedQuery, category, outcome, resources.configuration) {
        val result = withContext(Dispatchers.Default) {
            val search = NetworkLogQuery(appliedQuery)
            val matching = entries.asReversed().filter { request ->
                val status = if (request.blocked) outcomes.getValue(NetworkOutcome.BLOCKED)
                    else if (NetworkOutcome.FAILED.matches(request)) outcomes.getValue(NetworkOutcome.FAILED) else ""
                outcome.matches(request) && search.matches(request, labels.getValue(NetworkCategory.of(request)), status)
            }
            val totals = matching.groupingBy(NetworkCategory::of).eachCount() + (NetworkCategory.ALL to matching.size)
            matching.filter { category == NetworkCategory.ALL || NetworkCategory.of(it) == category } to totals
        }
        filtered = result.first
        counts = result.second
    }
    LaunchedEffect(appliedQuery, category, outcome) {
        val filter = "$category/$outcome/$appliedQuery"
        if (previousFilter != null && previousFilter != filter) listState.scrollToItem(0)
        previousFilter = filter
    }
    val detail = selectedId.takeIf { session != null }
    androidx.activity.compose.BackHandler(enabled = detail != null) { selectedId = null }
    DevToolsPageTransition(detail) { open ->
        if (open != null && session != null) {
            NetworkDetailScreen(
                session = session,
                requestId = open,
                onBack = { selectedId = null },
                explanation = explanation,
            )
            return@DevToolsPageTransition
        }
        DevToolsPage(controls = {
            header()
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    DevToolsSearchField(query, stringResource(R.string.dev_network_search)) { query = it }
                }
                BrowserTextButton(onClick = { selectedId = null; onClear() }, enabled = entries.isNotEmpty(), destructive = true) { Text(stringResource(R.string.ui_clear)) }
            }
            LazyRow(Modifier.selectableGroup(), contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(NetworkCategory.entries, key = { it.name }) { item ->
                    BrowserActionPill("${labels.getValue(item)} ${counts[item] ?: 0}", { category = item }, selected = category == item)
                }
            }
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(Modifier.fillMaxWidth()) {
                    BrowserSecondaryButton({ statusMenu = true },
                        modifier = Modifier.fillMaxWidth().semantics { stateDescription = resources.getString(R.string.dev_network_status) }) {
                        Text(outcomes.getValue(outcome), Modifier.weight(1f))
                        Spacer(Modifier.width(8.dp))
                        Icon(painterResource(R.drawable.ic_ui_arrow_down), null, Modifier.size(20.dp))
                    }
                    BrowserDropdownMenu(statusMenu, { statusMenu = false }, Modifier.selectableGroup()) {
                        NetworkOutcome.entries.forEach { item ->
                            BrowserDropdownMenuItem(text = { Text(outcomes.getValue(item)) }, onClick = { outcome = item; statusMenu = false },
                                modifier = Modifier.semantics { selected = outcome == item; role = Role.RadioButton },
                                leadingIcon = { RadioButton(selected = outcome == item, onClick = null) })
                        }
                    }
                }
            }
        }) {
            if (filtered.isEmpty()) Box(Modifier.weight(1f).fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(stringResource(if (entries.isEmpty()) R.string.ui_no_requests_yet_open_or_refresh_a_page else R.string.library_no_results),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState,
                contentPadding = PaddingValues(bottom = 16.dp)) {
                items(filtered, key = { it.id }, contentType = { "request" }) { request ->
                    NetworkRequestItem(request) { selectedId = request.id }
                }
            }
        }
    }
}
