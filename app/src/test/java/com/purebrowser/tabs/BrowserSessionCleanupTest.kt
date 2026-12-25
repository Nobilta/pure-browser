package com.purebrowser.tabs

import android.os.Looper
import android.webkit.WebStorage
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewFeature
import com.purebrowser.App
import com.purebrowser.R
import com.purebrowser.download.closeAndAwait
import com.purebrowser.privacy.ClearDataRequest
import com.purebrowser.privacy.ClearDataType
import com.purebrowser.privacy.DataProfile
import com.purebrowser.privacy.HistoryPeriod
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class,
    shadows = [BrowserSessionCleanupTest.Features::class, BrowserSessionCleanupTest.Storage::class])
@LooperMode(LooperMode.Mode.PAUSED)
class BrowserSessionCleanupTest {
    @Implements(WebViewFeature::class, isInAndroidSdk = false)
    class Features {
        companion object {
            @JvmStatic @Implementation fun isFeatureSupported(feature: String) = feature == WebViewFeature.DELETE_BROWSING_DATA
        }
    }

    @Implements(WebStorageCompat::class, isInAndroidSdk = false)
    class Storage {
        companion object {
            var complete: Runnable? = null
            @JvmStatic @Implementation fun deleteBrowsingData(storage: WebStorage, done: Runnable) { complete = done }
            @JvmStatic @Implementation fun deleteBrowsingDataForSite(storage: WebStorage, site: String, done: Runnable): String {
                complete = done; return site
            }
        }
    }

    private fun cleanupAfterRecreation(timeout: Boolean, finish: Boolean = false) {
        val app = RuntimeEnvironment.getApplication() as App
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val factory = ViewModelProvider.AndroidViewModelFactory(app)
        val state = ViewModelProvider(controller.get(), factory)[BrowserSessionState::class.java]
        try {
            Storage.complete = null
            app.history.addHistory("Before cleanup", "https://visited.example/")
            state.siteSettingsOrigin = "https://private.example"
            state.clearBrowsingData(ClearDataRequest(setOf(ClearDataType.WEBSITE_DATA, ClearDataType.HISTORY), HistoryPeriod.ALL))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(state.clearingBrowsingData)
            assertNotNull(Storage.complete)
            controller.recreate()
            val retained = ViewModelProvider(controller.get(), factory)[BrowserSessionState::class.java]
            assertSame(state, retained)
            assertEquals("https://private.example", retained.siteSettingsOrigin)
            if (finish) {
                controller.pause().stop().destroy()
                assertTrue(state.clearingBrowsingData)
            }
            if (timeout) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(16))
            else Storage.complete!!.run()
            val deadline = System.nanoTime() + 5_000_000_000L
            while (state.clearingBrowsingData && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertFalse(state.clearingBrowsingData)
            assertTrue(app.history.getAllHistory().isEmpty())
            assertEquals(if (timeout) R.string.clear_data_failed else R.string.clear_data_done, state.browsingDataResult)
            state.consumeBrowsingDataResult()
            assertNull(state.browsingDataResult)
            state.endPrivateSession()
            assertNull(state.siteSettingsOrigin)
        } finally {
            if (!finish) controller.pause().stop().destroy()
            Storage.complete = null
            app.history.close()
            app.downloadHandler.closeAndAwait()
        }
    }

