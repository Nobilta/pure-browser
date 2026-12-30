package com.purebrowser.ui.shell

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.layout.boundsInRoot
import com.purebrowser.R
import com.purebrowser.core.PlaybackSpeed
import com.purebrowser.core.PageFailure
import com.purebrowser.core.PageFailureKind
import com.purebrowser.core.VideoFit
import com.purebrowser.data.VideoPreferences
import com.purebrowser.dlna.AvTransport
import com.purebrowser.dlna.DlnaDevice
import com.purebrowser.download.DownloadSettings
import com.purebrowser.download.ExternalAppCandidate
import com.purebrowser.download.ExternalDownloaderMode
import com.purebrowser.media.PlayerControls
import com.purebrowser.media.PlayerControlsState
import com.purebrowser.media.PlayerMenu
import com.purebrowser.search.SearchEngine
import com.purebrowser.tabs.TabState
import com.purebrowser.ui.home.HomeDashboard
import com.purebrowser.ui.menu.TabsSheet
import com.purebrowser.ui.player.RemotePlaybackControls
import com.purebrowser.ui.settings.ExternalDownloaderActions
import com.purebrowser.ui.settings.ExternalDownloaderDialog
import com.purebrowser.ui.theme.PureBrowserTheme
import com.purebrowser.data.ThemeMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h720dp-mdpi")
class PureBrowser12SemanticsTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun downloaderPickerReloadsOnReopenAndShowsTheRestoredComponentsPackage() {
        val candidate = ExternalAppCandidate("example.downloader", label = "Downloader")
        val settings = DownloadSettings(
            externalMode = ExternalDownloaderMode.SPECIFIC_APP,
            externalPackageName = candidate.packageName,
            externalActivityName = ".Share",
        )
        val open = androidx.compose.runtime.mutableStateOf(true)
        val reloading = CompletableDeferred<List<ExternalAppCandidate>>()
        var queries = 0
        val actions = ExternalDownloaderActions(loadCandidates = {
            if (++queries == 1) listOf(candidate) else reloading.await()
        })
        runCompose {
            if (open.value) ExternalDownloaderDialog(settings, actions) { open.value = false }
        }.use { h ->
            assertTrue(h.nodes().any { it.config.getOrNull(SemanticsProperties.Selected) == true })
            open.value = false
            repeat(3) { h.frame() }
            open.value = true
            repeat(5) { h.frame() }
            assertEquals(2, queries)
            assertTrue(h.nodes().none { it.config.getOrNull(SemanticsProperties.Selected) != null })
            reloading.completeExceptionally(IllegalStateException("Package manager unavailable"))
            repeat(5) { h.frame() }
            assertTrue(h.nodes().any { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == app.getString(R.string.library_load_failed) }
            })
        }
    }

    @Test fun homeEngineBadgeAnnouncesAndSwitchesToCustomEngine() {
        val custom = SearchEngine("custom_test1", "MyEngine", "https://s.example/?q=%s", isCustom = true)
        val available = SearchEngine.BUILTIN_ENGINES + custom
        var picked: SearchEngine? = null
        runCompose(width = 360, height = 720) {
            HomeDashboard(
                shortcuts = emptyList(), onOpen = {}, onSave = { _, _, _, _ -> throw UnsupportedOperationException() },
                onRemove = { false }, onScanQr = {}, searchEngineName = SearchEngine.BING.displayName(app.resources),
                currentSearchEngine = SearchEngine.BING, availableSearchEngines = available,
                onSearchEngineChange = { picked = it },
            )
        }.use { h ->
            val context = h.activity
            val expectedCd = context.getString(R.string.home_switch_search_engine, SearchEngine.BING.displayName(context.resources))
            val badge = h.nodes().first { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(expectedCd) }
            clickAction(badge).action!!.invoke()
            repeat(12) { h.frame(16) }
            val option = h.nodes().firstOrNull {
                it.config.getOrNull(SemanticsProperties.TestTag)?.contains("home_engine_option_custom_test1") == true
            }
            assertNotNull("Engine dropdown must expose custom engine option", option)
            clickAction(option!!).action!!.invoke()
            repeat(10) { h.frame(32) }
            assertEquals(custom, picked)
            assertNull(h.nodes().firstOrNull {
                it.config.getOrNull(SemanticsProperties.TestTag)?.contains("home_engine_option_custom_test1") == true
            })
        }
    }

    @Test fun homeEngineBadgeFitsNarrowLandscapeTwoHundredPercentFontInDarkMode() {
        runCompose(width = 320, height = 360, fontScale = 2f, dark = true) {
            HomeDashboard(
                shortcuts = emptyList(), onOpen = {}, onSave = { _, _, _, _ -> throw UnsupportedOperationException() },
                onRemove = { false }, onScanQr = {}, currentSearchEngine = SearchEngine.GOOGLE,
                availableSearchEngines = SearchEngine.BUILTIN_ENGINES, onSearchEngineChange = {},
            )
        }.use { h ->
            val cd = app.getString(R.string.home_switch_search_engine, SearchEngine.GOOGLE.displayName(app.resources))
            val matches = h.nodes().filter { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(cd) }
            val badge = matches.maxByOrNull { it.boundsInRoot.width * it.boundsInRoot.height }!!
            val b = badge.boundsInRoot
            assertTrue("badge must stay inside 320dp width: $b (window=${badge.boundsInWindow})", badge.boundsInWindow.right <= 320f * h.densityScale + 2f && b.width > 0)
        }
    }

    @Test fun tabsWithIdenticalTitlesExposeDistinctHostAndPositionSemantics() {
        val tabs = listOf(
            TabState("t1", url = "https://alpha.example.com/a", title = "Same Title"),
            TabState("t2", url = "https://beta.example.com/b", title = "Same Title"),
        )
        runCompose { TabsSheet(tabs, 0, false, {}, {}, {}, {}, {}) }.use { h ->
            val states = h.nodes().mapNotNull { it.config.getOrNull(SemanticsProperties.StateDescription) }
            assertTrue(states.any { it.contains("alpha.example.com") && it.contains("1") })
            assertTrue(states.any { it.contains("beta.example.com") && it.contains("2") })
            val hostPositions = states.filter { it.contains("example.com") }.distinct()
            assertEquals(2, hostPositions.size)
        }
    }

    @Test fun speedSliderAndHudExposeCurrentSpeedValueForScreenReaders() {
        val state = PlayerControlsState(
            visible = true, locked = false, title = "Video", playing = true, hasVideo = true,
            canSeek = true, progress = 0.2f, position = "00:10", rate = 1.5f, canCast = false,
            menu = PlayerMenu.SPEED, mirror = false, fit = VideoFit.NATURAL, hud = null,
            buffering = false, networkSpeed = null, statusTime = "12:00", statusBattery = null, statusCharging = false,
        )
        runCompose { PlayerControls(
            state = state, onPlayPause = {}, onSeek = {}, onSeekFinished = {}, onLock = {}, onExit = {},
            onRotate = {}, onPictureInPicture = null, onMenu = {}, onSpeedPreview = {}, onSpeed = {},
            onMirror = {}, onFit = {}, gesturePreferences = VideoPreferences(), gestureGuideVisible = false,
            onDismissGestureGuide = {}, backgroundPlayback = false, onBackgroundPlaybackChange = {},
            castContent = {},
        ) }.use { h ->
            val slider = h.nodes().firstOrNull {
                it.config.getOrNull(SemanticsProperties.TestTag)?.contains("player_speed_slider") == true
            }
            assertNotNull(slider)
            assertEquals(PlaybackSpeed.label(1.5f), slider!!.config.getOrNull(SemanticsProperties.StateDescription))
        }
    }

    @Test fun castPositionSliderExposesFormattedTimeState() {
        val device = DlnaDevice("uuid:1", "Living Room TV", null, "http://192.168.1.20/ctrl", null)
        val playback = AvTransport.PlaybackStatus("PLAYING", positionSeconds = 65L, durationSeconds = 600L, volume = 30)
        runCompose { RemotePlaybackControls(device, playback, false, false, {}, {}, {}, {}, {}, {}, {}, {}) }.use { h ->
            val expected = app.getString(R.string.cast_position, "00:01:05", "00:10:00")
            val states = h.nodes().mapNotNull { it.config.getOrNull(SemanticsProperties.StateDescription) }
            assertTrue("Expected formatted time state $expected in $states", expected in states)
        }
    }

    @Test fun pageRecoveryHidesUnderlyingWebViewFromAccessibilityAndExposesPaneTitle() {
        val context = app
        val web = android.webkit.WebView(context)
        val state = com.purebrowser.ui.shell.BrowserState()
        state.onPageStarted("https://example.test/broken")
        state.onPageError()
        state.pageFailure = PageFailure(state.currentUrl, PageFailureKind.NETWORK, "offline")
        try {
            runCompose { BrowserScreen(state = state, webView = web) }.use { h ->
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, web.importantForAccessibility)
                val recovery = h.nodes().firstOrNull {
                    it.config.getOrNull(SemanticsProperties.TestTag)?.contains("page_recovery") == true
                }
                assertNotNull(recovery)
                assertEquals(app.getString(R.string.recovery_network), recovery!!.config.getOrNull(SemanticsProperties.PaneTitle))
            }
        } finally {
            (web.parent as? ViewGroup)?.removeView(web)
            web.destroy()
        }
    }

    private fun clickAction(node: SemanticsNode) = (generateSequence(node) { it.parent } + sequenceOf(node) + node.children).map { it.config.getOrNull(SemanticsActions.OnClick) }.filterNotNull().first()

    private class Harness(
        private val controller: ActivityController<ComponentActivity>,
        val view: ComposeView,
        val widthPx: Int,
        val heightPx: Int,
        val densityScale: Float,
        private val scheduler: TestCoroutineScheduler,
        private val clock: BroadcastFrameClock,
        private val scope: CoroutineScope,
        private val recomposer: Recomposer,
    ) : AutoCloseable {
        val activity get() = controller.get()
        private val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        private val canvas = Canvas(bitmap)

        fun frame(ms: Long = 16) {
            scheduler.runCurrent()
            Snapshot.sendApplyNotifications()
            scheduler.advanceTimeBy(ms)
            scheduler.runCurrent()
            clock.sendFrame(scheduler.currentTime * 1_000_000)
            scheduler.runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            view.forceLayout()
            view.measure(
                View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, widthPx, heightPx)
            view.draw(canvas)
        }

        private fun popups(): List<View> = WindowInspector.getGlobalWindowViews().filter {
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

        override fun close() {
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            scheduler.runCurrent()
            bitmap.recycle()
            controller.pause().stop().destroy()
        }
    }

    private fun runCompose(
        width: Int = 360,
        height: Int = 720,
        fontScale: Float = 1f,
        dark: Boolean = false,
        content: @Composable () -> Unit,
    ): Harness {
        val density = RuntimeEnvironment.getApplication().resources.displayMetrics.density
        val widthPx = (width * density).toInt()
        val heightPx = (height * density).toInt()
        val scheduler = TestCoroutineScheduler()
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler) + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val view = ComposeView(activity)
        val harness = Harness(controller, view, widthPx, heightPx, density, scheduler, clock, scope, recomposer)
        try {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            view.setContent {
                CompositionLocalProvider(LocalDensity provides Density(density, fontScale)) {
                    PureBrowserTheme(themeMode = if (dark) ThemeMode.DARK else ThemeMode.SYSTEM) { content() }
                }
            }
            activity.setContentView(view)
            repeat(5) { harness.frame() }
            return harness
        } catch (error: Throwable) {
            harness.close()
            throw error
        }
    }
}
