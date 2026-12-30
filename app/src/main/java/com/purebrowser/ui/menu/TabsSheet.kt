package com.purebrowser.ui.menu

import android.graphics.Bitmap
import com.purebrowser.ui.shell.userItemMotion
import com.purebrowser.ui.components.browserCombinedClickable
import com.purebrowser.ui.components.browserFocusRing
import com.purebrowser.ui.components.BrowserTextButton
import com.purebrowser.text.LocalHtmlDocument
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.purebrowser.R
import com.purebrowser.core.UrlUtils
import com.purebrowser.tabs.TabState
import com.purebrowser.tabs.tabGridColumns
import com.purebrowser.tabs.tabSheetMaxWidthDp
import com.purebrowser.ui.components.ThumbZoneLibrarySheet
import com.purebrowser.ui.theme.BrowserColors

/**
 * The active card has a 2dp onSurface outline and selected semantics. Swipe either way to close
 * an unpinned tab; long-press any card to pin or unpin it.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun TabsSheet(
    tabs: List<TabState>,
    currentIndex: Int,
    isIncognito: Boolean,
    onSelectTab: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onNewTab: () -> Unit,
    onCloseAll: () -> Unit,
    onDismiss: () -> Unit,
    // Observed so in-place TabState mutations (URL, title, favicon, pinned) recompose this sheet.
    revision: Int = 0,
    onTogglePin: (String) -> Unit = {},
    onCloseFiltered: (Set<String>) -> Unit = {},
    incognitoFallback: Boolean = false,
) {
    var query by rememberSaveable { mutableStateOf("") }
    // Capture the header content when the model revision changes. Reusing only the
    // mutable TabState reference lets Compose skip title, favicon and pin updates.
    val filtered = remember(tabs, revision, query) {
        val trimmed = query.trim()
        tabs.mapNotNull { tab ->
            if (trimmed.isEmpty() || tab.title.contains(trimmed, true) || tab.url.contains(trimmed, true)) {
                TabCardContent(tab, tab.title, tab.url, tab.favicon, tab.pinned,
                    isLocalFile = tab.localDocumentUri != null || LocalHtmlDocument.isLocalUrl(tab.url))
            } else null
        }
    }
    val currentId = tabs.getOrNull(currentIndex)?.id
    val windowWidthDp = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp().value.toInt() }
    val fontScale = LocalDensity.current.fontScale

    ThumbZoneLibrarySheet(
        title = stringResource(R.string.tabs_count, tabs.size),
        sheetMaxWidth = tabSheetMaxWidthDp(windowWidthDp, fontScale).dp,
        query = query,
        searchLabel = stringResource(R.string.tabs_search),
        primaryActionText = stringResource(R.string.tabs_new),
        primaryActionIconRes = R.drawable.ic_ui_add,
        isEmpty = filtered.isEmpty(),
        emptyText = stringResource(R.string.library_no_results),
        onQueryChange = { query = it },
        onPrimaryAction = onNewTab,
        onDismiss = onDismiss,
        filterBar = {
            if (isIncognito) Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                Row(
                    modifier = Modifier
                        .padding(bottom = 8.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_ui_incognito),
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        stringResource(R.string.incognito_badge),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                if (incognitoFallback) {
                    Text(
                        text = stringResource(R.string.incognito_fallback_notice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        headerActions = {
            val canClear = filtered.any { !it.pinned }
            BrowserTextButton(
                onClick = {
                    if (query.isBlank()) {
                        onCloseAll()
                    } else {
                        val ids = filtered.filterNot { it.pinned }.mapTo(linkedSetOf()) { it.tab.id }
                        if (ids.isNotEmpty()) {
                            onCloseFiltered(ids)
                            query = ""
                        }
                    }
                },
                enabled = canClear,
                destructive = true,
            ) { Text(stringResource(R.string.ui_clear)) }
        },
    ) {
        // Large text gets a wider card without changing the tab actions.
        val columns = tabGridColumns(windowWidthDp, maxWidth.value, fontScale)
        // Position once per opening or layout change. Title/preview updates must not move the grid.
        val grid = remember(columns, query) {
            val index = if (query.isEmpty()) currentIndex.coerceAtLeast(0) else 0
            LazyGridState(firstVisibleItemIndex = index - index % columns)
        }
        LazyVerticalGrid(
            state = grid,
            columns = GridCells.Fixed(columns),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            itemsIndexed(filtered, key = { _, item -> item.tab.id }) { _, item ->
                val textResources = com.purebrowser.ui.shell.localizedResources()
                val tabPosition = tabs.indexOfFirst { it.id == item.tab.id }.let { if (it >= 0) it + 1 else 1 }
                val tab = item.tab
                TabGridCard(
                    modifier = userItemMotion(),
                    content = item,
                    positionDescription = textResources.getString(R.string.tab_position_index, tabPosition, tabs.size),
                    isSelected = tab.id == currentId,
                    onSelect = { onSelectTab(tab.id) },
                    onClose = { onCloseTab(tab.id) },
                    onTogglePin = { onTogglePin(tab.id) },
                )
            }
        }
    }
}

private data class TabCardContent(
    val tab: TabState,
    val title: String,
    val url: String,
    val favicon: Bitmap?,
    val pinned: Boolean,
    val isLocalFile: Boolean,
)

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun TabGridCard(
    modifier: Modifier = Modifier,
    content: TabCardContent,
    positionDescription: String = "",
    isSelected: Boolean,
    onSelect: () -> Unit,
    onClose: () -> Unit,
    onTogglePin: () -> Unit,
) {
    val textResources = com.purebrowser.ui.shell.localizedResources()
    val haptics = LocalHapticFeedback.current
    val close by rememberUpdatedState(onClose)
    val pinned by rememberUpdatedState(content.pinned)
    val dismissState = rememberSwipeToDismissBoxState()
    LaunchedEffect(dismissState.currentValue) {
        if (dismissState.currentValue != SwipeToDismissBoxValue.Settled) {
            if (!pinned) {
                close()
                // Wait one frame before snapping back: a closed tab leaves composition on the next
                // frame without flashing back (closing the last tab creates a fresh tab with a new
                // ID in TabManager, so that card leaves too). Snap back only if still retained.
                androidx.compose.runtime.withFrameNanos { }
            }
            dismissState.snapTo(SwipeToDismissBoxValue.Settled)
        }
    }
    val shape = MaterialTheme.shapes.medium
    val thumbnailShape = MaterialTheme.shapes.small
    SwipeToDismissBox(
        state = dismissState,
        modifier = modifier,
        enableDismissFromStartToEnd = !content.pinned,
        enableDismissFromEndToStart = !content.pinned,
        backgroundContent = {
            Box(
                Modifier
                    .fillMaxSize()
                    .clip(shape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_ui_close),
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        },
    ) {
        Box {
            val cardBorder = if (isSelected) {
                BorderStroke(2.dp, MaterialTheme.colorScheme.onSurface)
            } else {
                BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            }
            val togglePinLabel = textResources.getString(
                if (content.pinned) R.string.cd_unpin_tab else R.string.cd_pin_tab,
            )
            val pinnedState = if (content.pinned) textResources.getString(R.string.tab_pinned_state) else null
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .browserFocusRing(shape, inset = true)
                    .clip(shape)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow, shape)
                    .border(cardBorder, shape)
                    .browserCombinedClickable(
                        role = Role.Tab,
                        onClick = onSelect,
                        onLongClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onTogglePin()
                        },
                        onLongClickLabel = togglePinLabel,
                    )
                    .semantics {
                        selected = isSelected
                        val tabHost = if (content.isLocalFile) "" else UrlUtils.hostOf(content.url).orEmpty()
                        val combinedState = listOf(positionDescription, tabHost, pinnedState.orEmpty())
                            .filter { it.isNotBlank() }
                            .joinToString(", ")
                        if (combinedState.isNotEmpty()) stateDescription = combinedState
                    },
            ) {
                Column(Modifier.fillMaxWidth().padding(4.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .padding(start = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Favicon(content.favicon, content.url, content.isLocalFile)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = content.title.ifBlank { stringResource(R.string.tab_untitled) },
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = if (androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.5f) Int.MAX_VALUE else 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        // 48dp hit target around a 28dp visual disc: the close action is common
                        // enough to sit inside the card, but must not be a thumb-width accident.
                        // Pinned cards swap close for unpin so closing takes two deliberate taps.
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .browserFocusRing(CircleShape, inset = true)
                                .clip(CircleShape)
                                .clickable(
                                    role = Role.Button,
                                    onClick = if (content.pinned) onTogglePin else onClose,
                                )
                                .semantics {
                                    contentDescription = textResources.getString(
                                        if (content.pinned) R.string.cd_unpin_tab else R.string.cd_close_tab,
                                    )
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    painter = painterResource(
                                        if (content.pinned) R.drawable.ic_ui_pin else R.drawable.ic_ui_close,
                                    ),
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                    tint = if (content.pinned) {
                                        MaterialTheme.colorScheme.onSurface
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(120.dp)
                            .padding(top = 2.dp)
                            .clip(thumbnailShape)
                            .background(BrowserColors.recessedWell)
                            .border(
                                0.5.dp,
                                BrowserColors.cardBorder,
                                thumbnailShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Thumbnail(content)
                    }
                }
            }
        }
    }
}

@Composable
private fun Favicon(icon: Bitmap?, url: String, isLocalFile: Boolean) {
    if (isLocalFile) {
        Icon(painterResource(R.drawable.ic_ui_file), null, modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    } else if (icon != null && !icon.isRecycled) {
        Image(
            bitmap = remember(icon) { icon.asImageBitmap() },
            contentDescription = null,
            modifier = Modifier.size(16.dp).clip(MaterialTheme.shapes.extraSmall),
            contentScale = ContentScale.Crop,
        )
    } else {
        Box(
            modifier = Modifier
                .size(16.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            val host = UrlUtils.hostOf(url)?.trim().orEmpty()
            Text(
                text = if (host.isEmpty()) "·" else host.substring(0, host.offsetByCodePoints(0, 1)).uppercase(),
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

@Composable
private fun Thumbnail(content: TabCardContent) {
    val thumbnail = content.tab.thumbnail
    val url = content.url
    val local = content.isLocalFile
    if (thumbnail != null && !thumbnail.isRecycled) {
        Image(
            bitmap = remember(thumbnail) { thumbnail.asImageBitmap() },
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop,
            alignment = Alignment.Center,
            filterQuality = androidx.compose.ui.graphics.FilterQuality.High,
        )
    } else {
        Column(
            modifier = Modifier.fillMaxSize().padding(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                painter = painterResource(if (local) R.drawable.ic_ui_file else R.drawable.ic_ui_globe),
                contentDescription = null,
                modifier = Modifier.size(26.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f),
            )
            Text(
                text = if (local) LocalHtmlDocument.displayName(url).ifBlank { content.title } else UrlUtils.hostOf(url) ?: url,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}
