package com.purebrowser.userscript

import android.app.Application
import android.util.Base64
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UserScriptRequestTest {
    @Test fun selfPermissionOnlyRefersToThePageHost() {
        val page = "https://page.example/"
        assertTrue(UserScriptRequest.allows(listOf("self"), page, "https://page.example/file"))
        assertFalse(UserScriptRequest.allows(listOf("self"), page, "http://self/"))
        assertFalse(UserScriptRequest.allows(listOf("SELF"), page, "https://other.self/"))
    }

    private fun details(url: String) = JSONObject().put("url", url).put("userAgent", "ScriptFixture/1")

    @Test fun jsonNullCredentialsAreNotSentAsLiteralNull() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val received = mutableListOf<String?>()
        server.createContext("/") { exchange ->
            received += exchange.requestHeaders.getFirst("Authorization")
            exchange.sendResponseHeaders(204, -1); exchange.close()
        }
        server.start()
        try {
            for (user in listOf<Any>(JSONObject.NULL, "user")) {
                UserScriptRequest.execute(details("http://127.0.0.1:${server.address.port}/")
                    .put("user", user).put("password", JSONObject.NULL), authorize = { true },
                    cookie = { null }, saveCookies = { _, _ -> }, emit = {})
            }
            assertNull(received[0])
            assertEquals(okhttp3.Credentials.basic("user", ""), received[1])
        } finally { server.stop(0) }
    }

    @Test fun explicitCookiesReplaceNamesWithoutModifyingOtherProfileCookies() {
        val scoped = "sid=account; keep=x=y; sid=root"
        assertEquals(scoped, UserScriptRequest.mergeCookies(scoped, ""))
        assertEquals("$scoped; extra=3", UserScriptRequest.mergeCookies(scoped, "extra=3"))
        assertEquals("sid=selected; keep=x=y", UserScriptRequest.mergeCookies(scoped, "sid=selected"))
        assertEquals("a=new; keep=x=y; extra=3", UserScriptRequest.mergeCookies("a=old; keep=x=y", "a=new; extra=3"))
        assertEquals("", UserScriptRequest.mergeCookies(null, null))
    }

    @Test fun jsonNullRedirectAndMimeUseFollowAndResponseContentType() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        server.createContext("/start") { exchange ->
            exchange.responseHeaders.add("Location", "/result")
            exchange.sendResponseHeaders(302, -1); exchange.close()
        }
        server.createContext("/result") { exchange ->
            val body = "caf\u00e9".toByteArray(Charsets.ISO_8859_1)
            exchange.responseHeaders.add("Content-Type", "text/plain; charset=iso-8859-1")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val events = mutableListOf<JSONObject>()
            UserScriptRequest.execute(details("$base/start")
                .put("redirect", JSONObject.NULL).put("overrideMimeType", JSONObject.NULL),
                authorize = { true }, cookie = { null }, saveCookies = { _, _ -> }, emit = { events += it })
            assertEquals("$base/result", events.first().getString("finalUrl"))
            assertEquals(200, events.first().getInt("status"))
            assertEquals("text/plain; charset=iso-8859-1", events.first().getString("mime"))
            val bytes = events.filter { it.optString("type") == "progress" }
                .flatMap { Base64.decode(it.getString("chunk"), Base64.NO_WRAP).toList() }.toByteArray()
            assertEquals("caf\u00e9", bytes.toString(Charsets.ISO_8859_1))
            assertEquals("load", events.last().getString("type"))
        } finally { server.stop(0) }
    }

    @Test fun connectDomainsHaveLabelBoundariesAndAcceptNumericAndSelfHosts() {
        val page = "https://example.com/page"
        assertTrue(UserScriptRequest.allows(emptyList(), page, "https://example.com:8443/a"))
        assertTrue(UserScriptRequest.allows(listOf("api.test"), page, "https://sub.api.test/a"))
        assertFalse(UserScriptRequest.allows(listOf("api.test"), page, "https://notapi.test/a"))
        assertFalse(UserScriptRequest.allows(listOf("api.test"), page, "https://api.test.evil/a"))
        assertTrue(UserScriptRequest.allows(listOf("127.0.0.1"), page, "http://127.0.0.1:123/a"))
        assertTrue(UserScriptRequest.allows(listOf("*"), page, "https://elsewhere.test/a"))
    }

    @Test fun internationalConnectDomainsMatchTheRequestHostAndItsSubdomainsOnly() {
        val page = "https://example.com/"
        val rules = listOf("BÜCHER.test")
        assertTrue(UserScriptRequest.allows(rules, page, "https://xn--bcher-kva.test/"))
        assertTrue(UserScriptRequest.allows(rules, page, "https://cdn.bücher.test/"))
        assertFalse(UserScriptRequest.allows(rules, page, "https://bücher.test.example/"))
        assertFalse(UserScriptRequest.allows(listOf("bücher.test/path"), page, "https://bücher.test/"))
        assertFalse(UserScriptRequest.allows(listOf("＊"), page, "https://elsewhere.test/"))
    }

    @Test fun redirectsReauthorizeAndSelectDestinationCookiesWithoutForwardingCredentials() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        val redirected = "http://localhost:${server.address.port}/result"
        var received = emptyMap<String, List<String>>()
        var method = ""
        server.createContext("/start") { exchange ->
            exchange.responseHeaders.add("Set-Cookie", "first=1; Path=/")
            exchange.responseHeaders.add("Location", redirected)
            exchange.sendResponseHeaders(302, -1); exchange.close()
        }
        server.createContext("/result") { exchange ->
            received = exchange.requestHeaders.toMap(); method = exchange.requestMethod
            val body = "汉字😀".toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
            exchange.sendResponseHeaders(200, body.size.toLong()); exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val authorized = mutableListOf<String>(); val saved = mutableListOf<String>(); val events = mutableListOf<JSONObject>()
            UserScriptRequest.execute(details("$base/start").put("method", "POST")
                .put("body", Base64.encodeToString("payload".toByteArray(), Base64.NO_WRAP))
                .put("headers", JSONObject().put("Authorization", "Bearer first").put("Cookie", "explicit=first")),
                authorize = { authorized += it; true }, cookie = { "profile=destination" },
                saveCookies = { url, cookies -> saved += "$url:${cookies.joinToString()}" }, emit = { events += it })
            assertEquals(listOf("$base/start", redirected), authorized)
            assertEquals("GET", method)
            assertNull(received.entries.firstOrNull { it.key.equals("Authorization", true) })
            assertEquals(listOf("profile=destination"), received.entries.first { it.key.equals("Cookie", true) }.value)
            assertTrue(saved.first().contains("first=1"))
            assertEquals(redirected, events.first().getString("finalUrl"))
            assertEquals("load", events.last().getString("type"))
            val text = events.filter { it.optString("type") == "progress" }
                .flatMap { Base64.decode(it.getString("chunk"), Base64.NO_WRAP).toList() }.toByteArray().toString(Charsets.UTF_8)
            assertEquals("汉字😀", text)
            val denied = runCatching {
                UserScriptRequest.execute(details("$base/start"), authorize = { it != redirected }, cookie = { null }, saveCookies = { _, _ -> }, emit = {})
            }.exceptionOrNull()
            assertTrue(denied?.message.orEmpty().contains("not allowed"))
        } finally { server.stop(0) }
    }

    @Test fun anonymousRequestsNeverReadWriteOrSendCookiesAndManualRedirectsStayPut() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var cookie: String? = "unvisited"
        server.createContext("/") { exchange ->
            cookie = exchange.requestHeaders.getFirst("Cookie")
            exchange.responseHeaders.add("Set-Cookie", "response=secret")
            exchange.responseHeaders.add("Location", "https://must-not-follow.invalid/")
            exchange.sendResponseHeaders(302, -1); exchange.close()
        }
        server.start()
        try {
            val events = mutableListOf<JSONObject>()
            UserScriptRequest.execute(details("http://127.0.0.1:${server.address.port}/").put("anonymous", true).put("redirect", "manual")
                .put("cookie", "extra=secret").put("headers", JSONObject().put("Cookie", "explicit=secret")),
                authorize = { true }, cookie = { error("Anonymous read profile cookies") },
                saveCookies = { _, _ -> error("Anonymous saved cookies") }, emit = { events += it })
            assertNull(cookie); assertEquals(302, events.first().getInt("status"))
            assertEquals("load", events.last().getString("type"))
        } finally { server.stop(0) }
    }

    @Test fun cancellationClosesAStalledBodyInsteadOfWaitingForSocketTimeout() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val sent = CountDownLatch(1); val release = CountDownLatch(1)
        server.createContext("/") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.write(1); exchange.responseBody.flush(); sent.countDown()
            release.await(5, TimeUnit.SECONDS); exchange.close()
        }
        server.start()
        val job = launch(Dispatchers.IO) {
            UserScriptRequest.execute(details("http://127.0.0.1:${server.address.port}/"), authorize = { true },
                cookie = { null }, saveCookies = { _, _ -> }, emit = {})
        }
        try {
            assertTrue(sent.await(3, TimeUnit.SECONDS)); job.cancel()
            withTimeout(2_000) { job.join() }; assertTrue(job.isCancelled)
        } finally { release.countDown(); job.cancel(); server.stop(0) }
    }

    @Test fun responseLimitRejectsDeclaredOversizedBodiesBeforeAllocatingThem() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.sendResponseHeaders(200, UserScriptRequest.MAX_BODY + 1L)
            // Deliver the declared length before closing the intentionally absent body.
            exchange.responseBody.flush()
            exchange.close()
        }
        server.start()
        try {
            val failure = runCatching {
                UserScriptRequest.execute(details("http://127.0.0.1:${server.address.port}/"), authorize = { true },
                    cookie = { null }, saveCookies = { _, _ -> }, emit = { error("Oversized response emitted data") })
            }.exceptionOrNull()
            assertTrue("Expected the response size error, got $failure", failure?.message.orEmpty().contains("8 MiB"))
        } finally { server.stop(0) }
    }
}
