package com.purebrowser.ui.shell

import com.purebrowser.ui.components.BrowserDropdownMenuItem
import com.purebrowser.ui.components.BrowserPrimaryButton
import com.purebrowser.ui.components.BrowserSecondaryButton
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.search.SearchEngine
import com.purebrowser.ui.components.BrowserGroupCard
import com.purebrowser.ui.components.BrowserGroupDivider
import com.purebrowser.ui.components.BrowserListItem
import com.purebrowser.ui.settings.SettingsItem
import com.purebrowser.ui.settings.SettingsToggle
import com.purebrowser.ui.settings.TelemetryDetailsDialog

/** Quick setup followed by optional password protection; settings write through their usual owners. */
@Composable
fun WelcomeDialog(
    isDefaultBrowser: Boolean,
    searchEngine: SearchEngine,
    searchEngines: List<SearchEngine>,
    bottomAddressBar: Boolean,
    onSearchEngine: (SearchEngine) -> Unit,
    onBottomAddressBar: (Boolean) -> Unit,
    onImportSettings: () -> Unit,
    onSetDefaultBrowser: () -> Unit,
    onDismiss: () -> Unit,
    passwords: com.purebrowser.password.PasswordAccess,
    crashAndStatsEnabled: Boolean = true,
    onCrashAndStatsChange: (Boolean) -> Unit = {},
) {
    var createMaster by remember { mutableStateOf(false) }
    val vault by passwords.store.state.collectAsState()
    LaunchedEffect(passwords.generation) { createMaster = false }
    var engineMenu by remember { mutableStateOf(false) }
    var showTelemetryDetails by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val resources = localizedResources()
    BrowserFullscreenSheet(onDismissRequest = onDismiss) {
        val dismiss = browserSheetDismiss()
        Column(Modifier.fillMaxSize().sheetInsetsPadding()) {
            BrowserSheetHeader(stringResource(R.string.welcome_title))
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(stringResource(R.string.welcome_features), style = MaterialTheme.typography.bodyMedium)
                BrowserGroupCard(title = stringResource(R.string.welcome_quick_setup)) {
                    BrowserListItem(
                        title = stringResource(R.string.ui_search_engine),
                        onClick = { engineMenu = true },
                        trailing = {
                            Box {
                                Row(
                                    Modifier.widthIn(max = 160.dp),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(searchEngine.displayName(resources), Modifier.weight(1f, fill = false),
                                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Icon(painterResource(R.drawable.ic_ui_arrow_down), null, Modifier.size(18.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                BrowserDropdownMenu(expanded = engineMenu, onDismissRequest = { engineMenu = false }) {
                                    searchEngines.forEach { engine ->
                                        val current = engine == searchEngine
                                        BrowserDropdownMenuItem(text = { Text(engine.displayName(resources)) },
                                            modifier = Modifier.semantics { selected = current; role = Role.RadioButton },
                                            trailingIcon = if (current) {
                                                { Icon(painterResource(R.drawable.ic_ui_check), null, Modifier.size(18.dp)) }
                                            } else null,
                                            onClick = { onSearchEngine(engine); engineMenu = false })
                                    }
                                }
                            }
                        },
                    )
                    BrowserGroupDivider()
                    SettingsToggle(
                        title = stringResource(R.string.bottom_address_bar), checked = bottomAddressBar,
                        onChange = onBottomAddressBar,
                    )
                    BrowserGroupDivider()
                    SettingsToggle(
                        title = stringResource(R.string.telemetry_toggle_title),
                        checked = crashAndStatsEnabled,
                        onChange = onCrashAndStatsChange,
                    )
                    BrowserGroupDivider()
                    SettingsItem(
                        title = stringResource(R.string.telemetry_details_title),
                        subtitle = "",
                        onClick = { showTelemetryDetails = true },
                    )
                    BrowserGroupDivider()
                    BrowserListItem(
                        title = stringResource(R.string.welcome_set_default),
                        onClick = onSetDefaultBrowser,
                        modifier = Modifier.semantics {
                            stateDescription = resources.getString(if (isDefaultBrowser)
                                R.string.ui_set_as_default else R.string.ui_not_set_as_default)
                        },
                        trailing = if (isDefaultBrowser) ({
                            Icon(painterResource(R.drawable.ic_ui_check), null)
                        }) else null,
                    )
                    BrowserGroupDivider()
                    SettingsItem(
                        title = stringResource(R.string.welcome_import_settings), subtitle = "", onClick = onImportSettings,
                    )
                }
            }
            Row(Modifier.fillMaxWidth().padding(16.dp).height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                BrowserSecondaryButton(onClick = dismiss, shape = CircleShape,
                    modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.onboarding_skip_all))
                }
                BrowserPrimaryButton(onClick = { if (vault.protected) dismiss() else createMaster = true }, enabled = vault.ready,
                    shape = CircleShape, modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = 48.dp)) {
                    Text(stringResource(if (vault.protected) R.string.welcome_start else R.string.welcome_next))
                }
            }
        }
        if (showTelemetryDetails) TelemetryDetailsDialog { showTelemetryDetails = false }
        if (createMaster) com.purebrowser.ui.password.SecretDialog(stringResource(R.string.password_create_master), true,
            message = stringResource(R.string.welcome_password_intro),
            confirmLabel = R.string.welcome_create_and_start, dismissLabel = R.string.onboarding_skip,
            onDismiss = { createMaster = false; dismiss() }, onSubmit = { password ->
                passwords.store.initialize()
                passwords.store.protect(password)
                createMaster = false
                dismiss()
            })
    }
}
