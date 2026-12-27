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
import androidx.core.net.toUri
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
    private val host: UserScriptHost = UserScriptHost.NONE,
) {
    internal class Frame(val script: InstalledUserScript, val document: String, val page: String,
        val token: String, val proxy: JavaScriptReplyProxy, val main: Boolean,
        val session: UserScriptStore.PrivateSession?) {
        val allowedHosts = mutableSetOf<String>()
        val jobs = mutableMapOf<Int, Job>()
        val commands = linkedMapOf<String, UserScriptCommand>()
        val owner = script.metadata.id to document
        val openTabTimestamps = ArrayDeque<Long>()
        val notifyTimestamps = ArrayDeque<Long>()
        var port: android.webkit.WebMessagePort? = null
    }
    val frameReplies = WebViewFeature.isFeatureSupported(WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD)
    private val frames = mutableListOf<Frame>()
    // Keep only live tab ids. A cached document can reconnect with a different reply channel.
    private val openedTabs = mutableMapOf<String, Pair<String, String>>()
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
                    origin.toUri())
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
                if (data.optString("key") == "resume") {
                    val owned = openedTabs.filterValues { it == frame.owner }.keys
                    emit(frame, JSONObject().put("type", "snapshot")
                        .put("openedTabs", org.json.JSONArray(owned))
                        .put("values", JSONObject(store.valuesFor(metadata.id, frame.session != null))))
                }
                answer(true)
            }
            "leave" -> {
                remove(frame)
                if (data.optJSONObject("value")?.optBoolean("persisted") != true) {
                    openedTabs.values.removeAll { it == frame.owner }
                }
                publishCommands()
            }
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
            "windowClose" -> {
                if (!metadata.grants("window.close")) { answer(false, "window.close was not granted"); return }
                if (!frame.main) { answer(false, "window.close is only allowed in the top frame"); return }
                answer(host.closeTabForView(view))
            }
            "windowFocus" -> {
                if (!metadata.grants("window.focus")) { answer(false, "window.focus was not granted"); return }
                if (!frame.main) { answer(false, "window.focus is only allowed in the top frame"); return }
                answer(host.focusTabForView(view))
            }
            "openTab" -> {
                if (!metadata.grants("GM_openInTab")) { answer(false, "GM_openInTab was not granted"); return }
                val value = data.optJSONObject("value") ?: run { answer(false, "Invalid tab options"); return }
                val targetUrl = value.optString("url")
                if (!com.purebrowser.core.UrlUtils.isHttpUrl(targetUrl)) { answer(false, "Only HTTP(S) tabs are supported"); return }
                val now = System.currentTimeMillis()
                while (frame.openTabTimestamps.isNotEmpty() && now - frame.openTabTimestamps.first() > RATE_WINDOW_MS) {
                    frame.openTabTimestamps.removeFirst()
                }
                if (frame.openTabTimestamps.size >= MAX_OPEN_TABS_PER_WINDOW) {
                    answer(false, "Tab open rate limit exceeded")
                    return
                }
                val active = value.optBoolean("active", true)
                val insert = value.optBoolean("insert", true)
                val openedTabId = host.openTab(view, targetUrl, active, insert)
                if (openedTabId == null) {
                    answer(false, "Unable to open tab")
                } else {
                    frame.openTabTimestamps.addLast(now)
                    openedTabs[openedTabId] = frame.owner
                    emit(frame, JSONObject().put("requestId", request).put("ok", true).put("tabId", openedTabId))
                }
            }
            "closeOpenedTab" -> {
                if (!metadata.grants("GM_openInTab")) { answer(false, "GM_openInTab was not granted"); return }
                val tabId = data.optString("key")
                if (openedTabs[tabId] != frame.owner) { answer(false, "Tab is not owned by this script"); return }
                val closedTab = host.closeTabById(tabId)
                if (closedTab) openedTabs.remove(tabId)
                answer(closedTab, if (closedTab) "" else "Tab could not be closed")
            }
            "download" -> {
                if (!metadata.grants("GM_download")) { answer(false, "GM_download was not granted"); return }
                if (frame.jobs.size >= 8 || frame.jobs.containsKey(request)) { answer(false, "Too many active requests"); return }
                val value = data.optJSONObject("value") ?: run { answer(false, "Invalid download details"); return }
                val targetUrl = value.optString("url")
                val parsed = runCatching { targetUrl.toHttpUrl() }.getOrNull()
                if (parsed == null || parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
                    answer(false, "not_permitted")
                    return
                }
                val filename = value.optString("name").takeIf { it.isNotBlank() }?.take(255)
                val referer = value.optString("referer").takeIf { com.purebrowser.core.UrlUtils.isHttpUrl(it) } ?: frame.page
                val expectedPrivate = frame.session != null
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val targetHost = parsed.host
                        val allowed = withContext(Dispatchers.Main.immediate) {
                            if (!live(frame)) return@withContext false
                            UserScriptRequest.allows(metadata.connects, frame.page, targetUrl) ||
                                targetHost in frame.allowedHosts ||
                                store.interaction.allow(metadata.name, frame.page, targetHost).also { if (it) frame.allowedHosts += targetHost }
                        }
                        withContext(Dispatchers.Main.immediate) {
                            if (!live(frame)) return@withContext
                            if (!allowed) {
                                answer(false, "not_whitelisted")
                                return@withContext
                            }
                            val submitted = host.requestDownload(
                                view = view,
                                url = targetUrl,
                                filename = filename,
                                referer = referer,
                                sourcePageUrl = frame.page,
                                expectedPrivate = expectedPrivate,
                            )
                            if (submitted) answer(true) else answer(false, "not_succeeded")
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        withContext(Dispatchers.Main.immediate) {
                            if (live(frame)) answer(false, "not_succeeded")
                        }
                    } finally {
                        withContext(Dispatchers.Main.immediate) { frame.jobs.remove(request) }
                    }
                }
                frame.jobs[request] = job
                job.start()
            }
            "notify" -> {
                if (!metadata.grants("GM_notification")) { answer(false, "GM_notification was not granted"); return }
                val value = data.optJSONObject("value") ?: run { answer(false, "Invalid notification"); return }
                val title = value.optString("title").trim().take(120)
                val text = value.optString("text").trim().take(240)
                val notifyId = data.optString("key")
                if ((title.isEmpty() && text.isEmpty()) || notifyId.isEmpty() || notifyId.length > 64) {
                    answer(false, "Invalid notification")
                    return
                }
                val now = System.currentTimeMillis()
                while (frame.notifyTimestamps.isNotEmpty() && now - frame.notifyTimestamps.first() > RATE_WINDOW_MS) {
                    frame.notifyTimestamps.removeFirst()
                }
                if (frame.notifyTimestamps.size >= MAX_NOTIFICATIONS_PER_WINDOW) {
                    answer(false, "Notification rate limit exceeded")
                    return
                }
                val hasOnClick = value.optBoolean("hasOnClick", false)
                val shown = host.showNotification(
                    view = view,
                    scriptName = metadata.name,
                    title = title,
                    text = text,
                    hasOnClick = hasOnClick,
                    onClick = { if (live(frame)) emit(frame, JSONObject().put("type", "notifyClick").put("notifyId", notifyId)) },
                    onDone = { clicked -> if (live(frame)) emit(frame, JSONObject().put("type", "notifyDone").put("notifyId", notifyId).put("clicked", clicked)) },
                )
                if (shown) frame.notifyTimestamps.addLast(now)
                answer(shown, if (shown) "" else "Notifications unavailable")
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
        val enabledIds = scripts.mapTo(HashSet()) { it.metadata.id }
        frames.filter { old -> scripts.none { it.metadata.id == old.script.metadata.id && it.source == old.script.source && it.enabled } || !live(old) }
            .toList().forEach(::remove)
        openedTabs.values.removeAll { it.first !in enabledIds }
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
    fun close() {
        clear()
        openedTabs.clear()
        closed = true
        changes.cancel()
    }

    fun tabClosed(tabId: String) {
        val owner = openedTabs.remove(tabId) ?: return
        frames.find { it.owner == owner }?.let { frame ->
            emit(frame, JSONObject().put("type", "tabClosed").put("tabId", tabId))
        }
    }

    companion object {
        // WebView 159 dispatches the asynchronous result even when given a null receiver.
        private val IGNORE_REPLY_RESULT = WebViewOutcomeReceiver<String, JavaScriptExecutionException> { }
        private val DOCUMENT_ID = Regex("[a-f0-9]{32}")
        internal const val RATE_WINDOW_MS = 10_000L
        internal const val MAX_NOTIFICATIONS_PER_WINDOW = 5
        internal const val MAX_OPEN_TABS_PER_WINDOW = 5
        fun receiver(id: String) = "__pureScriptReply_$id"
    }
}
