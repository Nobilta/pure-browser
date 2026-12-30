package com.purebrowser.core

import android.app.Application
import android.webkit.WebView
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 34], application = Application::class)
class BrowserWebViewClientTest {
    @Test fun lateCallbacksCannotReplaceTheNewDocumentContext() {
        val callbacks = mutableListOf<Pair<String, String>>()
        var current = true
        val listener = Proxy.newProxyInstance(
            BrowserWebViewClient.Listener::class.java.classLoader,
            arrayOf(BrowserWebViewClient.Listener::class.java),
        ) { _, method, args ->
            when (method.name) {
                "isCurrentWebView" -> current
                "onPageStarted" -> {
                    callbacks += method.name to args!![1] as String
                    null
                }
                "onHistoryUpdated" -> {
                    callbacks += method.name to args!![0] as String
                    null
                }
                else -> null
            }
        } as BrowserWebViewClient.Listener
        val client = BrowserWebViewClient(listener)
        val view = WebView(RuntimeEnvironment.getApplication())
        try {
            val local = "https://document.local.pure-browser.invalid/index.html"
            view.loadUrl("about:blank")
            view.loadUrl(local)
            client.onPageStarted(view, "about:blank", null)
            client.doUpdateVisitedHistory(view, "about:blank", false)
            assertTrue(callbacks.isEmpty())

            for (url in listOf(local, "https://redirect.example/final", "about:blank")) {
                view.loadUrl(url)
                client.onPageStarted(view, url, null)
                client.doUpdateVisitedHistory(view, url, false)
                assertEquals(listOf("onPageStarted" to url, "onHistoryUpdated" to url), callbacks)
                callbacks.clear()
            }
            current = false
            client.onPageStarted(view, "about:blank", null)
            client.doUpdateVisitedHistory(view, "about:blank", false)
            assertTrue(callbacks.isEmpty())
        } finally { view.destroy() }
    }

    internal class TestListener : BrowserWebViewClient.Listener {
        var current = true
        var documentReads = 0
        var target: WebView? = null
        var shared: WorkerDocument? = null
        var interceptedView: WebView? = null
        var seenDocument: WorkerDocument? = null
        override fun isCurrentWebView(view: WebView) = current
        override fun requestDocument(view: WebView): RequestDocument? {
            documentReads++
            val currentTarget = target
            return if (current && view === currentTarget) RequestDocument(currentTarget, shared!!) else null
        }
        override fun onPageStarted(view: WebView, url: String) {}
        override fun onPageFinished(view: WebView, url: String, canGoBack: Boolean, canGoForward: Boolean) {}
        override fun onPageError(view: WebView, url: String, code: Int, description: String, isPost: Boolean) {}
        override fun onExternalUrl(url: String) = false
        override fun onSslError(handler: android.webkit.SslErrorHandler, error: android.net.http.SslError, url: String?) {}
        override fun onHttpAuthRequest(handler: android.webkit.HttpAuthHandler, host: String, realm: String) {}
        override fun onSafeBrowsingHit(view: WebView, request: android.webkit.WebResourceRequest, threatType: Int, callback: android.webkit.SafeBrowsingResponse) {}
        override fun onRenderProcessGone(webView: WebView, crashed: Boolean) {}
        override fun onInterceptRequest(view: WebView, request: android.webkit.WebResourceRequest): android.webkit.WebResourceResponse? {
            interceptedView = view
            return null
        }
        override fun onInterceptRequest(view: WebView, request: android.webkit.WebResourceRequest, snapshot: RequestDocument): android.webkit.WebResourceResponse? {
            interceptedView = view
            seenDocument = snapshot.document
            return super.onInterceptRequest(view, request, snapshot)
        }
    }

    @Test fun interceptionReadsThePublishedSnapshotInsteadOfUiState() {
        val listener = TestListener()
        val shared = WorkerDocument("https://document.example/", filtering = false)
        val client = BrowserWebViewClient(listener)
        val target = WebView(RuntimeEnvironment.getApplication())
        val other = WebView(RuntimeEnvironment.getApplication())
        listener.target = target
        listener.shared = shared
        try {
            assertNull(client.shouldInterceptRequest(target, request("https://document.example/a", false)))
            assertEquals(1, listener.documentReads)
            assertSame(shared, listener.seenDocument)
            assertSame(target, listener.interceptedView)
            assertEquals(403, client.shouldInterceptRequest(other, request("https://document.example/b", false))!!.statusCode)
            listener.current = false
            assertEquals(403, client.shouldInterceptRequest(target, request("https://document.example/c", false))!!.statusCode)
        } finally { target.destroy(); other.destroy() }
    }

