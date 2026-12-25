package com.purebrowser.translate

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
class TranslationRedirectTest {
    @Test fun keyedRequestFollowsSameOriginButNeverForwardsItsBodyToAnotherOrigin() = runBlocking {
        val destination = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val foreignCalls = AtomicInteger()
        var received = ""
        destination.createContext("/") { exchange ->
            foreignCalls.incrementAndGet(); exchange.sendResponseHeaders(500, -1); exchange.close()
        }
        origin.createContext("/cross/translate") { exchange ->
            exchange.responseHeaders.add("Location", "http://127.0.0.1:${destination.address.port}/")
            exchange.sendResponseHeaders(307, -1); exchange.close()
        }
        origin.createContext("/same/translate") { exchange ->
            exchange.responseHeaders.add("Location", "/translated")
            exchange.sendResponseHeaders(307, -1); exchange.close()
        }
        origin.createContext("/translated") { exchange ->
            received = exchange.requestBody.bufferedReader().readText()
            val body = "{\"translatedText\":\"translated\"}".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        origin.start(); destination.start()
        try {
            fun client(path: String, scheme: String = "http") = TranslationClient(TranslationSettings(provider = TranslationProvider.LIBRETRANSLATE,
                libreEndpoint = "$scheme://127.0.0.1:${origin.address.port}/$path", libreKey = "private-key"))
            try { client("cross").translateAll(listOf("original")); fail("Cross-origin redirect accepted") }
            catch (expected: TranslationException) { assertTrue(expected.message.orEmpty().contains("origin")) }
            assertEquals(0, foreignCalls.get())
            for (scheme in listOf("http", "HTTP")) {
                received = ""
                assertEquals("Endpoint scheme: $scheme", listOf("translated"), client("same", scheme).translateAll(listOf("original")))
                assertTrue(received, received.contains("private-key"))
            }
        } finally { origin.stop(0); destination.stop(0) }
    }
}
