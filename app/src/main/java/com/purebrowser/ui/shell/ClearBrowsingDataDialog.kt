package com.purebrowser.ui.shell

import com.purebrowser.ui.components.browserRowSelectable
import com.purebrowser.ui.components.browserRowToggleable
import com.purebrowser.ui.components.BrowserGroupDivider
import com.purebrowser.ui.components.BrowserTextButton
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.purebrowser.App
import com.purebrowser.R
import com.purebrowser.privacy.*
import com.purebrowser.ui.settings.SettingsToggle

/** Current Profile capability shown by the global clear dialog. */
enum class ClearProfileCapability { NORMAL, ISOLATED_PRIVATE, SHARED_FALLBACK }

internal fun resolveClearProfileCapability(
    sharedPrivateStorage: Boolean,
    isIncognito: Boolean,
    hasRealIsolation: Boolean,
): ClearProfileCapability = when {
    sharedPrivateStorage || (isIncognito && !hasRealIsolation) -> ClearProfileCapability.SHARED_FALLBACK
    isIncognito -> ClearProfileCapability.ISOLATED_PRIVATE
    else -> ClearProfileCapability.NORMAL
}

@Composable
fun ClearBrowsingDataDialog(sharedPrivateStorage: Boolean, modernDeletion: Boolean, busy: Boolean,
    scope: ClearDataRequest, clearOnExit: Boolean, onSettingsChange: (ClearDataRequest, Boolean) -> Unit,
    onClear: (ClearDataRequest) -> Unit, onDismiss: () -> Unit, pendingExit: Boolean = false,
    profileCapability: ClearProfileCapability? = null) {
    val appPrivacy = (LocalContext.current.applicationContext as? App)?.privacyMode
    val capability = profileCapability ?: resolveClearProfileCapability(
        sharedPrivateStorage, appPrivacy?.isIncognito ?: false, appPrivacy?.hasRealIsolation ?: false,
    )
    val types = scope.types
    fun selectTypes(selected: Set<ClearDataType>) = onSettingsChange(scope.copy(types = selected), clearOnExit && selected.isNotEmpty())
    val websiteTypes = setOf(ClearDataType.WEBSITE_DATA, ClearDataType.COOKIES)
    val websiteSelected = types.any { it in websiteTypes }
    val childIndent = 32.dp
    val optionColor = MaterialTheme.colorScheme.onSurface.copy(alpha = if (busy) 0.38f else 1f)
    BrowserAlertDialog(onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.clear_data_title)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(stringResource(when (capability) {
                ClearProfileCapability.NORMAL -> R.string.clear_scope_normal_note
                ClearProfileCapability.ISOLATED_PRIVATE -> R.string.clear_scope_private_isolated_note
                ClearProfileCapability.SHARED_FALLBACK -> R.string.clear_scope_private_shared_note
            }), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 8.dp))
            listOf(ClearDataType.WEBSITE_DATA, ClearDataType.HISTORY, ClearDataType.PERMISSIONS).forEach { value ->
                val selected = if (value == ClearDataType.WEBSITE_DATA) websiteSelected else value in types
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).browserRowToggleable(selected, !busy, Role.Checkbox) {
                    selectTypes(if (it) types + value
                        else if (value == ClearDataType.WEBSITE_DATA) types - websiteTypes else types - value)
                }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(selected, null, enabled = !busy)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(when(value) {
                        ClearDataType.WEBSITE_DATA -> R.string.clear_website_data
                        ClearDataType.COOKIES -> R.string.clear_cookies_only
                        ClearDataType.HISTORY -> R.string.clear_normal_history
                        ClearDataType.PERMISSIONS -> R.string.clear_site_permissions
                    }), color = optionColor)
                }
                if (value == ClearDataType.WEBSITE_DATA && websiteSelected) {
                    Column(Modifier.padding(start = childIndent)) {
                        Column(Modifier.selectableGroup()) {
                            websiteTypes.forEach { option ->
                                ClearScopeOption(
                                    label = stringResource(if (option == ClearDataType.WEBSITE_DATA)
                                        R.string.clear_all_website_data else R.string.clear_cookies_only),
                                    selected = option in types,
                                    enabled = !busy,
                                ) { selectTypes(types - websiteTypes + option) }
                            }
                        }
                        if (sharedPrivateStorage || capability == ClearProfileCapability.SHARED_FALLBACK)
                            Text(stringResource(R.string.clear_shared_warning), style = MaterialTheme.typography.bodySmall)
                        if (!modernDeletion && ClearDataType.WEBSITE_DATA in types) {
                            Text(stringResource(R.string.clear_legacy_warning), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (value == ClearDataType.HISTORY && selected) {
                    Column(Modifier.padding(start = childIndent).selectableGroup()) {
                        Text(stringResource(R.string.clear_history_period), style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        HistoryPeriod.entries.forEach { period ->
                            ClearScopeOption(
                                label = stringResource(when (period) {
                                    HistoryPeriod.HOUR -> R.string.clear_last_hour
                                    HistoryPeriod.DAY -> R.string.clear_last_day
                                    HistoryPeriod.ALL -> R.string.clear_all_time
                                }),
                                selected = scope.historyPeriod == period,
                                enabled = !busy,
                            ) { onSettingsChange(scope.copy(historyPeriod = period), clearOnExit) }
                        }
                    }
                }
            }
            if (!pendingExit) {
                BrowserGroupDivider(inset = 0.dp)
                SettingsToggle(title = stringResource(R.string.clear_on_exit), checked = clearOnExit,
                    enabled = !busy && types.isNotEmpty(), onChange = { onSettingsChange(scope, it) },
                    contentPadding = PaddingValues(0.dp))
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
        } },
        confirmButton = { BrowserTextButton(onClick = { onClear(scope) }, enabled = !busy && types.isNotEmpty(), destructive = true) { Text(stringResource(R.string.clear_now)) } },
        dismissButton = { BrowserTextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.ui_close)) } })
}

@Composable
private fun ClearScopeOption(label: String, selected: Boolean, enabled: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).browserRowSelectable(selected, enabled, Role.RadioButton, onSelect),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, onClick = null, enabled = enabled)
        Spacer(Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f))
    }
}
