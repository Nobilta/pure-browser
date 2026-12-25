package com.purebrowser.core

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetSocketAddress

class TextDownloaderTest {
    @Test fun cancellingAStalledResponseClosesTheRead() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val sent = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        server.createContext("/stall") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.write('a'.code)
            exchange.responseBody.flush()
            sent.countDown()
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            exchange.close()
        }
        server.start()
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            TextDownloader().get("http://127.0.0.1:${server.address.port}/stall", 1024)
        }
        try {
            assertTrue(sent.await(3, java.util.concurrent.TimeUnit.SECONDS))
            job.cancel()
            kotlinx.coroutines.withTimeout(2_000) { job.join() }
            assertTrue(job.isCancelled)
        } finally { release.countDown(); job.cancel(); server.stop(0) }
    }

    @Test fun urlValidationRejectsCredentialsSchemesWhitespaceAndFragments() {
        assertTrue(TextDownloader.isHttpUrl("https://example.com/list.txt?key=abc"))
        assertTrue(TextDownloader.isHttpUrl("http://127.0.0.1:8875/list.txt"))
        assertTrue(TextDownloader.isHttpUrl("http://[::ffff:192.0.2.1]/list.txt"))
        for (url in listOf("file:///tmp/list", "https://user:pass@example.com/list", "https://example.com/a b", "https://example.com/list#fragment")) {
            assertFalse(url, TextDownloader.isHttpUrl(url))
        }
    }

    @Test fun boundedUtf8ReadRejectsOversizeAndInvalidEncoding() {
        assertEquals("hello", TextDownloader.readText(ByteArrayInputStream("hello".toByteArray()), 5))
        assertThrows(IOException::class.java) { TextDownloader.readText(ByteArrayInputStream(ByteArray(6)), 5) }
        assertTrue(runCatching { TextDownloader.readText(ByteArrayInputStream(byteArrayOf(0xc3.toByte(), 0x28)), 8) }.isFailure)
    }

    @Test fun redirectsAndValidatorsWorkWithoutDownloadingErrorPages() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:" + server.address.port
        server.createContext("/redirect") { exchange ->
            exchange.responseHeaders.add("Location", "/rules")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/rules") { exchange ->
            if (exchange.requestHeaders.getFirst("If-None-Match") == "\"v1\"") exchange.sendResponseHeaders(304, -1)
            else {
                val body = "||ads.example.com^".toByteArray()
                exchange.responseHeaders.add("ETag", "\"v1\"")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            exchange.close()
        }
        server.createContext("/error") { exchange ->
            exchange.responseHeaders.add("Content-Type", "text/html")
            exchange.sendResponseHeaders(200, 0)
            exchange.close()
        }
        server.createContext("/loop") { exchange ->
            exchange.responseHeaders.add("Location", "/loop")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.start()
        try {
            val downloaded = TextDownloader().get(base + "/redirect", 1024)
            assertEquals("||ads.example.com^", downloaded.text)
            assertEquals("\"v1\"", downloaded.etag)
            val cached = TextDownloader().get(base + "/rules", 1024, "\"v1\"", "yesterday")
            assertNull(cached.text)
            assertEquals("\"v1\"", cached.etag)
            assertEquals("yesterday", cached.lastModified)
            assertTrue(runCatching { TextDownloader().get(base + "/error", 1024) }.isFailure)
            assertTrue(runCatching { TextDownloader().get(base + "/loop", 1024) }.isFailure)
        } finally { server.stop(0) }
    }

    @Test fun redirectToAnotherOriginDoesNotCarryValidatorsOrTreat304AsCached() = runBlocking {
        val seen = java.util.concurrent.CopyOnWriteArrayList<Triple<String, String?, String?>>()
        val target = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        target.createContext("/target") { exchange ->
            val etag = exchange.requestHeaders.getFirst("If-None-Match")
            val modified = exchange.requestHeaders.getFirst("If-Modified-Since")
            seen += Triple("/target", etag, modified)
            if (etag == "\"origin\"") {
                exchange.sendResponseHeaders(304, -1)
            } else {
                val body = "mirror body".toByteArray()
                exchange.responseHeaders.add("ETag", "\"mirror\"")
                exchange.responseHeaders.add("Last-Modified", "Tue, 02 Jan 2024 00:00:00 GMT")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            exchange.close()
        }
        target.createContext("/always304") { exchange ->
            seen += Triple("/always304", exchange.requestHeaders.getFirst("If-None-Match"),
                exchange.requestHeaders.getFirst("If-Modified-Since"))
            exchange.sendResponseHeaders(304, -1)
            exchange.close()
        }
        target.start()
        val origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        origin.createContext("/redirect") { exchange ->
            exchange.responseHeaders.add("Location", "http://127.0.0.1:${target.address.port}/target")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        origin.createContext("/redirect304") { exchange ->
            exchange.responseHeaders.add("Location", "http://127.0.0.1:${target.address.port}/always304")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        origin.start()
        try {
            val base = "http://127.0.0.1:${origin.address.port}"
            val downloaded = TextDownloader().get(base + "/redirect", 1024, "\"origin\"", "yesterday")
            assertEquals("mirror body", downloaded.text)
            assertNull(downloaded.etag)
            assertNull(downloaded.lastModified)
            assertEquals(listOf(Triple("/target", null, null)), seen.toList())
            seen.clear()
            assertTrue(runCatching {
                TextDownloader().get(base + "/redirect304", 1024, "\"origin\"", "yesterday")
            }.exceptionOrNull() is IOException)
            assertEquals(listOf(Triple("/always304", null, null)), seen.toList())
        } finally { origin.stop(0); target.stop(0) }
    }

    @Test fun sameOriginRedirectKeepsValidatorsAndAccepts304() = runBlocking {
        val seen = java.util.concurrent.CopyOnWriteArrayList<Triple<String, String?, String?>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/redirect") { exchange ->
            exchange.responseHeaders.add("Location", "/rules")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/rules") { exchange ->
            val etag = exchange.requestHeaders.getFirst("If-None-Match")
            val modified = exchange.requestHeaders.getFirst("If-Modified-Since")
            seen += Triple("/rules", etag, modified)
            if (etag == "\"v1\"") exchange.sendResponseHeaders(304, -1)
            else {
                val body = "||ads.example.com^".toByteArray()
                exchange.responseHeaders.add("ETag", "\"v1\"")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            exchange.close()
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val cached = TextDownloader().get(base + "/redirect", 1024, "\"v1\"", "yesterday")
            assertNull(cached.text)
            assertEquals("\"v1\"", cached.etag)
            assertEquals("yesterday", cached.lastModified)
            assertEquals(listOf(Triple("/rules", "\"v1\"", "yesterday")), seen.toList())
        } finally { server.stop(0) }
    }

    @Test fun invalidValidatorsAreNotSentAndInvalidResponseHeadersAreNotStored() = runBlocking {
        val seen = java.util.concurrent.CopyOnWriteArrayList<Pair<String?, String?>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/rules") { exchange ->
            seen += exchange.requestHeaders.getFirst("If-None-Match") to exchange.requestHeaders.getFirst("If-Modified-Since")
            val body = "||ads.example.com^".toByteArray()
            // HttpServer writes headers as ISO-8859-1: this arrives as a Latin-1 non-ASCII ETag,
            // which OkHttp accepts on read but refuses to send back as a request header.
            exchange.responseHeaders.add("ETag", "\"v1-\u00e9\"")
            exchange.responseHeaders.add("Last-Modified", "Mon, 01 Jan 2024 00:00:00 GMT")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
            exchange.close()
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/rules"
            val first = TextDownloader().get(url, 1024, "\"bad-\u00e9\"", "bad\u4e2d")
            assertEquals("||ads.example.com^", first.text)
            assertNull(first.etag)
            assertEquals("Mon, 01 Jan 2024 00:00:00 GMT", first.lastModified)
            assertEquals(listOf<Pair<String?, String?>>(null to null), seen.toList())
            seen.clear()
            // Even a previously stored invalid validator must not break the next update.
            val second = TextDownloader().get(url, 1024, first.etag, first.lastModified)
            assertEquals("||ads.example.com^", second.text)
            assertEquals(listOf<Pair<String?, String?>>(null to "Mon, 01 Jan 2024 00:00:00 GMT"), seen.toList())
        } finally { server.stop(0) }
    }
}
