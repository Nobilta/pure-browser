package com.purebrowser.ui.shell

import android.content.Context
import android.net.http.SslCertificate
import android.net.http.SslError
import android.webkit.WebView
import com.purebrowser.App
import com.purebrowser.MainActivity
import com.purebrowser.core.BrowserPageHost
import com.purebrowser.core.webRequest
import com.purebrowser.download.closeAndAwait
import com.purebrowser.tabs.BrowserSessionStateTest
import com.purebrowser.tabs.TabManager
import com.purebrowser.tabs.resetApplicationFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
class SiteInformationSnapshotTest {
    @org.junit.Before @org.junit.After
    fun useCurrentApplication() = resetApplicationFactory()

    private class CertificateView(context: Context) : WebView(context) {
        var documentUrl: String? = null
        var documentCertificate: SslCertificate? = null
        var clearMatchesCount = 0
        var resumed: (() -> Unit)? = null
        override fun onResume() { super.onResume(); resumed?.invoke() }
        override fun getUrl(): String? = documentUrl
        override fun getCertificate(): SslCertificate? = documentCertificate
        override fun clearMatches() { clearMatchesCount++ }
    }

    private fun certificate(name: String) = SslCertificate(
        "CN=$name", "CN=Test CA", Date(System.currentTimeMillis() - 60_000),
        Date(System.currentTimeMillis() + 60_000),
    )

    private fun snapshot(activity: MainActivity): SiteInformationSnapshot? {
        val state = MainActivity::class.java.getDeclaredField("siteInformation\$delegate")
            .apply { isAccessible = true }.get(activity) as androidx.compose.runtime.MutableState<SiteInformationSnapshot?>
        return state.value
    }

    private fun show(activity: MainActivity) {
        MainActivity::class.java.getDeclaredMethod("showSiteInformation").apply { isAccessible = true }
            .invoke(activity)
    }

    private fun setCurrentCertificateError(activity: MainActivity, value: Boolean) {
        val state = MainActivity::class.java.getDeclaredField("currentCertificateError\$delegate")
            .apply { isAccessible = true }.get(activity) as androidx.compose.runtime.MutableState<Boolean>
        state.value = value
    }

