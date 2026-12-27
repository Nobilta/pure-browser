package com.purebrowser.ui.components

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.Indication
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import com.purebrowser.ui.theme.LocalFocusRingColor
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Put before the control's clip. Rows inside clipped cards use the inset exception. */
fun Modifier.browserFocusRing(
    shape: Shape,
    enabled: Boolean = true,
    inset: Boolean = false,
    verticalInset: Dp = 0.dp,
    interactionSource: InteractionSource? = null,
): Modifier = this then BrowserFocusRingElement(shape, enabled, inset, verticalInset, interactionSource)

private data class BrowserFocusRingElement(
    val shape: Shape,
    val enabled: Boolean,
    val inset: Boolean,
    val verticalInset: Dp,
    val interactionSource: InteractionSource?,
) : ModifierNodeElement<BrowserFocusRingNode>() {
    override fun create() = BrowserFocusRingNode(shape, enabled, inset, verticalInset, interactionSource)

    override fun update(node: BrowserFocusRingNode) {
        node.update(shape, enabled, inset, verticalInset, interactionSource)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "browserFocusRing"
        properties["shape"] = shape
        properties["enabled"] = enabled
        properties["inset"] = inset
        properties["verticalInset"] = verticalInset
        properties["interactionSource"] = interactionSource
    }
}

private class BrowserFocusRingNode(
    private var shape: Shape,
    private var enabled: Boolean,
    private var inset: Boolean,
    private var verticalInset: Dp,
    private var interactionSource: InteractionSource?,
) : Modifier.Node(), DrawModifierNode, FocusEventModifierNode, CompositionLocalConsumerModifierNode {
    private var isFocused = false
    private var focusJob: Job? = null

    override fun onAttach() {
        if (interactionSource != null) startCollectingFocus()
    }

    override fun onDetach() {
        focusJob?.cancel()
        focusJob = null
        isFocused = false
    }

    fun update(
        shape: Shape,
        enabled: Boolean,
        inset: Boolean,
        verticalInset: Dp,
        interactionSource: InteractionSource?,
    ) {
        val sourceChanged = this.interactionSource != interactionSource
        this.shape = shape
        this.enabled = enabled
        this.inset = inset
        this.verticalInset = verticalInset
        this.interactionSource = interactionSource
        if (sourceChanged) {
            focusJob?.cancel()
            focusJob = null
            isFocused = false
            if (isAttached && interactionSource != null) startCollectingFocus()
        }
        invalidateDraw()
    }

    private fun startCollectingFocus() {
        val source = interactionSource ?: return
        focusJob = coroutineScope.launch {
            val active = mutableListOf<FocusInteraction.Focus>()
            source.interactions.collect { interaction ->
                when (interaction) {
                    is FocusInteraction.Focus -> active.add(interaction)
                    is FocusInteraction.Unfocus -> active.remove(interaction.focus)
                }
                val nowFocused = active.isNotEmpty()
                if (isFocused != nowFocused) {
                    isFocused = nowFocused
                    invalidateDraw()
                }
            }
        }
    }

    override fun onFocusEvent(focusState: FocusState) {
        if (interactionSource == null && isFocused != focusState.isFocused) {
            isFocused = focusState.isFocused
            invalidateDraw()
        }
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (!enabled || !isFocused) return
        if (currentValueOf(LocalInputModeManager).inputMode != InputMode.Keyboard) return
        if (!currentValueOf(LocalWindowInfo).isWindowFocused) return
        val color = currentValueOf(LocalFocusRingColor)
        val offset = if (inset) 1.dp.toPx() else -3.dp.toPx()
        val baseSize = Size(size.width, (size.height - 2 * verticalInset.toPx()).coerceAtLeast(0f))
        val original = shape.createOutline(baseSize, layoutDirection, this)
        val outline = if (original is Outline.Rounded) {
            val rect = original.roundRect
            fun expand(radius: CornerRadius) = CornerRadius(
                (radius.x - offset).coerceAtLeast(0f),
                (radius.y - offset).coerceAtLeast(0f),
            )
            Outline.Rounded(
                RoundRect(
                    offset,
                    offset,
                    baseSize.width - offset,
                    baseSize.height - offset,
                    expand(rect.topLeftCornerRadius),
                    expand(rect.topRightCornerRadius),
                    expand(rect.bottomRightCornerRadius),
                    expand(rect.bottomLeftCornerRadius),
                ),
            )
        } else {
            shape.createOutline(Size(baseSize.width - 2 * offset, baseSize.height - 2 * offset), layoutDirection, this)
        }
        translate(
            if (original is Outline.Rounded) 0f else offset,
            verticalInset.toPx() + if (original is Outline.Rounded) 0f else offset,
        ) {
            drawOutline(outline, color, style = Stroke(2.dp.toPx()))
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
