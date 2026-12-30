package com.purebrowser.ui.download

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.purebrowser.R
import com.purebrowser.download.DownloadDestinationMode
import com.purebrowser.download.DownloadHandler
import com.purebrowser.download.DownloadRequestCoordinator
import com.purebrowser.download.DownloadSettings
import com.purebrowser.download.closeAndAwait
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/**
 * The folder error belongs to the current custom-directory choice: an expired grant while
 * system Downloads is selected never shows it, and a rejected custom folder does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h900dp-mdpi")
class DownloadConfirmDirectoryTest {
    private val folderError = R.string.ui_unable_to_keep_write_access_to_this_folder

    @Test fun threeDownloadActionsLeaveFilenameEditableWhenKeyboardShrinksDialog() = ui { fixture ->
        var handedOff: String? = null
        fixture.render(DownloadSettings(destinationMode = DownloadDestinationMode.SYSTEM_DOWNLOADS)) { name, chooser ->
            assertTrue(chooser)
            handedOff = name
        }
        fixture.await { fixture.selectionDone() }
        val actions = listOf(R.string.download_confirm_action, R.string.download_use_external, R.string.action_cancel)
        actions.forEach { id ->
            val bounds = fixture.clickableText(fixture.string(id)).boundsInRoot
            assertTrue("Clipped action ${fixture.string(id)}: $bounds", bounds.height >= 48f)
        }
        fun filename() = fixture.nodes().single { it.config.contains(SemanticsActions.SetText) }
        assertTrue(filename().config[SemanticsActions.RequestFocus].action!!.invoke())
        fixture.limitDialogHeight(192)
        assertTrue("Filename hidden: ${filename().boundsInRoot}", filename().boundsInRoot.height >= 48f)
        assertTrue(filename().config[SemanticsProperties.Focused])
        assertTrue(filename().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("edited.bin")))
        fixture.frame()
        actions.forEach { id -> fixture.scrollAndClick(fixture.string(id)) }
        assertNotNull(fixture.confirmed)
        assertEquals("edited.bin", handedOff)
    }

    @Test fun expiredCustomGrantDoesNotShowFolderErrorWhileSystemDownloadsIsSelected() = ui { fixture ->
        val tree = Uri.parse("content://provider/tree/primary%3AFilms")
        fixture.rememberCustomDirectory(tree, DownloadDestinationMode.SYSTEM_DOWNLOADS, "Films")
        fixture.render(DownloadSettings(destinationMode = DownloadDestinationMode.SYSTEM_DOWNLOADS,
            customTreeUri = tree.toString(), customDirectoryLabel = "Films"))
        fixture.await { fixture.selectionDone() }
        assertFalse(fixture.hasText(folderError))
        assertTrue(fixture.hasText(R.string.download_location))
        assertTrue(fixture.hasText(R.string.ui_system_downloads_folder))
    }

    @Test
    @Config(shadows = [RejectingGrantResolver::class])
    fun aRejectedCustomFolderShowsItsErrorWhileSelected() = ui { fixture ->
        RejectingGrantResolver.rejectedUris = null
        val tree = Uri.parse("content://provider/tree/primary%3AFilms")
        fixture.rememberCustomDirectory(tree, DownloadDestinationMode.CUSTOM_DIRECTORY, "Films")
        fixture.render(DownloadSettings(destinationMode = DownloadDestinationMode.CUSTOM_DIRECTORY,
            customTreeUri = tree.toString(), customDirectoryLabel = "Films"))
        fixture.await { fixture.hasText(folderError) }
        assertTrue(fixture.hasText(folderError))
        assertTrue(fixture.hasText("Films"))
        assertFalse(fixture.selectionDone())
    }

    @Test fun validCustomDirectoryClearsFolderErrorAndConfirmsToThatDirectory() = ui { fixture ->
        val tree = Uri.parse("content://provider/tree/primary%3AMusic")
        fixture.rememberCustomDirectory(tree, DownloadDestinationMode.CUSTOM_DIRECTORY, "Music")
        fixture.render(DownloadSettings(destinationMode = DownloadDestinationMode.CUSTOM_DIRECTORY,
            customTreeUri = tree.toString(), customDirectoryLabel = "Music"))
        fixture.await { fixture.selectionDone() }
        assertFalse("valid custom directory must not show folder error", fixture.hasText(folderError))
        fixture.clickConfirm()
        fixture.await { fixture.confirmed != null }
        assertEquals(DownloadDestinationMode.CUSTOM_DIRECTORY, fixture.confirmed!!.mode)
        assertEquals(tree.toString(), fixture.confirmed!!.treeUri)
    }

    @Test
    @Config(shadows = [RejectingGrantResolver::class])
    fun rejectedReplacementPreservesSystemDownloadsModeAndDestination() = ui { fixture ->
        val badTree = Uri.parse("content://provider/tree/primary%3ABad")
        RejectingGrantResolver.rejectedUris = setOf(badTree)
        try {
            fixture.render(DownloadSettings(destinationMode = DownloadDestinationMode.SYSTEM_DOWNLOADS))
            fixture.await { fixture.selectionDone() }
            assertFalse(fixture.hasText(folderError))
            fixture.pickDirectory(fixture.string(R.string.ui_system_downloads_folder), badTree)
            fixture.await { fixture.hasText(folderError) }
            assertTrue(fixture.hasText(R.string.ui_system_downloads_folder))
            assertTrue("system Downloads remains confirmable after replacement failure", fixture.selectionDone())
            fixture.clickConfirm()
            fixture.await { fixture.confirmed != null }
            assertEquals(DownloadDestinationMode.SYSTEM_DOWNLOADS, fixture.confirmed!!.mode)
            assertNull(fixture.confirmed!!.treeUri)
        } finally {
            RejectingGrantResolver.rejectedUris = null
        }
    }

    @Test
    @Config(shadows = [RejectingGrantResolver::class])
    fun rejectedReplacementPreservesValidCustomDirectoryAndPickerCancelIsNoOp() = ui { fixture ->
        val goodTree = Uri.parse("content://provider/tree/primary%3AGood")
        val badTree = Uri.parse("content://provider/tree/primary%3ABad")
        RejectingGrantResolver.rejectedUris = setOf(badTree)
        try {
            fixture.rememberCustomDirectory(goodTree, DownloadDestinationMode.CUSTOM_DIRECTORY, "Good")
            fixture.render(DownloadSettings(destinationMode = DownloadDestinationMode.CUSTOM_DIRECTORY,
                customTreeUri = goodTree.toString(), customDirectoryLabel = "Good"))
            fixture.await { fixture.selectionDone() }
            assertFalse(fixture.hasText(folderError))
            // Cancel picker -> nothing changes.
            fixture.pickDirectory("Good", null)
            assertFalse(fixture.hasText(folderError))
            assertTrue(fixture.selectionDone())
            // Pick a rejected folder -> shows error, preserves previous valid custom dir.
            fixture.pickDirectory("Good", badTree)
            fixture.await { fixture.hasText(folderError) }
            assertTrue("previous valid custom dir remains confirmable", fixture.selectionDone())
            fixture.clickConfirm()
            fixture.await { fixture.confirmed != null }
            assertEquals(DownloadDestinationMode.CUSTOM_DIRECTORY, fixture.confirmed!!.mode)
            assertEquals(goodTree.toString(), fixture.confirmed!!.treeUri)
        } finally {
            RejectingGrantResolver.rejectedUris = null
        }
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
        private val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        private val activity: ComponentActivity = controller.get()
        private val view = ComposeView(activity)
        private val handler = DownloadHandler(activity)
        private val selection: DownloadHandler.DirectorySelection = handler.directorySelection()
        var confirmed: com.purebrowser.download.DownloadDestination? = null
        private val request = DownloadRequestCoordinator.Request(
            url = "https://example.test/file.bin", filename = "file.bin", mimeType = null, userAgent = null,
            contentDisposition = null, referer = null, isPrivate = false, cookieHeader = null, sourceOrigin = null,
        )

        init {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            activity.getSharedPreferences("download_settings", Context.MODE_PRIVATE).edit().clear().commit()
        }

        fun rememberCustomDirectory(tree: Uri, mode: DownloadDestinationMode, label: String) {
            activity.getSharedPreferences("download_settings", Context.MODE_PRIVATE).edit()
                .putString("custom_tree_uri", tree.toString())
                .putString("custom_directory_label", label)
                .putString("destination_mode", mode.name)
                .commit()
        }

        fun render(settings: DownloadSettings, onExternalDownload: ((String, Boolean) -> Unit)? = null) {
            view.setContent {
                PureBrowserTheme {
                    DownloadConfirmDialog(request = request, isNewCopy = false, settings = settings,
                        directory = selection, onConfirm = { _, _, destination -> confirmed = destination },
                        onCancel = {}, onExternalDownload = onExternalDownload)
                }
            }
            activity.setContentView(view)
            frame()
        }

        fun clickableText(text: String): SemanticsNode {
            val node = nodes().firstOrNull { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == text } == true }
                ?: throw AssertionError("Missing text: $text")
            return generateSequence(node) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
        }

        fun clickText(text: String) {
            clickableText(text).config[SemanticsActions.OnClick].action!!.invoke()
            frame()
        }

        private var dialogHeight: Int? = null

        fun limitDialogHeight(height: Int) {
            dialogHeight = height
            ShadowDialog.getLatestDialog().window!!.setLayout(360, height)
            frame()
        }

        fun scrollAndClick(label: String) {
            val button = clickableText(label)
            val scroll = generateSequence(button) { it.parent }.first { it.config.contains(SemanticsActions.ScrollBy) }
            val range = scroll.config[SemanticsProperties.VerticalScrollAxisRange]
            assertTrue(range.maxValue() > 0f)
            val dy = button.positionInRoot.y + button.size.height / 2f - scroll.boundsInRoot.center.y
            assertTrue(scroll.config[SemanticsActions.ScrollBy].action!!.invoke(0f, dy))
            // ScrollBy animates on the Android frame clock as well as the test recomposer.
            repeat(60) {
                scheduler.advanceTimeBy(16)
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))
                frame()
            }
            // Compose defers scroll placement to draw. Measuring a same-sized decor alone
            // can leave the semantics bounds at the pre-scroll coordinates in Robolectric.
            val decor = ShadowDialog.getLatestDialog().window!!.decorView
            val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
            try { decor.draw(Canvas(bitmap)) } finally { bitmap.recycle() }
            val target = clickableText(label)
            val bounds = target.boundsInRoot
            assertTrue("Clipped $label: $bounds at ${target.positionInRoot}, viewport ${scroll.boundsInRoot}, " +
                "scroll ${range.value()}/${range.maxValue()}, dy=$dy", bounds.height >= 48f)
            assertTrue(target.config[SemanticsActions.OnClick].action!!.invoke())
            frame()
        }

        fun string(res: Int): String = activity.getString(res)

        fun clickConfirm() = clickText(activity.getString(R.string.download_confirm_action))

        fun pickDirectory(currentLabel: String, uri: Uri?) {
            // Open location dropdown -> choose folder.
            clickText(currentLabel)
            clickText(activity.getString(R.string.download_choose_folder))
            val started = shadowOf(activity).nextStartedActivityForResult
            assertNotNull("directory picker must launch", started)
            val resultCode = if (uri != null) android.app.Activity.RESULT_OK else android.app.Activity.RESULT_CANCELED
            val data = uri?.let { android.content.Intent().setData(it) }
            activity.activityResultRegistry.dispatchResult(started.requestCode, resultCode, data)
            frame()
        }

        fun selectionDone(): Boolean {
            val confirm = activity.getString(R.string.download_confirm_action)
            val node = nodes().firstOrNull { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == confirm } == true }
                ?: return false
            val action = generateSequence(node) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
            return action != null && action.config.getOrNull(SemanticsProperties.Disabled) == null
        }

        fun hasText(res: Int): Boolean = hasText(activity.getString(res))
        fun hasText(text: String): Boolean = nodes().any { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
        }

        fun await(condition: () -> Boolean) {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!condition() && System.nanoTime() < deadline) { Thread.sleep(5); frame() }
            assertTrue("Condition not reached", condition())
            frame()
        }

        fun frame() {
            scheduler.runCurrent()
            Snapshot.sendApplyNotifications()
            scheduler.runCurrent()
            clock.sendFrame(scheduler.currentTime * 1_000_000)
            scheduler.runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            view.forceLayout()
            view.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 360, 900)
            dialogHeight?.let { height ->
                // Constrain the actual dialog window, independent of the Activity's size.
                val decor = ShadowDialog.getLatestDialog().window!!.decorView
                decor.forceLayout()
                decor.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                decor.layout(0, 0, 360, height)
            }
        }

        fun nodes(): List<SemanticsNode> {
            val result = mutableListOf<SemanticsNode>()
            fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
            fun walk(target: View) {
                if (target is ViewRootForTest) result += all(target.semanticsOwner.unmergedRootSemanticsNode)
                if (target is ViewGroup) for (i in 0 until target.childCount) walk(target.getChildAt(i))
            }
            ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView?.let(::walk)
            // Also traverse popup windows (e.g., BrowserDropdownMenu).
            runCatching {
                val wmg = Class.forName("android.view.WindowManagerGlobal")
                val instance = wmg.getMethod("getInstance").invoke(null)
                val views = wmg.getDeclaredField("mViews").apply { isAccessible = true }.get(instance) as? List<*>
                views?.filterIsInstance<View>()?.filter { it.isAttachedToWindow && it !== view }?.forEach { root ->
                    if (root !== ShadowDialog.getLatestDialog()?.window?.decorView) walk(root)
                }
            }
            return result
        }

        fun close() {
            selection.close()
            ShadowDialog.getLatestDialog()?.dismiss()
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            scheduler.runCurrent()
            controller.pause().stop().destroy()
            handler.closeAndAwait()
        }
    }
}
