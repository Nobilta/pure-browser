package com.purebrowser.backup

import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModelProvider
import com.purebrowser.App
import com.purebrowser.MainActivity
import com.purebrowser.R
import com.purebrowser.download.closeAndAwait
import com.purebrowser.password.PasswordAccess
import com.purebrowser.password.PasswordStore
import com.purebrowser.tabs.BrowserSessionState
import com.purebrowser.tabs.BrowserSessionStateTest
import com.purebrowser.tabs.TabManager
import com.purebrowser.tabs.resetApplicationFactory
import com.purebrowser.ui.shell.FirstUsePreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34], application = App::class,
    shadows = [BrowserSessionStateTest.NoProfiles::class, ImportConcurrencyRaceTest.BlockingLocaleShadow::class],
)
@LooperMode(LooperMode.Mode.PAUSED)
class ImportConcurrencyRaceTest {
    private val app get() = RuntimeEnvironment.getApplication() as App
    private val main get() = shadowOf(Looper.getMainLooper())
    private val controllers = mutableListOf<ActivityController<*>>()
    private val latches = mutableListOf<CountDownLatch>()
    private val scopes = mutableListOf<CoroutineScope>()

    @Implements(className = "android.app.LocaleManager")
    open class BlockingLocaleShadow : org.robolectric.shadows.ShadowLocaleManager() {
        companion object {
            @Volatile var entered: CountDownLatch? = null
            @Volatile var release: CountDownLatch? = null
        }

        @Implementation
        override fun setApplicationLocales(packageName: String, locales: android.os.LocaleList, required: Boolean) {
            val gate = entered
            val open = release
            if (gate != null && open != null) {
                gate.countDown()
                check(open.await(15, TimeUnit.SECONDS)) { "Timed out waiting to release import A" }
            }
            super.setApplicationLocales(packageName, locales, required)
        }
    }

    @Before fun setUp() {
        resetApplicationFactory()
        BlockingLocaleShadow.entered = null
        BlockingLocaleShadow.release = null
        FirstUsePreferences(app).markSeen("welcome_seen")
        app.getSharedPreferences("browser_preferences", 0).edit()
            .putBoolean("auto_check_updates", false)
            .putBoolean("incognito_enabled", false)
            .commit()
        app.getSharedPreferences("browser_settings", 0).edit()
            .putBoolean("restore_last_session", false).commit()
        app.getSharedPreferences("normal_tabs", 0).edit().clear().commit()
        app.getSharedPreferences("package_migration", 0).edit().putBoolean("used", true).commit()
        app.consumeImportOutcome()
    }

    @After fun tearDown() {
        latches.forEach { while (it.count > 0) it.countDown() }
        latches.clear()
        scopes.forEach { it.cancel() }
        scopes.clear()
        controllers.forEach { runCatching { it.pause().stop().destroy() } }
        controllers.clear()
        BlockingLocaleShadow.entered = null
        BlockingLocaleShadow.release = null
        app.consumeImportOutcome()
        app.downloadHandler.closeAndAwait()
    }

