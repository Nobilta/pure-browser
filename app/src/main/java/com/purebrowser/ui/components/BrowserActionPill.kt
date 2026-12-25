package com.purebrowser.ui.components

import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Filled controls reserve primaryContainer for an enabled, persistent selection. */
@Composable
fun BrowserActionPill(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    iconRes: Int? = null,
    active: Boolean = false,
    isToggle: Boolean = false,
    enabled: Boolean = true,
    selected: Boolean? = null,
    description: String? = null,
    destructive: Boolean = false,
) {
    val highlighted = enabled && (selected ?: (isToggle && active))
    val colors = MaterialTheme.colorScheme
    val containerColor = if (highlighted) colors.primaryContainer else colors.surfaceContainerHigh
    val labelColor = when {
        !enabled -> colors.onSurface.copy(alpha = 0.38f)
        destructive -> colors.error
        highlighted -> colors.onPrimaryContainer
        else -> colors.onSurface
    }
    val iconTint = if (destructive) labelColor else colors.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f)
    val interaction = if (!enabled) {
        Modifier.semantics(mergeDescendants = true) {
            disabled()
            role = if (selected != null) Role.RadioButton else if (isToggle) Role.Switch else Role.Button
            if (selected != null) this.selected = selected
            else if (isToggle) toggleableState = ToggleableState(active)
        }
    } else if (selected != null) {
        Modifier.selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
    } else if (isToggle) {
        Modifier.toggleable(
            value = active,
            enabled = enabled,
            role = Role.Switch,
            onValueChange = { onClick() },
        )
    } else {
        Modifier.clickable(
            enabled = enabled,
            role = Role.Button,
            onClick = onClick,
        )
    }

    Box(
        modifier = modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .browserFocusRing(CircleShape, enabled)
            .clip(CircleShape)
            .background(containerColor, CircleShape)
            .then(interaction),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        ) {
            if (highlighted) Icon(painterResource(com.purebrowser.R.drawable.ic_ui_check), null, Modifier.size(18.dp), tint = labelColor)
            if (iconRes != null) {
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = iconTint,
                )
            }
            Text(
                text = text,
                modifier = if (description == null) Modifier else Modifier.clearAndSetSemantics { contentDescription = description },
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Medium,
                color = labelColor,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}
