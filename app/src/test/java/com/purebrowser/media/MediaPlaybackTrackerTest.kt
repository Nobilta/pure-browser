package com.purebrowser.media

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Looper
import android.webkit.ValueCallback
import android.webkit.WebView
import androidx.webkit.JavaScriptExecutionException
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewOutcomeReceiver
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MediaPlaybackTrackerTest {
    private class ProbeView(context: Context) : WebView(context) {
        var signals = JSONArray()
        var playCommands = 0
        var deferCallbacks = false
        val callbacks = mutableListOf<ValueCallback<String>>()
        val scripts = mutableListOf<String>()
        override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
            scripts += script
            if (script.contains("\"type\":\"play\"")) playCommands++
            if (deferCallbacks && resultCallback != null) {
                callbacks += resultCallback
                return
            }
            if (script.contains("JSON.stringify(out)")) resultCallback?.onReceiveValue(signals.toString())
        }
    }

    private class FakeReplyProxy : JavaScriptReplyProxy() {
        val messages = mutableListOf<String>()
        override fun postMessage(message: String) { messages += message }
        override fun postMessage(message: ByteArray) {}
        override fun executeJavaScript(script: String,
            receiver: WebViewOutcomeReceiver<String, JavaScriptExecutionException>?) {}
    }

    private val playerOrigin = Uri.parse("https://player.example")
    private val embedOrigin = Uri.parse("https://embed.example")

    private fun post(tracker: MediaPlaybackTracker, json: JSONObject, origin: Uri = playerOrigin,
        mainFrame: Boolean = true, proxy: JavaScriptReplyProxy? = null) {
        tracker.handleMessage(json.toString(), origin, mainFrame, proxy)
    }

    private fun field(tracker: MediaPlaybackTracker, name: String): Any? =
        MediaPlaybackTracker::class.java.getDeclaredField(name).apply { isAccessible = true }.get(tracker)

    private fun frameKeys(tracker: MediaPlaybackTracker): Set<String> =
        (field(tracker, "frames") as Map<*, *>).keys.map { it as String }.toSet()

    private fun originKeys(tracker: MediaPlaybackTracker): Set<String> =
        (field(tracker, "frameOrigins") as Map<*, *>).keys.map { it as String }.toSet()

    private fun signal(frame: String, playing: Boolean, media: Boolean = true) = JSONObject()
        .put("frameId", frame).put("videoId", if (media) "video" else "")
        .put("hasVideo", media).put("hasMedia", media).put("playing", playing)
        .put("playbackAvailable", media).put("frameUrl", "https://example.com/")

    @Test fun aRemovedFrameExpiresWithoutWaitingForAnotherDocumentMessage() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val states = mutableListOf<MediaPlaybackTracker.Signal>()
        val tracker = MediaPlaybackTracker(view, onSignal = states::add)
        view.signals = JSONArray().put(signal("child", true))
        tracker.probe()
        assertTrue(tracker.current.isPlaying)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        view.signals = JSONArray().put(signal("parent", false, false))
        tracker.probe()
        assertTrue(tracker.current.isPlaying)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertFalse(tracker.current.hasMedia)
        assertFalse(states.last().isPlaying)
        tracker.close(); view.destroy()
    }

    @Test fun suspensionRejectsDelayedPlayingSnapshotsAndReturningDoesNotRestartPlayback() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view) {}
        view.signals = JSONArray().put(signal("page", true))
        tracker.probe()
        tracker.setSuspended(true)
        assertFalse(tracker.current.isPlaying)
        tracker.probe()
        assertFalse(tracker.current.isPlaying)
        tracker.setSuspended(false)
        assertFalse(tracker.current.isPlaying)
        assertEquals(0, view.playCommands)
        tracker.setPlaying(true)
        assertEquals(1, view.playCommands)
        tracker.probe()
        assertTrue(tracker.current.isPlaying)
        tracker.close(); view.destroy()
    }

    @Test fun navigationResetCancelsTheOldFrameDeadline() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val states = mutableListOf<MediaPlaybackTracker.Signal>()
        val tracker = MediaPlaybackTracker(view, onSignal = states::add)
        view.signals = JSONArray().put(signal("page", true))
        tracker.probe(); tracker.reset()
        val count = states.size
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        assertEquals(count, states.size)
        assertFalse(tracker.current.hasMedia)
        tracker.close(); view.destroy()
    }

    @Test fun navigationRejectsAnOldSnapshotButAcceptsTheNextDocument() {
        val view = ProbeView(RuntimeEnvironment.getApplication()).apply { deferCallbacks = true }
        val tracker = MediaPlaybackTracker(view) {}
        tracker.probe()
        val old = view.callbacks.removeAt(0)
        tracker.reset()
        tracker.probe()
        old.onReceiveValue(JSONArray().put(signal("old", true)
            .put("mainFrame", true).put("pageTitle", "Old page")).toString())
        assertFalse(tracker.current.hasMedia)
        assertNull(tracker.pageTitle)
        view.callbacks.removeAt(0).onReceiveValue(JSONArray().put(signal("new", true)
            .put("mainFrame", true).put("pageTitle", "New page")).toString())
        assertEquals("new/video", tracker.current.identity)
        assertEquals("New page", tracker.pageTitle)
        tracker.close(); view.destroy()
    }

    @Test fun navigationRejectsAnOldCommandResultWithoutProbingTheNewDocument() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view) {}
        view.signals = JSONArray().put(signal("old", true))
        tracker.probe()
        view.deferCallbacks = true
        val results = mutableListOf<Boolean>()
        tracker.togglePlayback(results::add)
        val command = view.callbacks.removeAt(0)
        tracker.reset()
        command.onReceiveValue("true")
        assertEquals(listOf(false), results)
        assertTrue(view.callbacks.isEmpty())
        assertFalse(tracker.current.hasMedia)
        tracker.close(); view.destroy()
    }

    @Test fun navigationRejectsAnOldInstalledProbeFallback() {
        val view = ProbeView(RuntimeEnvironment.getApplication()).apply { deferCallbacks = true }
        val tracker = MediaPlaybackTracker(view) {}
        MediaPlaybackTracker::class.java.getDeclaredField("isInstalled").apply {
            isAccessible = true
            setBoolean(tracker, true)
        }
        tracker.probe()
        val old = view.callbacks.removeAt(0)
        tracker.reset()
        old.onReceiveValue("false")
        assertTrue(view.callbacks.isEmpty())
        tracker.probe()
        view.callbacks.removeAt(0).onReceiveValue("false")
        assertEquals(1, view.callbacks.size)
        tracker.close(); view.destroy()
    }

    @Test fun selectedMediaTitleIsReplacedAndClearedWithItsSignal() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view) {}
        view.signals = JSONArray().put(signal("player", true).put("mediaTitle", "Episode 1"))
        tracker.probe()
        assertEquals("Episode 1", tracker.current.mediaTitle)
        view.signals = JSONArray().put(signal("player", true).put("mediaTitle", "Episode 2"))
        tracker.probe()
        assertEquals("Episode 2", tracker.current.mediaTitle)
        view.signals = JSONArray().put(signal("player", true).put("mediaTitle", JSONObject.NULL))
        tracker.probe()
        assertNull(tracker.current.mediaTitle)
        assertNull(MediaPlaybackTracker.decodeSignal(signal("empty", false, false)
            .put("mediaTitle", "Stale episode"))?.mediaTitle)
        tracker.close(); view.destroy()
    }

    @Test fun picturePreferencesFollowTheReportedMediaAndUnknownRatiosUseNatural() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view) {}
        view.signals = JSONArray().put(signal("player", true).put("videoMirror", true).put("videoFit", "FILL"))
        tracker.probe()
        assertTrue(tracker.current.videoMirror)
        assertEquals(com.purebrowser.core.VideoFit.FILL, tracker.current.videoFit)
        view.signals = JSONArray().put(signal("player", true).put("videoId", "next"))
        tracker.probe()
        assertFalse(tracker.current.videoMirror)
        assertEquals(com.purebrowser.core.VideoFit.NATURAL, tracker.current.videoFit)
        assertEquals(com.purebrowser.core.VideoFit.NATURAL,
            MediaPlaybackTracker.decodeSignal(signal("player", true).put("videoFit", "UNKNOWN"))?.videoFit)
        assertFalse(MediaPlaybackTracker.decodeSignal(signal("empty", false, false)
            .put("videoMirror", true))!!.videoMirror)
        tracker.close(); view.destroy()
    }

    @Test fun pageTitleComesFromTheTopDocumentAndCanBeEmpty() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view) {}
        view.signals = JSONArray()
            .put(signal("top", false, false).put("mainFrame", true).put("pageTitle", "Webpage"))
            .put(signal("embed", true).put("mainFrame", false).put("pageTitle", "Embedded player"))
        tracker.probe()
        assertEquals("Webpage", tracker.pageTitle)
        assertEquals("embed/video", tracker.current.identity)
        view.signals.getJSONObject(0).put("pageTitle", "")
        tracker.probe()
        assertEquals("", tracker.pageTitle)
        tracker.reset()
        assertNull(tracker.pageTitle)
        tracker.close(); view.destroy()
    }

    @Test
    fun aFrameIdIsBoundToTheOriginThatFirstReportedIt() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view, onSignal = {})
        val probe = android.net.Uri.parse("https://player.example")
        val adFrame = android.net.Uri.parse("https://ads.example")

        // The probe derives its id from the clock and Math.random, so another frame cannot
        // guess the id it is about to use; the first reporter therefore owns it.
        assertTrue(tracker.claimsFrame("frame-a", probe))
        assertTrue(tracker.claimsFrame("frame-a", probe))
        assertFalse("another origin must not speak for a frame it does not own",
            tracker.claimsFrame("frame-a", adFrame))
        // Cross-origin embeds keep working: they report under an id of their own.
        assertTrue(tracker.claimsFrame("frame-b", adFrame))
        // A port distinguishes origins, since the probe runs on any http(s) host.
        assertFalse(tracker.claimsFrame("frame-a", android.net.Uri.parse("https://player.example:8443")))
        assertTrue(tracker.claimsFrame("frame-c", android.net.Uri.parse("https://player.example:8443")))

        tracker.close(); view.destroy()
    }

    @Test
    fun anAgedOutBindingDoesNotBlockNewFrames() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view, onSignal = {})
        val player = android.net.Uri.parse("https://player.example")
        val embed = android.net.Uri.parse("https://embed.example")
        assertTrue(tracker.claimsFrame("frame-old", player))
        // Bindings are dropped by the pass that runs when a frame ages out, so a frame has to be
        // reporting for that pass to be scheduled at all; a claim with no frame beside it would
        // never expire, and this test would pass without exercising anything.
        view.signals = JSONArray().put(signal("frame-old", true))
        tracker.probe()
        assertFalse(
            "while its frame is alive the binding still owns the id",
            tracker.claimsFrame("frame-old", embed),
        )
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        // The binding left with the frame, so the id — unguessable, derived from the clock and
        // Math.random — can be claimed again by whoever reports it next.
        assertTrue(tracker.claimsFrame("frame-old", embed))
        tracker.close(); view.destroy()
    }

    @Test
    fun aFullBindingTableMakesRoomInsteadOfIgnoringLaterFrames() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view, onSignal = {})
        val embed = android.net.Uri.parse("https://embed.example")
        // Fill the table the way a page with many iframes would.
        repeat(256) { assertTrue(tracker.claimsFrame("filler-$it", embed)) }
        // A rejected report never reaches the expiry pass, so the table has to make room itself;
        // otherwise the page's own player would be ignored for as long as the page lives.
        assertTrue(
            "a later frame must still be able to report",
            tracker.claimsFrame("player", android.net.Uri.parse("https://player.example")),
        )
        // The binding silent longest is the one displaced; here every filler reported at the same
        // instant, so that is the first inserted. It rebinds to its own origin afterwards.
        assertTrue(tracker.claimsFrame("filler-0", embed))
        tracker.close(); view.destroy()
    }

    @Test fun multiplePlayersChooseOneCurrentAndFullscreenPinFollowsIt() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view) {}
        val main = signal("main", true).put("videoId", "main-video").put("score", 4)
        val embed = signal("embed", true).put("videoId", "embed-video").put("score", 9)
            .put("isFullscreen", true).put("fullscreen", true).put("nativeControlsAvailable", true)
        view.signals = JSONArray().put(main).put(embed)
        tracker.probe()
        assertEquals("embed-video", tracker.current.videoId)
        view.scripts.clear()
        tracker.setFullscreenControls(true)
        assertTrue("the fullscreen takeover targets the chosen player",
            view.scripts.any { it.contains("\"type\":\"nativeControls\"") && it.contains("\"frameId\":\"embed\"") })
        view.scripts.clear()
        tracker.togglePlayback()
        assertTrue(view.scripts.any { it.contains("\"type\":\"togglePlayback\"") && it.contains("\"frameId\":\"embed\"") })
        tracker.close(); view.destroy()
    }

    @Test fun removingTheFullscreenPlayerDropsThePinAndMovesControlsToTheRemainingOne() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view) {}
        val main = signal("main", true).put("videoId", "main-video").put("score", 3)
        val embed = signal("embed", true).put("videoId", "embed-video").put("score", 8)
            .put("isFullscreen", true).put("fullscreen", true).put("nativeControlsAvailable", true)
        view.signals = JSONArray().put(main).put(embed)
        tracker.probe()
        tracker.setFullscreenControls(true)
        // The embed stops reporting; its cached signal expires after the frame timeout while
        // the remaining player keeps reporting.
        view.signals = JSONArray().put(main)
        tracker.probe()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        tracker.probe()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertEquals("main-video", tracker.current.videoId)
        view.scripts.clear()
        tracker.togglePlayback()
        assertTrue("after expiry the control goes to the remaining player",
            view.scripts.any { it.contains("\"type\":\"togglePlayback\"") && it.contains("\"frameId\":\"main\"") })
        assertFalse(view.scripts.any { it.contains("\"frameId\":\"embed\"") })
        tracker.close(); view.destroy()
    }

    @Test fun aFrameReplacingItsVideoDoesNotKeepTheOldFullscreenTarget() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view) {}
        val first = signal("player", true).put("videoId", "first").put("score", 8)
            .put("isFullscreen", true).put("fullscreen", true).put("nativeControlsAvailable", true)
        view.signals = JSONArray().put(first)
        tracker.probe()
        tracker.setFullscreenControls(true)
        view.scripts.clear()
        // Same frame reports a different element after a playlist-style swap.
        view.signals = JSONArray().put(signal("player", true).put("videoId", "second").put("score", 8))
        tracker.probe()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        tracker.togglePlayback()
        assertTrue(view.scripts.any { it.contains("\"type\":\"togglePlayback\"") && it.contains("\"videoId\":\"second\"") })
        assertFalse(view.scripts.any { it.contains("\"videoId\":\"first\"") })
        tracker.close(); view.destroy()
    }
    @Test fun leavingFullscreenRestoresControlsOnThePinnedPlayerAndReturnsToTheCurrentOne() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view) {}
        val main = signal("main", true).put("videoId", "main-video").put("score", 4)
        val embed = signal("embed", true).put("videoId", "embed-video").put("score", 9)
            .put("isFullscreen", true).put("fullscreen", true).put("nativeControlsAvailable", true)
        view.signals = JSONArray().put(main).put(embed)
        tracker.probe()
        tracker.setFullscreenControls(true)
        assertTrue(view.scripts.any { it.contains("\"type\":\"nativeControls\"") && it.contains("\"frameId\":\"embed\"") })
        view.scripts.clear()
        tracker.setFullscreenControls(false)
        assertTrue("leaving fullscreen restores controls on the pinned player first",
            view.scripts.any { it.contains("\"type\":\"restoreControls\"") && it.contains("\"frameId\":\"embed\"") })
        view.scripts.clear()
        tracker.togglePlayback()
        assertTrue("after leaving fullscreen the current player still receives commands",
            view.scripts.any { it.contains("\"type\":\"togglePlayback\"") && it.contains("\"videoId\":\"embed-video\"") })
        var transformResult: Boolean? = null
        tracker.setVideoTransform(false, com.purebrowser.core.VideoFit.NATURAL) { transformResult = it }
        assertEquals("the fullscreen pin is cleared, so transform no longer targets a player", false, transformResult)
        tracker.close(); view.destroy()
    }

    @Test fun aRepeatedlyUpdatedPlayingPlayerIsNotEvictedByIdleFrames() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view) {}
        val signals = JSONArray().put(signal("player", true))
        repeat(31) { signals.put(signal("idle-$it", false)) }
        view.signals = signals
        tracker.probe()
        assertTrue(tracker.current.isPlaying)
        assertEquals(32, frameKeys(tracker).size)
        // Re-reporting an existing player updates it in place rather than adding an entry.
        view.signals = JSONArray().put(signal("player", true))
        tracker.probe()
        assertEquals(32, frameKeys(tracker).size)
        // The 33rd frame must push out an idle one, not the playing player inserted first.
        view.signals = JSONArray().put(signal("idle-31", false))
        tracker.probe()
        assertEquals(32, frameKeys(tracker).size)
        assertTrue("the playing player must survive the 33rd frame", tracker.current.isPlaying)
        assertEquals("player/video", tracker.current.identity)
        assertTrue("player" in frameKeys(tracker))
        assertFalse("idle-0" in frameKeys(tracker))
        view.scripts.clear()
        tracker.togglePlayback()
        assertTrue(view.scripts.any {
            it.contains("\"type\":\"togglePlayback\"") && it.contains("\"frameId\":\"player\"") &&
                it.contains("\"videoId\":\"video\"")
        })
        tracker.close(); view.destroy()
    }

    @Test fun noMediaAndInactiveFramesAreEvictedBeforeActiveOnes() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view) {}
        val signals = JSONArray()
            .put(signal("anchor", true).put("score", 10))
            .put(signal("other", true).put("score", 1))
            .put(signal("nomedia", false, false))
        repeat(29) { signals.put(signal("idle-$it", false)) }
        view.signals = signals
        tracker.probe()
        assertEquals(32, frameKeys(tracker).size)

        // A frame without media goes before any idle media frame.
        view.signals = JSONArray().put(signal("idle-29", false))
        tracker.probe()
        assertEquals(32, frameKeys(tracker).size)
        assertFalse("nomedia" in frameKeys(tracker))
        assertTrue("other" in frameKeys(tracker))
        assertTrue("idle-29" in frameKeys(tracker))

        // Thirty replacements push every earlier idle frame out while the unprotected playing
        // frame stays: inactivity is cleared before activity.
        val replacement = JSONArray()
        repeat(30) { replacement.put(signal("idle-${30 + it}", false)) }
        view.signals = replacement
        tracker.probe()
        assertEquals(32, frameKeys(tracker).size)
        assertTrue("other" in frameKeys(tracker))
        assertTrue("anchor" in frameKeys(tracker))
        assertFalse("idle-0" in frameKeys(tracker))
        assertFalse("idle-29" in frameKeys(tracker))
        assertTrue("idle-30" in frameKeys(tracker))
        assertTrue("idle-59" in frameKeys(tracker))
        assertEquals("anchor/video", tracker.current.identity)
        view.scripts.clear()
        tracker.togglePlayback()
        assertTrue(view.scripts.any {
            it.contains("\"type\":\"togglePlayback\"") && it.contains("\"frameId\":\"anchor\"")
        })
        tracker.close(); view.destroy()
    }

    @Test fun activeFramesAreEvictedLeastRecentlyUpdatedFirstAndReleaseTheirBindings() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view) {}
        post(tracker, signal("anchor", true).put("score", 10))
        post(tracker, signal("other", true).put("score", 1))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        repeat(30) { post(tracker, signal("p-$it", true).put("score", 0)) }
        assertEquals(32, frameKeys(tracker).size)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        post(tracker, signal("p-30", true).put("score", 0))

        assertEquals(32, frameKeys(tracker).size)
        assertTrue("anchor" in frameKeys(tracker))
        assertTrue("p-30" in frameKeys(tracker))
        assertFalse("the active frame that reported earliest is evicted", "other" in frameKeys(tracker))
        assertFalse("its origin binding leaves with the frame", "other" in originKeys(tracker))
        assertTrue(tracker.claimsFrame("other", embedOrigin))
        assertEquals("anchor/video", tracker.current.identity)
        view.scripts.clear()
        tracker.togglePlayback()
        assertTrue(view.scripts.any {
            it.contains("\"type\":\"togglePlayback\"") && it.contains("\"frameId\":\"anchor\"")
        })
        tracker.close(); view.destroy()
    }

    @Test fun repeatedUpdatesRefreshAFramesPositionSoTheOldestReportGoesFirst() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view) {}
        val players = JSONArray().put(signal("anchor", true).put("score", 10))
        repeat(31) { players.put(signal("p-$it", true).put("score", 1)) }
        view.signals = players
        tracker.probe()
        assertEquals(32, frameKeys(tracker).size)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        repeat(5) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            view.signals = JSONArray().put(signal("p-0", true).put("score", 1))
            tracker.probe()
        }
        assertEquals(32, frameKeys(tracker).size)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        view.signals = JSONArray().put(signal("p-31", true).put("score", 1))
        tracker.probe()
        assertEquals(32, frameKeys(tracker).size)
        assertTrue("the refreshed frame keeps its place", "p-0" in frameKeys(tracker))
        assertFalse("the frame that stayed quiet longest goes", "p-1" in frameKeys(tracker))
        assertTrue("p-31" in frameKeys(tracker))
        assertEquals("anchor/video", tracker.current.identity)
        tracker.close(); view.destroy()
    }

    @Test fun switchingThePlayingFrameProtectsTheNewCurrentNotTheOldOne() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view) {}
        view.signals = JSONArray()
            .put(signal("A", true).put("videoId", "a").put("score", 5))
            .put(signal("B", true).put("videoId", "b").put("score", 1))
        tracker.probe()
        assertEquals("A/a", tracker.current.identity)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        view.signals = JSONArray()
            .put(signal("A", true).put("videoId", "a").put("score", 5))
            .put(signal("B", true).put("videoId", "b").put("score", 9))
        tracker.probe()
        assertEquals("B/b", tracker.current.identity)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        val players = JSONArray()
        repeat(30) { players.put(signal("p-$it", true).put("score", 0)) }
        view.signals = players
        tracker.probe()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        view.signals = JSONArray().put(signal("p-30", true).put("score", 0))
        tracker.probe()

        assertEquals(32, frameKeys(tracker).size)
        assertFalse("the previous current loses its protection after the switch", "A" in frameKeys(tracker))
        assertTrue("B" in frameKeys(tracker))
        assertEquals("B/b", tracker.current.identity)
        view.scripts.clear()
        tracker.togglePlayback()
        assertTrue(view.scripts.any {
            it.contains("\"type\":\"togglePlayback\"") && it.contains("\"frameId\":\"B\"") &&
                it.contains("\"videoId\":\"b\"")
        })
        tracker.close(); view.destroy()
    }

    @Test fun aPinnedFullscreenFrameSurvivesFloodsAndBecomesEvictableAfterExit() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view) {}
        post(tracker, signal("main", true).put("videoId", "main-video").put("score", 4))
        post(tracker, signal("embed", true).put("videoId", "embed-video").put("score", 9)
            .put("fullscreen", true).put("nativeControlsAvailable", true), origin = embedOrigin, mainFrame = false)
        assertEquals("embed/embed-video", tracker.current.identity)
        tracker.setFullscreenControls(true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        repeat(30) { post(tracker, signal("p-$it", true).put("score", 0)) }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        post(tracker, signal("p-30", true).put("score", 0))

        assertEquals(32, frameKeys(tracker).size)
        assertTrue("embed" in frameKeys(tracker))
        assertFalse("main" in frameKeys(tracker))
        assertEquals("embed/embed-video", tracker.current.identity)
        view.scripts.clear()
        tracker.togglePlayback()
        assertTrue(view.scripts.any {
            it.contains("\"type\":\"togglePlayback\"") && it.contains("\"frameId\":\"embed\"") &&
                it.contains("\"videoId\":\"embed-video\"")
        })

        view.scripts.clear()
        tracker.setFullscreenControls(false)
        assertTrue("leaving fullscreen restores the pinned player",
            view.scripts.any { it.contains("\"type\":\"restoreControls\"") && it.contains("\"frameId\":\"embed\"") })
        post(tracker, signal("embed", false).put("videoId", "embed-video").put("fullscreen", false),
            origin = embedOrigin, mainFrame = false)
        assertEquals("p-0/video", tracker.current.identity)
        assertFalse(tracker.current.frameId == "embed")

        // Without the fullscreen pin the paused player is ordinary inactive media and goes first.
        val flood = JSONArray()
        repeat(31) { flood.put(signal("q-$it", true).put("score", 5)) }
        view.signals = flood
        tracker.probe()
        assertEquals(32, frameKeys(tracker).size)
        assertFalse("embed" in frameKeys(tracker))
        assertFalse("embed" in originKeys(tracker))
        assertFalse("p-0" in frameKeys(tracker))
        assertTrue("p-30" in frameKeys(tracker))
        assertTrue("q-30" in frameKeys(tracker))
        assertEquals("q-0/video", tracker.current.identity)
        view.scripts.clear()
        tracker.togglePlayback()
        assertTrue(view.scripts.any {
            it.contains("\"type\":\"togglePlayback\"") && it.contains("\"frameId\":\"q-0\"")
        })
        tracker.close(); view.destroy()
    }

    @Test fun aBoostTargetSurvivesFloodsAndIsReleasedWhenItsVideoIsReplaced() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view) {}
        view.signals = JSONArray().put(signal("A", true).put("score", 5))
        tracker.probe()
        tracker.beginBoost(2f) {}
        view.scripts.clear()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        view.signals = JSONArray()
            .put(signal("A", true).put("score", 1))
            .put(signal("B", true).put("score", 9))
        tracker.probe()
        assertEquals("B/video", tracker.current.identity)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        val players = JSONArray()
        repeat(30) { players.put(signal("c-$it", true).put("score", 0)) }
        view.signals = players
        tracker.probe()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        view.signals = JSONArray().put(signal("c-30", true).put("score", 0))
        tracker.probe()

        assertEquals(32, frameKeys(tracker).size)
        assertTrue("the boosted frame stays", "A" in frameKeys(tracker))
        assertTrue("B" in frameKeys(tracker))
        assertFalse("c-0" in frameKeys(tracker))
        assertEquals("B/video", tracker.current.identity)
        view.scripts.clear()
        tracker.togglePlayback()
        assertTrue(view.scripts.any {
            it.contains("\"type\":\"togglePlayback\"") && it.contains("\"frameId\":\"B\"")
        })
        view.scripts.clear()
        tracker.endBoost()
        assertTrue(view.scripts.any {
            it.contains("\"type\":\"endBoost\"") && it.contains("\"frameId\":\"A\"")
        })

        // A replacement video in the boosted frame releases the boost pin so it no longer
        // holds controls aimed at a player that is gone.
        tracker.beginBoost(2f) {}
        view.signals = JSONArray().put(signal("B", true).put("videoId", "video2").put("score", 9))
        tracker.probe()
        assertEquals("B/video2", tracker.current.identity)
        view.scripts.clear()
        tracker.endBoost()
        assertTrue("the stale boost pin is dropped", view.scripts.none { it.contains("\"type\":\"endBoost\"") })
        view.scripts.clear()
        tracker.beginBoost(2f) {}
        tracker.endBoost()
        assertTrue(view.scripts.any {
            it.contains("\"type\":\"endBoost\"") && it.contains("\"frameId\":\"B\"") &&
                it.contains("\"videoId\":\"video2\"")
        })
        tracker.close(); view.destroy()
    }

    @Test fun whenEveryFrameIsPausedTheBestRemainingFrameIsKeptAndTheOldestIsEvicted() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view) {}
        val idle = JSONArray()
        repeat(32) { idle.put(signal("idle-$it", false).put("score", 32 - it)) }
        view.signals = idle
        tracker.probe()
        assertEquals(32, frameKeys(tracker).size)
        assertTrue(tracker.current.hasMedia)
        assertFalse(tracker.current.isPlaying)
        assertEquals("idle-0/video", tracker.current.identity)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        view.signals = JSONArray().put(signal("idle-32", false).put("score", 0))
        tracker.probe()

        assertEquals(32, frameKeys(tracker).size)
        assertTrue("the current best frame is protected", "idle-0" in frameKeys(tracker))
        assertFalse("the next earliest report is evicted", "idle-1" in frameKeys(tracker))
        assertTrue("idle-32" in frameKeys(tracker))
        assertEquals("idle-0/video", tracker.current.identity)
        view.scripts.clear()
        tracker.togglePlayback()
        assertTrue(view.scripts.any {
            it.contains("\"type\":\"togglePlayback\"") && it.contains("\"frameId\":\"idle-0\"")
        })
        tracker.close(); view.destroy()
    }

    @Test fun expiredFramesAreRemovedWithTheirOriginBindings() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val states = mutableListOf<MediaPlaybackTracker.Signal>()
        val tracker2 = MediaPlaybackTracker(view, onSignal = states::add)
        post(tracker2, signal("player", true))
        assertEquals(setOf("player"), frameKeys(tracker2))
        assertEquals(setOf("player"), originKeys(tracker2))
        assertFalse(tracker2.claimsFrame("player", embedOrigin))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        post(tracker2, signal("player", true))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertEquals("a refreshed frame is still alive before its timeout", setOf("player"), frameKeys(tracker2))
        assertTrue(tracker2.current.isPlaying)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertTrue(frameKeys(tracker2).isEmpty())
        assertTrue(originKeys(tracker2).isEmpty())
        assertFalse(tracker2.current.hasMedia)
        assertFalse(states.last().hasMedia)
        assertTrue("the binding left with the expired frame", tracker2.claimsFrame("player", embedOrigin))
        tracker2.close(); view.destroy()
    }

    @Test fun invalidIdsNeverEnterTheFrameOrBindingTables() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view) {}
        val proxy = FakeReplyProxy()
        assertFalse(tracker.claimsFrame("", playerOrigin))
        assertFalse(tracker.claimsFrame("null", playerOrigin))
        assertFalse(tracker.claimsFrame("x".repeat(129), playerOrigin))
        assertTrue(originKeys(tracker).isEmpty())

        repeat(300) {
            post(tracker, signal("x".repeat(129) + it, true), proxy = proxy)
            post(tracker, signal("f$it", true).put("videoId", "v".repeat(65)), proxy = proxy)
        }
        post(tracker, signal("blank", true).put("frameId", "  "))
        post(tracker, signal("nullframe", true).put("frameId", JSONObject.NULL))
        post(tracker, signal("missing-video", true).put("videoId", "v".repeat(65)))
        assertTrue(frameKeys(tracker).isEmpty())
        assertTrue(originKeys(tracker).isEmpty())
        assertFalse(tracker.current.hasMedia)
        assertTrue(proxy.messages.isEmpty())

        // The bounds themselves are still accepted, and an over-long video id is not.
        assertEquals("x".repeat(128), MediaPlaybackTracker.validFrameId("x".repeat(128)))
        assertNull(MediaPlaybackTracker.validFrameId("x".repeat(129)))
        assertEquals("v".repeat(64), MediaPlaybackTracker.validVideoId("v".repeat(64)))
        assertNull(MediaPlaybackTracker.validVideoId("v".repeat(65)))

        // Valid reports still bind to their own origin, including cross-origin embeds.
        post(tracker, signal("player", true), proxy = proxy)
        assertEquals(setOf("player"), frameKeys(tracker))
        assertEquals(setOf("player"), originKeys(tracker))
        assertTrue(tracker.current.isPlaying)
        post(tracker, signal("player", false), origin = embedOrigin)
        assertTrue("another origin must not overwrite a bound frame", tracker.current.isPlaying)
        assertEquals("player/video", tracker.current.identity)
        post(tracker, signal("embed", false).put("videoId", "embed-video"),
            origin = embedOrigin, mainFrame = false)
        assertEquals(setOf("player", "embed"), frameKeys(tracker))
        assertEquals(setOf("player", "embed"), originKeys(tracker))
        assertTrue(tracker.claimsFrame("embed", embedOrigin))
        assertFalse(tracker.claimsFrame("embed", playerOrigin))

        // Acknowledgements pass the same check: invalid or foreign ones are ignored.
        val results = mutableListOf<Boolean>()
        tracker.togglePlayback { results += it }
        val id = JSONObject(proxy.messages.single()).getInt("id")
        post(tracker, JSONObject().put("type", "ack").put("id", id)
            .put("frameId", "x".repeat(129)).put("ok", true), proxy = proxy)
        post(tracker, JSONObject().put("type", "ack").put("id", id)
            .put("frameId", "player").put("ok", true), origin = embedOrigin, proxy = proxy)
        assertTrue(results.isEmpty())
        assertEquals(setOf("player", "embed"), originKeys(tracker))
        post(tracker, JSONObject().put("type", "ack").put("id", id)
            .put("frameId", "player").put("ok", false), proxy = proxy)
        assertEquals(listOf(false), results)
        tracker.close(); view.destroy()
    }

    @Test fun closingClearsFramesBindingsAndFailsPendingCommands() {
        val view = ProbeView(RuntimeEnvironment.getApplication())
        val tracker = MediaPlaybackTracker(view) {}
        val proxy = FakeReplyProxy()
        post(tracker, signal("player", true), proxy = proxy)
        post(tracker, signal("embed", false).put("videoId", "embed-video"),
            origin = embedOrigin, mainFrame = false)
        val results = mutableListOf<Boolean>()
        tracker.togglePlayback { results += it }
        val command = JSONObject(proxy.messages.single())
        assertEquals("player", command.getString("frameId"))
        assertEquals(1, (field(tracker, "pending") as Map<*, *>).size)
        tracker.close()

        assertEquals("pending commands hear that they will not complete", listOf(false), results)
        assertTrue(frameKeys(tracker).isEmpty())
        assertTrue(originKeys(tracker).isEmpty())
        assertTrue((field(tracker, "pending") as Map<*, *>).isEmpty())
        post(tracker, JSONObject().put("type", "ack").put("id", command.getInt("id"))
            .put("frameId", "player").put("ok", true), proxy = proxy)
        post(tracker, signal("late", true))
        tracker.togglePlayback { results += it }
        assertEquals(listOf(false, false), results)
        assertTrue(frameKeys(tracker).isEmpty())
        assertTrue(originKeys(tracker).isEmpty())
        view.destroy()
    }

}
