package com.purebrowser.text

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebResourceError
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.purebrowser.R
import com.purebrowser.data.BrowserPreferencesRepository
import com.purebrowser.ui.shell.BrowserSheetHeader
import com.purebrowser.ui.theme.PureBrowserTheme

/** Separate read-only renderer: an archive never runs scripts or loads missing network content. */
class PageArchiveActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val uri = intent.data?.normalizeScheme()?.takeIf { acceptsIncomingDocument(intent, it) }
        val theme = BrowserPreferencesRepository(this).load().theme
        setContent {
            PureBrowserTheme(themeMode = theme) {
                val lightBars = MaterialTheme.colorScheme.surface.luminance() > .5f
                SideEffect {
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = lightBars
                        isAppearanceLightNavigationBars = lightBars
                    }
                }
                Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).windowInsetsPadding(WindowInsets.safeDrawing)) {
                    BrowserSheetHeader(stringResource(R.string.page_archive_title), onBack = ::finish)
                    if (uri == null) Text(stringResource(R.string.download_file_unavailable), Modifier.padding(16.dp))
                    else ArchiveContent(uri, Modifier.weight(1f)) { target ->
                        startActivity(Intent(this@PageArchiveActivity, com.purebrowser.MainActivity::class.java)
                            .setAction(Intent.ACTION_VIEW).setData(target))
                    }
                }
            }
        }
    }
}

@SuppressLint("MissingOnRenderProcessGone") // Anonymous client below overrides onRenderProcessGone and returns true; webkit lint constructor check reports anyway.
private fun configureArchiveView(view: WebView, archive: Uri, openLink: (Uri) -> Unit, onFailure: () -> Unit) {
    view.settings.apply {
        javaScriptEnabled = false
        allowFileAccess = false
        allowContentAccess = true
        blockNetworkLoads = true
        domStorageEnabled = false
        builtInZoomControls = true
        displayZoomControls = false
        useWideViewPort = true
        loadWithOverviewMode = true
    }
    view.webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (request.isForMainFrame && request.hasGesture() &&
                com.purebrowser.core.UrlUtils.isHttpUrl(request.url.toString())) openLink(request.url)
            return true
        }
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            if (request.isForMainFrame && request.url == archive) null else WebResourceResponse("text/plain", "utf-8", java.io.ByteArrayInputStream(byteArrayOf()))
        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) onFailure()
        }
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            onFailure()
            return true
        }
    }
}

@Composable
private fun ArchiveContent(uri: Uri, modifier: Modifier, openLink: (Uri) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var failed by remember(uri) { mutableStateOf(false) }
    val background = MaterialTheme.colorScheme.surface.toArgb()
    if (failed) Text(stringResource(R.string.download_file_unavailable), modifier.padding(16.dp))
    else AndroidView(
        factory = { WebView(context).apply {
            setBackgroundColor(background)
            configureArchiveView(this, uri, openLink) { failed = true }
            loadUrl(uri.toString())
        } },
        modifier = modifier.fillMaxWidth(),
        onRelease = { view -> (view.parent as? android.view.ViewGroup)?.removeView(view); view.destroy() },
    )
}
