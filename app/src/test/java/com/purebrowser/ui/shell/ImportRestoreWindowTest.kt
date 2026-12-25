package com.purebrowser.ui.shell

import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import com.purebrowser.App
import com.purebrowser.MainActivity
import com.purebrowser.backup.ApplyResult
import com.purebrowser.backup.BrowserMigrationCodec
import com.purebrowser.backup.ImportOutcome
import com.purebrowser.download.closeAndAwait
import com.purebrowser.tabs.BrowserSessionState
import com.purebrowser.tabs.BrowserSessionStateTest
import com.purebrowser.tabs.TabManager
import com.purebrowser.tabs.resetApplicationFactory
import kotlinx.coroutines.flow.MutableStateFlow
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
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ImportRestoreWindowTest {
    private val app get() = RuntimeEnvironment.getApplication() as App
    private val main get() = shadowOf(Looper.getMainLooper())
    private val openControllers = mutableListOf<ActivityController<MainActivity>>()

    @Before fun setUp() {
        resetApplicationFactory()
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
        openControllers.forEach { runCatching { it.pause().stop().destroy() } }
        openControllers.clear()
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
        assertTrue("Timed out waiting for: $label", condition())
    }

    private fun openWindow(): Pair<ActivityController<MainActivity>, BrowserSessionState> {
        // A shadow WebView has no renderer to finish the startup animation.
        ShadowChoreographer.setPaused(true)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        openControllers += controller
        val activity = controller.get()
        val session = ViewModelProvider(activity)[BrowserSessionState::class.java]
        pumpUntil("initial tab metadata load") { session.initialized }
        main.idleFor(Duration.ofMillis(100))
        return controller to session
    }

    private fun closeWindow(controller: ActivityController<MainActivity>) {
        openControllers.remove(controller)
        controller.pause().stop().destroy()
        main.idleFor(Duration.ofMillis(50))
    }

    private val expectedUrls = listOf(
        "https://one.example/start", "https://two.example/middle", "https://three.example/end",
    )
    private val expectedTitles = listOf("First title", "Second title", "Third title")

    private fun tabsBackup(): com.purebrowser.backup.SettingsBackup {
        val source = TabManager().apply {
            createTab("https://one.example/start")
            createTab("https://two.example/middle")
            createTab("https://three.example/end")
            closeTab(0) // drop TabManager's initial blank tab
            tabs[0].title = "First title"
            tabs[1].title = "Second title"
            tabs[2].title = "Third title"
            switchToIndex(2)
        }
        val bundle = source.snapshotMetadata()
        source.cleanup()
        return runBlocking {
            app.settingsTransfer.collectMigration(
                "test", bundle, partial = true, selectedGroups = setOf("tabs"),
            ).backup
        }
    }

    private fun publishOutcome(
        app: App,
        applied: List<String>,
        failed: List<String> = emptyList(),
        tabs: TabManager.StoredTabs? = null,
    ) {
        val stateField = App::class.java.getDeclaredField("importOutcomeState").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = stateField.get(app) as MutableStateFlow<ImportOutcome?>
        val result = ApplyResult(
            applied = applied, failed = failed, unmigrated = failed,
            displayApplied = applied, displayFailed = failed,
        )
        flow.value = ImportOutcome(result, false, false, tabs)
    }

    private fun assertRestoredOnce(session: BrowserSessionState) {
        assertEquals(expectedUrls, session.normalTabs.tabs.map { it.url })
        assertEquals(expectedTitles, session.normalTabs.tabs.map { it.title })
        assertEquals(2, session.normalTabs.currentIndex)
        assertEquals("https://three.example/end", session.normalTabs.currentTab?.url)
        assertNull(app.importOutcome.value)
        assertNull(app.importedTabsSnapshot)
    }

    private fun runImportUntilConsumed(session: BrowserSessionState, backup: com.purebrowser.backup.SettingsBackup) {
        app.runSettingsImport(backup, false)
        pumpUntil("import outcome consumed once") {
            app.importOutcome.value == null && session.normalTabs.tabs.map { it.url } == expectedUrls
        }
    }

    @Test fun pausedWindowLeavesTheOutcomePendingUntilItResumes() {
        val (controller, session) = openWindow()
        controller.pause()
        app.runSettingsImport(tabsBackup(), false)
        pumpUntil("outcome held for foreground window") { app.importOutcome.value != null }
        assertFalse(session.normalTabs.tabs.any { it.url in expectedUrls })

        controller.resume()
        pumpUntil("resumed window applied the pending import") { app.importOutcome.value == null }
        assertRestoredOnce(session)
    }

    @Test fun reopenBeforeImportWriteRestoresOnceAndNextColdStartObeysOffSwitch() {
        val (c1, session1) = openWindow()
        closeWindow(c1)
        // New window in the same process opens before the import's tab write lands.
        val (c2, session2) = openWindow()
        assertNotSame(session1, session2)
        assertFalse(session2.normalTabs.tabs.map { it.url }.contains(expectedUrls[0]))

        runImportUntilConsumed(session2, tabsBackup())
        assertRestoredOnce(session2)
        assertEquals("https://three.example/end", stateOf(c2.get()).currentUrl)

        closeWindow(c2)
        val (_, session3) = openWindow()
        assertFalse("Second cold start with switch off must not restore imported tabs",
            session3.normalTabs.tabs.map { it.url }.contains(expectedUrls[0]))
    }

    @Test fun reopenAfterTabWriteBeforeOutcomePublishRestoresFromSnapshot() {
        val backup = tabsBackup()
        closeWindow(openWindow().first)
        // Exact gap: restoreTabs committed on disk, outcome not published yet.
        val stored = BrowserMigrationCodec.restoreTabs(app, backup.migration!!)
        assertNull(app.importedTabsSnapshot)
        assertNull(app.importOutcome.value)

        val (c2, session2) = openWindow()
        // Startup with restore_last_session=false already wiped normal_tabs on disk.
        assertNull(app.getSharedPreferences("normal_tabs", 0).getString(TabManager.KEY_TABS, null))
        assertFalse(session2.normalTabs.tabs.map { it.url }.contains(expectedUrls[0]))

        publishOutcome(app, listOf("tabs"), tabs = stored)
        pumpUntil("published outcome consumed by the active window") { app.importOutcome.value == null }
        assertRestoredOnce(session2)

        closeWindow(c2)
        val (_, session3) = openWindow()
        assertFalse(session3.normalTabs.tabs.map { it.url }.contains(expectedUrls[0]))
    }

    @Test fun reopenAfterOutcomeAlreadyPendingRestoresOnce() {
        val backup = tabsBackup()
        closeWindow(openWindow().first)
        val stored = BrowserMigrationCodec.restoreTabs(app, backup.migration!!)
        publishOutcome(app, listOf("tabs"), tabs = stored)
        assertNotNull(app.importOutcome.value)

        val (c2, session2) = openWindow()
        pumpUntil("pending outcome consumed in new window") { app.importOutcome.value == null }
        assertRestoredOnce(session2)

        closeWindow(c2)
        val (_, session3) = openWindow()
        assertFalse(session3.normalTabs.tabs.map { it.url }.contains(expectedUrls[0]))
    }

    @Test fun switchOnKeepsImportedTabsForNextColdStart() {
        app.getSharedPreferences("browser_settings", 0).edit().putBoolean("restore_last_session", true).commit()
        closeWindow(openWindow().first)
        app.runSettingsImport(tabsBackup(), false)
        pumpUntil("import outcome published with no window") { app.importOutcome.value != null }

        val (c2, session2) = openWindow()
        pumpUntil("imported tabs restored with switch on") {
            app.importOutcome.value == null && session2.normalTabs.tabs.map { it.url } == expectedUrls
        }
        assertEquals(2, session2.normalTabs.currentIndex)
        pumpUntil("normal_tabs persisted with switch on") {
            app.getSharedPreferences("normal_tabs", 0).getString("tabs", null)
                .orEmpty().contains("three.example")
        }
        closeWindow(c2)

        val (_, session3) = openWindow()
        pumpUntil("next cold start restores persisted tabs with switch on") {
            session3.normalTabs.tabs.map { it.url } == expectedUrls
        }
        assertEquals(2, session3.normalTabs.currentIndex)
    }

    @Test fun tabsNotSelectedOrInvalidLeavesWindowTabsAlone() {
        app.getSharedPreferences("browser_settings", 0).edit().putBoolean("restore_last_session", true).commit()
        val (c1, session1) = openWindow()
        session1.normalTabs.cleanup()
        session1.normalTabs.createTab("https://existing.example/page", title = "Existing")
        main.idleFor(Duration.ofMillis(50))

        // Non-tabs outcome applied: no imported tabs snapshot and window tabs stay untouched.
        publishOutcome(app, listOf("preferences"))
        pumpUntil("non-applied tabs reported by the active window") { app.importOutcome.value == null }
        assertEquals(listOf("https://existing.example/page"), session1.normalTabs.tabs.map { it.url })

        // Failed tabs group outcome (e.g. write/apply failure): window tabs are not replaced.
        publishOutcome(app, emptyList(), failed = listOf("tabs"))
        pumpUntil("non-applied tabs reported by the active window") { app.importOutcome.value == null }
        assertEquals(listOf("https://existing.example/page"), session1.normalTabs.tabs.map { it.url })
        assertNull(app.importedTabsSnapshot)
        closeWindow(c1)
    }

    @Test fun incognitoWindowRestoresNormalStackWithoutTouchingPrivateSession() {
        app.getSharedPreferences("browser_preferences", 0).edit().putBoolean("incognito_enabled", true).commit()
        val (controller, session) = openWindow()
        val privacyField = MainActivity::class.java.getDeclaredField("privacy").apply { isAccessible = true }
        val privacy = privacyField.get(controller.get()) as com.purebrowser.privacy.PrivacyMode
        assertTrue("Expected cold start in incognito mode", privacy.isIncognito)
        val privateUrlsBefore = session.privateTabs.tabs.map { it.url }
        val privateIdsBefore = session.privateTabs.tabs.map { it.id }

        runImportUntilConsumed(session, tabsBackup())

        assertTrue(privacy.isIncognito)
        assertEquals(privateIdsBefore, session.privateTabs.tabs.map { it.id })
        assertEquals(privateUrlsBefore, session.privateTabs.tabs.map { it.url })
        assertEquals(expectedUrls, session.normalTabs.tabs.map { it.url })
        assertEquals(2, session.normalTabs.currentIndex)
        closeWindow(controller)
    }

    @Test fun receiverUpgradeOneShotRestoreTabsMarkerStillWorks() {
        val source = TabManager().apply {
            createTab("https://migrated-a.example/")
            createTab("https://migrated-b.example/")
            closeTab(0)
            switchToIndex(1)
        }
        TabManager.replaceMetadata(app, "normal_tabs", source.snapshotMetadata())
        source.cleanup()
        val migrationPrefs = app.getSharedPreferences("package_migration", 0)
        migrationPrefs.edit().putBoolean("restore_tabs", true).commit()

        val (controller, session) = openWindow()
        pumpUntil("one-time restore_tabs marker consumed") { !migrationPrefs.getBoolean("restore_tabs", false) }
        assertEquals(listOf("https://migrated-a.example/", "https://migrated-b.example/"),
            session.normalTabs.tabs.map { it.url })
        assertEquals(1, session.normalTabs.currentIndex)
        closeWindow(controller)
    }

    private fun fieldOf(name: String, owner: Any): Any? =
        MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(owner)

    private fun stateOf(activity: MainActivity): BrowserState =
        fieldOf("state", activity) as BrowserState
}