    @Test fun delayedNavigationNeverMixesTwoCertificatesAndTabChangesClearTheSnapshot() {
        val app = RuntimeEnvironment.getApplication() as App
        FirstUsePreferences(app).markSeen("welcome_seen")
        app.getSharedPreferences("browser_preferences", 0).edit().putBoolean("auto_check_updates", false).apply()
        // Only the navigation callbacks are under test. Avoid starting Compose frame animations.
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val activity = controller.get()
        val first = "https://first.example/document"
        val second = "https://second.example/slow"
        val previousPreview = android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            val pages = MainActivity::class.java.getDeclaredField("pages")
                .apply { isAccessible = true }.get(activity) as BrowserPageHost
            val tabs = MainActivity::class.java.getDeclaredField("tabManager")
                .apply { isAccessible = true }.get(activity) as TabManager
            val main = shadowOf(android.os.Looper.getMainLooper())
            val deadline = System.nanoTime() + 5_000_000_000L
            while (tabs.currentTab == null && System.nanoTime() < deadline) {
                main.idle()
                Thread.sleep(10)
            }
            assertTrue("initial tab restored", tabs.currentTab != null)
            val state = MainActivity::class.java.getDeclaredField("state")
                .apply { isAccessible = true }.get(activity) as BrowserState
            val view = CertificateView(activity)
            pages.setForeground(view, tabs.currentTab!!.id)
            view.documentUrl = first
            view.documentCertificate = certificate("first.example")
            app.certificateWarnings.remember(first, listOf(SslError.SSL_EXPIRED))
            activity.onPageStarted(activity.webView, first)
            state.onPageFinished(first, false, false)
            val currentTab = tabs.currentTab!!
            currentTab.url = first
            val restoreBundle = android.os.Bundle()
            currentTab.savedState = restoreBundle
            currentTab.thumbnail = previousPreview

            show(activity)
            val opened = snapshot(activity)!!
            assertEquals(first, opened.url)
            assertEquals("first.example", opened.certificate?.subjectCommonName)
            assertEquals(listOf(SslError.SSL_EXPIRED), opened.certificateErrors)
            assertTrue(opened.certificateError)

            app.certificateWarnings.remember(first, listOf(SslError.SSL_UNTRUSTED))
            assertEquals(first, snapshot(activity)!!.url)
            assertEquals("first.example", snapshot(activity)!!.certificate?.subjectCommonName)
            assertEquals(listOf(SslError.SSL_EXPIRED), snapshot(activity)!!.certificateErrors)

            // A download/204 never starts a new document. Reopening site information must
            // continue to show the live page and its certificate until a new page starts.
            state.onTitleChanged("Original document")
            val worker = activity.requestDocument(view)
            assertEquals(first, worker?.document?.url)
            activity.onMainFrameNavigation(activity.webView, webRequest(second, mainFrame = true))
            assertNull(snapshot(activity))
            assertEquals(first, state.currentUrl)
            assertEquals("Original document", state.pageTitle)
            assertFalse(state.hasOngoingNavigation)
            assertNull(state.pendingPreviousDocumentUrl)
            assertSame(worker, activity.requestDocument(view))
            assertSame(restoreBundle, currentTab.savedState)
            assertSame(previousPreview, currentTab.thumbnail)
            app.certificateWarnings.clear()
            show(activity)
            assertEquals(first, snapshot(activity)!!.url)
            assertEquals("first.example", snapshot(activity)!!.certificate?.subjectCommonName)

            // An explicit address-bar navigation does publish its intended destination.
            state.onNavigationRequested(second)
            setCurrentCertificateError(activity, true)
            show(activity)
            assertNull(snapshot(activity)!!.certificate)
            assertFalse(snapshot(activity)!!.certificateError)

            activity.onPageStarted(activity.webView, second)
            assertNull(snapshot(activity))
            assertNull("new document drops the old restore bundle", currentTab.savedState)
            assertNull("new document drops the old preview", currentTab.thumbnail)
            assertEquals(second, currentTab.url)
            assertNull(pages.readyTabId)
            view.documentUrl = second
            view.documentCertificate = certificate("first.example")
            show(activity)
            assertEquals(second, snapshot(activity)!!.url)
            assertNull("a loading destination cannot inherit the old certificate",
                snapshot(activity)!!.certificate)

            view.documentCertificate = certificate("second.example")
            state.onPageFinished(second, false, false)
            show(activity)
            assertEquals(second, snapshot(activity)!!.url)
            assertEquals("second.example", snapshot(activity)!!.certificate?.subjectCommonName)

            state.showFindBar()
            state.onFindQueryChange("needle")
            state.onFindResultUpdate(1, 1)
            pages.readyTabId = currentTab.id
            val clearMatchesBeforeSwitch = view.clearMatchesCount
            tabs.createTab("https://selected.example/")
            MainActivity::class.java.getDeclaredMethod("loadCurrentTab").apply { isAccessible = true }
                .invoke(activity)
            assertNull(snapshot(activity))
            assertEquals("the departing WebView is cleared before it is parked",
                clearMatchesBeforeSwitch + 1, view.clearMatchesCount)
            assertSame(view, pages.parked.peek(currentTab.id)?.view)
            assertFalse(state.isFindBarVisible)
            assertEquals("", state.findQuery)
            val outgoing = pages.current!!
            assertEquals("https://selected.example/", activity.requestDocument(outgoing)?.document?.url)
            var resumedUrl: String? = null
            view.resumed = { resumedUrl = activity.requestDocument(view)?.document?.url }
            tabs.switchToIndex(tabs.tabs.indexOf(currentTab))
            MainActivity::class.java.getDeclaredMethod("loadCurrentTab").apply { isAccessible = true }
                .invoke(activity)
            assertEquals("The target view must never resume with the outgoing document", second, resumedUrl)
            assertNull(activity.requestDocument(outgoing))
        } finally {
            app.certificateWarnings.clear()
            controller.pause().stop().destroy()
            app.downloadHandler.closeAndAwait()
            if (!previousPreview.isRecycled) previousPreview.recycle()
        }
    }
}
