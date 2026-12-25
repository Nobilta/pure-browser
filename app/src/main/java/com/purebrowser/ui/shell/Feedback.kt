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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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

/** Mounted windows own feedback until their exit finishes; only the top one renders it. */
internal class SnackbarWindows {
    private val owners = androidx.compose.runtime.mutableStateListOf<Any>()
    fun attach(owner: Any) { owners.add(owner) }
    fun detach(owner: Any) { owners.remove(owner) }
    fun isTop(owner: Any?) = owners.lastOrNull() === owner
}
internal val LocalSnackbarWindows = staticCompositionLocalOf<SnackbarWindows?> { null }
internal val LocalSnackbarWindowOwner = staticCompositionLocalOf<Any?> { null }

@Composable
internal fun rememberSnackbarWindow(visible: Boolean = true): Any {
    val windows = LocalSnackbarWindows.current
    val owner = remember { Any() }
    androidx.compose.runtime.DisposableEffect(windows, owner, visible) {
        if (visible) windows?.attach(owner)
        onDispose { windows?.detach(owner) }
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
) : SnackbarVisuals {
    override val withDismissAction: Boolean get() = false
    override val duration: SnackbarDuration
        // Ordinary messages use a 2 s base in SwipeDismissSnackbarHost, extended for accessibility;
        // action-bearing messages keep the full 10 s window.
        get() = if (actionLabel != null) SnackbarDuration.Long else SnackbarDuration.Short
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
            if (visibleAction != null) items.removeAll { it.actionLabel == null && !it.important }
        }
        items.addLast(message)
        while (items.count { it.actionLabel == null && !it.important } > maxOrdinary) {
            val dropped = items.firstOrNull { it.actionLabel == null && !it.important } ?: break
            items.remove(dropped)
        }
        return true
    }

    /** Put an interrupted result back before other results; pending actions still go first. */
    fun restoreInterrupted(message: FeedbackMessage) {
        if (message.important && message.actionLabel == null &&
            items.none { it.actionLabel == null && it.message == message.message }) {
            items.addFirst(message)
        }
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
 * SnackbarHost with the swipe-to-dismiss the Material spec describes but the component leaves
 * to the caller. A horizontal drag moves the bar; releasing past 80dp dismisses the current
 * snackbar. Taps still reach the action because the detector waits for horizontal slop.
 */
@Composable
fun SwipeDismissSnackbarHost(
    hostState: SnackbarHostState,
    modifier: Modifier = Modifier,
) {
    if (LocalSnackbarWindows.current?.isTop(LocalSnackbarWindowOwner.current) == false) return
    val current = hostState.currentSnackbarData
    val accessibilityManager = LocalAccessibilityManager.current
    LaunchedEffect(current, accessibilityManager) {
        val data = current ?: return@LaunchedEffect
        // Material 3 only offers 4 s (Short) and 10 s (Long). Ordinary feedback is kept to
        // a 2 s base here; both timers respect the system's recommended reading time.
        if (data.visuals.actionLabel == null) {
            val timeout = accessibilityManager?.calculateRecommendedTimeoutMillis(
                originalTimeoutMillis = FEEDBACK_SHORT_MS,
                containsIcons = false,
                containsText = true,
                containsControls = false,
            ) ?: FEEDBACK_SHORT_MS
            delay(timeout)
            if (hostState.currentSnackbarData === data) data.dismiss()
        }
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
