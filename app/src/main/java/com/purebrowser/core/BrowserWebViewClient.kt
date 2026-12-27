package com.purebrowser.core

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.http.SslError
import android.util.Log
import android.webkit.HttpAuthHandler
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.SafeBrowsingResponse
import com.purebrowser.tabs.MediaNavigation

/** Some providers omit the header map entirely on native navigation callbacks. */
internal fun WebResourceRequest.observedReferer(): String? =
    requestHeaders?.entries?.firstOrNull { it.key.equals("Referer", true) }?.value

/**
 * Immutable ownership snapshot published on the main thread for Chromium's interception
 * thread: the WebView that owns the selected page and the document context of its requests.
 */
class RequestDocument internal constructor(val view: WebView, internal val document: WorkerDocument)

/**
 * Single main-thread-published ownership record for Chromium worker callbacks. Workers
 * read one volatile snapshot instead of touching WebView/Compose page state concurrently;
 * changes made on the main thread are published here right after the state changes.
 */
internal class RequestOwnership {
    @Volatile private var snapshot: RequestDocument? = null

    fun clear() { snapshot = null }

    fun publish(view: WebView?, ownerTabId: String?, selectedTabId: String?, document: WorkerDocument) {
        snapshot = if (view != null && ownerTabId != null && ownerTabId == selectedTabId) {
            RequestDocument(view, document)
        } else null
    }

    fun documentFor(view: WebView): RequestDocument? = snapshot?.takeIf { it.view === view }

    /** True while [view] is the published owner of the selected page. */
    fun owns(view: WebView): Boolean = snapshot?.view === view

    /** Redirects hand the response body to a new URL, but keep the same media load. */
    fun isCurrentMediaLoad(view: WebView, navigation: MediaNavigation): Boolean =
        documentFor(view)?.document?.mediaNavigation?.loadId === navigation.loadId && !navigation.loadId.cancelled

    /** True when [view] still owns the selected page for the same document as [document]. */
    fun isCurrent(view: WebView, document: WorkerDocument): Boolean =
        snapshot?.let {
            it.view === view && it.document.url == document.url &&
                it.document.mediaNavigation?.loadId === document.mediaNavigation?.loadId
        } == true
}

/**
 * Navigation, errors, and the render-process lifecycle.
 *
 * Everything requiring UI (dialogs, prompts) is delegated upward through [Listener]
 * rather than handled here. Each instance belongs to its Activity; a background tab that is still loading
 * uses PopupWebViewClient and its own document state.
 */
