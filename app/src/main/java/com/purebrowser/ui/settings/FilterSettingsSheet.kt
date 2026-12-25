package com.purebrowser.ui.settings

import androidx.compose.animation.animateContentSize
import com.purebrowser.ui.components.browserRowToggleable
import com.purebrowser.ui.components.BrowserIconButton
import com.purebrowser.ui.components.BrowserTextButton
import com.purebrowser.ui.shell.BrowserMotion
import com.purebrowser.ui.components.BrowserSwitch
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import com.purebrowser.ui.components.BrowserTextField
import com.purebrowser.ui.components.BrowserActionPill
import com.purebrowser.ui.components.BrowserGroupCard
import com.purebrowser.ui.components.BrowserGroupDivider
import com.purebrowser.R
import com.purebrowser.ui.shell.LocalSnackbarHostState
import com.purebrowser.filter.FilterController
import com.purebrowser.filter.FilterSubscriptions
import com.purebrowser.filter.UserRuleGroupKind
import com.purebrowser.filter.UserRuleGrouping
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import com.purebrowser.ui.shell.BrowserFullscreenSheet
import com.purebrowser.ui.shell.sheetInsetsPadding
import com.purebrowser.ui.shell.browserSheetDismiss
import com.purebrowser.ui.shell.BrowserSheetHeader
import com.purebrowser.ui.shell.localizedResources
import com.purebrowser.ui.shell.userItemMotion

