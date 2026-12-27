package com.purebrowser.ui.shell

import com.purebrowser.ui.components.BrowserTextButton
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job

/**
 * The activity's feedback state, so a dialog-hosted sheet can show the same snackbar.
 *
 * Sheets are separate Dialog windows: a host only in the activity window would sit behind the
 * scrim and a settings confirmation would be invisible. Both hosts observe one state; the visible
 * one is the sheet's while it is open and the activity's afterwards.
 */
val LocalSnackbarHostState = staticCompositionLocalOf<SnackbarHostState?> { null }

/** Sentinel owner for an exiting or hidden overlay so it stops claiming snackbars immediately. */
internal val InactiveSnackbarOwner = Any()

/**
 * Coordinates snackbar visibility across the Activity window and modal Dialog windows
 * (sheets and dialogs) sharing one [SnackbarHostState].
 *
 * - Ordinary transient snackbars (`actionLabel == null && !important`) are dismissed when a
 *   new overlay covers their window or when the overlay that presented them closes, preventing
 *   stale status text from jumping onto overlays or reappearing underneath.
 * - Action-bearing (e.g. Undo) and `important` snackbars always render on the topmost active
 *   window so they are never occluded behind sheets or dialogs, while [SnackbarAutoDismiss]
 *   at the Activity root preserves their remaining display timeout across window handoffs.
 */
internal class SnackbarWindows(val managedTimeout: Boolean = false) {
    private val owners = androidx.compose.runtime.mutableStateListOf<Any>()
    private var presentedData: SnackbarData? = null
    private var presentedOwner: Any? = null
    private var hasPresented: Boolean = false

    fun attach(owner: Any, hostState: SnackbarHostState? = null) {
        if (owner !in owners) owners.add(owner)
        val current = hostState?.currentSnackbarData ?: return
        if (isOrdinary(current) && hasPresented && presentedData === current && presentedOwner !== owner) {
            clearPresented(current)
            current.dismiss()
        }
    }

    fun detach(owner: Any, hostState: SnackbarHostState? = null) {
        owners.remove(owner)
        val current = hostState?.currentSnackbarData
        if (hasPresented && presentedOwner === owner) {
            if (current != null && presentedData === current && isOrdinary(current)) {
                clearPresented(current)
                current.dismiss()
            } else {
                presentedData = null
                presentedOwner = null
                hasPresented = false
            }
        }
    }

    fun markPresented(data: SnackbarData, owner: Any?) {
        if (!hasPresented || presentedData !== data || presentedOwner !== owner) {
            presentedData = data
            presentedOwner = owner
            hasPresented = true
        }
    }

    fun clearIfGone(current: SnackbarData?) {
        if (hasPresented && presentedData !== current) {
            presentedData = null
            presentedOwner = null
            hasPresented = false
        }
    }

    fun isTop(owner: Any?) = owner !== InactiveSnackbarOwner && owners.lastOrNull() === owner

    fun shouldRender(owner: Any?, current: SnackbarData?): Boolean = isTop(owner)

    private fun clearPresented(data: SnackbarData) {
        if (presentedData === data) {
            presentedData = null
            presentedOwner = null
            hasPresented = false
        }
    }

    private fun isOrdinary(data: SnackbarData): Boolean =
        data.visuals.actionLabel == null && (data.visuals as? FeedbackMessage)?.important != true
}
internal val LocalSnackbarWindows = staticCompositionLocalOf<SnackbarWindows?> { null }
internal val LocalSnackbarWindowOwner = staticCompositionLocalOf<Any?> { null }

@Composable
internal fun rememberSnackbarWindow(
    visible: Boolean = true,
    hostState: SnackbarHostState? = LocalSnackbarHostState.current,
): Any {
    val windows = LocalSnackbarWindows.current
    val owner = remember { Any() }
    val currentHost by rememberUpdatedState(hostState)
    androidx.compose.runtime.DisposableEffect(windows, owner, visible) {
        if (visible) windows?.attach(owner, currentHost)
        onDispose {
            if (visible) windows?.detach(owner, currentHost)
        }
    }
    return owner
}