    private fun pumpUntil(label: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 12_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            main.idleFor(Duration.ofMillis(25))
            Thread.sleep(10)
        }
        main.idleFor(Duration.ofMillis(50))
        assertTrue("Timed out waiting for: $label; outcome=${app.importOutcome.value}", condition())
    }

    private fun tabsBackup(urls: List<String>, group: String = "tabs"): SettingsBackup {
        val source = TabManager().apply {
            urls.forEachIndexed { index, url -> createTab(url, title = "Title $index") }
            closeTab(0) // drop TabManager's initial blank tab
            switchToIndex(urls.lastIndex)
        }
        val bundle = source.snapshotMetadata()
        source.cleanup()
        return runBlocking {
            app.settingsTransfer.collectMigration(
                "test", bundle, partial = true, selectedGroups = setOf(group, "language"),
            ).backup
        }
    }

    private fun prefsOnlyBackup(): SettingsBackup = SettingsBackup(
        SettingsBackup.FORMAT_ID, SettingsBackup.SCHEMA_VERSION, "test", "2026-12-24T00:00:00Z",
        BackupSettings(browser = BackupBrowser(theme = "DARK")),
    )

    private class HostActivity : ComponentActivity()

    private fun documentsHost(
        scope: CoroutineScope,
        messages: MutableList<String>,
    ): Pair<ActivityController<HostActivity>, SettingsDocuments> {
        val controller = Robolectric.buildActivity(HostActivity::class.java).create()
        val activity = controller.get()
        val documents = SettingsDocuments(
            activity, scope, { Bundle() }, messages::add,
            PasswordAccess(activity, scope, PasswordStore(activity), messages::add),
        )
        controller.start().resume().visible()
        controllers += controller
        return controller to documents
    }

    private fun documentsBusy(documents: SettingsDocuments): Boolean =
        SettingsDocuments::class.java.getDeclaredMethod("getBusy").apply { isAccessible = true }
            .invoke(documents) as Boolean

    private fun pauseFirstImportAtLanguage(): Triple<SettingsBackup, CountDownLatch, CountDownLatch> {
        val urls = listOf("https://one.example/a", "https://two.example/b", "https://three.example/c")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        latches += release
        BlockingLocaleShadow.entered = entered
        BlockingLocaleShadow.release = release
        return Triple(tabsBackup(urls), entered, release)
    }

    @Test fun cloudReadersWaitForEachOtherWithoutReportingAnImport() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            SettingsTransfer.withCloudLibrary { release.await() }
        }
        val next = async(start = CoroutineStart.UNDISPATCHED) { SettingsTransfer.withCloudLibrary { "ready" } }
        try {
            assertFalse(next.isCompleted)
        } finally { release.complete(Unit) }
        first.join()
        assertEquals("ready", next.await())
    }

    @Test fun confirmedImportWaitsForCloudSyncAndOnlyOneRestoreIsApplied() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val cloud = launch(start = CoroutineStart.UNDISPATCHED) {
            SettingsTransfer.withCloudLibrary { release.await() }
        }
        val backup = prefsOnlyBackup()
        val restore = async(start = CoroutineStart.UNDISPATCHED) { app.settingsTransfer.apply(backup) }
        try {
            assertFalse("The confirmed restore must wait for the active cloud operation", restore.isCompleted)
            assertTrue(app.settingsTransfer.apply(backup).importBusy)
        } finally { release.complete(Unit) }
        cloud.join()
        assertTrue("browser" in restore.await().applied)
    }

    @Test fun lockRejectionDoesNotClearRunningImportTabsOrStealItsOutcome() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scopes += scope
        val messages = mutableListOf<String>()
        val (_, documents) = documentsHost(scope, messages)
        val (backupA, entered, release) = pauseFirstImportAtLanguage()
        val expectedUrls = listOf("https://one.example/a", "https://two.example/b", "https://three.example/c")

        app.runSettingsImport(backupA, false)
        assertTrue(app.importInProgress.value)
        pumpUntil("A reached post-tabs group") { entered.count == 0L }
        assertNull("A has not published an outcome yet", app.importOutcome.value)
        assertTrue(documentsBusy(documents))

        // Independent busy notice from the rejected import B.
        val busyEvent = java.util.concurrent.atomic.AtomicInteger(0)
        val collector = scope.launch { app.importBusyNotices.collect { busyEvent.incrementAndGet() } }
        val backupB = tabsBackup(listOf("https://other.example/x"))
        app.runSettingsImport(backupB, false)
        pumpUntil("B's lock rejection surfaced on busy channel") {
            busyEvent.get() >= 1 && messages.contains(activityText())
        }
        main.idleFor(Duration.ofMillis(50))
        assertNull("Rejected import B must not occupy the outcome slot", app.importOutcome.value)
        assertTrue("A is still running", app.importInProgress.value)
        assertTrue(documentsBusy(documents))

        // A new window starting with restore_last_session=false wipes normal_tabs on startup
        // while A is still mid-flight; B's rejection already happened and must not cost A's tabs.
        release.countDown()
        pumpUntil("A outcome published") { app.importOutcome.value != null }
        val outcome = app.importOutcome.value!!
        assertTrue("tabs" in outcome.result.applied)
        assertFalse("tabs" in outcome.result.failed)
        assertSame(outcome.importedTabs, app.importedTabsSnapshot)
        assertEquals(expectedUrls, outcome.importedTabs!!.tabs.map { it.url })
        pumpUntil("A import finishes and clears in-progress") { !app.importInProgress.value }
        assertFalse(documentsBusy(documents))
        collector.cancel()

        ShadowChoreographer.setPaused(true)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        controllers += controller
        val session = ViewModelProvider(controller.get())[BrowserSessionState::class.java]
        pumpUntil("imported tabs restored once in new window") {
            app.importOutcome.value == null && session.normalTabs.tabs.map { it.url } == expectedUrls
        }
        assertEquals(2, session.normalTabs.currentIndex)
        assertNull(app.importedTabsSnapshot)
        controller.pause().stop().destroy()
        controllers.remove(controller)
    }

    private fun activityText(): String =
        app.getString(R.string.ui_in_progress)

    @Test fun nonOverlappingUnconsumedOutcomesNeverMixSnapshotsAcrossImports() {
        val firstUrls = listOf("https://a1.example/1", "https://a2.example/2")
        val job1 = app.runSettingsImport(tabsBackup(firstUrls), false)
        pumpUntil("first tabs import outcome") { app.importOutcome.value != null }
        val firstOutcome = app.importOutcome.value!!
        assertEquals(firstUrls, firstOutcome.importedTabs!!.tabs.map { it.url })

        // Second non-overlapping import without tabs replaces the single pending outcome slot;
        // its outcome carries no tabs snapshot and never borrows the first import's snapshot.
        val job2 = app.runSettingsImport(prefsOnlyBackup(), false)
        pumpUntil("second non-tabs outcome") {
            app.importOutcome.value !== firstOutcome && app.importOutcome.value != null
        }
        pumpUntil("job1 completed") { job1.isCompleted }
        pumpUntil("job2 completed") { job2.isCompleted }
        main.idleFor(Duration.ofMillis(50))
        val secondOutcome = app.importOutcome.value!!
        assertFalse("tabs" in secondOutcome.result.applied)
        assertNull(secondOutcome.importedTabs)
        assertNull(app.importedTabsSnapshot)

        // Two tabs imports: snapshot and outcome always belong to the same published instance.
        val thirdUrls = listOf("https://c1.example/1", "https://c2.example/2")
        val job3 = app.runSettingsImport(tabsBackup(thirdUrls), false)
        pumpUntil("third tabs outcome") {
            app.importOutcome.value !== secondOutcome && app.importOutcome.value != null
        }
        pumpUntil("job3 completed") { job3.isCompleted }
        main.idleFor(Duration.ofMillis(50))
        val thirdOutcome = app.importOutcome.value!!
        assertSame(thirdOutcome.importedTabs, app.importedTabsSnapshot)
        assertEquals(thirdUrls, thirdOutcome.importedTabs!!.tabs.map { it.url })
    }

    @Test fun lateConsumeFromOldOutcomeDoesNotClearNewlyPublishedOutcome() {
        val jobA = app.runSettingsImport(tabsBackup(listOf("https://old.example/a")), false)
        pumpUntil("outcome A") { app.importOutcome.value != null }
        val outcomeA = app.importOutcome.value!!
        pumpUntil("jobA completed") { jobA.isCompleted }
        app.consumeImportOutcome(outcomeA)
        assertNull(app.importOutcome.value)

        val jobB = app.runSettingsImport(tabsBackup(listOf("https://new.example/b")), false)
        pumpUntil("outcome B") { app.importOutcome.value != null }
        val outcomeB = app.importOutcome.value!!
        pumpUntil("jobB completed") { jobB.isCompleted }
        main.idleFor(Duration.ofMillis(50))
        assertNotSame(outcomeA, outcomeB)

        // Late consume from a stale window/collector holding outcomeA must be a no-op.
        app.consumeImportOutcome(outcomeA)
        assertSame(outcomeB, app.importOutcome.value)
        assertSame(outcomeB.importedTabs, app.importedTabsSnapshot)

        app.consumeImportOutcome(outcomeB)
        assertNull(app.importOutcome.value)
        assertNull(app.importedTabsSnapshot)
    }

    @Test fun settingsDocumentsBlocksConfirmAndPickerWhileImportRuns() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scopes += scope
        val messages = mutableListOf<String>()
        val (controller, documents) = documentsHost(scope, messages)
        val (backupA, entered, release) = pauseFirstImportAtLanguage()

        app.runSettingsImport(backupA, false)
        pumpUntil("A entered post-tabs group") { entered.count == 0L }
        assertTrue(app.importInProgress.value)
        assertTrue(documentsBusy(documents))

        // Direct double-confirm guard at the onApply entry point.
        val backupB = tabsBackup(listOf("https://blocked.example/b"))
        documents.confirmImport(backupB)
        main.idleFor(Duration.ofMillis(50))
        assertTrue(messages.contains(activityText()))

        // Opening a new import document is also blocked while an import is running.
        documents.importFile()
        main.idleFor(Duration.ofMillis(50))
        assertNull(shadowOf(controller.get()).nextStartedActivityForResult)

        release.countDown()
        pumpUntil("A outcome published") { app.importOutcome.value != null }
        pumpUntil("import completed") { !app.importInProgress.value }
        assertFalse(documentsBusy(documents))

        // Once idle again, confirmImport is accepted and replaces the pending outcome normally.
        documents.confirmImport(prefsOnlyBackup())
        pumpUntil("post-import confirm accepted") {
            app.importOutcome.value?.result?.applied?.contains("browser") == true
        }
        assertTrue(app.importOutcome.value!!.result.importedTabs == null)
    }
}
