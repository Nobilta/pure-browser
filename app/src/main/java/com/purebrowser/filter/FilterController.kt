package com.purebrowser.filter

import android.content.Context
import android.webkit.WebResourceRequest
import androidx.core.content.edit
import com.purebrowser.core.ResourceType
import com.purebrowser.core.classifyResourceType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Owns the process-wide native ad-blocking engine.
 *
 * Rule lists are parsed off the UI thread. Rebuilding uses a read/write lock so a WebView
 * worker never races a native handle being freed, while normal request checks only take a
 * short read lock around the JNI call. Preset subscriptions, custom subscriptions and
 * hand-written rules share the same engine.
 */
class FilterController(
    private val appContext: Context,
    /** Debounce for rebuilds; tests pass 0 instead of waiting out the real coalescing window. */
    private val rebuildDebounceMs: Long = 80,
    internal val engineFactory: () -> NativeFilter? = NativeFilter::createOrNull,
) {

    private val _blockedCount = MutableStateFlow(0)
    private val closed = AtomicBoolean(false)
    private val rebuildGeneration = AtomicLong(0)
    private val lock = ReentrantReadWriteLock()
    private val rebuildScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = appContext.getSharedPreferences("filter_settings", Context.MODE_PRIVATE)
    private val _enabled = MutableStateFlow(initialEnabled())

    private fun initialEnabled(): Boolean {
        if (prefs.contains("enabled")) return prefs.getBoolean("enabled", false)
        // Older installations could use the previous default without ever writing the switch.
        val previousInstall = prefs.contains("subscriptions_manifest") ||
            File(appContext.filesDir, "filter_subscriptions/subscriptions.json").isFile ||
            appContext.getSharedPreferences("custom_filters", Context.MODE_PRIVATE).contains("lists")
        prefs.edit { putBoolean("enabled", previousInstall) }
        return previousInstall
    }

    private val _refusedCount = MutableStateFlow(0)
    private val firstBuild = CompletableDeferred<Unit>()
    val isReady: Boolean get() = !_enabled.value || firstBuild.isCompleted
    suspend fun awaitReady() { if (!isReady) firstBuild.await() }

    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    /** Rules refused because the loaded subscriptions together exceed the engine's capacity. */
    val refusedCount: StateFlow<Int> = _refusedCount.asStateFlow()
    /** Requests blocked for the current page; observable so an open menu refreshes. */
    val blockedCount: StateFlow<Int> = _blockedCount.asStateFlow()

    private data class PendingSnapshot(val payloads: List<String>, val names: List<String>)
    private sealed interface BuildOutcome {
        data object Cleared : BuildOutcome
        data class Built(val engine: NativeFilter, val sources: List<Pair<String, String>>) : BuildOutcome
        data object Failed : BuildOutcome
    }

    @Volatile private var pendingSnapshot = PendingSnapshot(emptyList(), emptyList())
    private var activeSources: List<Pair<String, String>> = emptyList()
    private var filter: NativeFilter? = null

    fun resetPageCount() {
        _blockedCount.value = 0
    }

    fun setEnabled(value: Boolean) {
        prefs.edit { putBoolean("enabled", value) }
        _enabled.value = value
    }

    /** Publish the switch only after a grouped settings import has committed it. */
    internal fun reloadEnabledPreference() {
        _enabled.value = prefs.getBoolean("enabled", false)
    }

    /** An unchanged conditional refresh needs no new native index. */
    internal fun usesSnapshot(sources: List<Pair<String, String>>): Boolean =
        firstBuild.isCompleted && lock.read { activeSources == sources }

    /** Every enabled subscription participates in the same atomic engine snapshot. */
    fun replaceLists(rules: List<String>, names: List<String> = emptyList()): Job? {
        if (closed.get()) return null
        val sizes = rules.map { utf8Bytes(it) }
        if (rules.size > FilterListFormat.MAX_LISTS || sizes.any { it > FilterListFormat.MAX_BYTES } ||
            sizes.sum() > FilterListFormat.MAX_TOTAL_BYTES) {
            // Subscriptions can hand us a configuration the native engine must refuse. Readiness is
            // about having attempted the first build, not about that configuration being accepted;
            // otherwise navigation waits forever for an engine that will never exist.
            firstBuild.complete(Unit)
            return null
        }
        pendingSnapshot = PendingSnapshot(rules.toList(), names.toList())
        return scheduleRebuild()
    }

    data class Explanation(val blocking: Pair<String, String>?, val exception: Pair<String, String>?)

    /** Re-evaluate with the current loaded lists. Called only when a user asks for details. */
    fun explain(url: String, document: String, type: ResourceType): Explanation {
        val sources = lock.read { activeSources }
        if (sources.isEmpty()) return Explanation(null, null)
        // The explicit diagnostic parser sees all loaded sources together so a $badfilter
        // from one subscription disables its equivalent rule from another.
        val combined = sources.joinToString("\n") { it.second }
        val (blockingRule, exceptionRule) = NativeFilter.explainList(combined, url, document, type)
        fun sourceFor(rule: String?): Pair<String, String>? {
            if (rule == null) return null
            val source = sources.firstOrNull { (_, text) -> text.lineSequence().any { it.trim() == rule } } ?: return null
            return source.first to rule
        }
        return Explanation(sourceFor(blockingRule), sourceFor(exceptionRule))
    }

    fun cosmeticCss(url: String, siteEnabled: Boolean = true, topUrl: String = ""): String =
        if (_enabled.value && siteEnabled) lock.read { filter?.cosmeticCss(url, topUrl).orEmpty() } else ""

    fun cosmeticScriptlets(url: String, siteEnabled: Boolean = true, topUrl: String = ""): String =
        if (_enabled.value && siteEnabled) lock.read { filter?.cosmeticScriptlets(url, topUrl).orEmpty() } else ""

    fun cosmeticProcedural(url: String, siteEnabled: Boolean = true, topUrl: String = ""): String =
        if (_enabled.value && siteEnabled) lock.read { filter?.cosmeticProcedural(url, topUrl).orEmpty() } else ""

    fun cleanUrl(
        requestUrl: String,
        documentUrl: String,
        siteEnabled: Boolean = true,
        type: ResourceType = ResourceType.DOCUMENT,
    ): String? {
        if (!_enabled.value || !siteEnabled) return null
        if (requestUrl.length > MAX_URL_LENGTH || documentUrl.length > MAX_URL_LENGTH) return null
        return lock.read { filter?.cleanUrl(requestUrl, documentUrl, type) }
    }

    enum class FilterAction(val code: Int) {
        ALLOW(0),
        BLOCK(1),
        NOOP_JS(2),
        NOOP_TEXT(3),
        NOOP_CSS(4),
        NOOP_HTML(5),
        PIXEL_GIF(6),
        PIXEL_PNG_2X2(7),
        NOOP_JSON(8),
        NOOP_VAST_3(9),
        PIXEL_PNG_3X2(10),
        PIXEL_PNG_32X32(11),
        NOOP_VAST_2(12),
        NOOP_VAST_4(13),
        NOOP_VMAP_1(14);

        companion object {
            fun fromCode(code: Int): FilterAction = entries.firstOrNull { it.code == code } ?: ALLOW
        }
    }

    fun evaluate(
        request: WebResourceRequest,
        documentUrl: String,
        siteEnabled: Boolean = true,
        type: ResourceType = classifyResourceType(request),
        countForPage: Boolean = true,
    ): FilterAction {
        if (!_enabled.value || !siteEnabled || request.isForMainFrame) return FilterAction.ALLOW
        val requestUrl = request.url.toString()
        if (requestUrl.length > MAX_URL_LENGTH || documentUrl.length > MAX_URL_LENGTH) return FilterAction.ALLOW
        val code = lock.read { filter?.matchAction(requestUrl, documentUrl, type) ?: 0 }
        val action = FilterAction.fromCode(code)
        if (action != FilterAction.ALLOW && countForPage) _blockedCount.update { it + 1 }
        return action
    }

    fun stubResponse(action: FilterAction): android.webkit.WebResourceResponse? {
        val headers = mapOf(
            "Cache-Control" to "no-store",
            "Access-Control-Allow-Origin" to "*",
        )
        fun text(mime: String, body: String) = android.webkit.WebResourceResponse(
            mime, "UTF-8", 200, "OK", headers, java.io.ByteArrayInputStream(body.toByteArray(Charsets.UTF_8)),
        )
        fun binary(mime: String, bytes: ByteArray) = android.webkit.WebResourceResponse(
            mime, null, 200, "OK", headers, java.io.ByteArrayInputStream(bytes),
        )
        return when (action) {
            FilterAction.ALLOW, FilterAction.BLOCK -> null
            FilterAction.NOOP_JS -> text("application/javascript", "(()=>{})();")
            FilterAction.NOOP_TEXT -> text("text/plain", "")
            FilterAction.NOOP_CSS -> text("text/css", "")
            FilterAction.NOOP_HTML -> text("text/html", "<!doctype html><html><body></body></html>")
            FilterAction.PIXEL_GIF -> binary("image/gif", TRANSPARENT_GIF_1X1)
            FilterAction.PIXEL_PNG_2X2 -> binary("image/png", TRANSPARENT_PNG_2X2)
            FilterAction.PIXEL_PNG_3X2 -> binary("image/png", TRANSPARENT_PNG_3X2)
            FilterAction.PIXEL_PNG_32X32 -> binary("image/png", TRANSPARENT_PNG_32X32)
            FilterAction.NOOP_JSON -> text("application/json", "{}")
            FilterAction.NOOP_VAST_2 -> text("text/xml", "<VAST version=\"2.0\"/>")
            FilterAction.NOOP_VAST_3 -> text("text/xml", "<VAST version=\"3.0\"/>")
            FilterAction.NOOP_VAST_4 -> text("text/xml", "<VAST version=\"4.0\"/>")
            FilterAction.NOOP_VMAP_1 -> text("text/xml", """<vmap:VMAP xmlns:vmap="http://www.iab.net/videosuite/vmap" version="1.0"/>""")
        }
    }

    fun shouldBlock(request: WebResourceRequest, documentUrl: String, siteEnabled: Boolean = true,
        type: ResourceType = classifyResourceType(request), countForPage: Boolean = true): Boolean =
        evaluate(request, documentUrl, siteEnabled, type, countForPage) != FilterAction.ALLOW

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        rebuildGeneration.incrementAndGet()
        rebuildScope.cancel()
        firstBuild.complete(Unit)
        val old = lock.write {
            val previous = filter
            filter = null
            _refusedCount.value = 0
            activeSources = emptyList()
            previous
        }
        old?.close()
    }

    /** Schedules a snapshot rebuild; only the newest snapshot may replace the live engine. */
    private fun scheduleRebuild(): Job? {
        if (closed.get()) return null
        val generation = rebuildGeneration.incrementAndGet()
        // The first build is what the first navigation waits for, and there is nothing to
        // coalesce yet; later builds keep the window so rapid toggles parse once.
        val firstBuildPending = !firstBuild.isCompleted
        return rebuildScope.launch {
            if (!firstBuildPending) delay(rebuildDebounceMs)
            if (generation != rebuildGeneration.get()) return@launch
            val pending = pendingSnapshot
            val outcome = try {
                buildEngine(pending.payloads, pending.names)
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                android.util.Log.w("FilterController", "Filter engine build failed", error)
                BuildOutcome.Failed
            }

            if (closed.get() || generation != rebuildGeneration.get()) {
                if (outcome is BuildOutcome.Built) outcome.engine.close()
                return@launch
            }

            val discarded = lock.write {
                if (closed.get() || generation != rebuildGeneration.get()) {
                    return@write (outcome as? BuildOutcome.Built)?.engine
                }
                when (outcome) {
                    BuildOutcome.Failed -> {
                        // Preserve the previous working engine and its matching activeSources on an
                        // unexpected rebuild failure while still completing the first-build gate.
                        firstBuild.complete(Unit)
                        null
                    }
                    BuildOutcome.Cleared -> {
                        val old = filter
                        filter = null
                        _refusedCount.value = 0
                        activeSources = emptyList()
                        firstBuild.complete(Unit)
                        old
                    }
                    is BuildOutcome.Built -> {
                        val old = filter
                        filter = outcome.engine
                        _refusedCount.value = outcome.engine.refusedRuleCount
                        activeSources = outcome.sources
                        firstBuild.complete(Unit)
                        old
                    }
                }
            }
            // Acquiring the write lock waited for every old reader. No future reader can
            // see the detached handle, so destruction need not stall new requests.
            discarded?.close()
        }
    }

    private fun buildEngine(
        lists: List<String>,
        names: List<String>,
    ): BuildOutcome {
        if (lists.isEmpty()) {
            return BuildOutcome.Cleared
        }
        val next = engineFactory() ?: return BuildOutcome.Failed
        try {
            lists.forEachIndexed { index, rules ->
                if (rules.isNotBlank()) {
                    val added = next.addList(rules)
                    if (added < 0) {
                        android.util.Log.w(
                            "FilterController",
                            "Refused filter list ${names.getOrNull(index) ?: "List ${index + 1}"}",
                        )
                        next.close()
                        return BuildOutcome.Failed
                    }
                }
            }
            val sources = lists.mapIndexed { index, text -> (names.getOrNull(index) ?: "List ${index + 1}") to text }
            return BuildOutcome.Built(next, sources)
        } catch (error: Throwable) {
            next.close()
            throw error
        }
    }

    companion object {
        const val MAX_URL_LENGTH = 8_192
        private val TRANSPARENT_GIF_1X1 = byteArrayOf(
            0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0x01, 0x00, 0x01, 0x00, 0x80.toByte(), 0x00, 0x00,
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x00, 0x00, 0x00, 0x21, 0xF9.toByte(), 0x04,
            0x01, 0x00, 0x00, 0x00, 0x00, 0x2C, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
            0x02, 0x02, 0x44, 0x01, 0x00, 0x3B,
        )
        // Transparent RGBA PNGs. Decode once, then serve the same bytes for each request.
        private val TRANSPARENT_PNG_2X2 = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAYAAABytg0kAAAAC0lEQVR42mNgQAcAABIAAeRVjecAAAAASUVORK5CYII=",
        )
        private val TRANSPARENT_PNG_3X2 = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAMAAAACCAYAAACddGYaAAAAC0lEQVR42mNgwAUAABoAAS+Yl6YAAAAASUVORK5CYII=",
        )
        private val TRANSPARENT_PNG_32X32 = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAACAAAAAgCAYAAABzenr0AAAAGklEQVR42u3BAQEAAACCIP+vbkhAAQAAAO8GECAAAcm1w7EAAAAASUVORK5CYII=",
        )

        /** UTF-8 size without copying the text; the list caps are byte budgets, not character counts. */
        fun utf8Bytes(text: String): Long {
            var bytes = 0L
            var index = 0
            while (index < text.length) {
                val codePoint = text.codePointAt(index)
                bytes += when {
                    codePoint < 0x80 -> 1
                    codePoint < 0x800 -> 2
                    codePoint in 0xD800..0xDFFF -> 1 // UTF-8 encoder replaces an unpaired surrogate with ?
                    codePoint < 0x10000 -> 3
                    else -> 4
                }
                index += Character.charCount(codePoint)
            }
            return bytes
        }
    }
}
