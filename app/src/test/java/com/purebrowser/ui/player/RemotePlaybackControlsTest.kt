package com.purebrowser.ui.player

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.purebrowser.dlna.AvTransport
import com.purebrowser.dlna.DlnaDevice
import com.purebrowser.ui.theme.PureBrowserTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A drag interrupted by disable or a device change never commits the stale draft. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h900dp-mdpi")
class RemotePlaybackControlsTest {
    private val first = DlnaDevice("usn-1", "Living room", "Acme", "http://127.0.0.1/control/1", null)
    private val second = DlnaDevice("usn-2", "Bedroom", "Acme", "http://127.0.0.1/control/2", null)

    private class Fixture {
        val scheduler = TestCoroutineScheduler()
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler) + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val view = ComposeView(controller.get())
        var device by mutableStateOf<DlnaDevice?>(null)
        var playback by mutableStateOf<AvTransport.PlaybackStatus?>(null)
        var busy by mutableStateOf(false)
        var revision by mutableStateOf(0L)
        val seeks = mutableListOf<Pair<String, Long>>()
        val volumes = mutableListOf<Int>()

        init {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            view.setContent {
                PureBrowserTheme {
                    CompositionLocalProvider(LocalDensity provides Density(1f, 1f)) {
                        val d = device
                        if (d != null) RemotePlaybackControls(
                            device = d, playback = playback, unavailable = false, busy = busy,
                            onPause = {}, onResume = {}, onStop = {},
                            onVolume = { volumes += it }, onSeek = { seeks += d.controlUrl to it }, onSkip = {},
                            onRefresh = {}, onDisconnect = {}, playbackRevision = revision,
                        )
                    }
                }
            }
            controller.get().setContentView(view)
        }

        fun frame() {
            repeat(4) {
                scheduler.runCurrent()
                Snapshot.sendApplyNotifications()
                scheduler.runCurrent()
                clock.sendFrame(scheduler.currentTime * 1_000_000L)
                scheduler.runCurrent()
            }
            shadowOf(Looper.getMainLooper()).idle()
            view.forceLayout()
            view.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 360, 900)
        }

        fun nodes(): List<SemanticsNode> {
            val root = (view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode
            fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
            return all(root)
        }

        fun slider(description: String): SemanticsNode = nodes().single { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it == description } == true
        }

        /** Uses the real Android/Compose pointer-input path, not the semantics draft action. */
        fun drag(slider: SemanticsNode, fromPercent: Float, toPercent: Float, release: Boolean = true) {
            val bounds = slider.boundsInRoot
            check(bounds.width > 0f && bounds.height > 0f) { "Slider has no touch bounds: $bounds" }
            val downAt = SystemClock.uptimeMillis()
            fun send(action: Int, percent: Float, elapsedMs: Long): Boolean {
                val event = MotionEvent.obtain(downAt, downAt + elapsedMs, action,
                    bounds.left + bounds.width * percent / 100f, bounds.center.y, 0)
                return try { view.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            check(send(MotionEvent.ACTION_DOWN, fromPercent, 0L)) { "Slider did not receive ACTION_DOWN" }
            repeat(6) { index ->
                val step = index + 1
                send(MotionEvent.ACTION_MOVE, fromPercent + (toPercent - fromPercent) * step / 6,
                    step * 16L)
                frame()
            }
            if (release) {
                send(MotionEvent.ACTION_UP, toPercent, 112L)
                frame()
            }
        }

        fun close() {
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            scheduler.runCurrent()
            controller.pause().stop().destroy()
        }
    }

    @Test fun disablingDuringADragDropsTheDraftAndDoesNotCommitOldValue() {
        val f = Fixture()
        try {
            f.device = first
            f.playback = AvTransport.PlaybackStatus("PLAYING", 30, 100)
            f.frame()
            val label = f.nodes().mapNotNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull() }
                .first { it.contains("30") }
            val slider = f.slider(label)
            // Hold a real drag without ACTION_UP: the draft moves, but no seek can commit yet.
            f.drag(slider, 30f, 80f, release = false)
            val dragged = f.slider(label).config[SemanticsProperties.ProgressBarRangeInfo].current
            assertTrue("real drag must move the draft beyond 30s, got $dragged", dragged > 30f)
            assertTrue("an unfinished drag must not commit", f.seeks.isEmpty())

            // Controls become disabled (busy) while the pointer is still down: nothing is committed.
            f.busy = true
            f.frame()
            assertTrue(f.seeks.isEmpty())
            assertEquals(30f, f.slider(label).config[SemanticsProperties.ProgressBarRangeInfo].current, 0.01f)

            // Controls return with a fresh device report: the thumb follows the device, not the old draft.
            f.playback = AvTransport.PlaybackStatus("PLAYING", 40, 100)
            f.revision++
            f.busy = false
            f.frame()
            val updated = f.nodes().mapNotNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull() }
                .first { it.contains("00:40") }
            assertEquals(40f, f.slider(updated).config[SemanticsProperties.ProgressBarRangeInfo].current, 0.01f)
            assertTrue("stale draft must not be committed", f.seeks.isEmpty())
        } finally { f.close() }
    }

    @Test fun changingDeviceDuringADragResetsDraftAndFollowsNewDevice() {
        val f = Fixture()
        try {
            f.device = first
            f.playback = AvTransport.PlaybackStatus("PLAYING", 30, 100)
            f.frame()
            val label = f.nodes().mapNotNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull() }
                .first { it.contains("30") }
            f.drag(f.slider(label), 30f, 80f, release = false)
            val dragged = f.slider(label).config[SemanticsProperties.ProgressBarRangeInfo].current
            assertTrue("real drag must move the draft beyond 30s, got $dragged", dragged > 30f)
            assertTrue("the old device must not receive an unfinished drag", f.seeks.isEmpty())

            // Switch while the first pointer is still down. The revision effect alone cannot clear
            // a dragging draft; the device-key effect must cancel it without committing the old value.
            f.device = second
            f.playback = AvTransport.PlaybackStatus("PLAYING", 65, 100)
            f.revision++
            f.frame()
            val newLabel = f.nodes().mapNotNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull() }
                .first { it.contains("01:05") }
            assertEquals(65f, f.slider(newLabel).config[SemanticsProperties.ProgressBarRangeInfo].current, 0.01f)
            assertTrue(f.seeks.isEmpty())

            // A real second drag must reach onValueChangeFinished and commit through the callback
            // belonging to the new device. There is deliberately no draft-only fallback: if this
            // Robolectric environment cannot deliver touch, the assertions below fail instead of
            // claiming that the commit path was verified.
            f.drag(f.slider(newLabel), 65f, 85f)
            val seek = f.seeks.single()
            assertEquals(second.controlUrl, seek.first)
            assertTrue("second drag should seek beyond 65s, got ${seek.second}", seek.second > 65)
            assertEquals(seek.second.toFloat(),
                f.slider(newLabel).config[SemanticsProperties.ProgressBarRangeInfo].current, 1f)
            assertFalse(f.seeks.any { it.first == first.controlUrl })
            assertFalse(f.busy)
        } finally { f.close() }
    }
}
