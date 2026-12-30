package com.purebrowser.core

import android.annotation.SuppressLint
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream

/** Parked or detached pages keep their DOM until teardown but cannot navigate, launch apps, or start more requests. */
@SuppressLint("MissingOnRenderProcessGone")
class ParkedWebViewClient(private val gone: (WebView, Boolean) -> Unit = { _, _ -> }) : WebViewClient() {
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) =
        WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        gone(view, detail.didCrash())
        return true
    }

    companion object {
        val Detached = ParkedWebViewClient()
    }
}
