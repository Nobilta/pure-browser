package com.purebrowser.ui.translate

import com.purebrowser.ui.components.BrowserDropdownMenuItem
import com.purebrowser.ui.components.browserFocusRing
import com.purebrowser.ui.components.browserCombinedClickable

import com.purebrowser.ui.components.BrowserIconButton
import com.purebrowser.ui.components.BrowserPrimaryButton
import com.purebrowser.ui.components.BrowserSecondaryButton
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import com.purebrowser.R
import com.purebrowser.translate.TRANSLATION_SOURCES
import com.purebrowser.translate.TRANSLATION_TARGETS
import com.purebrowser.translate.TranslationPageMode
import com.purebrowser.translate.TranslationProvider
import com.purebrowser.translate.TranslationSettings
import com.purebrowser.ui.components.BrowserTextField
import com.purebrowser.ui.components.BrowserActionPill
import com.purebrowser.ui.shell.BrowserBottomSheet
import com.purebrowser.ui.shell.BrowserDropdownMenu
import com.purebrowser.ui.shell.BrowserFullscreenSheet
import com.purebrowser.ui.shell.BrowserSheetHeader
import com.purebrowser.ui.shell.sheetInsetsPadding

/** The page sheet is intentionally simple; credentials are edited only in Settings. */
enum class TranslationSheetMode { PAGE, SETTINGS }

private val PAGE_PROVIDERS = listOf(TranslationProvider.MYMEMORY, TranslationProvider.GOOGLE)

