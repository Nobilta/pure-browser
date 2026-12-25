package com.purebrowser.ui.components

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.Indication
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp

/** Put before the control's clip. Rows inside clipped cards use the inset exception. */
fun Modifier.browserFocusRing(
    shape: Shape,
    enabled: Boolean = true,
    inset: Boolean = false,
    verticalInset: Dp = 0.dp,
    interactionSource: InteractionSource? = null,
): Modifier = composed {
    val (focused, focusObserver) = if (interactionSource != null) {
        interactionSource.collectIsFocusedAsState() to Modifier
    } else {
        val localFocus = remember { mutableStateOf(false) }
        localFocus to Modifier.onFocusChanged { localFocus.value = it.isFocused }
    }
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val color = MaterialTheme.colorScheme.primary
    then(focusObserver).drawWithContent {
        drawContent()
        if (enabled && focused.value && keyboard && windowFocused) {
            val offset = if (inset) 1.dp.toPx() else -3.dp.toPx()
            val baseSize = Size(size.width, (size.height - 2 * verticalInset.toPx()).coerceAtLeast(0f))
            val original = shape.createOutline(baseSize, layoutDirection, this)
            val outline = if (original is Outline.Rounded) {
                val rect = original.roundRect
                fun expand(radius: CornerRadius) = CornerRadius((radius.x - offset).coerceAtLeast(0f), (radius.y - offset).coerceAtLeast(0f))
                Outline.Rounded(RoundRect(offset, offset, baseSize.width - offset, baseSize.height - offset,
                    expand(rect.topLeftCornerRadius), expand(rect.topRightCornerRadius),
                    expand(rect.bottomRightCornerRadius), expand(rect.bottomLeftCornerRadius)))
            } else shape.createOutline(Size(baseSize.width - 2 * offset, baseSize.height - 2 * offset), layoutDirection, this)
            translate(if (original is Outline.Rounded) 0f else offset,
                verticalInset.toPx() + if (original is Outline.Rounded) 0f else offset) {
                drawOutline(outline, color, style = Stroke(2.dp.toPx()))
            }
        }
    }
}


@Composable
fun Modifier.browserRowToggleable(
    value: Boolean, enabled: Boolean = true, role: Role = Role.Switch, minHeight: Dp = 56.dp,
    onValueChange: (Boolean) -> Unit,
): Modifier = heightIn(min = minHeight).browserFocusRing(MaterialTheme.shapes.small, enabled, inset = true)
    .then(if (enabled) Modifier.toggleable(value, role = role, onValueChange = onValueChange)
    else Modifier.semantics(mergeDescendants = true) {
        this.role = role
        toggleableState = ToggleableState(value)
        disabled()
    })

@Composable
fun Modifier.browserRowSelectable(
    selected: Boolean, enabled: Boolean = true, role: Role = Role.RadioButton, onClick: () -> Unit,
): Modifier = heightIn(min = 56.dp).browserFocusRing(MaterialTheme.shapes.small, enabled, inset = true)
    .then(if (enabled) Modifier.selectable(selected, role = role, onClick = onClick)
    else Modifier.semantics(mergeDescendants = true) {
        this.role = role
        this.selected = selected
        disabled()
    })


fun Modifier.browserCombinedClickable(
    enabled: Boolean = true, role: Role = Role.Button,
    interactionSource: MutableInteractionSource? = null, indication: Indication? = ripple(),
    onLongClickLabel: String? = null, onLongClick: (() -> Unit)? = null, onClick: () -> Unit,
): Modifier = if (enabled) combinedClickable(interactionSource = interactionSource, indication = indication,
    role = role, onClick = onClick, onLongClick = onLongClick, onLongClickLabel = onLongClickLabel)
else semantics(mergeDescendants = true) { disabled(); this.role = role }
