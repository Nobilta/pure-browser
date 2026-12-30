package com.purebrowser.telemetry

import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.view.ViewGroup
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.WindowRecomposerPolicy
import androidx.compose.ui.platform.createLifecycleAwareWindowRecomposer
import com.purebrowser.App
import com.purebrowser.MainActivity
import com.purebrowser.download.closeAndAwait
import com.purebrowser.tabs.BrowserSessionStateTest
import com.purebrowser.tabs.resetApplicationFactory
import com.purebrowser.ui.shell.FirstUsePreferences
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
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
class TelemetryLifecycleTest {
    private val app get() = RuntimeEnvironment.getApplication() as App
    private val prefs get() = app.getSharedPreferences("browser_preferences", 0)
    private lateinit var window: ActivityController<MainActivity>

    @Before
    fun setUp() {
        resetApplicationFactory()
        prefs.edit().putBoolean("auto_check_updates", false).apply()
        app.getSharedPreferences("package_migration", 0).edit().putBoolean("used", true).apply()
        app.telemetry.clearPendingCrashFiles()
    }

    @After
    fun tearDown() {
        if (::window.isInitialized) window.pause().stop().destroy()
        app.telemetry.clearPendingCrashFiles()
        app.downloadHandler.closeAndAwait()
        resetApplicationFactory()
    }

    private fun open(intent: Intent = Intent(Intent.ACTION_MAIN)) {
        // Attach the decor before pausing frames. Holding the tab preferences keeps the
        // startup WebView's loading animation out of Robolectric's initial idle drain.
        window = synchronized(app.getSharedPreferences("normal_tabs", 0)) {
            Robolectric.buildActivity(MainActivity::class.java, intent).setup().windowFocusChanged(true).also {
                ShadowChoreographer.setPaused(true)
            }
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
    }

    private fun assertCapture(expected: Boolean) {
        app.telemetry.captureUncaughtCrash(IllegalStateException())
        assertEquals(if (expected) 1 else 0, app.telemetry.pendingCrashCount())
        app.telemetry.clearPendingCrashFiles()
    }

    @Test
    fun externalLaunchCannotBypassSetupAndBackgroundPausesCapture() {
        open(Intent(Intent.ACTION_VIEW, Uri.parse("https://incoming.example/")))
        assertFalse(window.get().showWelcome)
        assertCapture(false)
        window.newIntent(Intent(Intent.ACTION_MAIN))
        assertTrue(window.get().showWelcome)
        assertTrue(window.get().browserPreferences.crashAndStatsEnabled)
        assertCapture(false)
        window.get().dismissWelcome()
        assertCapture(true)
        window.pause()
        assertCapture(false)
        window.resume()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        assertCapture(true)
    }

    @Test
    fun restoringOlderWelcomeHintDoesNotEnableReportingOnNextExternalIntent() {
        open()
        kotlinx.coroutines.runBlocking {
            val backup = app.settingsTransfer.collectMigration("1.1.0", android.os.Bundle(), partial = true,
                selectedGroups = setOf("preferences")).backup
            val data = requireNotNull(backup.migration)
            val older = backup.copy(migration = data.copy(hints = data.hints + ("welcome_seen" to true)))
            assertTrue("preferences" in app.settingsTransfer.apply(older).applied)
        }
        window.newIntent(Intent(Intent.ACTION_VIEW, Uri.parse("https://incoming.example/")))
        assertFalse(window.get().showWelcome)
        assertCapture(false)
        window.newIntent(Intent(Intent.ACTION_MAIN))
        assertTrue(window.get().showWelcome)
    }

    @OptIn(InternalComposeUiApi::class)
    @Test
    fun scriptImportOverlayReportsItsScreenUntilDismissed() {
        FirstUsePreferences(app).markSeen("welcome_seen")
        val main = shadowOf(Looper.getMainLooper())
        val clock = BroadcastFrameClock()
        WindowRecomposerPolicy.withFactory({ view ->
            view.createLifecycleAwareWindowRecomposer(Dispatchers.Main.immediate + clock)
        }) {
            open()
            val content = window.get().findViewById<ViewGroup>(android.R.id.content)
            fun composed() = (content.getChildAt(0) as? ComposeView)?.hasComposition == true
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!composed() && System.nanoTime() < deadline) {
                main.idleFor(Duration.ofMillis(16))
                Thread.sleep(5)
            }
            assertTrue("Browser content composed", composed())
        }
        fun capturedScreen(): String {
            Snapshot.sendApplyNotifications()
            main.idle()
            clock.sendFrame(System.nanoTime())
            main.idle()
            app.telemetry.captureUncaughtCrash(IllegalStateException())
            val report = app.filesDir.resolve("telemetry/crashes").listFiles()!!.single().readText()
            app.telemetry.clearPendingCrashFiles()
            return JSONObject(report).getString("screen")
        }
        val underlyingScreen = capturedScreen()
        assertTrue(window.get().onUserScriptUrl("http://127.0.0.1/example.user.js"))
        assertTrue(window.get().showUserScripts)
        assertEquals("scripts", capturedScreen())
        window.get().showUserScripts = false
        assertEquals(underlyingScreen, capturedScreen())
    }

    @Test
    fun upgradedUserRetainsOptOut() {
        FirstUsePreferences(app).markSeen("welcome_seen")
        prefs.edit().putBoolean("crash_and_stats_enabled", false).apply()
        open()
        assertFalse(window.get().browserPreferences.crashAndStatsEnabled)
        assertCapture(false)
    }

    @Test
    fun upgradedUserWithNoChoiceStartsInNormalForeground() {
        FirstUsePreferences(app).markSeen("welcome_seen")
        assertFalse(prefs.contains("crash_and_stats_enabled"))
        assertCapture(false)
        open()
        assertCapture(true)
    }

    @Test
    fun persistedPrivateStartNeverActivatesCapture() {
        FirstUsePreferences(app).markSeen("welcome_seen")
        prefs.edit().putBoolean("incognito_enabled", true).apply()
        open()
        assertTrue(window.get().browserPreferences.crashAndStatsEnabled)
        assertCapture(false)
    }
}
