package com.purebrowser.tabs

import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.webkit.WebViewFeature
import com.purebrowser.App
import com.purebrowser.download.closeAndAwait
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode

/** The session's own history lives and dies with the retained private session, never with the database. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class, shadows = [PrivateHistorySessionTest.NoProfiles::class])
@LooperMode(LooperMode.Mode.PAUSED)
class PrivateHistorySessionTest {
    @Implements(WebViewFeature::class, isInAndroidSdk = false)
    class NoProfiles {
        companion object {
            @JvmStatic @Implementation fun isFeatureSupported(feature: String) = false
        }
    }

    @Test fun sessionHistorySurvivesRecreationAndDiesWithTheSession() {
        val app = RuntimeEnvironment.getApplication() as App
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val factory = ViewModelProvider.AndroidViewModelFactory(app)
        val state = ViewModelProvider(controller.get(), factory)[BrowserSessionState::class.java]
        try {
            assertTrue(state.privateHistory.getAllHistory().isEmpty())
            app.history.addHistory("Normal", "https://normal.example/")
            state.beginPrivateSession()
            state.privateHistory.addHistory("Private", "https://private.example/")

            controller.recreate()
            val retained = ViewModelProvider(controller.get(), factory)[BrowserSessionState::class.java]
            assertSame(state, retained)
            assertEquals(listOf("https://private.example/"), retained.privateHistory.getAllHistory().map { it.url })

            state.endPrivateSession()
            assertTrue(state.privateHistory.getAllHistory().isEmpty())
            assertEquals(listOf("https://normal.example/"), app.history.getAllHistory().map { it.url })
        } finally {
            controller.pause().stop().destroy()
            app.history.close()
            app.downloadHandler.closeAndAwait()
        }
    }
}
