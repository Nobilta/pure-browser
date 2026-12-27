package com.purebrowser.ui.shell

import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.launch

/** Default half-screen width. The four-column tab grid uses a wider sheet. */
internal val SheetMaxWidth = 640.dp

/**
 * What the mounted route asks the sheet's own surface to be.
 *
 * Published by the container a page mounts and read by the window hosting the whole stack: one
 * sheet is one surface for every route, so a full-screen management page and a half-screen panel
 * cannot each own it.
 */
internal data class SheetChrome(
    val maxWidth: Dp,
    val containerColor: Color,
    /** A half-screen panel can be pulled away; a full-screen page has no drag of its own. */
    val gestures: Boolean,
    val dismissEnabled: Boolean,
)

/**
 * Chrome published per route.
 *
 * Keyed by route key because the page that is leaving is composed alongside the page arriving
 * while a transition runs, and the sheet has to follow the one the user is going to. The page's
 * own close action is kept beside it without being observed: it is a new lambda on every
 * composition, and putting it in the observed state would invalidate the host forever.
 */
internal class SheetChromeState {
    private val byRoute = mutableStateMapOf<Long, SheetChrome>()
    private val dismissals = mutableMapOf<Long, () -> Unit>()

    fun publish(routeKey: Long, chrome: SheetChrome, dismiss: () -> Unit) {
        byRoute[routeKey] = chrome
        dismissals[routeKey] = dismiss
    }

    fun chrome(routeKey: Long?): SheetChrome? = routeKey?.let(byRoute::get)

    fun dismiss(routeKey: Long?): (() -> Unit)? = routeKey?.let(dismissals::get)

    fun dismissEnabled(routeKey: Long?): Boolean = chrome(routeKey)?.dismissEnabled ?: true

    fun retain(keys: Set<Long>) {
        byRoute.keys.filterNot(keys::contains).forEach { byRoute.remove(it) }
        dismissals.keys.filterNot(keys::contains).forEach { dismissals.remove(it) }
    }
}

/** The sheet a route is mounted in, and the key it publishes its chrome under. */
internal class SheetHost(val chrome: SheetChromeState, val routeKey: Long)

internal val LocalSheetHost = compositionLocalOf<SheetHost?> { null }
private val LocalSheetInsets = compositionLocalOf<WindowInsets?> { null }
private val LocalSheetDismissAction = compositionLocalOf<(() -> Unit)?> { null }
private val LocalSheetDismissEnabled = compositionLocalOf { true }

/** True only while the host is taking the route away, so pages do not dismiss a second time. */
internal val LocalSheetExiting = compositionLocalOf { false }

@Composable
internal fun browserSheetInsets(): WindowInsets = LocalSheetInsets.current ?: WindowInsets.safeDrawing

/**
 * The sheet's insets as plain padding. Inside the sheet `windowInsetsPadding` subtracts the top
 * inset Material consumes for its own offset, which moves a page's content while the sheet's
 * height animates.
 */
@Composable
internal fun Modifier.sheetInsetsPadding(
    sides: WindowInsetsSides = WindowInsetsSides.Horizontal + WindowInsetsSides.Top + WindowInsetsSides.Bottom,
): Modifier {
    val insets = browserSheetInsets().only(sides)
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    return absolutePadding(
        left = with(density) { insets.getLeft(density, layoutDirection).toDp() },
        top = with(density) { insets.getTop(density).toDp() },
        right = with(density) { insets.getRight(density, layoutDirection).toDp() },
        bottom = with(density) { insets.getBottom(density).toDp() },
    )
}

/** Close after page-local Back handling or a successful action; callers keep their input guards. */
@Composable
internal fun browserSheetDismiss(): () -> Unit = LocalSheetDismissAction.current ?: {}

@Composable
internal fun browserSheetDismissEnabled(): Boolean = LocalSheetDismissEnabled.current

