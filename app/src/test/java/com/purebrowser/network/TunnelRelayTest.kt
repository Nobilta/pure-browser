package com.purebrowser.network

import java.net.InetSocketAddress
import java.net.Socket
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import org.junit.Assert.*
import org.junit.Test

class TunnelRelayTest {
    private fun pair(): Pair<Socket, SocketChannel> = ServerSocketChannel.open().use { listener ->
        listener.bind(InetSocketAddress("127.0.0.1", 0))
        val remote = Socket().apply { connect(listener.localAddress); soTimeout = 3000 }
        remote to listener.accept()
    }

    @Test fun resetReleasesARequestWaitingForResponse() {
        val (client, downstream) = pair()
        val (origin, upstream) = pair()
        client.use { origin.use {
            TunnelRelay { fail("Relay failed") }.use { relay ->
                relay.add(downstream, upstream, ProxyHttpExchange("GET", emptyList()))
                client.setSoLinger(true, 0)
                client.close()
                assertEquals(-1, origin.getInputStream().read())
                assertFalse(upstream.isOpen)
                assertFalse(downstream.isOpen)
            }
        } }
    }

    @Test fun ordinaryHttpWithoutResponseIsReapedEvenWithoutHalfClose() {
        val (client, downstream) = pair()
        val (origin, upstream) = pair()
        client.use { origin.use {
            TunnelRelay(halfCloseIdleMs = 200) { fail("Relay failed") }.use { relay ->
                relay.add(downstream, upstream, ProxyHttpExchange("GET", emptyList()))
                assertEquals(-1, client.getInputStream().read())
                assertEquals(-1, origin.getInputStream().read())
            }
        } }
    }

    @Test fun halfClosedTunnelWithSilentUpstreamIsReaped() {
        val (client, downstream) = pair()
        val (origin, upstream) = pair()
        client.use { origin.use {
            TunnelRelay(halfCloseIdleMs = 500) { fail("Relay failed") }.use { relay ->
                relay.add(downstream, upstream)
                client.shutdownOutput()
                assertEquals(-1, origin.getInputStream().read())
                assertTrue(upstream.isOpen)
                // Blocks until the idle deadline closes the tunnel; the socket timeout fails otherwise.
                assertEquals("", client.getInputStream().readBytes().toString(Charsets.UTF_8))
                assertFalse(downstream.isOpen)
                assertFalse(upstream.isOpen)
            }
        } }
    }

    @Test fun halfClosedTunnelWithSilentClientIsReaped() {
        val (client, downstream) = pair()
        val (origin, upstream) = pair()
        client.use { origin.use {
            TunnelRelay(halfCloseIdleMs = 500) { fail("Relay failed") }.use { relay ->
                relay.add(downstream, upstream)
                origin.shutdownOutput()
                assertEquals(-1, client.getInputStream().read())
                assertTrue(downstream.isOpen)
                // Blocks until the idle deadline closes the tunnel; the socket timeout fails otherwise.
                assertEquals("", origin.getInputStream().readBytes().toString(Charsets.UTF_8))
                assertFalse(downstream.isOpen)
                assertFalse(upstream.isOpen)
            }
        } }
    }

    @Test fun halfCloseStillReceivesAResponseButSilentPeersHaveADeadline() {
        for (reply in listOf(true, false)) {
            val (client, downstream) = pair()
            val (origin, upstream) = pair()
            client.use { origin.use {
                TunnelRelay(halfCloseIdleMs = 500) { fail("Relay failed") }.use { relay ->
                    relay.add(downstream, upstream, ProxyHttpExchange("GET", emptyList()))
                    client.shutdownOutput()
                    assertEquals(-1, origin.getInputStream().read())
                    if (reply) origin.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".toByteArray())
                    val response = client.getInputStream().readBytes().toString(Charsets.UTF_8)
                    if (reply) assertTrue(response.endsWith("\r\n\r\nOK")) else assertEquals("", response)
                    assertFalse(downstream.isOpen)
                    assertFalse(upstream.isOpen)
                }
            } }
        }
    }
}
