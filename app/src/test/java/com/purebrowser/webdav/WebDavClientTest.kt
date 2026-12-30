package com.purebrowser.webdav

import android.app.Application
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebDavClientTest {
    private fun client(port: Int, path: String = "/dav/"): WebDavClient = WebDavClient(
        WebDavConfig("http://127.0.0.1:$port$path", "user", "pass-word", allowCleartextHttp = true),
    )

    private fun respond(
        exchange: HttpExchange,
        code: Int,
        body: ByteArray = ByteArray(0),
        contentType: String = "application/xml; charset=utf-8",
    ) {
        exchange.requestBody.readBytes()
        if (body.isNotEmpty() && code != 204) {
            exchange.responseHeaders.set("Content-Type", contentType)
            exchange.sendResponseHeaders(code, body.size.toLong())
            exchange.responseBody.write(body)
        } else {
            exchange.sendResponseHeaders(code, -1)
        }
        exchange.close()
    }

    @Test
    fun textUsesHttpCharsetOrBomAheadOfXmlDeclaration() = runBlocking {
        val xml = """<xbel><title>Café</title></xbel>"""
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/dav/header") { respond(it, 200, xml.toByteArray(Charsets.ISO_8859_1), "application/xml; charset=ISO-8859-1") }
        server.createContext("/dav/bom") { respond(it, 200, xml.toByteArray(Charsets.UTF_16), "application/xml; charset=UTF-8") }
        val html = """<!DOCTYPE NETSCAPE-Bookmark-file-1><META HTTP-EQUIV="Content-Type" CONTENT="text/html; charset=windows-1252"><DL>Café €</DL>"""
        server.createContext("/dav/old.html") { respond(it, 200, html.toByteArray(charset("windows-1252")), "text/html") }
        server.start()
        try {
            val dav = client(server.address.port)
            assertEquals(xml, dav.getText("header").first)
            assertEquals(xml, dav.getText("bom").first)
            assertEquals(html, dav.getText("old.html").first)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun propfindParsesThreeNamespaceForms() = runBlocking {
        val bodies = ArrayDeque(
            listOf(
                """
                <d:multistatus xmlns:d="DAV:">
                  <d:response><d:href>/dav/dir/</d:href><d:propstat><d:prop>
                    <d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
                  <d:response><d:href>/dav/dir/a%20b.pb</d:href><d:propstat><d:prop>
                    <d:resourcetype/><d:getcontentlength>123</d:getcontentlength>
                    <d:getlastmodified>Mon, 01 Jan 2024 00:00:00 GMT</d:getlastmodified>
                    <d:getetag>"e1"</d:getetag><d:displayname>a b.pb</d:displayname>
                  </d:prop></d:propstat></d:response>
                  <d:response><d:href>/dav/dir/sub/</d:href><d:propstat><d:prop>
                    <d:resourcetype><d:collection/></d:resourcetype>
                  </d:prop></d:propstat></d:response>
                </d:multistatus>
                """.trimIndent(),
                """
                <D:multistatus xmlns:D="DAV:">
                  <D:response><D:href>/dav/dir/a%20b.pb</D:href><D:propstat><D:prop>
                    <D:resourcetype/><D:getcontentlength>123</D:getcontentlength>
                    <D:getlastmodified>Mon, 01 Jan 2024 00:00:00 GMT</D:getlastmodified>
                    <D:getetag>"e1"</D:getetag><D:displayname>a b.pb</D:displayname>
                  </D:prop></D:propstat></D:response>
                  <D:response><D:href>/dav/dir/sub/</D:href><D:propstat><D:prop>
                    <D:resourcetype><D:collection/></D:resourcetype>
                  </D:prop></D:propstat></D:response>
                </D:multistatus>
                """.trimIndent(),
                """
                <multistatus xmlns="DAV:">
                  <response><href>/dav/dir/a%20b.pb</href><propstat><prop>
                    <resourcetype></resourcetype><getcontentlength>123</getcontentlength>
                    <getlastmodified>Mon, 01 Jan 2024 00:00:00 GMT</getlastmodified>
                    <getetag>"e1"</getetag><displayname>a b.pb</displayname>
                  </prop></propstat></response>
                  <response><href>/dav/dir/sub/</href><propstat><prop>
                    <resourcetype><collection/></resourcetype>
                  </prop></propstat></response>
                </multistatus>
                """.trimIndent(),
            ),
        )
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val depths = java.util.concurrent.LinkedBlockingQueue<String>()
        server.createContext("/dav/dir/") { exchange ->
            depths.add(exchange.requestHeaders.getFirst("Depth").orEmpty())
            respond(exchange, 207, bodies.removeFirst().toByteArray(StandardCharsets.UTF_8))
        }
        server.start()
        try {
            repeat(3) {
                val entries = client(server.address.port).propfind("dir")
                assertEquals("1", depths.poll())
                assertEquals(listOf("dir/a b.pb", "dir/sub"), entries.map { it.path })
                assertEquals(listOf(false, true), entries.map { it.isCollection })
                assertEquals(123L, entries[0].contentLength)
                assertEquals("\"e1\"", entries[0].etag)
                assertEquals("a b.pb", entries[0].displayName)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun hrefTraversalAndCrossOriginEntriesAreSkipped() = runBlocking {
        val xml = """
            <d:multistatus xmlns:d="DAV:">
              ${entryXml("/dav/dir/good.pb")}
              ${entryXml("/dav/dir/../evil")}
              ${entryXml("/dav/dir/%2e%2e/evil2")}
              ${entryXml("/dav/dir/sub/child")}
              ${entryXml("/dav/other/file")}
              ${entryXml("http://evil.example/dav/dir/foreign")}
              ${entryXml("http://127.0.0.1:1/dav/dir/foreign-port")}
              ${entryXml("/dav/dir/a%2Fb")}
              ${entryXml("/dav/dir/%5c..%5cwin")}
              ${entryXml("/dav//dir//ok2.pb")}
              ${entryXml("/dav/dir/%E6%B5%8B%E8%AF%95")}
            </d:multistatus>
        """.trimIndent()
        val deletedPaths = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            when (exchange.requestMethod) {
                "PROPFIND" -> respond(exchange, 207, xml.toByteArray(StandardCharsets.UTF_8))
                "DELETE" -> {
                    deletedPaths.add(exchange.requestURI.path)
                    respond(exchange, 204)
                }
                else -> respond(exchange, 500)
            }
        }
        server.start()
        try {
            val c = client(server.address.port)
            val entries = c.propfind("dir")
            assertEquals(listOf("dir/good.pb", "dir/ok2.pb", "dir/测试"), entries.map { it.path })
            assertFalse(c.delete(entries[0].path, lastModified = "unknown"))
            assertFalse(c.delete(entries[0].path, lastModified = "星期一"))
            assertFalse(c.delete(entries[0].path, lastModified = "Mon,\n01 Jan 2024 00:00:00 GMT"))
            assertTrue(deletedPaths.isEmpty())
            assertTrue(c.delete(entries[0].path))
            assertEquals(listOf("/dav/dir/good.pb"), deletedPaths)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun auth404StatAndProgressiveMkcolBehaviors() = runBlocking {
        val authHits = AtomicInteger()
        val created = ConcurrentHashMap.newKeySet<String>()
        created.add("dav")
        created.add("dav/a")
        val mkcolOrder = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            when {
                path.startsWith("/dav/auth") -> {
                    authHits.incrementAndGet()
                    respond(exchange, 401)
                }
                path == "/dav/missing.bin" -> respond(exchange, 404)
                path == "/dav/dir/existing.pb" && exchange.requestMethod == "PROPFIND" -> {
                    val body = """<multistatus xmlns="DAV:"><response><href>/dav/dir/existing.pb</href><prop><getetag>"abc"</getetag><getcontentlength>42</getcontentlength><getlastmodified>today</getlastmodified></prop></response></multistatus>"""
                    respond(exchange, 207, body.toByteArray(StandardCharsets.UTF_8))
                }
                exchange.requestMethod == "MKCOL" -> {
                    exchange.requestBody.readBytes()
                    val clean = path.trimEnd('/').removePrefix("/")
                    mkcolOrder.add(path)
                    val parent = clean.substringBeforeLast('/', "")
                    when {
                        parent.isNotEmpty() && parent !in created -> respond(exchange, 409)
                        clean in created -> respond(exchange, 405)
                        else -> {
                            created.add(clean)
                            respond(exchange, 201)
                        }
                    }
                }
                else -> respond(exchange, 500)
            }
        }
        server.start()
        val dest = File(RuntimeEnvironment.getApplication().cacheDir, "webdav-missing-${System.nanoTime()}.tmp")
        try {
            val c = client(server.address.port)
            val err = assertThrows(WebDavHttpException::class.java) {
                runBlocking { c.propfind("auth") }
            }
            assertEquals(401, err.code)
            assertEquals(1, authHits.get())

            assertNull(c.stat("missing.bin"))
            val getErr = assertThrows(WebDavHttpException::class.java) {
                runBlocking { c.getToFile("missing.bin", dest) }
            }
            assertEquals(404, getErr.code)
            assertFalse(dest.exists())
            assertFalse(c.delete("missing.bin"))

            val meta = c.stat("dir/existing.pb")
            assertNotNull(meta)
            assertEquals("\"abc\"", meta!!.etag)
            assertEquals(42L, meta.size)

            c.ensureCollection("a/b/c")
            assertEquals(listOf("/dav/a/", "/dav/a/b/", "/dav/a/b/c/"), mkcolOrder)
            val conflict = assertThrows(WebDavHttpException::class.java) {
                runBlocking { c.mkcol("orphan/leaf") }
            }
            assertEquals(409, conflict.code)
        } finally {
            dest.delete()
            server.stop(0)
        }
    }

    @Test
    fun redirectsAndConfigValidation() = runBlocking {
        val foreignHits = AtomicInteger()
        val foreign = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        foreign.createContext("/") { exchange ->
            foreignHits.incrementAndGet()
            respond(exchange, 200, "foreign".toByteArray(StandardCharsets.UTF_8), "text/plain")
        }
        foreign.start()

        var landingAuth: String? = null
        var putTargetBody: ByteArray? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            when (path) {
                "/dav/foreign" -> {
                    exchange.responseHeaders.set("Location", "http://127.0.0.1:${foreign.address.port}/loot")
                    respond(exchange, 302)
                }
                "/dav/relative" -> {
                    exchange.responseHeaders.set("Location", "/dav/landing.txt")
                    respond(exchange, 302)
                }
                "/dav/landing.txt" -> {
                    landingAuth = exchange.requestHeaders.getFirst("Authorization")
                    respond(exchange, 200, "landed".toByteArray(StandardCharsets.UTF_8), "text/plain")
                }
                "/dav/put307" -> {
                    exchange.responseHeaders.set("Location", "/dav/put-target")
                    respond(exchange, 307)
                }
                "/dav/put302" -> {
                    exchange.responseHeaders.set("Location", "/dav/put-target")
                    respond(exchange, 302)
                }
                "/dav/put-target" -> {
                    putTargetBody = exchange.requestBody.readBytes()
                    respond(exchange, 201)
                }
                else -> respond(exchange, 404)
            }
        }
        server.start()
        try {
            val c = client(server.address.port)
            assertThrows(WebDavException::class.java) {
                runBlocking { c.getText("foreign") }
            }
            assertEquals(0, foreignHits.get())

            val text = c.getText("relative").first
            assertEquals("landed", text)
            assertEquals(Credentials.basic("user", "pass-word", Charsets.UTF_8), landingAuth)

            c.put("put307", byteArrayOf(1, 2, 3))
            assertArrayEquals(byteArrayOf(1, 2, 3), putTargetBody)

            assertThrows(WebDavHttpException::class.java) {
                runBlocking { c.put("put302", byteArrayOf(4)) }
            }

            assertTrue(
                WebDavClient.isSameOrigin(
                    "http://example.com/a".toHttpUrl(), "http://example.com:80/b".toHttpUrl(),
                ),
            )
            assertFalse(
                WebDavClient.isSameOrigin(
                    "http://example.com/a".toHttpUrl(), "http://example.com:8080/a".toHttpUrl(),
                ),
            )

            assertThrows(WebDavException::class.java) {
                WebDavConfig("http://example.com/dav", "u", "p")
            }
            assertThrows(WebDavException::class.java) {
                WebDavConfig("ftp://example.com/dav", "u", "p")
            }
            WebDavConfig("http://example.com/dav", "u", "p", allowCleartextHttp = true)
            WebDavConfig("HTTPS://example.com/dav", "u", "p")
            assertFalse(WebDavConfig("https://example.com/dav", "u", "secret-pw").toString().contains("secret-pw"))
        } finally {
            server.stop(0)
            foreign.stop(0)
        }
    }

    @Test
    fun putGetRoundTripAndMaxDownloadCleanup() = runBlocking {
        val stored = ConcurrentHashMap<String, ByteArray>()
        val bigChunked = ByteArray(4096) { (it % 127).toByte() }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            when (exchange.requestMethod) {
                "PUT" -> {
                    stored[path] = exchange.requestBody.readBytes()
                    exchange.responseHeaders.set("ETag", "\"v1\"")
                    respond(exchange, 201)
                }
                "GET" -> {
                    if (path == "/dav/chunked-big") {
                        exchange.sendResponseHeaders(200, 0)
                        exchange.responseBody.write(bigChunked)
                    } else {
                        val bytes = stored[path] ?: run {
                            respond(exchange, 404)
                            return@createContext
                        }
                        exchange.responseHeaders.set("ETag", "\"v1\"")
                        exchange.responseHeaders.set("Last-Modified", "Wed, 03 Jan 2024 00:00:00 GMT")
                        exchange.sendResponseHeaders(200, bytes.size.toLong())
                        exchange.responseBody.write(bytes)
                    }
                    exchange.close()
                }
                else -> respond(exchange, 405)
            }
        }
        server.start()
        val cache = RuntimeEnvironment.getApplication().cacheDir
        val src = File.createTempFile("webdav-src", ".bin", cache)
        val dest = File(cache, "webdav-dest-${System.nanoTime()}.bin")
        val overDest = File(cache, "webdav-over-${System.nanoTime()}.bin")
        val chunkDest = File(cache, "webdav-chunk-${System.nanoTime()}.bin")
        try {
            val bytes = ByteArray(8192) { (it % 251).toByte() }
            src.writeBytes(bytes)
            val c = client(server.address.port)
            c.put("files/blob.bin", src)
            val meta = c.getToFile("files/blob.bin", dest)
            assertArrayEquals(bytes, dest.readBytes())
            assertEquals(bytes.size.toLong(), meta.size)
            assertEquals("\"v1\"", meta.etag)

            c.put("note.txt", "hello 世界".toByteArray(StandardCharsets.UTF_8), "text/plain", maxBytes = 1024)
            assertEquals("hello 世界", c.getText("note.txt").first)
            assertThrows(WebDavException::class.java) {
                runBlocking { c.getText("note.txt", maxBytes = 5) }
            }

            assertThrows(WebDavException::class.java) {
                runBlocking { c.getToFile("files/blob.bin", overDest, maxBytes = 100) }
            }
            assertFalse(overDest.exists())

            assertThrows(WebDavException::class.java) {
                runBlocking { c.getToFile("chunked-big", chunkDest, maxBytes = 1024) }
            }
            assertFalse(chunkDest.exists())

            assertThrows(WebDavException::class.java) {
                runBlocking { c.put("too-big.bin", src, maxBytes = 10) }
            }
            assertNull(stored["/dav/too-big.bin"])
        } finally {
            listOf(src, dest, overDest, chunkDest).forEach { it.delete() }
            server.stop(0)
        }
    }

    @Test
    fun propfindRejectsNon207OrNonMultistatusAndIgnoresNestedPropHref(): Unit = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            when (exchange.requestURI.path) {
                "/dav/html/" -> respond(exchange, 200, "<html><body>Login</body></html>".toByteArray(StandardCharsets.UTF_8))
                "/dav/wrongxml/" -> respond(exchange, 207, "<error><message>no</message></error>".toByteArray(StandardCharsets.UTF_8))
                "/dav/nested/" -> {
                    val xml = """
                        <d:multistatus xmlns:d="DAV:">
                          <d:response>
                            <d:propstat><d:prop><d:owner><d:href>/dav/nested/evil.pb</d:href></d:owner><d:getcontentlength>12</d:getcontentlength></d:prop></d:propstat>
                            <d:href>/dav/nested/real.pb</d:href>
                          </d:response>
                        </d:multistatus>
                    """.trimIndent()
                    respond(exchange, 207, xml.toByteArray(StandardCharsets.UTF_8))
                }
                else -> respond(exchange, 404)
            }
        }
        server.start()
        try {
            val c = client(server.address.port)
            assertThrows(WebDavHttpException::class.java) { runBlocking { c.propfind("html", depth = 1) } }
            assertThrows(WebDavException::class.java) { runBlocking { c.propfind("wrongxml", depth = 1) } }
            val entries = c.propfind("nested", depth = 1)
            assertEquals(listOf("nested/real.pb"), entries.map { it.path })

            // WebDavConfig rejects query/fragment on baseUrl.
            assertThrows(WebDavException::class.java) {
                WebDavConfig("https://dav.example.com/dav/?token=1", "u", "p")
            }
            assertThrows(WebDavException::class.java) {
                WebDavConfig("https://dav.example.com/dav/#frag", "u", "p")
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun propfindHonorsResourceAndPropertyStatuses(): Unit = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val target = exchange.requestURI.path
            val body = if (target == "/dav/mixed/") """
                <response><href>${target}missing</href><status>HTTP/1.1 404 Not Found</status></response>
                <response><href>${target}kept</href>
                  <propstat><prop><getetag>ignored</getetag></prop><status>HTTP/1.1 404 Not Found</status></propstat>
                  <propstat><prop><getcontentlength>7</getcontentlength></prop><status>HTTP/1.1 200 OK</status></propstat>
                </response>
            """ else {
                val code = if (target.endsWith(".lock")) "404 Not Found" else "403 Forbidden"
                "<response><href>$target</href><status>HTTP/1.1 $code</status></response>"
            }
            respond(exchange, 207, "<multistatus xmlns='DAV:'>$body</multistatus>".toByteArray())
        }
        server.start()
        try {
            val c = client(server.address.port)
            assertNull(c.stat("bookmarks.xbel.lock"))
            assertEquals(403, assertThrows(WebDavHttpException::class.java) { runBlocking { c.propfind("", depth = 0) } }.code)
            assertEquals(403, assertThrows(WebDavHttpException::class.java) { runBlocking { c.list("denied") } }.code)
            val entry = c.list("mixed").single()
            assertEquals("mixed/kept", entry.path)
            assertEquals(7L, entry.contentLength)
            assertNull(entry.etag)
        } finally { server.stop(0) }
    }

    @Test
    fun propfindDepthZeroOnRootReturnsRootEntry(): Unit = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val xml = """<d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype><d:getcontentlength>-42</d:getcontentlength></d:prop></d:propstat></d:response></d:multistatus>"""
            respond(exchange, 207, xml.toByteArray(StandardCharsets.UTF_8))
        }
        server.start()
        try {
            val entries = client(server.address.port).propfind("", depth = 0)
            assertEquals(1, entries.size)
            assertEquals("", entries[0].path)
            assertTrue(entries[0].isCollection)
            assertEquals(0L, entries[0].contentLength)
        } finally {
            server.stop(0)
        }
    }

    private fun entryXml(href: String): String =
        "<d:response><d:href>$href</d:href><d:propstat><d:prop>" +
            "<d:resourcetype/><d:getcontentlength>10</d:getcontentlength>" +
            "</d:prop></d:propstat></d:response>"
}
