package com.purebrowser.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.network.SecureDnsProvider
import com.purebrowser.network.SecureDnsSettings
import com.purebrowser.network.SecureDnsScope
import com.purebrowser.network.secureDnsDomains
import com.purebrowser.network.bootstrapAddresses
import com.purebrowser.network.measureSecureDns
import com.purebrowser.network.secureDnsUrl
import com.purebrowser.ui.components.BrowserTextButton
import com.purebrowser.ui.components.BrowserTextField
import com.purebrowser.ui.shell.BrowserAlertDialog
import com.purebrowser.ui.shell.BrowserSheetHeader
import kotlinx.coroutines.launch

@Composable
internal fun secureDnsLabel(provider: SecureDnsProvider): String = when (provider) {
    SecureDnsProvider.ALIYUN -> stringResource(R.string.secure_dns_aliyun)
    SecureDnsProvider.CUSTOM -> stringResource(R.string.secure_dns_custom)
    else -> provider.title
}

@Composable
internal fun secureDnsScopeLabel(scope: SecureDnsScope): String = stringResource(when (scope) {
    SecureDnsScope.ALL -> R.string.secure_dns_scope_all
    SecureDnsScope.INCLUDE -> R.string.secure_dns_scope_include
    SecureDnsScope.EXCLUDE -> R.string.secure_dns_scope_exclude
})

