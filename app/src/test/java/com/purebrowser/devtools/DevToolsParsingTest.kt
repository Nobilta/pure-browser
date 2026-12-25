package com.purebrowser.devtools

import android.app.Application
import android.webkit.WebView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DevToolsParsingTest {
    @Test fun cookieMutationsPreserveExactIdentityExpiryAndSecurityFlags() {
        val row = StorageReader.parseCookieInfoLine("sid=old; Domain=.example.com; Path=/app; Expires=Wed, 21 Oct 2037 07:28:00 GMT; Secure; HttpOnly; SameSite=None; Partitioned")!!
        val snapshot = CookieResult(listOf(row), true, url = "https://sub.example.com/app/page")
        assertEquals("sid=new; Path=/app; Domain=.example.com; Expires=Wed, 21 Oct 2037 07:28:00 GMT; Secure; HttpOnly; SameSite=None; Partitioned",
            StorageReader.cookieHeader(snapshot, "sid", "new", row))
        assertEquals("sid=; Path=/app; Domain=.example.com; Max-Age=0; Secure; HttpOnly; SameSite=None; Partitioned",
            StorageReader.cookieHeader(snapshot, "sid", null, row))
        val hostOnly = StorageReader.parseCookieInfoLine("__Host-token=old; Domain=sub.example.com; Path=/; Secure; HttpOnly")!!
        assertEquals("__Host-token=; Path=/; Max-Age=0; Secure; HttpOnly",
            StorageReader.cookieHeader(snapshot.copy(cookies = listOf(hostOnly)), hostOnly.name, null, hostOnly))
        assertEquals("empty=; Path=/; Secure", StorageReader.cookieHeader(snapshot, "empty", ""))
    }

    @Test fun cookieMutationsRejectUnknownIdentityAndHeaderInjection() {
        val row = StorageReader.parseCookieHeader("sid=old").single()
        val snapshot = CookieResult(listOf(row), false, url = "http://example.com/app")
        assertNull(StorageReader.cookieHeader(snapshot, "sid", null, row))
        assertNull(StorageReader.cookieHeader(snapshot.copy(richAttributes = true), "sid", "new", row))
        for (name in listOf("", "a b", "a=b", "a;b", "a\r\nPath")) {
            assertNull(StorageReader.cookieHeader(snapshot, name, "value"))
        }
        for (value in listOf("a; Path=/other", "a\r\n", "a\u0000", "中文")) {
            assertNull(StorageReader.cookieHeader(snapshot, "sid", value))
        }
        val foreign = StorageReader.parseCookieInfoLine("sid=x; Domain=.other.com; Path=/")!!
        assertNull(StorageReader.cookieHeader(snapshot.copy(cookies = listOf(foreign), richAttributes = true), "sid", null, foreign))
    }

    @Test fun fragmentCannotIntroduceQueryParameters() {
        assertTrue(parseQuery("https://example.com/path#section?fake=1").isEmpty())
        val parameters = parseQuery("https://example.com/path?real=1#section?fake=2")
        assertEquals(listOf("real"), parameters.map { it.name })
        assertEquals(listOf("1"), parameters.map { it.value })
        assertEquals("a#b", parseQuery("https://example.com/path?q=a%23b#section?fake=1").single().value)
    }

    @Test fun queryParametersKeepDuplicatesEmptyValuesAndRawEncoding() {
        val params = parseQuery("https://example.com/p?a=1&a=2&empty=&flag&sp=a%20b&plus=a+b&unicode=%E4%B8%AD")
        assertEquals(listOf("a", "a", "empty", "flag", "sp", "plus", "unicode"), params.map { it.name })
        assertEquals(listOf("1", "2", "", null, "a b", "a b", "中"), params.map { it.value })
        assertEquals("sp=a%20b", params[4].raw)
        assertTrue(params[4].encodedDiffers)
        assertFalse(params[0].encodedDiffers)
        assertTrue(params[5].encodedDiffers)
    }

    @Test fun cookieInfoLineDoesNotSplitOnExpiryCommaAndKeepsUnknownAttributes() {
        val cookie = StorageReader.parseCookieInfoLine(
            "sid=a=b; Domain=.example.com; Path=/app; Expires=Wed, 21 Oct 2037 07:28:00 GMT; Secure; HttpOnly; SameSite=Lax"
        )!!
        assertEquals("sid", cookie.name)
        assertEquals("a=b", cookie.value)
        assertEquals(".example.com", cookie.domain)
        assertEquals("/app", cookie.path)
        assertEquals("Wed, 21 Oct 2037 07:28:00 GMT", cookie.expires)
        assertEquals("true", cookie.secure)
        assertEquals("true", cookie.httpOnly)
        assertEquals("Lax", cookie.sameSite)
    }

    @Test fun fallbackCookieHeaderDoesNotInventAttributes() {
        val cookies = StorageReader.parseCookieHeader("a=1; b=x=y; c=; broken")
        assertEquals(listOf("a", "b", "c", "broken"), cookies.map { it.name })
        assertEquals(listOf("1", "x=y", "", ""), cookies.map { it.value })
        assertNull(cookies[0].secure)
        assertNull(cookies[0].httpOnly)
        assertNull(cookies[0].sameSite)
    }

    @Test fun bodyStatesMapFromPageValues() {
        assertEquals(BodyState.TRUNCATED, BodyReason.ofState("TRUNCATED"))
        assertEquals(BodyState.NOT_COLLECTED, BodyReason.ofState("nonsense"))
        assertEquals(BodyReason.SIZE_LIMIT, BodyReason.of("size_limit"))
        assertEquals(BodyReason.NONE, BodyReason.of("page supplied prose"))
    }

    @Test fun bracketQueryUrlProducesWriteAndDeleteHeaders() {
        val row = StorageReader.parseCookieInfoLine("sid=old; Domain=.example.com; Path=/; Secure")!!
        val snapshot = CookieResult(listOf(row), true, url = "https://example.com/?filter[a]=1")
        assertEquals("sid=new; Path=/; Domain=.example.com; Secure",
            StorageReader.cookieHeader(snapshot, "sid", "new", row))
        assertEquals("sid=; Path=/; Domain=.example.com; Max-Age=0; Secure",
            StorageReader.cookieHeader(snapshot, "sid", null, row))
        assertEquals("empty=; Path=/; Secure", StorageReader.cookieHeader(snapshot, "empty", ""))
        assertNull(StorageReader.cookieHeader(snapshot.copy(url = "file:///tmp/page"), "sid", "new"))
    }

    @Test fun writeCookieSucceedsOnBracketQueryUrl() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val page = object : WebView(RuntimeEnvironment.getApplication()) {
            override fun evaluateJavascript(script: String, callback: android.webkit.ValueCallback<String>?) = Unit
        }
        val session = DevToolsSession(page)
        try {
            val url = "https://example.com/?filter[a]=1"
            session.onDocumentStarted(url)
            val row = StorageReader.parseCookieInfoLine("sid=old; Domain=example.com; Path=/; Secure")!!
            val snapshot = CookieResult(listOf(row), true, url = url, documentId = session.documentId)
            assertEquals(PageResult.Ok(Unit), runBlocking {
                session.storage.writeCookie(snapshot, "sid", "new", row)
            })
            assertEquals(PageResult.Ok(Unit), runBlocking {
                session.storage.writeCookie(snapshot, "sid", null, row)
            })
        } finally {
            session.close(); page.destroy(); Dispatchers.resetMain()
        }
    }
}
