package com.purebrowser.filter

import android.annotation.SuppressLint
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.purebrowser.site.SiteOrigin
import com.purebrowser.site.SiteSettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

/** Read-only cosmetic CSS, scriptlet, and procedural rule access. The capability stays inside
 * the document-start closure, never in the DOM or in a late-injected program. */
internal class CosmeticRuleBridge(
    private val lookupCss: (String, Boolean) -> String,
    private val lookupScriptlets: (String, Boolean) -> String = { _, _ -> "" },
    private val lookupProcedural: (String, Boolean) -> String = { _, _ -> "" },
) {
    val capability: String = UUID.randomUUID().toString()
    @Volatile private var closed = false

    private fun valid(capability: String?, url: String?): Boolean =
        !closed && capability == this.capability && url != null &&
            url.length <= FilterController.MAX_URL_LENGTH && SiteOrigin.of(url) != null

    @JavascriptInterface
    fun css(capability: String?, url: String?): String = css(capability, url, true)

    @JavascriptInterface
    fun css(capability: String?, url: String?, isTop: Boolean): String {
        if (!valid(capability, url)) return ""
        return runCatching { lookupCss(url!!, isTop) }.getOrDefault("")
    }

    @JavascriptInterface
    fun scriptlets(capability: String?, url: String?): String = scriptlets(capability, url, true)

    @JavascriptInterface
    fun scriptlets(capability: String?, url: String?, isTop: Boolean): String {
        if (!valid(capability, url)) return ""
        return runCatching { lookupScriptlets(url!!, isTop) }.getOrDefault("")
    }

    @JavascriptInterface
    fun procedural(capability: String?, url: String?): String = procedural(capability, url, true)

    @JavascriptInterface
    fun procedural(capability: String?, url: String?, isTop: Boolean): String {
        if (!valid(capability, url)) return ""
        return runCatching { lookupProcedural(url!!, isTop) }.getOrDefault("")
    }

    fun close() { closed = true }
}

/** One registration per WebView, including pooled pages and private profiles. */
@SuppressLint("RequiresFeature")
class CosmeticFilterRuntime(
    private val view: WebView,
    private val filter: FilterController,
    private val sites: SiteSettingsRepository,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var script: ScriptHandler? = null
    private var fallback: Job? = null
    private var generation = 0L
    private var closed = false
    private var bridgeInstalled = false
    @Volatile private var topDocumentUrl: String = ""
    internal val bridge = CosmeticRuleBridge(::bridgeCss, ::bridgeScriptlets, ::bridgeProcedural)
    private val source: String = com.purebrowser.core.BundledScripts.read(view.context, "cosmetic-style.js")

    private fun resolveFramePolicy(frameUrl: String, isTop: Boolean): Pair<Boolean, String> {
        if (isTop) return sites.get(frameUrl).filtering to ""
        val top = topDocumentUrl
        if (top.isNotEmpty() && !sites.get(top).filtering) return false to top
        return sites.get(frameUrl).filtering to top
    }

    // The bridge runs on WebView's JavaScript interface thread; repositories publish immutable state.
    private fun bridgePolicy(frameUrl: String, isTop: Boolean): Pair<Boolean, String> {
        // Update topDocumentUrl immediately on the JavaBridge thread so cross-site navigations
        // never read the previous site's filtering switch before onPageStarted runs on Main.
        if (isTop) topDocumentUrl = frameUrl
        return resolveFramePolicy(frameUrl, isTop)
    }

    private fun bridgeCss(url: String, isTop: Boolean): String {
        val (enabled, top) = bridgePolicy(url, isTop)
        return filter.cosmeticCss(url, enabled, top)
    }

    private fun bridgeScriptlets(url: String, isTop: Boolean): String {
        val (enabled, top) = bridgePolicy(url, isTop)
        return filter.cosmeticScriptlets(url, enabled, top)
    }

    private fun bridgeProcedural(url: String, isTop: Boolean): String {
        val (enabled, top) = bridgePolicy(url, isTop)
        return filter.cosmeticProcedural(url, enabled, top)
    }

    // Read-only queries for background refresh() so stale workers never overwrite topDocumentUrl.
    private fun cssFor(url: String, isTop: Boolean): String {
        val (enabled, top) = resolveFramePolicy(url, isTop)
        return filter.cosmeticCss(url, enabled, top)
    }

    private fun proceduralFor(url: String, isTop: Boolean): String {
        val (enabled, top) = resolveFramePolicy(url, isTop)
        return filter.cosmeticProcedural(url, enabled, top)
    }

    fun install() {
        if (closed || bridgeInstalled) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        view.addJavascriptInterface(bridge, BRIDGE)
        bridgeInstalled = true
        installScript()
        if (script == null) {
            view.removeJavascriptInterface(BRIDGE)
            bridgeInstalled = false
        }
    }

    private fun installScript() {
        script = runCatching {
            // Synchronous, local-only lookup in both top frame and http(s) child iframes: an
            // asynchronous message reply could arrive after first paint or after anti-adblock scripts.
            val cap = JSONObject.quote(bridge.capability)
            val program = "(function(){if(!/^https?:$/.test(location.protocol))return;" +
                "try{var b=window.$BRIDGE;var top=(window.top===window);" +
                "var css=b.css($cap,location.href,top);" +
                "var scr=b.scriptlets($cap,location.href,top);" +
                "var proc=b.procedural($cap,location.href,top);" +
                "$source(window,css,scr,proc);}catch(e){}})();"
            WebViewCompat.addDocumentStartJavaScript(view, program, setOf("*"))
        }.getOrNull()
    }

    fun onDocumentChanged(url: String) {
        topDocumentUrl = url
        ++generation
        fallback?.cancel()
        if (script == null) refresh(url)
    }

    /** Older providers retry at commit, before waiting for slow images/onload. */
    fun onPageCommitVisible(url: String) { if (script == null) refresh(url) }

    /** Re-register after a userscript refresh to preserve registration order for scriptlets. */
    fun refreshBootstrapRegistration() {
        if (closed || !bridgeInstalled || script == null) return
        script?.remove()
        script = null
        installScript()
    }

    /** Also picks up a changed filter switch and repairs a missing popup bootstrap. */
    fun refresh(url: String) {
        if (closed) return
        topDocumentUrl = url
        fallback?.cancel()
        val epoch = generation
        fallback = scope.launch {
            val (css, proc) = withContext(Dispatchers.Default) { cssFor(url, true) to proceduralFor(url, true) }
            if (!closed && generation == epoch && view.url == url) {
                // Never send the bridge capability through evaluateJavascript: this
                // document may already have replaced the public bridge object.
                view.evaluateJavascript("(function(){if(location.href!==${JSONObject.quote(url)})return;" +
                    "$source(window,${JSONObject.quote(css)},'',${JSONObject.quote(proc)});})();", null)
            }
        }
    }

    fun prepareForPopup() {
        script?.let { runCatching { it.remove() } }
        script = null
    }

    fun onPopupContentsAttached() {
        if (!closed && bridgeInstalled) installScript()
    }

    override fun close() {
        if (closed) return
        closed = true
        bridge.close()
        scope.cancel()
        prepareForPopup()
        if (bridgeInstalled) runCatching { view.removeJavascriptInterface(BRIDGE) }
        bridgeInstalled = false
    }

    private companion object { const val BRIDGE = "mybrowserCosmeticRules" }
}