@Composable
fun FilterSettingsSheet(controller: FilterSubscriptions, filterController: FilterController, onDismiss: () -> Unit) {
    androidx.compose.runtime.LaunchedEffect(controller) { controller.initialize() }
    val res = localizedResources()
    val lists by controller.subscriptions.collectAsState()
    val (builtIns, customLists) = remember(lists) { lists.partition { it.builtIn } }
    val rules by controller.userRules.collectAsState()
    val groupedRules = remember(rules) { UserRuleGrouping.group(rules) }
    // Site cards opened past the first VISIBLE_RULE_LIMIT rules, keyed by group so that deleting
    // rules never collapses a card the user already opened.
    var expandedRuleGroups by remember { mutableStateOf(emptySet<String>()) }
    val refusedCount by filterController.refusedCount.collectAsState()
    val enabled by filterController.enabled.collectAsState()
    val busy by controller.busy.collectAsState()
    val updating by controller.updating.collectAsState()
    val autoUpdate by controller.autoUpdate.collectAsState()
    val error by controller.lastError.collectAsState()
    var adding by rememberSaveable { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<FilterSubscriptions.Subscription?>(null) }
    val scope = rememberCoroutineScope()
    val snackbarHostState = LocalSnackbarHostState.current
    val dateFormat = remember(res.configuration.locales.toLanguageTags()) {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, res.configuration.locales[0])
    }
    BrowserFullscreenSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxSize().sheetInsetsPadding()) {
            BrowserSheetHeader(res.getString(R.string.ui_ad_filter_settings), onBack = browserSheetDismiss(),
                titleStyle = MaterialTheme.typography.headlineSmall)
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
                item(key = "global") {
                    BrowserGroupCard(modifier = Modifier.padding(vertical = 6.dp)) {
                        SettingsToggle(title = res.getString(R.string.ui_ad_filtering), checked = enabled,
                            onChange = filterController::setEnabled)
                        if (enabled && refusedCount > 0) Text(res.getString(R.string.filter_refused_count, refusedCount),
                            Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                        SettingsDivider()
                        SettingsToggle(title = res.getString(R.string.filter_auto_update), checked = autoUpdate,
                            onChange = controller::setAutoUpdate)
                        SettingsDivider()
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.End) {
                            BrowserActionPill(
                                text = res.getString(if (busy) R.string.ui_working else R.string.filter_update_action),
                                iconRes = R.drawable.ic_ui_refresh,
                                onClick = { scope.launch { controller.update() } },
                                enabled = enabled && !busy && lists.any { it.enabled },
                            )
                        }
                        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        error?.let { Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
                    }
                }
                item(key = "subscriptions-heading") {
                    FlowRow(Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(res.getString(R.string.filter_subscriptions), style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.align(Alignment.CenterVertically).padding(end = 8.dp).semantics { heading() })
                        BrowserActionPill(res.getString(R.string.filter_add_action), onClick = { adding = true },
                            iconRes = R.drawable.ic_ui_add, enabled = !busy)
                    }
                }
                if (builtIns.isNotEmpty()) item(key = "built-in-subscriptions") {
                    BrowserGroupCard {
                        builtIns.forEachIndexed { index, list ->
                            if (index > 0) SettingsDivider()
                            SubscriptionRow(list, dateFormat, list.id in updating) { value ->
                                scope.launch { controller.setEnabled(list.id, value) }
                            }
                        }
                    }
                }
                if (customLists.isNotEmpty()) item(key = "custom-subscriptions-heading") {
                    Text(res.getString(R.string.filter_custom_subscriptions), style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(top = 16.dp, bottom = 4.dp).semantics { heading() })
                }
                items(customLists, key = { "subscription:${it.id}" }) { list ->
                    var details by rememberSaveable(list.id) { mutableStateOf(false) }
                    BrowserGroupCard(modifier = userItemMotion().padding(vertical = 4.dp)) {
                        SubscriptionRow(list, dateFormat, list.id in updating) { value ->
                            scope.launch { controller.setEnabled(list.id, value) }
                        }
                        if (details) Text(list.url, Modifier.padding(horizontal = 16.dp),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            BrowserActionPill(
                                text = res.getString(if (details) R.string.filter_hide_details else R.string.filter_details),
                                onClick = { details = !details },
                            )
                            BrowserActionPill(
                                text = res.getString(R.string.filter_update),
                                onClick = { scope.launch { controller.update(list.id) } }, enabled = enabled && !busy,
                            )
                            BrowserActionPill(
                                text = res.getString(R.string.cd_delete), onClick = { deleting = list },
                                enabled = !busy, destructive = true,
                            )
                        }
                    }
                }
                item {
                    Column(Modifier.padding(top = 16.dp, bottom = 4.dp)) {
                        Text(res.getString(R.string.filter_user_rules), style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.semantics { heading() })
                    }
                }
                if (groupedRules.isEmpty()) item {
                    BrowserGroupCard(modifier = Modifier.padding(vertical = 4.dp)) {
                        Text(res.getString(R.string.filter_user_rules_empty),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp))
                    }
                }
                // These are the rules the user added by hand, grouped by the site they affect.
                // Each site card remains a stable lazy item while its content animates to the new height.
                groupedRules.forEach { group ->
                    item(key = "rule-group:${group.key}") {
                        BrowserGroupCard(modifier = userItemMotion().padding(vertical = 4.dp)) {
                            Column(Modifier.animateContentSize(BrowserMotion.contentCross())) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        when (group.kind) {
                                            UserRuleGroupKind.ALL_SITES -> stringResource(R.string.filter_rule_group_all_sites)
                                            UserRuleGroupKind.UNKNOWN -> stringResource(R.string.filter_rule_group_unknown)
                                            UserRuleGroupKind.SITE -> group.site.orEmpty()
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        stringResource(R.string.filter_rule_group_count, group.rules.size),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(start = 12.dp),
                                    )
                                }
                                val visibleRules = if (group.key in expandedRuleGroups) group.rules
                                    else group.rules.take(VISIBLE_RULE_LIMIT)
                                visibleRules.forEachIndexed { index, rule ->
                                    if (index > 0) BrowserGroupDivider()
                                    UserRuleRow(rule, Modifier) {
                                        scope.launch {
                                            if (!controller.removeUserRule(rule)) {
                                                val message = res.getString(R.string.filter_user_rule_failed)
                                                snackbarHostState?.showSnackbar(message)
                                            }
                                        }
                                    }
                                }
                                if (visibleRules.size < group.rules.size) {
                                    BrowserGroupDivider()
                                    BrowserTextButton(
                                        onClick = { expandedRuleGroups = expandedRuleGroups + group.key },
                                        modifier = Modifier.padding(start = 16.dp),
                                    ) {
                                        Text(stringResource(R.string.filter_rule_group_show_all, group.rules.size))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (adding) {
        var attempted by rememberSaveable { mutableStateOf(false) }
        var name by rememberSaveable { mutableStateOf("") }
        var url by rememberSaveable { mutableStateOf("") }
        val nameError = if (attempted && name.trim().length > FilterSubscriptions.MAX_NAME_LENGTH)
            res.getString(R.string.filter_name_too_long, FilterSubscriptions.MAX_NAME_LENGTH) else null
        val urlError = if (attempted && !com.purebrowser.core.TextDownloader.isHttpUrl(url.trim()))
            res.getString(R.string.home_shortcut_invalid_url) else null
        var submitFailed by remember { mutableStateOf(false) }
        com.purebrowser.ui.shell.BrowserAlertDialog(onDismissRequest = { if (!busy) adding = false },
            title = { Text(res.getString(R.string.ui_add_filter_list)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 4.dp)) {
                    BrowserTextField(name, res.getString(R.string.search_engine_name), { name = it },
                        enabled = !busy, errorMessage = nameError, modifier = Modifier.fillMaxWidth())
                    BrowserTextField(url, res.getString(R.string.bookmark_edit_url), { url = it },
                        enabled = !busy, errorMessage = urlError, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                    if (submitFailed && nameError == null && urlError == null) error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                BrowserTextButton(enabled = !busy && name.isNotBlank() && url.isNotBlank(), onClick = {
                    attempted = true
                    submitFailed = false
                    if (name.trim().length <= FilterSubscriptions.MAX_NAME_LENGTH &&
                        com.purebrowser.core.TextDownloader.isHttpUrl(url.trim())) scope.launch {
                        if (controller.add(name, url)) adding = false else submitFailed = true
                    }
                }) { Text(res.getString(if (busy) R.string.ui_working else R.string.ui_add)) }
            },
            dismissButton = { BrowserTextButton(onClick = { adding = false }, enabled = !busy) { Text(res.getString(R.string.action_cancel)) } })
    }
    deleting?.let { list ->
        com.purebrowser.ui.shell.BrowserConfirmDialog(destructive = true,
            title = res.getString(R.string.cd_delete),
            message = list.name,
            confirmText = res.getString(R.string.cd_delete),
            dismissText = res.getString(R.string.action_cancel),
            onConfirm = {
                scope.launch { controller.remove(list.id) }
                deleting = null
            },
            onDismiss = { deleting = null },
        )
    }
}

@Composable
private fun SubscriptionRow(list: FilterSubscriptions.Subscription, dateFormat: DateFormat, updating: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp)
        .browserRowToggleable(list.enabled, role = Role.Switch, onValueChange = onChange)
        .padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(list.name, style = MaterialTheme.typography.bodyMedium)
            FilterSubscriptions.BUILT_INS.firstOrNull { list.builtIn && it.id == list.id }
                ?.summaryRes?.takeIf { it != 0 }?.let {
                    Text(stringResource(it), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            val snapshot = when {
                updating -> stringResource(R.string.filter_updating)
                list.file == null -> stringResource(R.string.filter_pending_download)
                list.updatedAt == 0L -> stringResource(R.string.filter_saved_snapshot)
                else -> stringResource(R.string.filter_updated_at, dateFormat.format(Date(list.updatedAt)))
            }
            Text(snapshot, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            list.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        }
        Spacer(Modifier.width(8.dp))
        BrowserSwitch(checked = list.enabled, onCheckedChange = null)
    }
}

@Composable
private fun UserRuleRow(rule: String, modifier: Modifier, onRemove: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 8.dp, end = 0.dp, top = 2.dp, bottom = 2.dp),
    ) {
        Text(
            rule,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier.weight(1f),
        )
        // A refused write must say so: the row disappearing without the preference change
        // landing looks identical to the rule never having existed.
        BrowserIconButton(onClick = onRemove) {
            Icon(
                painterResource(R.drawable.ic_ui_delete),
                stringResource(R.string.filter_user_rule_remove),
                Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/** Rules of one site card composed before the card offers to reveal the rest. */
private const val VISIBLE_RULE_LIMIT = 50
