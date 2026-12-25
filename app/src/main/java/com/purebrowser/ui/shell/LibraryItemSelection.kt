package com.purebrowser.ui.shell

import com.purebrowser.ui.components.browserCombinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import com.purebrowser.ui.components.browserFocusRing
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** One accessible selection target for the whole row; its checkbox is only a visual indicator. */
@Composable
fun Modifier.libraryItemSelection(
    selecting: Boolean,
    selected: Boolean,
    selectionLabel: String,
    enabled: Boolean = true,
    onOpen: () -> Unit,
    onToggleSelection: () -> Unit,
): Modifier = this
    .browserFocusRing(MaterialTheme.shapes.small, enabled, inset = true)
    .then(if (selecting) Modifier.semantics { toggleableState = ToggleableState(selected) } else Modifier)
    .browserCombinedClickable(
        role = if (selecting) Role.Checkbox else Role.Button,
        enabled = enabled,
        onClick = { if (selecting) onToggleSelection() else onOpen() },
        onLongClick = onToggleSelection,
        onLongClickLabel = selectionLabel,
    )

/** The row-end slot keeps one size in both modes, so entering selection cannot resize the row. */
@Composable
internal fun LibraryItemTrailingSlot(
    selecting: Boolean,
    selected: Boolean,
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
    enabled: Boolean = true,
    action: @Composable () -> Unit = {},
) {
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        if (selecting) Checkbox(checked = selected, enabled = enabled, onCheckedChange = null)
        else action()
    }
}
