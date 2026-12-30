package com.purebrowser.ui.settings

import com.purebrowser.ui.components.BrowserSwitch
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role
import com.purebrowser.R
import com.purebrowser.ui.components.BrowserGroupCard
import com.purebrowser.ui.components.BrowserGroupDivider
import com.purebrowser.ui.components.BrowserListItem
import com.purebrowser.ui.shell.BrowserSheetHeader

/** Shared rows and page layout used by settings categories and site settings. */
@Composable
internal fun SettingsToggle(
    title: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    summary: String = "",
    enabled: Boolean = true,
    contentPadding: PaddingValues? = null,
) {
    BrowserListItem(
        title = title,
        titleHighlighted = LocalSettingHighlight.current == title,
        subtitle = summary,
        subtitleMaxLines = Int.MAX_VALUE,
        enabled = enabled,
        toggleState = checked,
        onClick = { onChange(!checked) },
        trailing = { BrowserSwitch(checked = checked, onCheckedChange = null, enabled = enabled) },
        modifier = Modifier.highlightSetting(title).then(modifier),
        contentPadding = contentPadding,
    )
}

/**
 * One settings group as a rounded card: a neutral section label above, then the rows on the card's
 * own surface. Rows are separated by a hairline inset from the edge instead of a full-width rule.
 */
@Composable
internal fun SettingsGroupCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        BrowserGroupCard(
            modifier = modifier,
            title = title,
            titleHighlighted = LocalSettingHighlight.current == title,
            content = content,
        )
    }
}

@Composable
internal fun SettingsDivider(inset: Dp = 16.dp) = BrowserGroupDivider(inset = inset)

@Composable
internal fun SettingsPage(
    title: String,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        BrowserSheetHeader(title, onBack = onBack,
            titleStyle = MaterialTheme.typography.headlineSmall)
        Column(
            Modifier.weight(1f).fillMaxWidth().then(modifier)
                .verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
        ) { content() }
    }
}

@Composable
internal fun SettingsRadioItem(
    title: String,
    subtitle: String = "",
    selected: Boolean,
    enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    BrowserListItem(
        title = title,
        titleHighlighted = LocalSettingHighlight.current == title,
        subtitle = subtitle,
        subtitleMaxLines = Int.MAX_VALUE,
        selected = selected,
        enabled = enabled,
        role = Role.RadioButton,
        onClick = onClick,
        leading = { RadioButton(selected = selected, onClick = null, enabled = enabled) },
        trailing = trailing,
        modifier = Modifier.highlightSetting(title),
    )
}

@Composable
internal fun SettingsItem(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    iconRes: Int? = null,
    selected: Boolean? = null,
    showChevron: Boolean = true,
    valueAtEnd: Boolean = false,
    valueMaxLines: Int = Int.MAX_VALUE,
) {
    val colors = MaterialTheme.colorScheme
    val row: @Composable (Dp?) -> Unit = { maxValueWidth ->
        BrowserListItem(
            title = title,
            titleHighlighted = LocalSettingHighlight.current == title,
            subtitle = if (valueAtEnd) "" else subtitle,
            subtitleMaxLines = Int.MAX_VALUE,
            iconRes = iconRes,
            onClick = onClick,
            trailing = if (!showChevron && maxValueWidth == null) null else ({
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (maxValueWidth != null) {
                        Text(subtitle, Modifier.widthIn(max = maxValueWidth), style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.End,
                            maxLines = valueMaxLines,
                            overflow = if (valueMaxLines == 1) TextOverflow.Ellipsis else TextOverflow.Clip)
                        if (showChevron) Spacer(Modifier.width(4.dp))
                    }
                    if (showChevron) Icon(painterResource(R.drawable.ic_ui_chevron), null,
                        Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                }
            }),
            selected = selected,
            role = if (selected != null) Role.Tab else null,
            modifier = Modifier.highlightSetting(title).drawBehind {
                if (selected == true) drawLine(colors.primary, Offset(1.dp.toPx(), 12.dp.toPx()),
                    Offset(1.dp.toPx(), size.height - 12.dp.toPx()), 2.dp.toPx())
            },
        )
    }
    if (valueAtEnd && subtitle.isNotEmpty()) {
        BoxWithConstraints { row(maxWidth * 0.42f) }
    } else {
        row(null)
    }
}

internal val LocalSettingHighlight = staticCompositionLocalOf<String?> { null }
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun Modifier.highlightSetting(title: String): Modifier {
    val highlighted = LocalSettingHighlight.current == title
    // Only the highlighted row brings itself into view; every other row returns unchanged.
    if (!highlighted) return this
    val requester = remember { BringIntoViewRequester() }
    var positioned by remember { mutableStateOf(false) }
    // Wait for a real layout, not a fixed delay that still runs with system animations disabled.
    LaunchedEffect(highlighted, positioned) {
        if (highlighted && positioned) requester.bringIntoView()
    }
    return bringIntoViewRequester(requester).onGloballyPositioned { positioned = true }
}