@Composable
internal fun SecureDnsScopePicker(settings: SecureDnsSettings, onChange: (SecureDnsSettings) -> Unit, onBack: () -> Unit, editDomains: Boolean = false) {
    var editing by rememberSaveable { mutableStateOf(editDomains) }
    val hint = when (settings.scope) {
        SecureDnsScope.ALL -> null
        SecureDnsScope.INCLUDE -> stringResource(R.string.secure_dns_scope_include_hint)
        SecureDnsScope.EXCLUDE -> stringResource(R.string.secure_dns_scope_exclude_hint)
    }
    Column(Modifier.fillMaxWidth()) {
        BrowserSheetHeader(stringResource(R.string.secure_dns_scope), onBack = onBack)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            SettingsGroupCard {
                Column(Modifier.selectableGroup()) {
                    SecureDnsScope.entries.forEachIndexed { index, value ->
                        if (index > 0) SettingsDivider()
                        val selected = settings.scope == value
                        SettingsRadioItem(secureDnsScopeLabel(value),
                            subtitle = if (selected) hint.orEmpty() else "", selected = selected) {
                            onChange(settings.copy(scope = value))
                        }
                    }
                }
            }
            if (settings.scope != SecureDnsScope.ALL) SettingsGroupCard {
                val count = settings.domains.lineSequence().count { it.isNotEmpty() }
                SettingsItem(stringResource(R.string.secure_dns_domains),
                    androidx.compose.ui.res.pluralStringResource(R.plurals.secure_dns_domains_count, count, count),
                    { editing = true }, valueAtEnd = true)
            }
        }
    }
    if (editing) {
        var domains by rememberSaveable { mutableStateOf(settings.domains) }
        val normalized = remember(domains) { secureDnsDomains(domains) }
        BrowserAlertDialog(onDismissRequest = { editing = false }, scrollableContent = true,
            modifier = Modifier.imePadding(),
            properties = androidx.compose.ui.window.DialogProperties(decorFitsSystemWindows = false),
            title = { Text(stringResource(R.string.secure_dns_domains)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    BrowserTextField(domains, stringResource(R.string.secure_dns_domains), { domains = it },
                        Modifier.fillMaxWidth(), singleLine = false,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        errorMessage = if (normalized == null) stringResource(R.string.secure_dns_invalid_domains) else null)
                    Text(stringResource(R.string.secure_dns_domains_hint), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { BrowserTextButton(enabled = normalized != null, onClick = {
                onChange(settings.copy(domains = normalized!!)); editing = false
            }) { Text(stringResource(R.string.bookmark_save)) } },
            dismissButton = { BrowserTextButton(onClick = { editing = false }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}

@Composable
internal fun SecureDnsPicker(settings: SecureDnsSettings, onChange: (SecureDnsSettings) -> Unit, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var editing by rememberSaveable { mutableStateOf(false) }
    val results = remember(settings.customUrl, settings.customBootstrap) { mutableStateMapOf<SecureDnsProvider, Long>() }
    var testing by remember { mutableStateOf(false) }
    val customValid = secureDnsUrl(settings.customUrl) != null && bootstrapAddresses(settings.customBootstrap) != null
    Column(Modifier.fillMaxWidth()) {
        BrowserSheetHeader(stringResource(R.string.secure_dns_provider), onBack = onBack)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(top = 4.dp, bottom = 24.dp)) {
            com.purebrowser.ui.components.BrowserSecondaryButton(enabled = !testing, onClick = {
                testing = true
                results.clear()
                scope.launch {
                    try {
                        kotlinx.coroutines.coroutineScope {
                            SecureDnsProvider.entries.filter { it != SecureDnsProvider.CUSTOM || customValid }.forEach { provider ->
                                launch {
                                    results[provider] = try { measureSecureDns(settings.copy(provider = provider)) }
                                        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                                        catch (_: Exception) { -1L }
                                }
                            }
                        }
                    } finally { testing = false }
                }
            }, modifier = Modifier.padding(horizontal = 16.dp)) {
                Text(stringResource(if (testing) R.string.secure_dns_testing else R.string.secure_dns_test))
            }
            SettingsGroupCard {
                Column(Modifier.selectableGroup()) {
                    SecureDnsProvider.entries.forEachIndexed { index, provider ->
                        if (index > 0) SettingsDivider()
                        val value = results[provider]
                        val status = when {
                            value == -1L -> stringResource(R.string.secure_dns_unreachable)
                            value != null -> stringResource(R.string.secure_dns_latency, value)
                            testing && (provider != SecureDnsProvider.CUSTOM || customValid) -> stringResource(R.string.secure_dns_testing)
                            provider == SecureDnsProvider.CUSTOM && !customValid -> stringResource(R.string.secure_dns_not_configured)
                            else -> ""
                        }
                        val endpoint = if (provider == SecureDnsProvider.CUSTOM) settings.customUrl.trim() else provider.endpoint
                        val description = listOf(endpoint, status).filter { it.isNotEmpty() }.joinToString("\n")
                        SettingsRadioItem(secureDnsLabel(provider), subtitle = description,
                            selected = settings.provider == provider,
                            trailing = if (provider == SecureDnsProvider.CUSTOM && customValid) ({
                                com.purebrowser.ui.components.BrowserSecondaryButton(onClick = { editing = true }) { Text(stringResource(R.string.dev_edit)) }
                            }) else null,
                        ) {
                            if (provider == SecureDnsProvider.CUSTOM && !customValid) editing = true
                            else { onChange(settings.copy(provider = provider)); onBack() }
                        }
                    }
                }
            }
        }
    }
    if (editing) CustomDnsDialog(settings, onDismiss = { editing = false }) { updated ->
        onChange(updated); editing = false; onBack()
    }
}

@Composable
private fun CustomDnsDialog(settings: SecureDnsSettings, onDismiss: () -> Unit, onSave: (SecureDnsSettings) -> Unit) {
    var url by rememberSaveable { mutableStateOf(settings.customUrl) }
    var bootstrap by rememberSaveable { mutableStateOf(settings.customBootstrap) }
    val validUrl = secureDnsUrl(url) != null
    val validBootstrap = bootstrapAddresses(bootstrap) != null
    BrowserAlertDialog(onDismissRequest = onDismiss, scrollableContent = true,
        modifier = Modifier.imePadding(),
        properties = androidx.compose.ui.window.DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.secure_dns_custom)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                BrowserTextField(url, stringResource(R.string.secure_dns_url), { url = it }, Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    errorMessage = if (url.isNotBlank() && !validUrl) stringResource(R.string.secure_dns_invalid_url) else null)
                BrowserTextField(bootstrap, stringResource(R.string.secure_dns_bootstrap), { bootstrap = it }, Modifier.fillMaxWidth(),
                    errorMessage = if (!validBootstrap) stringResource(R.string.secure_dns_invalid_bootstrap) else null)
                Text(stringResource(R.string.secure_dns_custom_hint), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            BrowserTextButton(enabled = validUrl && validBootstrap, onClick = {
                onSave(settings.copy(provider = SecureDnsProvider.CUSTOM, customUrl = url.trim(), customBootstrap = bootstrap.trim()))
            }) { Text(stringResource(R.string.bookmark_save)) }
        },
        dismissButton = { BrowserTextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