/** One queued message. Actions are never dropped, so an undo cannot starve behind status text. */
internal data class FeedbackMessage(
    override val message: String,
    override val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null,
    /** Results that must remain readable and return if interrupted by an action. */
    val important: Boolean = false,
    /** Optional tab owner for feedback produced by a page that may be replaced before display. */
    val ownerTabId: String? = null,
    /** Optional completion callback invoked with whether the action was clicked. */
    val onDone: ((Boolean) -> Unit)? = null,
) : SnackbarVisuals {
    /** True while an interrupted important message was re-queued and has not finally finished. */
    var requeued: Boolean = false
    override val withDismissAction: Boolean get() = false
    override val duration: SnackbarDuration
        // Handled once by SnackbarAutoDismiss so switching between Activity and Dialog hosts
        // never restarts Material 3's internal short/long dismissal coroutine from zero.
        get() = SnackbarDuration.Indefinite
}

/**
 * The order messages are shown in, independent of Compose.
 *
 * The old implementation dismissed whatever was on screen before showing the next message, which
 * lost both halves of a burst (settings import reports twice) and could throw away an undo that
 * had promised the user ten seconds. This queue keeps the visible message visible and decides
 * what may be dropped instead: duplicates are ignored, a message with an action is never dropped,
 * and ordinary status text is capped while an undo is on screen.
 */
internal class FeedbackQueue(private val maxOrdinary: Int = 3) {
    private val items = ArrayDeque<FeedbackMessage>()

    val size: Int get() = items.size
    fun isEmpty(): Boolean = items.isEmpty()

    fun hasAction(): Boolean = items.any { it.actionLabel != null }

    /**
     * Adds [message], unless it is a duplicate of the visible or the queued one.
     *
     * [visibleMessage] and [visibleAction] describe what the host is showing right now; when that
     * is an action-bearing message, an ordinary newcomer replaces the waiting ordinary slot
     * rather than queueing behind the undo, so the user sees one current status afterwards.
     */
    fun add(
        message: FeedbackMessage,
        visibleMessage: String?,
        visibleAction: String?,
    ): Boolean {
        if (message.actionLabel == null) {
            if (visibleMessage == message.message) return false
            if (items.any { it.actionLabel == null && it.message == message.message }) return false
            if (visibleAction != null) {
                val dropped = items.filter { it.actionLabel == null && !it.important }
                items.removeAll(dropped)
                dropped.forEach { it.onDone?.invoke(false) }
            }
        }
        items.addLast(message)
        while (items.count { it.actionLabel == null && !it.important } > maxOrdinary) {
            val dropped = items.firstOrNull { it.actionLabel == null && !it.important } ?: break
            items.remove(dropped)
            dropped.onDone?.invoke(false)
        }
        return true
    }

    /** Put an interrupted result back before other results; pending actions still go first. */
    fun restoreInterrupted(message: FeedbackMessage): Boolean {
        if (message.important && message.actionLabel == null &&
            items.none { it.actionLabel == null && it.message == message.message }) {
            items.addFirst(message)
            return true
        }
        return false
    }

    fun removeFirst(): FeedbackMessage? {
        val action = items.firstOrNull { it.actionLabel != null }
        if (action != null) {
            items.remove(action)
            return action
        }
        return items.removeFirstOrNull()
    }
}

/**
 * Single auto-dismiss timer for [hostState]. Mounted once at the Activity root when
 * [SnackbarWindows.managedTimeout] is true so opening or closing a sheet/dialog never resets
 * the remaining display time of an active snackbar.
 */
@Composable
internal fun SnackbarAutoDismiss(hostState: SnackbarHostState) {
    val windows = LocalSnackbarWindows.current
    val current = hostState.currentSnackbarData
    val accessibilityManager = LocalAccessibilityManager.current
    LaunchedEffect(current, accessibilityManager) {
        if (current == null) {
            windows?.clearIfGone(null)
            return@LaunchedEffect
        }
        val visuals = current.visuals
        val hasAction = visuals.actionLabel != null
        val baseMillis = when {
            visuals is FeedbackMessage -> if (hasAction) FEEDBACK_LONG_MS else FEEDBACK_SHORT_MS
            visuals.duration == SnackbarDuration.Indefinite -> return@LaunchedEffect
            hasAction -> if (visuals.duration == SnackbarDuration.Short) 4_000L else FEEDBACK_LONG_MS
            else -> FEEDBACK_SHORT_MS
        }
        val timeout = accessibilityManager?.calculateRecommendedTimeoutMillis(
            originalTimeoutMillis = baseMillis,
            containsIcons = false,
            containsText = true,
            containsControls = hasAction,
        ) ?: baseMillis
        delay(timeout)
        if (hostState.currentSnackbarData === current) current.dismiss()
    }
}

