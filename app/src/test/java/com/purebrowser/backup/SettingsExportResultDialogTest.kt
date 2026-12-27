package com.purebrowser.backup

import android.app.Application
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
import com.purebrowser.R
import com.purebrowser.ui.settings.backupCategories
import com.purebrowser.ui.settings.backupGroupTitles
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

/** The migration bridge's manual save renders the same result dialog as the ordinary backup. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h720dp-mdpi")
class SettingsExportResultDialogTest {
    private val notice = ExportNotice(Uri.parse("content://backup.test/out.json"), emptyList())

    private fun ui(tag: String, block: (Fixture) -> Unit) {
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
        val viewed = mutableListOf<Uri>()
        val dismissals = mutableListOf<Int>()

        fun render(notice: ExportNotice) = render {
            SettingsExportResultDialog(notice, onViewFile = { viewed += notice.output }, onDismiss = { dismissals += 1 })
        }

        fun render(content: @androidx.compose.runtime.Composable () -> Unit) {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            view.setContent {
                PureBrowserTheme { content() }
            }
            activity.get().setContentView(view)
            frame()
        }

        fun click(textRes: Int) {
            val text = activity.get().getString(textRes)
            val clickable = nodes().firstNotNullOfOrNull { node ->
                if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } != true) return@firstNotNullOfOrNull null
                generateSequence(node) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
            } ?: throw AssertionError("Clickable text missing: $text")
            clickable.config[SemanticsActions.OnClick].action?.invoke()
            frame()
        }

        fun texts(): List<String> = nodes().flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
        }

        fun hasText(stringRes: Int): Boolean = activity.get().getString(stringRes) in texts()
        fun hasText(text: String): Boolean = text in texts()
        fun string(res: Int): String = activity.get().getString(res)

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

    @Test fun categoriesCoverEachStoredIdOnceAndPartialResultsNameOnlyActualMembers() {
        assertEquals(SettingsBackup.ALL_GROUPS.sorted(), backupCategories.flatMap { it.ids }.sorted())
        assertEquals(listOf(R.string.backup_home), backupGroupTitles(listOf("shortcuts", "home")))
        assertEquals(listOf(R.string.migration_group_shortcuts, R.string.migration_group_language,
            R.string.ui_download_settings, R.string.migration_group_download_records),
            backupGroupTitles(listOf("language", "downloads", "shortcuts", "downloadRecords")))
        assertEquals(listOf(R.string.settings_group_home, R.string.search_engine_web),
            backupGroupTitles(listOf("home", "webSearch")))
    }

    @Test fun schemaTwoPreviewListsRestorableGroupsWithoutPromisingPasswords() = ui("legacy") { fixture ->
        val migration = BrowserMigrationCodec.decode(org.json.JSONObject(), SettingsBackup.ALL_GROUPS.toSet())
        val backup = SettingsBackup(SettingsBackup.FORMAT_ID, SettingsBackup.MIGRATION_VERSION,
            "", "", BackupSettings(), migration)
        val summary = ImportPreview("", "", emptyList(), null, null, null, null, null, emptyList(),
            false, false, null, null)
        fixture.render {
            com.purebrowser.ui.settings.ImportPreviewDialog(backup, summary, {}, {})
        }
        assertTrue(fixture.hasText(R.string.backup_will_restore))
        assertTrue(fixture.hasText(R.string.backup_tabs))
        assertTrue(fixture.hasText(R.string.password_import_legacy))
        assertFalse(fixture.hasText(R.string.package_migration_group_passwords))
        assertFalse(fixture.hasText(R.string.migration_contents))
    }

    @Test fun fullSuccessOffersViewFileDoneAndDetailsWithoutPartialLists() = ui("full") { fixture ->
        fixture.render(notice)
        assertTrue(fixture.hasText(R.string.settings_exported))
        assertTrue(fixture.hasText(R.string.migration_contents))
        assertTrue(fixture.hasText(R.string.backup_view_file))
        assertTrue(fixture.hasText(R.string.backup_done))
        assertTrue(fixture.hasText(R.string.backup_show_details))
        assertFalse(fixture.hasText(R.string.backup_not_backed_up))
        assertFalse(fixture.hasText(R.string.backup_backed_up))

        fixture.click(R.string.backup_show_details)
        assertTrue(fixture.hasText(R.string.backup_details))
        assertTrue(fixture.hasText(R.string.backup_backed_up))
        val expected = listOf(
            R.string.backup_library, R.string.backup_tabs, R.string.package_migration_group_passwords,
            R.string.backup_home, R.string.package_migration_group_browser, R.string.ui_ad_filtering,
            R.string.package_migration_group_scripts, R.string.backup_translation_reading,
            R.string.migration_group_download_records,
        ).map(fixture::string)
        assertEquals(expected, fixture.texts().filter { it in expected })
        assertFalse(fixture.hasText(R.string.search_engine_web))
        assertFalse(fixture.hasText(R.string.settings_group_home))
    }

    @Test fun partialSuccessListsNotBackedUpBeforeBackedUpAndKeepsViewFileAndDone() = ui("partial") { fixture ->
        fixture.render(ExportNotice(notice.output, listOf("passwords", "webSearch")))
        assertTrue(fixture.hasText(R.string.backup_partial_title))
        val texts = fixture.texts()
        val notBackedUp = texts.indexOf(fixture.string(R.string.backup_not_backed_up))
        val backedUp = texts.indexOf(fixture.string(R.string.backup_backed_up))
        assertTrue("not backed up heading must come first: $texts", notBackedUp in 0 until backedUp)
        val imageName = fixture.string(com.purebrowser.ui.settings.settingsGroupTitle("imageSearch")!!)
        val webName = fixture.string(R.string.search_engine_web)
        val passwordName = fixture.string(R.string.package_migration_group_passwords)
        assertTrue(passwordName in texts)
        assertTrue(webName in texts)
        assertTrue(imageName in texts)
        assertTrue("missing password must precede backed up engine", texts.indexOf(passwordName) < backedUp)
        assertTrue("backed up image half must follow the heading", texts.indexOf(imageName) > backedUp)
        assertTrue(fixture.hasText(R.string.backup_view_file))
        assertTrue(fixture.hasText(R.string.backup_done))
        assertFalse("partial result has no details button", fixture.hasText(R.string.backup_show_details))
    }

    @Test fun actionsReachTheCallerForViewFileAndDone() = ui("actions") { fixture ->
        fixture.render(ExportNotice(notice.output, listOf("scripts")))
        fixture.click(R.string.backup_view_file)
        assertEquals(listOf(notice.output), fixture.viewed)
        fixture.click(R.string.backup_done)
        assertEquals(listOf(1), fixture.dismissals)
    }

    @Test fun selectiveFullSuccessShowsSuccessAndChosenGroupsWithoutFailureList() = ui("selective-ok") { fixture ->
        val chosen = listOf("browser", "home", "library")
        val missing = SettingsBackup.ALL_GROUPS.filter { it !in chosen }
        fixture.render(ExportNotice(notice.output, missingGroups = missing, failedGroups = emptyList()))
        assertTrue(fixture.hasText(R.string.settings_exported))
        assertFalse(fixture.hasText(R.string.backup_partial_title))
        assertFalse(fixture.hasText(R.string.backup_not_backed_up))
        assertTrue(fixture.hasText(R.string.backup_backed_up))
        assertTrue(fixture.hasText(R.string.settings_group_browser))
        assertTrue(fixture.hasText(R.string.settings_group_home))
        assertTrue(fixture.hasText(R.string.backup_library))
        assertFalse(fixture.hasText(R.string.package_migration_group_passwords))
        assertFalse(fixture.hasText(R.string.package_migration_group_scripts))
        assertTrue(fixture.hasText(R.string.backup_view_file))
        assertTrue(fixture.hasText(R.string.backup_done))
    }

    @Test fun selectivePartialFailureShowsOnlyFailedAndWrittenSelectedGroups() = ui("selective-partial") { fixture ->
        val written = listOf("browser", "home")
        val failed = listOf("webSearch")
        val missing = SettingsBackup.ALL_GROUPS.filter { it !in written }
        fixture.render(ExportNotice(notice.output, missingGroups = missing, failedGroups = failed))
        assertTrue(fixture.hasText(R.string.backup_partial_title))
        assertTrue(fixture.hasText(R.string.backup_not_backed_up))
        assertTrue(fixture.hasText(R.string.backup_backed_up))
        assertTrue(fixture.hasText(R.string.search_engine_web))
        assertTrue(fixture.hasText(R.string.settings_group_browser))
        assertTrue(fixture.hasText(R.string.settings_group_home))
        assertFalse("unselected passwords must not appear", fixture.hasText(R.string.package_migration_group_passwords))
        assertFalse("unselected imageSearch must not appear", fixture.hasText(R.string.context_search_image))
    }
}
