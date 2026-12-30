package com.purebrowser.ui.shell

import android.net.Uri
import android.os.Looper
import android.webkit.WebView
import androidx.lifecycle.ViewModelProvider
import androidx.webkit.JavaScriptExecutionException
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewOutcomeReceiver
import com.purebrowser.App
import com.purebrowser.MainActivity
import com.purebrowser.core.BrowserPageHost
import com.purebrowser.download.closeAndAwait
import com.purebrowser.media.MediaPlaybackTracker
import com.purebrowser.tabs.BrowserSessionState
import com.purebrowser.tabs.BrowserSessionStateTest
import com.purebrowser.tabs.TabManager
import com.purebrowser.tabs.resetApplicationFactory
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
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
@LooperMode(LooperMode.Mode.PAUSED)
class PlaybackSpeedRegressionTest {
    private val app get() = RuntimeEnvironment.getApplication() as App
    private val main get() = shadowOf(Looper.getMainLooper())
    private val controllers = mutableListOf<ActivityController<MainActivity>>()
    private lateinit var activity: MainActivity

    private class RecordingProxy : JavaScriptReplyProxy() {
        val messages = mutableListOf<String>()
        override fun postMessage(message: String) { messages += message }
        override fun postMessage(message: ByteArray) {}
        override fun executeJavaScript(script: String,
            receiver: WebViewOutcomeReceiver<String, JavaScriptExecutionException>?) {}
    }

    @Before fun setUp() {
        resetApplicationFactory()
        FirstUsePreferences(app).markSeen("welcome_seen")
        app.getSharedPreferences("browser_preferences", 0).edit()
            .putBoolean("auto_check_updates", false)
            .putBoolean("incognito_enabled", false)
            .putFloat("video_speed", 2.0f)
            .commit()
        app.getSharedPreferences("browser_settings", 0).edit().putBoolean("restore_last_session", false).commit()
        app.getSharedPreferences("package_migration", 0).edit().putBoolean("used", true).commit()
    }

