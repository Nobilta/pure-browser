package com.purebrowser.ui.components

import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Persistent page state may be highlighted independently of the control's click behavior. */
@Composable
fun BrowserTileCard(
    iconRes: Int,
    title: String,
    active: Boolean,
    isToggle: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String = "",
    enabled: Boolean = true,
    highlightActive: Boolean = isToggle,
) {
    val colors = MaterialTheme.colorScheme
    val highlighted = active && highlightActive && enabled
    val containerColor = if (highlighted) colors.primaryContainer else colors.surfaceContainerHigh
    val titleColor = colors.onSurface.copy(alpha = if (enabled) 1f else 0.38f)
    val subtitleColor = colors.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f)
    val iconTint = if (enabled) subtitleColor else titleColor
    val interaction = if (!enabled) {
        Modifier.semantics(mergeDescendants = true) {
            disabled()
            role = if (isToggle) Role.Switch else Role.Button
            if (isToggle) toggleableState = ToggleableState(active)
        }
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
    val shape = MaterialTheme.shapes.medium

    Box(
        modifier = modifier
            .heightIn(min = 56.dp)
            .browserFocusRing(shape, enabled)
            .clip(shape)
            .background(containerColor, shape)
            .then(interaction),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = iconTint,
            )
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Medium,
                    color = titleColor,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotEmpty()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = subtitleColor,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

        }
    }
}
