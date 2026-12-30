package com.purebrowser.password

import android.annotation.SuppressLint
import android.webkit.WebView
import androidx.webkit.JavaScriptExecutionWorld
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

/** Document channel owned by BrowserPageHost; never re-register while a page is alive. */
@SuppressLint("RequiresFeature") // install() gates on WEB_MESSAGE_LISTENER + DOCUMENT_START_SCRIPT; world is gated on JS_INJECTION_IN_FRAME_AND_WORLD and replies only exist once installed.
internal class PasswordRuntime(private val view: WebView, private val controller: PasswordController) : AutoCloseable {
    private var script: ScriptHandler? = null
    private var world: JavaScriptExecutionWorld? = null
    private var installed = false
    private var saveRequest: String? = null
    private var selectedUsername: Pair<String, String>? = null
    private data class Frame(val origin: String, val id: String)
    // WebView owns one reply peer per frame. Removed frames must not be kept alive by this registry.
    private val documents = java.util.WeakHashMap<JavaScriptReplyProxy, Frame>()
    private var document: String? = null
    private var proxy: JavaScriptReplyProxy? = null
    private var origin: String? = null
    private val supported = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
        WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)

    fun install() {
        if (!supported) return
        if (WebViewFeature.isFeatureSupported(WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD)) {
            world = WebViewCompat.getExecutionWorld(view, "pure-passwords")
        }
        val listener = WebViewCompat.WebMessageListener { _, message, sourceOrigin, mainFrame, reply ->
            val source = PasswordDataCodec.origin(sourceOrigin.toString())
            if (source == null || com.purebrowser.text.LocalHtmlDocument.isLocalUrl(source) || message.data.orEmpty().length > 16_384) return@WebMessageListener
            val data = try { JSONObject(message.data.orEmpty()) } catch (_: org.json.JSONException) { return@WebMessageListener }
            val id = data.optString("documentId").takeIf { it.length in 1..128 } ?: return@WebMessageListener
            val type = data.optString("type")
            if (type == "ready") {
                documents[reply] = Frame(source, id)
                reply.postMessage(configuration(id, controller.enabled))
                return@WebMessageListener
            }
            if (!controller.enabled || documents[reply] != Frame(source, id)) return@WebMessageListener
            when (type) {
                "focus" -> {
                    saveRequest = null
                    document = id; proxy = reply; origin = source
                    val username = if (data.isNull("username")) selectedUsername?.takeIf { it.first == source }?.second.orEmpty()
                        else data.getString("username")
                    controller.focus(this, view, source, id, data.optString("target"), data.optString("kind"), username,
                        suggest = data.optBoolean("suggest"),
                        allowAutomaticFill = allowsAutomaticPasswordFill(source, mainFrame, isolatedWorld = world != null))
                }
                "blur", "leave" -> {
                    if (type == "leave") documents.remove(reply)
                    if (proxy === reply && document == id) { saveRequest = null; document = null; proxy = null; controller.clearFocus(this) }
                }
                "username" -> {
                    val username = data.optString("username")
                    if (controller.isCurrent(view) && username.length in 1..1024) selectedUsername = source to username
                }
                "save" -> {
                    val explicit = saveRequest != null && data.optString("requestId") == saveRequest &&
                        proxy === reply && document == id && origin == source
                    if (explicit) saveRequest = null
                    controller.offerSave(view, source, data.optString("username").ifEmpty {
                        selectedUsername?.takeIf { it.first == source }?.second.orEmpty()
                    }, data.optString("password"), explicit)
                }
            }
        }
        world?.let { WebViewCompat.addWebMessageListener(view, BRIDGE, setOf("*"), it, listener) }
            ?: WebViewCompat.addWebMessageListener(view, BRIDGE, setOf("*"), listener)
        installed = true
        startScript()
    }

    private fun startScript() {
        val source = com.purebrowser.core.BundledScripts.read(view.context, "password-forms.js")
        script = world?.let { WebViewCompat.addJavaScriptOnEvent(view, source, WebViewCompat.INJECTION_EVENT_DOCUMENT_START, setOf("*"), it) }
            ?: WebViewCompat.addDocumentStartJavaScript(view, source, setOf("*"))
    }

    fun fill(target: PasswordController.Target, username: String, password: String, generate: Boolean, automatic: Boolean = false): Boolean {
        if (document != target.document || origin != target.origin || !controller.isCurrent(view)) return false
        val reply = proxy ?: return false
        if (!generate) selectedUsername = target.origin to username
        reply.postMessage(JSONObject().put("documentId", target.document).put("target", target.field)
            .put("type", if (generate) "generate" else "fill").put("username", username).put("automatic", automatic)
            .apply { if (target.kind != "username") put("password", password) }.toString())
        return true
    }

    private fun configuration(id: String, enabled: Boolean) = JSONObject().put("documentId", id)
        .put("type", "config").put("enabled", enabled).toString()

    fun setEnabled(enabled: Boolean) {
        view.importantForAutofill = if (enabled && supported)
            android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS else android.view.View.IMPORTANT_FOR_AUTOFILL_AUTO
        if (!enabled) { controller.clearFocus(this); selectedUsername = null }
        documents.forEach { (reply, frame) -> reply.postMessage(configuration(frame.id, enabled)) }
    }

    fun clearSession() {
        saveRequest = null
        selectedUsername = null
        document = null
        proxy = null
        controller.clearFocus(this)
        documents.forEach { (reply, frame) -> reply.postMessage(JSONObject().put("documentId", frame.id).put("type", "reset").toString()) }
    }

    fun requestSave(target: PasswordController.Target) {
        if (document != target.document || !controller.isCurrent(view)) return
        saveRequest = java.util.UUID.randomUUID().toString()
        proxy?.postMessage(JSONObject().put("documentId", target.document).put("target", target.field).put("type", "save").put("requestId", saveRequest).toString())
    }
    fun onDocumentChanged() { documents.clear(); saveRequest = null; document = null; proxy = null; controller.clearFocus(this) }
    fun prepareForPopup() { script?.remove(); script = null; onDocumentChanged() }
    fun onPopupContentsAttached() { if (installed && script == null) startScript() }
    override fun close() {
        onDocumentChanged()
        selectedUsername = null
        script?.remove(); script = null
        if (installed) {
            world?.let { WebViewCompat.removeWebMessageListener(view, it, BRIDGE) }
                ?: WebViewCompat.removeWebMessageListener(view, BRIDGE)
            installed = false
        }
    }
    companion object { private const val BRIDGE = "PurePasswords" }
}
