package com.purebrowser.core

import android.net.Uri
import android.webkit.WebResourceRequest

internal fun webRequest(
    url: String,
    mainFrame: Boolean = false,
    headers: Map<String, String> = emptyMap(),
): WebResourceRequest = object : WebResourceRequest {
    override fun getUrl(): Uri = Uri.parse(url)
    override fun isForMainFrame() = mainFrame
    override fun isRedirect() = false
    override fun hasGesture() = false
    override fun getMethod() = "GET"
    override fun getRequestHeaders() = headers
}
