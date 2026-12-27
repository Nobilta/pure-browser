package com.purebrowser.backup

import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import com.purebrowser.App
import com.purebrowser.R
import com.purebrowser.password.PasswordAccess
import com.purebrowser.ui.theme.PureBrowserTheme
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowDialog

/**
 * The bridge's manual save uses the ordinary export state machine. Cancelling, unreadable groups
 * and a failed output stream must never announce a saved backup or leave the written name behind;
 * a completed file must survive leaving the window.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34], application = App::class, qualifiers = "w360dp-h720dp-mdpi")
class SettingsDocumentsExportFlowTest {
    private val app get() = RuntimeEnvironment.getApplication() as App
    private val output = Uri.parse("content://migration.export/out.json")
    private val nextOutput = Uri.parse("content://migration.export/next.json")
    private val deleted = CopyOnWriteArrayList<Uri>()
    private val exports = CopyOnWriteArrayList<Any>()
    private val messages = CopyOnWriteArrayList<String>()

    /** Holds the document stream open until the test releases it, so the window can stop first. */
    private class Gate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    @Before fun setUp() {
        deleted.clear()
        exports.clear()
        messages.clear()
        File(app.noBackupFilesDir, "passwords.json").delete()
        app.getSharedPreferences("search_engines", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int {
                deleted += uri
                return 1
            }
            override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
                // DocumentsContract.deleteDocument calls through "android:deleteDocument".
                extras?.getParcelable<Uri>("uri")?.let { deleted += it }
                return null
            }
            override fun getType(uri: Uri) = "application/json"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
        }
        provider.attachInfo(app, ProviderInfo().apply { authority = "migration.export" })
        ShadowContentResolver.registerProviderInternal("migration.export", provider)
    }

    @After fun close() {
        File(app.noBackupFilesDir, "passwords.json").delete()
        app.downloadHandler.close()
        app.filterController.close()
        app.bookmarks.close()
        app.history.close()
    }

    private class Fixture(
        private val test: SettingsDocumentsExportFlowTest,
        private val failClose: Boolean,
        protect: Boolean,
        val gate: Gate?,
        callback: Boolean,
        val output: Uri,
    ) {
        val scheduler = TestCoroutineScheduler()
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler) + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        // The activity's real onStop clears the sensitive state, exactly like the shipping windows.
        val controller = Robolectric.buildActivity(SettingsDocumentsTestActivity::class.java).create()
        val activity = controller.get()
        private val view = ComposeView(activity)
        private val exportCallback: (suspend (ExportNotice) -> Unit)? =
            if (callback) { exported: ExportNotice -> test.exports += exported } else null
        val documents = SettingsDocuments(activity, scope, { Bundle() }, test.messages::add,
            PasswordAccess(activity, scope, test.app.passwords.also { store ->
                if (protect) runBlocking { store.initialize(); store.protect("master".toCharArray()) }
            }, test.messages::add), exportCallback)

        init {
            activity.documents = documents
            if (failClose || gate != null) {
                shadowOf(activity.contentResolver).registerOutputStreamSupplier(output) {
                    object : OutputStream() {
                        override fun write(b: Int) = Unit
                        override fun write(b: ByteArray, off: Int, len: Int) = Unit
                        override fun close() {
                            gate?.let {
                                it.entered.countDown()
                                it.release.await(10, TimeUnit.SECONDS)
                            }
                            if (failClose) throw IOException("simulated close failure")
                        }
                    }
                }
            } else {
                shadowOf(activity.contentResolver).registerOutputStreamSupplier(output) {
                    java.io.ByteArrayOutputStream()
                }
            }
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            view.setContent { PureBrowserTheme { documents.Dialogs() } }
            activity.setContentView(view)
            controller.start().resume().visible()
            frame()
        }

        /** Whether a password submission is still inside its write; read without touching the product. */
        fun writing(): Boolean = SettingsDocuments::class.java.getDeclaredField("writing")
            .apply { isAccessible = true }.getBoolean(documents)

        fun startExport(deselectGroups: Set<Int> = emptySet(), selectOnly: Set<Int>? = null) {
            documents.exportFile()
            frame()
            await { hasText(R.string.backup_select_title) }
            if (selectOnly != null) {
                clickContaining(activity.getString(R.string.backup_select_all, 9, 9))
            }
            val toggles = selectOnly ?: deselectGroups
            if (R.string.settings_group_home in toggles) expand(R.string.backup_home)
            if (toggles.any { it == R.string.settings_group_browser || it == R.string.search_engine_web }) {
                expand(R.string.package_migration_group_browser)
            }
            toggles.forEach { click(it) }
            click(R.string.backup_select_next)
            val request = shadowOf(activity).nextStartedActivityForResult
            assertNotNull("export picker must open", request)
            assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK,
                Intent().setData(output)))
            frame()
        }

        fun expand(title: Int) {
            val label = activity.getString(R.string.dev_dom_expand, activity.getString(title))
            val icon = nodes().first { label in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
            val button = generateSequence(icon) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
            button.config[SemanticsActions.OnClick].action!!.invoke()
            frame()
        }

        fun checkState(text: String): ToggleableState {
            val label = nodes().first { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
            }
            return generateSequence(label) { it.parent }.firstNotNullOf {
                it.config.getOrNull(SemanticsProperties.ToggleableState)
            }
        }

        fun clickContaining(text: String) {
            val clickable = nodes().firstNotNullOfOrNull { node ->
                if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } != true) return@firstNotNullOfOrNull null
                generateSequence(node) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
            } ?: throw AssertionError("Clickable text missing: $text")
            clickable.config[SemanticsActions.OnClick].action!!.invoke()
            frame()
        }

        fun isEnabled(textRes: Int): Boolean {
            val text = activity.getString(textRes)
            val clickable = nodes().firstNotNullOfOrNull { node ->
                if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } != true) return@firstNotNullOfOrNull null
                generateSequence(node) { it.parent }.firstOrNull {
                    it.config.contains(SemanticsActions.OnClick) || it.config.contains(SemanticsProperties.Disabled)
                }
            } ?: throw AssertionError("Control missing: $text")
            return !clickable.config.contains(SemanticsProperties.Disabled)
        }

        fun click(textRes: Int) {
            val text = activity.getString(textRes)
            val clickable = nodes().firstNotNullOfOrNull { node ->
                if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } != true) return@firstNotNullOfOrNull null
                generateSequence(node) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
            } ?: throw AssertionError("Clickable text missing: $text")
            clickable.config[SemanticsActions.OnClick].action!!.invoke()
            frame()
        }

        fun typePassword(value: String) {
            val fields = nodes().filter { it.config.contains(SemanticsActions.SetText) }
            assertTrue("password fields expected: ${fields.size}", fields.size >= 2)
            fields.forEach { it.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value)) }
            frame()
        }

        fun texts(): List<String> = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text)?.map { t -> t.text }.orEmpty() }
        fun hasText(stringRes: Int): Boolean = activity.getString(stringRes) in texts()
        fun hasText(text: String): Boolean = text in texts()

        fun await(condition: () -> Boolean) {
            val deadline = System.nanoTime() + 10_000_000_000L
            while (!condition() && System.nanoTime() < deadline) {
                Thread.sleep(5)
                frame()
            }
            assertTrue("Condition not reached. Texts: ${texts()}", condition())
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
            if (root != null) walk(root) else walk(view)
            return result
        }

        fun close() {
            gate?.release?.countDown()
            ShadowDialog.getLatestDialog()?.dismiss()
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            scheduler.runCurrent()
            controller.pause().stop().destroy()
        }
    }

    private fun withFixture(failClose: Boolean = false, protect: Boolean = true, gate: Gate? = null,
        callback: Boolean = true, output: Uri = this.output, block: (Fixture) -> Unit) {
        val fixture = Fixture(this, failClose, protect, gate, callback, output)
        try { block(fixture) } finally { fixture.close() }
    }

    private fun exportedMissing(value: Any): List<String> = when (value) {
        is ExportNotice -> value.missingGroups
        else -> emptyList()
    }

    @Test fun fullSuccessInvokesTheBridgeCallbackOnceAndSurvivesLeavingTheWindow() {
        withFixture { fixture ->
            fixture.startExport()
            fixture.await { fixture.hasText(R.string.password_backup_create) }
            fixture.typePassword("backup-pass")
            fixture.click(R.string.ui_ok)
            fixture.await { exports.size == 1 }
            fixture.await { fixture.hasText(R.string.password_backup_create).not() }
            // The bridge renders the ordinary result; leaving the window must not delete the file.
            fixture.documents.clearSensitiveState()
            fixture.frame()
            assertTrue("a written export must not be deleted when the window stops: $deleted", deleted.isEmpty())
            assertEquals(1, exports.size)
            assertTrue(messages.isEmpty())
        }
    }

    @Test fun backupPasswordCancelDeletesTheEmptyDocumentAndReportsNothing() {
        withFixture { fixture ->
            fixture.startExport()
            fixture.await { fixture.hasText(R.string.password_backup_create) }
            fixture.click(R.string.action_cancel)
            fixture.await { deleted.contains(output) }
            assertTrue(exports.isEmpty())
            assertTrue(messages.isEmpty())
            assertFalse(fixture.hasText(R.string.settings_backup_failed))
        }
    }

    @Test fun precheckCancelDeletesTheEmptyDocumentAndReportsNothing() {
        app.getSharedPreferences("search_engines", android.content.Context.MODE_PRIVATE).edit()
            .putString("custom_engines", "{not json").commit()
        withFixture(protect = false) { fixture ->
            fixture.startExport()
            fixture.await { fixture.hasText(R.string.backup_precheck_title) }
            assertTrue(fixture.hasText(R.string.backup_not_backed_up).not())
            assertTrue(fixture.texts().contains(fixture.activity.getString(R.string.search_engine_web)))
            assertTrue(fixture.texts().contains(fixture.activity.getString(R.string.context_search_image)))
            fixture.click(R.string.action_cancel)
            fixture.await { deleted.contains(output) }
            assertTrue(exports.isEmpty())
            assertTrue(messages.isEmpty())
        }
    }

    @Test fun corruptSearchHalfOffersOnlyThatHalfAndReportsThePartialExport() {
        app.getSharedPreferences("search_engines", android.content.Context.MODE_PRIVATE).edit()
            .putString("custom_engines", "{not json").commit()
        withFixture { fixture ->
            fixture.startExport()
            fixture.await { fixture.hasText(R.string.backup_precheck_title) }
            fixture.click(R.string.backup_partial_action)
            fixture.await { fixture.hasText(R.string.password_backup_create) }
            fixture.typePassword("backup-pass")
            fixture.click(R.string.ui_ok)
            fixture.await { exports.size == 1 }
            val exported = exports.single()
            assertTrue("expected a completed export, got $exported", exported is Uri || exportedMissing(exported) == listOf("webSearch"))
            when (exported) {
                is ExportNotice -> assertEquals(listOf("webSearch"), exported.missingGroups)
                else -> Unit // URI-only callback: the migration UI cannot know the missing list yet.
            }
            fixture.documents.clearSensitiveState()
            fixture.frame()
            assertTrue("a written partial export must not be deleted: $deleted", deleted.isEmpty())
        }
    }

    @Test fun damagedVaultStillContinuesToPartialBackupMissingPasswords() {
        File(app.noBackupFilesDir, "passwords.json").writeText("{not json")
        withFixture(protect = false) { fixture ->
            fixture.startExport()
            fixture.await { fixture.hasText(R.string.backup_precheck_title) }
            fixture.click(R.string.backup_partial_action)
            fixture.await { fixture.hasText(R.string.password_backup_create) }
            fixture.typePassword("backup-pass")
            fixture.click(R.string.ui_ok)
            fixture.await { exports.size == 1 }
            when (val exported = exports.single()) {
                is ExportNotice -> assertEquals(listOf("passwords"), exported.missingGroups)
                else -> Unit
            }
            assertTrue(deleted.isEmpty())
        }
    }

    @Test fun closingTheOutputStreamFailsWithoutAnySuccessResultOrKeptFile() {
        withFixture(failClose = true, protect = false) { fixture ->
            fixture.startExport()
            fixture.await { fixture.hasText(R.string.password_backup_create) }
            fixture.typePassword("backup-pass")
            fixture.click(R.string.ui_ok)
            fixture.await { fixture.hasText(R.string.settings_backup_failed) }
            assertTrue(fixture.hasText(R.string.settings_backup_not_saved))
            assertFalse("failure must not show a success title", fixture.hasText(R.string.settings_exported))
            assertFalse(fixture.hasText(R.string.backup_partial_title))
            assertFalse(fixture.hasText(R.string.backup_not_backed_up))
            assertFalse(fixture.hasText(R.string.backup_backed_up))
            fixture.await { deleted.contains(output) }
            assertTrue(exports.isEmpty())
        }
    }

    /**
     * A write keeps running after the window is gone, because the document stream is closed in a
     * NonCancellable block. Whatever it finishes with belongs to an operation the user already
     * left, so it must not announce itself again.
     */
    @Test fun aWriteThatFinishesAfterTheWindowWasClearedShowsNoResult() {
        withFixture(gate = Gate()) { fixture ->
            fixture.startExport()
            fixture.await { fixture.hasText(R.string.password_backup_create) }
            fixture.typePassword("backup-pass")
            fixture.click(R.string.ui_ok)
            assertTrue("the write must be running", fixture.writing())
            assertTrue("the write must reach the document", fixture.gate!!.entered.await(5, TimeUnit.SECONDS))
            fixture.controller.pause().stop()
            fixture.frame()
            fixture.gate!!.release.countDown()
            fixture.await { !fixture.writing() }
            fixture.controller.start().resume()
            fixture.frame()
            assertTrue("a late write must not report a result: $exports", exports.isEmpty())
            assertFalse(fixture.hasText(R.string.settings_exported))
            assertFalse(fixture.hasText(R.string.backup_partial_title))
            assertFalse(fixture.hasText(R.string.settings_backup_failed))
            assertFalse(fixture.hasText(R.string.settings_backup_not_saved))
            assertTrue("a finished write keeps its file: $deleted", !deleted.contains(output))
            // The released busy state must still allow the next export.
            fixture.startExport()
            fixture.await { fixture.hasText(R.string.password_backup_create) }
            assertTrue(exports.isEmpty())
        }
    }

    /** Same rule for the in-window result dialog: the bridge callback is absent here. */
    @Test fun aWriteThatFinishesAfterTheWindowWasClearedShowsNoResultDialog() {
        withFixture(gate = Gate(), callback = false) { fixture ->
            fixture.startExport()
            fixture.await { fixture.hasText(R.string.password_backup_create) }
            fixture.typePassword("backup-pass")
            fixture.click(R.string.ui_ok)
            assertTrue("the write must be running", fixture.writing())
            assertTrue("the write must reach the document", fixture.gate!!.entered.await(5, TimeUnit.SECONDS))
            fixture.controller.pause().stop()
            fixture.frame()
            fixture.gate!!.release.countDown()
            fixture.await { !fixture.writing() }
            fixture.controller.start().resume()
            fixture.frame()
            assertFalse("a late write must not reopen the result", fixture.hasText(R.string.settings_exported))
            assertFalse(fixture.hasText(R.string.backup_partial_title))
            assertFalse(fixture.hasText(R.string.backup_not_backed_up))
            assertFalse(fixture.hasText(R.string.backup_backed_up))
            assertFalse(fixture.hasText(R.string.settings_backup_failed))
            assertTrue("a finished write keeps its file: $deleted", !deleted.contains(output))
        }
    }

    /**
     * The same window is back before the write finishes. The resumed window must not adopt the
     * operation the user already left, and the released busy state must still serve a new export.
     */
    @Test fun aWriteThatFinishesAfterTheWindowCameBackShowsNoResultAndKeepsTheNextExportValid() {
        withFixture(gate = Gate()) { fixture ->
            fixture.startExport()
            fixture.await { fixture.hasText(R.string.password_backup_create) }
            fixture.typePassword("backup-pass")
            fixture.click(R.string.ui_ok)
            assertTrue("the write must be running", fixture.writing())
            assertTrue("the write must reach the document", fixture.gate!!.entered.await(5, TimeUnit.SECONDS))
            fixture.controller.pause().stop()
            fixture.frame()
            fixture.controller.start().resume()
            fixture.frame()
            fixture.gate!!.release.countDown()
            fixture.await { !fixture.writing() }
            fixture.frame()
            assertTrue("a late write must not report a result: $exports", exports.isEmpty())
            assertFalse(fixture.hasText(R.string.settings_exported))
            assertFalse(fixture.hasText(R.string.backup_partial_title))
            assertFalse(fixture.hasText(R.string.backup_not_backed_up))
            assertFalse(fixture.hasText(R.string.backup_backed_up))
            assertFalse(fixture.hasText(R.string.settings_backup_failed))
            assertFalse(fixture.hasText(R.string.settings_backup_not_saved))
            assertTrue("a finished write keeps its file: $deleted", !deleted.contains(output))
            // The next export must reach a real result of its own, not the abandoned one.
            fixture.startExport()
            fixture.await { fixture.hasText(R.string.password_backup_create) }
            fixture.typePassword("backup-pass")
            fixture.click(R.string.ui_ok)
            fixture.await { exports.size == 1 }
            assertEquals("the new request owns the result", output, (exports.single() as ExportNotice).output)
            assertTrue("the new request keeps its file: $deleted", !deleted.contains(output))
        }
    }

    /**
     * The window that started the write is gone and a new one owns the export state. The stale
     * completion must not report itself over the newer request.
     */
    @Test fun aWriteThatFinishesAfterANewExportTookOverKeepsTheNewState() {
        val stale = Fixture(this, failClose = false, protect = false, gate = Gate(), callback = true, output = output)
        val fresh = Fixture(this, failClose = false, protect = false, gate = null, callback = true, output = nextOutput)
        try {
            stale.startExport()
            stale.await { stale.hasText(R.string.password_backup_create) }
            stale.typePassword("backup-pass")
            stale.click(R.string.ui_ok)
            assertTrue("the stale write must be running", stale.writing())
            assertTrue("the stale write must reach the document", stale.gate!!.entered.await(5, TimeUnit.SECONDS))
            stale.controller.pause().stop()
            stale.frame()

            fresh.startExport()
            fresh.await { fresh.hasText(R.string.password_backup_create) }
            fresh.typePassword("backup-pass")
            fresh.click(R.string.ui_ok)
            fresh.await { exports.size == 1 }
            assertEquals("the new request owns the result", nextOutput, (exports.single() as ExportNotice).output)

            stale.gate!!.release.countDown()
            stale.await { !stale.writing() }
            stale.frame()
            assertEquals("a stale write must not report over the new request: $exports", 1, exports.size)
            assertEquals(nextOutput, (exports.single() as ExportNotice).output)
            assertTrue("the new request keeps its file: $deleted", !deleted.contains(nextOutput))
        } finally {
            stale.close()
            fresh.close()
        }
    }

    /** A failing late write must not raise the failure dialog either, but its leftover is removed. */
    @Test fun aFailedWriteAfterTheWindowWasClearedShowsNoFailureDialog() {
        withFixture(failClose = true, protect = false, gate = Gate()) { fixture ->
            fixture.startExport()
            fixture.await { fixture.hasText(R.string.password_backup_create) }
            fixture.typePassword("backup-pass")
            fixture.click(R.string.ui_ok)
            assertTrue("the write must be running", fixture.writing())
            assertTrue("the write must reach the document", fixture.gate!!.entered.await(5, TimeUnit.SECONDS))
            fixture.controller.pause().stop()
            fixture.frame()
            fixture.gate!!.release.countDown()
            fixture.await { !fixture.writing() }
            fixture.await { deleted.contains(output) }
            fixture.controller.start().resume()
            fixture.frame()
            assertFalse("a late failure must not reopen the failure dialog",
                fixture.hasText(R.string.settings_backup_failed))
            assertFalse(fixture.hasText(R.string.settings_backup_not_saved))
            assertFalse(fixture.hasText(R.string.settings_exported))
            assertTrue(exports.isEmpty())
        }
    }

    /** Leaving with the password dialog open must drop the empty document and report nothing. */
    @Test fun clearingTheWindowWhileThePasswordDialogIsOpenLeavesNoResult() {
        withFixture { fixture ->
            fixture.startExport()
            fixture.await { fixture.hasText(R.string.password_backup_create) }
            fixture.controller.pause().stop()
            fixture.frame()
            fixture.controller.start().resume()
            fixture.frame()
            fixture.await { deleted.contains(output) }
            assertFalse(fixture.hasText(R.string.password_backup_create))
            assertFalse(fixture.hasText(R.string.settings_exported))
            assertFalse(fixture.hasText(R.string.backup_partial_title))
            assertTrue(exports.isEmpty())
            assertTrue(messages.isEmpty())
        }
    }

    /** Leaving with the precheck open must drop the empty document and report nothing. */
    @Test fun clearingTheWindowWhileThePrecheckIsOpenLeavesNoResult() {
        app.getSharedPreferences("search_engines", android.content.Context.MODE_PRIVATE).edit()
            .putString("custom_engines", "{not json").commit()
        withFixture(protect = false) { fixture ->
            fixture.startExport()
            fixture.await { fixture.hasText(R.string.backup_precheck_title) }
            fixture.controller.pause().stop()
            fixture.frame()
            fixture.controller.start().resume()
            fixture.frame()
            fixture.await { deleted.contains(output) }
            assertFalse(fixture.hasText(R.string.backup_precheck_title))
            assertFalse(fixture.hasText(R.string.password_backup_create))
            assertFalse(fixture.hasText(R.string.backup_partial_title))
            assertTrue(exports.isEmpty())
            assertTrue(messages.isEmpty())
        }
    }

    /** A result the user already closed must stay closed when the window is cleared. */
    @Test fun aDismissedResultDoesNotComeBackWhenTheWindowIsCleared() {
        withFixture(callback = false) { fixture ->
            fixture.startExport()
            fixture.await { fixture.hasText(R.string.password_backup_create) }
            fixture.typePassword("backup-pass")
            fixture.click(R.string.ui_ok)
            fixture.await { fixture.hasText(R.string.settings_exported) || fixture.hasText(R.string.backup_partial_title) }
            fixture.click(R.string.backup_done)
            fixture.await { !fixture.hasText(R.string.settings_exported) && !fixture.hasText(R.string.backup_partial_title) }
            fixture.controller.pause().stop()
            fixture.controller.start().resume()
            fixture.frame()
            assertFalse(fixture.hasText(R.string.settings_exported))
            assertFalse(fixture.hasText(R.string.backup_partial_title))
            assertFalse(fixture.hasText(R.string.backup_not_backed_up))
            assertTrue("a finished write keeps its file: $deleted", !deleted.contains(output))
        }
    }

    @Test fun autoMigrationStillRequiresEveryGroup() = runBlocking {
        app.getSharedPreferences("search_engines", android.content.Context.MODE_PRIVATE).edit()
            .putString("custom_engines", "{not json").commit()
        app.passwords.initialize()
        app.passwords.protect("master".toCharArray())
        val error = assertThrows(SettingsBackupException::class.java) {
            runBlocking { app.settingsTransfer.collectMigration("test", Bundle(), partial = false) }
        }
        assertEquals(listOf("webSearch"), error.groups)
    }

    @Test fun categorySelectionKeepsDownloadHistoryIndependentAndShowsMixedStates() {
        withFixture(protect = false) { fixture ->
            val activity = fixture.activity
            val browser = R.string.package_migration_group_browser
            val records = R.string.migration_group_download_records
            fixture.documents.exportFile()
            fixture.frame()
            fixture.await { fixture.hasText(R.string.backup_select_title) }
            assertTrue(fixture.hasText(R.string.backup_translation_keys))
            assertTrue(fixture.hasText(R.string.backup_without_files))
            assertFalse(fixture.hasText(R.string.search_engine_web))
            assertFalse(fixture.hasText(R.string.settings_group_home))
            fixture.expand(browser)
            fixture.click(R.string.ui_download_settings)
            assertEquals(ToggleableState.On, fixture.checkState(activity.getString(records)))
            assertEquals(ToggleableState.Indeterminate, fixture.checkState(activity.getString(browser)))
            assertEquals(ToggleableState.Indeterminate,
                fixture.checkState(activity.getString(R.string.backup_select_partial, 8, 1)))
            assertTrue(fixture.hasText(activity.getString(R.string.backup_items_selected, 5, 6)))
            fixture.click(browser)
            assertEquals(ToggleableState.On, fixture.checkState(activity.getString(R.string.ui_download_settings)))
            assertTrue(fixture.hasText(activity.getString(R.string.backup_select_all, 9, 9)))
            fixture.click(browser)
            assertEquals(ToggleableState.Off, fixture.checkState(activity.getString(R.string.migration_group_language)))
            assertEquals(ToggleableState.Off, fixture.checkState(activity.getString(R.string.package_migration_group_sites)))
            assertEquals(ToggleableState.On, fixture.checkState(activity.getString(records)))
            assertTrue(fixture.hasText(activity.getString(R.string.backup_select_all, 8, 9)))
            fixture.click(R.string.action_cancel)
        }
    }

    @Test fun emptySelectionDisablesNextAndCancelCreatesNoFile() {
        withFixture(protect = false) { fixture ->
            fixture.documents.exportFile()
            fixture.frame()
            fixture.await { fixture.hasText(R.string.backup_select_title) }
            assertTrue(fixture.isEnabled(R.string.backup_select_next))
            // Toggle select-all off -> 0/9 selected -> Next disabled.
            fixture.clickContaining(fixture.activity.getString(R.string.backup_select_all, 9, 9))
            assertTrue(fixture.hasText(fixture.activity.getString(R.string.backup_select_all, 0, 9)))
            assertFalse("empty selection must disable Next", fixture.isEnabled(R.string.backup_select_next))
            // Cancel does not launch the system document picker.
            fixture.click(R.string.action_cancel)
            assertFalse(fixture.hasText(R.string.backup_select_title))
            assertNull(shadowOf(fixture.activity).nextStartedActivityForResult)
            assertTrue(deleted.isEmpty())
            assertTrue(exports.isEmpty())
        }
    }

    @Test fun unselectedDamagedVaultSkipsUnlockAndExportsChosenGroupsAsSuccess() {
        File(app.noBackupFilesDir, "passwords.json").writeText("{not json")
        withFixture(protect = false, callback = false) { fixture ->
            fixture.startExport(selectOnly = setOf(
                R.string.settings_group_browser,
                R.string.settings_group_home,
                R.string.backup_library,
            ))
            // Passwords were not selected, so no precheck and no vault unlock prompt.
            fixture.await { fixture.hasText(R.string.password_backup_create) }
            fixture.typePassword("backup-pass")
            fixture.click(R.string.ui_ok)
            fixture.await { fixture.hasText(R.string.settings_exported) }
            assertFalse("unselected groups must not be reported as partial failure", fixture.hasText(R.string.backup_partial_title))
            assertFalse(fixture.hasText(R.string.backup_not_backed_up))
            assertTrue(fixture.hasText(R.string.backup_backed_up))
            assertTrue(fixture.hasText(R.string.settings_group_browser))
            assertTrue(fixture.hasText(R.string.settings_group_home))
            assertTrue(fixture.hasText(R.string.backup_library))
            assertFalse(fixture.hasText(R.string.package_migration_group_passwords))
        }
    }

    @Test fun threeSelectedWithOneUnreadableListsOnlySelectedGroupsInPrecheckAndResult() {
        app.getSharedPreferences("search_engines", android.content.Context.MODE_PRIVATE).edit()
            .putString("custom_engines", "{not json").commit()
        withFixture(protect = false) { fixture ->
            fixture.startExport(selectOnly = setOf(
                R.string.settings_group_browser,
                R.string.search_engine_web,
                R.string.context_search_image,
            ))
            fixture.await { fixture.hasText(R.string.backup_precheck_title) }
            val precheckTexts = fixture.texts()
            assertTrue(fixture.activity.getString(R.string.search_engine_web) in precheckTexts)
            assertTrue(fixture.activity.getString(R.string.settings_group_browser) in precheckTexts)
            assertTrue(fixture.activity.getString(R.string.context_search_image) in precheckTexts)
            assertFalse("unselected passwords must not appear in precheck", fixture.activity.getString(R.string.package_migration_group_passwords) in precheckTexts)
            fixture.click(R.string.backup_partial_action)
            fixture.await { fixture.hasText(R.string.password_backup_create) }
            fixture.typePassword("backup-pass")
            fixture.click(R.string.ui_ok)
            fixture.await { exports.size == 1 }
            val notice = exports.single() as ExportNotice
            assertEquals(listOf("webSearch"), notice.failedGroups)
            assertEquals(listOf("browser", "imageSearch"), notice.writtenGroups)
            assertEquals(SettingsBackup.ALL_GROUPS.filter { it !in listOf("browser", "imageSearch") }, notice.missingGroups)
        }
    }

    @Test fun singleSelectedFailedGroupWritesNoFileAndReportsFailure() {
        app.getSharedPreferences("search_engines", android.content.Context.MODE_PRIVATE).edit()
            .putString("custom_engines", "{not json").commit()
        withFixture(protect = false) { fixture ->
            fixture.startExport(selectOnly = setOf(R.string.search_engine_web))
            fixture.await { fixture.hasText(R.string.settings_backup_failed) }
            fixture.await { deleted.contains(output) }
            assertTrue(exports.isEmpty())
            assertFalse(fixture.hasText(R.string.password_backup_create))
        }
    }

    @Test fun stalePickerResultWithoutSelectionContextDeletesDocumentInsteadOfExpandingToAll() {
        withFixture(protect = false) { fixture ->
            // Start picker normally, then simulate lost selection context before callback fires.
            fixture.documents.exportFile()
            fixture.frame()
            fixture.await { fixture.hasText(R.string.backup_select_title) }
            fixture.click(R.string.backup_select_next)
            val request = shadowOf(fixture.activity).nextStartedActivityForResult
            assertNotNull(request)
            // Clear pendingSelectedGroups to simulate lost context.
            SettingsDocuments::class.java.getDeclaredField("pendingSelectedGroups")
                .apply { isAccessible = true }.set(fixture.documents, null)
            assertTrue(fixture.activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK,
                Intent().setData(output)))
            fixture.frame()
            fixture.await { deleted.contains(output) }
            assertFalse(fixture.hasText(R.string.password_backup_create))
            assertTrue(exports.isEmpty())
        }
    }

    @Test fun previousSelectionDoesNotLeakIntoNextExport() {
        withFixture(protect = false) { fixture ->
            fixture.startExport(selectOnly = setOf(R.string.settings_group_home))
            fixture.await { fixture.hasText(R.string.password_backup_create) }
            fixture.click(R.string.action_cancel)
            fixture.await { deleted.contains(output) }

            fixture.documents.exportFile()
            fixture.frame()
            fixture.await { fixture.hasText(R.string.backup_select_title) }
            assertTrue(fixture.hasText(fixture.activity.getString(R.string.backup_select_all, 9, 9)))
        }
    }

    @Test fun unavailableDocumentPickerReportsFailureAndAllowsSubsequentExport() {
        withFixture(protect = false) { fixture ->
            fixture.activity.throwPickerNotFound = true
            fixture.documents.exportFile()
            fixture.frame()
            fixture.await { fixture.hasText(R.string.backup_select_title) }
            fixture.click(R.string.backup_select_next)
            assertFalse(fixture.hasText(R.string.backup_select_title))
            assertEquals(listOf(fixture.activity.getString(R.string.settings_backup_failed)), messages)
            assertFalse(fixture.documents.hasActiveExport)

            fixture.documents.importFile()
            fixture.frame()
            assertEquals(
                listOf(
                    fixture.activity.getString(R.string.settings_backup_failed),
                    fixture.activity.getString(R.string.settings_import_invalid),
                ),
                messages,
            )

            // Once a picker becomes available, exporting again works cleanly.
            fixture.activity.throwPickerNotFound = false
            fixture.startExport(selectOnly = setOf(R.string.settings_group_home))
            fixture.await { fixture.hasText(R.string.password_backup_create) }
            fixture.click(R.string.action_cancel)
            fixture.await { deleted.contains(output) }
        }
    }

    @Test fun selectionDraftAndPendingGroupsSurviveActivityRecreation() {
        val state = Bundle()
        withFixture(protect = false) { fixture ->
            fixture.documents.exportFile()
            fixture.frame()
            fixture.await { fixture.hasText(R.string.backup_select_title) }
            fixture.clickContaining(fixture.activity.getString(R.string.backup_select_all, 9, 9))
            fixture.expand(R.string.backup_home)
            fixture.click(R.string.settings_group_home)
            fixture.click(R.string.backup_library)
            assertTrue(fixture.hasText(fixture.activity.getString(R.string.backup_select_partial, 1, 1)))
            fixture.controller.saveInstanceState(state)
        }

        // Recreate with saved state: selection dialog stays open with the same 2 selected groups.
        val scheduler = TestCoroutineScheduler()
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler) + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        val controller = Robolectric.buildActivity(SettingsDocumentsTestActivity::class.java).create(state)
        val activity = controller.get()
        val view = ComposeView(activity)
        val restored = SettingsDocuments(
            activity, scope, { Bundle() }, messages::add,
            PasswordAccess(activity, scope, app.passwords, messages::add),
        )
        activity.documents = restored
        val pendingState = Bundle()
        try {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            view.setContent { PureBrowserTheme { restored.Dialogs() } }
            activity.setContentView(view)
            controller.start().resume().visible()
            scheduler.runCurrent()
            Snapshot.sendApplyNotifications()
            clock.sendFrame(scheduler.currentTime * 1_000_000)
            scheduler.runCurrent()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(restored.hasActiveExport)
            // Confirm selection -> launches SAF picker -> saveInstanceState while picker is open.
            val dialog = ShadowDialog.getLatestDialog()
            assertNotNull("restored selection dialog must be showing", dialog)
            val nextText = activity.getString(R.string.backup_select_next)
            val nodes = mutableListOf<SemanticsNode>()
            fun collect(n: SemanticsNode) { nodes += n; n.children.forEach(::collect) }
            fun walk(v: View) {
                if (v is ViewRootForTest) collect(v.semanticsOwner.unmergedRootSemanticsNode)
                if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            walk(dialog.window!!.decorView)
            val texts = nodes.flatMap { it.config.getOrNull(SemanticsProperties.Text)?.map { t -> t.text }.orEmpty() }
            assertTrue(activity.getString(R.string.backup_select_partial, 1, 1) in texts)
            val nextNode = nodes.firstNotNullOf { n ->
                if (n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == nextText } != true) null
                else generateSequence(n) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
            }
            nextNode.config[SemanticsActions.OnClick].action!!.invoke()
            scheduler.runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            // Simulate Activity stopping while SAF picker is open, then saving instance state.
            controller.pause().stop()
            controller.saveInstanceState(pendingState)
        } finally {
            ShadowDialog.getLatestDialog()?.dismiss()
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            controller.destroy()
        }

        // Recreate while SAF picker is still open: pendingSelectedGroups must still be preserved.
        val c2 = Robolectric.buildActivity(SettingsDocumentsTestActivity::class.java).create(pendingState)
        val a2 = c2.get()
        val s2 = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        try {
            val d2 = SettingsDocuments(a2, s2, { Bundle() }, messages::add, PasswordAccess(a2, s2, app.passwords, messages::add))
            a2.documents = d2
            val pending = SettingsDocuments::class.java.getDeclaredField("pendingSelectedGroups")
                .apply { isAccessible = true }.get(d2) as? List<*>
            assertEquals(listOf("home", "library"), pending)
        } finally {
            s2.cancel()
            c2.destroy()
        }
    }

    @Test fun unselectedTabsNeverInvokesSnapshotCallback() {
        var tabSnapshots = 0
        val controller = Robolectric.buildActivity(SettingsDocumentsTestActivity::class.java).create()
        val activity = controller.get()
        val scheduler = TestCoroutineScheduler()
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler) + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        val view = ComposeView(activity)
        val documents = SettingsDocuments(
            activity, scope,
            snapshotTabs = { tabSnapshots++; Bundle() },
            message = messages::add,
            passwords = PasswordAccess(activity, scope, app.passwords, messages::add),
            onExported = { exports += it },
        )
        activity.documents = documents
        try {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            view.setContent { PureBrowserTheme { documents.Dialogs() } }
            activity.setContentView(view)
            controller.start().resume().visible()
            fun pump() {
                scheduler.runCurrent(); Snapshot.sendApplyNotifications(); scheduler.runCurrent()
                clock.sendFrame(scheduler.currentTime * 1_000_000); scheduler.runCurrent(); shadowOf(Looper.getMainLooper()).idle()
            }
            fun clickDialogText(target: String) {
                val dialog = ShadowDialog.getLatestDialog()
                assertNotNull("Expected dialog for '$target'", dialog)
                val nodes = mutableListOf<SemanticsNode>()
                fun collect(n: SemanticsNode) { nodes += n; n.children.forEach(::collect) }
                fun walk(v: View) {
                    if (v is ViewRootForTest) collect(v.semanticsOwner.unmergedRootSemanticsNode)
                    if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
                walk(dialog.window!!.decorView)
                val node = nodes.firstNotNullOf { n ->
                    if (n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == target } != true) null
                    else generateSequence(n) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
                }
                node.config[SemanticsActions.OnClick].action!!.invoke()
                pump()
            }
            pump()
            documents.exportFile()
            pump()
            // Unselect all, then select only the combined homepage category (tabs unselected).
            clickDialogText(activity.getString(R.string.backup_select_all, 9, 9))
            clickDialogText(activity.getString(R.string.backup_home))
            clickDialogText(activity.getString(R.string.backup_select_next))
            val req = shadowOf(activity).nextStartedActivityForResult
            assertNotNull(req)
            activity.activityResultRegistry.dispatchResult(req.requestCode, Activity.RESULT_OK, Intent().setData(output))
            val deadline = System.nanoTime() + 10_000_000_000L
            while (System.nanoTime() < deadline) {
                pump()
                val pending = SettingsDocuments::class.java.getDeclaredField("pendingExport")
                    .apply { isAccessible = true }.get(documents)
                if (pending != null) break
                Thread.sleep(20)
            }
            assertNotNull(
                "beginExport must finish collecting and reach pendingExport",
                SettingsDocuments::class.java.getDeclaredField("pendingExport").apply { isAccessible = true }.get(documents),
            )
            assertEquals("snapshotTabs must never run when tabs group is unselected", 0, tabSnapshots)
        } finally {
            ShadowDialog.getLatestDialog()?.dismiss()
            view.disposeComposition(); recomposer.cancel(); scope.cancel(); controller.destroy()
        }
    }

    @Test fun activityDestroyCleansUnwrittenExportAcrossUnlockPrecheckAndPasswordStagesButKeepsWriting() {
        fun awaitDeleted(uri: Uri) {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (System.nanoTime() < deadline && uri !in deleted) Thread.sleep(10)
            assertTrue("Expected abandoned export $uri to be deleted on Activity destroy", uri in deleted)
        }

        // 1) Set-password stage (exportUri != null, !writing) -> destroyed on config/dark-mode change -> deleted.
        deleted.clear()
        val uPassword = Uri.parse("content://migration.export/recreate-password.json")
        val c1 = Robolectric.buildActivity(SettingsDocumentsTestActivity::class.java).create()
        val a1 = c1.get()
        val s1 = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val d1 = SettingsDocuments(a1, s1, { Bundle() }, messages::add, PasswordAccess(a1, s1, app.passwords, messages::add))
        a1.documents = d1
        c1.start().resume()
        SettingsDocuments::class.java.getDeclaredMethod("setExportUri", Uri::class.java).apply { isAccessible = true }.invoke(d1, uPassword)
        c1.pause().stop().destroy()
        s1.cancel()
        awaitDeleted(uPassword)

        // 2) Partial-failure precheck stage (precheck != null) -> destroyed -> deleted.
        deleted.clear()
        val uPrecheck = Uri.parse("content://migration.export/recreate-precheck.json")
        val c2 = Robolectric.buildActivity(SettingsDocumentsTestActivity::class.java).create()
        val a2 = c2.get()
        val s2 = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val d2 = SettingsDocuments(a2, s2, { Bundle() }, messages::add, PasswordAccess(a2, s2, app.passwords, messages::add))
        a2.documents = d2
        c2.start().resume()
        val export = runBlocking { app.settingsTransfer.collectMigration("1.0.0", Bundle(), partial = true, selectedGroups = setOf("home")) }
        val precheckCls = Class.forName("com.purebrowser.backup.SettingsDocuments\$ExportPrecheck")
        val precheckObj = precheckCls.getDeclaredConstructor(Uri::class.java, MigrationExport::class.java)
            .apply { isAccessible = true }.newInstance(uPrecheck, export)
        SettingsDocuments::class.java.getDeclaredMethod("setPrecheck", precheckCls).apply { isAccessible = true }.invoke(d2, precheckObj)
        c2.pause().stop().destroy()
        s2.cancel()
        awaitDeleted(uPrecheck)

        // 3) Unlock stage (pendingUnlockUri != null) -> destroyed -> deleted.
        deleted.clear()
        val uUnlock = Uri.parse("content://migration.export/recreate-unlock.json")
        val c3 = Robolectric.buildActivity(SettingsDocumentsTestActivity::class.java).create()
        val a3 = c3.get()
        val s3 = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val d3 = SettingsDocuments(a3, s3, { Bundle() }, messages::add, PasswordAccess(a3, s3, app.passwords, messages::add))
        a3.documents = d3
        c3.start().resume()
        SettingsDocuments::class.java.getDeclaredField("pendingUnlockUri").apply { isAccessible = true }.set(d3, uUnlock)
        SettingsDocuments::class.java.getDeclaredMethod("setUnlockingExport", Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(d3, true)
        c3.pause().stop().destroy()
        s3.cancel()
        awaitDeleted(uUnlock)

        // 4) Writing stage (writing == true) -> destroyed -> MUST NOT delete in-flight file!
        deleted.clear()
        val uWriting = Uri.parse("content://migration.export/recreate-writing.json")
        val c4 = Robolectric.buildActivity(SettingsDocumentsTestActivity::class.java).create()
        val a4 = c4.get()
        val s4 = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val d4 = SettingsDocuments(a4, s4, { Bundle() }, messages::add, PasswordAccess(a4, s4, app.passwords, messages::add))
        a4.documents = d4
        c4.start().resume()
        SettingsDocuments::class.java.getDeclaredMethod("setExportUri", Uri::class.java).apply { isAccessible = true }.invoke(d4, uWriting)
        SettingsDocuments::class.java.getDeclaredField("writing").apply { isAccessible = true }.set(d4, true)
        c4.pause().stop().destroy()
        s4.cancel()
        Thread.sleep(150)
        assertFalse("In-flight write URI must never be deleted on Activity destroy", uWriting in deleted)
    }
}
