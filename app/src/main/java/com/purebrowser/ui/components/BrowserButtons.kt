package com.purebrowser.ui.components

import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonColors
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.material3.Surface
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.*
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import com.purebrowser.ui.theme.BrowserColors

/** Dialog slots supply their action colour; ordinary text actions use the accessible link tone. */
val LocalBrowserTextActionColor = staticCompositionLocalOf<Color?> { null }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = ButtonDefaults.TextButtonContentPadding,
    destructive: Boolean = false,
    insetFocus: Boolean = false,
    colors: ButtonColors = ButtonDefaults.textButtonColors(
        contentColor = if (destructive) MaterialTheme.colorScheme.error else LocalBrowserTextActionColor.current ?: BrowserColors.linkText,
        disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
    ),
    content: @Composable RowScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    if (!enabled) {
        DisabledButton(modifier, CircleShape, colors.disabledContainerColor, colors.disabledContentColor, contentPadding, content)
        return
    }
    // Underlining gives press feedback without lowering text contrast on filled controls.
    CompositionLocalProvider(LocalRippleConfiguration provides null) {
        TextButton(onClick, modifier.heightIn(min = 48.dp).browserFocusRing(CircleShape, enabled, inset = insetFocus), enabled = enabled, colors = colors,
            interactionSource = interaction, contentPadding = contentPadding) {
            CompositionLocalProvider(LocalTextStyle provides LocalTextStyle.current.copy(
                textDecoration = if (pressed || hovered) TextDecoration.Underline else null,
            )) { content() }
        }
    }
}

@Composable
fun BrowserSecondaryButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = MaterialTheme.shapes.medium,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    if (!enabled) {
        DisabledButton(modifier, shape, colors.surfaceContainerHigh, colors.onSurface.copy(alpha = 0.38f), ButtonDefaults.ContentPadding, content)
        return
    }
    Button(onClick, modifier.heightIn(min = 48.dp).browserFocusRing(shape, enabled), enabled = enabled,
        shape = shape, colors = ButtonDefaults.buttonColors(
            containerColor = colors.surfaceContainerHigh, contentColor = colors.onSurface,
            disabledContainerColor = colors.surfaceContainerHigh,
            disabledContentColor = colors.onSurface.copy(alpha = 0.38f),
        ), content = content)
}

@Composable
fun BrowserPrimaryButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = CircleShape,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    if (!enabled) {
        DisabledButton(modifier, shape, colors.primary, colors.onPrimary.copy(alpha = 0.38f), ButtonDefaults.ContentPadding, content)
        return
    }
    Button(onClick, modifier.heightIn(min = 48.dp).browserFocusRing(shape, enabled), enabled = enabled,
        shape = shape, colors = ButtonDefaults.buttonColors(
            disabledContainerColor = colors.primary,
            disabledContentColor = colors.onPrimary.copy(alpha = 0.38f),
        ), content = content)
}

@Composable
fun BrowserIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: IconButtonColors = IconButtonDefaults.iconButtonColors(),
    insetFocus: Boolean = false,
    content: @Composable () -> Unit,
) {
    if (!enabled) {
        Surface(modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics(mergeDescendants = true) {
            role = Role.Button
            disabled()
        }, shape = CircleShape, color = colors.disabledContainerColor, contentColor = colors.disabledContentColor) {
            Box(contentAlignment = Alignment.Center) { content() }
        }
        return
    }
    IconButton(onClick, modifier.browserFocusRing(CircleShape, enabled, inset = insetFocus), enabled = enabled,
        colors = colors, content = content)
}

/** A disabled control keeps its label and shape without registering a click or focus target. */
@Composable
private fun DisabledButton(
    modifier: Modifier, shape: Shape, container: Color, contentColor: Color,
    contentPadding: PaddingValues, content: @Composable RowScope.() -> Unit,
) {
    Surface(modifier.heightIn(min = 48.dp).semantics(mergeDescendants = true) {
        role = Role.Button
        disabled()
    }, shape = shape, color = container, contentColor = contentColor) {
        ProvideTextStyle(MaterialTheme.typography.labelLarge) {
            Row(Modifier.defaultMinSize(minWidth = ButtonDefaults.MinWidth, minHeight = 48.dp).padding(contentPadding),
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically, content = content)
        }
    }
}
