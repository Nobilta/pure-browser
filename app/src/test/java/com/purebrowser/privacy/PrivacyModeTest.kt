package com.purebrowser.privacy

import android.app.Application
import android.content.Context
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, shadows = [PrivacyModeTest.NoProfiles::class])
class PrivacyModeTest {
    @Implements(WebViewFeature::class, isInAndroidSdk = false)
    class NoProfiles {
        companion object {
            @JvmStatic @Implementation fun isFeatureSupported(feature: String) = false
        }
    }

    @Test fun cacheModeAndEpochFollowThePrivateSession() {
        val context = RuntimeEnvironment.getApplication()
        val privacy = PrivacyMode(context)
        val view = WebView(context)
        privacy.applyTo(view)
        assertEquals(WebSettings.LOAD_DEFAULT, view.settings.cacheMode)
        val epoch = privacy.sessionEpoch
        privacy.enter()
        privacy.enter()
        assertEquals(epoch + 1, privacy.sessionEpoch)
        privacy.applyTo(view)
        assertEquals(WebSettings.LOAD_NO_CACHE, view.settings.cacheMode)
        privacy.exit(wipeSharedStorage = false)
        privacy.applyTo(view)
        assertEquals(WebSettings.LOAD_DEFAULT, view.settings.cacheMode)
    }

    @Test fun normalAndSharedEmptyCookieReadsRemainSuccessful() {
        val privacy = PrivacyMode(RuntimeEnvironment.getApplication())
        val url = "https://example.test/anonymous"
        assertEquals(Result.success(null), privacy.cookiesFor(url))
        privacy.enter()
        assertTrue(privacy.isIncognito && !privacy.hasRealIsolation)
        assertEquals(Result.success(null), privacy.cookiesFor(url))
    }

    @Test fun exitMarkerReachesDiskBeforeTheCallerResumesAndOutlivesItsCancellation() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val marker = context.getSharedPreferences("exit_cleanup", Context.MODE_PRIVATE)
        val privacy = PrivacyMode(context)
        val scope = ClearDataRequest(setOf(ClearDataType.HISTORY), HistoryPeriod.ALL)
        // An exit whose scope dies while the write is in flight must still leave the marker
        // behind, and the marker must be readable the moment the caller resumes.
        val exit = launch(start = CoroutineStart.UNDISPATCHED) { privacy.markNormalCleanupOnExit(scope) }
        exit.cancel()
        exit.join()
        assertTrue(marker.getBoolean("pending", false))
        assertEquals(scope.toJson().toString(), marker.getString("scope", null))
        assertTrue(marker.getLong("requested_at", 0L) > 0L)
    }
}
