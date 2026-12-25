package com.purebrowser.ui.translate

import com.purebrowser.ui.components.BrowserTextButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.ui.shell.BrowserAlertDialog

@Composable
fun TranslationResultDialog(
    original: String,
    translated: String?,
    busy: Boolean,
    error: String?,
    onCopy: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var expanded by rememberSaveable(original) { mutableStateOf(false) }
    var clipped by remember(original) { mutableStateOf(false) }
    BrowserAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.translate_result_title)) },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else if (error != null) {
                    Text(stringResource(R.string.translate_error, error), color = MaterialTheme.colorScheme.error)
                } else if (translated != null) {
                    Text(translated, style = MaterialTheme.typography.bodyLarge)
                }
                Text(stringResource(R.string.translate_original), style = MaterialTheme.typography.labelMedium)
                Text(original, style = MaterialTheme.typography.bodyMedium,
                    maxLines = if (expanded) Int.MAX_VALUE else 5, overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    onTextLayout = { if (!expanded) clipped = it.hasVisualOverflow })
                if (expanded || clipped) BrowserTextButton(onClick = { expanded = !expanded }) {
                    Text(stringResource(if (expanded) R.string.translate_collapse_original else R.string.translate_expand_original))
                }
            }
        },
        confirmButton = {
            if (!busy && translated != null) {
                BrowserTextButton(onClick = { onCopy(translated) }) { Text(stringResource(R.string.translate_copy)) }
            }
        },
        dismissButton = {
            BrowserTextButton(onClick = onDismiss) {
                Text(stringResource(if (busy) R.string.action_cancel else R.string.translate_close))
            }
        },
    )
}
