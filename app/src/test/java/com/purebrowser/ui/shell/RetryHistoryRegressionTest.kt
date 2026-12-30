package com.purebrowser.ui.shell

import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import com.purebrowser.App
import com.purebrowser.MainActivity
import com.purebrowser.core.BrowserPageHost
import com.purebrowser.download.closeAndAwait
import com.purebrowser.tabs.BrowserSessionState
import com.purebrowser.tabs.BrowserSessionStateTest
import com.purebrowser.tabs.TabManager
import com.purebrowser.tabs.resetApplicationFactory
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
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
@LooperMode(LooperMode.Mode.PAUSED)
class RetryHistoryRegressionTest {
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
        app.getSharedPreferences("browser_settings", 0).edit().putBoolean("restore_last_session", false).commit()
        app.getSharedPreferences("package_migration", 0).edit().putBoolean("used", true).commit()
    }

    @After fun tearDown() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }
        controllers.clear()
        app.downloadHandler.closeAndAwait()
    }

    private fun pumpUntil(label: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            main.idleFor(Duration.ofMillis(25))
            Thread.sleep(10)
        }
        main.idleFor(Duration.ofMillis(50))
        assertTrue("Timed out waiting for: $label", condition())
    }

    private fun openWindow(incognito: Boolean = false): Pair<ActivityController<MainActivity>, MainActivity> {
        if (incognito) {
            app.getSharedPreferences("browser_preferences", 0).edit()
                .putBoolean("incognito_enabled", true).commit()
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        controllers += controller
        val activity = controller.get()
        val session = ViewModelProvider(activity)[BrowserSessionState::class.java]
        pumpUntil("tab metadata loaded") { session.initialized }
        main.idleFor(Duration.ofMillis(100))
        return controller to activity
    }

    private fun field(name: String): Any? =
        MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(currentActivity)

    private lateinit var currentActivity: MainActivity
    private val state: BrowserState get() = field("state") as BrowserState
    private val pages: BrowserPageHost get() = field("pages") as BrowserPageHost
    private val tabs: TabManager get() = field("tabManager") as TabManager
    private val privacy: com.purebrowser.privacy.PrivacyMode get() = field("privacy") as com.purebrowser.privacy.PrivacyMode

    private fun invokeRetry() {
        MainActivity::class.java.getDeclaredMethod("retryFailedPage")
            .apply { isAccessible = true }.invoke(currentActivity)
    }

    private fun switchTab(index: Int) {
        MainActivity::class.java.getDeclaredMethod("switchToTab", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(currentActivity, index)
        main.idleFor(Duration.ofMillis(50))
    }

    private fun historyVisits(url: String): Int =
        app.history.getAllHistory(500, 0).firstOrNull { it.url == url }?.visitCount ?: 0

    private fun failInitialLoad(url: String) {
        val view = pages.current!!
        view.loadUrl(url)
        currentActivity.onPageStarted(currentActivity.webView, url)
        currentActivity.onPageError(currentActivity.webView, url, -2, "net::ERR_CONNECTION_REFUSED")
        currentActivity.onPageFinished(currentActivity.webView, url, false, false)
        currentActivity.onPageCommitVisible(currentActivity.webView, url)
        assertNotNull("Failure overlay must be visible before retry", state.pageFailure)
        assertNull(pages.readyTabId)
        assertEquals(0, historyVisits(url))
    }

    @Test fun finishBeforeCommitRetryMarksReadyAndRecordsOneHistoryVisit() {
        val (_, activity) = openWindow()
        currentActivity = activity
        val url = "https://retry-order-a.example/path"

        failInitialLoad(url)
        val tabId = tabs.currentTab!!.id
        invokeRetry()
        assertEquals("Old overlay retained until replacement commits", true, state.pageFailure != null)

        // Observed Chromium order for the retry: finish first, then visible commit.
        currentActivity.onPageStarted(currentActivity.webView, url)
        currentActivity.onPageFinished(currentActivity.webView, url, true, false)
        assertEquals(tabId, pages.readyTabId)
        assertNotNull("Overlay is still present until visible commit", state.pageFailure)
        pumpUntil("retry history recorded") { historyVisits(url) == 1 }

        currentActivity.onPageCommitVisible(currentActivity.webView, url)
        assertNull(state.pageFailure)
        assertEquals(tabId, pages.readyTabId)
        main.idleFor(Duration.ofMillis(300))
        assertEquals("History must be written once per document, not once per callback", 1, historyVisits(url))
    }

    @Test fun commitBeforeFinishRetryMarksReadyAndRecordsOneHistoryVisit() {
        val (_, activity) = openWindow()
        currentActivity = activity
        val url = "https://retry-order-b.example/path"

        failInitialLoad(url)
        val tabId = tabs.currentTab!!.id
        invokeRetry()
        currentActivity.onPageStarted(currentActivity.webView, url)
        currentActivity.onPageCommitVisible(currentActivity.webView, url)
        assertNull(state.pageFailure)
        assertEquals(tabId, pages.readyTabId)

        currentActivity.onPageFinished(currentActivity.webView, url, true, false)
        pumpUntil("commit-before-finish retry history recorded") { historyVisits(url) == 1 }
        assertEquals(tabId, pages.readyTabId)
    }

    @Test fun lateOldCallbacksAndFailedRetryAreRejectedThenSecondRetrySucceeds() {
        val (_, activity) = openWindow()
        currentActivity = activity
        val url = "https://retry-fail-twice.example/path"

        failInitialLoad(url)
        invokeRetry()
        // Late callbacks from the previous failed error document arrive before retry's onPageStarted.
        currentActivity.onPageFinished(currentActivity.webView, url, false, false)
        currentActivity.onPageCommitVisible(currentActivity.webView, url)
        main.idleFor(Duration.ofMillis(100))
        assertNotNull("Late commit from old error load must not dismiss retry overlay", state.pageFailure)
        assertNull(pages.readyTabId)
        assertEquals(0, historyVisits(url))

        // Retry itself fails again.
        currentActivity.onPageStarted(currentActivity.webView, url)
        currentActivity.onPageError(currentActivity.webView, url, -3, "net::ERR_TIMED_OUT")
        currentActivity.onPageFinished(currentActivity.webView, url, false, false)
        currentActivity.onPageCommitVisible(currentActivity.webView, url)
        main.idleFor(Duration.ofMillis(200))
        assertNotNull(state.pageFailure)
        assertNull(pages.readyTabId)
        assertEquals(0, historyVisits(url))

        // Second retry succeeds; history recorded exactly once.
        invokeRetry()
        currentActivity.onPageStarted(currentActivity.webView, url)
        currentActivity.onPageFinished(currentActivity.webView, url, true, false)
        currentActivity.onPageCommitVisible(currentActivity.webView, url)
        pumpUntil("history after second retry") { historyVisits(url) == 1 }
        assertNull(state.pageFailure)
        assertEquals(tabs.currentTab!!.id, pages.readyTabId)
        main.idleFor(Duration.ofMillis(200))
        assertEquals(1, historyVisits(url))
    }

    @Test fun switchBetweenRetryCallbacksKeepsTheDocumentAndItsSingleVisit() {
        currentActivity = openWindow().second
        val url = "https://retry-between.example/"
        failInitialLoad(url)
        invokeRetry()
        currentActivity.onPageStarted(currentActivity.webView, url)
        currentActivity.onPageFinished(currentActivity.webView, url, false, false)
        assertNotNull(state.pageFailure)
        val view = pages.current!!
        tabs.createTab("https://second.example/", select = false)
        switchTab(1)
        switchTab(0)
        assertSame(view, pages.current)
        currentActivity.onPageCommitVisible(currentActivity.webView, url)
        assertNull(state.pageFailure)
        pumpUntil("one visit after retry") { historyVisits(url) == 1 }
    }

    @Test fun successfulRetryKeepsSameWebViewAndFormDraftAcrossTabSwitch() {
        val (_, activity) = openWindow()
        currentActivity = activity
        val url = "https://retry-form.example/form"

        failInitialLoad(url)
        invokeRetry()
        currentActivity.onPageStarted(currentActivity.webView, url)
        currentActivity.onPageFinished(currentActivity.webView, url, true, false)
        currentActivity.onPageCommitVisible(currentActivity.webView, url)
        assertNull(state.pageFailure)
        assertEquals(tabs.currentTab!!.id, pages.readyTabId)

        val firstTabId = tabs.currentTab!!.id
        val originalView = pages.current!!
        val tagKey = 0x7F0A1234
        originalView.setTag(tagKey, "user-typed-form-draft")

        tabs.createTab("https://other-tab.example/", select = false, title = "Other")
        assertEquals(firstTabId, tabs.currentTab?.id)
        switchTab(1)
        assertSame(originalView, pages.parked.peek(firstTabId)?.view)

        switchTab(0)
        assertSame("Switching back must reattach the original WebView", originalView, pages.current)
        assertEquals("user-typed-form-draft", originalView.getTag(tagKey))
        pumpUntil("form draft retry history recorded") { historyVisits(url) == 1 }
    }

    @Test fun incognitoRetryDoesNotWriteNormalHistoryDatabase() {
        val (_, activity) = openWindow(incognito = true)
        currentActivity = activity
        assertTrue(privacy.isIncognito)
        val url = "https://retry-private.example/path"

        failInitialLoad(url)
        val tabId = tabs.currentTab!!.id
        invokeRetry()
        currentActivity.onPageStarted(currentActivity.webView, url)
        currentActivity.onPageFinished(currentActivity.webView, url, true, false)
        currentActivity.onPageCommitVisible(currentActivity.webView, url)
        assertNull(state.pageFailure)
        assertEquals(tabId, pages.readyTabId)
        main.idleFor(Duration.ofMillis(500))
        assertEquals("Normal history DB must never receive incognito URLs", 0, historyVisits(url))
    }
}
