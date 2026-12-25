package com.purebrowser.ui.settings

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import com.purebrowser.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Launching a release link reports a local hand-off failure, never a network error. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UpdatePanelOpenLinkTest {
    @Test
    @Config(application = com.purebrowser.App::class)
    fun startupAndSettingsKeysOnTheSameStoreShareSameKeyAndIsolateDifferentKeys() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            // UpdatePanel uses LocalActivity (a ViewModelStoreOwner) and key "update-$installAfterDownload".
            val owner: ViewModelStoreOwner = controller.get()
            fun model(installAfterDownload: Boolean): UpdatePanelModel =
                ViewModelProvider(owner)["update-$installAfterDownload", UpdatePanelModel::class.java]

            val startup = model(installAfterDownload = false)
            val startupAgain = ViewModelProvider(owner)["update-false", UpdatePanelModel::class.java]
            assertSame(startup, startupAgain)
            startup.bytes = 1L
            startup.message = R.string.update_downloading

            // A fresh lookup on the same owner/key observes the stored ViewModel's state, not a copy.
            assertEquals(1L, model(installAfterDownload = false).bytes)
            assertEquals(R.string.update_downloading, model(installAfterDownload = false).message)

            val settings = model(installAfterDownload = true)
            assertNotSame(startup, settings)
            assertEquals(0L, settings.bytes)
            assertEquals(R.string.update_intro, settings.message)
            assertSame(startup.repository, settings.repository)

            // Clearing the owning store ends reuse; the next lookup creates a fresh model.
            owner.viewModelStore.clear()
            val afterClear = model(installAfterDownload = false)
            assertNotSame(startup, afterClear)
            assertEquals(0L, afterClear.bytes)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private class NoHandlerContext(base: Context) : ContextWrapper(base) {
        override fun startActivity(intent: Intent) {
            throw android.content.ActivityNotFoundException("No activity for $intent")
        }
    }

    @Test fun aFailedLinkLaunchIsReportedAsLaunchFailureNotNetworkError() {
        val context = RuntimeEnvironment.getApplication()
        assertFalse(launchUpdateLink(NoHandlerContext(context), "https://example.test/releases"))
    }

    private class RecordingContext(base: Context) : ContextWrapper(base) {
        var launched: Intent? = null
        override fun startActivity(intent: Intent) { launched = intent }
    }

    @Test fun anAvailableHandlerCountsAsOpened() {
        val recorder = RecordingContext(RuntimeEnvironment.getApplication())
        assertTrue(launchUpdateLink(recorder, "https://example.test/releases"))
        assertEquals("https://example.test/releases", recorder.launched?.dataString)
    }
}
