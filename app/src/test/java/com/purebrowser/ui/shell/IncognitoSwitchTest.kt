package com.purebrowser.ui.shell

import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Looper
import androidx.compose.material3.SnackbarHostState
import androidx.lifecycle.ViewModelProvider
import com.purebrowser.App
import com.purebrowser.MainActivity
import com.purebrowser.R
import com.purebrowser.backup.ApplyResult
import com.purebrowser.backup.ImportOutcome
import com.purebrowser.data.BrowserPreferencesRepository
import com.purebrowser.download.closeAndAwait
import com.purebrowser.privacy.PrivacyCleanupBarrier
import com.purebrowser.tabs.BrowserSessionState
import com.purebrowser.tabs.BrowserSessionStateTest
import com.purebrowser.tabs.TabManager
import com.purebrowser.tabs.resetApplicationFactory
import com.purebrowser.text.LocalHtmlResourcesTest
import kotlinx.coroutines.CompletableDeferred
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
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class, shadows = [
    BrowserSessionStateTest.NoProfiles::class, LocalHtmlResourcesTest.GeolocationPermissionsShadow::class,
])
@LooperMode(LooperMode.Mode.PAUSED)
class IncognitoSwitchTest {
    private val app get() = RuntimeEnvironment.getApplication() as App
    private val main get() = shadowOf(Looper.getMainLooper())
    private val prefs get() = app.getSharedPreferences("browser_preferences", 0)
    private var window: ActivityController<MainActivity>? = null
    private val activity get() = requireNotNull(window).get()
    private val session get() = ViewModelProvider(activity)[BrowserSessionState::class.java]
    private val messages get() = ReflectionHelpers.getField<SnackbarHostState>(activity, "snackbarHostState")
    private val currentMessage get() = messages.currentSnackbarData?.visuals?.message
    private val selectedTabs get() = ReflectionHelpers.getField<TabManager>(activity, "tabManager")

    @Before fun prepare() {
        resetApplicationFactory()
        FirstUsePreferences(app).markSeen("welcome_seen")
        prefs.edit().putBoolean("auto_check_updates", false).commit()
        app.getSharedPreferences("package_migration", 0).edit().putBoolean("used", true).commit()
    }

    @After fun finish() {
        window?.pause()?.stop()?.destroy()
        app.downloadHandler.closeAndAwait()
        resetApplicationFactory()
    }

    private fun await(label: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (!condition() && System.nanoTime() < deadline) {
            main.idleFor(Duration.ofMillis(20))
            Thread.sleep(5)
        }
        assertTrue(label, condition())
    }

    private fun open() {
        window = Robolectric.buildActivity(MainActivity::class.java).setup()
        await("Restoring tabs") { session.initialized && !app.privacyMode.isTransitioning }
    }

    private fun assertMode(enabled: Boolean) {
        assertEquals(enabled, BrowserPreferencesRepository(app).load().incognitoEnabled)
        assertEquals(enabled, app.privacyMode.isIncognito)
        assertSame(if (enabled) session.privateTabs else session.normalTabs, selectedTabs)
        assertEquals(enabled, session.privateSites != null)
        if (enabled) assertNotSame(app.siteSettings, session.privateSites)
    }

    private fun reopen(enabled: Boolean) {
        requireNotNull(window).pause().stop().destroy()
        window = null
        await("Finishing previous session") { !app.privacyMode.isTransitioning }
        open()
        assertMode(enabled)
        assertNull(currentMessage)
    }