    @Test fun legacyListenerWithoutSnapshotKeepsTheCurrentViewCheck() {
        var current = true
        var intercepted = 0
        val listener = object : BrowserWebViewClient.Listener {
            override fun isCurrentWebView(view: WebView) = current
            override fun onPageStarted(view: WebView, url: String) {}
            override fun onPageFinished(view: WebView, url: String, canGoBack: Boolean, canGoForward: Boolean) {}
            override fun onPageError(view: WebView, url: String, code: Int, description: String, isPost: Boolean) {}
            override fun onExternalUrl(url: String) = false
            override fun onSslError(handler: android.webkit.SslErrorHandler, error: android.net.http.SslError, url: String?) {}
            override fun onHttpAuthRequest(handler: android.webkit.HttpAuthHandler, host: String, realm: String) {}
            override fun onSafeBrowsingHit(view: WebView, request: android.webkit.WebResourceRequest, threatType: Int, callback: android.webkit.SafeBrowsingResponse) {}
            override fun onRenderProcessGone(webView: WebView, crashed: Boolean) {}
            override fun onInterceptRequest(view: WebView, request: android.webkit.WebResourceRequest): android.webkit.WebResourceResponse? {
                intercepted++
                return null
            }
        }
        val client = BrowserWebViewClient(listener)
        val view = WebView(RuntimeEnvironment.getApplication())
        try {
            assertNull(client.shouldInterceptRequest(view, request("https://document.example/a", false)))
            current = false
            assertEquals(403, client.shouldInterceptRequest(view, request("https://document.example/b", false))!!.statusCode)
            assertEquals(1, intercepted)
        } finally { view.destroy() }
    }

    @Test fun mainFrameErrorForwardsPostMethodFlag() {
        val seen = mutableListOf<Pair<String, Boolean>>()
        val listener = object : BrowserWebViewClient.Listener {
            override fun isCurrentWebView(view: WebView) = true
            override fun onPageStarted(view: WebView, url: String) {}
            override fun onPageFinished(view: WebView, url: String, canGoBack: Boolean, canGoForward: Boolean) {}
            override fun onPageError(view: WebView, url: String, code: Int, description: String, isPost: Boolean) {
                seen += url to isPost
            }
            override fun onExternalUrl(url: String) = false
            override fun onSslError(handler: android.webkit.SslErrorHandler, error: android.net.http.SslError, url: String?) {}
            override fun onHttpAuthRequest(handler: android.webkit.HttpAuthHandler, host: String, realm: String) {}
            override fun onSafeBrowsingHit(view: WebView, request: android.webkit.WebResourceRequest, threatType: Int, callback: android.webkit.SafeBrowsingResponse) {}
            override fun onRenderProcessGone(webView: WebView, crashed: Boolean) {}
            override fun onInterceptRequest(view: WebView, request: android.webkit.WebResourceRequest): android.webkit.WebResourceResponse? = null
        }
        val client = BrowserWebViewClient(listener)
        val view = WebView(RuntimeEnvironment.getApplication())
        try {
            client.handleResourceError(
                view,
                request("https://submit.invalid/post", true, "POST"),
                android.webkit.WebViewClient.ERROR_CONNECT,
                "net::ERR_CONNECTION_REFUSED",
            )
            client.handleResourceError(
                view,
                request("https://get.invalid/page", true, "GET"),
                android.webkit.WebViewClient.ERROR_CONNECT,
                "net::ERR_CONNECTION_REFUSED",
            )
            assertEquals(
                listOf("https://submit.invalid/post" to true, "https://get.invalid/page" to false),
                seen,
            )
        } finally { view.destroy() }
    }

    private fun request(url: String, mainFrame: Boolean, method: String = "GET"): android.webkit.WebResourceRequest =
        object : android.webkit.WebResourceRequest {
            override fun getUrl() = android.net.Uri.parse(url)
            override fun isForMainFrame() = mainFrame
            override fun isRedirect() = false
            override fun hasGesture() = false
            override fun getMethod() = method
            override fun getRequestHeaders() = emptyMap<String, String>()
        }
}
