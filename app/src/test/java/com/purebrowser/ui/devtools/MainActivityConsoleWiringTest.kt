package com.purebrowser.ui.devtools

import android.os.Looper
import android.webkit.ConsoleMessage
import android.webkit.WebView
import androidx.lifecycle.ViewModelProvider
import com.purebrowser.App
import com.purebrowser.MainActivity
import com.purebrowser.core.BrowserChromeClient
import com.purebrowser.core.BrowserPageHost
import com.purebrowser.core.ConsoleLogStore
import com.purebrowser.download.closeAndAwait
import com.purebrowser.privacy.PrivacyMode
import com.purebrowser.tabs.BrowserSessionState
import com.purebrowser.tabs.BrowserSessionStateTest
import com.purebrowser.tabs.resetApplicationFactory
import com.purebrowser.ui.shell.FirstUsePreferences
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
import org.robolectric.annotation.LooperMode
import org.robolectric.android.controller.ActivityController
import java.time.Duration

/** Exercises MainActivity's real console owner wiring rather than ConsoleLogStore in isolation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
@LooperMode(LooperMode.Mode.PAUSED)
class MainActivityConsoleWiringTest {
    private val app get() = RuntimeEnvironment.getApplication() as App
    private val main get() = shadowOf(Looper.getMainLooper())
    private val controllers = mutableListOf<ActivityController<MainActivity>>()

    @Before fun setUp() {
        resetApplicationFactory()
        FirstUsePreferences(app).markSeen("welcome_seen")
        app.getSharedPreferences("browser_preferences", 0).edit()
            .putBoolean("auto_check_updates", false)
            .putBoolean("incognito_enabled", false)
            .commit()
        app.getSharedPreferences("browser_settings", 0).edit()
            .putBoolean("restore_last_session", false).commit()
        app.getSharedPreferences("package_migration", 0).edit().putBoolean("used", true).commit()
        app.consumeImportOutcome()
    }

    @After fun tearDown() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }
        controllers.clear()
        app.downloadHandler.closeAndAwait()
        main.idleFor(Duration.ofMillis(100))
    }

    @Test fun consoleLogsAreScopedToTheirWebViewAcrossSwitchClearNavigationReleaseAndModeSwitch() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        controllers += controller
        val activity = controller.get()
        main.idleFor(Duration.ofMillis(200))
        val session = ViewModelProvider(activity)[BrowserSessionState::class.java]
        main.idleFor(Duration.ofMillis(100))
        val pages = field(activity, "pages") as BrowserPageHost
        val logs = field(activity, "consoleLogs") as ConsoleLogStore
        val viewA = pages.current!!
        val ownerTabId = session.normalTabs.currentTab!!.id
        pages.ownerTabId = ownerTabId
        logs.setVisible(viewA, true)

        // Tab A emits a line into its own buffer.
        assertTrue(activity.onConsoleMessage(ConsoleMessage("from-a", "a.js", 1, ConsoleMessage.MessageLevel.LOG)))
        assertEquals(listOf("from-a"), logs.snapshot(viewA).map { it.message })

        // Switching to tab B's WebView routes new lines to B, not A.
        val viewB = acquireFreshPage(activity)
        logs.setVisible(viewB, true)
        pages.current = viewB
        pages.ownerTabId = "tab-b"
        activity.onConsoleMessage(ConsoleMessage("from-b", "b.js", 2, ConsoleMessage.MessageLevel.WARNING))
        assertEquals(listOf("from-b"), logs.snapshot(viewB).map { it.message })
        assertEquals(listOf("from-a"), logs.snapshot(viewA).map { it.message })

        // Returning to parked A restores A's buffer without clearing it or showing B's lines.
        // BufferedLog publishes to entriesFor on a 150 ms delay while visible, so flush it first.
        pages.current = viewA
        pages.ownerTabId = ownerTabId
        main.idleFor(Duration.ofMillis(200))
        assertEquals(listOf("from-a"), logs.entriesFor(viewA).value.map { it.message })
        assertEquals(listOf("from-b"), logs.entriesFor(viewB).value.map { it.message })

        // The panel's per-owner clear clears only the current WebView's buffer.
        logs.clear(viewA)
        assertTrue(logs.snapshot(viewA).isEmpty())
        assertEquals(listOf("from-b"), logs.snapshot(viewB).map { it.message })

        // A real document start on A clears A's old document lines, leaving background B alone.
        activity.onPageStarted("https://example.test/next-document")
        assertTrue(logs.snapshot(viewA).isEmpty())
        assertEquals(listOf("from-b"), logs.snapshot(viewB).map { it.message })

        // B can keep logging after A navigates; discarding B's WebView releases B's buffer.
        activity.onConsoleMessage(ConsoleMessage("b-second", "b.js", 3, ConsoleMessage.MessageLevel.LOG)) // current is A
        assertEquals(listOf("b-second"), logs.snapshot(viewA).map { it.message })
        pages.current = viewB
        activity.onConsoleMessage(ConsoleMessage("b-third", "b.js", 4, ConsoleMessage.MessageLevel.LOG))
        assertEquals(listOf("from-b", "b-third"), logs.snapshot(viewB).map { it.message })
        // Close background B while A remains the current page, matching closing an inactive tab.
        pages.current = viewA
        pages.ownerTabId = ownerTabId
        pages.discard(viewB)
        assertTrue("Released WebView buffer must be empty", logs.entriesFor(viewB).value.isEmpty())
        assertEquals(listOf("b-second"), logs.snapshot(viewA).map { it.message })

        // Mode switch still wipes every owner's console lines, including non-current buffers.
        logs.setVisible(viewA, true)
        assertTrue("Precondition: A has a line before switching modes", logs.snapshot(viewA).isNotEmpty())
        val privacy = field(activity, "privacy") as PrivacyMode
        assertTrue(performIncognitoSwitch(activity, true, true))
        assertTrue(privacy.isIncognito)
        assertTrue(logs.entriesFor(viewA).value.isEmpty())
        assertTrue(logs.entriesFor(viewB).value.isEmpty())
        assertTrue(logs.snapshot(viewA).isEmpty())
    }

    @Test fun staleWebViewConsoleCallbackAfterReleaseDoesNotPolluteCurrentPage() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        controllers += controller
        val activity = controller.get()
        main.idleFor(Duration.ofMillis(200))
        val session = ViewModelProvider(activity)[BrowserSessionState::class.java]
        main.idleFor(Duration.ofMillis(100))
        val pages = field(activity, "pages") as BrowserPageHost
        val logs = field(activity, "consoleLogs") as ConsoleLogStore
        val viewA = pages.current!!
        val tabAId = session.normalTabs.currentTab!!.id
        pages.current = viewA
        pages.ownerTabId = tabAId
        logs.setVisible(viewA, true)
        val clientA = viewA.webChromeClient as BrowserChromeClient

        // Tab B owns a real tab id and becomes the current page/view for isCurrentWebView.
        val tabBId = session.normalTabs.createTab("https://b.example.test/", select = true)
        val viewB = acquireFreshPage(activity)
        logs.setVisible(viewB, true)
        pages.current = viewB
        pages.ownerTabId = tabBId
        val clientB = viewB.webChromeClient as BrowserChromeClient
        assertTrue("Precondition: B is the current WebView", activity.isCurrentWebView(viewB))

        // Release A through the real page-release path while B stays current. discard clears
        // viewA's installed client, so retain clientA to model an already-queued native callback.
        pages.discard(viewA)
        main.idleFor(Duration.ofMillis(50))
        assertNull(viewA.webChromeClient)
        assertFalse("Released A must fail isCurrentWebView", activity.isCurrentWebView(viewA))
        assertTrue("B stays current after releasing A", activity.isCurrentWebView(viewB))

        // BrowserChromeClient gates on its own sourceView (A), then forwards to Activity, which
        // archives into pages.current (B). A stale A callback must be stopped by that gate.
        assertTrue(clientA.onConsoleMessage(ConsoleMessage("stale-from-a", "a.js", 1, ConsoleMessage.MessageLevel.LOG)))
        assertTrue(clientB.onConsoleMessage(ConsoleMessage("from-b", "b.js", 2, ConsoleMessage.MessageLevel.WARNING)))
        main.idleFor(Duration.ofMillis(200))

        assertEquals(listOf("from-b"), logs.snapshot(viewB).map { it.message })
        assertEquals(listOf("from-b"), logs.entriesFor(viewB).value.map { it.message })
        assertTrue(logs.snapshot(viewA).isEmpty())
        assertTrue(logs.entriesFor(viewA).value.isEmpty())
    }

    private fun acquireFreshPage(activity: MainActivity): WebView {
        val method = MainActivity::class.java.getDeclaredMethod("acquireFreshPage").apply { isAccessible = true }
        return method.invoke(activity) as WebView
    }

    private fun performIncognitoSwitch(activity: MainActivity, entering: Boolean, coldStart: Boolean): Boolean {
        val method = MainActivity::class.java.getDeclaredMethod(
            "performIncognitoSwitch", Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        return method.invoke(activity, entering, coldStart) as Boolean
    }

    private fun field(owner: Any, name: String): Any? =
        MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(owner)
}
