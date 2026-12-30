package com.purebrowser.ui.shell

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier

/** The route stack owns navigation; a presentation owns callbacks from one mounted sheet. */
internal class BrowserSheetNavigation {
    enum class Destination {
        MENU, CAST, TABS, BOOKMARKS, HISTORY, DOWNLOADS, SETTINGS,
        SITE_SETTINGS, DEVELOPER_TOOLS, QR_SCANNER, TRANSLATION, MORE_TOOLS,
        PASSWORDS, USER_SCRIPTS, FILTER_SETTINGS, READER_SPEECH, CLOUD_SYNC,
    }

    data class Route(val key: Long, val destination: Destination)

    // Intentionally uses reference equality. Returning to a parent creates a new
    // presentation even though its saved scroll/category state keeps the same route key.
    class Presentation internal constructor(val route: Route, val forward: Boolean) {
        val destination get() = route.destination
    }

    private data class State(val routes: List<Route>, val current: Presentation?)
    private var state by mutableStateOf(State(emptyList(), null))
    private var nextKey = 0L

    val routes get() = state.routes
    val current get() = state.current

    fun isCurrent(owner: Presentation?) = owner != null && current === owner

    fun open(destination: Destination) {
        if (routes.size == 1 && current?.destination == destination) return
        show(listOf(Route(nextKey++, destination)))
    }

    fun push(owner: Presentation, destination: Destination): Boolean {
        if (!isCurrent(owner) || destination == Destination.MENU ||
            owner.destination == destination) return false
        val allowed = when (owner.destination) {
            Destination.MENU -> routes.size == 1
            // Settings management pages share this window and return to the saved settings page.
            Destination.SETTINGS -> destination in SETTINGS_CHILDREN && routes.size == 2
            Destination.MORE_TOOLS -> routes.size == 2 &&
                destination in TOOL_CHILDREN
            else -> false
        }
        if (!allowed) return false
        show(routes + Route(nextKey++, destination))
        return true
    }

    /** Called by toolbar Back, system Back, outside taps and swipe dismissal alike. */
    fun back(owner: Presentation): Boolean {
        if (!isCurrent(owner)) return false
        show(routes.dropLast(1), forward = false)
        return true
    }

    /** An action opening a webpage leaves the entire menu hierarchy. */
    fun close(owner: Presentation): Boolean {
        if (!isCurrent(owner)) return false
        clear()
        return true
    }

    fun clear() = show(emptyList())

    fun restore(savedRoutes: List<Route>) {
        // Saved state is local but may come from an older version or malformed Bundle.
        val shapeValid = when (savedRoutes.size) {
            0, 1 -> true
            2 -> savedRoutes.first().destination == Destination.MENU &&
                savedRoutes.last().destination != Destination.MENU
            // Three-level stacks: a settings child or a tool opened from More tools.
            3 -> savedRoutes[0].destination == Destination.MENU &&
                ((savedRoutes[1].destination == Destination.SETTINGS &&
                    savedRoutes[2].destination in SETTINGS_CHILDREN) ||
                    (savedRoutes[1].destination == Destination.MORE_TOOLS &&
                        savedRoutes[2].destination in TOOL_CHILDREN))
            else -> false
        }
        val valid = shapeValid &&
            savedRoutes.all { it.key >= 0 && it.key < Long.MAX_VALUE } &&
            savedRoutes.map { it.key }.distinct().size == savedRoutes.size &&
            savedRoutes.map { it.destination }.distinct().size == savedRoutes.size
        val restored = savedRoutes.takeIf { valid }.orEmpty()
        nextKey = (restored.maxOfOrNull { it.key } ?: -1L) + 1
        show(restored)
    }

    private fun show(routes: List<Route>, forward: Boolean = true) {
        state = State(routes, routes.lastOrNull()?.let { Presentation(it, forward) })
    }

    private companion object {
        val TOOL_CHILDREN = setOf(Destination.QR_SCANNER, Destination.DEVELOPER_TOOLS, Destination.USER_SCRIPTS)
        val SETTINGS_CHILDREN = setOf(Destination.TRANSLATION, Destination.PASSWORDS,
            Destination.USER_SCRIPTS, Destination.FILTER_SETTINGS, Destination.CLOUD_SYNC)
    }
}

