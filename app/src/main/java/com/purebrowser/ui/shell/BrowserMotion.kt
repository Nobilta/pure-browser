package com.purebrowser.ui.shell

import android.annotation.SuppressLint
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.abs
import androidx.compose.animation.*
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.grid.LazyGridItemScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** Browser motion: short transitions, existing gesture springs and one surface owner. */
internal object BrowserMotion {
    // ---- Material 3 easing tokens ---------------------------------------------------------
    // The spec's own control points, read off MotionTokens rather than approximated.
    private val StandardDecelerate = CubicBezierEasing(0f, 0f, 0f, 1f)
    private val StandardAccelerate = CubicBezierEasing(.3f, 0f, 1f, 1f)

    /**
     * The spec's `easing.emphasized`, which is also `easing.standard`. Used for a surface that
     * begins and ends on screen, and for the content crossfades.
     */
    private val Standard = CubicBezierEasing(.2f, 0f, 0f, 1f)

    // ---- Material 3 duration tokens, in milliseconds --------------------------------------
    private const val SHORT_2 = 100   // duration.short2
    private const val SHORT_3 = 150
    private const val SHORT_4 = 200

    // ---- Springs, for motion that has to survive being interrupted ------------------------

    /** `spring.*SpatialDamping` with the fast spatial stiffness, and the default one. */
    private const val FOLLOWING_DAMPING = .9f
    private const val FOLLOWING_STIFFNESS = 1400f
    private const val SETTLING_STIFFNESS = 700f

    // ---- The sheet's own window ------------------------------------------------------------
    // Material's own tokens are `spring(0.9, 700)` in and `spring(1.0, 3800)` out.
    private const val SHEET_ARRIVE_STIFFNESS = 450f
    private const val SHEET_DEPART_STIFFNESS = 2200f

    // ---- A sheet page changing height ------------------------------------------------------
    // The top edge keeps one rate whatever the page height, so the time follows the distance.
    // `easing.standard` over a fixed 200ms would spend half of it on a tall page's last tenth.
    private const val SHEET_RESIZE_BASE_MS = 130
    private const val SHEET_RESIZE_MS_PER_DP = .55f
    private const val SHEET_RESIZE_MAX_MS = 450
    private val SheetResize = CubicBezierEasing(0f, 0f, .6f, 1f)

    // ---- Transitions the user asked for ---------------------------------------------------

    /** A page pushing or popping inside one sheet; the direction only flips the travel. */
    fun <T> pageArrive(): FiniteAnimationSpec<T> = tween(180, easing = StandardDecelerate)

    /** Returning to an already visited page needs only a short arrival. */
    fun <T> pageReturn(): FiniteAnimationSpec<T> = tween(140, easing = StandardDecelerate)

    /**
     * A small surface settling into place — a dialog, a floating action button: there is less
     * distance to cover and nothing to read on the way.
     */
    fun <T> localArrive(): FiniteAnimationSpec<T> = tween(120, easing = StandardDecelerate)

    fun <T> localDepart(): FiniteAnimationSpec<T> = tween(SHORT_2, easing = StandardAccelerate)

    /**
     * Same-level content swapping without travelling: a title, a tab's body, an icon that changes
     * meaning. There is no travel to shape, so this is `easing.standard` and short.
     */
    fun <T> contentCross(): FiniteAnimationSpec<T> = tween(SHORT_4, easing = Standard)

    /** The sheet's top edge travelling to another page's height; [deltaDp] is how far it moves. */
    fun <T> sheetResize(deltaDp: Float): FiniteAnimationSpec<T> = tween(
        (SHEET_RESIZE_BASE_MS + deltaDp * SHEET_RESIZE_MS_PER_DP).roundToInt()
            .coerceIn(SHEET_RESIZE_BASE_MS, SHEET_RESIZE_MAX_MS),
        easing = SheetResize,
    )

    /** The sheet window rising and a drag let go settling back: one token drives both, so they cannot be tuned apart. */
    fun <T> sheetArrive(): FiniteAnimationSpec<T> = spring(FOLLOWING_DAMPING, SHEET_ARRIVE_STIFFNESS)

    /** The sheet window leaving, slow enough that a full-height page is seen going rather than just gone. */
    fun <T> sheetDepart(): FiniteAnimationSpec<T> = spring(Spring.DampingRatioNoBouncy, SHEET_DEPART_STIFFNESS)

    /** Small chrome fades that are not the main event: a badge, a load bar. */
    fun <T> chromeFade(): FiniteAnimationSpec<T> = tween(SHORT_3, easing = Standard)

    // ---- Motion a finger or a scroll drives -----------------------------------------------

    /**
     * Recurring chrome that has to keep up with a gesture: the address and tool bars sliding away
     * under a scroll, an overlay arriving at an edge. The spec's fastest spatial spring, because a
     * scroll can reverse it on any frame and it has to carry on rather than restart.
     */
    fun <T> chromeSpatial(): FiniteAnimationSpec<T> = spring(FOLLOWING_DAMPING, FOLLOWING_STIFFNESS)

