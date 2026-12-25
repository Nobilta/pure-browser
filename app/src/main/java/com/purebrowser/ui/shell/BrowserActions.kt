package com.purebrowser.ui.shell

import com.purebrowser.ui.components.BrowserDropdownMenuItem
import com.purebrowser.ui.components.BrowserIconButton
import com.purebrowser.ui.components.browserFocusRing
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import com.purebrowser.ui.components.browserRowToggleable
import com.purebrowser.ui.components.BrowserSecondaryButton
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import com.purebrowser.R
import com.purebrowser.ui.theme.BrowserColors

/** One title, spacing and action layout for every browser-owned sheet/page. */
@Composable
internal fun BrowserSheetHeader(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    backEnabled: Boolean = browserSheetDismissEnabled(),
    titleStyle: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.titleLarge,
    actions: @Composable RowScope.() -> Unit = {},
) {
    // Keep the title aligned as navigation adds or removes the leading back button.
    val startPadding by animateDpAsState(
        targetValue = if (onBack == null) 24.dp else 4.dp,
        animationSpec = BrowserMotion.chromeSpatial(),
        label = "sheetHeaderStart",
    )
    Row(modifier.fillMaxWidth().heightIn(min = 64.dp)
        .padding(start = startPadding, end = 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        onBack?.let { BrowserIconAction(R.drawable.ic_ui_back, stringResource(R.string.cd_back), enabled = backEnabled, onClick = it) }
        if (title.isNotEmpty()) {
            AnimatedContent(
                targetState = title,
                transitionSpec = {
                    fadeIn(BrowserMotion.contentCross()) togetherWith fadeOut(BrowserMotion.contentCross())
                },
                label = "sheetHeaderTitle",
                modifier = Modifier.weight(1f),
            ) { shown ->
                Text(shown, Modifier.fillMaxWidth(), style = titleStyle)
            }
        }
        actions()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BrowserIconAction(icon: Int, label: String, enabled: Boolean = true, destructive: Boolean = false,
    insetFocus: Boolean = false, onClick: () -> Unit) {
    TooltipBox(positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
        tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState(), enableUserInput = enabled) {
        BrowserIconButton(onClick = onClick, enabled = enabled, insetFocus = insetFocus,
            colors = IconButtonDefaults.iconButtonColors(contentColor = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)) {
            Icon(painterResource(icon), label, Modifier.size(24.dp))
        }
    }
}

/**
 * One action in a sheet.
 *
 * [detail] carries the exact thing the action will write — a rule, a file name. It is not a
 * description of the action; the label already does that. An action whose result a user cannot
 * predict from its label has to show the result it is about to produce.
 */
@Composable
internal fun BrowserActionRow(icon: Int, label: String, detail: String? = null, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).browserFocusRing(MaterialTheme.shapes.medium, inset = true).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(icon), null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            detail?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** The search hint and query share a baseline, with a separate accessible label. */
@Composable
internal fun LibrarySearchField(
    query: String,
    label: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    maxLength: Int? = 256,
    enabled: Boolean = true,
) {
    var focused by remember { mutableStateOf(false) }
    val interactions = remember { MutableInteractionSource() }
    val colors = MaterialTheme.colorScheme
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    Surface(
        shape = CircleShape,
        color = if (focused && !keyboard) colors.surfaceContainerLow else colors.surfaceContainerHigh,
        border = if (focused && !keyboard) BorderStroke(1.5.dp, colors.primary) else null,
        modifier = modifier.fillMaxWidth().padding(bottom = 12.dp).heightIn(min = 48.dp)
            .browserFocusRing(CircleShape, enabled, interactionSource = interactions),
    ) {
        BasicTextField(
            value = query,
            enabled = enabled,
            interactionSource = interactions,
            onValueChange = { value -> onQueryChange(if (maxLength == null) value else value.take(maxLength)) },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface.copy(alpha = if (enabled) 1f else 0.38f)),
            cursorBrush = SolidColor(colors.primary),
            modifier = Modifier
                .onFocusChanged { focused = it.isFocused }
                .semantics { contentDescription = label },
            decorationBox = { innerTextField ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_ui_search),
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = colors.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f),
                    )
                    Spacer(Modifier.width(10.dp))
                    Box(Modifier.weight(1f).padding(vertical = 8.dp), contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) Text(label, style = MaterialTheme.typography.bodyLarge,
                            color = colors.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f),
                            modifier = Modifier.clearAndSetSemantics {})
                        innerTextField()
                    }
                    if (query.isNotEmpty()) {
                        BrowserIconAction(
                            icon = R.drawable.ic_ui_close,
                            label = stringResource(R.string.cd_clear),
                            enabled = enabled,
                            insetFocus = true,
                        ) { onQueryChange("") }
                    }
                }
            },
        )
    }
}

@Composable
internal fun LibrarySelectAllRow(
    allSelected: Boolean,
    onToggleSelectAll: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Row(modifier.fillMaxWidth().browserRowToggleable(allSelected, enabled, role = Role.Checkbox, minHeight = 48.dp, onValueChange = onToggleSelectAll),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = allSelected, enabled = enabled, onCheckedChange = null)
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.library_select_all), color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f))
    }
}

@Composable
internal fun LibraryFooter(loading: Boolean, hasMore: Boolean, onLoadMore: () -> Unit, error: Boolean = false, enabled: Boolean = true) {
    Box(Modifier.fillMaxWidth().heightIn(min = 56.dp), contentAlignment = Alignment.Center) {
        if (loading) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
        else if (hasMore || error) BrowserSecondaryButton(onClick = onLoadMore, enabled = enabled) {
            Text(stringResource(if (error) R.string.library_retry else R.string.library_load_more))
        }
    }
}

@Composable
internal fun BrowserDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 0.dp,
        shadowElevation = 3.dp,
        border = BorderStroke(1.dp, BrowserColors.cardBorder),
        content = content,
    )
}

@Composable
internal fun LibraryItemMenu(onOpenNewTab: () -> Unit, onCopy: () -> Unit, onDelete: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        BrowserIconAction(R.drawable.ic_ui_more, stringResource(R.string.library_item_actions)) { expanded = true }
        BrowserDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            BrowserDropdownMenuItem(text = { Text(stringResource(R.string.context_open_new_tab)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_ui_add), null) },
                onClick = { expanded = false; onOpenNewTab() })
            BrowserDropdownMenuItem(text = { Text(stringResource(R.string.context_copy_link)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_ui_copy), null) },
                onClick = { expanded = false; onCopy() })
            BrowserDropdownMenuItem(text = { Text(stringResource(R.string.cd_delete), color = MaterialTheme.colorScheme.error) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_ui_delete), null, tint = MaterialTheme.colorScheme.error) },
                onClick = { expanded = false; onDelete() })
        }
    }
}
