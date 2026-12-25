package com.purebrowser.ui.shell

import android.content.Context
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import kotlin.math.abs

/**
 * A [SwipeRefreshLayout] used over the page WebView.
 *
 * The stock view begins a drag on any downward touch-slop movement, keeps it when another finger
 * arrives, and only asks whether the main document can scroll up. A pull candidate here is
 * single-finger, downward-dominant, and only armed while the page was already at its top when the
 * finger went down. Before the widget may start dragging, the touched point is hit-tested in the
 * page for an inner `overflow: auto/scroll` box that can still scroll up, so such a list keeps its
 * own drag. An iframe or a pinch-zoomed viewport is treated the same way because the coarse
 * hit-test cannot resolve them. The check is a single `evaluateJavascript` at ACTION_DOWN, not a
 * listener in the page.
 *
 * The widget still owns the indicator, the default overscroll target and the release animation.
 */
internal class PullToRefreshLayout(context: Context) : SwipeRefreshLayout(context) {
    /**
     * The stable page holder. The refresh widget adds its own CircleImageView in its constructor,
     * so the holder must not be reached by child index.
     */
    val content: FrameLayout = FrameLayout(context)

    /** True while the page itself can still scroll up (`WebView.canScrollVertically(-1)`). */
    var pageScrollsUp: () -> Boolean = { false }

    /**
     * Reports whether the page should keep this gesture: the view-relative point lies in an inner
     * scroller that can still scroll up, or in a region this hit-test cannot resolve (an iframe or
     * a pinch-zoomed viewport). A null probe treats the point as ordinary page content.
     */
    var innerScrollsUp: ((x: Float, y: Float, report: (Boolean) -> Unit) -> Unit)? = null

    /** Captures the page identity at ACTION_DOWN; null keeps this gesture out of the widget. */
    var arm: () -> Any? = { null }

    /** Receives the token captured at ACTION_DOWN once the release reaches the trigger distance. */
    var onRefresh: (Any?) -> Unit = {}

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var startedAtTop = false
    private var horizontal = false
    private var multiTouch = false
    private var checkingInnerScroll = false
    private var innerScroll = false
    private var gestureActive = false
    private var gestureSerial = 0
    private var gestureToken: Any? = null
    private var pendingRefresh: Any? = null
    private var pendingDown: MotionEvent? = null
    private var bypass = false

    init {
        addView(content, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setOnChildScrollUpCallback { _, _ -> blocksPull() }
        setOnRefreshListener {
            val token = pendingRefresh
            pendingRefresh = null
            // The release hand-off is the page's existing loading progress, not the pull spinner.
            isRefreshing = false
            onRefresh(token)
        }
    }

    private fun blocksPull(): Boolean =
        if (bypass) false
        else !isEnabled || multiTouch || horizontal || !startedAtTop || gestureToken == null ||
            checkingInnerScroll || innerScroll || pageScrollsUp()

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                horizontal = false
                multiTouch = ev.pointerCount > 1
                innerScroll = false
                checkingInnerScroll = false
                startedAtTop = !pageScrollsUp()
                gestureActive = true
                gestureSerial++
                reconcilePendingDown()
                gestureToken = if (isEnabled && startedAtTop && !multiTouch) arm() else null
                val probe = innerScrollsUp
                if (gestureToken != null && probe != null) {
                    checkingInnerScroll = true
                    pendingDown = MotionEvent.obtain(ev)
                    val serial = gestureSerial
                    probe(ev.x, ev.y) { result ->
                        if (serial != gestureSerial || !gestureActive || multiTouch || horizontal ||
                            !checkingInnerScroll) return@probe
                        checkingInnerScroll = false
                        if (result) {
                            innerScroll = true
                            gestureToken = null
                        } else {
                            // The original DOWN also initialises the widget's pointer bookkeeping.
                            requestDisallowInterceptTouchEvent(false)
                            pendingDown?.let { down ->
                                @Suppress("DEPRECATION")
                                super.onInterceptTouchEvent(down)
                            }
                        }
                        reconcilePendingDown()
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> if (!horizontal && !multiTouch) {
                val dx = abs(ev.x - downX)
                val dy = abs(ev.y - downY)
                if (dx > touchSlop && dx > dy) {
                    horizontal = true
                    gestureSerial++
                    gestureToken = null
                    checkingInnerScroll = false
                    reconcilePendingDown()
                    // If the pull already captured the gesture, drop it now: a horizontal turn must
                    // not leave the spinner up or keep a stale drag for the widget.
                    cancelCandidate()
                }
                // A page at its top may not keep this parent out while a pull is still a candidate;
                // once an inner scroller was found (or the gesture is horizontal) its own handling stays.
                if (!horizontal && !innerScroll && !checkingInnerScroll && gestureToken != null) {
                    requestDisallowInterceptTouchEvent(false)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                multiTouch = true
                gestureSerial++
                gestureToken = null
                checkingInnerScroll = false
                reconcilePendingDown()
                cancelCandidate()
            }
            MotionEvent.ACTION_UP -> {
                val wasRefreshing = isRefreshing
                val handled = super.dispatchTouchEvent(ev)
                // Only the release that crossed the threshold owns the pending token. A tap
                // arriving while the release animation runs must not replace that target.
                if (!wasRefreshing && isRefreshing) pendingRefresh = gestureToken
                finishGesture()
                return handled
            }
            MotionEvent.ACTION_CANCEL -> {
                finishGesture()
                // The stock widget returns from ACTION_CANCEL without releasing its drag state.
                cancelCandidate()
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /** Immediately drops an in-flight pull and hides the indicator. */
    fun cancelPull() {
        gestureSerial++
        pendingRefresh = null
        gestureToken = null
        horizontal = false
        multiTouch = false
        startedAtTop = false
        gestureActive = false
        checkingInnerScroll = false
        innerScroll = false
        reconcilePendingDown()
        cancelCandidate()
    }

    /** Disabling (for example the setting switched off) also ends any released refresh. */
    override fun setEnabled(enabled: Boolean) {
        if (!enabled) cancelPull()
        super.setEnabled(enabled)
    }

    /** A detached widget cannot finish its release animation, so drop any pending refresh. */
    override fun onDetachedFromWindow() {
        cancelPull()
        super.onDetachedFromWindow()
    }

    private fun finishGesture() {
        gestureActive = false
        horizontal = false
        multiTouch = false
        startedAtTop = false
        checkingInnerScroll = false
        innerScroll = false
        gestureToken = null
        reconcilePendingDown()
    }

    private fun reconcilePendingDown() {
        pendingDown?.recycle()
        pendingDown = null
    }

    /** Resets the widget's private drag state and snaps the indicator away without animation. */
    private fun cancelCandidate() {
        // Drop the released target first and end the widget's refreshing state before disabling:
        // setEnabled(false) only resets the animation (never mRefreshing), which would otherwise
        // stay stuck true and ignore every later pull.
        pendingRefresh = null
        if (isRefreshing) isRefreshing = false
        val wasEnabled = isEnabled
        val cancel = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        bypass = true
        try {
            // With `bypass` the scroll-up callback reports false, so the widget's own guard lets
            // this ACTION_CANCEL reach the branch that clears mIsBeingDragged/mActivePointerId.
            @Suppress("DEPRECATION")
            super.onInterceptTouchEvent(cancel)
            if (wasEnabled) super.setEnabled(false)
        } finally {
            bypass = false
            cancel.recycle()
        }
        if (wasEnabled) super.setEnabled(true)
    }
}
