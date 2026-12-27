package com.purebrowser.ui.shell

import com.purebrowser.ui.components.browserCombinedClickable
import com.purebrowser.ui.components.browserFocusRing
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.lerp
import com.purebrowser.R
import kotlinx.coroutines.launch

private val ChromeActionSize = 48.dp
private val TabSwipeThreshold = 72.dp

private class TabSwipe(val gesture: Modifier, val counter: Modifier)
private val NoTabSwipe = TabSwipe(Modifier, Modifier)

@Composable
private fun rememberTabSwipe(enabled: Boolean, onSwitchTab: (Int) -> Boolean): TabSwipe {
    if (!enabled) return NoTabSwipe
    val switchTab by rememberUpdatedState(onSwitchTab)
    val haptics by rememberUpdatedState(LocalHapticFeedback.current)
    val scope = rememberCoroutineScope()
    return remember(scope) {
        val offset = Animatable(0f)
        val gesture = Modifier.pointerInput(scope) {
            var distance = 0f
            detectHorizontalDragGestures(
                onDragStart = { distance = 0f },
                onHorizontalDrag = { change, delta -> change.consume(); distance += delta },
                onDragEnd = {
                    val step = if (distance < 0) 1 else -1
                    if (kotlin.math.abs(distance) >= TabSwipeThreshold.toPx() && switchTab(step)) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        scope.launch {
                            offset.animateTo(0f, BrowserMotion.chromeSpatial(),
                                initialVelocity = -step * BrowserMotion.TAB_SWIPE_VELOCITY_DP_PER_SECOND)
                        }
                    }
                },
            )
        }
        TabSwipe(gesture, Modifier.graphicsLayer { translationX = offset.value.dp.toPx() })
    }
}

