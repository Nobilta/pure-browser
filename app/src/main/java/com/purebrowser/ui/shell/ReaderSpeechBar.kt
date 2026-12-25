package com.purebrowser.ui.shell

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.reader.ReaderSpeechController
import com.purebrowser.ui.components.browserFocusRing

/** The same playback controls below the webpage and the independent reader. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun ReaderSpeechBar(state: ReaderSpeechController.State, onOpen: () -> Unit,
    onPlayingChange: (Boolean) -> Unit, onStop: () -> Unit) {
    val openLabel = stringResource(R.string.speech_open_controls)
    val status = stringResource(when {
        state.error != null -> state.error
        state.loading -> R.string.speech_preparing
        state.playing -> R.string.speech_playing
        state.completed -> R.string.speech_completed
        else -> R.string.speech_title
    })
    Column(Modifier.semantics { testTagsAsResourceId = true }) {
        HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).heightIn(min = 48.dp)
                    .browserFocusRing(MaterialTheme.shapes.small, inset = true)
                    .testTag("reader_speech_open")
                    .clickable(role = Role.Button, onClickLabel = openLabel, onClick = onOpen)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.Center) {
                    Text(state.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(status, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        color = if (state.error == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                }
                BrowserIconAction(if (state.playing) R.drawable.ic_ui_pause else R.drawable.ic_ui_play,
                    stringResource(if (state.playing) R.string.speech_pause else R.string.speech_play),
                    enabled = !state.loading && state.voice != null) { onPlayingChange(!state.playing) }
                BrowserIconAction(R.drawable.ic_ui_stop, stringResource(R.string.speech_stop), onClick = onStop)
            }
        }
    }
}
