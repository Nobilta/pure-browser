package com.purebrowser.ui.qr

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.purebrowser.R
import com.purebrowser.ui.shell.LocalSheetHost
import com.purebrowser.ui.shell.LocalSnackbarHostState
import com.purebrowser.ui.shell.SheetChromeState
import com.purebrowser.ui.shell.SheetHost
import com.purebrowser.ui.shell.SwipeDismissSnackbarHost
import com.purebrowser.ui.theme.PureBrowserTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

internal class NoQrAppSettingsActivity : ComponentActivity() {
    var settingsLaunch: Intent? = null
        private set

    override fun startActivity(intent: Intent) {
        if (intent.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) {
            settingsLaunch = Intent(intent)
            throw ActivityNotFoundException("No app-settings handler")
        }
        super.startActivity(intent)
    }
}

/** QR settings launch failures reach the real QR-specific feedback path. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h900dp-mdpi")
class QrScannerFailureTest {

    @Test fun permissionDenialThenFailedSettingsLaunchShowsQrSnackbar() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.CAMERA)
        val scheduler = TestCoroutineScheduler()
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler) + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        val controller = Robolectric.buildActivity(NoQrAppSettingsActivity::class.java).setup()
        val activity = controller.get()
        val view = ComposeView(activity)
        val snackbar = SnackbarHostState()
        val sheetHost = SheetHost(SheetChromeState(), 0L)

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
                View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, 360, 900)
        }

        fun nodes(): List<SemanticsNode> {
            val result = mutableListOf<SemanticsNode>()
            fun collect(node: SemanticsNode) { result += node; node.children.forEach(::collect) }
            fun walk(target: View) {
                if (target is ViewRootForTest) collect(target.semanticsOwner.unmergedRootSemanticsNode)
                if (target is ViewGroup) for (i in 0 until target.childCount) walk(target.getChildAt(i))
            }
            walk(view)
            return result
        }

        fun hasText(text: String): Boolean = nodes().any { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
        }

        fun click(text: String) {
            val node = nodes().first { n ->
                n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
            }
            val clickable = generateSequence(node) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
            assertTrue(clickable.config[SemanticsActions.OnClick].action!!.invoke())
            frame()
        }

        try {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            view.setContent {
                PureBrowserTheme {
                    CompositionLocalProvider(
                        LocalSheetHost provides sheetHost,
                        LocalSnackbarHostState provides snackbar,
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            QrScannerSheet(onOpenUrl = {}, onDismiss = {})
                            SwipeDismissSnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
                        }
                    }
                }
            }
            activity.setContentView(view)
            frame()

            val permissionRequest = shadowOf(activity).nextStartedActivityForResult
            assertNotNull("The scanner must request camera permission", permissionRequest)
            assertEquals("android.content.pm.action.REQUEST_PERMISSIONS", permissionRequest.intent.action)
            assertTrue(permissionRequest.intent.getStringArrayExtra(
                "android.content.pm.extra.REQUEST_PERMISSIONS_NAMES",
            )?.contentEquals(arrayOf(Manifest.permission.CAMERA)) == true)
            val denied = Intent().putExtra(
                ActivityResultContracts.RequestMultiplePermissions.EXTRA_PERMISSION_GRANT_RESULTS,
                intArrayOf(PackageManager.PERMISSION_DENIED),
            )
            assertTrue(
                "The denial must reach the registered permission launcher",
                activity.activityResultRegistry.dispatchResult(permissionRequest.requestCode, Activity.RESULT_OK, denied),
            )
            frame()

            val settingsLabel = activity.getString(R.string.qr_camera_settings)
            assertTrue("Denied permission must expose camera settings", hasText(settingsLabel))
            click(settingsLabel)

            assertNotNull("The settings button must reach startActivity", activity.settingsLaunch)
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, activity.settingsLaunch?.action)
            assertEquals("package:${activity.packageName}", activity.settingsLaunch?.dataString)
            val expected = activity.getString(R.string.qr_unable_to_open_app_settings)
            assertEquals(expected, snackbar.currentSnackbarData?.visuals?.message)
            assertTrue("The QR-specific failure must be rendered as a snackbar", hasText(expected))
        } finally {
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            scheduler.runCurrent()
            controller.pause().stop().destroy()
        }
    }
}
