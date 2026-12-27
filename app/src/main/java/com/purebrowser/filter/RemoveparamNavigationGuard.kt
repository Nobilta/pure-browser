package com.purebrowser.filter

/**
 * Bounded per-tab bounce-loop guard for `$removeparam` navigation rewrites.
 *
 * Non-gesture navigations (redirects or script-driven reloads) that land on a URL already
 * produced by `$removeparam` on the same tab within [windowMs] are passed through untouched
 * so a server that unconditionally re-attaches a stripped parameter cannot trap the tab.
 */
internal class RemoveparamNavigationGuard(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val maxTabs: Int = MAX_TABS,
    private val maxEntriesPerTab: Int = MAX_ENTRIES_PER_TAB,
) {
    private val byTab = LinkedHashMap<String, LinkedHashMap<String, Long>>(16, 0.75f, true)

    /**
     * Returns true if rewriting to [cleanedUrl] should proceed (and records it), or false if
     * this non-gesture navigation looks like a redirect/script bounce loop.
     */
    fun shouldRewrite(tabId: String, cleanedUrl: String, hasGesture: Boolean, nowMs: Long): Boolean {
        val existing = byTab[tabId]
        existing?.entries?.removeAll { nowMs - it.value >= windowMs }
        if (!hasGesture && existing != null && cleanedUrl in existing) {
            return false
        }
        val tabHistory = byTab.getOrPut(tabId) { LinkedHashMap() }
        tabHistory.remove(cleanedUrl)
        tabHistory[cleanedUrl] = nowMs
        while (tabHistory.size > maxEntriesPerTab) {
            tabHistory.entries.iterator().let { it.next(); it.remove() }
        }
        if (byTab.size > maxTabs) {
            byTab.entries.removeAll { (_, entries) ->
                entries.entries.removeAll { nowMs - it.value >= windowMs }
                entries.isEmpty()
            }
            while (byTab.size > maxTabs) {
                byTab.entries.iterator().let { it.next(); it.remove() }
            }
        }
        return true
    }

    fun onTabClosed(tabId: String) {
        byTab.remove(tabId)
    }

    fun clear() {
        byTab.clear()
    }

    internal fun trackedTabCount(): Int = byTab.size

    companion object {
        const val DEFAULT_WINDOW_MS = 5_000L
        const val MAX_TABS = 32
        const val MAX_ENTRIES_PER_TAB = 4
    }
}