    /**
     * An animation continuing from where an interrupted one left off, or from a finger letting go.
     * Slower than [chromeSpatial] because these carry more distance: a whole bar, not a chip.
     */
    fun <T> resume(): FiniteAnimationSpec<T> = spring(FOLLOWING_DAMPING, SETTLING_STIFFNESS)

    /** A row appearing in a list the user edits; a fade has no shape worth preserving. */
    fun <T> itemFadeIn(): FiniteAnimationSpec<T> = tween(SHORT_3, easing = Standard)

    fun <T> itemFadeOut(): FiniteAnimationSpec<T> = tween(SHORT_2, easing = Standard)

    // ---- Geometry -----------------------------------------------------------------------

    /** Travel of a pushed page: arriving content starts one step towards the edge. */
    val PAGE_CHANGE_DISTANCE = 24.dp

    const val LOCAL_SCALE = .96f
    val FLOATING_BAR_DISTANCE = 16.dp

    // A single impulse moves only the counter, by about 4dp at the chrome spring's peak.
    const val TAB_SWIPE_VELOCITY_DP_PER_SECOND = 400f

    @Composable
    fun floatingBarEnter(): EnterTransition {
        val distance = with(LocalDensity.current) { FLOATING_BAR_DISTANCE.roundToPx() }
        return fadeIn(localArrive()) + slideInVertically(localArrive()) { distance }
    }

    @Composable
    fun floatingBarExit(): ExitTransition {
        val distance = with(LocalDensity.current) { FLOATING_BAR_DISTANCE.roundToPx() }
        return fadeOut(localDepart()) + slideOutVertically(localDepart()) { distance }
    }
}


/**
 * The item motion for a list the user edits (closing a tab, deleting a download or bookmark).
 * Applying it to every list would animate streamed updates as well, which reads as noise, so only
 * user-managed rows ask for it. Placement is a spring because a row's neighbours are usually still
 * moving when it lands, and the fades are short enough not to lag behind them.
 */
@SuppressLint("ModifierFactoryExtensionFunction") // Modifier.animateItem is a LazyItemScope member extension, so this factory must keep the LazyItemScope receiver.
@Composable
internal fun LazyItemScope.userItemMotion(): Modifier = Modifier.animateItem(
    fadeInSpec = BrowserMotion.itemFadeIn(),
    placementSpec = BrowserMotion.chromeSpatial(),
    fadeOutSpec = BrowserMotion.itemFadeOut(),
)

/** The same motion for editable shortcut cells, including moves across grid rows. */
@SuppressLint("ModifierFactoryExtensionFunction") // Modifier.animateItem is a LazyGridItemScope member extension, so this factory must keep the LazyGridItemScope receiver.
@Composable
internal fun LazyGridItemScope.userItemMotion(): Modifier = Modifier.animateItem(
    fadeInSpec = BrowserMotion.itemFadeIn(),
    placementSpec = BrowserMotion.chromeSpatial(),
    fadeOutSpec = BrowserMotion.itemFadeOut(),
)

/** Still visible while leaving, but no longer an action target. */
internal fun Modifier.withoutTransitionInput(): Modifier =
    clearAndSetSemantics {}.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
        }
    }

/** Routes and their own list/detail panes share the same bottom-anchored transition. */
@Composable
internal fun <T> BrowserPageTransition(
    targetState: T,
    modifier: Modifier = Modifier,
    forward: (T) -> Boolean = { it != null },
    travel: Boolean = true,
    contentKey: (T) -> Any? = { it },
    content: @Composable (T) -> Unit,
) {
    val density = LocalDensity.current
    val sign = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
    val distance = with(density) { BrowserMotion.PAGE_CHANGE_DISTANCE.roundToPx() } * sign
    AnimatedContent(
        targetState = targetState,
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.BottomCenter,
        contentKey = contentKey,
        transitionSpec = {
            val change = when {
                !travel -> fadeIn(BrowserMotion.contentCross()) togetherWith fadeOut(BrowserMotion.contentCross())
                forward(targetState) ->
                    (fadeIn(BrowserMotion.pageArrive()) + slideInHorizontally(BrowserMotion.pageArrive()) { distance })
                        .togetherWith(fadeOut(BrowserMotion.pageArrive()) + slideOutHorizontally(BrowserMotion.pageArrive()) { -distance })
                else ->
                    (fadeIn(BrowserMotion.pageReturn()) + slideInHorizontally(BrowserMotion.pageReturn()) { -distance })
                        .togetherWith(fadeOut(BrowserMotion.pageReturn()) + slideOutHorizontally(BrowserMotion.pageReturn()) { distance })
            }
            change.using(SizeTransform(clip = true) { initial, target ->
                BrowserMotion.sheetResize(with(density) { abs(target.height - initial.height).toDp().value })
            })
        },
    ) { page ->
        // The outgoing page is still drawn, but its actions no longer belong to the visible page.
        val input = if (transition.targetState == EnterExitState.PostExit) {
            Modifier.withoutTransitionInput()
        } else Modifier
        Box(input, propagateMinConstraints = true) { content(page) }
    }
}
