package com.purebrowser.tabs

import android.content.Context
import android.os.Looper
import com.purebrowser.App
import com.purebrowser.backup.BrowserMigrationCodec
import com.purebrowser.download.closeAndAwait
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
@LooperMode(LooperMode.Mode.PAUSED)
class TabManagerImportedRestoreTest {
    private val app get() = RuntimeEnvironment.getApplication() as App
    private val main get() = shadowOf(Looper.getMainLooper())

    @After fun tearDown() {
        app.consumeImportOutcome()
        app.downloadHandler.closeAndAwait()
    }

    private fun pumpUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 8_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            main.idleFor(Duration.ofMillis(20))
            Thread.sleep(10)
        }
        main.idleFor(Duration.ofMillis(50))
        assertTrue("Timed out waiting for expected state", condition())
    }

    private fun sourceTabs() = TabManager().apply {
        createTab("https://one.example/start", title = "One")
        createTab("https://two.example/middle", title = "Two")
        createTab("https://three.example/end", title = "Three")
        closeTab(0) // remove TabManager's initial blank tab; leaves the 3 created tabs
        tabs[0].title = "First title"
        tabs[1].title = "Second title"
        tabs[2].title = "Third title"
        switchToIndex(1)
    }

    @Test fun storedSnapshotSurvivesRestoreFalseDiskClearingAndKeepsOrderAndSelection() = runBlocking {
        val source = sourceTabs()
        val snapshot = source.snapshotMetadata()
        val generation = TabManager.replaceMetadata(app, "normal_tabs", snapshot)
        val stored = TabManager.storedTabs(snapshot, generation)
        val prefs = app.getSharedPreferences("normal_tabs", Context.MODE_PRIVATE)
        assertEquals(generation, prefs.getLong("generation", 0L))

        // New window opens with restore_last_session off: readMetadata(restore=false) wipes prefs.
        val reopened = TabManager()
        assertFalse(reopened.restoreMetadata(app, "normal_tabs", restore = false))
        assertNull(prefs.getString(TabManager.KEY_TABS, null))
        assertEquals(1, reopened.count)

        // Immutable snapshot captured at write time still restores everything once.
        val target = TabManager()
        assertTrue(target.restoreMetadata(stored))
        assertEquals(
            listOf("https://one.example/start", "https://two.example/middle", "https://three.example/end"),
            target.tabs.map { it.url },
        )
        assertEquals(listOf("First title", "Second title", "Third title"), target.tabs.map { it.title })
        assertEquals(1, target.currentIndex)
        assertEquals("https://two.example/middle", target.currentTab?.url)
        source.cleanup(); reopened.cleanup(); target.cleanup()
    }

    @Test fun appImportHoldsSnapshotUntilOutcomeConsumedOnce() {
        val source = sourceTabs()
        val backup = runBlocking {
            app.settingsTransfer.collectMigration(
                "test", source.snapshotMetadata(), partial = true, selectedGroups = setOf("tabs"),
            ).backup
        }
        source.cleanup()

        app.runSettingsImport(backup, false)
        pumpUntil { app.importOutcome.value != null }
        val outcome = app.importOutcome.value!!
        assertTrue("tabs" in outcome.result.applied)
        val snapshot = app.importedTabsSnapshot
        assertNotNull(snapshot)
        assertEquals(3, snapshot!!.tabs.size)
        assertEquals(1, snapshot.current)

        // Another window's restore=false read between commit and consumption cannot lose it.
        val otherWindow = TabManager()
        assertFalse(runBlocking { otherWindow.restoreMetadata(app, "normal_tabs", restore = false) })
        assertSame(snapshot, app.importedTabsSnapshot)

        app.consumeImportOutcome()
        assertNull(app.importOutcome.value)
        assertNull(app.importedTabsSnapshot)
        otherWindow.cleanup()
    }

    @Test fun unselectedOrFailedTabsImportNeverExposesSnapshot() {
        val source = sourceTabs()
        val tabsOnly = runBlocking {
            app.settingsTransfer.collectMigration(
                "test", source.snapshotMetadata(), partial = true, selectedGroups = setOf("tabs"),
            ).backup
        }
        source.cleanup()

        // First seed a snapshot through a real tabs import, but leave it unconsumed.
        app.runSettingsImport(tabsOnly, false)
        pumpUntil { app.importOutcome.value != null }
        assertNotNull(app.importedTabsSnapshot)

        // Next import does not select tabs: stale snapshot from the previous outcome must not leak.
        val firstOutcome = app.importOutcome.value
        val prefsSource = sourceTabs()
        val prefsOnly = runBlocking {
            app.settingsTransfer.collectMigration(
                "test", prefsSource.snapshotMetadata(), partial = true,
                selectedGroups = setOf("preferences"),
            ).backup
        }
        prefsSource.cleanup()
        app.runSettingsImport(prefsOnly, false)
        pumpUntil {
            app.importOutcome.value != null &&
                app.importOutcome.value !== firstOutcome &&
                "preferences" in app.importOutcome.value!!.result.applied
        }
        assertFalse("tabs" in app.importOutcome.value!!.result.applied)
        assertNull(app.importedTabsSnapshot)
        app.consumeImportOutcome()

        // Failed import (import lock busy -> rejectedBeforeWrite) reports failure without tabs
        // and never writes or exposes a tabs snapshot; App reports lock rejection independently
        // so it does not occupy or clear the shared import outcome slot.
        val prefsBefore = app.getSharedPreferences("normal_tabs", Context.MODE_PRIVATE)
            .getString(TabManager.KEY_TABS, null)
        assertNotNull(prefsBefore)
        val lockField = com.purebrowser.backup.SettingsTransfer::class.java
            .getDeclaredField("importLock").apply { isAccessible = true }
        val mutex = lockField.get(app.settingsTransfer) as kotlinx.coroutines.sync.Mutex
        runBlocking { mutex.lock() }
        try {
            val direct = runBlocking { app.settingsTransfer.apply(tabsOnly) }
            assertTrue(direct.rejectedBeforeWrite)
            assertFalse("tabs" in direct.applied)
            assertTrue("tabs" in direct.failed)
            assertNull(direct.importedTabs)

            val busyNotice = java.util.concurrent.atomic.AtomicBoolean(false)
            val collector = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
                app.importBusyNotices.first()
                busyNotice.set(true)
            }
            try {
                app.runSettingsImport(tabsOnly, false)
                pumpUntil { busyNotice.get() }
            } finally {
                collector.cancel()
            }
            assertNull(app.importOutcome.value)
            assertNull(app.importedTabsSnapshot)
        } finally {
            mutex.unlock()
            app.consumeImportOutcome()
        }
        assertEquals(
            prefsBefore,
            app.getSharedPreferences("normal_tabs", Context.MODE_PRIVATE)
                .getString(TabManager.KEY_TABS, null),
        )
    }
}
