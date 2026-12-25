package com.purebrowser.network

import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.dnsoverhttps.DnsOverHttps
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34], application = android.app.Application::class,
    shadows = [SecureDnsTest.NumericAddresses::class])
class SecureDnsTest {
    // Robolectric's InetAddresses shadow delegates to getByName (and resolves domains).
    // Parse numeric IPv4/IPv6 literals locally without touching DNS or transitive Guava APIs.
    @org.robolectric.annotation.Implements(android.net.InetAddresses::class)
    class NumericAddresses {
        companion object {
            @JvmStatic @org.robolectric.annotation.Implementation
            fun isNumericAddress(value: String): Boolean = parseBytes(value) != null

            @JvmStatic @org.robolectric.annotation.Implementation
            fun parseNumericAddress(value: String): java.net.InetAddress =
                java.net.InetAddress.getByAddress(parseBytes(value) ?: throw IllegalArgumentException("Not a numeric address: $value"))

            private fun parseBytes(raw: String): ByteArray? {
                if (raw.isEmpty()) return null
                return if (':' in raw) parseIpv6(raw) else parseIpv4(raw)
            }

            private fun parseIpv4(raw: String): ByteArray? {
                val parts = raw.split('.')
                if (parts.size != 4) return null
                val out = ByteArray(4)
                for (i in 0 until 4) {
                    val part = parts[i]
                    if (part.isEmpty() || part.length > 3 || (part.length > 1 && part[0] == '0')) return null
                    if (!part.all { it in '0'..'9' }) return null
                    val num = part.toInt()
                    if (num !in 0..255) return null
                    out[i] = num.toByte()
                }
                return out
            }

            private fun parseIpv6(raw: String): ByteArray? {
                val stripped = if (raw.startsWith('[') && raw.endsWith(']')) return null else raw
                val zoneIdx = stripped.indexOf('%')
                val addr = if (zoneIdx >= 0) stripped.substring(0, zoneIdx) else stripped
                val doubleColon = addr.indexOf("::")
                if (doubleColon >= 0 && addr.indexOf("::", doubleColon + 2) >= 0) return null
                val (headRaw, tailRaw) = if (doubleColon >= 0) {
                    addr.substring(0, doubleColon) to addr.substring(doubleColon + 2)
                } else addr to null
                fun parseGroups(segment: String): List<Int>? {
                    if (segment.isEmpty()) return emptyList()
                    val groups = mutableListOf<Int>()
                    val parts = segment.split(':')
                    for ((index, part) in parts.withIndex()) {
                        if ('.' in part) {
                            if (index != parts.lastIndex) return null
                            val v4 = parseIpv4(part) ?: return null
                            groups += ((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF)
                            groups += ((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF)
                        } else {
                            if (part.isEmpty() || part.length > 4 || !part.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                            groups += part.toInt(16)
                        }
                    }
                    return groups
                }
                val head = parseGroups(headRaw) ?: return null
                val tail = if (tailRaw != null) parseGroups(tailRaw) ?: return null else null
                val totalGroups = head.size + (tail?.size ?: 0)
                if (tail == null && totalGroups != 8) return null
                if (tail != null && totalGroups >= 8) return null
                val zeros = if (tail != null) 8 - totalGroups else 0
                val all = buildList(8) {
                    addAll(head)
                    repeat(zeros) { add(0) }
                    if (tail != null) addAll(tail)
                }
                val bytes = ByteArray(16)
                for (i in 0 until 8) {
                    bytes[i * 2] = (all[i] ushr 8).toByte()
                    bytes[i * 2 + 1] = (all[i] and 0xFF).toByte()
                }
                return bytes
            }
        }
    }
    @Test fun routingMatchesDomainBoundariesAndHonorsBothModesAndEmptyLists() {
        val domains = secureDnsDomains("Example.COM., sub.example.com 例子.测试，EXAMPLE.COM")!!
        assertEquals("example.com\nsub.example.com\nxn--fsqu00a.xn--0zwm56d", domains)
        val include = SecureDnsSettings(enabled = true, scope = SecureDnsScope.INCLUDE, domains = domains)
        for (name in listOf("example.com", "sub.example.com", "a.b.example.com", "xn--fsqu00a.xn--0zwm56d")) {
            assertTrue(include.usesDoh(name))
            assertFalse(include.copy(scope = SecureDnsScope.EXCLUDE).usesDoh(name))
        }
        for (name in listOf("notexample.com", "example.com.attacker.test", "cdn.test")) {
            assertFalse(include.usesDoh(name))
            assertTrue(include.copy(scope = SecureDnsScope.EXCLUDE).usesDoh(name))
        }
        assertFalse(include.copy(domains = "").usesDoh("example.com"))
        assertTrue(include.copy(scope = SecureDnsScope.EXCLUDE, domains = "").usesDoh("example.com"))
        for (scope in SecureDnsScope.entries) {
            assertFalse(include.copy(enabled = false, scope = scope).usesDoh("example.com"))
        }
        assertTrue(include.copy(scope = SecureDnsScope.ALL).usesDoh("unlisted.test"))
    }

    @Test fun domainInputRejectsAmbiguousRulesAndAcceptsInternalNames() {
        for (value in listOf("https://example.com", "example.com/path", "example.com:443", "*.example.com",
            ".example.com", "example..com", "example.com..", "127.0.0.1", "[::1]", "-bad.test", "bad_.test")) {
            assertNull(value, secureDnsDomains(value))
        }
        assertEquals("printer\nservice.lan", secureDnsDomains("Printer service.lan"))
        assertEquals("", secureDnsDomains("  \n"))
    }

    @Test fun allProvidersUseBootstrapAndEncryptedWireQueriesForBothAddressFamilies() {
        for (provider in SecureDnsProvider.entries.filter { it != SecureDnsProvider.CUSTOM }) {
            val queries = CopyOnWriteArrayList<Int>()
            val client = secureDnsClient().newBuilder().addInterceptor { chain ->
                val request = chain.request()
                assertEquals(provider.endpoint, request.url.toString())
                assertEquals("https", request.url.scheme)
                assertEquals("POST", request.method)
                assertEquals("application/dns-message", request.header("Accept"))
                val buffer = okio.Buffer()
                request.body!!.writeTo(buffer)
                val query = buffer.readByteArray()
                val type = query[query.size - 3].toInt() and 255
                queries.add(type)
                val address = if (type == 1) byteArrayOf(192.toByte(), 0, 2, 1) else ByteArray(16).apply { this[15] = 1 }
                val reply = query.copyOf().apply { this[2] = 0x81.toByte(); this[3] = 0x80.toByte(); this[7] = 1 } +
                    byteArrayOf(0xc0.toByte(), 12, 0, type.toByte(), 0, 1, 0, 0, 0, 30, 0, address.size.toByte()) + address
                Response.Builder().request(request).protocol(Protocol.HTTP_2).code(200).message("OK")
                    .body(reply.toResponseBody()).build()
            }.build()
            try {
                val dns = provider.resolver(client) as DnsOverHttps
                assertTrue(dns.client.dns.lookup(dns.url.host).isNotEmpty())
                assertThrows(UnknownHostException::class.java) { dns.client.dns.lookup("unexpected-bootstrap.invalid") }
                val answers = dns.lookup("website.invalid")
                assertEquals(setOf(1, 28), queries.toSet())
                assertEquals(2, answers.size)
                assertTrue(answers.any { it.hostAddress == "192.0.2.1" })
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    @Test fun customEndpointUsesOnlyItsOwnBootstrapAndValidatesUserInput() {
        val client = secureDnsClient()
        try {
            val settings = SecureDnsSettings(provider = SecureDnsProvider.CUSTOM,
                customUrl = "https://custom.invalid/query?token=private", customBootstrap = "192.0.2.1, 2001:db8::1")
            val dns = settings.resolver(client) as DnsOverHttps
            assertEquals(2, dns.client.dns.lookup("custom.invalid").size)
            assertThrows(UnknownHostException::class.java) { dns.client.dns.lookup("website.invalid") }
            val systemBootstrap = settings.copy(customUrl = "https://localhost/query", customBootstrap = "").resolver(client) as DnsOverHttps
            assertTrue(systemBootstrap.client.dns.lookup("localhost").isNotEmpty())
            assertThrows(UnknownHostException::class.java) { systemBootstrap.client.dns.lookup("website.invalid") }
            for (url in listOf("http://resolver.test/query", "https:resolver.test", "https://u:p@resolver.test/query", "https://resolver.test/query#fragment", "https://resolver.test/{dns}"))
                assertNull(secureDnsUrl(url))
            for (ips in listOf("example.com", "256.1.1.1", "1.1.1", "1.1.1.1,invalid", "::::", "2606:", "dead:beef", "123.456"))
                assertNull(bootstrapAddresses(ips))
            assertNotNull(secureDnsUrl("https://[::1]:443/dns-query"))
            assertEquals(0, bootstrapAddresses("")!!.size)
        } finally { client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown() }
    }

    @Test fun failedEncryptedQueriesAreNotReplacedWithSystemDns() {
        val client = secureDnsClient().newBuilder().addInterceptor { throw java.io.IOException("DoH unreachable") }.build()
        try {
            val dns = SecureDnsProvider.DNSPOD.resolver(client)
            assertThrows(UnknownHostException::class.java) { dns.lookup("example.com") }
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }
}
