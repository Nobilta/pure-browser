package com.purebrowser.network

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class LocalDnsProxyTest {
    // Explicit backlog above the 64-connection burst; Windows defaults ServerSocket(0) to 50.
    private fun newOriginServer() = ServerSocket(0, 128)

    @Test fun secondAttemptUsesTheOtherAddressFamilyWithoutDroppingAddresses() {
        val v6 = InetAddress.getByName("2001:db8::1")
        val other6 = InetAddress.getByName("2001:db8::2")
        val v4 = InetAddress.getByName("192.0.2.1")
        assertEquals(listOf(v6, v4, other6), connectionOrder(listOf(v6, other6, v4)))
        assertEquals(listOf(v6, other6), connectionOrder(listOf(v6, other6)))
        assertEquals(listOf(v4, v6), connectionOrder(listOf(v4, v6)))
    }

    @Test fun connectionOrderExcludesOnlyTheProxysExactAddressAndPort() {
        val self = InetAddress.getByName("127.0.0.1")
        val otherLoopback = InetAddress.getByName("127.0.0.2")
        val ipv6Loopback = InetAddress.getByName("::1")
        val remote = InetAddress.getByName("192.0.2.1")
        val excluded = java.net.InetSocketAddress(self, 8080)
        assertEquals(
            listOf(otherLoopback, ipv6Loopback, remote),
            connectionOrder(listOf(self, otherLoopback, ipv6Loopback, remote), port = 8080, excluded = excluded),
        )
        assertEquals(
            listOf(self, ipv6Loopback, otherLoopback, remote),
            connectionOrder(listOf(self, otherLoopback, ipv6Loopback, remote), port = 9090, excluded = excluded),
        )
        assertTrue(connectionOrder(listOf(self), port = 8080, excluded = excluded).isEmpty())
    }

    private fun headers(socket: Socket): String {
        val result = StringBuilder()
        while (!result.endsWith("\r\n\r\n")) {
            val b = socket.getInputStream().read()
            check(b >= 0)
            result.append(b.toChar())
        }
        return result.toString()
    }

    @Test fun httpExchangeStopsAtBodyBoundaryEvenWhenOriginKeepsConnectionOpen() {
        for (response in listOf(
            "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK",
            "HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nOK\r\n0\r\nX-End: yes\r\n\r\n",
        )) newOriginServer().use { origin ->
            val received = java.util.concurrent.CompletableFuture<String>()
            val server = thread(isDaemon = true) {
                origin.accept().use { socket ->
                    socket.soTimeout = 3000
                    val first = headers(socket)
                    socket.getOutputStream().write(response.toByteArray())
                    received.complete(first + String(socket.getInputStream().readBytes()))
                }
            }
            LocalDnsProxy { listOf(InetAddress.getLoopbackAddress()) }.use { proxy ->
                Socket().use { client ->
                    client.connect(proxy.address); client.soTimeout = 3000
                    client.getOutputStream().write(("GET http://first.test:${origin.localPort}/ HTTP/1.1\r\n\r\n" +
                        "GET http://second.test/ HTTP/1.1\r\nCookie: private=second\r\n\r\n").toByteArray())
                    val actual = String(client.getInputStream().readBytes())
                    assertTrue(actual, actual.contains("Connection: close"))
                    assertTrue(actual, actual.endsWith(response.substringAfter("\r\n\r\n").substringAfter("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n")))
                }
            }
            assertFalse(received.get(3, TimeUnit.SECONDS).contains("second"))
            server.join(3000)
        }
    }

    @Test fun upgradeRequires101AndThenPreservesEagerBytes() {
        for (accepted in listOf(false, true)) newOriginServer().use { origin ->
            val received = java.util.concurrent.CompletableFuture<String>()
            thread(isDaemon = true) {
                origin.accept().use { socket ->
                    socket.soTimeout = 3000
                    headers(socket)
                    socket.getOutputStream().write((if (accepted)
                        "HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n"
                        else "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n").toByteArray())
                    val bytes = socket.getInputStream().readBytes()
                    if (accepted) socket.getOutputStream().write(bytes)
                    received.complete(String(bytes))
                }
            }
            LocalDnsProxy { listOf(InetAddress.getLoopbackAddress()) }.use { proxy ->
                Socket().use { client ->
                    client.connect(proxy.address); client.soTimeout = 3000
                    client.getOutputStream().write(("GET http://first.test:${origin.localPort}/ HTTP/1.1\r\n" +
                        "Connection: Upgrade\r\nUpgrade: websocket\r\n\r\neager").toByteArray())
                    val response = headers(client)
                    assertTrue(response, response.contains(if (accepted) "101" else "403"))
                    client.shutdownOutput()
                    assertEquals(if (accepted) "eager" else "", String(client.getInputStream().readBytes()))
                }
            }
            assertEquals(if (accepted) "eager" else "", received.get(3, TimeUnit.SECONDS))
        }
    }

    @Test fun parseRequestDropsProxyAuthorizationAndNormalizesHeadersUnderTurkishLocale() {
        val old = Locale.getDefault()
        Locale.setDefault(Locale("tr", "TR"))
        try {
            val request = LocalDnsProxy.parseRequest(
                "GET http://example.invalid/path HTTP/1.1\r\n" +
                    "PROXY-AUTHORIZATION: Basic secret1\r\n" +
                    "Proxy-Authorization: Basic secret2\r\n" +
                    "If-None-Match: \"v1\"\r\n" +
                    "X-Request-Id: req-1\r\n\r\n"
            )
            assertFalse(request.headers, request.headers.contains("secret1"))
            assertFalse(request.headers, request.headers.contains("secret2"))
            assertFalse(request.headers, request.headers.contains("proxy-authorization", ignoreCase = true))
            assertTrue(request.headers, request.headers.contains("if-none-match: \"v1\"\r\n"))
            assertTrue(request.headers, request.headers.contains("x-request-id: req-1\r\n"))
            assertFalse(request.headers, request.headers.contains('ı'))
            assertFalse(request.headers, request.headers.contains('İ'))
        } finally {
            Locale.setDefault(old)
        }
    }

    @Test fun connectRejectsQueryInAuthority() {
        assertThrows(IOException::class.java) { LocalDnsProxy.parseRequest("CONNECT host.test:443?x HTTP/1.1\r\n\r\n") }
    }

    @Test fun largeHeadersPreserveEagerTunnelBytes() {
        newOriginServer().use { origin ->
            val count = 40
            val body = ByteArray(4096) { (it % 251).toByte() }
            val finished = CountDownLatch(1)
            val server = thread(isDaemon = true) {
                repeat(count) {
                    origin.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val actual = socket.getInputStream().readNBytes(body.size)
                        socket.getOutputStream().write(actual)
                    }
                }
                finished.countDown()
            }
            LocalDnsProxy { listOf(InetAddress.getLoopbackAddress()) }.use { proxy ->
                repeat(count) {
                    Socket().use { client ->
                        client.soTimeout = 5_000
                        client.connect(proxy.address)
                        val request = "CONNECT example.test:${origin.localPort} HTTP/1.1\r\nX-Test: " + "x".repeat(12000) + "\r\n\r\n"
                        client.getOutputStream().write(request.toByteArray() + body)
                        assertTrue(headers(client).startsWith("HTTP/1.1 200"))
                        assertArrayEquals(body, client.getInputStream().readNBytes(body.size))
                    }
                }
            }
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            server.join(1000)
        }
    }

    @Test fun overloadAndQueuedSlowHeadersShareABoundedDeadline() {
        LocalDnsProxy(handshakeTimeoutMs = 500) { error("Incomplete requests must not resolve") }.use { proxy ->
            val clients = (0 until 64).map { Socket().apply { connect(proxy.address); soTimeout = 3_000 } }
            try {
                // No headers: the total handshake deadline releases accepted slots as well.
                clients.forEach { client ->
                    val response = client.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
                    assertTrue(response, response.isEmpty() || response.startsWith("HTTP/1.1 502"))
                }
            } finally { clients.forEach { it.close() } }
        }
    }

    @Test fun aNormalConnectionBurstQueuesAndCompletesWithoutDroppingClients() {
        newOriginServer().use { origin ->
            val entered = CountDownLatch(8)
            val proceed = CountDownLatch(1)
            val accepted = java.util.concurrent.CopyOnWriteArrayList<Socket>()
            val acceptor = thread(isDaemon = true) { repeat(20) { accepted.add(origin.accept()) } }
            LocalDnsProxy(resolve = {
                entered.countDown(); check(proceed.await(3, TimeUnit.SECONDS))
                listOf(InetAddress.getLoopbackAddress())
            }).use { proxy ->
                val clients = (0 until 20).map { Socket().apply {
                    connect(proxy.address); soTimeout = 5_000
                    getOutputStream().write("CONNECT example.test:${origin.localPort} HTTP/1.1\r\nHost: example.test\r\n\r\n".toByteArray())
                } }
                try {
                    assertTrue(entered.await(3, TimeUnit.SECONDS)); proceed.countDown()
                    clients.forEach { assertTrue(headers(it).startsWith("HTTP/1.1 200")) }
                    acceptor.join(3_000)
                    assertEquals(20, accepted.size)
                } finally { proceed.countDown(); clients.forEach { it.close() }; accepted.forEach { it.close() } }
            }
        }
    }

    @Test fun httpPostKeepsBodyAndTargetAndDropsProxyCredentials() {
        newOriginServer().use { origin ->
            val done = CountDownLatch(1)
            var received = ""
            var body = ""
            thread(isDaemon = true) {
                origin.accept().use { socket ->
                    socket.soTimeout = 3_000
                    received = headers(socket)
                    body = String(socket.getInputStream().readNBytes(7))
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK".toByteArray())
                }
                done.countDown()
            }
            val hosts = mutableListOf<String>()
            LocalDnsProxy { host -> hosts.add(host); listOf(InetAddress.getLoopbackAddress()) }.use { proxy ->
                Socket().use { client ->
                    client.soTimeout = 5_000
                    client.connect(proxy.address)
                    client.getOutputStream().write(("POST http://my_service.invalid:${origin.localPort}/a%2Fb?q=x%20y HTTP/1.1\r\n" +
                        "Host: wrong.invalid\r\nContent-Length: 7\r\nCookie: session=one\r\nProxy-Authorization: secret\r\n\r\npayload").toByteArray())
                    assertTrue(headers(client).startsWith("HTTP/1.1 200"))
                    assertEquals("OK", String(client.getInputStream().readNBytes(2)))
                }
            }
            assertTrue(done.await(3, TimeUnit.SECONDS))
            assertEquals(listOf("my_service.invalid"), hosts)
            assertTrue(received.startsWith("POST /a%2Fb?q=x%20y HTTP/1.1\r\n"))
            assertTrue(received.contains("Host: my_service.invalid:${origin.localPort}"))
            assertTrue(received.contains("cookie: session=one"))
            assertFalse(received.contains("secret"))
            assertEquals("payload", body)
        }
    }

    @Test fun connectStreamsOpaqueBytesAndPreservesHalfCloseWithBackpressure() {
        val payload = ByteArray(1024 * 1024) { (it % 251).toByte() }
        newOriginServer().use { origin ->
            val done = CountDownLatch(1)
            var received = byteArrayOf()
            thread(isDaemon = true) {
                origin.accept().use { socket ->
                    socket.soTimeout = 5_000
                    received = socket.getInputStream().readBytes()
                    // The request EOF must not close the response direction.
                    socket.getOutputStream().write(payload)
                }
                done.countDown()
            }
            LocalDnsProxy { listOf(InetAddress.getLoopbackAddress()) }.use { proxy ->
                Socket().use { client ->
                    client.soTimeout = 5_000
                    client.connect(proxy.address)
                    client.getOutputStream().write("CONNECT tls.invalid:${origin.localPort} HTTP/1.1\r\nHost: tls.invalid\r\n\r\n".toByteArray())
                    assertTrue(headers(client).startsWith("HTTP/1.1 200"))
                    client.getOutputStream().write(payload)
                    client.shutdownOutput()
                    assertArrayEquals(payload, client.getInputStream().readBytes())
                }
            }
            assertTrue(done.await(3, TimeUnit.SECONDS))
            assertArrayEquals(payload, received)
        }
    }

    @Test fun dnsFailureDoesNotFallBackToAWorkingSystemAddress() {
        LocalDnsProxy { throw java.net.UnknownHostException("resolver unavailable") }.use { proxy ->
            Socket().use { client ->
                client.connect(proxy.address)
                client.soTimeout = 5_000
                client.getOutputStream().write("CONNECT example.com:443 HTTP/1.1\r\n\r\n".toByteArray())
                assertTrue(headers(client).startsWith("HTTP/1.1 502"))
            }
        }
    }

    @Test fun closingProxyReleasesEstablishedTunnels() {
        newOriginServer().use { origin ->
            origin.soTimeout = 3_000
            val failed = java.util.concurrent.atomic.AtomicBoolean()
            LocalDnsProxy(onFailure = { failed.set(true) }) { listOf(InetAddress.getLoopbackAddress()) }.use { proxy ->
                Socket().use { client ->
                    client.soTimeout = 3_000
                    client.connect(proxy.address)
                    client.getOutputStream().write("CONNECT close.invalid:${origin.localPort} HTTP/1.1\r\n\r\n".toByteArray())
                    origin.accept().use { upstream ->
                        upstream.soTimeout = 3_000
                        assertTrue(headers(client).startsWith("HTTP/1.1 200"))
                        proxy.close()
                        assertEquals(-1, client.getInputStream().read())
                        assertEquals(-1, upstream.getInputStream().read())
                        assertFalse(failed.get())
                    }
                }
            }
        }
    }

    @Test fun interruptedRelayRetiresTheProxyAndReportsFailure() {
        val failures = java.util.concurrent.atomic.AtomicInteger()
        val notified = CountDownLatch(1)
        newOriginServer().use { origin ->
            origin.soTimeout = 3_000
            LocalDnsProxy(onFailure = { failures.incrementAndGet(); notified.countDown() }) {
                listOf(InetAddress.getLoopbackAddress())
            }.use { proxy ->
                Socket().use { client ->
                    client.soTimeout = 3_000
                    client.connect(proxy.address)
                    client.getOutputStream().write("CONNECT interrupted.invalid:${origin.localPort} HTTP/1.1\r\n\r\n".toByteArray())
                    origin.accept().use { upstream ->
                        upstream.soTimeout = 3_000
                        assertTrue(headers(client).startsWith("HTTP/1.1 200"))
                        upstream.getOutputStream().write(65)
                        assertEquals(65, client.getInputStream().read()) // The relay owns both channels now.

                        val relay = LocalDnsProxy::class.java.getDeclaredField("relay").apply { isAccessible = true }.get(proxy)
                        val worker = TunnelRelay::class.java.getDeclaredField("worker").apply { isAccessible = true }.get(relay) as Thread
                        worker.interrupt()
                        assertTrue("Relay exit did not report a proxy failure", notified.await(3, TimeUnit.SECONDS))
                        assertFalse(proxy.isRunning)
                        assertEquals(-1, client.getInputStream().read())
                        assertEquals(-1, upstream.getInputStream().read())
                        assertThrows(IOException::class.java) { Socket().use { it.connect(proxy.address, 1_000) } }
                        proxy.close()
                        assertEquals(1, failures.get())
                    }
                }
            }
        }
    }

    @Test fun plainHttpProxyPreservesTheBrowsersQuery() {
        val query = "q={a}|b^c&escaped=%2F"
        val request = LocalDnsProxy.parseRequest("GET HTTP://example.invalid:8080/path?$query HTTP/1.1\r\n\r\n")
        assertEquals("example.invalid", request.host)
        assertEquals(8080, request.port)
        assertTrue(request.headers.startsWith("GET /path?$query HTTP/1.1\r\n"))
    }

    @Test fun ipv6AndWebsocketTargetsKeepTheirAuthority() {
        val ipv6 = LocalDnsProxy.parseRequest("CONNECT [::1]:8443 HTTP/1.1\r\n\r\n")
        assertEquals("::1", ipv6.host)
        assertEquals(8443, ipv6.port)
        val ws = LocalDnsProxy.parseRequest("GET http://websocket.invalid:9000/chat HTTP/1.1\r\nConnection: keep-alive, Upgrade\r\nUpgrade: websocket\r\n\r\n")
        assertTrue(ws.headers.contains("Connection: Upgrade"))
        assertTrue(ws.headers.contains("upgrade: websocket"))
        for (target in listOf("file:///etc/passwd", "http://user:pass@example.com/", "http://example.com:99999/")) {
            assertThrows(IOException::class.java) { LocalDnsProxy.parseRequest("GET $target HTTP/1.1\r\n\r\n") }
        }
    }

    @Test fun slowResolverBeyondDeadlineEventuallyReleasesWorkersForSubsequentRequests() {
        val release = CountDownLatch(1)
        val started = CountDownLatch(8)
        newOriginServer().use { origin ->
            val server = thread(isDaemon = true) {
                origin.accept().use { socket ->
                    socket.soTimeout = 3_000
                    headers(socket)
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK".toByteArray())
                }
            }
            LocalDnsProxy(handshakeTimeoutMs = 200) { host ->
                if (host == "slow.invalid") {
                    started.countDown()
                    release.await(3, TimeUnit.SECONDS)
                    listOf(InetAddress.getLoopbackAddress())
                } else listOf(InetAddress.getLoopbackAddress())
            }.use { proxy ->
                val slowClients = (0 until 8).map {
                    Socket().apply {
                        connect(proxy.address); soTimeout = 2_000
                        getOutputStream().write("GET http://slow.invalid:${origin.localPort}/ HTTP/1.1\r\n\r\n".toByteArray())
                    }
                }
                try {
                    assertTrue(started.await(2, TimeUnit.SECONDS))
                    // All 8 slow handshakes time out on the socket while workers are blocked.
                    slowClients.forEach { it.getInputStream().readBytes() }
                    release.countDown()
                    Socket().use { fast ->
                        fast.connect(proxy.address); fast.soTimeout = 3_000
                        fast.getOutputStream().write("GET http://fast.invalid:${origin.localPort}/ HTTP/1.1\r\n\r\n".toByteArray())
                        assertTrue(headers(fast).startsWith("HTTP/1.1 200"))
                    }
                } finally {
                    release.countDown()
                    slowClients.forEach { it.close() }
                }
            }
            server.join(3_000)
        }
    }
}
