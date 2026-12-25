package com.purebrowser.ui.shell

import com.purebrowser.ui.components.BrowserIconButton
import com.purebrowser.ui.components.BrowserPrimaryButton
import com.purebrowser.ui.components.BrowserTextButton
import com.purebrowser.ui.components.browserFocusRing
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.ui.components.BrowserActionPill
import com.purebrowser.ui.theme.BrowserColors

/**
 * What the picker is showing over the page.
 *
 * Two states rather than one nullable selection, because "up and waiting" and "an element is
 * chosen" are different things to say: the first is a prompt with nothing to write yet, and only
 * the second can be written down.
 */
sealed interface ElementPickerState {
    /** Up and waiting for the user to point at something. */
    data object Picking : ElementPickerState

    /** An element is chosen, with the text that would be written and how much of the page it covers. */
    data class Chosen(
        val selector: String,
        val matchCount: Int,
        val canParent: Boolean,
        val canChild: Boolean,
    ) : ElementPickerState
}

/**
 * The bar that runs a pick, over the page and out of its layout.
 *
 * It floats rather than taking a row: a bar that resized the page would reflow it, and the element
 * being outlined would move out from under the outline every time the bar changed height.
 *
 * The selector is shown exactly as it will be written. Two rules that hide the same thing on
 * screen can differ in how much of the page they take with them, and the match count beside it is
 * the only place that difference is visible before the rule is stored.
 */
@Composable
internal fun ElementPickerBar(
    state: ElementPickerState,
    onParent: () -> Unit,
    onChild: () -> Unit,
    onBlock: (Boolean) -> Unit,
    onCancel: () -> Unit,
    inspect: Boolean = false,
) {
    val chosen = state as? ElementPickerState.Chosen
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, BrowserColors.cardBorder),
        tonalElevation = 0.dp,
        shadowElevation = 4.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(if (inspect) R.string.dev_dom_inspect else R.string.picker_title),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                BrowserIconAction(R.drawable.ic_ui_close, stringResource(R.string.ui_close), onClick = onCancel)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                BrowserIconButton(onClick = onParent, enabled = chosen?.canParent == true) {
                    Icon(painterResource(R.drawable.ic_ui_arrow_up),
                        stringResource(R.string.picker_parent), Modifier.size(20.dp))
                }
                BrowserIconButton(onClick = onChild, enabled = chosen?.canChild == true) {
                    Icon(painterResource(R.drawable.ic_ui_arrow_down),
                        stringResource(R.string.picker_child), Modifier.size(20.dp))
                }
                if (chosen == null) {
                    Text(
                        text = stringResource(if (inspect) R.string.dev_dom_inspect_hint else R.string.picker_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f).padding(start = 4.dp),
                    )
                } else {
                    SelectorPreview(chosen.selector, Modifier.weight(1f))
                    Text(
                        text = pluralStringResource(R.plurals.picker_matches, chosen.matchCount, chosen.matchCount),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BrowserPrimaryButton(
                    onClick = { onBlock(false) },
                    enabled = chosen != null,
                    shape = CircleShape,
                    modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = 48.dp),
                ) {
                    Text(stringResource(if (inspect) R.string.dev_dom_inspect else R.string.picker_block_site))
                }
                if (!inspect) BrowserActionPill(
                    text = stringResource(R.string.picker_block_all),
                    enabled = chosen != null,
                    onClick = { onBlock(true) },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
            }
        }
    }
}

@Composable
private fun SelectorPreview(selector: String, modifier: Modifier) {
    var clipped by remember(selector) { mutableStateOf(false) }
    var showFull by remember(selector) { mutableStateOf(false) }
    val style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
    val action = if (clipped) Modifier
        .browserFocusRing(MaterialTheme.shapes.small, inset = true)
        .clickable(role = Role.Button, onClickLabel = stringResource(R.string.picker_view_full_selector)) { showFull = true }
    else Modifier
    Box(modifier.then(action).heightIn(min = 48.dp).padding(start = 4.dp), contentAlignment = Alignment.CenterStart) {
        Text(
            text = selector,
            style = style,
            color = if (clipped) BrowserColors.linkText else MaterialTheme.colorScheme.onSurface,
            textDecoration = if (clipped) TextDecoration.Underline else null,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { clipped = it.isLineEllipsized(0) },
        )
    }
    if (showFull) BrowserAlertDialog(
        onDismissRequest = { showFull = false },
        title = { Text(stringResource(R.string.picker_full_selector)) },
        text = { Text(selector, style = style) },
        scrollableContent = true,
        confirmButton = { BrowserTextButton(onClick = { showFull = false }) { Text(stringResource(R.string.ui_close)) } },
    )
}
