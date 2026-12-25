package com.purebrowser.userscript

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.JavaScriptExecutionException
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewOutcomeReceiver
import androidx.webkit.WebViewFeature
import com.purebrowser.privacy.IncognitoProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import kotlin.coroutines.resume

data class UserScriptCommand(val scriptId: String, val id: String, val title: String, val autoClose: Boolean)

/** Document-owned native capabilities. Replies with data never use the page-visible message event. */
@SuppressLint("RequiresFeature")
internal class UserScriptServices(
    private val view: WebView,
    private val store: UserScriptStore,
    private val scope: CoroutineScope,
    private val isPrivate: () -> Boolean,
) {
    internal class Frame(val script: InstalledUserScript, val document: String, val page: String,
        val token: String, val proxy: JavaScriptReplyProxy, val main: Boolean,
        val session: UserScriptStore.PrivateSession?) {
        val allowedHosts = mutableSetOf<String>()
        val jobs = mutableMapOf<Int, Job>()
        val commands = linkedMapOf<String, UserScriptCommand>()
        var port: android.webkit.WebMessagePort? = null
    }
    val frameReplies = WebViewFeature.isFeatureSupported(WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD)
    private val frames = mutableListOf<Frame>()
    private val _commands = MutableStateFlow<List<UserScriptCommand>>(emptyList())
    val commands = _commands.asStateFlow()
    private var closed = false
    private val changes = scope.launch {
        store.changes.collect { change ->
            frames.filter { it.script.metadata.id == change.id && it.session === change.session }.forEach { frame ->
                val data = JSONObject().put("type", "value").put("key", change.key)
                    .put("deleted", change.value == null).put("remote", change.owner !== frame)
                    .put("commitSeq", change.commitSeq)
                if (change.old != null) data.put("old", change.old)
                if (change.value != null) data.put("value", change.value)
                emit(frame, data)
            }
        }
    }

    fun frame(script: InstalledUserScript, data: JSONObject, proxy: JavaScriptReplyProxy, main: Boolean): Frame? {
        val document = data.optString("document")
        if (!DOCUMENT_ID.matches(document)) return null
        frames.find { it.proxy === proxy && it.script.metadata.id == script.metadata.id && it.document == document }
            ?.let { return it }
        // Only document start and a persisted pageshow open a reply channel. A callback
        // queued before leave must not recreate the document's jobs or menu commands.
        if (data.optString("operation") != "hello") return null
        return Frame(script, document, data.getString("url"), data.getString("token"), proxy, main,
            if (isPrivate()) store.privateSession else null).also { frame ->
            frames += frame
            if (!frameReplies) {
                val ports = view.createWebMessageChannel()
                frame.port = ports[0]
                val page = frame.page.toHttpUrl()
                val origin = page.newBuilder().encodedPath("/").query(null).fragment(null).build().toString()
                view.postWebMessage(android.webkit.WebMessage(
                    JSONObject().put("pureScript", script.metadata.id).put("document", document).toString(), arrayOf(ports[1])),
                    android.net.Uri.parse(origin))
            }
        }
    }

    fun dispatch(frame: Frame, data: JSONObject) {
        val request = data.getInt("requestId")
        val operation = data.optString("operation")
        val metadata = frame.script.metadata
        fun answer(ok: Boolean, message: String = "") = emit(frame,
            JSONObject().put("requestId", request).put("ok", ok).put("error", message))
        when (operation) {
            "hello" -> {
                if (data.optString("key") == "resume") emit(frame, JSONObject().put("type", "snapshot")
                    .put("values", JSONObject(store.valuesFor(metadata.id, frame.session != null))))
                answer(true)
            }
            "leave" -> { remove(frame); publishCommands() }
            "abort" -> frame.jobs.remove(data.optInt("key"))?.cancel()
            "http" -> {
                if (!metadata.grants("GM_xmlhttpRequest")) { answer(false, "GM_xmlhttpRequest was not granted"); return }
                if (frame.jobs.size >= 8 || frame.jobs.containsKey(request)) { answer(false, "Too many active requests"); return }
                val details = data.optJSONObject("value") ?: run { answer(false, "Invalid request"); return }
                details.put("userAgent", view.settings.userAgentString)
                val cookieManager = if (frame.session != null && IncognitoProfile.isSupported) IncognitoProfile.cookieManager() else CookieManager.getInstance()
                if (!details.optBoolean("anonymous") && cookieManager == null) { answer(false, "Private profile unavailable"); return }
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    suspend fun event(value: JSONObject) = withContext(Dispatchers.Main.immediate) {
                        emit(frame, value.put("requestId", request))
                    }
                    try {
                        fun requireLive() { if (!live(frame)) throw CancellationException("Script document left") }
                        val timeout = details.optLong("timeout", 0)
                        require(timeout >= 0) { "Invalid timeout" }
                        val run: suspend () -> Unit = {
                            UserScriptRequest.execute(details,
                                authorize = { target -> withContext(Dispatchers.Main.immediate) {
                                    requireLive()
                                    val host = target.toHttpUrl().host
                                    if (UserScriptRequest.allows(metadata.connects, frame.page, target) || host in frame.allowedHosts) true
                                    else store.interaction.allow(metadata.name, frame.page, host).also { if (it) frame.allowedHosts += host }
                                } },
                                cookie = { url -> withContext(Dispatchers.Main.immediate) { requireLive(); cookieManager?.getCookie(url) } },
                                saveCookies = { url, values -> withContext(Dispatchers.Main.immediate) {
                                    values.forEach { value ->
                                        requireLive()
                                        if (cookieManager != null) suspendCancellableCoroutine { continuation ->
                                            // A redirect can consume this cookie on its next hop. Wait
                                            // for Chromium's write instead of racing its async queue.
                                            cookieManager.setCookie(url, value) {
                                                if (continuation.isActive) continuation.resume(Unit)
                                            }
                                        }
                                    }
                                } }, emit = ::event)
                        }
                        if (timeout > 0) withTimeout(timeout) { run() } else run()
                    } catch (_: TimeoutCancellationException) {
                        event(JSONObject().put("type", "timeout"))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        event(JSONObject().put("type", "error").put("error", error.message ?: "Request failed"))
                    } finally { frame.jobs.remove(request) }
                }
                frame.jobs[request] = job
                job.start()
            }
            "clipboard" -> {
                if (!metadata.grants("GM_setClipboard")) { answer(false, "GM_setClipboard was not granted"); return }
                val value = data.optJSONObject("value") ?: run { answer(false, "Invalid clipboard data"); return }
                val text = value.optString("text")
                val type = value.optString("type", "text")
                if (type !in setOf("text", "html", "text/plain", "text/html")) { answer(false, "Unsupported clipboard format"); return }
                val clip = if (type == "html" || type == "text/html") ClipData.newHtmlText(metadata.name,
                    androidx.core.text.HtmlCompat.fromHtml(text, androidx.core.text.HtmlCompat.FROM_HTML_MODE_LEGACY), text)
                    else ClipData.newPlainText(metadata.name, text)
                view.context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                answer(true)
            }
            "menuSet" -> {
                if (!metadata.grants("GM_registerMenuCommand")) { answer(false, "GM_registerMenuCommand was not granted"); return }
                val value = data.optJSONObject("value") ?: run { answer(false, "Invalid command"); return }
                val key = data.optString("key")
                val title = value.optString("name")
                if (title.isBlank() || title.length > 1024 || key.length > 128) { answer(false, "Invalid command"); return }
                frame.commands[key] = UserScriptCommand(metadata.id, key, title, value.optBoolean("autoClose", true))
                publishCommands(); answer(true)
            }
            "menuDelete" -> {
                if (!metadata.grants("GM_unregisterMenuCommand")) { answer(false, "GM_unregisterMenuCommand was not granted"); return }
                frame.commands.remove(data.optString("key")); publishCommands(); answer(true)
            }
            else -> answer(false, "Unsupported operation")
        }
    }

    fun answer(frame: Frame, request: Int, ok: Boolean, error: String = "", commitSeq: Long = 0L) = emit(frame,
        JSONObject().put("requestId", request).put("ok", ok).apply {
            if (error.isNotEmpty()) put("error", error)
            if (ok && commitSeq > 0) put("commitSeq", commitSeq)
        })

    fun reject(proxy: JavaScriptReplyProxy, data: JSONObject, error: String = ""): Boolean {
        val frame = frames.find { it.proxy === proxy && it.script.metadata.id == data.optString("id") && it.document == data.optString("document") }
            ?: return false
        answer(frame, data.optInt("requestId"), false, error)
        return true
    }

    fun run(command: UserScriptCommand) {
        frames.filter { it.commands[command.id] == command }.forEach {
            emit(it, JSONObject().put("type", "command").put("command", command.id))
        }
    }

    fun retain(scripts: List<InstalledUserScript>) {
        frames.filter { old -> scripts.none { it.metadata.id == old.script.metadata.id && it.source == old.script.source && it.enabled } || !live(old) }
            .toList().forEach(::remove)
        publishCommands()
    }

    private fun live(frame: Frame) = !closed && frame in frames &&
        (frame.session == null || frame.session === store.privateSession)

    private fun emit(frame: Frame, data: JSONObject) {
        if (!live(frame)) return
        data.put("id", frame.script.metadata.id).put("document", frame.document).put("token", frame.token)
        val call = "this[" + JSONObject.quote(receiver(frame.script.metadata.id)) + "]?.(" + JSONObject.quote(data.toString()) + ");"
        // The receiver is installed at document start as a non-writable own property. Unlike
        // postMessage, this does not expose private response data to arbitrary page listeners.
        if (frameReplies) frame.proxy.executeJavaScript(call, IGNORE_REPLY_RESULT)
        else frame.port?.postMessage(android.webkit.WebMessage(data.toString()))
    }

    private fun publishCommands() { _commands.value = frames.flatMap { it.commands.values }.distinct() }
    private fun remove(frame: Frame) {
        frames.remove(frame)
        frame.port?.close()
        frame.jobs.values.toList().forEach { it.cancel() }
        frame.jobs.clear()
    }
    fun clear() { frames.toList().forEach(::remove); publishCommands() }
    fun close() { clear(); closed = true; changes.cancel() }
    companion object {
        // WebView 159 dispatches the asynchronous result even when given a null receiver.
        private val IGNORE_REPLY_RESULT = WebViewOutcomeReceiver<String, JavaScriptExecutionException> { }
        private val DOCUMENT_ID = Regex("[a-f0-9]{32}")
        fun receiver(id: String) = "__pureScriptReply_$id"
    }
}
