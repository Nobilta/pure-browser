package com.purebrowser.text

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class PageArchiveActivityTest {

    private fun findWebView(root: View): WebView? {
        if (root is WebView) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findWebView(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    @Test fun validContentUriConfiguresReadOnlyIsolatedArchiveWebView() {
        checkArchive("content")
        checkArchive("CONTENT")
    }

    private fun checkArchive(scheme: String) {
        val archiveUri = Uri.parse("content://com.example.docs/saved.mht")
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("$scheme://com.example.docs/saved.mht"))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val controller = Robolectric.buildActivity(PageArchiveActivity::class.java, intent).setup()
        try {
            val webView = findWebView(controller.get().window.decorView)
            assertNotNull("PageArchiveActivity must render WebView for valid archive URI", webView)
            val settings = webView!!.settings
            assertFalse("Archive WebView must disable JavaScript", settings.javaScriptEnabled)
            assertFalse("Archive WebView must disable file access", settings.allowFileAccess)
            assertTrue("Archive WebView must allow content access for the archive", settings.allowContentAccess)
            assertTrue("Archive WebView must block network loads", settings.blockNetworkLoads)
            assertFalse("Archive WebView must disable DOM storage", settings.domStorageEnabled)

            val client = webView.webViewClient
            val mainReq = fakeRequest(archiveUri, mainFrame = true)
            assertNull("Main-frame archive request must be allowed", client.shouldInterceptRequest(webView, mainReq))
            val subReq = fakeRequest(Uri.parse("https://tracker.example/pixel.png"), mainFrame = false)
            assertNotNull("Non-archive subresource request must be blocked", client.shouldInterceptRequest(webView, subReq))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun missingOrUnpermittedUriDoesNotCreateArchiveWebView() {
        val controller = Robolectric.buildActivity(PageArchiveActivity::class.java, Intent(Intent.ACTION_VIEW)).setup()
        try {
            assertNull(findWebView(controller.get().window.decorView))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun fakeRequest(uri: Uri, mainFrame: Boolean): WebResourceRequest = object : WebResourceRequest {
        override fun getUrl(): Uri = uri
        override fun isForMainFrame(): Boolean = mainFrame
        override fun isRedirect(): Boolean = false
        override fun hasGesture(): Boolean = false
        override fun getMethod(): String = "GET"
        override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
    }
}
