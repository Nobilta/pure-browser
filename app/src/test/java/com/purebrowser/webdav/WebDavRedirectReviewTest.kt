package com.purebrowser.webdav

import android.app.Application
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebDavRedirectReviewTest {
    private fun okPropfind(xml: String, out: com.sun.net.httpserver.HttpExchange) {
        val b = xml.toByteArray(Charsets.UTF_8)
        out.sendResponseHeaders(207, b.size.toLong())
        out.responseBody.use { it.write(b) }
    }

    @Test fun mkcol301IsNotTreatedAsAlreadyExisting() : Unit = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            ex.responseHeaders.add("Location", "/elsewhere/")
            ex.sendResponseHeaders(301, -1)
            ex.close()
        }
        server.start()
        try {
            val client = WebDavClient(WebDavConfig("http://127.0.0.1:${server.address.port}/", "u", "p", allowCleartextHttp = true))
            assertThrows(WebDavHttpException::class.java) { runBlocking { client.mkcol("PureBrowser") } }
        } finally {
            server.stop(0)
        }
    }

    @Test fun sameOrigin307PropfindRedirectUnderBaseUsesFinalCollectionAndSafePaths() : Unit = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/sub/") { ex ->
            ex.responseHeaders.add("Location", "/real-sub/")
            ex.sendResponseHeaders(307, -1)
            ex.close()
        }
        server.createContext("/real-sub/") { ex ->
            if (ex.requestMethod == "GET") {
                val b = "payload".toByteArray()
                ex.sendResponseHeaders(200, b.size.toLong())
                ex.responseBody.use { it.write(b) }
            } else {
                okPropfind(
                    """<d:multistatus xmlns:d="DAV:">
                       <d:response><d:href>/real-sub/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                       <d:response><d:href>/real-sub/a.pb</d:href><d:propstat><d:prop><d:getcontentlength>7</d:getcontentlength></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                       </d:multistatus>""",
                    ex,
                )
            }
        }
        server.start()
        try {
            val client = WebDavClient(WebDavConfig("http://127.0.0.1:${server.address.port}/", "u", "p", allowCleartextHttp = true))
            val entries = client.list("sub")
            assertEquals(1, entries.size)
            assertEquals("real-sub/a.pb", entries[0].path)
            assertEquals("payload", client.getText(entries[0].path).first)
        } finally {
            server.stop(0)
        }
    }
}
