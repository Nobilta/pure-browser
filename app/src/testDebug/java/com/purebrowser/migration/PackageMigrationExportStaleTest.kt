package com.purebrowser.migration

import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.content.pm.ResolveInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.State
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.purebrowser.App
import com.purebrowser.R
import com.purebrowser.backup.ExportNotice
import com.purebrowser.backup.SettingsDocuments
import com.purebrowser.ui.theme.PureBrowserTheme
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowDialog

/**
 * The bridge reports a finished manual save through its own window. A write that completes after
 * the window was cleared belongs to an operation the user already left, and a display-name query
 * that returns after the window was cleared must not reopen the result or rename a newer save.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34], application = App::class, qualifiers = "w360dp-h720dp-mdpi")
class PackageMigrationExportStaleTest {
    private val app get() = RuntimeEnvironment.getApplication() as App
    private val pm get() = app.packageManager
    private lateinit var originalPackageName: String
    private val first = Uri.parse("content://migration.export/first.json")
    private val second = Uri.parse("content://migration.export/second.json")
    private val deleted = CopyOnWriteArrayList<Uri>()
    private val queries = CopyOnWriteArrayList<Uri>()
    @Volatile private var writeGate: Gate? = null
    @Volatile private var queryGate: Gate? = null

    /** Holds the document stream, or the display-name query, until the test releases it. */
    private class Gate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    @Before fun setUp() {
        originalPackageName = app.packageName
        setPackageName(PackageMigration.NEW)
        // An already imported handoff keeps the bridge on a settled stage without leaving it.
        PackageMigration.preferences(app).edit().clear().putString("imported", "digest").commit()
        PackageMigration.backupFile(app).delete()
        File(app.noBackupFilesDir, "passwords.json").delete()
        app.getSharedPreferences("search_engines", Context.MODE_PRIVATE).edit().clear().commit()
        val signature = Signature("1234")
        shadowOf(pm).installPackage(packageInfo(PackageMigration.OLD, 115, signature))
        shadowOf(pm).installPackage(packageInfo(PackageMigration.NEW, 115, signature))
        val target = Intent().setComponent(android.content.ComponentName(PackageMigration.NEW,
            PackageMigrationActivity::class.java.name))
        shadowOf(pm).addResolveInfoForIntent(target, ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = PackageMigration.NEW
                name = PackageMigrationActivity::class.java.name
                exported = true
            }
        })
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
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                args: Array<out String>?, sort: String?): Cursor? {
                queries += uri
                val gate = queryGate
                if (gate != null && uri == second) {
                    gate.entered.countDown()
                    gate.release.await(10, TimeUnit.SECONDS)
                }
                return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME))
                    .apply { addRow(arrayOf(uri.lastPathSegment.orEmpty())) }
            }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
        }
        provider.attachInfo(app, ProviderInfo().apply { authority = "migration.export" })
        ShadowContentResolver.registerProviderInternal("migration.export", provider)
        shadowOf(app.contentResolver).registerOutputStreamSupplier(first) { java.io.ByteArrayOutputStream() }
        shadowOf(app.contentResolver).registerOutputStreamSupplier(second) {
            object : OutputStream() {
                override fun write(b: Int) = Unit
                override fun write(b: ByteArray, off: Int, len: Int) = Unit
                override fun close() {
                    writeGate?.let {
                        it.entered.countDown()
                        it.release.await(10, TimeUnit.SECONDS)
                    }
                }
            }
        }
    }

    @After fun close() {
        writeGate?.release?.countDown()
        queryGate?.release?.countDown()
        PackageMigration.preferences(app).edit().clear().commit()
        PackageMigration.backupFile(app).delete()
        File(app.noBackupFilesDir, "passwords.json").delete()
        setPackageName(originalPackageName)
        app.downloadHandler.close()
        app.filterController.close()
        app.bookmarks.close()
        app.history.close()
    }

    private fun packageInfo(name: String, code: Long, signature: Signature) = PackageInfo().apply {
        packageName = name
        longVersionCode = code
        signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(signature)) }
    }

    private fun setPackageName(name: String) {
        val base = field(app, ContextWrapper::class.java, "mBase")
        val loaded = field(base, base.javaClass, "mPackageInfo")
        loaded.javaClass.getDeclaredField("mPackageName").apply { isAccessible = true }.set(loaded, name)
        assertEquals(name, app.packageName)
    }

    private fun field(target: Any, type: Class<*>, name: String): Any {
        var current: Class<*>? = type
        while (current != null) {
            try {
                return current.getDeclaredField(name).apply { isAccessible = true }.get(target)!!
            } catch (_: NoSuchFieldException) { current = current.superclass }
        }
        error("Missing field $name")
    }

    private fun savedName(activity: PackageMigrationActivity): String =
        (field(activity, PackageMigrationActivity::class.java, "savedName\$delegate") as State<*>).value as String

    private fun exportNotice(activity: PackageMigrationActivity): ExportNotice? =
        (field(activity, PackageMigrationActivity::class.java, "exportNotice\$delegate") as State<*>).value as ExportNotice?

    /**
     * The bridge window with its real documents, callback and onStop; the dialogs are rendered by a
     * test-owned composition so the password submission can be driven deterministically.
     */
    private inner class Bridge(private val activity: PackageMigrationActivity) {
        val scheduler = TestCoroutineScheduler()
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler) + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        val documents = field(activity, PackageMigrationActivity::class.java, "documents") as SettingsDocuments
        private val view = ComposeView(activity)

        init {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            view.setContent { PureBrowserTheme { documents.Dialogs() } }
            activity.setContentView(view)
            frame()
        }

        /** Whether a password submission is still inside its write; read without touching the product. */
        fun writing(): Boolean = SettingsDocuments::class.java.getDeclaredField("writing")
            .apply { isAccessible = true }.getBoolean(documents)

        fun startExport(output: Uri) {
            documents.exportFile()
            frame()
            await { hasText(R.string.backup_select_title) }
            click(R.string.backup_select_next)
            val request = shadowOf(activity).nextStartedActivityForResult
            assertNotNull("export picker must open", request)
            assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK,
                Intent().setData(output)))
            frame()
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
            ShadowDialog.getLatestDialog()?.dismiss()
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            scheduler.runCurrent()
        }
    }

    private fun withBridge(block: (ActivityController<PackageMigrationActivity>, Bridge) -> Unit) {
        val controller = Robolectric.buildActivity(PackageMigrationActivity::class.java).setup()
        val bridge = Bridge(controller.get())
        try { block(controller, bridge) } finally {
            bridge.close()
            controller.pause().stop().destroy()
        }
    }

    @Test fun aWriteThatFinishesAfterTheBridgeWindowStoppedReportsNothing() {
        val gate = Gate()
        writeGate = gate
        withBridge { controller, bridge ->
            val activity = controller.get()
            bridge.startExport(second)
            bridge.await { bridge.hasText(R.string.password_backup_create) }
            bridge.typePassword("backup-pass")
            bridge.click(R.string.ui_ok)
            assertTrue("the write must be running", bridge.writing())
            bridge.await { gate.entered.count == 0L }
            controller.pause().stop()
            bridge.frame()
            gate.release.countDown()
            bridge.await { !bridge.writing() }
            assertEquals("a stale export must not report a saved name", "", savedName(activity))
            assertNull("a stale export must not reopen the result", exportNotice(activity))
            assertTrue("a stale export must not trigger onExported: $queries", queries.isEmpty())
            assertTrue("a finished write keeps its file: $deleted", !deleted.contains(second))
        }
    }

    @Test fun aLateDisplayNameQueryDoesNotOverwriteTheConfirmedName() {
        val gate = Gate()
        queryGate = gate
        withBridge { controller, bridge ->
            val activity = controller.get()
            bridge.startExport(first)
            bridge.await { bridge.hasText(R.string.password_backup_create) }
            bridge.typePassword("backup-pass")
            bridge.click(R.string.ui_ok)
            bridge.await { savedName(activity) == "first.json" }
            assertNotNull("the confirmed save must be reported", exportNotice(activity))
            assertEquals(first, exportNotice(activity)?.output)

            bridge.startExport(second)
            bridge.await { bridge.hasText(R.string.password_backup_create) }
            bridge.typePassword("backup-pass")
            bridge.click(R.string.ui_ok)
            assertTrue("the second write must be running", bridge.writing())
            // The finished write resumes on the composition dispatcher, so the query is only
            // reached while frames keep being pumped.
            bridge.await { gate.entered.count == 0L }
            controller.pause().stop()
            bridge.frame()
            gate.release.countDown()
            bridge.await { !bridge.writing() }
            bridge.frame()
            assertEquals("a stale query must not rename the newer save", "first.json", savedName(activity))
            assertNull("a stale query must not reopen the result", exportNotice(activity))
            assertTrue("both written files are kept: $deleted", deleted.isEmpty())
        }
    }
}
