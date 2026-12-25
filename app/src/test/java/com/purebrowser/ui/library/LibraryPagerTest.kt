package com.purebrowser.ui.library

import com.purebrowser.data.SqlLike
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryPagerTest {
    @Test fun navigatingToAFolderDoesNotWaitForTypingDebounce() = runTest {
        val pager = LibraryPager(this, { it: Long -> it }, StandardTestDispatcher(testScheduler)) { _, _, _ -> listOf(1L) }
        pager.search("")
        testScheduler.runCurrent()
        assertEquals(listOf(1L), pager.entries)
    }

    @Test fun replacingSortedPrefixCancelsOldPageAndContinuesAtTheLoadedBoundary() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var rows = (1L..123L).toList()
        val pager = LibraryPager(this, { it: Long -> it }, dispatcher) { _, limit, offset -> rows.drop(offset).take(limit) }
        pager.refresh()
        advanceUntilIdle()
        pager.loadMore()
        advanceUntilIdle()
        pager.loadMore()
        pager.pauseLoading()
        rows = rows.drop(1).toMutableList().apply { add(80, 1L) }
        pager.replaceLoaded(rows.take(100), true)
        advanceUntilIdle()
        assertEquals(rows.take(100), pager.entries)
        pager.loadMore()
        advanceUntilIdle()
        assertEquals(rows, pager.entries)
        assertFalse(pager.hasMore)
    }

    @Test
    fun pagesHaveNoGapsAndStopAtEnd() = runTest {
        val rows = (1L..123L).toList()
        val offsets = mutableListOf<Int>()
        val pager = LibraryPager(this, { it: Long -> it }, StandardTestDispatcher(testScheduler)) { _, limit, offset ->
            offsets += offset
            rows.drop(offset).take(limit)
        }
        pager.refresh()
        advanceUntilIdle()
        assertEquals(rows.take(50), pager.entries)
        assertTrue(pager.hasMore)
        pager.loadMore()
        advanceUntilIdle()
        pager.loadMore()
        advanceUntilIdle()
        pager.loadMore()
        assertEquals(rows, pager.entries)
        assertEquals(listOf(0, 50, 100), offsets)
        assertFalse(pager.hasMore)
    }

    @Test
    fun rapidQueriesFetchOnlyLatestValue() = runTest {
        val queries = mutableListOf<String>()
        val pager = LibraryPager(this, { it: Long -> it }, StandardTestDispatcher(testScheduler)) { query, _, _ ->
            queries += query
            listOf(1L)
        }
        pager.search("old")
        pager.search("latest")
        advanceUntilIdle()
        assertEquals(listOf("latest"), queries)
        assertEquals(listOf(1L), pager.entries)
        assertFalse(pager.loading)
    }

    @Test
    fun supersededResultCannotReplaceNewQuery() = runTest {
        lateinit var pager: LibraryPager<Long>
        pager = LibraryPager(this, { it: Long -> it }, StandardTestDispatcher(testScheduler)) { query, _, _ ->
            if (query == "old") {
                pager.search("new")
                listOf(1L)
            } else listOf(2L)
        }
        pager.search("old")
        advanceUntilIdle()
        assertEquals("new", pager.query)
        assertEquals(listOf(2L), pager.entries)
        assertFalse(pager.loading)
    }

    @Test
    fun failedRefreshRetriesFirstPageEvenAfterLoadingMore() = runTest {
        var fail = false
        val offsets = mutableListOf<Int>()
        val pager = LibraryPager(this, { it: Long -> it }, StandardTestDispatcher(testScheduler)) { _, limit, offset ->
            offsets += offset
            check(!fail)
            (1L..120L).drop(offset).take(limit)
        }
        pager.refresh()
        advanceUntilIdle()
        pager.loadMore()
        advanceUntilIdle()
        fail = true
        pager.refresh()
        advanceUntilIdle()
        assertTrue(pager.error)
        assertEquals(100, pager.entries.size)
        fail = false
        pager.loadMore()
        advanceUntilIdle()
        assertEquals(listOf(0, 50, 0, 0), offsets)
        assertEquals(50, pager.entries.size)
        assertFalse(pager.error)
    }

    @Test
    fun failedSecondPageRetriesSameOffsetAndDeduplicatesMovedRows() = runTest {
        var fail = true
        val offsets = mutableListOf<Int>()
        val pager = LibraryPager(this, { it: Long -> it }, StandardTestDispatcher(testScheduler)) { _, _, offset ->
            offsets += offset
            when (offset) {
                0 -> (1L..51L).toList()
                50 -> { check(!fail); (50L..100L).toList() }
                else -> listOf(101L)
            }
        }
        pager.refresh()
        advanceUntilIdle()
        pager.loadMore()
        advanceUntilIdle()
        assertTrue(pager.error)
        fail = false
        pager.loadMore()
        advanceUntilIdle()
        pager.loadMore()
        advanceUntilIdle()
        assertEquals(listOf(0, 50, 50, 100), offsets)
        assertEquals(pager.entries.size, pager.entries.distinct().size)
        assertFalse(pager.hasMore)
    }

    @Test fun historyMovesAnUnseenRecordAheadOfPageOne() = runTest {
        val rows = (1L..101L).toMutableList()
        val offsets = mutableListOf<Int>()
        val pager = LibraryPager(this, { it: Long -> it }, StandardTestDispatcher(testScheduler)) { _, limit, offset ->
            offsets += offset
            rows.drop(offset).take(limit)
        }
        pager.refresh()
        advanceUntilIdle()
        assertEquals((1L..50L).toList(), pager.entries)

        rows.add(0, rows.removeAt(100))
        pager.reloadLoadedPrefix()
        advanceUntilIdle()

        assertEquals(rows.take(50), pager.entries)
        assertEquals(101L, pager.entries.first())
        assertEquals(50, pager.entries.size)
        repeat(2) { pager.loadMore(); advanceUntilIdle() }
        assertEquals(rows, pager.entries)
        assertEquals(rows.size, pager.entries.distinct().size)
        assertEquals(listOf(0, 0, 50, 100), offsets)
        assertFalse(pager.hasMore)
    }

    @Test fun aRevisitChangingSearchMembershipInvalidatesTheInFlightOffset() = runTest {
        val matches = (1L..102L).toMutableList()
        val finishOldPage = CompletableDeferred<Unit>()
        val offsets = mutableListOf<Int>()
        val pager = LibraryPager(this, { it: Long -> it }, StandardTestDispatcher(testScheduler)) { _, limit, offset ->
            offsets += offset
            val page = matches.drop(offset).take(limit)
            if (offset == 50 && !finishOldPage.isCompleted) {
                // The old query may still return after the write callback has requested a reload.
                withContext(NonCancellable) { finishOldPage.await() }
            }
            page
        }
        pager.search("title")
        advanceUntilIdle()
        pager.loadMore()
        testScheduler.runCurrent()
        assertEquals(listOf(0, 50), offsets)
        matches.removeAt(0) // The revisited page's new title no longer matches.
        pager.reloadLoadedPrefix()
        testScheduler.runCurrent()
        finishOldPage.complete(Unit)
        advanceUntilIdle()
        assertEquals(matches.take(50), pager.entries)
        repeat(2) { pager.loadMore(); advanceUntilIdle() }
        assertEquals(matches, pager.entries)
        assertEquals(listOf(0, 50, 0, 50, 100), offsets)
        assertFalse(pager.hasMore)
    }

    @Test fun reloadingALargerPrefixPreservesTheLoadedPosition() = runTest {
        val rows = (1L..123L).toMutableList()
        val offsets = mutableListOf<Int>()
        val pager = LibraryPager(this, { it: Long -> it }, StandardTestDispatcher(testScheduler)) { _, limit, offset ->
            offsets += offset
            rows.drop(offset).take(limit)
        }
        pager.refresh()
        advanceUntilIdle()
        pager.loadMore()
        advanceUntilIdle()
        assertEquals(100, pager.entries.size)

        rows.add(0, rows.removeAt(122))
        pager.reloadLoadedPrefix()
        advanceUntilIdle()

        assertEquals(rows.take(100), pager.entries)
        assertEquals(100, pager.entries.size)
        assertTrue(pager.hasMore)
        pager.loadMore()
        advanceUntilIdle()
        assertEquals(rows, pager.entries)
        assertEquals(listOf(0, 50, 0, 100), offsets)
        assertFalse(pager.hasMore)
    }

    @Test fun historySearchReloadsPastThePerQueryLimitAndKeepsTheNextPage() = runTest {
        val rows = (1L..306L).toMutableList()
        val pager = LibraryPager(this, { it: Long -> it }, StandardTestDispatcher(testScheduler)) { _, limit, offset ->
            rows.drop(offset).take(limit.coerceAtMost(SqlLike.MAX_RESULTS))
        }
        pager.search("entry")
        advanceUntilIdle()
        repeat(4) { pager.loadMore(); advanceUntilIdle() }
        assertEquals(250, pager.entries.size)
        rows.add(0, rows.removeAt(rows.lastIndex))
        pager.reloadLoadedPrefix()
        advanceUntilIdle()
        assertEquals(rows.take(250), pager.entries)
        assertTrue(pager.hasMore)
        repeat(2) { pager.loadMore(); advanceUntilIdle() }
        assertEquals(rows, pager.entries)
        assertFalse(pager.hasMore)
    }

    @Test fun failedPrefixReloadRetriesTheWholeLoadedWindow() = runTest {
        val rows = (1L..123L).toMutableList()
        val offsets = mutableListOf<Int>()
        var fail = false
        val pager = LibraryPager(this, { it: Long -> it }, StandardTestDispatcher(testScheduler)) { _, limit, offset ->
            offsets += offset
            check(!fail)
            rows.drop(offset).take(limit)
        }
        pager.refresh()
        advanceUntilIdle()
        pager.loadMore()
        advanceUntilIdle()
        val loaded = pager.entries

        rows.add(0, rows.removeAt(122))
        fail = true
        pager.reloadLoadedPrefix()
        advanceUntilIdle()
        assertTrue(pager.error)
        assertEquals(loaded, pager.entries)

        fail = false
        pager.loadMore()
        advanceUntilIdle()
        assertFalse(pager.error)
        assertEquals(rows.take(100), pager.entries)
        assertEquals(100, pager.entries.size)
        pager.loadMore()
        advanceUntilIdle()
        assertEquals(rows, pager.entries)
        assertEquals(listOf(0, 50, 0, 0, 100), offsets)
        assertFalse(pager.hasMore)
    }
}
