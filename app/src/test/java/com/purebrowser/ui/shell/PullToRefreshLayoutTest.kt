package com.purebrowser.ui.shell

import android.app.Activity
import android.app.Application
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The refresh widget adds its own CircleImageView in the constructor. The page holder must be
 * reachable without assuming which child index it ends up at; in particular before any reset()
 * has called CircleImageView.bringToFront().
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PullToRefreshLayoutTest {
    @Test fun contentHolderIsReachableWithoutRelyingOnChildOrder() {
        val layout = PullToRefreshLayout(RuntimeEnvironment.getApplication())
        assertSame(layout, layout.content.parent)
        assertTrue("the widget should contain its progress view too", layout.childCount >= 2)
        assertTrue((0 until layout.childCount).any { layout.getChildAt(it) === layout.content })
    }

    private val width = 600
    private val height = 1000
    private var nextToken = 0

    /** Drives a real widget through dispatchTouchEvent and records its armed and delivered tokens. */
    private class Harness(val layout: PullToRefreshLayout, val parent: FrameLayout) {
        val tokens = mutableListOf<Any?>()
        var armToken: String? = null
        var downAt = 0L

        fun down(x: Float, y: Float, at: Long = 0L) {
            downAt = at
            send(MotionEvent.ACTION_DOWN, x, y, at)
        }

        fun move(x: Float, y: Float, at: Long = 16L) = send(MotionEvent.ACTION_MOVE, x, y, at)

        fun up(x: Float, y: Float, at: Long = 32L) = send(MotionEvent.ACTION_UP, x, y, at)

        fun cancel(x: Float, y: Float, at: Long = 32L) = send(MotionEvent.ACTION_CANCEL, x, y, at)

        private fun send(action: Int, x: Float, y: Float, at: Long) {
            val time = SystemClock.uptimeMillis() + at
            val ev = MotionEvent.obtain(time, time, action, x, y, 0)
            try { layout.dispatchTouchEvent(ev) } finally { ev.recycle() }
        }

        /** Ends the release (or scale-down) animation the way SwipeRefreshLayout's listener does. */
        fun animationEnds() {
            listener().onRefresh()
        }

        /** Runs the listener only if the widget still believes it is refreshing (mNotify). */
        fun notifyIfPending() {
            val pending = SwipeRefreshLayout::class.java.getDeclaredField("mNotify")
                .apply { isAccessible = true }.getBoolean(layout)
            if (pending) animationEnds()
        }

        private fun listener(): SwipeRefreshLayout.OnRefreshListener {
            val field = SwipeRefreshLayout::class.java.getDeclaredField("mListener")
            field.isAccessible = true
            return field.get(layout) as SwipeRefreshLayout.OnRefreshListener
        }

        val srRefreshing: Boolean
            get() = SwipeRefreshLayout::class.java.getDeclaredField("mRefreshing")
                .apply { isAccessible = true }.getBoolean(layout)
    }

    private fun freshHarness(): Harness {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val parent = FrameLayout(activity)
        activity.setContentView(parent)
        val layout = PullToRefreshLayout(activity)
        parent.addView(layout)
        val harness = Harness(layout, parent)
        layout.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        layout.layout(0, 0, width, height)
        layout.pageScrollsUp = { false }
        layout.arm = { harness.armToken ?: "token-" + (++nextToken) }
        layout.onRefresh = { harness.tokens += it }
        return harness
    }

    /** One valid top pull past the trigger distance, released without ending the animation. */
    private fun Harness.pullPastThreshold() {
        down(300f, 100f)
        for (step in 1..6) move(300f, 100f + step * 60f, 16L + step * 16L)
        up(300f, 460f, 160L)
    }

    private fun Harness.pullAndSettle() {
        pullPastThreshold()
        animationEnds()
    }

    @Test fun validPullDeliversItsTokenOnceAndAllowsAnotherPull() {
        val h = freshHarness()
        val layout = h.layout
        h.armToken = "A"
        h.pullPastThreshold()
        assertTrue("a release past the threshold arms the stock refresh", layout.isRefreshing)
        assertTrue(h.srRefreshing)
        assertTrue("the stock listener does not fire until the animation ends", h.tokens.isEmpty())
        h.animationEnds()
        assertEquals(listOf<Any?>("A"), h.tokens)
        assertFalse(layout.isRefreshing)
        assertFalse(h.srRefreshing)

        h.armToken = "B"
        h.pullAndSettle()
        assertEquals(listOf<Any?>("A", "B"), h.tokens)
    }

    @Test fun cancelPullAfterReleaseClearsTokenAndWidgetAllowsNewPull() {
        val h = freshHarness()
        val layout = h.layout
        h.armToken = "A"
        h.pullPastThreshold()
        assertTrue(layout.isRefreshing)
        layout.cancelPull()
        assertFalse("cancel must clear the widget's refreshing flag", layout.isRefreshing)
        assertFalse("cancel must clear the stock mRefreshing flag", h.srRefreshing)
        h.notifyIfPending()
        assertTrue("the cancelled release must not deliver its token", h.tokens.isEmpty())
        // Even a direct listener invocation after cancellation carries no old target: the
        // browser's reloadFromPull ignores a null token.
        h.animationEnds()
        assertEquals(listOf<Any?>(null), h.tokens)

        h.armToken = "B"
        h.pullAndSettle()
        assertEquals(listOf<Any?>(null, "B"), h.tokens)
    }

    @Test fun horizontalSwipeAfterReleaseCancelsTheReleasedTarget() {
        val h = freshHarness()
        val layout = h.layout
        h.armToken = "A"
        h.pullPastThreshold()
        assertTrue(layout.isRefreshing)

        h.armToken = "B"
        h.down(300f, 400f, 200L)
        h.move(380f, 402f, 220L)
        assertFalse(layout.isRefreshing)
        assertFalse(h.srRefreshing)
        h.up(380f, 402f, 240L)
        h.notifyIfPending()
        assertTrue("the cancelled release must not deliver its token", h.tokens.isEmpty())

        // A horizontal gesture never arms a pull of its own.
        h.down(300f, 400f, 300L)
        h.move(380f, 402f, 320L)
        h.move(300f, 700f, 340L)
        h.up(300f, 700f, 360L)
        h.notifyIfPending()
        assertTrue(h.tokens.isEmpty())

        h.armToken = "C"
        h.pullAndSettle()
        assertEquals(listOf<Any?>("C"), h.tokens)
    }

    @Test fun tapAfterReleaseDoesNotReplaceTheReleasedToken() {
        val h = freshHarness()
        val layout = h.layout
        h.armToken = "A"
        h.pullPastThreshold()
        assertTrue(layout.isRefreshing)

        // An independent tap arms a new token while the release animation is still running.
        h.armToken = "B"
        h.down(300f, 300f, 200L)
        h.up(300f, 300f, 220L)
        assertTrue(layout.isRefreshing)
        h.animationEnds()
        assertEquals(listOf<Any?>("A"), h.tokens)
        assertFalse(layout.isRefreshing)
    }

    @Test fun tapThatOnlyCancelsReleaseDeliversNothing() {
        val h = freshHarness()
        val layout = h.layout
        h.armToken = "A"
        h.pullPastThreshold()
        h.armToken = "B"
        h.down(300f, 300f, 200L)
        h.cancel(300f, 300f, 220L)
        assertFalse(layout.isRefreshing)
        h.notifyIfPending()
        assertTrue(h.tokens.isEmpty())

        h.armToken = "C"
        h.pullAndSettle()
        assertEquals(listOf<Any?>("C"), h.tokens)
    }

    @Test fun disablingAfterReleaseEndsRefreshAndReEnableAllowsPull() {
        val h = freshHarness()
        val layout = h.layout
        h.armToken = "A"
        h.pullPastThreshold()
        assertTrue(layout.isRefreshing)
        layout.isEnabled = false
        assertFalse(layout.isEnabled)
        assertFalse(layout.isRefreshing)
        assertFalse(h.srRefreshing)
        h.notifyIfPending()
        assertTrue("disabling must not deliver the released token", h.tokens.isEmpty())

        layout.isEnabled = true
        h.armToken = "B"
        h.pullPastThreshold()
        assertTrue("re-enabled widget can trigger again", layout.isRefreshing)
        h.animationEnds()
        assertEquals(listOf<Any?>("B"), h.tokens)
    }

    @Test fun disableThenEnableDirectlyEndsRefresh() {
        val h = freshHarness()
        val layout = h.layout
        h.armToken = "A"
        h.pullPastThreshold()
        layout.isEnabled = false
        layout.isEnabled = true
        assertFalse(layout.isRefreshing)
        assertFalse(h.srRefreshing)
        h.notifyIfPending()
        assertTrue(h.tokens.isEmpty())
        h.armToken = "B"
        h.pullAndSettle()
        assertEquals(listOf<Any?>("B"), h.tokens)
    }

    @Test fun detachDuringReleaseClearsStateAndReattachAllowsPull() {
        val h = freshHarness()
        val layout = h.layout
        val parent = h.parent
        assertTrue("the test widget must be attached for detach to fire", layout.isAttachedToWindow)
        h.armToken = "A"
        h.pullPastThreshold()
        assertTrue(layout.isRefreshing)
        parent.removeView(layout)
        assertFalse(layout.isRefreshing)
        assertFalse(h.srRefreshing)
        h.notifyIfPending()
        assertTrue("detaching must not deliver the released token", h.tokens.isEmpty())

        parent.addView(layout)
        h.armToken = "B"
        h.pullAndSettle()
        assertEquals(listOf<Any?>("B"), h.tokens)
    }

    @Test fun lateInnerScrollProbeAfterCancelDoesNotArmOrEnterDrag() {
        val h = freshHarness()
        val layout = h.layout
        var report: ((Boolean) -> Unit)? = null
        layout.innerScrollsUp = { _, _, callback -> report = callback }
        h.armToken = "A"
        h.down(300f, 100f)
        val captured = report
        assertNotNull("the press must probe the page", captured)

        layout.cancelPull()
        captured!!(false)
        h.move(300f, 400f, 40L)
        h.up(300f, 400f, 60L)
        h.notifyIfPending()
        assertTrue("a stale probe result must not arm a pull", h.tokens.isEmpty())
        assertFalse(layout.isRefreshing)

        layout.innerScrollsUp = null
        h.armToken = "B"
        h.pullAndSettle()
        assertEquals(listOf<Any?>("B"), h.tokens)
    }

    @Test fun lateInnerScrollProbeAfterDetachDoesNotArmOrEnterDrag() {
        val h = freshHarness()
        val layout = h.layout
        val parent = h.parent
        assertTrue(layout.isAttachedToWindow)
        var report: ((Boolean) -> Unit)? = null
        layout.innerScrollsUp = { _, _, callback -> report = callback }
        h.armToken = "A"
        h.down(300f, 100f)
        val captured = report
        assertNotNull(captured)

        parent.removeView(layout)
        captured!!(false)
        parent.addView(layout)
        h.move(300f, 400f, 40L)
        h.up(300f, 400f, 60L)
        h.notifyIfPending()
        assertTrue("the detached gesture must not be revived by a late probe", h.tokens.isEmpty())

        layout.innerScrollsUp = null
        h.armToken = "B"
        h.pullAndSettle()
        assertEquals(listOf<Any?>("B"), h.tokens)
    }

    @Test fun lateInnerScrollProbeAfterUpDoesNotArmOrEnterDrag() {
        val h = freshHarness()
        val layout = h.layout
        var report: ((Boolean) -> Unit)? = null
        layout.innerScrollsUp = { _, _, callback -> report = callback }
        h.armToken = "A"
        h.down(300f, 100f)
        val captured = report
        assertNotNull(captured)
        h.up(300f, 100f, 20L)
        captured!!(false)
        h.move(300f, 400f, 40L)
        h.notifyIfPending()
        assertTrue("a probe that lands after UP must not arm a pull", h.tokens.isEmpty())
        assertFalse(layout.isRefreshing)
    }

    @Test fun lateInnerScrollProbeAfterHorizontalTurnDoesNotArmOrEnterDrag() {
        val h = freshHarness()
        val layout = h.layout
        var report: ((Boolean) -> Unit)? = null
        layout.innerScrollsUp = { _, _, callback -> report = callback }
        h.down(300f, 100f)
        val captured = report
        assertNotNull(captured)
        h.move(380f, 102f, 20L)
        captured!!(false)
        h.move(300f, 400f, 40L)
        h.up(300f, 400f, 60L)
        h.notifyIfPending()
        assertTrue("a probe that lands after a horizontal turn must not arm a pull", h.tokens.isEmpty())
        assertFalse(layout.isRefreshing)
    }

    @Test fun turningHorizontalWithinTheSameGestureCancels() {
        val h = freshHarness()
        val layout = h.layout
        h.armToken = "A"
        h.down(100f, 100f)
        for (step in 1..4) h.move(100f, 100f + step * 60f, 16L + step * 16L)
        // Horizontal displacement now dominates the vertical travel since ACTION_DOWN.
        h.move(520f, 340f, 100L)
        h.up(520f, 340f, 120L)
        h.notifyIfPending()
        assertTrue(h.tokens.isEmpty())
        assertFalse(h.srRefreshing)

        h.armToken = "B"
        h.pullAndSettle()
        assertEquals(listOf<Any?>("B"), h.tokens)
    }

    @Test fun pointerDownWithinPullCancels() {
        val h = freshHarness()
        val layout = h.layout
        h.armToken = "A"
        h.down(300f, 100f)
        for (step in 1..4) h.move(300f, 100f + step * 60f, 16L + step * 16L)
        val time = SystemClock.uptimeMillis() + 100L
        val props = arrayOf(
            MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
            MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER },
        )
        val coords = arrayOf(MotionEvent.PointerCoords().apply { x = 300f; y = 340f },
            MotionEvent.PointerCoords().apply { x = 420f; y = 340f })
        val ev = MotionEvent.obtain(time, time, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            2, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
        try { layout.dispatchTouchEvent(ev) } finally { ev.recycle() }
        h.notifyIfPending()
        assertTrue(h.tokens.isEmpty())
        assertFalse(h.srRefreshing)

        h.armToken = "B"
        h.pullAndSettle()
        assertEquals(listOf<Any?>("B"), h.tokens)
    }
}
