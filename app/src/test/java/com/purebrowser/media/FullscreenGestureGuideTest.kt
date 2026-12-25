package com.purebrowser.media

import android.app.Activity
import android.app.Application
import android.view.View
import android.webkit.ValueCallback
import android.webkit.WebView
import com.purebrowser.data.VideoPreferences
import com.purebrowser.ui.shell.FirstUsePreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FullscreenGestureGuideTest {
    @Test fun aGuideThatStoppedRenderingCannotKeepTheControlsPinned() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        // The only enabled gesture is the horizontal seek, so the guide exists only while the
        // page reports a seek range.
        var seekable = true
        val page = object : WebView(activity) {
            override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
                if (script.contains("JSON.stringify(out)")) {
                    val range = if (seekable) ""","duration":120,"seekStart":0,"seekEnd":120""" else ""
                    resultCallback?.onReceiveValue(
                        """[{"frameId":"page","videoId":"video","hasVideo":true,"playing":true,"fullscreen":true,"nativeControlsAvailable":true$range}]""")
                } else {
                    resultCallback?.onReceiveValue("true")
                }
            }
        }
        val tracker = MediaPlaybackTracker(page) {}
        tracker.probe()
        val host = FullscreenVideoView(
            activity, View(activity), VideoPreferences(verticalGestures = false, holdToBoost = false),
            enhancedPlayback = true, tracker = tracker, titleProvider = { "Playing video" },
            canCast = { false }, onExit = {}, onChooseSpeed = {}, castContent = {},
            backgroundPlayback = { false }, onBackgroundPlaybackChange = {},
        )
        try {
            host.update(tracker.current)
            assertFalse(FirstUsePreferences(activity).seen("video_seen"))
            seekable = false
            tracker.probe()
            host.update(tracker.current)
            assertFalse("A guide that is no longer drawn must not swallow Back", host.handleBack())
            assertFalse(FirstUsePreferences(activity).seen("video_seen"))
            seekable = true
            tracker.probe()
            host.update(tracker.current)
            assertTrue("Back should dismiss the guide once it can be shown again", host.handleBack())
            assertTrue(FirstUsePreferences(activity).seen("video_seen"))
        } finally {
            host.release()
            tracker.close()
            page.destroy()
            controller.pause().stop().destroy()
        }
    }
}
