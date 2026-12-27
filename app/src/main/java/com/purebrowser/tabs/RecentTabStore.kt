package com.purebrowser.tabs

/**
 * Main-thread store for inactive pages. The active page never counts as an entry.
 *
 * Retention is deliberately unbounded: how much memory parked pages cost should follow how
 * many tabs the user actually opened, not a fixed slot count. Memory is bounded by eviction
 * instead — [evictOldestId] drops the least recently parked page, which the owner calls when the
 * allocator runs out or the system reports pressure. `take`/`put` refresh an entry's position,
 * so the order is least-recently-parked first.
 */
class RecentTabStore<T>(private val dispose: (T) -> Unit) {
    private val entries = linkedMapOf<String, T>()

    val ids: Set<String> get() = entries.keys.toSet()
    val size: Int get() = entries.size

    fun take(id: String): T? = entries.remove(id)

    /** Reads an entry without disturbing its position; null when the tab is not parked. */
    fun peek(id: String): T? = entries[id]

    /** Finds the first parked id matching [predicate] without altering retention order. */
    fun idOf(predicate: (T) -> Boolean): String? = entries.entries.firstOrNull { predicate(it.value) }?.key

    fun put(id: String, value: T) {
        entries.remove(id)?.let(dispose)
        entries[id] = value
    }

    fun remove(id: String) { entries.remove(id)?.let(dispose) }

    /** Removes matching entries and returns their ids so owners can clear per-tab state too. */
    fun removeWhere(predicate: (T) -> Boolean): Set<String> {
        val ids = entries.filterValues(predicate).keys.toList()
        ids.forEach(::remove)
        return ids.toSet()
    }

    fun retain(ids: Set<String>) { (entries.keys - ids).forEach(::remove) }

    fun clear() { val old = entries.values.toList(); entries.clear(); old.forEach(dispose) }

    /** Drops the least recently parked page and names it, so the owner can clear its state. */
    fun evictOldestId(): String? {
        val id = entries.keys.firstOrNull() ?: return null
        entries.remove(id)?.let(dispose)
        return id
    }
}
