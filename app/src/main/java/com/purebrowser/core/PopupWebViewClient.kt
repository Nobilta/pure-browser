package com.purebrowser.core

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.http.SslError
import android.webkit.*

/**
 * An ordinary tab completing a load in the background, or a live JavaScript popup. It can finish HTTP(S)
 * navigation and fetches, but cannot raise UI, launch apps or accept unsafe certificates.
 * Its listener owns only that page's state, never the selected tab's state.
 */
@SuppressLint("MissingOnRenderProcessGone") // onRenderProcessGone is implemented below and returns true; webkit lint flags the WebViewClient() constructor call.
internal class PopupWebViewClient(
    private val listener: Listener,
    private val foreground: BrowserWebViewClient,
) : WebViewClient() {
    interface Listener {
        fun isAlive(): Boolean
        fun onStarted(url: String)
        fun onFinished(url: String)
        fun onHistory(url: String)
        fun onError(url: String, code: Int, description: String)
        fun onIntercept(request: WebResourceRequest): WebResourceResponse?
        fun onGone(view: WebView, crashed: Boolean)
    }

    // A permitted request can still end in a download or a 204 without replacing the document.
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
        !listener.isAlive() || !UrlUtils.isInternalScheme(request.url.toString())

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? = when {
        listener.isAlive() -> listener.onIntercept(request)
        // Queued before promotion. The foreground client checks one worker-safe snapshot,
        // applies the new owner's interception policy, and rejects detached views.
        else -> foreground.shouldInterceptRequest(view, request)
    }

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
        if (listener.isAlive() && url == view.url) listener.onStarted(url)
    }

    override fun onPageFinished(view: WebView, url: String) {
        if (listener.isAlive()) listener.onFinished(url)
    }

    override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
        if (listener.isAlive() && !url.isNullOrBlank() && url == view.url) listener.onHistory(url)
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        if (listener.isAlive() && request.isForMainFrame) {
            listener.onError(request.url.toString(), error.errorCode, error.description?.toString().orEmpty())
        }
    }

    override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
        handler.cancel()
        if (listener.isAlive()) listener.onError(error.url, ERROR_FAILED_SSL_HANDSHAKE, "TLS")
    }

    override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String, realm: String) {
        handler.cancel()
    }

    override fun onSafeBrowsingHit(view: WebView, request: WebResourceRequest, threatType: Int, callback: SafeBrowsingResponse) {
        callback.backToSafety(true)
    }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        listener.onGone(view, detail.didCrash())
        return true
    }
}

/** Outcome of a background load error; null for a cancelled navigation. */
internal data class BackgroundLoadError(
    val failure: com.purebrowser.core.PageFailure,
    val certificateError: Boolean,
)

/**
 * Background loads use the foreground page rule: ERROR_UNKNOWN with an empty description
 * is a cancelled navigation, not a failure. Real errors keep their code and description,
 * and an SSL handshake failure also marks the page as having a certificate error.
 */
internal fun backgroundLoadError(url: String, code: Int, description: String): BackgroundLoadError? =
    if (description.isEmpty()) null
    else BackgroundLoadError(
        com.purebrowser.core.PageFailure(url, com.purebrowser.core.PageFailureKind.NETWORK, "$code: $description"),
        code == WebViewClient.ERROR_FAILED_SSL_HANDSHAKE,
    )
