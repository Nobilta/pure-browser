package com.purebrowser.dlna

import android.app.Application
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/** Bind the fixture as a remote renderer; production intentionally rejects loopback endpoints. */
internal fun rendererTestAddress(): InetAddress {
    val candidates = NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
        .flatMap { it.inetAddresses.toList() }
        .filter { it is Inet4Address && it.isSiteLocalAddress }
    // VPN and tunnel interfaces own site-local addresses this host cannot connect back to, so
    // keep the first candidate a fixture can actually be reached on.
    val address = candidates.firstOrNull { candidate ->
        runCatching {
            ServerSocket(0, 1, candidate).use { server ->
                Socket().use { it.connect(InetSocketAddress(candidate, server.localPort), 500) }
            }
            true
        }.getOrDefault(false)
    }
    assumeNotNull(address)
    return requireNotNull(address)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RendererHttpTest {
    @Test fun privateAndLinkLocalRenderersRemainReachableButNonUnicastTargetsAreRejected() {
        for (ip in listOf("192.168.1.1", "10.0.0.1", "172.16.0.1", "169.254.1.2", "fe80::1", "fd00::1")) {
            assertTrue(ip, RendererHttp.allowsAddress(InetAddress.getByName(ip)))
        }
        for (ip in listOf("127.0.0.1", "127.1.2.3", "0.0.0.0", "::", "::1", "224.0.0.1", "ff02::1", "255.255.255.255")) {
            assertFalse(ip, RendererHttp.allowsAddress(InetAddress.getByName(ip)))
        }
    }

    @Test fun numericAndDnsLoopbackEndpointsNeverReachTheSocket() {
        val hits = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { hits.incrementAndGet(); it.sendResponseHeaders(204, -1); it.close() }
        server.start()
        try {
            for (host in listOf("127.0.0.1", "localhost", "[::ffff:127.0.0.1]", "[::1]")) {
                assertThrows(Exception::class.java) {
                    val request = Request.Builder().url("http://$host:${server.address.port}/").build()
                    RendererHttp.newCall(request, 1, 1).execute().close()
                }
            }
            assertEquals(0, hits.get())
        } finally { server.stop(0) }
    }

    @Test fun relativeControlsUseTheFinalDescriptionLocationAndRespectExplicitUrlBase() = runBlocking {
        val server = HttpServer.create(InetSocketAddress(rendererTestAddress(), 0), 0)
        val base = "http://${server.address.address.hostAddress}:${server.address.port}"
        val fetched = AtomicInteger()
        for ((name, urlBase) in listOf("relative" to "", "explicit" to "<URLBase>$base/services/</URLBase>")) {
            server.createContext("/start/$name") {
                it.responseHeaders.add("Location", "/v2/$name.xml")
                it.sendResponseHeaders(302, -1); it.close()
            }
            val xml = """<root>$urlBase<device><friendlyName>Fixture TV</friendlyName><serviceList>
                <service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType><controlURL>control/av</controlURL></service>
                <service><serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType><controlURL>control/rc</controlURL></service>
                </serviceList></device></root>""".toByteArray()
            server.createContext("/v2/$name.xml") {
                fetched.incrementAndGet()
                it.sendResponseHeaders(200, xml.size.toLong()); it.responseBody.use { out -> out.write(xml) }
            }
        }
        server.start()
        try {
            for ((name, directory) in listOf("relative" to "v2", "explicit" to "services")) {
                val reply = SsdpDiscovery.Reply("$base/start/$name", "fixture", null, "ssdp:all")
                val device = requireNotNull(DeviceDescription.fetch(reply))
                assertEquals("$base/$directory/control/av", device.controlUrl)
                assertEquals("$base/$directory/control/rc", device.renderingControlUrl)
            }
            assertEquals(2, fetched.get())
        } finally { server.stop(0) }
    }

    @Test fun descriptionsFollowAllowedRedirectsButNeverRedirectIntoLoopback() = runBlocking {
        val server = HttpServer.create(InetSocketAddress(rendererTestAddress(), 0), 0)
        val hits = AtomicInteger()
        val blocked = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        blocked.createContext("/") { hits.incrementAndGet(); it.sendResponseHeaders(204, -1); it.close() }
        var destination = "/device.xml"
        server.createContext("/start") {
            it.responseHeaders.add("Location", destination); it.sendResponseHeaders(302, -1); it.close()
        }
        val xml = """<root><device><friendlyName>Fixture TV</friendlyName><serviceList><service>
            <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType><controlURL>/control</controlURL>
            </service></serviceList></device></root>""".toByteArray()
        server.createContext("/device.xml") { it.sendResponseHeaders(200, xml.size.toLong()); it.responseBody.use { out -> out.write(xml) } }
        server.start(); blocked.start()
        val reply = SsdpDiscovery.Reply("http://${server.address.address.hostAddress}:${server.address.port}/start", "fixture", null, "ssdp:all")
        try {
            assertEquals("Fixture TV", DeviceDescription.fetch(reply)?.friendlyName)
            destination = "http://localhost:${blocked.address.port}/"
            assertNull(DeviceDescription.fetch(reply))
            assertEquals(0, hits.get())
        } finally { server.stop(0); blocked.stop(0) }
    }
}
