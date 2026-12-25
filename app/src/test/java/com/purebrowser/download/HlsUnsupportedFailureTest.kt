package com.purebrowser.download

import android.app.Application
import android.content.Context
import com.purebrowser.R
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.junit.After
import org.junit.Before
import org.robolectric.annotation.Config
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Deterministically unsupported HLS inputs vs. truncations and input failures, via DownloadHandler. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HlsUnsupportedFailureTest {

    private val MAX_PLAYLIST_BYTES = 4 * 1024 * 1024
    private lateinit var server: HttpServer
    private val routes = ConcurrentHashMap<String, (HttpExchange) -> Unit>()
    private val requests = ConcurrentHashMap<String, AtomicInteger>()

    @Before fun setUp() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool { task -> Thread(task).apply { isDaemon = true } }
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            requests.computeIfAbsent(path) { AtomicInteger() }.incrementAndGet()
            val route = routes[path]
            if (route == null) exchange.sendResponseHeaders(404, -1) else route(exchange)
            runCatching { exchange.close() }
        }
        server.start()
    }

    @After fun tearDown() {
        server.stop(0)
    }

    private fun url(path: String) = "http://127.0.0.1:${server.address.port}$path"
    private fun count(path: String) = requests[path]?.get() ?: 0

    private fun serveBytes(body: ByteArray, chunked: Boolean = false) = { exchange: HttpExchange ->
        // responseLength 0 uses chunked transfer encoding (no Content-Length).
        exchange.sendResponseHeaders(200, if (chunked) 0 else body.size.toLong())
        try {
            exchange.responseBody.use { it.write(body) }
        } catch (_: IOException) {
        }
    }

    private fun serveTruncated(declared: Int, actual: Int) = { exchange: HttpExchange ->
        exchange.sendResponseHeaders(200, declared.toLong())
        try {
            exchange.responseBody.write(ByteArray(actual) { 'x'.code.toByte() })
            exchange.responseBody.flush()
        } catch (_: IOException) {
        } finally {
            exchange.close()
        }
    }

    private fun mediaPlaylistWithKey(keyUri: String) =
        "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"$keyUri\"\n#EXTINF:1,\nseg.ts\n#EXT-X-ENDLIST\n".toByteArray()

    private suspend fun assertUnsupportedOnce(
        path: String,
        expectedCounts: Map<String, Int>,
        response: DownloadResponse? = null,
    ) {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        try {
            val mime = if (response != null) "application/vnd.apple.mpegurl" else null
            val outcome = handler.enqueueOrGetExisting(
                url(path), null, null, mime, response = response,
            )
            val id = (outcome as DownloadHandler.EnqueueOutcome.Started).id
            val failed = awaitFailed(handler, id)
            assertEquals(DownloadFailure.UNSUPPORTED, failed.failure)
            assertEquals(context.getString(R.string.download_error_unsupported), promptText(context, failed))
            expectedCounts.forEach { (route, expected) -> assertEquals("requests for $route", expected, count(route)) }
        } finally {
            handler.closeAndAwait()
        }
    }

    @Test fun shortKeyWithContentLengthFailsOnceAsUnsupported() = runBlocking {
        routes["/media.m3u8"] = serveBytes(mediaPlaylistWithKey("short.key"))
        routes["/short.key"] = serveBytes(ByteArray(8) { 1 })
        assertUnsupportedOnce("/media.m3u8", mapOf("/media.m3u8" to 1, "/short.key" to 1, "/seg.ts" to 0))
    }

    @Test fun longKeyWithContentLengthFailsOnceAsUnsupported() = runBlocking {
        routes["/media.m3u8"] = serveBytes(mediaPlaylistWithKey("long.key"))
        routes["/long.key"] = serveBytes(ByteArray(32) { 1 })
        assertUnsupportedOnce("/media.m3u8", mapOf("/media.m3u8" to 1, "/long.key" to 1, "/seg.ts" to 0))
    }

    @Test fun shortKeyWithoutContentLengthFailsOnceAsUnsupported() = runBlocking {
        routes["/media.m3u8"] = serveBytes(mediaPlaylistWithKey("short.key"))
        routes["/short.key"] = serveBytes(ByteArray(8) { 1 }, chunked = true)
        assertUnsupportedOnce("/media.m3u8", mapOf("/media.m3u8" to 1, "/short.key" to 1, "/seg.ts" to 0))
    }

    @Test fun longKeyWithoutContentLengthFailsOnceAsUnsupported() = runBlocking {
        routes["/media.m3u8"] = serveBytes(mediaPlaylistWithKey("long.key"))
        routes["/long.key"] = serveBytes(ByteArray(32) { 1 }, chunked = true)
        assertUnsupportedOnce("/media.m3u8", mapOf("/media.m3u8" to 1, "/long.key" to 1, "/seg.ts" to 0))
    }

    @Test fun oversizedPlaylistWithContentLengthFailsOnceAsUnsupported() = runBlocking {
        routes["/big.m3u8"] = serveBytes(ByteArray(MAX_PLAYLIST_BYTES + 1) { 'a'.code.toByte() })
        assertUnsupportedOnce("/big.m3u8", mapOf("/big.m3u8" to 1))
    }

    @Test fun oversizedPlaylistWithoutContentLengthFailsOnceAsUnsupported() = runBlocking {
        routes["/big.m3u8"] = serveBytes(ByteArray(MAX_PLAYLIST_BYTES + 1) { 'a'.code.toByte() }, chunked = true)
        assertUnsupportedOnce("/big.m3u8", mapOf("/big.m3u8" to 1))
    }

    @Test fun masterPlaylistChainOverHopLimitFailsOnceAsUnsupported() = runBlocking {
        for (i in 0..4) {
            routes["/m$i.m3u8"] = serveBytes("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nm${i + 1}.m3u8\n".toByteArray())
        }
        routes["/m5.m3u8"] = serveBytes("#EXTM3U\n#EXTINF:1,\nseg.ts\n#EXT-X-ENDLIST\n".toByteArray())
        assertUnsupportedOnce("/m0.m3u8", mapOf(
            "/m0.m3u8" to 1, "/m1.m3u8" to 1, "/m2.m3u8" to 1, "/m3.m3u8" to 1, "/m4.m3u8" to 0, "/seg.ts" to 0,
        ))
    }

    @Test fun handedOverOversizedInitialPlaylistFailsOutsideRetryLoopAsUnsupported() = runBlocking {
        val bytes = ByteArray(MAX_PLAYLIST_BYTES + 1) { 'a'.code.toByte() }
        assertUnsupportedOnce(
            "/never-fetched.m3u8",
            mapOf("/never-fetched.m3u8" to 0, "/seg.ts" to 0),
            response = DownloadResponse(bytes.inputStream(), bytes.size.toLong()),
        )
    }

    @Test fun handedOverMasterWithOversizedChildPlaylistFailsChildOnceAsUnsupported() = runBlocking {
        val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nchild.m3u8\n".toByteArray()
        routes["/child.m3u8"] = serveBytes(ByteArray(MAX_PLAYLIST_BYTES + 1) { 'a'.code.toByte() })
        assertUnsupportedOnce(
            "/handed-master.m3u8",
            mapOf("/handed-master.m3u8" to 0, "/child.m3u8" to 1, "/seg.ts" to 0),
            response = DownloadResponse(master.inputStream(), master.size.toLong()),
        )
    }

    @Test fun handedOverMasterChainOverHopLimitFailsChildOnceAsUnsupported() = runBlocking {
        val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nm1.m3u8\n".toByteArray()
        for (i in 1..4) {
            routes["/m$i.m3u8"] = serveBytes("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nm${i + 1}.m3u8\n".toByteArray())
        }
        assertUnsupportedOnce(
            "/handed-master.m3u8",
            mapOf("/handed-master.m3u8" to 0, "/m1.m3u8" to 1, "/m2.m3u8" to 1, "/m3.m3u8" to 1, "/m4.m3u8" to 0),
            response = DownloadResponse(master.inputStream(), master.size.toLong()),
        )
    }

    @Test fun handedOverInitialPlaylistNetworkReadFailureOutsideRetryLoopStaysNetwork() = runBlocking {
        val context = connectedContext()
        val readCalls = AtomicInteger()
        val body = object : InputStream() {
            private var remaining = 1024
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                readCalls.incrementAndGet()
                if (remaining <= 0) throw SocketException("simulated playlist body network drop")
                val count = minOf(remaining, len)
                java.util.Arrays.fill(b, off, off + count, '#'.code.toByte())
                remaining -= count
                return count
            }
        }
        val handler = DownloadHandler(context)
        try {
            val outcome = handler.enqueueOrGetExisting(
                url("/handed-read-fail.m3u8"), null, null, "application/vnd.apple.mpegurl",
                response = DownloadResponse(body, 8192),
            )
            val id = (outcome as DownloadHandler.EnqueueOutcome.Started).id
            val failed = awaitFailed(handler, id)
            assertEquals(DownloadFailure.NETWORK, failed.failure)
            assertEquals(context.getString(R.string.download_error_network), promptText(context, failed))
            assertEquals(0, count("/handed-read-fail.m3u8"))
            assertEquals(0, count("/seg.ts"))
            // 16 KB buffer reads the 1024 bytes once, then the next read throws: one pass, no retry.
            assertEquals(2, readCalls.get())
        } finally {
            handler.closeAndAwait()
        }
    }

    @Test fun truncatedPlaylistRetriesAndReportsNetworkFailure() = runBlocking {
        routes["/trunc.m3u8"] = serveTruncated(declared = 8192, actual = 2048)
        val context = connectedContext()
        val handler = DownloadHandler(context)
        try {
            val id = (handler.enqueueOrGetExisting(url("/trunc.m3u8"), null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
            val failed = awaitFailed(handler, id)
            assertEquals(DownloadFailure.NETWORK, failed.failure)
            assertEquals(context.getString(R.string.download_error_network), promptText(context, failed))
            assertEquals(3, count("/trunc.m3u8"))
            assertEquals(0, count("/seg.ts"))
        } finally {
            handler.closeAndAwait()
        }
    }

    @Test fun truncatedKeyRetriesAndReportsNetworkFailure() = runBlocking {
        routes["/media.m3u8"] = serveBytes(mediaPlaylistWithKey("trunc.key"))
        routes["/trunc.key"] = serveTruncated(declared = 16, actual = 8)
        val context = connectedContext()
        val handler = DownloadHandler(context)
        try {
            val id = (handler.enqueueOrGetExisting(url("/media.m3u8"), null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
            val failed = awaitFailed(handler, id)
            assertEquals(DownloadFailure.NETWORK, failed.failure)
            assertEquals(context.getString(R.string.download_error_network), promptText(context, failed))
            assertEquals(3, count("/media.m3u8"))
            assertEquals(3, count("/trunc.key"))
            assertEquals(0, count("/seg.ts"))
        } finally {
            handler.closeAndAwait()
        }
    }

    private suspend fun awaitFailed(handler: DownloadHandler, id: Long): DownloadItem {
        val failed = withTimeout(15_000) {
            handler.downloads.first { list -> list.any { it.id == id && it.status == DownloadStatus.FAILED } }
                .first { it.id == id }
        }
        withTimeout(10_000) {
            while ((registry(handler, "jobs") as Map<*, *>).containsKey(id)) delay(10)
        }
        return failed
    }

    private fun registry(handler: DownloadHandler, name: String): Any =
        DownloadHandler::class.java.getDeclaredField(name).apply { isAccessible = true }.get(handler)

    private fun promptText(context: Context, item: DownloadItem): String = context.getString(
        when (item.failure) {
            DownloadFailure.AUTHORIZATION -> R.string.download_error_authorization
            DownloadFailure.NOT_FOUND -> R.string.download_error_not_found
            DownloadFailure.SERVER -> R.string.download_error_server
            DownloadFailure.STORAGE -> R.string.download_error_storage
            DownloadFailure.SOURCE_UNAVAILABLE -> R.string.download_error_source
            DownloadFailure.NETWORK -> R.string.download_error_network
            DownloadFailure.UNSUPPORTED -> R.string.download_error_unsupported
            DownloadFailure.CANNOT_RESUME -> R.string.download_link_cannot_resume
            null -> R.string.download_error_unknown
        },
    )
}
