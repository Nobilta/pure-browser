package com.purebrowser.ui.shell

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.ui.components.BrowserIconButton
import com.purebrowser.ui.components.BrowserListItem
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h720dp-mdpi")
class UiFixesRegressionTest {

    @Test fun trailingButtonInsideBrowserListItemDoesNotBubbleToRowClick() {
        var rowClicks = 0
        var trailingClicks = 0
        runCompose(assertBlock = { nodes, _, _, tap ->
            var rowNode: SemanticsNode? = null
            var trailingNode: SemanticsNode? = null
            for (node in nodes()) {
                val desc = node.config.getOrNull(SemanticsProperties.ContentDescription)
                if (desc?.contains("Delete item") == true) {
                    trailingNode = generateSequence(node) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
                }
                val texts = node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
                if ("Search engine" in texts) {
                    rowNode = generateSequence(node) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
                }
            }
            assertFalse("trailing button and row must be separate clickable targets", trailingNode?.id == rowNode?.id)

            // Real touch input through the ComposeView pointer pipeline.
            val trailingBounds = trailingNode!!.touchBoundsInRoot
            tap((trailingBounds.left + trailingBounds.right) / 2f, (trailingBounds.top + trailingBounds.bottom) / 2f)
            assertEquals("touching trailing button must fire it once", 1, trailingClicks)
            assertEquals("touching trailing button must not trigger row click", 0, rowClicks)

            val rowBounds = rowNode!!.touchBoundsInRoot
            tap(rowBounds.left + 24f, (rowBounds.top + rowBounds.bottom) / 2f)
            assertEquals("touching row must fire row click once", 1, rowClicks)
            assertEquals("touching row must not trigger trailing button", 1, trailingClicks)

            // Accessibility / semantic click path remains covered too.
            rowClicks = 0
            trailingClicks = 0
            trailingNode.config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals("semantic trailing button must fire once", 1, trailingClicks)
            assertEquals("semantic trailing button must not trigger row click", 0, rowClicks)

            rowNode.config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals("semantic row click must fire once", 1, rowClicks)
            assertEquals("semantic row click must not trigger trailing button", 1, trailingClicks)
        }) {
            BrowserListItem(
                title = "Search engine",
                onClick = { rowClicks++ },
                contentPadding = PaddingValues(horizontal = 16.dp),
                containerColor = Color(0xFF112233),
                trailing = {
                    BrowserIconButton(onClick = { trailingClicks++ }) {
                        Icon(painterResource(R.drawable.ic_ui_delete), contentDescription = "Delete item")
                    }
                },
            )
        }
    }

    @Test fun sheetInsetsPaddingPreservesPhysicalLeftAndRightInBothLtrAndRtl() {
        for (direction in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            var left = -1f
            var right = -1f
            var top = -1f
            var bottom = -1f
            runCompose(assertBlock = { _, _, _, _ ->
                assertEquals("$direction physical left inset", 48f, left, 0.5f)
                assertEquals("$direction physical right inset", 360f - 12f, right, 0.5f)
                assertEquals("$direction top inset", 10f, top, 0.5f)
                assertEquals("$direction bottom inset", 720f - 20f, bottom, 0.5f)
            }) {
                val field = Class.forName("com.purebrowser.ui.shell.BrowserSheetWindowKt")
                    .getDeclaredField("LocalSheetInsets").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                val localInsets = field.get(null) as androidx.compose.runtime.ProvidableCompositionLocal<WindowInsets?>
                CompositionLocalProvider(
                    LocalDensity provides Density(1f),
                    LocalLayoutDirection provides direction,
                    localInsets provides WindowInsets(left = 48, top = 10, right = 12, bottom = 20),
                ) {
                    Box(Modifier.fillMaxSize().sheetInsetsPadding()) {
                        Box(Modifier.fillMaxSize().onGloballyPositioned { coords ->
                            val rect = coords.boundsInRoot()
                            left = rect.left
                            right = rect.right
                            top = rect.top
                            bottom = rect.bottom
                        })
                    }
                }
            }
        }
    }

