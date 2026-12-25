package com.purebrowser.core

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature

/**
 * Central WebSettings configuration.
 *
 * Every setting here is a deliberate choice; the defaults are wrong for a browser in
 * several places. Grouped by concern with the reasoning inline, because six months from
 * now the non-obvious ones look like mistakes.
 */
object WebViewConfig {

    /** Slot for the desktop-mode viewport override script, per WebView. */
    private const val DESKTOP_VIEWPORT_JS = """
        (function() {
          if (!document.head) return;
          var m = document.querySelector('meta[name=viewport]');
          if (m) { m.setAttribute('content', 'width=1024'); }
          else {
            m = document.createElement('meta');
            m.name = 'viewport';
            m.content = 'width=1024';
            document.head.appendChild(m);
          }
        })();
    """

    internal fun cookiesFor(webView: WebView): CookieManager =
        if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE)) {
            checkNotNull(androidx.webkit.WebViewCompat.getProfile(webView)).cookieManager
        } else CookieManager.getInstance()

    @SuppressLint("SetJavaScriptEnabled")
    fun apply(webView: WebView) {
        (webView.context.applicationContext as? com.purebrowser.App)?.secureDns?.attach(webView)
        val s = webView.settings

        // --- Content ---
        // A browser without JS is not a browser. The only @JavascriptInterface is
        // CosmeticFilterRuntime's read-only CSS bridge, gated by a random per-instance
        // capability kept in its document-start closure; calls without it return "".
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        // Deliberately not setting databaseEnabled: it controlled WebSQL, which Chromium
        // has removed outright, so the setting is deprecated and does nothing.
        s.loadsImagesAutomatically = true
        s.blockNetworkImage = false

        // Popups. Without this, target=_blank links silently do nothing, which reads as
        // a broken page. Requires WebChromeClient.onCreateWindow to be implemented.
        s.setSupportMultipleWindows(true)
        s.javaScriptCanOpenWindowsAutomatically = true

        // --- Layout ---
        // Required for pages that declare a viewport wider than the screen. Without the
        // pair, wide pages get clipped instead of scaled to fit.
        s.useWideViewPort = true
        s.loadWithOverviewMode = true

        // Pinch-zoom on, but no on-screen zoom buttons: they overlap page content and
        // every browser has used pinch for a decade.
        s.setSupportZoom(true)
        s.builtInZoomControls = true
        s.displayZoomControls = false

        // Chromium's own text autosizing. Better than a fixed textZoom because it only
        // adjusts pages that would otherwise render unreadably small.
        s.layoutAlgorithm = WebSettings.LayoutAlgorithm.TEXT_AUTOSIZING

        // --- Media ---
        // Follow the page's playback requests, including live camera previews.
        // Capture consent and background-tab suspension are handled separately.
        s.mediaPlaybackRequiresUserGesture = false

        // --- Storage and cache ---
        s.cacheMode = WebSettings.LOAD_DEFAULT

        // --- Security ---
        // file:// access off. A malicious page reaching local files is the classic
        // WebView exploit; the two "universal/file access from file URLs" flags are
        // security holes and stay off even though they default off, because a future
        // refactor might enable file access without realising these follow.
        s.allowFileAccess = false
        s.allowContentAccess = false
        @Suppress("DEPRECATION")
        s.allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        s.allowUniversalAccessFromFileURLs = false

        // Keep WebView's compatibility policy for mixed content. The provider decides
        // which resource types may load; that policy can change between versions.
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE

        // Safe Browsing. Costs a lookup per navigation but catches phishing; the
        // interstitial is handled in WebViewClient.onSafeBrowsingHit.
        s.safeBrowsingEnabled = true

        // --- Cookies ---
        // A fresh instance has no named profile yet. Calling getProfile(webView) here would
        // lock it to the default profile and make the later incognito setProfile fail, so the
        // profile-aware CookieManager is only used after attachment (applySiteSettings).
        // Third-party acceptance is per WebView on whatever profile owns it; setting it on
        // the default manager before attachment would target the wrong profile, so it is
        // applied by applySiteSettings once the view is bound.
        CookieManager.getInstance().setAcceptCookie(true)

        // --- Dark mode ---
        // setForceDark is deprecated (API 33). Algorithmic darkening is the replacement:
        // it respects a site's own prefers-color-scheme when present and only inverts
        // pages that have no dark theme of their own.
        applyDarkening(webView, true)

        // --- Rendering ---
        webView.isScrollbarFadingEnabled = true
        webView.isVerticalScrollBarEnabled = true
        webView.isHorizontalScrollBarEnabled = false
        // Suppresses the blue overscroll glow, which looks wrong over page content.
        webView.overScrollMode = WebView.OVER_SCROLL_NEVER

        // Text selection and long-press are handled by Chromium; we only need to not
        // fight it.
        webView.isLongClickable = true

        setUserAgent(webView, desktop = false)
    }

    fun setUserAgent(webView: WebView, desktop: Boolean, customUserAgent: String? = null) {
        val s = webView.settings
        val userAgent = customUserAgent?.takeIf { it.isNotBlank() }
            ?: if (desktop) UserAgent.desktop(s) else UserAgent.mobile(s)
        // Changing the UA during navigation can restart the load. Redirect and page
        // callbacks reapply site settings, so leave an already-correct UA untouched.
        if (s.userAgentString != userAgent) s.userAgentString = userAgent
    }

    /**
     * Switches a WebView between mobile and desktop presentation.
     *
     * Changing the UA alone is not enough: a page that declares
     * `<meta name=viewport content="width=device-width">` will still lay out at phone
     * width. Call [applyDesktopViewport] from onPageFinished, once the new document
     * exists. Injecting it here would mutate the previous page during navigation.
     */
    fun applyDesktopMode(webView: WebView, desktop: Boolean, customUserAgent: String? = null) {
        setUserAgent(webView, desktop, customUserAgent)
        val s = webView.settings
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
    }

    /** Applies the desktop viewport to the document that is currently loaded. */
    fun applyDesktopViewport(webView: WebView, width: Int = 1024) {
        if (width == 0) return
        if (webView.url.isNullOrBlank() || webView.url == "about:blank") return
        webView.evaluateJavascript(DESKTOP_VIEWPORT_JS.replace("1024", width.coerceIn(980, 1440).toString()), null)
    }

    /** No-image mode, for slow connections. */
    fun setImagesEnabled(webView: WebView, enabled: Boolean) {
        webView.settings.apply {
            loadsImagesAutomatically = enabled
            blockNetworkImage = !enabled
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun applySiteSettings(webView: WebView, settings: com.purebrowser.site.SiteSettings, blockThirdPartyCookies: Boolean = false) {
        applyDarkening(webView, settings.webDarkening)
        webView.settings.javaScriptEnabled = settings.javaScript
        webView.settings.textZoom = settings.textZoom
        setImagesEnabled(webView, settings.images)
        // The view is already bound to its normal or private profile here; read and write
        // cookies and per-WebView third-party acceptance through that profile's manager.
        cookiesFor(webView).let { cookies ->
            cookies.setAcceptCookie(true)
            cookies.setAcceptThirdPartyCookies(webView, settings.thirdPartyCookies && !blockThirdPartyCookies)
        }
        applyDesktopMode(webView, settings.desktop, settings.userAgent)
    }

    /**
     * Keep a departed page alive so Back does not rebuild it.
     *
     * The provider's back/forward cache is off by default in WebView and has to be turned on
     * per WebView; availability depends on the installed WebView version, so it is probed
     * rather than inferred from the Android version. Both normal and private WebViews use it;
     * private session teardown destroys its WebViews, including their cached documents.
     * The provider decides which navigations are cacheable; other pages reload as usual.
     */
    fun applyBackForwardCache(webView: WebView) {
        runCatching {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.BACK_FORWARD_CACHE))
                WebSettingsCompat.setBackForwardCacheEnabled(webView.settings, true)
        }
    }

    private fun applyDarkening(webView: WebView, enabled: Boolean) {
        // Some framework/provider combinations advertise the feature but reject its
        // settings bridge. A display preference must not interrupt page navigation.
        runCatching {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING))
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, enabled)
        }
    }
}
