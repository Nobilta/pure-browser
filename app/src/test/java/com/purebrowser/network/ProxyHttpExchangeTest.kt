package com.purebrowser.network

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class ProxyHttpExchangeTest {
    private fun collect(output: ByteArrayOutputStream): (ByteBuffer) -> Unit = { bytes ->
        output.write(ByteArray(bytes.remaining()).also(bytes::get))
    }

    @Test fun fragmentedChunkedRequestAndTrailersStopBeforeAPipelinedRequest() {
        val exchange = ProxyHttpExchange("POST", listOf("transfer-encoding" to "chunked"))
        val output = ByteArrayOutputStream()
        val body = "3;name=value\r\nabc\r\n2\r\nde\r\n0\r\nX-Test: trailer\r\n\r\n"
        for (byte in (body + "GET http://other.test/ HTTP/1.1\r\n\r\n").toByteArray()) {
            exchange.clientBytes(ByteBuffer.wrap(byteArrayOf(byte)), collect(output))
        }
        assertEquals(body, output.toString("UTF-8"))
        assertTrue(exchange.canReadRequest) // Continue observing cancellation without forwarding pipelined bytes.
    }

    @Test fun everyResponseSplitKeepsFramingAndDropsBytesAfterTheFinalBody() {
        val responses = listOf(
            "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK",
            "HTTP/1.1 103 Early Hints\r\nLink: </app.js>\r\n\r\nHTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nOK\r\n0\r\n\r\n",
        )
        for (response in responses) for (chunk in listOf(1, 2, 7, 64, 8192)) {
            val exchange = ProxyHttpExchange("GET", emptyList())
            val output = ByteArrayOutputStream()
            (response + "unexpected").toByteArray().toList().chunked(chunk).forEach {
                exchange.serverBytes(ByteBuffer.wrap(it.toByteArray()), collect(output))
            }
            assertTrue(exchange.complete)
            assertFalse(output.toString("UTF-8").contains("unexpected"))
            assertTrue(output.toString("UTF-8").contains("Connection: close"))
        }
    }

    @Test fun headAnd204EndAtHeadersWhileCloseDelimitedResponsesEndAtEof() {
        for ((method, status) in listOf("HEAD" to "200 OK", "GET" to "204 No Content", "GET" to "304 Not Modified")) {
            val exchange = ProxyHttpExchange(method, emptyList())
            exchange.serverBytes(ByteBuffer.wrap("HTTP/1.1 $status\r\nContent-Length: 99\r\n\r\n".toByteArray())) {}
            assertTrue(exchange.complete)
        }
        val exchange = ProxyHttpExchange("GET", emptyList())
        exchange.serverBytes(ByteBuffer.wrap("HTTP/1.0 200 OK\r\n\r\nbody".toByteArray())) {}
        assertFalse(exchange.complete)
        exchange.serverEof()
        assertTrue(exchange.complete)
    }

    @Test fun ambiguousRequestFramingAndTruncatedResponseFail() {
        for (fields in listOf(
            listOf("content-length" to "1", "content-length" to "2"),
            listOf("content-length" to "1", "transfer-encoding" to "chunked"),
            listOf("content-length" to "-1"),
            listOf("transfer-encoding" to "gzip"),
        )) assertThrows(IOException::class.java) { ProxyHttpExchange("POST", fields) }
        val exchange = ProxyHttpExchange("GET", emptyList())
        exchange.serverBytes(ByteBuffer.wrap("HTTP/1.1 200 OK\r\nContent-Length: 9\r\n\r\nshort".toByteArray())) {}
        assertThrows(IOException::class.java) { exchange.serverEof() }
    }
    @Test fun chunkExtensionsAllowBadWhitespaceAndEmptyListElementsAreIgnored() {
        val exchange = ProxyHttpExchange("POST", listOf("transfer-encoding" to ", chunked, "))
        val request = ByteArrayOutputStream()
        val body = "2 \t;ext=value\r\nOK\r\n0 ;end=yes\r\n\r\n"
        exchange.clientBytes(ByteBuffer.wrap(body.toByteArray()), collect(request))
        assertEquals(body, request.toString("UTF-8"))
        val response = ByteArrayOutputStream()
        exchange.serverBytes(ByteBuffer.wrap(("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked,\r\n\r\n" + body).toByteArray()), collect(response))
        assertTrue(exchange.complete)
        assertTrue(response.toString("UTF-8").endsWith(body))
    }

    @Test fun emptyUpgradeCannotSwitchProtocols() {
        val exchange = ProxyHttpExchange("GET", listOf("connection" to "Upgrade,", "upgrade" to " , "))
        assertThrows(IOException::class.java) {
            exchange.serverBytes(ByteBuffer.wrap("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: \r\n\r\n".toByteArray())) {}
        }
    }

    @Test fun invalidRequestFieldsAreRejectedAndResponseColonWhitespaceIsRemoved() {
        for (line in listOf("Content-Length : 10", " Content-Length: 10", "Bad(Name): x", "X: a\rb", "X: a\nb", "X: a\u0000b")) {
            assertThrows(line, IOException::class.java) { ProxyHttpExchange.parseFields(listOf(line)) }
        }
        val exchange = ProxyHttpExchange("GET", emptyList())
        val response = ByteArrayOutputStream()
        exchange.serverBytes(ByteBuffer.wrap("HTTP/1.1 200 OK\r\nContent-Length \t: 2\r\n\r\nOK".toByteArray()), collect(response))
        assertTrue(exchange.complete)
        assertTrue(response.toString("UTF-8").contains("content-length: 2\r\n"))
        for (line in listOf("X: a\rb", "X: a\nb", "X: a\u0000b")) {
            assertThrows(IOException::class.java) {
                ProxyHttpExchange("GET", emptyList()).serverBytes(ByteBuffer.wrap(("HTTP/1.1 200 OK\r\n" + line + "\r\n\r\n").toByteArray())) {}
            }
        }
    }

    @Test fun headerNamesNormalizeToAsciiUnderTurkishDefaultLocale() {
        val old = Locale.getDefault()
        Locale.setDefault(Locale("tr", "TR"))
        try {
            val fields = ProxyHttpExchange.parseFields(listOf(
                "If-None-Match: \"v1\"",
                "PROXY-AUTHORIZATION: Basic secret",
                "Proxy-Authorization: Basic secret2",
                "X-Request-Id: req-1",
            ))
            assertEquals(listOf("if-none-match", "proxy-authorization", "proxy-authorization", "x-request-id"),
                fields.map { it.first })
            fields.forEach {
                assertFalse(it.first.contains('ı'))
                assertFalse(it.first.contains('İ'))
            }
        } finally {
            Locale.setDefault(old)
        }
    }

    @Test fun responseHeaderRewriteAndTokenLookupAreLocaleIndependent() {
        val old = Locale.getDefault()
        Locale.setDefault(Locale("tr", "TR"))
        try {
            val exchange = ProxyHttpExchange("GET", ProxyHttpExchange.parseFields(listOf("Connection: X-Item, UPGRADE")))
            val response = ByteArrayOutputStream()
            exchange.serverBytes(ByteBuffer.wrap(
                "HTTP/1.1 200 OK\r\nIf-None-Match: \"v1\"\r\nConnection: keep-alive\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
            ), collect(response))
            val text = response.toString(Charsets.ISO_8859_1.name())
            assertTrue(text, text.contains("if-none-match: \"v1\"\r\n"))
            assertFalse(text, text.contains("keep-alive"))
            assertFalse(text, text.contains('ı'))
            assertFalse(text, text.contains('İ'))
        } finally {
            Locale.setDefault(old)
        }
    }

}
