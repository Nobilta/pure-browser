package com.purebrowser.ui.settings

import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.animateBounds
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LookaheadScope
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.search.SearchEngine
import com.purebrowser.search.SearchEngineKind
import com.purebrowser.ui.components.BrowserIconButton
import com.purebrowser.ui.components.BrowserTextButton
import com.purebrowser.ui.components.BrowserTextField
import com.purebrowser.ui.shell.BrowserAlertDialog
import com.purebrowser.ui.shell.BrowserMotion
import com.purebrowser.ui.shell.localizedResources

@Composable
internal fun SearchEngineSettings(
    current: SearchEngine,
    available: List<SearchEngine>,
    onChange: (SearchEngine) -> Unit,
    onAddCustom: (String, String, String?) -> Boolean,
    onRemoveCustom: (SearchEngine) -> Unit,
    currentImage: SearchEngine,
    availableImages: List<SearchEngine>,
    onImageChange: (SearchEngine) -> Unit,
    onAddCustomImage: (String, String) -> Boolean,
    onRemoveCustomImage: (SearchEngine) -> Unit,
    onBack: () -> Unit,
) {
    var adding by rememberSaveable { mutableStateOf<SearchEngineKind?>(null) }
    SettingsPage(title = stringResource(R.string.ui_search_engine), onBack = onBack) {
        SearchEngineGroup(stringResource(R.string.search_engine_web), current, available,
            onChange, onRemoveCustom, { adding = SearchEngineKind.WEB })
        SearchEngineGroup(stringResource(R.string.context_search_image), currentImage, availableImages,
            onImageChange, onRemoveCustomImage, { adding = SearchEngineKind.IMAGE })
    }
    adding?.let { kind ->
        CustomSearchEngineDialog(
            kind = kind,
            onConfirm = { name, template, suggestTemplate ->
                val saved = if (kind == SearchEngineKind.IMAGE) onAddCustomImage(name, template)
                    else onAddCustom(name, template, suggestTemplate)
                if (saved) adding = null
            },
            onDismiss = { adding = null },
        )
    }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun SearchEngineGroup(
    title: String,
    current: SearchEngine,
    available: List<SearchEngine>,
    onChange: (SearchEngine) -> Unit,
    onRemove: (SearchEngine) -> Unit,
    onAdd: () -> Unit,
) {
    val resources = localizedResources()
    SettingsGroupCard(title = title, modifier = Modifier.highlightSetting(title)) {
        LookaheadScope {
            Column(Modifier.selectableGroup()) {
                available.forEachIndexed { index, engine ->
                    key(engine.id) {
                        Column(Modifier.animateBounds(this@LookaheadScope, boundsTransform = { _, _ -> BrowserMotion.chromeSpatial() })) {
                            if (index > 0) SettingsDivider()
                            SettingsRadioItem(
                                title = engine.displayName(resources), selected = engine.id == current.id,
                                trailing = if (engine.isCustom) {
                                    {
                                        BrowserIconButton(onClick = { onRemove(engine) }) {
                                            Icon(
                                                painterResource(R.drawable.ic_ui_delete),
                                                contentDescription = stringResource(R.string.search_engine_delete),
                                                tint = MaterialTheme.colorScheme.error,
                                            )
                                        }
                                    }
                                } else null,
                            ) { onChange(engine) }
                        }
                    }
                }
            }
        }
        SettingsDivider()
        SettingsItem(stringResource(R.string.search_engine_add_custom), "", onAdd)
    }
}

@Composable
private fun CustomSearchEngineDialog(
    kind: SearchEngineKind,
    onConfirm: (name: String, template: String, suggestTemplate: String?) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable(kind) { mutableStateOf("") }
    var template by rememberSaveable(kind) { mutableStateOf("") }
    var suggestTemplate by rememberSaveable(kind) { mutableStateOf("") }
    val canSave = name.trim().isNotEmpty() && template.trim().isNotEmpty()
    fun dismissEditor() {
        name = ""
        template = ""
        suggestTemplate = ""
        onDismiss()
    }

    BrowserAlertDialog(
        onDismissRequest = ::dismissEditor,
        title = { Text(stringResource(if (kind == SearchEngineKind.IMAGE)
            R.string.image_search_engine_add else R.string.search_engine_add)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                BrowserTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = stringResource(R.string.search_engine_name),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth(),
                )
                BrowserTextField(
                    value = template,
                    onValueChange = { template = it },
                    label = stringResource(R.string.search_engine_url),
                    placeholder = stringResource(if (kind == SearchEngineKind.IMAGE)
                        R.string.image_search_engine_url_hint else R.string.search_engine_url_hint),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = if (kind == SearchEngineKind.IMAGE) ImeAction.Done else ImeAction.Next,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (kind == SearchEngineKind.WEB) BrowserTextField(
                    value = suggestTemplate,
                    onValueChange = { suggestTemplate = it },
                    label = stringResource(R.string.search_engine_suggest_url),
                    placeholder = stringResource(R.string.search_engine_suggest_url_hint),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Done,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            BrowserTextButton(
                onClick = { onConfirm(name.trim(), template.trim(), suggestTemplate.trim().ifEmpty { null }) },
                enabled = canSave,
            ) { Text(stringResource(R.string.bookmark_save)) }
        },
        dismissButton = {
            BrowserTextButton(onClick = ::dismissEditor) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}