    @Test fun siteInformationAnchorDoesNotOpenEmptyPopupWhenNoItemsAvailable() {
        var url by mutableStateOf("https://example.com/")
        runCompose(assertBlock = { nodes, frame, popups, _ ->
            fun open() {
                val trigger = nodes().first { n ->
                    n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Info" } == true
                }
                val clickable = generateSequence(trigger) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                clickable.config[SemanticsActions.OnClick].action!!.invoke()
                frame()
            }

            // Positive control: the independent window is visible and its own semantics are readable.
            open()
            val visiblePopup = popups().singleOrNull()
            assertTrue("HTTPS with a certificate must open one visible independent Popup", visiblePopup?.isShown == true)
            val positiveTexts = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text)?.map { t -> t.text }.orEmpty() }
            assertTrue("The Popup must expose its certificate action", "View SSL certificate" in positiveTexts)

            // Reuse the same harness for the empty state, after proving that Popup enumeration works.
            url = "about:blank"
            frame()
            open()
            assertTrue("about:blank with no actions must not leave an independent Popup window", popups().isEmpty())
            val allTexts = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text)?.map { t -> t.text }.orEmpty() }
            assertFalse("about:blank with no site settings must not show site settings item", allTexts.any { it.contains("Site settings") })
            assertFalse("about:blank must not show certificate item", allTexts.any { it.contains("certificate", ignoreCase = true) })
        }) {
            SiteInformationAnchor(
                url = url,
                hasCertificate = { true },
                onDetails = {},
                onSiteSettings = null,
            ) { open ->
                com.purebrowser.ui.components.BrowserTextButton(onClick = open) { Text("Info") }
            }
        }
    }

    @Test fun siteInformationAnchorReevaluatesCertificateLambdaOnClick() {
        var certAvailable = false
        var certChecks = 0
        runCompose(assertBlock = { nodes, frame, popups, _ ->
            val trigger = nodes().first { n ->
                n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Info" } == true
            }
            val clickable = generateSequence(trigger) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
            val checksBeforeClick = certChecks
            // Certificate becomes available without forcing recomposition of SiteInformationAnchor.
            certAvailable = true
            clickable.config[SemanticsActions.OnClick].action!!.invoke()
            frame()
            // Click must re-evaluate hasCertificate() and open the real certificate action.
            assertTrue(
                "Click must re-evaluate hasCertificate() and trigger recomposition (before=$checksBeforeClick, after=$certChecks)",
                certChecks >= checksBeforeClick + 2,
            )
            assertTrue("Certificate availability must open an independent Popup", popups().singleOrNull()?.isShown == true)
            assertTrue("Certificate action must be present in the Popup semantics", nodes().any { n ->
                n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "View SSL certificate" } == true
            })
        }) {
            SiteInformationAnchor(
                url = "https://example.com/",
                hasCertificate = { certChecks++; certAvailable },
                onDetails = {},
                onSiteSettings = null,
            ) { open ->
                com.purebrowser.ui.components.BrowserTextButton(onClick = open) { Text("Info") }
            }
        }
    }

    private fun runCompose(
        assertBlock: (nodes: () -> List<SemanticsNode>, frame: () -> Unit, popups: () -> List<View>, tap: (Float, Float) -> Unit) -> Unit,
        content: @androidx.compose.runtime.Composable () -> Unit,
    ) {
        val scheduler = TestCoroutineScheduler()
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler) + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val view = ComposeView(activity)
        fun frame() {
            scheduler.runCurrent()
            Snapshot.sendApplyNotifications()
            scheduler.runCurrent()
            clock.sendFrame(scheduler.currentTime * 1_000_000)
            scheduler.runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            view.forceLayout()
            view.measure(
                View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, 360, 720)
        }
        // The harness has one activity window. Count even an empty popup with no semantics.
        fun popups(): List<View> = WindowInspector.getGlobalWindowViews().filter {
            it.isAttachedToWindow && it !== view.rootView
        }
        fun nodes(): List<SemanticsNode> {
            val result = mutableListOf<SemanticsNode>()
            fun collect(node: SemanticsNode) { result += node; node.children.forEach(::collect) }
            fun walk(target: View) {
                if (target is ViewRootForTest) collect(target.semanticsOwner.unmergedRootSemanticsNode)
                if (target is ViewGroup) for (i in 0 until target.childCount) walk(target.getChildAt(i))
            }
            walk(view)
            popups().forEach(::walk)
            return result
        }
        try {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            view.setContent { PureBrowserTheme { content() } }
            activity.setContentView(view)
            fun tap(x: Float, y: Float) {
                val downAt = SystemClock.uptimeMillis()
                MotionEvent.obtain(downAt, downAt, MotionEvent.ACTION_DOWN, x, y, 0).let { event ->
                    try { view.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                frame()
                val upAt = SystemClock.uptimeMillis()
                MotionEvent.obtain(downAt, upAt, MotionEvent.ACTION_UP, x, y, 0).let { event ->
                    try { view.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                repeat(3) { frame() }
            }
            frame()
            assertBlock(::nodes, ::frame, ::popups, ::tap)
        } finally {
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            scheduler.runCurrent()
            controller.pause().stop().destroy()
        }
    }
}