/** Bottom address and navigation share one dock; large text gets a full-width address row. */
@Composable
fun CombinedBrowserToolbar(
    canGoBack: Boolean,
    canGoForward: Boolean,
    onBack: () -> Unit,
    onBackLongPress: () -> Unit,
    onForward: () -> Unit,
    onHome: () -> Unit,
    onTabs: () -> Unit,
    tabCount: Int,
    onMenu: () -> Unit,
    modifier: Modifier = Modifier,
    onNewTab: () -> Unit = onTabs,
    swipeTabs: Boolean = false,
    onSwitchTab: (Int) -> Boolean = { false },
    isEditing: Boolean = false,
    isIncognito: Boolean = false,
    progress: @Composable () -> Unit = {},
    address: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    Column(modifier.fillMaxWidth()) {
        progress()
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // Breakpoints use the full dock width, independent of animated editor padding.
            val wide = maxWidth >= 600.dp
            val twoRows = maxWidth < 360.dp || density.fontScale > 1.5f
            val reveal by animateFloatAsState(
                if (isEditing) 0f else 1f, BrowserMotion.chromeSpatial(), visibilityThreshold = 0.001f, label = "dockActions")
            val shown = reveal.coerceIn(0f, 1f)
            val interactive = !isEditing && shown == 1f
            val swipe = rememberTabSwipe(swipeTabs && interactive, onSwitchTab)
            val restingPadding = if (twoRows)
                minOf(8.dp, ((maxWidth - ChromeActionSize * 5) / 2).coerceAtLeast(0.dp))
            else 8.dp
            val sidePadding = lerp(18.dp, restingPadding, shown)
            // Measure at full size so narrowing slots never cut an icon in half.
            val actions = if (interactive) Modifier else {
                val inactive = Modifier.withoutTransitionInput().focusProperties { canFocus = false }
                if (twoRows) {
                    inactive.graphicsLayer { alpha = shown; clip = true }.wrapContentHeight(Alignment.Top, unbounded = true)
                } else {
                    inactive.wrapContentWidth(unbounded = true).graphicsLayer {
                        alpha = shown
                        scaleX = shown
                        scaleY = shown
                    }
                }
            }
            Column(Modifier.padding(horizontal = sidePadding, vertical = 8.dp)) {
                if (twoRows) {
                    // Keep the address field in the same slot when the navigation row folds.
                    address()
                    if (shown > 0f) {
                        Column(Modifier.height((ChromeActionSize + 8.dp) * shown).then(actions)) {
                            Spacer(Modifier.height(8.dp))
                            Row(Modifier.fillMaxWidth().then(swipe.gesture), horizontalArrangement = Arrangement.SpaceBetween) {
                                ChromeButton(R.drawable.ic_ui_back, stringResource(R.string.cd_back), onBack, canGoBack, onBackLongPress)
                                ChromeButton(R.drawable.ic_ui_forward, stringResource(R.string.cd_forward), onForward, canGoForward)
                                ChromeButton(R.drawable.ic_ui_home, stringResource(R.string.cd_home), onHome)
                                TabsButton(tabCount, onTabs, onNewTab, isIncognito, swipe.counter)
                                ChromeButton(R.drawable.ic_ui_menu, stringResource(R.string.cd_menu), onMenu)
                            }
                        }
                    }
                } else Row(
                    Modifier.fillMaxWidth().then(swipe.gesture),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (shown > 0f) {
                        Row(Modifier.width(ChromeActionSize * (if (wide) 3 else 1) * shown).then(actions)) {
                            ChromeButton(R.drawable.ic_ui_back, stringResource(R.string.cd_back), onBack, canGoBack,
                                onBackLongPress)
                            if (wide) {
                                ChromeButton(R.drawable.ic_ui_forward, stringResource(R.string.cd_forward), onForward, canGoForward)
                                ChromeButton(R.drawable.ic_ui_home, stringResource(R.string.cd_home), onHome)
                            }
                        }
                    }
                    Box(Modifier.weight(1f).padding(horizontal = 12.dp * shown)) { address() }
                    if (shown > 0f) {
                        Row(Modifier.width(ChromeActionSize * 2 * shown).then(actions)) {
                            TabsButton(tabCount, onTabs, onNewTab, isIncognito, swipe.counter)
                            ChromeButton(R.drawable.ic_ui_menu, stringResource(R.string.cd_menu), onMenu)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChromeButton(icon: Int, description: String, onClick: () -> Unit, enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null, iconSize: Dp = 24.dp,
    insetFocus: Boolean = false, focusVerticalInset: Dp = 0.dp) {
    ChromeActionButton(onClick, enabled = enabled, onLongClick = onLongClick, insetFocus = insetFocus,
        focusVerticalInset = focusVerticalInset) {
        Icon(painterResource(icon), description, Modifier.size(iconSize),
            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TabsButton(count: Int, onClick: () -> Unit, onNewTab: () -> Unit, isIncognito: Boolean, modifier: Modifier) {
    val label = stringResource(R.string.tabs_count, count) + if (isIncognito) " · " + stringResource(R.string.incognito_badge) else ""
    ChromeActionButton(onClick, Modifier.semantics { contentDescription = label }, onLongClick = onNewTab,
        onLongClickLabel = stringResource(R.string.new_tab_shortcut)) {
        TabCountIcon(count, isIncognito, modifier)
    }
}

@Composable
private fun ChromeActionButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
    insetFocus: Boolean = false,
    focusVerticalInset: Dp = 0.dp,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = Modifier.size(ChromeActionSize).browserFocusRing(CircleShape, enabled, inset = insetFocus,
            verticalInset = focusVerticalInset).clip(CircleShape).then(modifier)
            .browserCombinedClickable(enabled = enabled, onClick = onClick,
                onLongClick = onLongClick, onLongClickLabel = onLongClickLabel),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

/**
 * Bottom navigation bar: back, forward, home, tabs, menu.
 *
 * Bottom rather than top because it is thumb-reachable, matching what the lightweight
 * browsers settle on.
 *
 * The buttons are a local composable rather than MD3 `IconButton` for one reason: back
 * needs a long-press (choosing earlier history), and `IconButton` takes no long-click. Using
 * the same custom button for all keeps the ripple and disabled treatment uniform
 * instead of mixing two button implementations in one row.
 */
@Composable
fun BrowserToolbar(
    canGoBack: Boolean,
    canGoForward: Boolean,
    onBack: () -> Unit,
    onBackLongPress: () -> Unit,
    onForward: () -> Unit,
    onHome: () -> Unit,
    onTabs: () -> Unit,
    tabCount: Int,
    onMenu: () -> Unit,
    modifier: Modifier = Modifier,
    isIncognito: Boolean = false,
    onNewTab: () -> Unit = onTabs,
    swipeTabs: Boolean = false,
    onSwitchTab: (Int) -> Boolean = { false },
) {
    val swipe = rememberTabSwipe(swipeTabs, onSwitchTab)
    Column(modifier = modifier.fillMaxWidth()) {
    HorizontalDivider(
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .then(swipe.gesture),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ToolbarButton(
            icon = R.drawable.ic_ui_back,
            description = R.string.cd_back,
            enabled = canGoBack,
            onClick = onBack,
            onLongClick = onBackLongPress,
        )
        ToolbarButton(
            icon = R.drawable.ic_ui_forward,
            description = R.string.cd_forward,
            enabled = canGoForward,
            onClick = onForward,
        )
        ToolbarButton(
            icon = R.drawable.ic_ui_home,
            description = R.string.cd_home,
            onClick = onHome,
        )
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            TabsButton(tabCount, onTabs, onNewTab, isIncognito, swipe.counter)
        }
        ToolbarButton(
            icon = R.drawable.ic_ui_menu,
            description = R.string.cd_menu,
            onClick = onMenu,
        )
    }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RowScope.ToolbarButton(
    icon: Int,
    description: Int,
    onClick: () -> Unit,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
) {
    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
        ChromeButton(icon, stringResource(description), onClick, enabled, onLongClick)
    }
}

/** Keep the tab count's shape and weight identical in both navigation layouts. */
@Composable
private fun TabCountIcon(count: Int, isIncognito: Boolean, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Box(modifier.defaultMinSize(22.dp, 22.dp)
        .background(if (isIncognito) colors.surfaceContainerHigh else Color.Transparent, MaterialTheme.shapes.extraSmall)
        .border(1.5.dp, colors.onSurface, MaterialTheme.shapes.extraSmall)
        .padding(horizontal = 2.dp), contentAlignment = Alignment.Center) {
        Text(if (count > 99) "99+" else count.toString(), style = MaterialTheme.typography.labelSmall, color = colors.onSurface)
    }
}