    @Test fun interruptedExitUsesItsSavedTimeWindowAndSkipsUnselectedStores() {
        val app = RuntimeEnvironment.getApplication() as App
        val marker = app.getSharedPreferences("exit_cleanup", android.content.Context.MODE_PRIVATE)
        val scope = ClearDataRequest(setOf(ClearDataType.HISTORY), HistoryPeriod.HOUR)
        val exitTime = System.currentTimeMillis() - 2 * 86_400_000L
        try {
            val visits = listOf("old" to exitTime - 3_600_001L, "inside" to exitTime - 10L, "later" to exitTime + 1L)
            app.history.importHistory(visits.map { (name, time) ->
                com.purebrowser.data.ImportedHistory(name, "https://example.test/$name", time, 1)
            })
            app.normalCertificateWarnings.remember("https://example.test")
            runBlocking { app.privacyMode.markNormalCleanupOnExit(scope) }
            marker.edit().putLong("requested_at", exitTime).commit()
            val restarted = com.purebrowser.privacy.PrivacyMode(app)
            restarted.resumeNormalCleanup()
            val deadline = System.nanoTime() + 5_000_000_000L
            while (restarted.isTransitioning && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertFalse(restarted.isTransitioning)
            assertFalse(marker.getBoolean("pending", true))
            assertEquals(setOf("old", "later"), app.history.getAllHistory().map { it.title }.toSet())
            assertTrue(app.normalCertificateWarnings.contains("https://example.test"))
        } finally {
            app.history.close()
            app.downloadHandler.closeAndAwait()
        }
    }

    @Test fun siteCleanupRevokesCertificateDecisionsAfterRotation() = delayedSiteCleanup()

    @Test fun acceptedSiteCleanupFinishesAfterWindowCloseWithoutPublishingFeedback() =
        delayedSiteCleanup(close = true)

    @Test fun timedOutSiteCleanupRejectsLateCallbackAndReportsFailure() = delayedSiteCleanup(timeout = true)

    private fun delayedSiteCleanup(close: Boolean = false, timeout: Boolean = false) {
        val app = RuntimeEnvironment.getApplication() as App
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val factory = ViewModelProvider.AndroidViewModelFactory(app)
        val state = ViewModelProvider(controller.get(), factory)[BrowserSessionState::class.java]
        val origin = "https://example.test"
        val other = "https://other.test"
        try {
            Storage.complete = null
            app.normalCertificateWarnings.remember(origin)
            app.normalCertificateWarnings.remember(other)
            app.normalMediaAccessSession.rememberLogin(origin, "realm", "alice", "secret")
            app.normalMediaAccessSession.rememberLogin(other, "realm", "bob", "other")
            val cleanup = requireNotNull(state.clearSiteData(DataProfile.NORMAL, origin, DataProfile.NORMAL))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(state.clearingSiteData)
            val done = requireNotNull(Storage.complete)
            controller.recreate()
            assertSame(state, ViewModelProvider(controller.get(), factory)[BrowserSessionState::class.java])
            if (close) controller.pause().stop().destroy()
            // A later private session may already own a decision for the same origin.
            app.privateCertificateWarnings.remember(origin)
            app.privateMediaAccessSession.rememberLogin(origin, "realm", "private", "secret")
            assertTrue(state.clearingSiteData)
            assertTrue(app.normalCertificateWarnings.contains(origin))
            if (timeout) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(16))
            else done.run()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(cleanup.isCompleted)
            assertFalse(state.clearingSiteData)
            assertEquals(timeout, app.normalCertificateWarnings.contains(origin))
            assertEquals(timeout, app.normalMediaAccessSession.basic(origin, "realm", false) != null)
            assertTrue(app.normalCertificateWarnings.contains(other))
            assertNotNull(app.normalMediaAccessSession.basic(other, "realm", false))
            assertTrue(app.privateCertificateWarnings.contains(origin))
            assertNotNull(app.privateMediaAccessSession.basic(origin, "realm", false))
            if (close) assertNull(state.siteDataResult) else assertEquals(origin to !timeout, state.siteDataResult)
            state.consumeSiteDataResult()
            app.normalCertificateWarnings.remember(origin)
            done.run()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(app.normalCertificateWarnings.contains(origin))
            assertNull(state.siteDataResult)
        } finally {
            if (!controller.get().isDestroyed) controller.pause().stop().destroy()
            Storage.complete = null
            app.downloadHandler.closeAndAwait()
        }
    }

