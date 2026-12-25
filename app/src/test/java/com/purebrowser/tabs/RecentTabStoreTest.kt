package com.purebrowser.tabs

import org.junit.Assert.*
import org.junit.Test

class RecentTabStoreTest {
    @Test fun aSwitchTakesItsTargetBeforeParkingTheDepartingPage() {
        val disposed = mutableListOf<Int>()
        val pages = RecentTabStore<Int>(disposed::add)
        pages.put("a", 1)
        assertEquals(1, pages.take("a"))
        pages.put("b", 2)
        assertTrue(disposed.isEmpty())
        pages.put("c", 3)
        // Parking a second page must not evict the first; only pressure does that.
        assertEquals(setOf("b", "c"), pages.ids)
        assertTrue(disposed.isEmpty())
        pages.retain(setOf("other"))
        assertEquals(listOf(2, 3), disposed)
        pages.clear(); assertEquals(2, disposed.size)
    }

    @Test fun everyOpenedTabKeepsItsPageUntilSomethingEvictsIt() {
        val disposed = mutableListOf<Int>()
        val pages = RecentTabStore<Int>(disposed::add)
        repeat(8) { pages.put("tab$it", it) }
        assertEquals(8, pages.size)
        assertTrue(disposed.isEmpty())
    }

    @Test fun evictOldestFreesTheLeastRecentlyParkedPageFirst() {
        val disposed = mutableListOf<Int>()
        val pages = RecentTabStore<Int>(disposed::add)
        pages.put("a", 1); pages.put("b", 2); pages.put("c", 3)
        assertEquals("a", pages.evictOldestId()); assertEquals(listOf(1), disposed)
        assertEquals("b", pages.evictOldestId()); assertEquals(listOf(1, 2), disposed)
        assertEquals("c", pages.evictOldestId()); assertEquals(listOf(1, 2, 3), disposed)
        assertNull(pages.evictOldestId())
        assertEquals(0, pages.size)
    }

    @Test fun takingAPageAndParkingItAgainMovesItBehindTheOthers() {
        val disposed = mutableListOf<Int>()
        val pages = RecentTabStore<Int>(disposed::add)
        pages.put("a", 1); pages.put("b", 2)
        assertEquals(1, pages.take("a"))
        pages.put("a", 1)
        assertEquals("b", pages.evictOldestId())
        assertEquals(listOf(2), disposed)
        assertEquals(setOf("a"), pages.ids)
    }
}
