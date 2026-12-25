package com.purebrowser.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * The one menu/settings row.
 *
 * Material 3's ListItem owns the height (56dp one line, 72dp two lines), content insets and text
 * styles; this wrapper only adds the browser rules around it: an optional leading icon, a
 * destructive colour, switch semantics for a whole-row toggle, and long-press. Menus and settings
 * previously had separate rows and drifted apart in height, icon size and supporting-text style.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BrowserListItem(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String = "",
    titleHighlighted: Boolean = false,
    /** Lists use two lines by default; settings and large text allow the full description. */
    subtitleMaxLines: Int = 2,
    iconRes: Int? = null,
    leading: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    destructive: Boolean = false,
    toggleState: Boolean? = null,
    selected: Boolean? = null,
    onLongClick: (() -> Unit)? = null,
    role: Role? = null,
    /** Non-null switches to the flush row used by forms that already apply their own inset. */
    contentPadding: PaddingValues? = null,
    trailing: (@Composable () -> Unit)? = null,
    /** Lets a selected row use the paired container without changing every other row. */
    containerColor: Color = Color.Transparent,
    contentColorOverride: Color? = null,
    supportingColorOverride: Color? = null,
    leadingColorOverride: Color? = null,
    shape: androidx.compose.ui.graphics.Shape = MaterialTheme.shapes.large,
) {
    val colors = MaterialTheme.colorScheme
    val contentColor = contentColorOverride ?: when {
        !enabled -> colors.onSurface.copy(alpha = 0.38f)
        destructive -> colors.error
        else -> colors.onSurface
    }
    val supportingColor = supportingColorOverride ?: when {
        !enabled -> contentColor
        destructive -> colors.error
        else -> colors.onSurfaceVariant
    }
    val interaction = remember { MutableInteractionSource() }
    val shaped = modifier.browserFocusRing(shape, enabled, inset = true).clip(shape)
        .let { if (contentPadding != null && containerColor != Color.Transparent) it.background(containerColor) else it }
    val interactive = when {
        !enabled -> shaped.semantics(mergeDescendants = true) {
            disabled()
            if (toggleState != null) {
                this.role = Role.Switch
                toggleableState = ToggleableState(toggleState)
            } else if (selected != null) {
                this.role = role ?: Role.RadioButton
                this.selected = selected
            } else {
                this.role = role ?: Role.Button
            }
        }
        selected != null -> shaped.selectable(
            selected = selected,
            enabled = true,
            role = role ?: Role.RadioButton,
            onClick = onClick,
        )
        toggleState != null -> shaped.toggleable(
            value = toggleState,
            enabled = true,
            role = Role.Switch,
            interactionSource = interaction,
            indication = ripple(),
            onValueChange = { onClick() },
        )
        onLongClick != null -> shaped.combinedClickable(
            interactionSource = interaction,
            indication = ripple(),
            role = role ?: Role.Button,
            onClick = onClick,
            onLongClick = onLongClick,
        )
        else -> shaped.clickable(
            interactionSource = interaction,
            indication = ripple(),
            enabled = true,
            role = role ?: Role.Button,
            onClick = onClick,
        )
    }
    if (contentPadding != null) {
        FlushRow(
            title = title,
            titleHighlighted = titleHighlighted,
            selected = enabled && selected == true,
            subtitle = subtitle,
            subtitleMaxLines = subtitleMaxLines,
            iconRes = iconRes,
            leading = leading,
            contentColor = contentColor,
            supportingColor = supportingColor,
            leadingColor = leadingColorOverride ?: contentColor,
            trailing = trailing,
            contentPadding = contentPadding,
            modifier = interactive,
        )
        return
    }
    ListItem(
        modifier = interactive,
        headlineContent = {
            BrowserRowTitle(title, titleHighlighted, MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (enabled && selected == true) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal,
            ), contentColor)
        },
        supportingContent = if (subtitle.isNotEmpty()) {
            {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = supportingColor,
                    maxLines = if (androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.5f) Int.MAX_VALUE else subtitleMaxLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else null,
        leadingContent = leading ?: iconRes?.let {
            {
                Icon(
                    painterResource(it),
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = leadingColorOverride ?: contentColor,
                )
            }
        },
        trailingContent = trailing,
        colors = ListItemDefaults.colors(
            containerColor = containerColor,
            headlineColor = contentColor,
            supportingColor = supportingColor,
            leadingIconColor = leadingColorOverride ?: contentColor,
        ),
    )
}

@Composable
private fun FlushRow(
    title: String,
    titleHighlighted: Boolean,
    selected: Boolean,
    subtitle: String,
    subtitleMaxLines: Int,
    iconRes: Int?,
    leading: (@Composable () -> Unit)?,
    contentColor: Color,
    supportingColor: Color,
    leadingColor: Color,
    trailing: (@Composable () -> Unit)?,
    contentPadding: PaddingValues,
    modifier: Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = if (subtitle.isNotEmpty()) 72.dp else 56.dp)
            .padding(contentPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading?.invoke() ?: iconRes?.let {
            Icon(
                painterResource(it),
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = leadingColor,
            )
        }
        if (leading != null || iconRes != null) Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BrowserRowTitle(title, titleHighlighted, MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal,
            ), contentColor)
            if (subtitle.isNotEmpty()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = supportingColor,
                    maxLines = if (androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.5f) Int.MAX_VALUE else subtitleMaxLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            trailing()
        }
    }
}
