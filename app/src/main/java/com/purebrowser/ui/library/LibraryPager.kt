package com.purebrowser.ui.library

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.purebrowser.data.SqlLike
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One bounded SQL page at a time; replacing a query also invalidates its pending result. */
class LibraryPager<T>(
    private val scope: CoroutineScope,
    private val key: (T) -> Long,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val fetch: suspend (query: String, limit: Int, offset: Int) -> List<T>,
) {
    var query by mutableStateOf("")
        private set
    var entries by mutableStateOf<List<T>>(emptyList())
        private set
    var loading by mutableStateOf(false)
        private set
    var hasMore by mutableStateOf(false)
        private set
    var error by mutableStateOf(false)
        private set
    private var job: Job? = null
    private var generation = 0L
    private var nextOffset = 0
    private var retryFromStart = false
    private var retryPageSize = PAGE_SIZE

    fun search(value: String) {
        query = value.take(256)
        entries = emptyList()
        hasMore = false
        nextOffset = 0
        load(reset = true, debounce = query.isNotBlank())
    }

    fun refresh() = load(reset = true)

    /** Re-read the loaded window after its order changes, without collapsing it to one page. */
    fun reloadLoadedPrefix() = load(reset = true, pageSize = entries.size.coerceAtLeast(PAGE_SIZE))

    /** Invalidate an in-flight page before changing the order of its prefix. */
    fun pauseLoading() {
        ++generation
        job?.cancel()
        loading = false
    }

    fun replaceLoaded(entries: List<T>, hasMore: Boolean, query: String? = null) {
        pauseLoading()
        if (query != null) this.query = query.take(256)
        this.entries = entries.distinctBy(key)
        this.hasMore = hasMore
        nextOffset = this.entries.size
        error = false
        retryFromStart = false
    }

    fun loadMore() {
        if (!loading && (hasMore || error)) {
            val reset = error && retryFromStart
            load(reset = reset, pageSize = if (reset) retryPageSize else PAGE_SIZE)
        }
    }

    /** A refreshed search prefix may span several bounded queries plus the hasMore row. */
    internal suspend fun readWindow(query: String, limit: Int, offset: Int): List<T> {
        if (query.isBlank() || limit <= SqlLike.MAX_RESULTS) return fetch(query, limit, offset)
        return buildList {
            while (size < limit) {
                val count = minOf(limit - size, SqlLike.MAX_RESULTS)
                val rows = fetch(query, count, offset + size)
                addAll(rows)
                if (rows.size < count) break
            }
        }
    }

    private fun load(reset: Boolean, debounce: Boolean = false, pageSize: Int = PAGE_SIZE) {
        val request = ++generation
        job?.cancel()
        val currentQuery = query
        val offset = if (reset) 0 else nextOffset
        if (reset) retryPageSize = pageSize
        loading = true
        error = false
        job = scope.launch {
            try {
                if (debounce) delay(150)
                val page = withContext(ioDispatcher) { readWindow(currentQuery, pageSize + 1, offset) }
                if (request == generation) {
                    entries = (if (reset) page.take(pageSize) else entries + page.take(pageSize)).distinctBy(key)
                    hasMore = page.size > pageSize
                    nextOffset = offset + minOf(page.size, pageSize)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (request == generation) {
                    error = true
                    retryFromStart = reset
                }
            } finally {
                if (request == generation) loading = false
            }
        }
    }

    private companion object { const val PAGE_SIZE = 50 }
}
