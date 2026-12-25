package com.purebrowser.data

/**
 * The visits made during one private session, held in memory and nowhere else.
 *
 * A private session's pages stay listable while the session lasts and must not exist
 * afterwards, so this mirrors the part of [HistoryManager] the history panel and the recorder
 * use, without a database behind it. Nothing here is exported, imported or migrated: the
 * session owns the list and drops it.
 */
class PrivateHistoryStore {

    private val entries = mutableListOf<HistoryEntry>()
    // Never reused, so an id stays unique for the whole session even across a clear.
    private var nextId = 1L

    /** Adds a visit, coalescing repeated visits to the same URL into one row. */
    @Synchronized
    fun addHistory(title: String, url: String): Long {
        val cleanUrl = url.trim()
        if (cleanUrl.isEmpty() || cleanUrl.length > SqlLike.MAX_URL_LENGTH) return -1L
        val cleanTitle = title.trim().take(SqlLike.MAX_TITLE_LENGTH).ifBlank { cleanUrl }
        val now = System.currentTimeMillis()
        val index = entries.indexOfFirst { it.url == cleanUrl }
        if (index < 0) {
            val id = nextId++
            entries.add(HistoryEntry(id = id, title = cleanTitle, url = cleanUrl, visitTime = now, visitCount = 1))
            return id
        }
        val existing = entries[index]
        entries[index] = existing.copy(title = cleanTitle, visitTime = now, visitCount = existing.visitCount + 1)
        return existing.id
    }

    /** Gets all history entries, ordered by visit time descending; 0 means no limit. */
    @Synchronized
    fun getAllHistory(limit: Int = 0, offset: Int = 0): List<HistoryEntry> {
        if (limit < 0 || offset < 0) return emptyList()
        val ordered = ordered()
        return if (limit == 0) ordered.drop(offset) else ordered.drop(offset).take(limit)
    }

    /** Searches history by title or URL with literal substring matching and a hard cap. */
    @Synchronized
    fun searchHistory(query: String, limit: Int = DEFAULT_SEARCH_LIMIT, offset: Int = 0): List<HistoryEntry> {
        if (query.isBlank() || limit <= 0 || offset < 0) return emptyList()
        // The escaped SQL pattern is a plain substring, so `%` and `_` match themselves.
        val needle = query.trim().take(SqlLike.MAX_QUERY_LENGTH)
        return ordered()
            .filter { it.title.contains(needle, ignoreCase = true) || it.url.contains(needle, ignoreCase = true) }
            .drop(offset)
            .take(limit.coerceAtMost(SqlLike.MAX_RESULTS))
    }

    @Synchronized
    fun removeHistory(ids: Set<Long>) {
        entries.removeAll { it.id in ids }
    }

    @Synchronized
    fun clearAll() {
        entries.clear()
    }

    private fun ordered(): List<HistoryEntry> =
        entries.sortedWith(compareByDescending<HistoryEntry> { it.visitTime }.thenByDescending { it.id })

    private companion object { const val DEFAULT_SEARCH_LIMIT = 50 }
}
