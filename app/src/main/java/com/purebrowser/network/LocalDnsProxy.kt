package com.purebrowser.network

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Keep the resolver's preferred address but try the other family before a second timeout. */
internal fun connectionOrder(
    addresses: List<InetAddress>,
    port: Int = -1,
    excluded: InetSocketAddress? = null,
): List<InetAddress> {
    val filtered = if (excluded != null && port == excluded.port) {
        val excludedBytes = excluded.address.address
        addresses.filterNot { it.address.contentEquals(excludedBytes) }
    } else addresses
    val first = filtered.firstOrNull() ?: return filtered
    val alternate = filtered.indexOfFirst { it.javaClass != first.javaClass }
    if (alternate <= 1) return filtered
    return filtered.toMutableList().apply { add(1, removeAt(alternate)) }
}

/** HTTP forwarding and opaque CONNECT tunnels. TLS, cookies and redirects remain with the caller. */
internal class LocalDnsProxy(
    private val bind: (java.net.Socket) -> Unit = {},
    private val handshakeTimeoutMs: Long = 10_000,
    private val onFailure: () -> Unit = {},
    private val resolve: (String) -> List<InetAddress>,
) : Closeable {
    private val listener = ServerSocketChannel.open().apply {
        socket().bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
    }
    val address = listener.localAddress as InetSocketAddress
    val proxy = Proxy(Proxy.Type.HTTP, address)
    // Closing the listener wakes the acceptor, which owns proxy-wide failure and cleanup.
    private val relay = TunnelRelay { runCatching { listener.close() } }
    // Established tunnels use the relay, not these workers. A bounded queue absorbs page-load
    // bursts; every accepted request shares one deadline across queueing and connecting.
    private val handshakes = ThreadPoolExecutor(8, 8, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(32),
        { task -> Thread(task, "browser-proxy-connect").apply { isDaemon = true } })
    private val deadlines = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "browser-proxy-deadline").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val connecting = ConcurrentHashMap.newKeySet<SocketChannel>()
    @Volatile private var running = true
    val isRunning: Boolean get() = running
    private val acceptor = thread(name = "browser-proxy-accept", isDaemon = true) {
        try {
            while (running) {
                val client = listener.accept()
                connecting.add(client)
                val task = Handshake(client)
                try { task.schedule(); handshakes.execute(task) }
                catch (_: RejectedExecutionException) {
                    task.finish()
                }
            }
        } catch (_: IOException) {
            // Stop the whole route if its listener fails; never leave a dead proxy cached
            // with live handshakes or sockets accepting no further work.
            val failed = running
            shutdown(awaitTermination = false)
            if (failed) onFailure()
        }
    }

    private inner class Handshake(private val client: SocketChannel) : Runnable {
        private var upstream: SocketChannel? = null
        private var transferred = false
        private var deadline: java.util.concurrent.ScheduledFuture<*>? = null
        fun schedule() {
            deadline = deadlines.schedule({
                synchronized(client) {
                    if (!transferred) {
                        runCatching { client.close() }
                        runCatching { upstream?.close() }
                        handshakes.remove(this)
                        connecting.remove(client)
                    }
                }
            }, handshakeTimeoutMs, TimeUnit.MILLISECONDS)
        }
        fun finish() {
            deadline?.cancel(false)
            connecting.remove(client)
            upstream?.let(connecting::remove)
            if (!transferred) { runCatching { client.close() }; runCatching { upstream?.close() } }
        }
        override fun run() {
            var responseStarted = false
            try {
                client.socket().soTimeout = handshakeTimeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val input = client.socket().getInputStream()
                val bytes = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var delimiter = 0
                var tailStart = 0
                var count = 0
                while (delimiter != 4) {
                    count = input.read(buffer)
                    if (count < 0) throw IOException("Incomplete proxy request")
                    tailStart = count
                    for (index in 0 until count) {
                        val byte = buffer[index].toInt() and 0xff
                        delimiter = when {
                            byte == (if (delimiter % 2 == 0) 13 else 10) -> delimiter + 1
                            byte == 13 -> 1
                            else -> 0
                        }
                        if (bytes.size() + index + 1 > 64 * 1024) throw IOException("Proxy headers too large")
                        if (delimiter == 4) { tailStart = index + 1; break }
                    }
                    bytes.write(buffer, 0, tailStart)
                }
                val request = parseRequest(bytes.toString(Charsets.ISO_8859_1.name()))
                var lastFailure: IOException? = null
                val addresses = connectionOrder(resolve(request.host), request.port, address)
                for ((index, ip) in addresses.withIndex()) {
                    val candidate = synchronized(client) {
                        if (!running || !client.isOpen) throw IOException("Proxy request ended")
                        SocketChannel.open().also { upstream = it; connecting.add(it) }
                    }
                    try {
                        if (!running) throw IOException("Proxy closed")
                        bind(candidate.socket())
                        val timeout = if (index == 0 && addresses.size > 1) {
                            // DNS and queue time also count against the handshake deadline.
                            (deadline!!.getDelay(TimeUnit.MILLISECONDS) / 2).coerceIn(1L, 5_000L).toInt()
                        } else 5_000
                        candidate.socket().connect(InetSocketAddress(ip, request.port), timeout)
                        break
                    } catch (error: IOException) {
                        lastFailure = error
                        connecting.remove(candidate)
                        candidate.close()
                        synchronized(client) { upstream = null }
                    }
                }
                val remote = upstream ?: throw lastFailure ?: IOException("No DNS addresses")
                if (request.tunnel) {
                    responseStarted = true
                    client.socket().getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                } else {
                    remote.socket().getOutputStream().write(request.headers.toByteArray(Charsets.ISO_8859_1))
                }
                // Preserve eager CONNECT/TLS or HTTP body bytes read with the final header chunk.
                val eager = buffer.copyOfRange(tailStart, count)
                synchronized(client) {
                    if (!client.isOpen || !running) throw IOException("Proxy request ended")
                    client.socket().soTimeout = 0
                    relay.add(client, remote, request.exchange, eager)
                    transferred = true
                    deadline?.cancel(false)
                }
            } catch (_: IOException) {
                // No direct-network fallback. The caller receives a normal failed proxy connection.
                if (!responseStarted) runCatching { client.socket().getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray()) }
            } finally {
                finish()
            }
        }
    }

    internal data class Request(val host: String, val port: Int, val tunnel: Boolean, val headers: String,
        val exchange: ProxyHttpExchange? = null)

    internal companion object {
        fun parseRequest(headers: String): Request {
            val lines = headers.removeSuffix("\r\n\r\n").split("\r\n")
            val first = lines.first().split(' ')
            if (first.size != 3 || first[0].isEmpty() || first[0].any { !ProxyHttpExchange.tokenChar(it) } ||
                first[2] !in listOf("HTTP/1.1", "HTTP/1.0")) throw IOException("Invalid proxy request")
            val tunnel = first[0] == "CONNECT"
            val targetText = first[1]
            // Parse the authority and path separately to preserve the WebView's raw query.
            val query = if (!tunnel && '?' in targetText) targetText.substringAfter('?') else null
            if (query?.any { it == '#' || it.isISOControl() } == true) throw IOException("Invalid proxy query")
            val uri = try { URI(if (tunnel) "https://$targetText" else targetText.substringBefore('?')) }
                catch (error: java.net.URISyntaxException) { throw IOException("Invalid proxy target", error) }
            val authority = uri.rawAuthority ?: throw IOException("Missing proxy host")
            val parsed = ("${if (tunnel) "https" else "http"}://$authority/").toHttpUrlOrNull()
                ?: throw IOException("Invalid proxy host")
            val host = parsed.host
            val port = parsed.port
            if ('@' in authority || '\\' in authority || uri.fragment != null ||
                (!tunnel && !uri.scheme.equals("http", ignoreCase = true)) || (tunnel && (!uri.rawPath.isNullOrEmpty() || uri.rawQuery != null))) throw IOException("Invalid proxy target")
            if (tunnel) return Request(host, port, true, "")
            val fields = ProxyHttpExchange.parseFields(lines.drop(1))
            val upgrade = fields.any { it.first == "upgrade" && it.second.split(',').any { token -> token.trim(' ', '\t').isNotEmpty() } } && fields.any {
                it.first == "connection" && it.second.split(',').any { token -> token.trim().equals("upgrade", true) }
            }
            val path = uri.rawPath.takeUnless { it.isNullOrEmpty() } ?: "/"
            val target = path + (query?.let { "?$it" } ?: "")
            val forwarded = fields.filter { it.first !in setOf("proxy-connection", "proxy-authorization", "connection", "host") }
            // One HTTP exchange per upstream connection. CONNECT/WebSocket streams remain persistent.
            val rewritten = buildString {
                append("${first[0]} $target ${first[2]}\r\nHost: ${uri.rawAuthority}\r\n")
                forwarded.forEach { (name, value) -> append("$name: $value\r\n") }
                append("Connection: ${if (upgrade) "Upgrade" else "close"}\r\n\r\n")
            }
            return Request(host, port, false, rewritten, ProxyHttpExchange(first[0], fields))
        }
    }

    fun shutdown(awaitTermination: Boolean) {
        running = false
        runCatching { listener.close() }
        handshakes.shutdownNow()
        deadlines.shutdownNow()
        connecting.forEach { runCatching { it.close() } }
        relay.shutdown(awaitTermination)
        if (awaitTermination) acceptor.join(2_000)
    }

    override fun close() = shutdown(awaitTermination = true)
}
