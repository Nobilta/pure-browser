package com.purebrowser.ui.home

import androidx.compose.foundation.layout.heightIn
import com.purebrowser.ui.components.browserFocusRing
import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.home.HomeShortcut
import com.purebrowser.search.SearchEngine
import com.purebrowser.ui.components.BrowserDropdownMenuItem
import com.purebrowser.ui.shell.BrowserDropdownMenu
import com.purebrowser.home.ShortcutIconChange
import com.purebrowser.home.ShortcutSaveResult
import com.purebrowser.ui.shell.ChromeButton
import com.purebrowser.ui.shell.localizedResources
import com.purebrowser.ui.shell.userItemMotion
import com.purebrowser.ui.theme.BrowserColors

/**
 * The navigation homepage: a hero, an optional search entry and the user's grouped shortcuts.
 *
 * With the address bar docked at the bottom, the real field is already on screen, so the page
 * draws no second search box. The whole band is centred in the lower half of the viewport and
 * capped at 520dp, which keeps it thumb-reachable on a phone and readable on a tablet.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HomeDashboard(
    shortcuts: List<HomeShortcut>,
    onOpen: (HomeShortcut) -> Unit,
    onSave: suspend (String, String, String, ShortcutIconChange) -> ShortcutSaveResult,
    onRemove: suspend (HomeShortcut) -> Boolean,
    onScanQr: () -> Unit,
    modifier: Modifier = Modifier,
    isIncognito: Boolean = false,
    searchEngineName: String = "",
    currentSearchEngine: SearchEngine? = null,
    availableSearchEngines: List<SearchEngine> = emptyList(),
    onSearchEngineChange: (SearchEngine) -> Unit = {},
    onSearchClick: () -> Unit = {},
    onAddShortcut: () -> Unit = {},
    bottomAddressBar: Boolean = false,
) {
    val textResources = localizedResources()
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface,
    ) {
        BoxWithConstraints(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
            contentAlignment = Alignment.TopCenter,
        ) {
            val fourColumnWidth = 16.dp * 2 + 48.dp * 4 + 8.dp * 3
            val columns = if (maxWidth < fourColumnWidth || LocalDensity.current.fontScale > 1.5f) 2 else 4
            // One grid keeps each shortcut's key across row boundaries when another is removed.
            LazyVerticalGrid(
                columns = GridCells.Fixed(columns),
                modifier = Modifier.widthIn(max = 520.dp).fillMaxSize().semantics {
                    contentDescription = textResources.getString(R.string.home_quick_links)
                },
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = minOf(96.dp, maxHeight / 5), bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "header", span = { GridItemSpan(maxLineSpan) }) {
                    Column(userItemMotion().fillMaxWidth().padding(bottom = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        if (isIncognito) {
                            Row(
                                modifier = Modifier
                                    .padding(bottom = 12.dp)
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
                                    text = textResources.getString(R.string.incognito_badge),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                        // Launcher foreground includes adaptive-icon safe-area padding; enlarge only
                        // the artwork here, without the launcher's white tile.
                        Box(Modifier.size(96.dp).semantics {
                            contentDescription = textResources.getString(R.string.app_name)
                        }, contentAlignment = Alignment.Center) {
                            Image(painterResource(R.drawable.ic_launcher_foreground),
                                contentDescription = null, modifier = Modifier.requiredSize(172.dp))
                        }
                        if (!bottomAddressBar) {
                            SearchEntryPill(
                                engineName = currentSearchEngine?.let { it.displayName(textResources) } ?: searchEngineName,
                                currentEngineId = currentSearchEngine?.id.orEmpty(),
                                availableSearchEngines = availableSearchEngines,
                                onSearchEngineChange = onSearchEngineChange,
                                onClick = onSearchClick,
                                onScanQr = onScanQr,
                                modifier = Modifier.padding(top = 28.dp),
                            )
                        }
                    }
                }
                items(shortcuts, key = { "shortcut:${it.id}" }) { shortcut ->
                    ShortcutItem(
                        shortcut = shortcut,
                        onClick = { onOpen(shortcut) },
                        onLongClick = { editingId = shortcut.id },
                        modifier = userItemMotion(),
                    )
                }
                item(key = "add", span = { GridItemSpan(if (shortcuts.isEmpty()) maxLineSpan else 1) }) {
                    Box(userItemMotion().fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                        AddItem(onClick = onAddShortcut, modifier = if (shortcuts.isEmpty())
                            Modifier.padding(top = 4.dp).fillMaxWidth(1f / columns) else Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }

    shortcuts.firstOrNull { it.id == editingId }?.let { shortcut ->
        key(shortcut.id) {
            HomeShortcutEditor(shortcut, onSave, onRemove, onDismiss = { editingId = null })
        }
    }
}

@Composable
private fun SearchEntryPill(
    engineName: String,
    currentEngineId: String,
    availableSearchEngines: List<SearchEngine>,
    onSearchEngineChange: (SearchEngine) -> Unit,
    onClick: () -> Unit,
    onScanQr: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = CircleShape
    var engineMenu by rememberSaveable { mutableStateOf(false) }
    val textResources = localizedResources()
    val switchDescription = textResources.getString(R.string.home_switch_search_engine, engineName)
    Row(modifier.fillMaxWidth().clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(end = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = 56.dp).browserFocusRing(shape, inset = true)
            .clickable(role = Role.Button, onClick = onClick).padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(painterResource(R.drawable.ic_ui_search), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                textResources.getString(R.string.omnibar_hint),
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (engineName.isNotBlank()) {
            Box(
                modifier = Modifier
                    .widthIn(min = 48.dp)
                    .heightIn(min = 48.dp)
                    .clip(shape)
                    .browserFocusRing(shape, inset = true)
                    .clickable(role = Role.Button, onClick = { engineMenu = true })
                    .semantics { contentDescription = switchDescription; testTag = "home_engine_switch" },
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, BrowserColors.cardBorder),
                ) {
                    Text(
                        engineName,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .widthIn(max = 104.dp)
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                            .clearAndSetSemantics {},
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val menuEngines = if (availableSearchEngines.isNotEmpty()) availableSearchEngines
                    else SearchEngine.BUILTIN_ENGINES
                BrowserDropdownMenu(expanded = engineMenu, onDismissRequest = { engineMenu = false }) {
                    menuEngines.forEach { engine ->
                        val current = engine.id == currentEngineId
                        BrowserDropdownMenuItem(
                            text = { Text(engine.displayName(textResources)) },
                            modifier = Modifier
                                .semantics {
                                    selected = current; role = Role.RadioButton
                                    testTag = "home_engine_option_${engine.id}"
                                },
                            trailingIcon = if (current) {
                                {
                                    Icon(
                                        painterResource(R.drawable.ic_ui_check), null, Modifier.size(18.dp),
                                        tint = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            } else null,
                            onClick = {
                                engineMenu = false
                                if (engine != menuEngines.firstOrNull { it.id == currentEngineId }) {
                                    onSearchEngineChange(engine)
                                }
                            },
                        )
                    }
                }
            }
        }
        ChromeButton(R.drawable.ic_ui_qr, textResources.getString(R.string.qr_scan), onScanQr, iconSize = 22.dp, insetFocus = true)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ShortcutItem(
    shortcut: HomeShortcut,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val textResources = localizedResources()
    Column(
        modifier = modifier
            .browserFocusRing(MaterialTheme.shapes.small)
            .clip(MaterialTheme.shapes.small)
            .combinedClickable(
                role = Role.Button,
                onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = textResources.getString(R.string.home_shortcut_edit),
            )
            .semantics { contentDescription = shortcut.title }
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            HomeShortcutIcon(
                title = shortcut.title,
                url = shortcut.url,
                icon = shortcut.icon,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Text(
            text = shortcut.title,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp, start = 2.dp, end = 2.dp),
        )
    }
}

@Composable
private fun AddItem(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val textResources = localizedResources()
    Column(
        modifier = modifier
            .browserFocusRing(MaterialTheme.shapes.small)
            .clip(MaterialTheme.shapes.small)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_ui_add),
                contentDescription = textResources.getString(R.string.home_shortcut_add),
                modifier = Modifier.size(22.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

    }
}

@Composable
internal fun HomeShortcutIcon(title: String, url: String, icon: Bitmap?, modifier: Modifier = Modifier) {
    if (icon != null && !icon.isRecycled) {
        Image(
            bitmap = remember(icon) { icon.asImageBitmap() },
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = modifier.padding(7.dp),
        )
    } else {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            Text(
                text = title.trim().takeIf { it.isNotEmpty() }
                    ?.let { it.substring(0, it.offsetByCodePoints(0, 1)).uppercase() } ?: "·",
                style = MaterialTheme.typography.titleMedium,
                color = fallbackColor(url),
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

@Composable
private fun fallbackColor(key: String): Color {
    val colors = listOf(
        MaterialTheme.colorScheme.onSurface,
        MaterialTheme.colorScheme.secondary,
        MaterialTheme.colorScheme.tertiary,
    )
    return colors[(key.hashCode() and Int.MAX_VALUE) % colors.size]
}
