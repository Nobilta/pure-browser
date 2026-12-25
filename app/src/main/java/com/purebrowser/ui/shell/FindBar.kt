package com.purebrowser.ui.shell

import com.purebrowser.ui.components.BrowserIconButton
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.purebrowser.ui.components.BrowserGroupDivider
import com.purebrowser.R

@Composable
fun FindBar(
    query: String,
    onQueryChange: (String) -> Unit,
    matchCount: Int,
    currentMatch: Int,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onClose: () -> Unit,
) {
    val textResources = localizedResources()
    val focusRequester = remember { FocusRequester() }
    val searchLabel = textResources.getString(R.string.ui_find_in_page)

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    Column {
        BrowserGroupDivider(inset = 0.dp)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stacked = maxWidth < 320.dp || (maxWidth < 412.dp && LocalDensity.current.fontScale > 1.3f)
            val status: @Composable () -> Unit = {
                if (query.isNotEmpty()) {
                    Text(
                        text = if (matchCount > 0) "$currentMatch/$matchCount" else textResources.getString(R.string.ui_find_no_results),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.End,
                        modifier = Modifier.widthIn(min = 48.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                    com.purebrowser.ui.components.BrowserTextField(
                        value = query,
                        onValueChange = onQueryChange,
                        label = null,
                        placeholder = searchLabel,
                        accessibilityLabel = searchLabel,
                        modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { onNext() }),
                    )
                    if (stacked) status()
                }
                if (!stacked) status()

                // Previous button
                BrowserIconButton(
                    onClick = onPrevious,
                    enabled = matchCount > 0,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_ui_arrow_up),
                        contentDescription = textResources.getString(R.string.ui_previous),
                        modifier = Modifier.size(20.dp),
                    )
                }

                // Next button
                BrowserIconButton(
                    onClick = onNext,
                    enabled = matchCount > 0,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_ui_arrow_down),
                        contentDescription = textResources.getString(R.string.ui_next),
                        modifier = Modifier.size(20.dp),
                    )
                }

                // Close button
                BrowserIconButton(
                    onClick = onClose,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_ui_close),
                        contentDescription = textResources.getString(R.string.ui_close),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}
