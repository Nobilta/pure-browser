package com.purebrowser.filter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoveparamNavigationGuardTest {
    @Test fun blocksNonGestureBounceWithinWindowAndAllowsGestureOrExpiredRetry() {
        val guard = RemoveparamNavigationGuard(windowMs = 5_000L)
        assertTrue(guard.shouldRewrite("tab-1", "https://shop.example/p?id=1", hasGesture = false, nowMs = 1_000L))
        // Immediate non-gesture bounce to the same cleaned URL is suppressed.
        assertFalse(guard.shouldRewrite("tab-1", "https://shop.example/p?id=1", hasGesture = false, nowMs = 2_000L))
        // Explicit user gesture still cleans.
        assertTrue(guard.shouldRewrite("tab-1", "https://shop.example/p?id=1", hasGesture = true, nowMs = 2_500L))
        // After the 5s window expires, non-gesture cleaning works again.
        assertTrue(guard.shouldRewrite("tab-1", "https://shop.example/p?id=1", hasGesture = false, nowMs = 8_000L))
    }

    @Test fun evictsOldestTabByLruWithoutWipingActiveTabsAndCleansClosedTabs() {
        val guard = RemoveparamNavigationGuard(windowMs = 5_000L, maxTabs = 2, maxEntriesPerTab = 2)
        assertTrue(guard.shouldRewrite("tab-1", "https://a.example/1", hasGesture = false, nowMs = 1_000L))
        assertTrue(guard.shouldRewrite("tab-2", "https://b.example/1", hasGesture = false, nowMs = 1_100L))
        // Touch tab-1 so tab-2 becomes least recently used.
        assertFalse(guard.shouldRewrite("tab-1", "https://a.example/1", hasGesture = false, nowMs = 1_200L))
        assertTrue(guard.shouldRewrite("tab-3", "https://c.example/1", hasGesture = false, nowMs = 1_300L))
        assertEquals(2, guard.trackedTabCount())
        // tab-1 is still guarded; tab-2 was evicted.
        assertFalse(guard.shouldRewrite("tab-1", "https://a.example/1", hasGesture = false, nowMs = 1_400L))
        guard.onTabClosed("tab-1")
        assertEquals(1, guard.trackedTabCount())
        assertTrue(guard.shouldRewrite("tab-1", "https://a.example/1", hasGesture = false, nowMs = 1_500L))
    }

    @Test fun isolatesTabsEvictsOldestEntryPerTabAndClearsAllState() {
        val guard = RemoveparamNavigationGuard(windowMs = 5_000L, maxTabs = 4, maxEntriesPerTab = 2)
        // Distinct URLs on the same tab do not block each other.
        assertTrue(guard.shouldRewrite("tab-1", "https://shop.example/a", hasGesture = false, nowMs = 1_000L))
        assertTrue(guard.shouldRewrite("tab-1", "https://shop.example/b", hasGesture = false, nowMs = 1_100L))
        // Cross-tab isolation: same URL on another tab is still rewritten.
        assertTrue(guard.shouldRewrite("tab-2", "https://shop.example/a", hasGesture = false, nowMs = 1_150L))
        // Third URL on tab-1 evicts its oldest entry (/a) while keeping /b guarded.
        assertTrue(guard.shouldRewrite("tab-1", "https://shop.example/c", hasGesture = false, nowMs = 1_200L))
        assertFalse(guard.shouldRewrite("tab-1", "https://shop.example/b", hasGesture = false, nowMs = 1_300L))
        assertTrue(guard.shouldRewrite("tab-1", "https://shop.example/a", hasGesture = false, nowMs = 1_400L))
        // Closing tab-2 does not touch tab-1.
        guard.onTabClosed("tab-2")
        assertEquals(1, guard.trackedTabCount())
        assertFalse(guard.shouldRewrite("tab-1", "https://shop.example/a", hasGesture = false, nowMs = 1_500L))
        // clear() resets all remaining tabs.
        guard.clear()
        assertEquals(0, guard.trackedTabCount())
        assertTrue(guard.shouldRewrite("tab-1", "https://shop.example/a", hasGesture = false, nowMs = 1_600L))
    }
}
