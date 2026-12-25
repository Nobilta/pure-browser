package com.purebrowser.ui.shell

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.purebrowser.R
import com.purebrowser.reader.ReaderSpeechController
import com.purebrowser.reader.SpeechVoice
import com.purebrowser.ui.components.BrowserActionPill
import com.purebrowser.ui.components.BrowserGroupCard
import com.purebrowser.ui.components.BrowserGroupDivider
import com.purebrowser.ui.components.browserFocusRing
import com.purebrowser.ui.components.BrowserListItem
import com.purebrowser.ui.settings.SettingsRadioItem
import java.util.Locale

@Composable
internal fun ReaderSpeechSheet(controller: ReaderSpeechController, onSystemSettings: () -> Unit,
    onInstallVoices: () -> Unit, onDismiss: () -> Unit) {
    val state by controller.state.collectAsState()
    var picker by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var onlineVoice by remember { mutableStateOf<SpeechVoice?>(null) }
    val displayLocale = LocalConfiguration.current.locales[0]
    val numberedVoice = stringResource(R.string.speech_numbered_voice)
    // Assign names before filtering, so search does not renumber an engine's voices.
    val voiceLabels = remember(state.voices, displayLocale, numberedVoice) {
        state.voices.groupBy { it.locale.toLanguageTag() }.values.flatMap { group ->
            group.sortedBy { it.name }.mapIndexed { index, voice ->
                val language = voice.locale.getDisplayName(displayLocale)
                voice.name to if (group.size == 1) language
                    else "$language · ${String.format(displayLocale, numberedVoice, index + 1)}"
            }
        }.toMap()
    }
    val voices = remember(state.voices, voiceLabels, query, state.language) {
        state.voices.filter { query.isBlank() ||
            (voiceLabels.getValue(it.name) + it.locale.toLanguageTag() + it.name).contains(query, ignoreCase = true) }
            .sortedBy { it.locale.language != Locale.forLanguageTag(state.language).language }
    }
    val voiceGroups = remember(voices) { voices.groupBy { it.locale.toLanguageTag() }.toList() }
    val controlsScroll = rememberLazyListState()
    BrowserBottomSheet(onDismissRequest = onDismiss) {
        val dismiss = browserSheetDismiss()
        val exiting = LocalSheetExiting.current
        LaunchedEffect(state.documentId, exiting) {
            if (state.documentId == null && !exiting) dismiss()
        }
        androidx.activity.compose.BackHandler(enabled = picker.isNotEmpty()) { picker = "" }
        BrowserPageTransition(picker, modifier = Modifier.weight(1f, fill = false), forward = { it.isNotEmpty() }) { page ->
            Column(Modifier.fillMaxWidth()) {
                BrowserSheetHeader(stringResource(when (page) {
                    "engine" -> R.string.speech_engine
                    "voice" -> R.string.speech_voice
                    else -> R.string.speech_title
                }), onBack = if (page.isNotEmpty()) { { picker = "" } } else browserSheetDismiss())
                val listState = if (page.isEmpty()) controlsScroll else rememberLazyListState()
                LazyColumn(Modifier.weight(1f, fill = false).then(if (page.isNotEmpty()) Modifier.selectableGroup() else Modifier),
                    state = listState, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    when (page) {
                        "engine" -> {
                            item {
                                BrowserGroupCard {
                                    SettingsRadioItem(stringResource(R.string.speech_system_engine),
                                        selected = controller.usesSystemEngine, onClick = { controller.selectEngine(""); picker = "" })
                                    state.engines.forEach { engine ->
                                        BrowserGroupDivider()
                                        SettingsRadioItem(engine.label, selected = !controller.usesSystemEngine && state.engine == engine.name,
                                            onClick = { controller.selectEngine(engine.name); picker = "" })
                                    }
                                }
                            }
                            item { BrowserActionPill(stringResource(R.string.speech_system_settings), onSystemSettings) }
                        }
                        "voice" -> {
                            item { LibrarySearchField(query, stringResource(R.string.speech_find_voice), { query = it }) }
                            if (query.isBlank()) item { BrowserGroupCard {
                                SettingsRadioItem(stringResource(R.string.speech_auto_voice), selected = state.automaticVoice,
                                    onClick = { controller.selectAutomaticVoice(); picker = "" })
                            } }
                            if (query.isNotBlank() && voices.isEmpty()) item {
                                Text(stringResource(R.string.library_no_results), style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 16.dp))
                            }
                            items(voiceGroups, key = { it.first }) { (_, group) ->
                                BrowserGroupCard {
                                    group.forEachIndexed { index, voice ->
                                        if (index > 0) BrowserGroupDivider()
                                        SettingsRadioItem(voiceLabels.getValue(voice.name),
                                            subtitle = stringResource(if (voice.network) R.string.speech_online else R.string.speech_offline),
                                            selected = !state.automaticVoice && state.voice?.name == voice.name,
                                            onClick = {
                                                if (voice.network) onlineVoice = voice
                                                else { controller.selectVoice(voice.name); picker = "" }
                                            })
                                    }
                                }
                            }
                            if (query.isBlank()) item { BrowserActionPill(stringResource(R.string.speech_install_voices), onInstallVoices) }
                        }
                        else -> {
                            if (state.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                            if (state.documentId != null) {
                                item {
                                    Text(state.title, style = MaterialTheme.typography.titleMedium, maxLines = 2,
                                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                    Text(stringResource(R.string.speech_paragraph, state.paragraph + 1, state.paragraphCount),
                                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(vertical = 8.dp))
                                    Text(state.preview, style = MaterialTheme.typography.bodyMedium, maxLines = 4,
                                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                }
                                item {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        BrowserActionPill(stringResource(R.string.speech_previous), { controller.skip(-1) }, enabled = controller.canSkipPrevious)
                                        BrowserActionPill(stringResource(if (state.playing) R.string.speech_pause else R.string.speech_play),
                                            { controller.setPlaying(!state.playing) }, enabled = !state.loading && state.voice != null)
                                        BrowserActionPill(stringResource(R.string.speech_next), { controller.skip(1) }, enabled = controller.canSkipNext)
                                        BrowserActionPill(stringResource(R.string.speech_stop), controller::clear)
                                    }
                                }
                                state.error?.let { error -> item { Text(stringResource(error), color = MaterialTheme.colorScheme.error) } }
                                if (!state.loading && state.error == null && state.voice == null) item {
                                    Text(stringResource(if (state.language.isBlank()) R.string.speech_choose_language else R.string.speech_no_offline_voice),
                                        style = MaterialTheme.typography.bodyMedium)
                                }
                                if (state.completed) item { Text(stringResource(R.string.speech_completed)) }
                                item {
                                    BrowserGroupCard {
                                        BrowserListItem(title = stringResource(R.string.speech_engine),
                                            subtitle = state.engines.firstOrNull { it.name == state.engine }?.label ?: stringResource(R.string.speech_system_engine),
                                            onClick = { picker = "engine" })
                                        BrowserGroupDivider()
                                        BrowserListItem(title = stringResource(R.string.speech_voice),
                                            subtitle = state.voice?.let { voiceLabels.getValue(it.name) + " · " + stringResource(if (it.network) R.string.speech_online else R.string.speech_offline) }
                                                ?: stringResource(R.string.speech_auto_voice),
                                            enabled = !state.loading && state.error != R.string.speech_engine_unavailable,
                                            onClick = { query = ""; picker = "voice" })
                                        BrowserGroupDivider()
                                        SpeechRateControl(state.rate, controller::setRate)
                                    }
                                }
                                if (!state.loading && (state.error != null || state.voice == null)) item {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (state.error != R.string.speech_engine_unavailable) {
                                            BrowserActionPill(stringResource(R.string.speech_install_voices), onInstallVoices, enabled = !state.loading)
                                        }
                                        BrowserActionPill(stringResource(R.string.speech_system_settings), onSystemSettings)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    onlineVoice?.let { voice ->
        BrowserConfirmDialog(title = stringResource(R.string.speech_online),
            message = stringResource(R.string.speech_online_confirm), confirmText = stringResource(R.string.speech_use_online_voice),
            dismissText = stringResource(R.string.action_cancel),
            onConfirm = { controller.selectVoice(voice.name); onlineVoice = null; picker = "" },
            onDismiss = { onlineVoice = null })
    }
}

@Composable
private fun SpeechRateControl(rate: Float, onChange: (Float) -> Unit) {
    var draft by remember { mutableStateOf<Float?>(null) }
    val shown = draft ?: rate
    val label = stringResource(R.string.speech_rate_title)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(stringResource(R.string.speech_rate, java.text.DecimalFormat("0.##").format(shown)),
            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
        Slider(value = shown, onValueChange = { draft = it },
            onValueChangeFinished = { draft?.let(onChange); draft = null },
            valueRange = .5f..2f,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .browserFocusRing(androidx.compose.foundation.shape.CircleShape)
                .semantics { contentDescription = label })
    }
}
