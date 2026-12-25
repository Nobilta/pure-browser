package com.purebrowser.download

import android.app.Application
import android.content.Context
import com.purebrowser.R
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Local storage failures vs. input stream failures through the DownloadHandler production entry. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DownloadStorageFailureTest {

    @Test fun httpTemporaryFileFailureIsStorageWithoutRetryAndKeepsCheckpointAndTemp() = runBlocking {
        val context = connectedContext()
        DownloadSettingsRepository(context).setThreadCount(1)
        val body = ByteArray(64 * 1024) { (it % 251).toByte() }
        val fullGets = AtomicInteger()
        val rangeProbes = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        val tempDirHolder = java.util.concurrent.atomic.AtomicReference<File>()
        server.createContext("/file.bin") { exchange ->
            val tempDir = tempDirHolder.get() ?: File(context.cacheDir, "unused")
            if (exchange.requestHeaders.getFirst("Range") == "bytes=0-0") {
                rangeProbes.incrementAndGet()
                exchange.responseHeaders.add("Content-Range", "bytes 0-0/${body.size}")
                exchange.responseHeaders.add("ETag", "\"storage-test\"")
                exchange.sendResponseHeaders(206, 1L)
                exchange.responseBody.use { it.write(body[0].toInt()) }
            } else {
                fullGets.incrementAndGet()
                // Runs before response headers: the client is still opening the connection and has
                // finished recreating the temporary directory for this attempt.
                val part = File(tempDir, "part-0")
                if (!part.isDirectory) part.mkdirs()
                val marker = File(part, "keep")
                if (!marker.isFile) marker.writeText("marker")
                exchange.responseHeaders.add("ETag", "\"storage-test\"")
                exchange.sendResponseHeaders(200, body.size.toLong())
                try {
                    exchange.responseBody.use { it.write(body) }
                } catch (_: IOException) {
                }
            }
            exchange.close()
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}/file.bin"
        val handler = DownloadHandler(context)
        try {
            awaitStartupCleanup(handler)
            val predicted = peekNextLocalId(handler)
            tempDirHolder.set(tempDirectory(context, predicted))
            val started = handler.enqueueOrGetExisting(url, null, null, "application/octet-stream") as DownloadHandler.EnqueueOutcome.Started
            assertEquals(predicted, started.id)
            val id = started.id
            val failed = awaitFailed(handler, id)
            assertEquals(DownloadFailure.STORAGE, failed.failure)
            assertEquals(context.getString(R.string.download_error_storage), promptText(context, failed))
            assertEquals(1, fullGets.get())
            assertEquals(0, rangeProbes.get())
            val tempDir = tempDirectory(context, id)
            val checkpoint = DownloadCheckpoint.read(tempDir, url)
            assertNotNull(checkpoint)
            assertEquals(body.size.toLong(), checkpoint!!.total)
            val part = File(tempDir, "part-0")
            assertTrue("Failed part must not be replaced by a partial regular file", part.isDirectory)
            assertTrue(File(part, "keep").isFile)
        } finally {
            handler.closeAndAwait()
            server.stop(0)
        }
    }

    @Test fun httpInputStreamNetworkFailureStillRetriesAndKeepsCheckpointAndNetworkPrompt() = runBlocking {
        val context = connectedContext()
        DownloadSettingsRepository(context).setThreadCount(1)
        val fullSize = 256 * 1024
        val calls = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/unstable.bin") { exchange ->
            calls.incrementAndGet()
            exchange.responseHeaders.add("ETag", "\"network-test\"")
            exchange.sendResponseHeaders(200, fullSize.toLong())
            try {
                exchange.responseBody.write(ByteArray(2048) { 7 }, 0, 2048)
                exchange.responseBody.flush()
            } catch (_: IOException) {
            } finally {
                exchange.close()
            }
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}/unstable.bin"
        val handler = DownloadHandler(context)
        try {
            val id = (handler.enqueueOrGetExisting(url, null, null, "application/octet-stream") as DownloadHandler.EnqueueOutcome.Started).id
            val failed = awaitFailed(handler, id)
            assertEquals(DownloadFailure.NETWORK, failed.failure)
            assertEquals(context.getString(R.string.download_error_network), promptText(context, failed))
            assertEquals(3, calls.get())
            val tempDir = tempDirectory(context, id)
            val checkpoint = DownloadCheckpoint.read(tempDir, url)
            assertNotNull(checkpoint)
            val part = File(tempDir, "part-0")
            assertTrue(part.isFile)
            assertTrue(part.length() < fullSize)
        } finally {
            handler.closeAndAwait()
            server.stop(0)
        }
    }

    @Test fun ftpPartOpenFailureIsStorageWithoutRetry() = runBlocking {
        val context = connectedContext()
        val payload = ByteArray(32 * 1024) { (it % 127).toByte() }
        FakeFtpServer(payload).use { server ->
            val handler = DownloadHandler(context)
            try {
                awaitStartupCleanup(handler)
                val predicted = peekNextLocalId(handler)
                val tempDir = tempDirectory(context, predicted)
                assertTrue(tempDir.mkdirs())
                val part = File(tempDir, "part-0")
                assertTrue(part.mkdir())
                File(part, "keep").writeText("marker")
                val started = handler.enqueueOrGetExisting(server.url(), null, null, null) as DownloadHandler.EnqueueOutcome.Started
                assertEquals(predicted, started.id)
                val failed = awaitFailed(handler, started.id)
                assertEquals(DownloadFailure.STORAGE, failed.failure)
                assertEquals(context.getString(R.string.download_error_storage), promptText(context, failed))
                assertEquals(1, server.commands.count { it.startsWith("RETR ") })
                assertTrue(part.isDirectory)
                assertFalse(File(tempDir, "ftp.state").isFile)
            } finally {
                handler.closeAndAwait()
            }
        }
    }

    @Test fun ftpTruncatedInputKeepsNetworkRetryAndCheckpoint() = runBlocking {
        val context = connectedContext()
        val payload = ByteArray(32 * 1024) { (it % 127).toByte() }
        FakeFtpServer(payload, truncateTo = 1000).use { server ->
            val handler = DownloadHandler(context)
            try {
                val id = (handler.enqueueOrGetExisting(server.url(), null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
                val failed = awaitFailed(handler, id)
                assertEquals(DownloadFailure.NETWORK, failed.failure)
                assertEquals(context.getString(R.string.download_error_network), promptText(context, failed))
                assertEquals(3, server.commands.count { it.startsWith("RETR ") })
                val tempDir = tempDirectory(context, id)
                assertTrue(File(tempDir, "ftp.state").isFile)
                assertTrue(File(tempDir, "part-0").length() in 1 until payload.size.toLong())
            } finally {
                handler.closeAndAwait()
            }
        }
    }

    @Test fun hlsCheckpointWriteFailureIsStorageWithoutRetryAndKeepsWrittenSegment() = runBlocking {
        val context = connectedContext()
        val segment = ByteArray(4096) { (it % 97).toByte() }
        val playlist = "#EXTM3U\n#EXTINF:1,\none.ts\n#EXT-X-ENDLIST\n".toByteArray()
        val counts = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            counts.computeIfAbsent(path) { AtomicInteger() }.incrementAndGet()
            val bytes = if (path == "/list.m3u8") playlist else segment
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}/list.m3u8"
        val handler = DownloadHandler(context)
        try {
            awaitStartupCleanup(handler)
            val predicted = peekNextLocalId(handler)
            val tempDir = tempDirectory(context, predicted)
            assertTrue(tempDir.mkdirs())
            val pendingState = File(tempDir, "hls.state.new")
            assertTrue(pendingState.mkdir())
            File(pendingState, "keep").writeText("marker")
            val started = handler.enqueueOrGetExisting(url, null, null, null) as DownloadHandler.EnqueueOutcome.Started
            assertEquals(predicted, started.id)
            val failed = awaitFailed(handler, started.id)
            assertEquals(DownloadFailure.STORAGE, failed.failure)
            assertEquals(context.getString(R.string.download_error_storage), promptText(context, failed))
            assertEquals(1, counts["/list.m3u8"]?.get() ?: 0)
            assertEquals(1, counts["/one.ts"]?.get() ?: 0)
            assertArrayEquals(segment, File(tempDir, "part-0").readBytes())
            assertFalse(File(tempDir, "hls.state").isFile)
        } finally {
            handler.closeAndAwait()
            server.stop(0)
        }
    }

    @Test fun hlsPartOpenFailureIsStorageWithoutRetry() = runBlocking {
        val context = connectedContext()
        val playlist = "#EXTM3U\n#EXTINF:1,\none.ts\n#EXT-X-ENDLIST\n".toByteArray()
        val counts = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            counts.computeIfAbsent(path) { AtomicInteger() }.incrementAndGet()
            exchange.sendResponseHeaders(200, playlist.size.toLong())
            exchange.responseBody.use { it.write(playlist) }
            exchange.close()
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}/list.m3u8"
        val handler = DownloadHandler(context)
        try {
            awaitStartupCleanup(handler)
            val predicted = peekNextLocalId(handler)
            val tempDir = tempDirectory(context, predicted)
            assertTrue(tempDir.mkdirs())
            val part = File(tempDir, "part-0")
            assertTrue(part.mkdir())
            File(part, "keep").writeText("marker")
            val started = handler.enqueueOrGetExisting(url, null, null, null) as DownloadHandler.EnqueueOutcome.Started
            assertEquals(predicted, started.id)
            val failed = awaitFailed(handler, started.id)
            assertEquals(DownloadFailure.STORAGE, failed.failure)
            assertEquals(1, counts["/list.m3u8"]?.get() ?: 0)
            assertEquals(0, counts["/one.ts"]?.get() ?: 0)
            assertTrue(part.isDirectory)
        } finally {
            handler.closeAndAwait()
            server.stop(0)
        }
    }

    @Test fun handedOverFileOutputFailureMapsToStorageWithoutNetworkRequests() = runBlocking {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        try {
            awaitStartupCleanup(handler)
            val predicted = peekNextLocalId(handler)
            val tempDir = tempDirectory(context, predicted)
            assertTrue(tempDir.mkdirs())
            val part = File(tempDir, "part-0")
            assertTrue(part.mkdir())
            File(part, "keep").writeText("marker")
            val bytes = ByteArray(2048) { 3 }
            val body = CountingInputStream(ByteArrayInputStream(bytes))
            val response = DownloadResponse(body, bytes.size.toLong())
            val started = handler.enqueueOrGetExisting(
                "http://127.0.0.1:9/never-requested.bin", null, null, "application/octet-stream", response = response,
            ) as DownloadHandler.EnqueueOutcome.Started
            assertEquals(predicted, started.id)
            val failed = awaitFailed(handler, started.id)
            assertEquals(DownloadFailure.STORAGE, failed.failure)
            assertEquals(context.getString(R.string.download_error_storage), promptText(context, failed))
            assertEquals(0L, body.readBytes)
            assertTrue(part.isDirectory)
        } finally {
            handler.closeAndAwait()
        }
    }

    @Test fun handedOverFileInputFailureStaysNetworkAndDeletesUnresumableTempPart() = runBlocking {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        try {
            awaitStartupCleanup(handler)
            val predicted = peekNextLocalId(handler)
            val body = object : InputStream() {
                var remaining = 128
                override fun read(): Int = throw UnsupportedOperationException()
                override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                    if (remaining <= 0) throw SocketException("simulated network drop")
                    val count = minOf(remaining, len)
                    java.util.Arrays.fill(buffer, off, off + count, 1.toByte())
                    remaining -= count
                    return count
                }
            }
            val response = DownloadResponse(body, 4096)
            val started = handler.enqueueOrGetExisting(
                "http://127.0.0.1:9/never-requested.bin", null, null, "application/octet-stream", response = response,
            ) as DownloadHandler.EnqueueOutcome.Started
            assertEquals(predicted, started.id)
            val failed = awaitFailed(handler, started.id)
            assertEquals(DownloadFailure.NETWORK, failed.failure)
            assertEquals(context.getString(R.string.download_error_network), promptText(context, failed))
            assertFalse(File(tempDirectory(context, started.id), "part-0").exists())
        } finally {
            handler.closeAndAwait()
        }
    }

    @Test fun handedOverHlsPlaylistPersistenceFailureMapsToStorage() = runBlocking {
        val context = connectedContext()
        val playlist = "#EXTM3U\n#EXTINF:1,\nhttp://127.0.0.1:9/seg.ts\n#EXT-X-ENDLIST\n"
        val handler = DownloadHandler(context)
        try {
            awaitStartupCleanup(handler)
            val predicted = peekNextLocalId(handler)
            val tempDir = tempDirectory(context, predicted)
            assertTrue(tempDir.mkdirs())
            val pendingPlaylist = File(tempDir, "${HlsDownloadEngine.PLAYLIST_NAME}.new")
            assertTrue(pendingPlaylist.mkdir())
            val started = handler.enqueueOrGetExisting(
                "http://127.0.0.1:9/handed.m3u8", null, null, "application/vnd.apple.mpegurl",
                response = DownloadResponse(playlist.byteInputStream(), playlist.length.toLong()),
            ) as DownloadHandler.EnqueueOutcome.Started
            assertEquals(predicted, started.id)
            val failed = awaitFailed(handler, started.id)
            assertEquals(DownloadFailure.STORAGE, failed.failure)
            assertEquals(context.getString(R.string.download_error_storage), promptText(context, failed))
            assertFalse(File(tempDir, HlsDownloadEngine.PLAYLIST_NAME).isFile)
        } finally {
            handler.closeAndAwait()
        }
    }

    private class CountingInputStream(private val delegate: InputStream) : InputStream() {
        var readBytes = 0L
        override fun read(): Int = delegate.read().also { if (it >= 0) readBytes++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            delegate.read(b, off, len).also { if (it > 0) readBytes += it }
        override fun close() = delegate.close()
    }

    @Test fun fetchToSinkWriteFailureIsStorageWhileSourceFailureIsNot() = runBlocking {
        val body = ByteArray(64 * 1024) { 'a'.code.toByte() }
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/body") { exchange ->
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
            exchange.close()
        }
        server.createContext("/trunc") { exchange ->
            exchange.sendResponseHeaders(200, body.size.toLong())
            try {
                exchange.responseBody.write(body, 0, 1024)
                exchange.responseBody.flush()
            } catch (_: IOException) {
            } finally {
                exchange.close()
            }
        }
        server.start()
        try {
            val http = HttpDownloadEngine()
            val headers = DownloadRequestHeaders("test", null, null)
            val writeError = runCatching {
                http.fetchTo("http://127.0.0.1:${server.address.port}/body", headers,
                    object : java.io.OutputStream() {
                        override fun write(b: Int) = throw IOException("simulated disk write failure")
                        override fun write(b: ByteArray, off: Int, len: Int) = throw IOException("simulated disk write failure")
                    })
            }.exceptionOrNull()
            assertEquals("DownloadStorageException (was $writeError)", "DownloadStorageException", writeError?.javaClass?.simpleName)

            val readError = runCatching {
                http.fetchTo("http://127.0.0.1:${server.address.port}/trunc", headers, java.io.ByteArrayOutputStream())
            }.exceptionOrNull()
            assertTrue(readError is IOException)
            assertFalse("Source read failure must not be relabelled as storage", readError?.javaClass?.simpleName == "DownloadStorageException")
        } finally {
            server.stop(0)
        }
    }

    private suspend fun awaitStartupCleanup(handler: DownloadHandler) {
        val scope = registry(handler, "transferScope") as kotlinx.coroutines.CoroutineScope
        val parent = scope.coroutineContext[kotlinx.coroutines.Job]!!
        withTimeout(5_000) { parent.children.toList().forEach { it.join() } }
    }

    private fun peekNextLocalId(handler: DownloadHandler): Long =
        (DownloadHandler::class.java.getDeclaredField("nextLocalId").apply { isAccessible = true }
            .get(handler) as AtomicLong).get()

    private fun tempDirectory(context: Context, id: Long) =
        File(File(context.noBackupFilesDir, DownloadHandler.TEMP_DIRECTORY_NAME), id.toString())

    private suspend fun awaitFailed(handler: DownloadHandler, id: Long): DownloadItem {
        val failed = try {
            withTimeout(15_000) {
                handler.downloads.first { list -> list.any { it.id == id && it.status == DownloadStatus.FAILED } }
                    .first { it.id == id }
            }
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            val meta = (registry(handler, "metadata") as Map<*, *>)[id]
            throw AssertionError("Timed out waiting for FAILED id=$id item=${handler.downloads.value} meta=$meta", timeout)
        }
        withTimeout(10_000) {
            while ((registry(handler, "jobs") as Map<*, *>).containsKey(id)) delay(10)
        }
        return failed
    }

    private fun registry(handler: DownloadHandler, name: String): Any? =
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
