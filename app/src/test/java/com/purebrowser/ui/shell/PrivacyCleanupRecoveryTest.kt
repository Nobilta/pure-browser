package com.purebrowser.ui.shell

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.purebrowser.R
import com.purebrowser.privacy.ClearDataRequest
import com.purebrowser.privacy.ClearDataType
import com.purebrowser.privacy.PrivacyMode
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
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h720dp-mdpi")
class PrivacyCleanupRecoveryTest {
    @Test fun aFailureThatArrivesBeforeTheNextFrameReplacesTheOldSubDialog() = ui { fixture ->
        fixture.render(PrivacyMode.Recovery.SCOPE)
        assertTrue(fixture.hasText(R.string.exit_scope_damaged))
        fixture.click(R.string.choose_clear_scope)
        assertTrue(fixture.hasText(R.string.clear_data_title))

        // Retry fails again with another reason before Compose could observe RUNNING.
        fixture.fail(PrivacyMode.Recovery.SITES)
        assertTrue(fixture.hasText(R.string.site_storage_unreadable))
        assertFalse("the scope chooser must not cover the new reason", fixture.hasText(R.string.clear_data_title))
        assertTrue(fixture.hasText(R.string.site_repair))

        fixture.click(R.string.site_repair)
        assertTrue(fixture.hasText(R.string.site_repair_confirm))
        fixture.fail(PrivacyMode.Recovery.SITES)
        assertFalse("a fresh failure must not keep the old confirmation",
            fixture.hasText(R.string.site_repair_confirm))
        assertTrue(fixture.hasText(R.string.site_storage_unreadable))
    }

    @Test fun cancellingReturnsToTheLatestFailureAndTheNextAttemptStartsFresh() = ui { fixture ->
        fixture.render(PrivacyMode.Recovery.SCOPE)
        fixture.click(R.string.choose_clear_scope)
        assertTrue(fixture.hasText(R.string.clear_data_title))
        fixture.click(R.string.ui_close)
        assertTrue(fixture.hasText(R.string.exit_scope_damaged))
        fixture.click(R.string.choose_clear_scope)

        // Same reason after a new attempt: the sub-dialog is closed and the latest text is shown.
        fixture.fail(PrivacyMode.Recovery.SCOPE)
        assertFalse(fixture.hasText(R.string.clear_data_title))
        assertTrue(fixture.hasText(R.string.exit_scope_damaged))
    }

    @Test fun cancellingRepairConfirmationReturnsToTheLatestFailureWithoutRepairing() = ui { fixture ->
        fixture.render(PrivacyMode.Recovery.SITES)
        fixture.click(R.string.site_repair)
        assertTrue(fixture.hasText(R.string.site_repair_confirm))
        fixture.click(R.string.action_cancel)
        assertFalse(fixture.hasText(R.string.site_repair_confirm))
        assertTrue(fixture.hasText(R.string.site_storage_unreadable))
        assertTrue(fixture.events.isEmpty())
    }

    @Test fun confirmingRepairReportsTheActionAndChoosingAScopeReportsTheSelectedRequest() = ui { fixture ->
        fixture.render(PrivacyMode.Recovery.SITES)
        fixture.click(R.string.site_repair)
        assertTrue(fixture.hasText(R.string.site_repair_confirm))
        fixture.click(R.string.site_repair)
        assertEquals(listOf("repair"), fixture.events)

        // A new attempt closes the confirmation (as the real onRepairSites state change does).
        fixture.fail(PrivacyMode.Recovery.SCOPE)
        assertFalse(fixture.hasText(R.string.site_repair_confirm))
        assertTrue(fixture.hasText(R.string.exit_scope_damaged))
        fixture.click(R.string.choose_clear_scope)
        assertTrue(fixture.hasText(R.string.clear_data_title))
        fixture.click(R.string.clear_normal_history)
        fixture.click(R.string.clear_now)
        assertEquals(1, fixture.scopeRequests.size)
        assertEquals(setOf(ClearDataType.HISTORY), fixture.scopeRequests.single().types)
        assertEquals(listOf("repair", "scope"), fixture.events)
    }

    private fun ui(block: (Fixture) -> Unit) {
        val fixture = Fixture()
        try { block(fixture) } finally { fixture.close() }
    }

    private class Fixture {
        private val scheduler = TestCoroutineScheduler()
        private val clock = BroadcastFrameClock()
        private val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler) + clock)
        private val recomposer = Recomposer(scope.coroutineContext)
        private val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        private val view = ComposeView(activity.get())
        private var recovery by mutableStateOf(PrivacyMode.Recovery.SCOPE)
        private var attempt by mutableStateOf(0L)
        val events = mutableListOf<String>()
        val scopeRequests = mutableListOf<ClearDataRequest>()

        init {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            view.setContent {
                PureBrowserTheme {
                    PrivacyCleanupRecovery(
                        recovery = recovery, attempt = attempt, modernDeletion = true,
                        onRetry = { events += "retry" }, onRepairSites = { events += "repair" },
                        onReplaceScope = { events += "scope"; scopeRequests += it }, onExitBrowser = { events += "exit" },
                    )
                }
            }
            activity.get().setContentView(view)
            frame()
        }

        fun render(recovery: PrivacyMode.Recovery) {
            this.recovery = recovery
            frame()
        }

        fun fail(recovery: PrivacyMode.Recovery) {
            attempt++
            this.recovery = recovery
            frame()
        }

        fun click(stringRes: Int) {
            val text = activity.get().getString(stringRes)
            val clickable = nodes().firstNotNullOfOrNull { node ->
                if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } != true) return@firstNotNullOfOrNull null
                generateSequence(node) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
            } ?: throw AssertionError("Clickable text missing: " + text)
            clickable.config[SemanticsActions.OnClick].action?.invoke()
            frame()
        }

        fun hasText(stringRes: Int): Boolean {
            val text = activity.get().getString(stringRes)
            return nodes().any { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
            }
        }

        fun frame() {
            scheduler.runCurrent()
            Snapshot.sendApplyNotifications()
            scheduler.runCurrent()
            clock.sendFrame(scheduler.currentTime * 1_000_000)
            scheduler.runCurrent()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            view.forceLayout()
            view.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 360, 720)
        }

        private fun nodes(): List<SemanticsNode> {
            val result = mutableListOf<SemanticsNode>()
            fun collect(node: SemanticsNode) {
                result += node
                node.children.forEach(::collect)
            }
            fun walk(view: View) {
                if (view is ViewRootForTest) collect(view.semanticsOwner.unmergedRootSemanticsNode)
                if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
            val dialog = ShadowDialog.getLatestDialog()
            val root: View? = if (dialog != null && dialog.isShowing) dialog.window?.decorView else null
            if (root != null) walk(root) else walk(this.view)
            return result
        }

        fun close() {
            ShadowDialog.getLatestDialog()?.dismiss()
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            scheduler.runCurrent()
            activity.pause().stop().destroy()
        }
    }
}
