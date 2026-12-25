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
        var blocking: Pair<String, String>? = null
        var exception: Pair<String, String>? = null
        for ((name, text) in sources) {
            val (hit, allow) = NativeFilter.explainList(text, url, document, type)
            if (blocking == null && hit != null) blocking = name to hit
            if (exception == null && allow != null) exception = name to allow
        }
        return Explanation(blocking, exception)
    }

    fun cosmeticCss(url: String, siteEnabled: Boolean = true): String =
        if (_enabled.value && siteEnabled) lock.read { filter?.cosmeticCss(url).orEmpty() } else ""

    fun shouldBlock(request: WebResourceRequest, documentUrl: String, siteEnabled: Boolean = true,
        type: ResourceType = classifyResourceType(request), countForPage: Boolean = true): Boolean {
        if (!_enabled.value || !siteEnabled || request.isForMainFrame) return false
        val requestUrl = request.url.toString()
        if (requestUrl.length > MAX_URL_LENGTH || documentUrl.length > MAX_URL_LENGTH) return false
        val hit = lock.read {
            filter?.shouldBlock(requestUrl, documentUrl, type) ?: false
        }
        if (hit && countForPage) _blockedCount.update { it + 1 }
        return hit
    }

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
