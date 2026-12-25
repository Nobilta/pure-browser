package com.purebrowser.data

import android.app.Application
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The private session's list answers the history panel exactly like the database repository
 * does, while writing nothing. Both are kept side by side here so a session visit cannot
 * reach `browser.db` and a stored visit cannot appear in a session.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PrivateHistoryStoreTest {

    private lateinit var history: HistoryManager
    private lateinit var session: PrivateHistoryStore

    @Before
    fun setUp() {
        history = HistoryManager(RuntimeEnvironment.getApplication())
        history.clearAll()
        session = PrivateHistoryStore()
    }

    @After
    fun tearDown() {
        history.close()
    }

    @Test
    fun `repeated visits coalesce by URL and keep the latest title`() {
        val id = session.addHistory("First title", "https://history.example/page")
        val again = session.addHistory("Updated title", " https://history.example/page ")

        val entries = session.getAllHistory()
        assertEquals(1, entries.size)
        assertEquals(id, again)
        assertEquals("Updated title", entries.single().title)
        assertEquals("https://history.example/page", entries.single().url)
        assertEquals(2, entries.single().visitCount)
    }

    @Test
    fun `blank titles fall back to the URL and out of range URLs are rejected`() {
        val id = session.addHistory("   ", "  https://blank.example/page  ")

        assertEquals("https://blank.example/page", session.getAllHistory().single().url)
        assertEquals("https://blank.example/page", session.getAllHistory().single().title)
        assertEquals(-1L, session.addHistory("Blank URL", "   "))
        assertEquals(-1L, session.addHistory("Too long", "https://long.example/" + "a".repeat(8_192)))
        assertEquals(setOf(id), session.getAllHistory().map { it.id }.toSet())
    }

    @Test
    fun `entries order by visit time then id and page without gaps or duplicates`() {
        repeat(123) { index -> session.addHistory("Page $index", "https://page.example/$index") }

        val all = session.getAllHistory()
        assertEquals(123, all.size)
        assertEquals("https://page.example/122", all.first().url)
        val pages = (0..2).flatMap { session.getAllHistory(50, it * 50) }
        assertEquals(all, pages)
        assertEquals(123, pages.map { it.id }.distinct().size)
        assertEquals(all.drop(100), session.getAllHistory(0, 100))
        assertEquals(23, session.searchHistory("Page", 50, 100).size)
        assertTrue(session.getAllHistory(-1).isEmpty())
        assertTrue(session.getAllHistory(50, -1).isEmpty())
        assertTrue(session.searchHistory("Page", 0).isEmpty())
        assertTrue(session.searchHistory("Page", 50, -1).isEmpty())
    }

    @Test
    fun `like metacharacters are searched literally`() {
        session.addHistory("100% coverage", "https://example.com/under_score")
        session.addHistory("ordinary", "https://ordinary.example/page")

        assertEquals(
            listOf("https://example.com/under_score"),
            session.searchHistory("%").map { it.url },
        )
        assertEquals(
            listOf("https://example.com/under_score"),
            session.searchHistory("_").map { it.url },
        )
        assertEquals(
            listOf("https://example.com/under_score"),
            session.searchHistory("COVERAGE").map { it.url },
        )
        assertTrue(session.searchHistory("!").isEmpty())
        assertTrue(session.searchHistory("   ").isEmpty())
    }

    @Test
    fun `removal and clear only touch the session list`() {
        val ids = (0..2).map { session.addHistory("Page $it", "https://page.example/$it") }

        session.removeHistory(setOf(ids[0], ids[2]))
        assertEquals(setOf(ids[1]), session.getAllHistory().map { it.id }.toSet())

        session.clearAll()
        assertTrue(session.getAllHistory().isEmpty())
        // An id is never reused within the session, so a stale selection cannot hit a new row.
        assertNotEquals(ids[1], session.addHistory("After clear", "https://page.example/after"))
    }

    @Test
    fun `session visits never reach the history table`() {
        history.addHistory("Normal", "https://normal.example/page")
        val before = history.getAllHistory()

        session.addHistory("Private", "https://private.example/page")
        session.searchHistory("Private")
        session.clearAll()

        assertEquals(before, history.getAllHistory())
        assertEquals(1, history.countHistory())
    }
}