/**
 * One Material 3 modal sheet for a whole route stack.
 *
 * The component owns the window, the anchors, the drag, the scrim and the exit, so the sheet is
 * never content-sized and a height change animates instead of resizing a window. Everything this
 * app owns — the scrim colour, the surface, the width cap and whether the sheet may be dismissed —
 * is passed in rather than left to the component's defaults.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BrowserSheetWindow(
    sheetState: SheetState,
    chrome: SheetChrome,
    onDismissRequest: () -> Unit,
    hidden: Boolean = false,
    exiting: Boolean = false,
    content: @Composable () -> Unit,
) {
    // Read outside the dialog: older Android versions can report zero system insets inside one.
    // Material's sheet consumes a top inset equal to its own offset, so the values are snapshotted
    // here and applied as plain padding; `windowInsetsPadding` would subtract that offset and move
    // a page's content while the sheet's height animates.
    val density = LocalDensity.current
    val rawInsets = browserSheetInsets()
    val insetLeft = rawInsets.getLeft(density, LayoutDirection.Ltr)
    val insetTop = rawInsets.getTop(density)
    val insetRight = rawInsets.getRight(density, LayoutDirection.Ltr)
    val insetBottom = rawInsets.getBottom(density)
    val contentInsets = remember(insetLeft, insetTop, insetRight, insetBottom) {
        WindowInsets(insetLeft, insetTop, insetRight, insetBottom)
    }
    // §2.5: the scrim is 32% black in light and 48% in dark. Material 3's own default is 32% of
    // this colour in both, which would dim a dark sheet twice.
    val scrim = MaterialTheme.colorScheme.scrim
    // A route publishes its chrome while it composes, one frame after the sheet reads it. Moving
    // the surface on a curve hides that frame instead of letting the width or colour pop.
    val maxWidth by animateDpAsState(chrome.maxWidth, BrowserMotion.contentCross(), label = "sheetMaxWidth")
    val containerColor by animateColorAsState(chrome.containerColor, BrowserMotion.contentCross(), label = "sheetColor")
    val baseMotion = MaterialTheme.motionScheme
    val sheetMotion = remember(baseMotion) { SheetMotionScheme(baseMotion) }
    MaterialTheme(
        colorScheme = MaterialTheme.colorScheme,
        motionScheme = sheetMotion,
        shapes = MaterialTheme.shapes,
        typography = MaterialTheme.typography,
    ) {
        ModalBottomSheet(
            onDismissRequest = onDismissRequest,
            sheetState = sheetState,
            sheetMaxWidth = maxWidth,
            sheetGesturesEnabled = chrome.gestures && chrome.dismissEnabled,
            shape = sheetShape(),
            containerColor = containerColor,
            // The surface colour animates through values the scheme does not name, and an unnamed
            // colour would drop the content colour to the ambient one for a frame.
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 0.dp,
            scrimColor = scrim,
            // The handle is drawn by the container that mounts the page. A custom one still arrives
            // wrapped in Material 3's tooltip and click-to-dismiss, which this app does not have.
            dragHandle = null,
            // Containers and pages apply their own insets; the sheet must not pad them a second time.
            contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
            properties = ModalBottomSheetProperties(
                securePolicy = SecureFlagPolicy.Inherit,
                shouldDismissOnBackPress = true,
                shouldDismissOnClickOutside = chrome.dismissEnabled,
            ),
        ) {
            val window = (LocalView.current.parent as? DialogWindowProvider)?.window
            if (window != null) {
                ApplySheetSystemBars(window)
                SheetWindowHidden(window, hidden)
            }
            var hasExpanded by remember(sheetState) { mutableStateOf(false) }
            if (sheetState.currentValue == SheetValue.Expanded) hasExpanded = true
            // targetValue changes as soon as a drag crosses the dismiss threshold; the gesture
            // can still spring back. Keep snackbar ownership until the sheet is actually hidden.
            val active = !hidden && !exiting && sheetOwnsSnackbar(hasExpanded, sheetState.currentValue, sheetState.targetValue)
            val feedbackOwner = rememberSnackbarWindow(visible = active)
            CompositionLocalProvider(
                LocalSnackbarWindowOwner provides (if (active) feedbackOwner else InactiveSnackbarOwner),
                LocalSheetInsets provides contentInsets,
                content = content,
            )
        }
    }
}

/**
 * The theme's scheme with the two tokens `ModalBottomSheet` reads replaced: `DefaultSpatial` opens
 * the window and settles a released drag, `FastEffects` closes it. Every other token stays the
 * theme's; Material components inside the sheet that read those two follow the sheet.
 */