@Composable
fun TranslationSheet(
    mode: TranslationSheetMode,
    settings: TranslationSettings,
    busy: Boolean,
    progress: Int,
    pageTranslated: Boolean,
    pageActive: Boolean,
    error: String?,
    onSettingsChange: (TranslationSettings) -> Unit,
    onTranslatePage: () -> Boolean,
    onRestorePage: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onTranslated: () -> Unit,
    canResume: Boolean = false,
    onResumeTranslation: () -> Boolean = { false },
    keyStorageError: Boolean = false,
    settingsReady: Boolean = true,
    onClearUnreadableKeys: () -> Unit = {},
) {
    val fullscreen = mode == TranslationSheetMode.SETTINGS
    val showAdvanced = fullscreen
    val providerOptions = if (showAdvanced) TranslationProvider.entries else PAGE_PROVIDERS
    val content: @Composable ColumnScope.() -> Unit = {
        if (mode == TranslationSheetMode.PAGE) com.purebrowser.ui.shell.FirstUseHint(
            key = "translation_seen", text = stringResource(R.string.first_use_translation),
        )
        if (settingsReady) {
            TranslationFields(
                mode = mode,
                settings = settings,
                providerOptions = providerOptions,
                busy = busy,
                progress = progress,
                error = error,
                keyStorageError = fullscreen && keyStorageError,
                editable = fullscreen || !pageActive,
                onSettingsChange = onSettingsChange,
                onClearUnreadableKeys = onClearUnreadableKeys,
            )
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(stringResource(R.string.translate_loading_settings), style = MaterialTheme.typography.bodySmall)
        }
    }

    // A page tool is a bottom sheet over the page. The same UI opened from Settings is a
    // full-screen settings page: replacing the Settings surface with a translucent page sheet
    // exposed the webpage underneath it. Keeping this route opaque also makes Back return to a
    // solid Settings page instead of leaving the window in panel mode.
    if (fullscreen) {
        BrowserFullscreenSheet(onDismissRequest = onDismiss) {
            Column(Modifier.fillMaxSize().sheetInsetsPadding()) {
                BrowserSheetHeader(stringResource(R.string.translate_settings_title), onBack = com.purebrowser.ui.shell.browserSheetDismiss(),
                    titleStyle = MaterialTheme.typography.headlineSmall)
                Column(
                    Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    content = content,
                )
            }
        }
    } else {
        BrowserBottomSheet(onDismissRequest = onDismiss) {
            Column(Modifier.fillMaxWidth()) {
                BrowserSheetHeader(
                    stringResource(R.string.translate_title),
                    onBack = com.purebrowser.ui.shell.browserSheetDismiss(),
                )
                Column(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .heightIn(max = 560.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    content = content,
                )
                TranslationActions(
                    settings = settings,
                    settingsReady = settingsReady,
                    busy = busy,
                    pageTranslated = pageTranslated,
                    canResume = canResume,
                    onTranslatePage = onTranslatePage,
                    onResumeTranslation = onResumeTranslation,
                    onTranslated = onTranslated,
                    onRestorePage = onRestorePage,
                    onCancel = onCancel,
                )
            }
        }
    }
}

@Composable
private fun ColumnScope.TranslationFields(
    mode: TranslationSheetMode,
    settings: TranslationSettings,
    providerOptions: List<TranslationProvider>,
    busy: Boolean,
    progress: Int,
    error: String?,
    keyStorageError: Boolean,
    editable: Boolean,
    onSettingsChange: (TranslationSettings) -> Unit,
    onClearUnreadableKeys: () -> Unit,
) {
    var providerMenu by remember { mutableStateOf(false) }
    var targetMenu by remember { mutableStateOf(false) }
    var sourceMenu by remember { mutableStateOf(false) }
    var showKey by remember(settings.provider) { mutableStateOf(false) }
    val targetLabel = TRANSLATION_TARGETS.firstOrNull { it.code == settings.targetLanguage }?.label
        ?: settings.targetLanguage
    val sourceLabel = if (settings.sourceLanguage == "auto") stringResource(R.string.translate_auto)
    else TRANSLATION_SOURCES.firstOrNull { it.code == settings.sourceLanguage }?.label ?: settings.sourceLanguage
    val advanced = mode == TranslationSheetMode.SETTINGS

    if (!editable) Text(
        stringResource(R.string.translate_restore_to_change),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    if (!advanced && settings.provider !in PAGE_PROVIDERS && !settings.configured) {
        Text(
            stringResource(R.string.translate_other_providers),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    Text(
        stringResource(R.string.translate_display_mode),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        BrowserActionPill(
            text = stringResource(R.string.translate_mode_replace),
            selected = settings.pageMode == TranslationPageMode.REPLACE,
            enabled = editable,
            onClick = { onSettingsChange(settings.copy(pageMode = TranslationPageMode.REPLACE)) },
            modifier = Modifier.weight(1f).fillMaxHeight(),
        )
        BrowserActionPill(
            text = stringResource(R.string.translate_mode_compare),
            selected = settings.pageMode == TranslationPageMode.COMPARE,
            enabled = editable,
            onClick = { onSettingsChange(settings.copy(pageMode = TranslationPageMode.COMPARE)) },
            modifier = Modifier.weight(1f).fillMaxHeight(),
        )
    }

    TranslationChoice(
        label = stringResource(R.string.translate_provider),
        value = providerLabel(settings.provider),
        selectedKey = settings.provider,
        enabled = editable,
        expanded = providerMenu,
        onExpandedChange = { providerMenu = it },
        options = providerOptions.map { it to providerLabel(it) },
        onSelect = {
            onSettingsChange(settings.copy(provider = it))
            providerMenu = false
        },
    )
    TranslationChoice(
        label = stringResource(R.string.translate_target),
        value = targetLabel,
        selectedKey = settings.targetLanguage,
        enabled = editable,
        expanded = targetMenu,
        onExpandedChange = { targetMenu = it },
        options = TRANSLATION_TARGETS.map { it.code to it.label },
        onSelect = {
            onSettingsChange(settings.copy(targetLanguage = it))
            targetMenu = false
        },
    )
    TranslationChoice(
        label = stringResource(R.string.translate_source),
        value = sourceLabel,
        selectedKey = settings.sourceLanguage,
        enabled = editable,
        expanded = sourceMenu,
        onExpandedChange = { sourceMenu = it },
        options = TRANSLATION_SOURCES.map { it.code to if (it.code == "auto") stringResource(R.string.translate_auto) else it.label },
        onSelect = {
            onSettingsChange(settings.copy(sourceLanguage = it))
            sourceMenu = false
        },
    )

    if (advanced) {
        when (settings.provider) {
            TranslationProvider.MYMEMORY, TranslationProvider.GOOGLE -> Unit
            TranslationProvider.AZURE -> {
                SecretField(
                    value = settings.azureKey,
                    label = stringResource(R.string.translate_api_key),
                    show = showKey,
                    onShowChange = { showKey = it },
                    onValueChange = { onSettingsChange(settings.copy(azureKey = it.take(512))) },
                )
                BrowserTextField(
                    value = settings.azureRegion,
                    onValueChange = { onSettingsChange(settings.copy(azureRegion = it.take(64))) },
                    label = stringResource(R.string.translate_region),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            TranslationProvider.DEEPL -> SecretField(
                value = settings.deeplKey,
                label = stringResource(R.string.translate_api_key),
                show = showKey,
                onShowChange = { showKey = it },
                onValueChange = { onSettingsChange(settings.copy(deeplKey = it.take(512))) },
            )
            TranslationProvider.LIBRETRANSLATE -> {
                BrowserTextField(
                    value = settings.libreEndpoint,
                    onValueChange = { onSettingsChange(settings.copy(libreEndpoint = it.take(2048))) },
                    label = stringResource(R.string.translate_endpoint),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                SecretField(
                    value = settings.libreKey,
                    label = stringResource(R.string.translate_api_key),
                    show = showKey,
                    onShowChange = { showKey = it },
                    onValueChange = { onSettingsChange(settings.copy(libreKey = it.take(512))) },
                )
            }
        }
    }

    if (busy) {
        LinearProgressIndicator(progress = { progress.coerceIn(0, 100) / 100f }, modifier = Modifier.fillMaxWidth())
        Text(stringResource(R.string.translate_busy, progress.coerceIn(0, 100)))
    }
    if (keyStorageError) {
        Text(
            stringResource(R.string.translate_key_storage_error),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
        )
        BrowserSecondaryButton(onClick = onClearUnreadableKeys) {
            Text(stringResource(R.string.translate_clear_unreadable_keys))
        }
    }
    error?.let {
        Text(
            stringResource(R.string.translate_error, it),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
        )
    }

}

@Composable
private fun TranslationActions(
    settings: TranslationSettings,
    settingsReady: Boolean,
    busy: Boolean,
    pageTranslated: Boolean,
    canResume: Boolean,
    onTranslatePage: () -> Boolean,
    onResumeTranslation: () -> Boolean,
    onTranslated: () -> Unit,
    onRestorePage: () -> Unit,
    onCancel: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!busy) {
            if (!pageTranslated) BrowserPrimaryButton(
                onClick = { if (onTranslatePage()) onTranslated() },
                enabled = settingsReady && settings.configured,
                shape = CircleShape,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text(stringResource(R.string.translate_page)) }
            else {
                if (canResume) {
                    BrowserPrimaryButton(
                        onClick = { if (onResumeTranslation()) onTranslated() },
                        enabled = settingsReady,
                        shape = CircleShape,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text(stringResource(R.string.translate_resume)) }
                }
                BrowserActionPill(
                    text = stringResource(R.string.translate_restore),
                    onClick = onRestorePage,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        if (busy) {
            BrowserSecondaryButton(onClick = onCancel, modifier = Modifier.align(Alignment.Start)) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    }
}

@Composable
private fun SecretField(
    value: String,
    label: String,
    show: Boolean,
    onShowChange: (Boolean) -> Unit,
    onValueChange: (String) -> Unit,
) {
    BrowserTextField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        singleLine = true,
        visualTransformation = if (show) androidx.compose.ui.text.input.VisualTransformation.None
        else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            BrowserIconButton(onClick = { onShowChange(!show) }, insetFocus = true) {
                Icon(
                    painterResource(if (show) R.drawable.ic_ui_eye_off else R.drawable.ic_ui_eye),
                    contentDescription = stringResource(
                        if (show) R.string.translate_hide_key else R.string.translate_show_key,
                    ),
                    modifier = Modifier.size(20.dp),
                )
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun <T> TranslationChoice(
    label: String,
    value: String,
    selectedKey: T,
    enabled: Boolean,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    options: List<Pair<T, String>>,
    onSelect: (T) -> Unit,
) {
    Box(Modifier.fillMaxWidth()) {
        Surface(
            modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp).browserFocusRing(MaterialTheme.shapes.medium, enabled = enabled),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth()
                    .browserCombinedClickable(enabled = enabled) { onExpandedChange(true) }
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
                    Text(
                        label,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f),
                    )
                    Text(
                        value,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f),
                    )
                }
                Icon(
                    painterResource(R.drawable.ic_ui_arrow_down),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f),
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        BrowserDropdownMenu(expanded = expanded && enabled, onDismissRequest = { onExpandedChange(false) }, modifier = Modifier.selectableGroup()) {
            options.forEach { (key, text) ->
                BrowserDropdownMenuItem(text = { Text(text) }, onClick = { onSelect(key) },
                    modifier = Modifier.semantics { selected = key == selectedKey; role = Role.RadioButton },
                    leadingIcon = { RadioButton(selected = key == selectedKey, onClick = null) })
            }
        }
    }
}

private fun providerLabel(provider: TranslationProvider): String = when (provider) {
    TranslationProvider.MYMEMORY -> "MyMemory"
    TranslationProvider.GOOGLE -> "Google"
    TranslationProvider.AZURE -> "Azure Translator"
    TranslationProvider.DEEPL -> "DeepL"
    TranslationProvider.LIBRETRANSLATE -> "LibreTranslate"
}