    /** Hold the provider after Android has published memory, before it confirms disk. */
    private fun switchDuringRecreation(initial: Boolean, succeed: Boolean, blockSwitch: Boolean = false) {
        prefs.edit().putBoolean("incognito_enabled", initial).commit()
        open()
        val retained = session
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val actual = prefs
        val slow = object : SharedPreferences by actual {
            override fun edit(): SharedPreferences.Editor {
                val editor = actual.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun commit(): Boolean {
                        if (entered.count == 0L) return editor.commit() // rollback
                        editor.apply()
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        return succeed
                    }
                }
            }
        }
        val repository = ReflectionHelpers.getField<BrowserPreferencesRepository>(activity, "preferencesRepository")
        ReflectionHelpers.setField(repository, "prefs", slow)
        val barrier = CompletableDeferred<Unit>()
        try {
            MainActivity::class.java.getDeclaredMethod("toggleIncognito").apply { isAccessible = true }.invoke(activity)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            requireNotNull(window).recreate()
            assertSame(retained, session)
            assertMode(initial)
            if (blockSwitch) holdCleanup(barrier)
            release.countDown()
            if (blockSwitch) {
                await("Restoring the original preference") {
                    prefs.getBoolean("incognito_enabled", !initial) == initial &&
                        BrowserPreferencesRepository(app).load().incognitoEnabled == initial &&
                        session.incognitoResults.value == null
                }
                barrier.complete(Unit)
                await("Rollback completed") { !session.privacy.isTransitioning }
                assertNull(currentMessage)
            } else {
                val feedback = when {
                    !succeed -> R.string.incognito_preference_save_failed
                    initial -> R.string.incognito_off
                    else -> R.string.incognito_fallback
                }
                await("Showing the switch result in the replacement window") { currentMessage == app.getString(feedback) }
                messages.currentSnackbarData!!.dismiss()
                main.idleFor(Duration.ofMillis(100))
                assertNull("No duplicate switch feedback", currentMessage)
            }
            val expected = if (succeed && !blockSwitch) !initial else initial
            assertMode(expected)
            assertNull(session.incognitoResults.value)
            reopen(expected)
        } finally {
            release.countDown()
            barrier.complete(Unit)
        }
    }

    @Test fun enteringWhileRecreatingSwitchesTheReplacementWindowOnce() =
        switchDuringRecreation(initial = false, succeed = true)

    @Test fun exitingWhileRecreatingFinishesThePrivateSessionOnce() =
        switchDuringRecreation(initial = true, succeed = true)

    @Test fun rejectedSaveWhileRecreatingLeavesBothModeAndPreferenceUntouched() =
        switchDuringRecreation(initial = false, succeed = false)

    @Test fun cleanupStartingDuringSaveRollsBackThePreviousWishAfterRecreation() =
        switchDuringRecreation(initial = false, succeed = true, blockSwitch = true)

    private fun holdCleanup(gate: CompletableDeferred<Unit>) {
        ReflectionHelpers.getField<PrivacyCleanupBarrier>(app.privacyMode, "cleanup").enqueue { gate.await() }
        assertTrue(app.privacyMode.isTransitioning)
    }

    private fun reportBrowserImport(target: Boolean, previous: Boolean) {
        assertTrue(BrowserPreferencesRepository(app).saveIncognitoEnabled(target))
        val outcome = ImportOutcome(ApplyResult(listOf("browser"), emptyList()), false, previous)
        MainActivity::class.java.getDeclaredMethod(
            "reportImportedSettings", ImportOutcome::class.java, TabManager.StoredTabs::class.java,
        ).apply { isAccessible = true }.invoke(activity, outcome, null)
    }

    private fun importDuringPrivateStartup(target: Boolean, cleanupFinished: Boolean) {
        prefs.edit().putBoolean("incognito_enabled", true).commit()
        val gate = CompletableDeferred<Unit>()
        holdCleanup(gate)
        val url = "https://pending.example/path"
        try {
            // Hold the actual metadata reader so cleanup can finish before startup's waiter
            // gets a chance to consume the intent. The other case imports while already waiting.
            synchronized(app.getSharedPreferences("normal_tabs", 0)) {
                window = Robolectric.buildActivity(MainActivity::class.java).setup()
                requireNotNull(window).newIntent(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                assertTrue(session.pendingPrivateStart)
                assertEquals(url, session.pendingExternalNavigation?.text)
                if (cleanupFinished) {
                    gate.complete(Unit)
                    await("Cleanup completed before metadata restoration") { !app.privacyMode.isTransitioning }
                    assertFalse(session.initialized)
                    reportBrowserImport(target, previous = true)
                }
            }
            if (!cleanupFinished) {
                await("Waiting for cleanup") { session.initialized }
                reportBrowserImport(target, previous = true)
            }
            assertEquals(target, session.pendingPrivateStart)
            assertEquals(url, session.pendingExternalNavigation?.text)
            gate.complete(Unit)
            await("Delivering the queued URL") {
                !session.pendingPrivateStart && session.pendingExternalNavigation == null && selectedTabs.currentTab?.url == url
            }
            assertMode(target)
            assertEquals(1, (session.normalTabs.tabs + session.privateTabs.tabs).count { it.url == url })
            assertEquals(activity.resources.getQuantityString(R.plurals.settings_imported, 1, 1), currentMessage)
            messages.currentSnackbarData!!.dismiss()
            main.idleFor(Duration.ofMillis(100))
            assertNull("Cold startup must not add a manual switching message", currentMessage)
            reopen(target)
        } finally { gate.complete(Unit) }
    }

    @Test fun enabledImportKeepsDeferredStartupAndItsLink() =
        importDuringPrivateStartup(target = true, cleanupFinished = false)

    @Test fun disabledImportCancelsDeferredStartupAndOpensLinkNormally() =
        importDuringPrivateStartup(target = false, cleanupFinished = false)

    @Test fun enabledImportJustAfterCleanupStillUsesSilentStartup() =
        importDuringPrivateStartup(target = true, cleanupFinished = true)

    @Test fun disabledImportJustAfterCleanupKeepsLinkInNormalMode() =
        importDuringPrivateStartup(target = false, cleanupFinished = true)
}