    @Test fun missingPrivateProfileReportsFailureWithoutUsingNormalStorage() {
        val app = RuntimeEnvironment.getApplication() as App
        val state = BrowserSessionState(app)
        val origin = "https://example.test"
        try {
            Storage.complete = null
            app.normalCertificateWarnings.remember(origin)
            app.privateCertificateWarnings.remember(origin)
            state.clearSiteData(DataProfile.PRIVATE, origin, DataProfile.PRIVATE)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(Storage.complete)
            assertEquals(origin to false, state.siteDataResult)
            assertTrue(app.normalCertificateWarnings.contains(origin))
            assertTrue(app.privateCertificateWarnings.contains(origin))
        } finally { app.downloadHandler.closeAndAwait() }
    }

    @Test
    @Config(shadows = [com.purebrowser.text.LocalHtmlResourcesTest.GeolocationPermissionsShadow::class])
    fun latePrivateDeletionCannotRevokeTheNextSessionsDecisionsForTheSameOrigin() {
        val app = RuntimeEnvironment.getApplication() as App
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val state = ViewModelProvider(controller.get(), ViewModelProvider.AndroidViewModelFactory(app))[BrowserSessionState::class.java]
        val origin = "https://example.test"
        val main = shadowOf(Looper.getMainLooper())
        val next = BrowserSessionState(app)
        fun await(condition: () -> Boolean) {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!condition() && System.nanoTime() < deadline) {
                main.idle()
                Thread.sleep(5)
            }
            assertTrue(condition())
        }
        try {
            Storage.complete = null
            state.beginPrivateSession()
            app.privateCertificateWarnings.remember(origin)
            val job = requireNotNull(state.clearSiteData(DataProfile.NORMAL, origin, DataProfile.PRIVATE))
            main.idle()
            val siteDeletion = requireNotNull(Storage.complete)
            Storage.complete = null
            controller.pause().stop().destroy()
            assertFalse(app.privateCertificateWarnings.contains(origin))
            await { Storage.complete != null }
            Storage.complete!!.run() // Exit's full shared-store cleanup finishes first.
            await { !app.privacyMode.isTransitioning }

            next.beginPrivateSession()
            app.privateCertificateWarnings.remember(origin)
            app.privateMediaAccessSession.rememberLogin(origin, "realm", "new", "secret")
            siteDeletion.run()
            main.idle()
            assertTrue(job.isCompleted)
            assertTrue(app.privateCertificateWarnings.contains(origin))
            assertNotNull(app.privateMediaAccessSession.basic(origin, "realm", false))
            assertNull(state.siteDataResult)
            Storage.complete = null
            next.endPrivateSession()
            await { Storage.complete != null }
            Storage.complete!!.run()
            await { !app.privacyMode.isTransitioning }
        } finally {
            if (!controller.get().isDestroyed) controller.pause().stop().destroy()
            Storage.complete = null
            app.downloadHandler.closeAndAwait()
        }
    }

    @Test
    @Config(shadows = [BrowserSessionStateTest.NoProfiles::class])
    fun legacySharedStorageRevokesOnlyThePrivateOriginSynchronously() {
        val app = RuntimeEnvironment.getApplication() as App
        val state = BrowserSessionState(app)
        val origin = "https://example.com"
        val subdomain = "https://a.example.com"
        try {
            app.normalCertificateWarnings.remember(origin)
            app.privateCertificateWarnings.remember(origin)
            app.privateCertificateWarnings.remember(subdomain)
            state.clearSiteData(DataProfile.NORMAL, origin, DataProfile.PRIVATE)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(origin to true, state.siteDataResult)
            assertTrue(app.normalCertificateWarnings.contains(origin))
            assertFalse(app.privateCertificateWarnings.contains(origin))
            assertTrue(app.privateCertificateWarnings.contains(subdomain))
        } finally { app.downloadHandler.closeAndAwait() }
    }

    @Test fun closingWindowDuringWebsiteCleanupStillClearsHistory() =
        cleanupAfterRecreation(timeout = false, finish = true)

    @Test fun acceptedCleanupAndSitePanelSurviveActivityRecreation() = cleanupAfterRecreation(false)

    @Test fun websiteCleanupTimeoutStillClearsHistoryAndReportsFailureAfterRecreation() = cleanupAfterRecreation(true)
}