    @After fun tearDown() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }
        controllers.clear()
        app.downloadHandler.closeAndAwait()
    }

    private fun pumpBriefly(ms: Long = 80) {
        main.idleFor(Duration.ofMillis(ms))
    }

    private fun openWindow(incognito: Boolean = false, preferredSpeed: Float = 2.0f): Pair<BrowserPageHost, TabManager> {
        app.getSharedPreferences("browser_preferences", 0).edit()
            .putFloat("video_speed", preferredSpeed)
            .putBoolean("incognito_enabled", incognito).commit()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        controllers += controller
        activity = controller.get()
        val session = ViewModelProvider(activity)[BrowserSessionState::class.java]
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!session.initialized && System.nanoTime() < deadline) {
            main.idleFor(Duration.ofMillis(25)); Thread.sleep(10)
        }
        pumpBriefly(100)
        val pages = field("pages") as BrowserPageHost
        pages.setForeground(pages.current, tabManager().currentTab?.id)
        return pages to tabManager()
    }

    private fun field(name: String): Any? =
        MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity)

    private fun tabManager(): TabManager = field("tabManager") as TabManager

    private fun installTracker(pages: BrowserPageHost, view: WebView): Pair<MediaPlaybackTracker, RecordingProxy> {
        pages.setForeground(view, tabManager().currentTab?.id)
        pages.media.install(view) { v, tracker, signal ->
            MainActivity::class.java.getDeclaredMethod(
                "applyMediaSignal", WebView::class.java,
                MediaPlaybackTracker::class.java, MediaPlaybackTracker.Signal::class.java,
            ).apply { isAccessible = true }.invoke(activity, v, tracker, signal)
        }
        val tracker = pages.media.trackerOf(view)!!
        return tracker to RecordingProxy()
    }

    private val origin = Uri.parse("https://player.example")

    private fun postState(tracker: MediaPlaybackTracker, proxy: RecordingProxy, videoId: String = "v1",
        playing: Boolean = true, rate: Double = 1.0, fullscreen: Boolean = false, boosting: Boolean = false,
        frameId: String = "frame-one") {
        val json = JSONObject()
            .put("type", "state").put("frameId", frameId).put("videoId", videoId)
            .put("frameUrl", "https://player.example/watch").put("mainFrame", true)
            .put("hasVideo", true).put("hasMedia", true).put("playing", playing)
            .put("playbackRate", rate).put("fullscreen", fullscreen).put("boosting", boosting)
            .put("videoFit", "NATURAL").put("videoMirror", false)
            .put("sourceUrl", "https://cdn.example/$videoId.mp4")
            .put("urls", org.json.JSONArray().put("https://cdn.example/$videoId.mp4"))
        tracker.handleMessage(json.toString(), origin, true, proxy)
        pumpBriefly(30)
    }

    private fun ackAll(tracker: MediaPlaybackTracker, proxy: RecordingProxy) {
        proxy.messages.map { JSONObject(it) }.forEach { cmd ->
            tracker.handleMessage(JSONObject().put("type", "ack").put("id", cmd.getInt("id"))
                .put("frameId", cmd.getString("frameId")).put("ok", true).toString(), origin, true, proxy)
        }
        proxy.messages.clear()
        pumpBriefly(30)
    }

    private fun rateCommands(proxy: RecordingProxy): List<JSONObject> =
        proxy.messages.map(::JSONObject).filter {
            it.optString("type") in setOf("applyDefaultPlaybackRate", "setPlaybackRate")
        }

    private fun applyManualSpeed(speed: Float) {
        MainActivity::class.java.getDeclaredMethod("applyPlaybackSpeed", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(activity, speed)
    }

    @Test fun speedChangeDuringTabSelectionDoesNotReachTheDepartingPlayer() {
        val (pages, _) = openWindow(preferredSpeed = 1f)
        val view = activity.webView
        val (tracker, proxy) = installTracker(pages, view)
        postState(tracker, proxy, playing = false)
        activity.tabManager.createTab("https://next.example/")
        assertSame(view, pages.current)
        applyManualSpeed(1.5f)
        assertTrue(rateCommands(proxy).isEmpty())
    }

    @Test fun manualSpeedChosenWhilePausedBeforeFirstPlayIsNotOverwrittenByDefault() {
        val (pages, _) = openWindow(preferredSpeed = 2.0f)
        val view = pages.current!!
        val (tracker, proxy) = installTracker(pages, view)

        postState(tracker, proxy, playing = false, rate = 1.0)
        assertTrue(rateCommands(proxy).isEmpty())

        applyManualSpeed(1.5f)
        pumpBriefly(50)
        val manual = rateCommands(proxy)
        assertEquals(1, manual.size)
        assertEquals("setPlaybackRate", manual[0].getString("type"))
        assertEquals(1.5, manual[0].getDouble("rate"), 0.0001)
        ackAll(tracker, proxy)

        // First play after pre-play manual adjustment: default speed must not fire.
        postState(tracker, proxy, playing = true, rate = 1.5)
        assertTrue("Default speed must not overwrite pre-play manual rate: ${rateCommandsProxy(proxy)}",
            rateCommands(proxy).isEmpty())

        // Pause and resume again: explicit selection stays in effect.
        postState(tracker, proxy, playing = false, rate = 1.5)
        postState(tracker, proxy, playing = true, rate = 1.5)
        assertTrue(rateCommands(proxy).isEmpty())
    }

    private fun rateCommandsProxy(proxy: RecordingProxy) = proxy.messages.joinToString()

    @Test fun defaultAppliesOnceAcrossPauseResumeFullscreenAndResidentTabReturn() {
        val (pages, tabs) = openWindow(preferredSpeed = 1.8f)
        val view = pages.current!!
        val (tracker, proxy) = installTracker(pages, view)

        postState(tracker, proxy, playing = true, rate = 1.0)
        var commands = rateCommands(proxy)
        assertEquals(1, commands.size)
        assertEquals("applyDefaultPlaybackRate", commands[0].getString("type"))
        assertEquals(1.8, commands[0].getDouble("rate"), 0.0001)
        ackAll(tracker, proxy)

        postState(tracker, proxy, playing = true, rate = 1.8)
        postState(tracker, proxy, playing = false, rate = 1.8)
        postState(tracker, proxy, playing = true, rate = 1.8)
        postState(tracker, proxy, playing = true, rate = 1.8, fullscreen = true)
        postState(tracker, proxy, playing = true, rate = 1.8, fullscreen = false)
        assertTrue("Default must only be applied once for this media: ${rateCommandsProxy(proxy)}",
            rateCommands(proxy).isEmpty())

        // Switch away to another tab and back to the resident tab: probe identity survives.
        pages.readyTabId = tabs.currentTab!!.id
        tabs.createTab("https://second-tab.example/", select = false, title = "Second")
        switchTab(1)
        assertEquals(1, tabs.currentIndex)
        switchTab(0)
        pumpBriefly(50)
        assertSame(view, pages.current)
        assertSame(tracker, pages.media.trackerOf(view))
        proxy.messages.clear()
        postState(tracker, proxy, playing = true, rate = 1.8)
        assertTrue("Switching back to resident tab must not reapply default speed: ${rateCommandsProxy(proxy)}",
            rateCommands(proxy).isEmpty())

        // A new document can reuse a probe identity.
        tracker.reset()
        postState(tracker, proxy, playing = true, rate = 1.0)
        assertEquals("applyDefaultPlaybackRate", rateCommands(proxy).single().getString("type"))
    }

    private fun switchTab(index: Int) {
        MainActivity::class.java.getDeclaredMethod("switchToTab", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(activity, index)
        pumpBriefly(80)
    }

    @Test fun newSourceIdentityGetsDefaultSpeedAndIncognitoWritesNoSitePreference() {
        val (pages, _) = openWindow(preferredSpeed = 2.0f)
        val view = pages.current!!
        val (tracker, proxy) = installTracker(pages, view)
        postState(tracker, proxy, playing = true, rate = 1.0)
        ackAll(tracker, proxy)

        // Same element loading a new media source: playback-probe emits a fresh videoId.
        postState(tracker, proxy, videoId = "v2", playing = true, rate = 1.0)
        val forNew = rateCommands(proxy)
        assertEquals(1, forNew.size)
        assertEquals("applyDefaultPlaybackRate", forNew[0].getString("type"))
        assertEquals("v2", forNew[0].getString("videoId"))

        // Tracker rejects out-of-range default rates without sending anything.
        proxy.messages.clear()
        tracker.setDefaultPlaybackRate(9f) { ok -> assertFalse(ok) }
        assertTrue(rateCommands(proxy).isEmpty())

        // Incognito: speed changes only touch page playback state, never site preferences or saved speed.
        tearDownControllersOnly()
        app.getSharedPreferences("browser_preferences", 0).edit().putBoolean("incognito_enabled", true).commit()
        val sitePrefs = app.getSharedPreferences("site_settings", 0)
        val sitesBefore = sitePrefs.getString("sites", null)
        val speedPrefBefore = app.getSharedPreferences("browser_preferences", 0).getFloat("video_speed", 2f)
        val (pPages, _) = openWindow(incognito = true, preferredSpeed = 2.0f)
        val pView = pPages.current!!
        val (pTracker, pProxy) = installTracker(pPages, pView)
        postState(pTracker, pProxy, playing = true, rate = 1.0)
        applyManualSpeed(1.7f)
        pumpBriefly(50)
        ackAll(pTracker, pProxy)
        assertEquals(sitesBefore, sitePrefs.getString("sites", null))
        assertEquals(speedPrefBefore,
            app.getSharedPreferences("browser_preferences", 0).getFloat("video_speed", 2f), 0f)
    }

    private fun tearDownControllersOnly() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }
        controllers.clear()
        pumpBriefly(50)
    }

    private fun initializedSpeed(tracker: MediaPlaybackTracker): String? =
        MediaPlaybackTracker::class.java.getDeclaredField("initializedSpeed")
            .apply { isAccessible = true }.get(tracker) as String?

    private fun ackDefaults(tracker: MediaPlaybackTracker, proxy: RecordingProxy, ok: Boolean) {
        proxy.messages.map { JSONObject(it) }.filter { it.optString("type") == "applyDefaultPlaybackRate" }
            .forEach { cmd ->
                tracker.handleMessage(JSONObject().put("type", "ack").put("id", cmd.getInt("id"))
                    .put("frameId", cmd.getString("frameId")).put("ok", ok).toString(), origin, true, proxy)
            }
        proxy.messages.clear()
        pumpBriefly(20)
    }

    @Test fun failedAndTimedOutDefaultRetriesOnNextSignalAndLocksOnlyOnSuccess() {
        val (pages, _) = openWindow(preferredSpeed = 1.8f)
        val view = pages.current!!
        val (tracker, proxy) = installTracker(pages, view)

        postState(tracker, proxy, playing = true, rate = 1.0)
        assertEquals(1, rateCommands(proxy).size)
        assertNull(initializedSpeed(tracker))

        // A duplicate request while the first is still in flight does not re-send.
        val coalesced = mutableListOf<Boolean>()
        tracker.setDefaultPlaybackRate(1.8f) { coalesced += it }
        assertEquals(1, rateCommands(proxy).size)
        assertEquals(listOf(true), coalesced)

        // Explicit failure leaves initializedSpeed unlocked so the next signal retries.
        ackDefaults(tracker, proxy, ok = false)
        assertNull(initializedSpeed(tracker))
        postState(tracker, proxy, playing = true, rate = 1.0)
        assertEquals(1, rateCommands(proxy).size)

        // That retry times out after 2s without ack, unlocking the next signal as well.
        main.idleFor(Duration.ofSeconds(3))
        assertNull(initializedSpeed(tracker))
        proxy.messages.clear()
        postState(tracker, proxy, playing = false, rate = 1.0)

        // Direct external callback on timeout: false delivered once, late ack ignored.
        val direct = mutableListOf<Boolean>()
        tracker.setDefaultPlaybackRate(1.8f) { direct += it }
        assertEquals(1, rateCommands(proxy).size)
        val timedId = rateCommands(proxy).single().getInt("id")
        main.idleFor(Duration.ofSeconds(3))
        assertEquals(listOf(false), direct)
        assertNull(initializedSpeed(tracker))
        tracker.handleMessage(JSONObject().put("type", "ack").put("id", timedId)
            .put("frameId", "frame-one").put("ok", true).toString(), origin, true, proxy)
        pumpBriefly(20)
        assertEquals(listOf(false), direct)
        assertNull(initializedSpeed(tracker))

        // Next signal succeeds and locks the default.
        proxy.messages.clear()
        postState(tracker, proxy, playing = true, rate = 1.0)
        assertEquals(1, rateCommands(proxy).size)
        ackDefaults(tracker, proxy, ok = true)
        assertEquals("frame-one/v1", initializedSpeed(tracker))
        postState(tracker, proxy, playing = true, rate = 1.8)
        assertTrue(rateCommands(proxy).isEmpty())
    }

    @Test fun manualSpeedOrResetDuringInFlightDefaultIsNotOverwrittenByLateSuccess() {
        val (pages, _) = openWindow(preferredSpeed = 2.0f)
        val view = pages.current!!
        val (tracker, proxy) = installTracker(pages, view)

        postState(tracker, proxy, playing = true, rate = 1.0)
        assertEquals(1, rateCommands(proxy).size)
        val defaultCmd = JSONObject(proxy.messages.single())
        proxy.messages.clear()

        // User picks manual speed while default is awaiting ack; then default ack arrives late.
        applyManualSpeed(1.4f)
        pumpBriefly(30)
        val manualCmd = JSONObject(proxy.messages.single())
        assertEquals("setPlaybackRate", manualCmd.getString("type"))
        proxy.messages.clear()
        tracker.handleMessage(JSONObject().put("type", "ack").put("id", manualCmd.getInt("id"))
            .put("frameId", manualCmd.getString("frameId")).put("ok", true).toString(), origin, true, proxy)
        tracker.handleMessage(JSONObject().put("type", "ack").put("id", defaultCmd.getInt("id"))
            .put("frameId", defaultCmd.getString("frameId")).put("ok", true).toString(), origin, true, proxy)
        pumpBriefly(20)
        assertEquals("frame-one/v1", initializedSpeed(tracker))
        postState(tracker, proxy, playing = true, rate = 1.4)
        assertTrue(rateCommands(proxy).isEmpty())

        // reset() clears both confirmed and in-flight state; a fresh signal applies default again.
        tracker.reset()
        postState(tracker, proxy, playing = true, rate = 1.0)
        assertEquals("applyDefaultPlaybackRate", rateCommands(proxy).single().getString("type"))
        tracker.reset()
        assertNull(initializedSpeed(tracker))
        proxy.messages.clear()
        postState(tracker, proxy, playing = true, rate = 1.0)
        assertEquals(1, rateCommands(proxy).size)
        ackDefaults(tracker, proxy, ok = true)
        assertEquals("frame-one/v1", initializedSpeed(tracker))
    }
}
