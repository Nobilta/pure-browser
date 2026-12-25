package com.purebrowser.ui.devtools

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.purebrowser.ui.shell.LocalSheetHost
import com.purebrowser.ui.shell.SheetChromeState
import com.purebrowser.ui.shell.SheetHost
import com.purebrowser.ui.theme.PureBrowserTheme
import androidx.compose.runtime.BroadcastFrameClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import java.time.Duration

/** Deterministic frame clock + manual Recomposer for developer-tools Compose checks in Robolectric. */
internal class DevtoolsComposeHarness(
    width: Int = 640,
    height: Int = 1000,
) {
    private val scheduler = TestCoroutineScheduler()
    private val clock = BroadcastFrameClock()
    private val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler) + clock)
    private val recomposer = Recomposer(scope.coroutineContext)
    val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    val view = ComposeView(activity.get())
    private val widthPx = width
    private val heightPx = height

    init {
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        view.setParentCompositionContext(recomposer)
    }

    fun setContent(content: @Composable () -> Unit) {
        view.setContent {
            PureBrowserTheme {
                CompositionLocalProvider(LocalSheetHost provides SheetHost(SheetChromeState(), 1L)) {
                    content()
                }
            }
        }
        activity.get().setContentView(view)
        frame()
    }

    fun frame() {
        scheduler.advanceTimeBy(16)
        scheduler.runCurrent()
        Snapshot.sendApplyNotifications()
        scheduler.runCurrent()
        clock.sendFrame(scheduler.currentTime * 1_000_000L)
        scheduler.runCurrent()
        Snapshot.sendApplyNotifications()
        shadowOf(Looper.getMainLooper()).idle()
        // The Compose child can otherwise reuse its previous measurement under identical
        // constraints while the manual frame clock is driving lazy content.
        view.getChildAt(0)?.forceLayout()
        view.forceLayout()
        view.measure(View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, widthPx, heightPx)
        scheduler.runCurrent()
        shadowOf(Looper.getMainLooper()).idle()
        Snapshot.sendApplyNotifications()
    }

    fun advance(millis: Long) {
        scheduler.advanceTimeBy(millis)
        frame()
    }

    fun awaitTrue(steps: Int = 80, predicate: () -> Boolean): Boolean {
        repeat(steps) {
            advance(50)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5))
            scheduler.runCurrent()
            Snapshot.sendApplyNotifications()
            if (predicate()) {
                frame()
                return true
            }
            Thread.sleep(10)
        }
        return predicate()
    }

    fun nodes(): List<SemanticsNode> {
        frame()
        val result = mutableListOf<SemanticsNode>()
        fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
        fun walk(target: View) {
            if (target is ViewRootForTest) result += all(target.semanticsOwner.unmergedRootSemanticsNode)
            if (target is ViewGroup) for (i in 0 until target.childCount) walk(target.getChildAt(i))
        }
        walk(view)
        ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView?.let(::walk)
        return result
    }

    fun subtreeText(node: SemanticsNode): String = buildString {
        node.config.getOrNull(SemanticsProperties.Text)?.forEach { append(it.text) }
        node.children.forEach { append(' ').append(subtreeText(it)) }
    }

    fun hasText(fragment: String): Boolean = nodes().any { subtreeText(it).contains(fragment) }

    fun findClickable(label: String, last: Boolean = false): SemanticsNode {
        val matches = nodes().filter { node ->
            node.config.contains(SemanticsActions.OnClick) && subtreeText(node).contains(label)
        }
        check(matches.isNotEmpty()) { "No clickable node with label '$label'" }
        return if (last) matches.last() else matches.first()
    }

    fun close() {
        view.disposeComposition()
        recomposer.cancel()
        scope.cancel()
        scheduler.runCurrent()
        activity.pause().stop().destroy()
    }
}