@SuppressLint("MissingOnRenderProcessGone")
internal class BrowserWebViewClient(
    private val listener: Listener,
) : WebViewClient() {

    interface Listener {
        /** Returns false for a pooled instance that has already been detached. Main thread only. */
        fun isCurrentWebView(view: WebView): Boolean = true

        fun onPageStarted(url: String)
        fun onMainFrameNavigation(request: WebResourceRequest): Boolean = false
        fun onPageFinished(url: String, canGoBack: Boolean, canGoForward: Boolean)

        /** The new document has painted; anything the previous document showed may be dropped. */
        fun onPageCommitVisible(url: String) {}
        fun onHistoryUpdated(url: String, canGoBack: Boolean, canGoForward: Boolean) {}
        fun onPageError(url: String, code: Int, description: String, isPost: Boolean = false)

        /** A response with an error status (for developer tools), for that exact WebView. */
        fun onNetworkHttpError(
            view: WebView,
            request: WebResourceRequest,
            statusCode: Int,
            reasonPhrase: String?,
            responseHeaders: Map<String, String>?,
        ) {}

        /** A resource-level transport failure (for developer tools), for that exact WebView. */
        fun onNetworkResourceError(
            view: WebView,
            request: WebResourceRequest,
            code: Int,
            description: String,
        ) {}

        /** Navigation the WebView cannot perform; caller opens it elsewhere. */
        fun onExternalUrl(url: String): Boolean
        fun onExternalNavigation(url: String, hasGesture: Boolean, isMainFrame: Boolean): Boolean =
            if (hasGesture) onExternalUrl(url) else true
        fun onUserScriptUrl(url: String): Boolean = false

        /**
         * Certificate problem. Implementations MUST NOT call proceed() without asking
         * the user; doing so accepts any MITM and is a real attack surface.
         */
        fun onSslError(handler: SslErrorHandler, error: SslError, url: String?)

        fun onHttpAuthRequest(handler: HttpAuthHandler, host: String, realm: String)

        /** Safe Browsing hit. The host must answer the callback exactly once. */
        fun onSafeBrowsingHit(
            view: WebView,
            request: WebResourceRequest,
            threatType: Int,
            callback: SafeBrowsingResponse,
        )

        /**
         * The renderer died. The WebView instance is unusable; the host must detach and
         * destroy it, then rebuild the tab.
         */
        fun onRenderProcessGone(webView: WebView, crashed: Boolean)

        /** Filter interception; null leaves the request to WebView. Runs on a worker thread. */
        fun onInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? = null
        /**
         * Filter interception with the context snapshot returned by [requestDocument].
         * Runs on Chromium's worker thread; implementations must only use [snapshot].
         */
        fun onInterceptRequest(view: WebView, request: WebResourceRequest, snapshot: RequestDocument): WebResourceResponse? =
            onInterceptRequest(view, request)

        /**
         * Ownership and document context for [view]'s resource requests, called on
         * Chromium's worker thread. Implementations read one immutable [RequestDocument]
         * published on the main thread and must not touch Compose/UI state here. Null
         * blocks the request because this view no longer owns the selected page. The default
         * keeps the legacy UI-state check for listeners that publish no snapshot.
         */
        fun requestDocument(view: WebView): RequestDocument? =
            if (isCurrentWebView(view)) RequestDocument(view, WorkerDocument()) else null
    }

    override fun shouldOverrideUrlLoading(
        view: WebView,
        request: WebResourceRequest,
    ): Boolean {
        if (!listener.isCurrentWebView(view)) return true
        val url = request.url.toString()
        if (request.isForMainFrame && request.hasGesture() && listener.onUserScriptUrl(url)) return true

        // Let the WebView handle anything it can render itself.
        if (UrlUtils.isInternalScheme(url)) {
            return request.isForMainFrame && listener.onMainFrameNavigation(request)
        }

        // Everything else is a handoff to another app. request.hasGesture() is the
        // signal that distinguishes a user tap from a page trying to launch an app on
        // its own; without it, an ad iframe can pull the user out of the browser.
        if (!request.hasGesture() && !request.isForMainFrame) {
            Log.i(TAG, "ignoring gestureless subframe scheme handoff")
            return true
        }

        return listener.onExternalNavigation(url, request.hasGesture(), request.isForMainFrame)
    }

    override fun shouldInterceptRequest(
        view: WebView,
        request: WebResourceRequest,
    ): WebResourceResponse? {
        // Called on a background thread, once per subresource. Ownership and document
        // context come from one published snapshot; never read UI state from here.
        val snapshot = listener.requestDocument(view)?.takeIf { it.view === view } ?: return WebResourceResponse(
            "text/plain", "UTF-8", 403, "Detached", emptyMap(),
            java.io.ByteArrayInputStream(ByteArray(0)),
        )
        // Anything expensive here is multiplied by 50-200 per page load and blocks that
        // request until it returns.
        return listener.onInterceptRequest(view, request, snapshot)
    }

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
        // A queued callback can arrive after loadUrl has already moved this same view on.
        // In particular, cold-start about:blank must not replace a local document's context
        // while Chromium is requesting its resources.
        if (!listener.isCurrentWebView(view) || url != view.url) return
        listener.onPageStarted(url)
    }

    override fun onPageFinished(view: WebView, url: String) {
        if (!listener.isCurrentWebView(view)) return
        listener.onPageFinished(url, view.canGoBack(), view.canGoForward())
    }

    override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
        if (!listener.isCurrentWebView(view) || url.isNullOrBlank() || url != view.url) return
        listener.onHistoryUpdated(url, view.canGoBack(), view.canGoForward())
    }

    override fun onPageCommitVisible(view: WebView, url: String?) {
        if (!listener.isCurrentWebView(view) || url.isNullOrBlank()) return
        listener.onPageCommitVisible(url)
    }

    override fun onReceivedError(
        view: WebView,
        request: WebResourceRequest,
        error: WebResourceError,
    ) {
        handleResourceError(view, request, error.errorCode, error.description?.toString().orEmpty())
    }

    internal fun handleResourceError(
        view: WebView,
        request: WebResourceRequest,
        errorCode: Int,
        description: String,
    ) {
        if (!listener.isCurrentWebView(view)) return
        listener.onNetworkResourceError(
            view,
            request,
            errorCode,
            description,
        )
        // Subresource failures are normal and constant (blocked ads, dead trackers).
        // Only a main-frame failure is worth telling the user about.
        if (!request.isForMainFrame) return
        listener.onPageError(
            request.url.toString(),
            errorCode,
            description,
            isPost = request.method.equals("POST", ignoreCase = true),
        )
    }

    override fun onReceivedHttpError(
        view: WebView,
        request: WebResourceRequest,
        errorResponse: WebResourceResponse,
    ) {
        if (!listener.isCurrentWebView(view)) return
        listener.onNetworkHttpError(
            view,
            request,
            errorResponse.statusCode,
            errorResponse.reasonPhrase,
            errorResponse.responseHeaders,
        )
    }

    override fun onReceivedSslError(
        view: WebView,
        handler: SslErrorHandler,
        error: SslError,
    ) {
        if (!listener.isCurrentWebView(view)) {
            runCatching { handler.cancel() }
            return
        }
        // Default WebView behaviour is cancel(). We delegate so the user can decide,
        // but the decision is never made here.
        listener.onSslError(handler, error, error.url)
    }

    override fun onReceivedHttpAuthRequest(
        view: WebView,
        handler: HttpAuthHandler,
        host: String,
        realm: String,
    ) {
        if (!listener.isCurrentWebView(view)) {
            runCatching { handler.cancel() }
            return
        }
        listener.onHttpAuthRequest(handler, host, realm)
    }

    override fun onSafeBrowsingHit(
        view: WebView,
        request: WebResourceRequest,
        threatType: Int,
        callback: SafeBrowsingResponse,
    ) {
        if (!listener.isCurrentWebView(view)) {
            runCatching { callback.backToSafety(true) }
            return
        }
        listener.onSafeBrowsingHit(view, request, threatType, callback)
    }

    override fun onRenderProcessGone(
        view: WebView,
        detail: RenderProcessGoneDetail,
    ): Boolean {
        // Returning true means "handled, do not kill the app". Without this override the
        // default is to terminate the whole process, which is the single largest crash
        // source in a WebView browser on Android 8+.
        Log.w(TAG, "render process gone, crashed=${detail.didCrash()}")
        listener.onRenderProcessGone(view, detail.didCrash())
        return true
    }

    private companion object {
        const val TAG = "BrowserWVClient"
    }
}