/**
 * SnackbarHost with the swipe-to-dismiss the Material spec describes but the component leaves
 * to the caller. A horizontal drag moves the bar; releasing past 80dp dismisses the current
 * snackbar. Taps still reach the action because the detector waits for horizontal slop.
 */
@Composable
fun SwipeDismissSnackbarHost(
    hostState: SnackbarHostState,
    modifier: Modifier = Modifier,
) {
    val windows = LocalSnackbarWindows.current
    val owner = LocalSnackbarWindowOwner.current
    val current = hostState.currentSnackbarData
    if (windows != null && !windows.shouldRender(owner, current)) return
    if (windows != null && current != null) {
        SideEffect { windows.markPresented(current, owner) }
    }
    if (windows == null || !windows.managedTimeout) {
        SnackbarAutoDismiss(hostState)
    }
    SnackbarHost(hostState = hostState, modifier = modifier) { data ->
        // Material keeps the outgoing item alive; its drag must belong to that item too.
        var offsetX by remember(data) { mutableFloatStateOf(0f) }
        val settling = remember(data) { Animatable(0f) }
        val threshold = with(LocalDensity.current) { 80.dp.toPx() }
        val scope = rememberCoroutineScope()
        var settleJob by remember(data) { androidx.compose.runtime.mutableStateOf<Job?>(null) }
        BrowserSnackbar(data, Modifier
            .pointerInput(data, threshold) {
                val velocity = VelocityTracker()
                fun release(cancelled: Boolean) {
                    if (!cancelled && abs(offsetX) >= threshold) data.dismiss()
                    else settleJob = scope.launch {
                        settling.snapTo(offsetX)
                        settling.animateTo(0f, BrowserMotion.resume(),
                            initialVelocity = if (cancelled) 0f else velocity.calculateVelocity().x) {
                            offsetX = value
                        }
                    }
                }
                detectHorizontalDragGestures(
                    onDragStart = { settleJob?.cancel(); velocity.resetTracking() },
                    onHorizontalDrag = { change, delta ->
                        change.consume()
                        velocity.addPosition(change.uptimeMillis, change.position)
                        offsetX += delta
                    },
                    onDragEnd = { release(cancelled = false) },
                    onDragCancel = { release(cancelled = true) },
                )
            }
            .graphicsLayer {
                translationX = offsetX
                alpha = (1f - abs(offsetX) / (threshold * 3f)).coerceIn(0.4f, 1f)
            })
    }
}

/**
 * The app's snackbar: an inverse-surface pill with no shadow and no outline.
 *
 * It is separated from the page by contrast, not by elevation: `inverseSurface` is deep navy on a
 * light theme and bright white on a dark one (14.5:1 against its content colour), so the message
 * reads as a deliberate overlay while the zero-shadow rule keeps the surface hierarchy honest.
 * The stadium shape clamps to half the height, so a plain message and a taller action-bearing one
 * stay the same component.
 */
@Composable
private fun BrowserSnackbar(data: SnackbarData, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val action = data.visuals.actionLabel
    val important = (data.visuals as? FeedbackMessage)?.important == true
    Surface(
        modifier = modifier.widthIn(max = 560.dp),
        shape = CircleShape,
        color = colors.inverseSurface,
        contentColor = colors.inverseOnSurface,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            // The action button used to add its own 40dp minimum, which made the undo message
            // visibly taller than a status message. One 48dp floor, with the button fitting inside
            // it, keeps both readings on the same bar; only a genuinely two-line message grows.
            modifier = Modifier.heightIn(min = 48.dp).padding(
                start = 20.dp,
                top = 8.dp,
                bottom = 8.dp,
                end = if (action == null) 20.dp else 6.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = data.visuals.message,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                maxLines = if (important) Int.MAX_VALUE else 2,
                overflow = if (important) TextOverflow.Clip else TextOverflow.Ellipsis,
            )
            if (action != null) {
                Spacer(Modifier.width(4.dp))
                BrowserTextButton(
                    onClick = { data.performAction() },
                    insetFocus = true,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(action, color = colors.inversePrimary)
                }
            }
        }
    }
}

private const val FEEDBACK_SHORT_MS = 2_000L
private const val FEEDBACK_LONG_MS = 10_000L