/**
 * One Material 3 sheet survives route changes; only the visible page changes inside it.
 *
 * The component owns the sheet's window, so the stack is a content change rather than a window
 * change: a pushed page arrives through [AnimatedContent], whose size transform moves the sheet's
 * top edge while the bottom stays put, and the window never resizes or re-dims. A page's own Back
 * is handled inside the sheet, before the component's own dismissal.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BrowserSheetHost(
    navigation: BrowserSheetNavigation,
    snackbarHostState: SnackbarHostState? = null,
    hidden: Boolean = false,
    onDismissStack: () -> Unit,
    content: @Composable (BrowserSheetNavigation.Presentation) -> Unit,
) {
    val savedState = rememberSaveableStateHolder()
    val current = navigation.current

    // The page that is leaving stays composed while the sheet hides, so the exit shows a real page.
    var shown by remember { mutableStateOf<BrowserSheetNavigation.Presentation?>(null) }
    if (current != null) shown = current

    val chrome = remember { SheetChromeState() }
    // The sheet state is remembered by identity of its confirm callback, so that callback has to
    // be remembered too: a fresh lambda each composition would rebuild the state every frame.
    val confirmValueChange = remember(chrome, navigation) {
        { value: SheetValue ->
            value != SheetValue.Hidden || chrome.dismissEnabled(navigation.current?.route?.key)
        }
    }
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        confirmValueChange = confirmValueChange,
    )
    val mounted = shown
    LaunchedEffect(current) {
        if (current == null) {
            if (mounted != null) {
                sheetState.hide()
                shown = null
            }
        } else if (sheetState.hasExpandedState) {
            // A page answered Back without leaving the stack, or a reopen interrupted the hide:
            // once that animation is cancelled targetValue reports the nearest anchor, so a
            // surface still close to its open position looks expanded and would freeze there.
            sheetState.show()
        }
    }

    // Saved state and published chrome are released only once nothing displays that route any more.
    val knownKeys = remember { mutableSetOf<Long>() }
    val retained = navigation.routes.map { it.key }.toSet() + setOfNotNull(mounted?.route?.key)
    SideEffect {
        (knownKeys - retained).forEach(savedState::removeState)
        knownKeys.clear()
        knownKeys.addAll(retained)
        chrome.retain(retained)
    }

    if (mounted != null) {
        // A route publishes its chrome while it composes, which is a frame after the sheet first
        // reads it; the last known chrome is what the page being replaced was showing.
        val published = chrome.chrome(mounted.route.key)
        val defaultChrome = SheetChrome(SheetMaxWidth, MaterialTheme.colorScheme.surfaceContainer, true, true)
        val lastChrome = remember { mutableStateOf(defaultChrome) }
        SideEffect { if (published != null && published != lastChrome.value) lastChrome.value = published }
        val effectiveSnackbarHost = snackbarHostState ?: LocalSnackbarHostState.current
        CompositionLocalProvider(LocalSnackbarHostState provides effectiveSnackbarHost) {
            BrowserSheetWindow(
                sheetState = sheetState,
                chrome = published ?: lastChrome.value,
                // The component asks after its own hide, which a busy page vetoes; a vetoed hide must
                // not close anything. When it did hide, a stack that is still open cannot be answered
                // by a single page's Back, so dismissing the sheet closes the whole hierarchy; at its
                // root the page answers for itself.
                onDismissRequest = {
                    val key = navigation.current?.route?.key
                    when {
                        !chrome.dismissEnabled(key) -> Unit
                        navigation.routes.size > 1 -> onDismissStack()
                        else -> chrome.dismiss(key)?.invoke()
                    }
                },
                hidden = hidden,
                exiting = navigation.current == null,
            ) {
                SheetRoutes(navigation, mounted, chrome, savedState, content)
            }
        }
    }
}

/**
 * The route stack inside the sheet.
 *
 * A pushed page arrives from the right and a returning one from the left, each with a fade, and
 * the container's size transform moves the sheet's top edge so the bottom edge stays anchored. An
 * inner Back commits on release; it has no gesture-driven preview.
 */
@Composable
private fun SheetRoutes(
    navigation: BrowserSheetNavigation,
    mounted: BrowserSheetNavigation.Presentation,
    chrome: SheetChromeState,
    savedState: SaveableStateHolder,
    content: @Composable (BrowserSheetNavigation.Presentation) -> Unit,
) {
    // An inner Back is handled before the sheet's own dismissal, and only while the page allows
    // any dismissal at all. The component still owns closing the sheet itself.
    val innerBack = navigation.routes.size > 1 &&
        chrome.dismissEnabled(navigation.current?.route?.key)
    BackHandler(enabled = innerBack) {
        navigation.current?.route?.key?.let { chrome.dismiss(it)?.invoke() }
    }

    Box(Modifier.fillMaxWidth()) {
        BrowserPageTransition(
            targetState = mounted,
            forward = { it.forward },
            contentKey = { it.route.key },
        ) { presentation ->
            val host = remember(chrome, presentation.route.key) {
                SheetHost(chrome, presentation.route.key)
            }
            CompositionLocalProvider(
                LocalSheetExiting provides (navigation.current == null),
                LocalSheetHost provides host,
            ) {
                // Stable keys restore parent state without hidden dialogs or stale Back callbacks.
                key(presentation.route.key) {
                    savedState.SaveableStateProvider(presentation.route.key) { content(presentation) }
                }
            }
        }
        SheetSnackbar()
    }
}

/** Only consecutive Back presses on the browser itself may confirm an exit. */
internal class BrowserExitConfirmation(private val windowMillis: Long) {
    private var previousPress: Long? = null

    fun reset() { previousPress = null }

    fun onBack(now: Long): Boolean {
        val previous = previousPress
        previousPress = now
        return previous != null && now - previous in 0 until windowMillis
    }
}