private class SheetMotionScheme(private val base: MotionScheme) : MotionScheme {
    override fun <T> defaultSpatialSpec(): FiniteAnimationSpec<T> = BrowserMotion.sheetArrive()

    override fun <T> fastEffectsSpec(): FiniteAnimationSpec<T> = BrowserMotion.sheetDepart()

    override fun <T> fastSpatialSpec(): FiniteAnimationSpec<T> = base.fastSpatialSpec()

    override fun <T> slowSpatialSpec(): FiniteAnimationSpec<T> = base.slowSpatialSpec()

    override fun <T> defaultEffectsSpec(): FiniteAnimationSpec<T> = base.defaultEffectsSpec()

    override fun <T> slowEffectsSpec(): FiniteAnimationSpec<T> = base.slowEffectsSpec()
}

/**
 * Keep the route composed while an existing picker receives touches in the Activity.
 *
 * The sheet's own window is what the element picker has to reach through, so it loses focus and
 * touches and stops drawing until the picker is done.
 */
@Composable
private fun SheetWindowHidden(window: Window, hidden: Boolean) {
    DisposableEffect(hidden, window) {
        val flags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        if (hidden) {
            window.addFlags(flags)
            window.decorView.visibility = View.INVISIBLE
        }
        onDispose {
            if (hidden) {
                window.clearFlags(flags)
                window.decorView.visibility = View.VISIBLE
            }
        }
    }
}

/** One sheet shape for both containers, so a container change swaps rounded edges only. */
@Composable
private fun sheetShape(): Shape {
    val extraLarge = MaterialTheme.shapes.extraLarge
    return remember(extraLarge) {
        extraLarge.copy(bottomStart = CornerSize(0.dp), bottomEnd = CornerSize(0.dp))
    }
}

