package com.purebrowser.reader

import android.annotation.SuppressLint
import androidx.core.net.toUri
import androidx.core.text.htmlEncode
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.purebrowser.core.UrlUtils

/** One article view, retained while its speech/settings window is open; never persisted. */
internal class ReaderSession(
    val source: WebView,
    val tabId: String,
    val document: ReaderDocument,
    configurePrivacy: (WebView) -> Unit,
    onRequest: (WebResourceRequest) -> WebResourceResponse?,
    onSelection: (WebView, android.view.ActionMode) -> Unit,
    onLink: (String) -> Unit,
    onFailure: () -> Unit,
) {
    val url: String = source.url.orEmpty()
    val view: WebView = com.purebrowser.core.BrowserWebView(source.context).also {
        it.onSelection = onSelection
    }
    var ready by mutableStateOf(false)
        private set
    private var closed = false

    // Client below overrides onRenderProcessGone and returns true; webkit lint constructor check reports anyway.
    @SuppressLint("SetJavaScriptEnabled", "MissingOnRenderProcessGone")
    fun load(style: ReaderStyle, dark: Boolean) {
        val script = listOf("reader-text.js", "reader.js").joinToString("\n") { asset ->
            com.purebrowser.core.BundledScripts.read(view.context, asset)
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(web: WebView, request: WebResourceRequest): WebResourceResponse? =
                intercept(request)
            override fun onPageFinished(web: WebView, url: String) {
                if (closed || ready) return
                web.evaluateJavascript("window.__pureReaderStyle = ${ReaderMode.styleJson(style, dark)};\n$script") {
                    if (closed) return@evaluateJavascript
                    ready = it == "true"
                    web.visibility = android.view.View.VISIBLE
                    if (!ready) failure()
                }
            }
            override fun shouldOverrideUrlLoading(web: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame || !request.hasGesture()) return true
                val target = request.url
                if (target.fragment != null && target.buildUpon().fragment(null).build() ==
                    this@ReaderSession.url.toUri().buildUpon().fragment(null).build()) return false
                if (UrlUtils.isHttpUrl(target.toString())) openLink(target.toString())
                return true
            }
            override fun onRenderProcessGone(web: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (!closed) failure()
                return true
            }
        }
        view.settings.apply {
            javaScriptEnabled = true // Only app-evaluated presentation code; document scripts are blocked by CSP.
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            userAgentString = source.settings.userAgentString
            loadsImagesAutomatically = source.settings.loadsImagesAutomatically
            blockNetworkImage = source.settings.blockNetworkImage
            mixedContentMode = source.settings.mixedContentMode
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        com.purebrowser.core.WebViewConfig.cookiesFor(view).let { cookies ->
            cookies.setAcceptThirdPartyCookies(view, cookies.acceptThirdPartyCookies(source))
        }
        (view.context.applicationContext as com.purebrowser.App).secureDns.attach(view)
        view.visibility = android.view.View.INVISIBLE
        view.loadDataWithBaseURL(url, readerHtml(document), "text/html", "UTF-8", null)
    }

    private val openLink = onLink
    private val intercept = onRequest
    private val failure = onFailure
    init {
        try { configurePrivacy(view) } catch (error: RuntimeException) { view.destroy(); throw error }
    }

    fun close() {
        closed = true
        runCatching { (view.context.applicationContext as? com.purebrowser.App)?.secureDns?.detach(view) }
        (view.parent as? ViewGroup)?.removeView(view)
        view.stopLoading()
        view.destroy()
    }
}

internal fun readerHtml(document: ReaderDocument): String {
    fun escape(value: String) = value.htmlEncode()
    val meta = listOf(document.byline, document.siteName).filter { it.isNotBlank() }.joinToString(" · ")
    return """<!doctype html><html lang="${escape(document.language)}"><head>
        <meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
        <meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src https: http: data: blob:; style-src 'unsafe-inline'; form-action 'none'; base-uri 'none'">
        <title>${escape(document.title)}</title><style id="reader-style"></style></head><body>
        <main id="__pure_reader"><h1>${escape(document.title)}</h1>
        ${if (meta.isEmpty()) "" else "<p class=\"reader-meta\">${escape(meta)}</p>"}
        <div class="reader-body">${document.content}</div></main></body></html>""".trimIndent()
}
