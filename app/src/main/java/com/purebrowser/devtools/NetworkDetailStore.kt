package com.purebrowser.devtools

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Network details and bodies for one tab.
 *
 * The list itself lives in [com.purebrowser.core.NetworkLogStore]; this store only holds the
 * expensive parts. Bodies are charged against [DevToolsBudgets.BODY_CACHE_BYTES_PER_TAB] and
 * older bodies are replaced by an "evicted" state while their overview and headers stay
 * readable. Removing a record frees its body at once.
 */
internal class NetworkDetailStore {
    private val lock = Any()
    private val details = LinkedHashMap<Long, NetworkRequestDetail>()
    private val chargedBytes = HashMap<Long, Long>()
    private var totalBodyBytes = 0L
    private var visible = false
    private var scheduled = false
    private val handler = Handler(Looper.getMainLooper())
    private val mutableRevision = MutableStateFlow(0L)
    val revision = mutableRevision.asStateFlow()
    private val publish = Runnable {
        synchronized(lock) {
            scheduled = false
            if (visible) mutableRevision.value++
        }
    }

    fun setVisible(value: Boolean) = synchronized(lock) {
        visible = value
        handler.removeCallbacks(publish)
        scheduled = false
        if (visible) mutableRevision.value++
    }

    fun clear() = synchronized(lock) {
        details.clear()
        chargedBytes.clear()
        totalBodyBytes = 0L
        handler.removeCallbacks(publish)
        scheduled = false
        mutableRevision.value++
    }

    fun put(detail: NetworkRequestDetail) = synchronized(lock) {
        details[detail.id] = detail
        reweigh(detail.id)
        trimBodies()
        schedule()
    }

    fun update(id: Long, transform: (NetworkRequestDetail) -> NetworkRequestDetail) = synchronized(lock) {
        val existing = details[id] ?: return@synchronized
        details[id] = transform(existing)
        reweigh(id)
        trimBodies()
        schedule()
    }

    fun updateAll(transform: (NetworkRequestDetail) -> NetworkRequestDetail) = synchronized(lock) {
        var changed = false
        for ((id, detail) in details) {
            val updated = transform(detail)
            if (updated !== detail) {
                details[id] = updated
                reweigh(id)
                changed = true
            }
        }
        if (changed) {
            trimBodies()
            schedule()
        }
    }

    /**
     * Stop leaves in-flight page-script reads without a final body event; end both their detail
     * records and partial body previews together so list and detail share one terminal state.
     * Bodies that already finished keep their exact state and reason. Stopping capture is not
     * page network failure or request cancellation, so failed/cancelled flags stay false.
     */
    fun abortCollecting(entries: List<com.purebrowser.core.NetworkRequestLog> = emptyList()) = synchronized(lock) {
        val byId = entries.associateBy { it.id }
        var changed = false
        for ((id, detail) in details) {
            if (detail.source != NetworkSource.PAGE_SCRIPT || detail.completed) continue
            val entry = byId[id]
            details[id] = detail.copy(
                completed = true,
                captureStopped = true,
                durationMs = detail.durationMs ?: entry?.durationMs,
                sizeBytes = detail.sizeBytes ?: entry?.sizeBytes,
                requestBody = stopBody(detail.requestBody),
                responseBody = stopBody(detail.responseBody),
            )
            reweigh(id)
            changed = true
        }
        if (changed) {
            trimBodies()
            schedule()
        }
    }

    private fun stopBody(body: BodyPreview): BodyPreview = when {
        body.state == BodyState.COLLECTING -> body.copy(state = BodyState.TRUNCATED, reason = BodyReason.CAPTURE_STOPPED)
        body.state == BodyState.NOT_COLLECTED &&
            (body.reason == BodyReason.NOT_ATTEMPTED || body.reason == BodyReason.NONE) ->
            body.copy(reason = BodyReason.CAPTURE_STOPPED)
        else -> body
    }

    fun remove(id: Long) = synchronized(lock) {
        details.remove(id)
        totalBodyBytes -= chargedBytes.remove(id) ?: 0L
        if (totalBodyBytes < 0L) totalBodyBytes = 0L
        schedule()
    }

    fun get(id: Long): NetworkRequestDetail? = synchronized(lock) { details[id] }

    fun snapshot(): List<NetworkRequestDetail> = synchronized(lock) { details.values.toList() }

    private fun schedule() {
        if (visible && !scheduled) {
            scheduled = true
            handler.postDelayed(publish, 150)
        }
    }

    private fun reweigh(id: Long) {
        val detail = details[id] ?: return
        val previous = chargedBytes[id] ?: 0L
        val next = charged(detail.requestBody) + charged(detail.responseBody)
        chargedBytes[id] = next
        totalBodyBytes += next - previous
        if (totalBodyBytes < 0L) totalBodyBytes = 0L
    }

    private fun charged(body: BodyPreview): Long = when (body.state) {
        // These states keep no preview text; a binary size or an unsupported reason is
        // diagnostic metadata, not something the cache has to account for.
        BodyState.EVICTED, BodyState.UNAVAILABLE, BodyState.NOT_COLLECTED,
        BodyState.FAILED, BodyState.EMPTY -> 0L
        else -> maxOf(body.bytes.coerceAtLeast(0L), body.text.length.toLong() * Char.SIZE_BYTES)
    }

    private fun trimBodies() {
        if (totalBodyBytes <= DevToolsBudgets.BODY_CACHE_BYTES_PER_TAB) return
        for (id in details.keys.toList()) {
            if (totalBodyBytes <= DevToolsBudgets.BODY_CACHE_BYTES_PER_TAB) return
            val candidate = details[id] ?: continue
            val request = candidate.requestBody
            val response = candidate.responseBody
            val evictRequest = charged(request) > 0
            val evictResponse = charged(response) > 0
            if (!evictRequest && !evictResponse) continue
            details[id] = candidate.copy(
                requestBody = if (evictRequest) evictedPreview(request) else request,
                responseBody = if (evictResponse) evictedPreview(response) else response,
            )
            reweigh(id)
        }
    }

    private fun evictedPreview(body: BodyPreview): BodyPreview = body.copy(
        state = BodyState.EVICTED,
        text = "",
        bytes = 0,
        chars = 0,
        reason = BodyReason.EVICTED,
    )
}