/** §4.8: the handle is 32×4dp in `onSurfaceVariant` at 40%, not Material 3's full-alpha one. */
@Composable
private fun BrowserSheetDragHandle() {
    Box(Modifier.fillMaxWidth().height(22.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(32.dp, 4.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
internal fun sheetOwnsSnackbar(hasExpanded: Boolean, current: SheetValue, target: SheetValue): Boolean =
    !hasExpanded || current != SheetValue.Hidden || target != SheetValue.Hidden

/** The snackbar of the topmost window; it overlays the route instead of extending the sheet. */
@Composable
internal fun BoxScope.SheetSnackbar() {
    val host = LocalSnackbarHostState.current ?: return
    SwipeDismissSnackbarHost(
        hostState = host,
        modifier = Modifier.align(Alignment.BottomCenter)
            .sheetInsetsPadding(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
            .padding(16.dp),
    )
}

/**
 * The page's own body inside a half-screen sheet.
 *
 * The surface stops one gap below the status bar, so a panel never covers it, and its content
 * keeps the horizontal and bottom safe areas.
 */
@Composable
private fun BrowserSheetBody(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    val insets = browserSheetInsets()
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val limit = (maxHeight - with(density) { insets.getTop(density).toDp() } - 16.dp).coerceAtLeast(0.dp)
        Column(
            Modifier.fillMaxWidth().heightIn(max = limit)
                .sheetInsetsPadding(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
                .then(modifier),
        ) {
            BrowserSheetDragHandle()
            content()
        }
    }
}

/**
 * A sheet a page opened on its own, over whatever is already showing.
 *
 * It gets the same Material 3 window as the routed stack, so a picker inside a management page
 * cannot resize or re-dim the page it came from, and its exit is the component's.
 */
@Composable
private fun StandaloneSheet(
    chrome: SheetChrome,
    onDismissRequest: () -> Unit,
    content: @Composable () -> Unit,
) {
    val dismiss by rememberUpdatedState(onDismissRequest)
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    // The sheet state is remembered by the identity of its confirm callback, so a page that turns
    // dismissal off while busy must not hand it a new lambda: that would rebuild the state and
    // drop the sheet back to hidden.
    val dismissAllowed by rememberUpdatedState(chrome.dismissEnabled)
    val confirmValueChange = remember {
        { value: SheetValue -> value != SheetValue.Hidden || dismissAllowed }
    }
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        confirmValueChange = confirmValueChange,
    )
    val close: () -> Unit = {
        if (chrome.dismissEnabled && !closing) {
            closing = true
            scope.launch {
                try {
                    sheetState.hide()
                    if (dismissAllowed && !sheetState.isVisible) dismiss()
                } finally {
                    closing = false
                }
            }
        }
    }
    // A sheet opened by a page has no route host above it to supply the snackbar state. Give it
    // one, so `LocalSnackbarHostState.current?.showSnackbar(...)` inside the sheet is not a
    // silent no-op.
    val fallbackHost = remember { SnackbarHostState() }
    val host = LocalSnackbarHostState.current ?: fallbackHost
    CompositionLocalProvider(
        LocalSheetExiting provides closing,
        LocalSnackbarHostState provides host,
    ) {
        BrowserSheetWindow(
            sheetState = sheetState,
            chrome = chrome,
            // The component asks after its own hide, which a busy page vetoes; a vetoed hide must
            // not close anything.
            onDismissRequest = { if (chrome.dismissEnabled) dismiss() },
            exiting = closing,
            content = {
                CompositionLocalProvider(
                    LocalSheetDismissAction provides close,
                    LocalSheetDismissEnabled provides chrome.dismissEnabled,
                ) {
                    Box(Modifier.fillMaxWidth()) {
                        content()
                        SheetSnackbar()
                    }
                }
            },
        )
    }
}

/** Publish what this container needs from the sheet that hosts it. */
@Composable
private fun PublishSheetChrome(host: SheetHost, chrome: SheetChrome, dismiss: () -> Unit) {
    SideEffect { host.chrome.publish(host.routeKey, chrome, dismiss) }
}

/**
 * A half-screen panel: the handle, the page, and the sheet's own width cap.
 *
 * Mounted inside a routed stack it only publishes what the shared sheet should look like; opened
 * on its own it brings its own sheet.
 */
@Composable
internal fun BrowserBottomSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    dismissEnabled: Boolean = true,
    sheetMaxWidth: Dp = SheetMaxWidth,
    content: @Composable ColumnScope.() -> Unit,
) {
    val chrome = SheetChrome(sheetMaxWidth, containerColor, gestures = true, dismissEnabled = dismissEnabled)
    val host = LocalSheetHost.current
    val dismiss by rememberUpdatedState(onDismissRequest)
    val close: () -> Unit = remember(dismissEnabled) { { if (dismissEnabled) dismiss() } }
    if (host != null) {
        PublishSheetChrome(host, chrome, close)
        CompositionLocalProvider(
            // A sheet opened by this page gets a window of its own.
            LocalSheetHost provides null,
            LocalSheetDismissAction provides close,
            LocalSheetDismissEnabled provides dismissEnabled,
        ) {
            BrowserSheetBody(modifier, content)
        }
    } else {
        StandaloneSheet(chrome, onDismissRequest) { BrowserSheetBody(modifier, content) }
    }
}

/**
 * A full-screen management page: the sheet's whole window, at the window's own width (§2.8).
 *
 * It carries no handle — the page's own header is the only way back — and it keeps the sheet's
 * top corners, because it is still the sheet's surface that reaches the top of the window.
 */
@Composable
internal fun BrowserFullscreenSheet(
    onDismissRequest: () -> Unit,
    dismissEnabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val chrome = SheetChrome(
        maxWidth = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() },
        containerColor = MaterialTheme.colorScheme.surface,
        gestures = false,
        dismissEnabled = dismissEnabled,
    )
    val host = LocalSheetHost.current
    val dismiss by rememberUpdatedState(onDismissRequest)
    val close: () -> Unit = remember(dismissEnabled) { { if (dismissEnabled) dismiss() } }
    if (host != null) {
        PublishSheetChrome(host, chrome, close)
        CompositionLocalProvider(
            LocalSheetHost provides null,
            LocalSheetDismissAction provides close,
            LocalSheetDismissEnabled provides dismissEnabled,
        ) {
            Box(Modifier.fillMaxSize()) { content() }
        }
    } else {
        StandaloneSheet(chrome, onDismissRequest) { Box(Modifier.fillMaxSize()) { content() } }
    }
}
