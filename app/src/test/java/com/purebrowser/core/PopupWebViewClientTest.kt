package com.purebrowser.core

import android.app.Application
import com.purebrowser.core.webRequest
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PopupWebViewClientTest {
    private val foreground = BrowserWebViewClientTest.TestListener()
    private fun client(page: Page) = PopupWebViewClient(page, BrowserWebViewClient(foreground))

    private class Page : PopupWebViewClient.Listener {
        var alive = true
        var url = "https://origin.example/login"
        var documentSeenByFilter = ""
        var loading = false
        override fun isAlive() = alive
        override fun onStarted(url: String) { this.url = url; loading = true }
        override fun onFinished(url: String) { loading = false }
        override fun onHistory(url: String) { this.url = url }
        override fun onError(url: String, code: Int, description: String) { loading = false }
        override fun onIntercept(request: WebResourceRequest): WebResourceResponse? {
            documentSeenByFilter = url
            return null
        }
        override fun onGone(view: WebView, crashed: Boolean) { alive = false }
    }

    @Test fun callbackNavigationAndFetchUseTheOpenerDocumentWithoutBlankResponses() {
        val page = Page()
        val client = client(page)
        val view = WebView(RuntimeEnvironment.getApplication())
        try {
            val callback = "https://origin.example/callback"
            assertFalse(client.shouldOverrideUrlLoading(view, request(callback, true)))
            assertEquals("An allowed request may still turn into a download", "https://origin.example/login", page.url)
            assertFalse(page.loading)
            view.loadUrl(callback)
            client.onPageStarted(view, callback, null)
            assertTrue(page.loading)
            assertNull(client.shouldInterceptRequest(view, request("https://origin.example/session", false)))
            assertEquals(callback, page.documentSeenByFilter)
            client.onPageFinished(view, callback)
            assertFalse(page.loading)
            assertTrue(client.shouldOverrideUrlLoading(view, request("intent://launch/#Intent;end", true)))
            assertEquals(callback, page.url)
        } finally { view.destroy() }
    }

    @Test fun lateCallbacksCannotReplaceTheLivePopupDocument() {
        val page = Page()
        val client = client(page)
        val view = WebView(RuntimeEnvironment.getApplication())
        try {
            val previous = "https://origin.example/login"
            val current = "https://callback.example/complete"
            view.loadUrl(previous)
            view.loadUrl(current)
            client.onPageStarted(view, current, null)
            client.onPageFinished(view, current)
            assertEquals(current, page.url)
            assertFalse(page.loading)

            client.onPageStarted(view, previous, null)
            client.doUpdateVisitedHistory(view, previous, false)
            assertEquals(current, page.url)
            assertFalse(page.loading)
            assertNull(client.shouldInterceptRequest(view, request("https://callback.example/session", false)))
            assertEquals(current, page.documentSeenByFilter)

            val historyUrl = "$current#account"
            view.loadUrl(historyUrl)
            client.doUpdateVisitedHistory(view, historyUrl, false)
            assertEquals(historyUrl, page.url)
        } finally { view.destroy() }
    }

    @Test fun closedSessionCannotChangeItsMetadataOrStartAnExternalApp() {
        val page = Page()
        val client = client(page)
        val view = WebView(RuntimeEnvironment.getApplication())
        try {
            view.loadUrl("https://other.example/")
            page.alive = false
            assertTrue(client.shouldOverrideUrlLoading(view, request("https://other.example/", true)))
            client.onPageStarted(view, "https://other.example/", null)
            assertEquals("https://origin.example/login", page.url)
            assertFalse(page.loading)
        } finally { view.destroy() }
    }

    @Test fun queuedRequestsUseThePromotedDocumentsInterceptorAndRejectDetachedViews() {
        val page = Page()
        val client = client(page)
        val view = WebView(RuntimeEnvironment.getApplication())
        try {
            view.loadUrl("https://origin.example/")
            page.alive = false
            foreground.target = view
            val promoted = WorkerDocument("https://current.example/", filtering = false)
            foreground.shared = promoted
            assertNull(client.shouldInterceptRequest(view, request("https://origin.example/session", false)))
            assertSame(promoted, foreground.seenDocument)
            assertSame(view, foreground.interceptedView)
            foreground.target = null
            val blocked = client.shouldInterceptRequest(view, request("https://origin.example/late", false))
            assertNotNull(blocked)
            assertEquals(403, blocked!!.statusCode)
            assertEquals(2, foreground.documentReads)
            assertEquals("", page.documentSeenByFilter)
        } finally { view.destroy() }
    }

    @Test fun backgroundErrorsSkipCancelledNavigationsAndKeepCertificateFailures() {
        assertNull(backgroundLoadError("https://example.test/", -1, ""))
        assertNull(backgroundLoadError("https://example.test/", android.webkit.WebViewClient.ERROR_UNKNOWN, ""))
        val network = backgroundLoadError("https://example.test/", android.webkit.WebViewClient.ERROR_HOST_LOOKUP, "net::ERR_NAME_NOT_RESOLVED")!!
        assertEquals("https://example.test/", network.failure.url)
        assertEquals("-2: net::ERR_NAME_NOT_RESOLVED", network.failure.details)
        assertEquals(com.purebrowser.core.PageFailureKind.NETWORK, network.failure.kind)
        assertFalse(network.certificateError)
        val ssl = backgroundLoadError("https://bad.test/", android.webkit.WebViewClient.ERROR_FAILED_SSL_HANDSHAKE, "TLS")!!
        assertEquals("-11: TLS", ssl.failure.details)
        assertTrue(ssl.certificateError)
        // Empty descriptions are cancellations regardless of code.
        assertNull(backgroundLoadError("https://bad.test/", android.webkit.WebViewClient.ERROR_FAILED_SSL_HANDSHAKE, ""))
    }

    private fun request(url: String, main: Boolean) = webRequest(url, mainFrame = main)
}
