package com.purebrowser.ui.devtools

import android.app.Application
import android.webkit.ValueCallback
import android.webkit.WebView
import com.purebrowser.devtools.CookieResult
import com.purebrowser.devtools.CookieRow
import com.purebrowser.devtools.DevToolsSession
import com.purebrowser.devtools.PageResult
import com.purebrowser.devtools.StorageReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StorageFilteredCookieDeleteTest {
    private fun cookie(name: String, domain: String?, path: String?) = CookieRow(
        name, "value-$name",
        buildMap {
            if (domain != null) put("domain", domain)
            if (path != null) put("path", path)
        },
    )

    private val bare = cookie("matchBare", ".example.test", null)
    private val keepVisible = cookie("matchKeep", ".example.test", "/keep")
    private val selA = cookie("matchA", ".example.test", "/a")
    private val selB = cookie("matchB", "sub.example.test", "/b")
    private val outside0 = cookie("other0", "sub.example.test", "/")
    private val outside1 = cookie("other1", "sub.example.test", "/")

    private fun sessionFor(url: String): Pair<DevToolsSession, WebView> {
        val page = object : WebView(RuntimeEnvironment.getApplication()) {
            override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) = Unit
        }
        val session = DevToolsSession(page)
        session.onDocumentStarted(url)
        return session to page
    }

    @Test fun selectedKeysResolveAgainstFilteredOrderAndLatestAttributes() {
        val all = listOf(outside0, bare, keepVisible, selA, outside1, selB)
        val keyA = cookieRowKey(2, selA)
        val keyB = cookieRowKey(3, selB)
        assertNotEquals("filtered and full-list indices differ for selA", keyA, cookieRowKey(3, selA))
        assertNotEquals("filtered and full-list indices differ for selB", keyB, cookieRowKey(5, selB))
        assertEquals(listOf(selA, selB), selectedRemovableCookieRows(all, "match", setOf(keyA, keyB)))

        assertEquals(listOf(selA), selectedRemovableCookieRows(
            all, "match", setOf(keyA, cookieRowKey(0, bare))))

        val nowBareA = selA.copy(attributes = mapOf("domain" to ".example.test"))
        assertEquals(listOf(selB), selectedRemovableCookieRows(
            listOf(outside0, bare, keepVisible, nowBareA, outside1, selB), "match", setOf(keyA, keyB)))
        assertTrue(selectedRemovableCookieRows(all, "no-such-cookie", setOf(keyA, keyB)).isEmpty())
    }

    @Test fun filteredMultiSelectDeletesOnlySelectedCookiesAndReturnsOk() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val all = listOf(outside0, bare, keepVisible, selA, outside1, selB)
        val url = "https://sub.example.test/page"
        val (session, page) = sessionFor(url)
        try {
            val selectedKeys = setOf(cookieRowKey(2, selA), cookieRowKey(3, selB))
            val snapshot = CookieResult(all, true, url = url, documentId = session.documentId)
            val rows = selectedRemovableCookieRows(snapshot.cookies, "match", selectedKeys)
            assertEquals(listOf(selA, selB), rows)
            assertEquals(listOf(
                "matchA=; Path=/a; Domain=.example.test; Max-Age=0",
                "matchB=; Path=/b; Max-Age=0",
            ), rows.map { StorageReader.cookieHeader(snapshot, it.name, null, it) })

            val results = runBlocking { rows.map { session.storage.writeCookie(snapshot, it.name, null, it) } }
            assertEquals(listOf(PageResult.Ok(Unit), PageResult.Ok(Unit)), results)
        } finally {
            session.close(); page.destroy(); Dispatchers.resetMain()
        }
    }

    @Test fun emptyLatestResolutionSubmitsNoDeletions() {
        val selectedKeys = setOf(cookieRowKey(0, selA), cookieRowKey(1, selB))
        val rows = selectedRemovableCookieRows(listOf(outside0, outside1), "match", selectedKeys)
        assertTrue(rows.isEmpty())
    }
}
