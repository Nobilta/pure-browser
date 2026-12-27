package com.purebrowser.userscript

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Per-script capabilities authenticate bounded storage and document-owned native services. */
@SuppressLint("RequiresFeature")
class UserScriptRuntime(
    private val view: WebView,
    private val store: UserScriptStore,
    private val scope: CoroutineScope,
    /**
     * Whether this WebView belongs to a private session.
     *
     * Scripts run in both modes — an extension the user installed is theirs, not the page's, and
     * turning it off made incognito useless for the scripts people actually use private mode for.
     * What the mode changes is where a script's own data may live: GM values are held in memory for
     * the session and never written to the file a normal session would read.
     */
    private val isPrivate: () -> Boolean,
    private val host: UserScriptHost = UserScriptHost.NONE,
    private val afterRegistrationChange: () -> Unit = {},
) {
    constructor(
        view: WebView,
        store: UserScriptStore,
        scope: CoroutineScope,
        isPrivate: () -> Boolean,
    ) : this(view, store, scope, isPrivate, UserScriptHost.NONE)

    private val services = UserScriptServices(view, store, scope, isPrivate, host)
    val commands get() = services.commands
    fun runCommand(command: UserScriptCommand) = services.run(command)
    fun onTabClosed(tabId: String) = services.tabClosed(tabId)
    private val bridgeName = "__pureScript_" + UUID.randomUUID().toString().replace("-", "")
    private val tokens = mutableMapOf<String, String>()
    private val identities = mutableMapOf<String, String>()
    private data class Registration(val script: InstalledUserScript, val handler: ScriptHandler)
    private val registrations = mutableMapOf<String, Registration>()
    private var observer: Job? = null
    /** Per script, the value text its current registration was built from. */
    private val builtValues = mutableMapOf<String, String>()
    private var bridgeInstalled = false
    private var closed = false
    private var awaitingPopupContents = false
    /**
     * The ids registered for the document currently on screen.
     *
     * Registrations apply to *future* documents: installing or enabling a script does not put it
     * into the page the user is looking at. The menu has to describe the page, not the store, or it
     * claims a script is running before the reload that would start it. Only the two document
     * transitions below change this set.
     */
    private var runningIds: Set<String> = emptySet()
    /**
     * The registrations and document-start URL matches for the document currently loading.
     *
     * A registration only applies to documents that load after it, so the set that can have reached
     * this document is the one that existed at [onDocumentChanged], not the set that exists when it
     * finishes. Its match is captured at the same time: editing either registrations or rules while
     * the page loads must not change what this document actually received.
     */
    private var documentRegistrations: List<Pair<String, Boolean>> = emptyList()
    private var inFlight = 0

    /**
     * What this document got. Registered scripts are known only at registration time here, which is
     * exactly the moment that decides it, and the URL is captured with them so a status can never be
     * read against a different page than the one it describes.
     */
    private val _status = MutableStateFlow(UserScriptStatus())
    val status: StateFlow<UserScriptStatus> = _status.asStateFlow()
    val documentStartSupported = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
    private val messageSupported = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    private val source by lazy { com.purebrowser.core.BundledScripts.read(view.context, "userscript-runtime.js") }

    fun install() {
        if (closed) return
        if (documentStartSupported && messageSupported) {
            WebViewCompat.addWebMessageListener(view, bridgeName, setOf("*")) { _, message, origin, mainFrame, reply ->
                val raw = message.data ?: return@addWebMessageListener
                // The channel belongs to this WebView, including a live background opener.
                if (closed || raw.length > 12 * 1024 * 1024) return@addWebMessageListener
                val data = runCatching { JSONObject(raw) }.getOrNull() ?: return@addWebMessageListener
                val id = data.optString("id")
                // Nothing is answered before the token authenticates it: an unauthenticated message
                // gets silence rather than a reply a page could use to probe the bridge.
                val token = tokens[id] ?: return@addWebMessageListener
                if (data.optString("token") != token) return@addWebMessageListener
                val requestId = data.optInt("requestId", -1)
                if (requestId < 0) return@addWebMessageListener
                // Past the token, every outcome is answered. A refusal used to be dropped on the
                // floor, which left the script's promise pending until its own 15-second timeout —
                // the script could not tell "denied" from "the browser is busy". The reply carries
                // the id and request id only, so it grants nothing the request did not already have.
                val script = store.scripts.value.find { it.metadata.id == id && it.enabled }
                val url = data.optString("url")
                val operation = data.optString("operation")
                val write = operation in WRITE_OPERATIONS
                val valid = script != null &&
                    (raw.length <= 96 * 1024 || operation == "http") &&
                    !(!mainFrame && script.metadata.noframes) && script.metadata.matchesUrl(url) &&
                    sameOrigin(origin, Uri.parse(url))
                // Only storage writes consume the queue budget. A backed-up write queue must not
                // reject abort, leave or the document's other services.
                val full = valid && write && inFlight >= MAX_PENDING_WRITES
                if (!valid || full) {
                    val failure = if (full) "Too many pending writes" else ""
                    if (!services.reject(reply, data, failure)) reply(reply, id, requestId, false, failure)
                    return@addWebMessageListener
                }
                // Only subframes on older providers use public storage acknowledgements
                // without a hello. A removed private channel must not fall back to them.
                val frame = if (mainFrame || services.frameReplies) {
                    services.frame(script!!, data, reply, mainFrame) ?: return@addWebMessageListener
                } else null
                if (!write) {
                    if (frame != null) services.dispatch(frame, data)
                    return@addWebMessageListener
                }
                // Read here, not inside the coroutine: a private session can be left between the
                // message being accepted and the write running, and re-reading the mode then would
                // route a private script's value to the file the next normal session reads.
                val session = if (isPrivate()) store.privateSession else null
                inFlight++
                scope.launch {
                    try {
                        val commitSeq = try {
                            store.changeValueCommit(id, data.optString("operation"), data.optString("key"), data.opt("value"),
                                session = session, owner = frame)
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            0L
                        }
                        val ok = commitSeq != 0L
                        if (!closed) {
                            if (frame != null) services.answer(frame, requestId, ok, commitSeq = commitSeq)
                            else reply(reply, id, requestId, ok, commitSeq = commitSeq)
                        }
                    } finally {
                        inFlight--
                    }
                }
            }
            bridgeInstalled = true
        }
        refresh()
        // Two signals, one rebuild: the script list changes when a script is installed, enabled or
        // its source edited, and the program revision changes when the values a script is injected
        // with do — including a private GM write, which leaves every script equal.
        observer = scope.launch {
            kotlinx.coroutines.flow.combine(
                store.scripts,
                store.programs,
            ) { _: List<InstalledUserScript>, _: Long -> Unit }.collect { refresh() }
        }
    }

    /** Registration changes affect future documents. Already running page code needs a reload. */
    fun refresh() {
        if (closed || awaitingPopupContents) return
        val scripts = store.scripts.value.filter { it.enabled && it.metadata.supported }
        services.retain(scripts)
        // What is *installed* changed, not what the document *ran*: the status keeps describing the
        // page on screen, which is why it is derived from [runningIds] rather than from this list.
        publishStatus(_status.value.url.ifEmpty { view.url.orEmpty() })
        val ids = scripts.map { it.metadata.id }.toSet()
        builtValues.keys.retainAll(ids)
        var registrationDirty = false
        registrations.keys.filterNot { it in ids }.forEach { id ->
            registrations.remove(id)?.handler?.remove()
            registrationDirty = true
        }
        tokens.keys.retainAll(ids)
        identities.keys.retainAll(ids)
        scripts.forEach { script ->
            val id = script.metadata.id
            if (identities[id] != script.source) {
                tokens[id] = UUID.randomUUID().toString()
                identities[id] = script.source
            }
            if (runnableOn(script.metadata.needsBridge, documentStartSupported, bridgeInstalled)) {
                // A GM write updates one script's next-document values. Rebuilding every
                // installed program here copied and registered up to 12 MiB on each write, so the
                // change is detected per script: a private write leaves the script itself equal and
                // shows up only in the values it is injected with, which is why those are compared
                // too rather than trusting the script list to have changed.
                val values = store.valuesFor(id, isPrivate())
                if (registrations[id]?.script != script || builtValues[id] != values) {
                    builtValues[id] = values
                    registrations.remove(id)?.handler?.remove()
                    registrations[id] = Registration(script,
                        WebViewCompat.addDocumentStartJavaScript(view, program(script), setOf("*")))
                    registrationDirty = true
                }
            }
        }
        if (registrationDirty) afterRegistrationChange()
    }

    /**
     * Publishes what the document at [url] got, for a UI that otherwise has nothing to show.
     *
     * "Ran here" is the id set recorded for the document on screen, so a script installed or
     * enabled since that document loaded is counted as not matching instead. The counts below come
     * from what is installed right now, which is what those two describe.
     */
    private fun publishStatus(url: String) {
        val installed = store.scripts.value.filter { it.enabled && it.metadata.supported }
        // DOM-only scripts also run through onPageFinished on old providers. Registration still
        // requires document-start; the status describes both supported execution paths.
        fun runnable(script: InstalledUserScript): Boolean =
            executionSupported(script.metadata.needsBridge, documentStartSupported, bridgeInstalled)
        // Each installed script lands in exactly one bucket: it either cannot run at all, it ran
        // here, or it was not covered by this page's rules.
        val ready = installed.filter { runnable(it) }
        // Only enabled scripts still count: a script disabled after this document ran is no longer
        // something the browser is doing, even though the page still holds its code.
        val active = ready.filter { it.metadata.id in runningIds }
        val running = active.map { it.metadata.name }
        val status = UserScriptStatus(
            running = running,
            runningIds = active.mapTo(mutableSetOf()) { it.metadata.id },
            // Counted from the ids, not the names: two scripts may share a name.
            installedNotMatching = (ready.size - active.size).coerceAtLeast(0),
            // Every enable path already ANDs `supported` (see UserScriptStore), so an enabled
            // script is always a supported one; what can still hold it back is the runtime.
            unsupportedRuntime = installed.size - ready.size,
            incognito = isPrivate(),
            url = url,
        )
        // Only the transitions are worth a recomposition: the observer fires on every script edit,
        // and assigning an equal value would push a new state through Compose each time.
        if (status != _status.value) _status.value = status
    }

    /**
     * Remove native script handles before Chromium replaces the popup's contents.
     *
     * The window between this and [onPopupContentsAttached] is when the transport is in flight, and
     * registering a document-start script there would have it discarded by the replacement anyway.
     * If the transfer is abandoned the flag stays set, which is harmless: the only other caller is
     * [install], and a runtime in that state is one whose WebView is being torn down, where [close]
     * has already run and every entry point checks [closed] first.
     */
    fun prepareForPopup() {
        services.clear()
        awaitingPopupContents = true
        registrations.values.forEach { it.handler.remove() }
        registrations.clear()
    }

    fun onPopupContentsAttached() {
        awaitingPopupContents = false
        refresh()
        // The popup document begins when Chromium attaches its contents, which is here: the
        // registrations just rebuilt are the ones it can receive, and the load finished later must
        // not credit itself with a script registered after this. The status URL is the popup's own.
        val url = view.url.orEmpty()
        documentRegistrations = registrations.values.map {
            it.script.metadata.id to it.script.metadata.matchesUrl(url)
        }
        runningIds = emptySet()
        publishStatus(url)
    }

    /**
     * The document at [url] has loaded: record what it got, and inject the fallback when needed.
     *
     * This is the one place the running set is decided, because it is the only moment the document
     * on screen and the registrations for it are both known. Document-start registrations apply to
     * documents that load *after* them, so re-reading the store later would report scripts this page
     * never received.
     *
     * Old WebViews get DOM-only main-frame scripts here instead; no late privileged bridge.
     */
    fun onPageFinished(url: String) {
        if (closed) return
        runningIds = if (documentStartSupported) {
            // Registration and URL coverage were both decided when this document started. Neither a
            // new registration nor edited rules during the load can change what this page received.
            registeredFor(documentRegistrations)
        } else {
            val matching = store.scripts.value.filter {
                it.enabled && it.metadata.supported && !it.metadata.needsBridge && it.metadata.matchesUrl(url)
            }
            matching.forEach { view.evaluateJavascript(program(it), null) }
            matching.map { it.metadata.id }.toSet()
        }
        publishStatus(url)
    }

    /**
     * A new document is loading: record what it can receive, and clear what it has not.
     *
     * Called from the start of the load, which is the only moment the answer is knowable — a
     * registration made after this applies to a later document. Clearing the recorded set is what
     * keeps the previous page’s scripts from being reported for the page now loading.
     */
    fun onDocumentChanged(url: String) {
        if (closed) return
        services.clear()
        documentRegistrations = registrations.values.map {
            it.script.metadata.id to it.script.metadata.matchesUrl(url)
        }
        runningIds = emptySet()
        publishStatus(url)
    }

    private fun program(script: InstalledUserScript): String {
        val metadata = script.metadata
        val config = JSONObject()
            .put("id", metadata.id).put("name", metadata.name).put("namespace", metadata.namespace)
            .put("version", metadata.version).put("description", metadata.description)
            .put("browserVersion", runCatching { view.context.packageManager.getPackageInfo(view.context.packageName, 0).versionName }.getOrNull().orEmpty())
            .put("matches", JSONArray(metadata.matches)).put("includes", JSONArray(metadata.includes))
            .put("excludes", JSONArray(metadata.excludes)).put("excludeMatches", JSONArray(metadata.excludeMatches))
            .put("grants", JSONArray(metadata.grants)).put("noframes", metadata.noframes)
            .put("runAt", metadata.runAt).put("needsStorage", metadata.needsBridge)
            .put("privateReplies", bridgeInstalled).put("frameReplies", services.frameReplies)
            .put("needsPrivateReplies", metadata.needsModernBridge).put("receiver", UserScriptServices.receiver(metadata.id))
            .put("values", store.valuesFor(metadata.id, isPrivate())).put("token", tokens[metadata.id])
            .put("resources", JSONObject().also { obj -> script.resources.forEach { (name, resource) -> obj.put(name, resource.runtimeJson()) } })
            .put("bridge", if (bridgeInstalled) bridgeName else "")
            .put("meta", script.source.substringBefore("// ==/UserScript==") + "// ==/UserScript==")
        return source + "(" + config.toString() + ", " + userScriptFunction(script.requiredCode, script.source) +
            ");\n//# sourceURL=pure-userscript-" + metadata.id + ".js"
    }

    fun close() {
        if (closed) return
        closed = true
        services.close()
        observer?.cancel()
        registrations.values.forEach { it.handler.remove() }
        registrations.clear()
        if (bridgeInstalled) WebViewCompat.removeWebMessageListener(view, bridgeName)
        tokens.clear()
        identities.clear()
    }

    /**
     * Replies carry the script id and the request id only.
     *
     * The token authenticates messages *from* a script and must never travel back out. The
     * bridge object is exposed to the page's own scripts, which can attach their own
     * `message` listener, so echoing the token let a page read it and then replay it to write
     * that script's private storage. The runtime matches replies on the two ids instead — both
     * are already unique per document. A page can still forge a reply and settle a pending
     * write early, which costs the script a misleading promise but grants no storage access,
     * because every inbound message is still checked against the token.
     */
    private fun reply(proxy: JavaScriptReplyProxy, id: String, request: Int, ok: Boolean, error: String = "", commitSeq: Long = 0L) {
        val data = JSONObject().put("id", id).put("requestId", request).put("ok", ok)
        if (error.isNotEmpty()) data.put("error", error)
        if (ok && commitSeq > 0) data.put("commitSeq", commitSeq)
        runCatching { proxy.postMessage(data.toString()) }
    }

    private fun sameOrigin(first: Uri, second: Uri): Boolean {
        fun port(uri: Uri) = if (uri.port != -1) uri.port else if (uri.scheme == "https") 443 else 80
        return first.scheme in listOf("http", "https") && first.scheme == second.scheme &&
            first.host.equals(second.host, true) && port(first) == port(second)
    }

    internal companion object {
        /** Operations that queue a storage write and consume [MAX_PENDING_WRITES]. */
        private val WRITE_OPERATIONS = setOf("set", "delete", "setMany", "deleteMany")

        /** Pending storage writes across the page; other document messages never use this budget. */
        internal const val MAX_PENDING_WRITES = 32

        /** Whether this WebView can register the script at document-start. */
        internal fun runnableOn(needsStorage: Boolean, documentStart: Boolean, bridge: Boolean): Boolean =
            documentStart && (!needsStorage || bridge)

        /** Plain scripts also run through the page-finished fallback on older providers. */
        internal fun executionSupported(needsStorage: Boolean, documentStart: Boolean, bridge: Boolean): Boolean =
            !needsStorage || runnableOn(needsStorage, documentStart, bridge)

        /**
         * Which registered scripts this document actually received.
         *
         * [snapshot] pairs each registration id with whether its rules matched the document-start
         * URL. Both facts are frozen before the load: a later registration is absent, and later rule
         * edits cannot change the match result used when the page finishes.
         */
        internal fun registeredFor(snapshot: List<Pair<String, Boolean>>): Set<String> =
            snapshot.filter { it.second }.mapTo(mutableSetOf()) { it.first }
    }
}

/** API bindings stay in the parent scope so user declarations can shadow them. */
internal fun userScriptFunction(requiredCode: List<String>, source: String): String {
    val args = "GM, GM_info, GM_addStyle, GM_getValue, GM_setValue, GM_deleteValue, GM_listValues, GM_log, GM_openInTab, GM_getResourceText, GM_getResourceURL, GM_addElement, GM_xmlhttpRequest, GM_setClipboard, GM_registerMenuCommand, GM_unregisterMenuCommand, GM_getValues, GM_setValues, GM_deleteValues, GM_addValueChangeListener, GM_removeValueChangeListener, GM_download, GM_notification, unsafeWindow"
    // Keep downloaded source out of the bootstrap grammar. Only a matched invocation
    // compiles it, and the resulting function cannot capture bridge-local bindings.
    val body = "const {" + args + "} = api;\n" +
        "const window = api.__window || globalThis, self = window, top = window.top === window ? window : globalThis.top;\n" +
        "return (function() {\n" +
        requiredCode.joinToString("\n;\n") + "\n;\n" + source + "\n}).call(api.__window || this);"
    return "(function(compile) { return function(api) { return compile('api', " +
        JSONObject.quote(body) + ").call(this, api); }; })(Function)"
}
