package com.purebrowser.download

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.webkit.CookieManager
import com.purebrowser.R
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress

internal class FailFirstDownloadCommit(
    base: Context,
    private val commitFailure: (() -> Nothing)? = null,
    private val failOverlayApply: Boolean = false,
    private val onCommitStart: (() -> Unit)? = null,
    private val failFirstApply: (() -> Nothing)? = null,
) : ContextWrapper(base) {
    val attempted = java.util.concurrent.atomic.AtomicBoolean()
    val overlayAttempts = java.util.concurrent.atomic.AtomicInteger()
    val prefs = base.getSharedPreferences(DownloadMetadataStore.PREFS_NAME, Context.MODE_PRIVATE)
    private val failing = object : SharedPreferences by prefs {
        override fun edit(): SharedPreferences.Editor {
            val editor = prefs.edit()
            return object : SharedPreferences.Editor by editor {
                override fun commit(): Boolean {
                    if (!attempted.getAndSet(true)) {
                        onCommitStart?.invoke()
                        commitFailure?.invoke()
                        return false
                    }
                    return editor.commit()
                }
                override fun apply() {
                    if (failFirstApply != null && !attempted.getAndSet(true)) {
                        failFirstApply.invoke()
                    }
                    if (attempted.get()) {
                        val count = overlayAttempts.incrementAndGet()
                        if (failOverlayApply && count == 1) throw IllegalStateException("simulated overlay storage error")
                    }
                    editor.apply()
                }
            }
        }
    }

    override fun getApplicationContext(): Context = this
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        if (name == DownloadMetadataStore.PREFS_NAME) failing else super.getSharedPreferences(name, mode)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DownloadHandlerTest {
    @org.robolectric.annotation.Implements(android.app.DownloadManager::class)
    class IntermittentDownloads : org.robolectric.shadows.ShadowDownloadManager() {
        @Volatile var unavailable = false

        @org.robolectric.annotation.Implementation
        override fun query(query: android.app.DownloadManager.Query): android.database.Cursor {
            if (unavailable) throw IllegalStateException("Download provider unavailable")
            return super.query(query)
        }
    }

    @Config(shadows = [IntermittentDownloads::class])
    @Test fun backupUsesTheSystemSizeForLegacyDownloads() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(android.app.DownloadManager::class.java)
        val request = android.app.DownloadManager.Request(android.net.Uri.parse("https://example.test/old.bin"))
        // Robolectric starts at zero; real DownloadManager records have positive IDs.
        manager.remove(manager.enqueue(request))
        val id = manager.enqueue(request)
        org.robolectric.Shadows.shadowOf(request).apply {
            setStatus(android.app.DownloadManager.STATUS_SUCCESSFUL)
            setBytesSoFar(4096)
            setTotalSize(4096)
        }
        DownloadMetadataStore(context.getSharedPreferences("downloads", Context.MODE_PRIVATE)).save(listOf(
            DownloadMetadata(id, DownloadBackend.LEGACY_SYSTEM, "https://example.test/old.bin", "", null, null,
                "application/octet-stream", "old.bin", null, 1, DownloadStatus.COMPLETED),
        ))
        val handler = DownloadHandler(context)
        try {
            val visible = withTimeout(5_000) { handler.downloads.first { it.any { row -> row.id == id } } }.single()
            assertEquals(4096L, visible.totalBytes)
            val service = org.robolectric.shadow.api.Shadow.extract<IntermittentDownloads>(manager)
            service.unavailable = true
            assertThrows(IllegalStateException::class.java) { handler.exportRecords() }
            assertEquals(DownloadOpenResult.Unavailable, handler.fileToOpen(id))
            suspend fun awaitRefresh() = org.robolectric.util.ReflectionHelpers
                .getField<kotlinx.coroutines.Job>(handler, "refreshJob").join()
            awaitRefresh()
            handler.refresh()
            awaitRefresh()
            assertEquals(visible, handler.downloads.value.single())
            service.unavailable = false
            val exported = handler.exportRecords().getJSONObject(0)
            assertEquals(visible.bytesDownloaded, exported.getLong("bytes"))
            assertEquals(visible.totalBytes, exported.getLong("total"))
            assertEquals(visible.status.name, exported.getString("status"))
            assertEquals(visible.destinationLabel, exported.getString("directory"))
        } finally { handler.closeAndAwait() }
    }

    @Test fun equalTimestampOrderingReversesLocalCreationButKeepsLegacyIdOrder() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(android.app.DownloadManager::class.java)
        val firstRequest = android.app.DownloadManager.Request(android.net.Uri.parse("https://example.test/old.bin"))
        val secondRequest = android.app.DownloadManager.Request(android.net.Uri.parse("https://example.test/new.bin"))
        // Robolectric starts at zero; real system download ids are positive and increase.
        manager.remove(manager.enqueue(firstRequest))
        val firstLegacy = manager.enqueue(firstRequest)
        val secondLegacy = manager.enqueue(secondRequest)
        assertTrue(firstLegacy > 0L && secondLegacy > firstLegacy)
        for (request in listOf(firstRequest, secondRequest)) {
            org.robolectric.Shadows.shadowOf(request).setStatus(android.app.DownloadManager.STATUS_SUCCESSFUL)
        }
        val timestamp = 5_000L
        fun record(id: Long, backend: DownloadBackend, name: String) = DownloadMetadata(
            id = id, backend = backend, url = "https://example.test/$name", userAgent = "",
            cookie = null, contentDisposition = null, mimeType = "application/octet-stream",
            filename = name, referer = null, timestamp = timestamp, status = DownloadStatus.COMPLETED,
        )
        DownloadMetadataStore(context.getSharedPreferences("downloads", Context.MODE_PRIVATE)).save(listOf(
            record(-100L, DownloadBackend.LOCAL, "local-old.bin"),
            record(-101L, DownloadBackend.LOCAL, "local-new.bin"),
            record(firstLegacy, DownloadBackend.LEGACY_SYSTEM, "legacy-old.bin"),
            record(secondLegacy, DownloadBackend.LEGACY_SYSTEM, "legacy-new.bin"),
        ))
        val handler = DownloadHandler(context)
        try {
            val rows = withTimeout(5_000) { handler.downloads.first { it.size == 4 } }
            assertEquals(listOf(secondLegacy, firstLegacy, -101L, -100L), rows.map { it.id })
        } finally { handler.closeAndAwait() }
    }

    @Test fun failedCompletionCommitDoesNotRestartPublishedDownload() = runBlocking {
        val context = FailFirstDownloadCommit(connectedContext())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/file.bin") { exchange ->
            exchange.sendResponseHeaders(200, 3)
            exchange.responseBody.use { it.write(byteArrayOf(1, 2, 3)) }
        }
        server.start()
        val handler = DownloadHandler(context)
        try {
            val url = "http://127.0.0.1:${server.address.port}/file.bin"
            val id = (handler.enqueueOrGetExisting(url, null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
            withTimeout(10_000) {
                handler.downloads.first { rows -> rows.any { it.id == id && it.status == DownloadStatus.COMPLETED } }
            }
            assertTrue(context.attempted.get())
            // Read before close() can save another snapshot and mask a restart of the published file.
            val restored = DownloadMetadataStore(context.prefs).load()
            assertFalse(id in restored.interruptedIds)
            val row = restored.entries.single { it.id == id }
            assertEquals(DownloadStatus.COMPLETED, row.status)
            assertNotNull(row.destinationUri)
        } finally {
            handler.closeAndAwait()
            server.stop(0)
        }
    }

    @Test fun initialAuthorizationFailureCannotOfferOrStartLinkReplacement() = runBlocking {
        val context = connectedContext()
        val replacementRequests = java.util.concurrent.atomic.AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/old") { it.sendResponseHeaders(403, -1); it.close() }
            createContext("/new") {
                replacementRequests.incrementAndGet()
                it.sendResponseHeaders(200, -1)
                it.close()
            }
            start()
        }
        val handler = DownloadHandler(context)
        try {
            val oldUrl = "http://127.0.0.1:${server.address.port}/old"
            val id = (handler.enqueueOrGetExisting(oldUrl, null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
            val failed = withTimeout(5000) { handler.downloads.first { it.single().status == DownloadStatus.FAILED } }.single()
            assertEquals(DownloadFailure.AUTHORIZATION, failed.failure)
            assertEquals(0L, failed.bytesDownloaded)
            assertFalse(handler.canUpdateLink(id))
            assertFalse(handler.updateLink(id, oldUrl.replace("/old", "/new")) { error("No checkpoint must not query cookies") })
            assertEquals(0, replacementRequests.get())
            assertEquals(failed, handler.downloads.value.single())
        } finally { handler.closeAndAwait(); server.stop(0) }
    }

    @Test fun acceptedPrivateReplacementKeepsItsOwnCookieAndFinishesAfterSessionExit() = runBlocking {
        val context = connectedContext()
        val body = ByteArray(256 * 1024) { (it % 251).toByte() }
        val checking = java.util.concurrent.CountDownLatch(1)
        val proceed = java.util.concurrent.CountDownLatch(1)
        val cookies = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val referers = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/old") { it.sendResponseHeaders(403, -1); it.close() }
            createContext("/new") { exchange ->
                cookies += exchange.requestHeaders.getFirst("Cookie").orEmpty()
                referers += exchange.requestHeaders.getFirst("Referer").orEmpty()
                checking.countDown()
                proceed.await(5, java.util.concurrent.TimeUnit.SECONDS)
                val (first, last) = exchange.requestHeaders.getFirst("Range").removePrefix("bytes=").split('-').map(String::toInt)
                exchange.responseHeaders.add("ETag", "\"stable\"")
                exchange.responseHeaders.add("Content-Range", "bytes $first-$last/${body.size}")
                exchange.sendResponseHeaders(206, (last - first + 1).toLong())
                runCatching { exchange.responseBody.use { it.write(body, first, last - first + 1) } }
                exchange.close()
            }
            start()
        }
        val oldUrl = "http://127.0.0.1:${server.address.port}/old"
        val newUrl = oldUrl.replace("/old", "/new")
        CookieManager.getInstance().setCookie(newUrl, "normal=secret")
        val handler = DownloadHandler(context)
        try {
            val id = (handler.enqueueOrGetExisting(oldUrl, null, null, null, isPrivate = true,
                referer = "https://private.example/account?token=secret") as DownloadHandler.EnqueueOutcome.Started).id
            withTimeout(5000) { handler.downloads.first { it.single().status == DownloadStatus.FAILED } }
            val directory = File(context.noBackupFilesDir, "browser-downloads/$id").apply { mkdirs() }
            File(directory, "part-0").writeBytes(body.copyOfRange(0, 1234))
            DownloadCheckpoint(DownloadCheckpoint.digest(oldUrl), body.size.toLong(), "\"stable\"", 1).save(directory)
            assertFalse(handler.updateLink(id, "file:///tmp/file") { error("Invalid URL must not query cookies") })
            assertFalse(handler.updateLink(id, newUrl) { Result.failure(IllegalStateException("Profile unavailable")) })
            assertTrue(handler.canUpdateLink(id))
            assertEquals(1L, checking.count)
            assertTrue(handler.updateLink(id, " $newUrl ") { target ->
                assertEquals(newUrl, target)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Result.success("private=new-session-cookie") }
            })
            assertTrue(checking.await(5, java.util.concurrent.TimeUnit.SECONDS))
            handler.endPrivateScope()
            proceed.countDown()
            val completed = withTimeout(5000) { handler.downloads.first { it.single().status == DownloadStatus.COMPLETED } }.single()
            assertEquals(id, completed.id)
            assertFalse(completed.canResume)
            assertFalse(handler.canUpdateLink(id))
            assertTrue(cookies.isNotEmpty())
            assertTrue(cookies.all { it == "private=new-session-cookie" })
            assertTrue(referers.all { it.isEmpty() })
            val persisted = context.getSharedPreferences("downloads", Context.MODE_PRIVATE).getString("entries", "")!!
            assertFalse(persisted.contains(newUrl))
            assertFalse(persisted.contains("new-session-cookie"))
            assertFalse(handler.updateLink(id, newUrl) { error("Expired session must not query cookies") })
        } finally {
            proceed.countDown()
            handler.closeAndAwait()
            server.stop(0)
            CookieManager.getInstance().removeAllCookies(null)
        }
    }

    @Test fun replacementPreservesTheTaskAndOnlyCommitsAnAddressAfterVerification() = runBlocking {
        val context = connectedContext()
        val body = ByteArray(256 * 1024) { (it % 251).toByte() }
        val requests = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, String?>>()
        val referers = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                referers += exchange.requestHeaders.getFirst("Referer").orEmpty()
                val range = requireNotNull(exchange.requestHeaders.getFirst("Range"))
                requests += exchange.requestURI.path to range
                val (first, last) = range.removePrefix("bytes=").split('-').map(String::toInt)
                val bytes = body.copyOfRange(first, last + 1)
                if (exchange.requestURI.path == "/wrong" && bytes.size > 1) bytes[bytes.lastIndex] = (bytes.last() + 1).toByte()
                exchange.responseHeaders.add("ETag", "\"stable\"")
                exchange.responseHeaders.add("Content-Range", "bytes $first-$last/${body.size}")
                exchange.sendResponseHeaders(206, bytes.size.toLong())
                runCatching { exchange.responseBody.use { it.write(bytes) } }
                exchange.close()
            }
            start()
        }
        val id = -123456L
        val oldUrl = "http://expired.example/file"
        val newUrl = "http://127.0.0.1:${server.address.port}/file"
        val prefs = context.getSharedPreferences("downloads", Context.MODE_PRIVATE)
        prefs.edit().putString("entries", JSONArray().put(identityRecord(id, oldUrl, "kept.bin", "FAILED", "normal")
            .put("bytesDownloaded", 1234).put("totalBytes", body.size)
            .put("referer", "http://private.example/account?token=secret")).toString()).commit()
        val directory = File(context.noBackupFilesDir, "browser-downloads/$id").apply { mkdirs() }
        val saved = body.copyOfRange(0, 1234)
        File(directory, "part-0").writeBytes(saved)
        DownloadCheckpoint(DownloadCheckpoint.digest(oldUrl), body.size.toLong(), "\"stable\"", 1).save(directory)
        val handler = DownloadHandler(context)
        try {
            assertTrue(handler.canUpdateLink(id))
            assertFalse(handler.updateLink(id, "file:///tmp/file") { error("Invalid URL must not query cookies") })
            assertTrue(handler.updateLink(id, newUrl.replace("/file", "/wrong")) { error("Normal task must not query private cookies") })
            val failed = withTimeout(5000) { handler.downloads.first { it.single().status == DownloadStatus.FAILED } }.single()
            assertEquals(DownloadFailure.CANNOT_RESUME, failed.failure)
            assertEquals(oldUrl, failed.url)
            assertArrayEquals(saved, File(directory, "part-0").readBytes())
            assertNotNull(DownloadCheckpoint.read(directory, oldUrl))
            assertTrue(handler.updateLink(id, newUrl) { error("Normal task must not query private cookies") })
            val completed = withTimeout(5000) { handler.downloads.first { it.single().status == DownloadStatus.COMPLETED } }.single()
            assertEquals(id, completed.id)
            assertEquals("kept.bin", completed.filename)
            assertEquals(newUrl, completed.url)
            assertEquals(body.size.toLong(), completed.bytesDownloaded)
            assertTrue(requests.contains("/file" to "bytes=1234-${body.lastIndex}"))
            assertTrue(referers.isNotEmpty())
            assertTrue(referers.all { it == "http://private.example/" })
            assertFalse(handler.canUpdateLink(id))
        } finally { handler.closeAndAwait(); server.stop(0); directory.deleteRecursively() }
    }

    @Test fun allRetryStatesResolveARevokedDirectoryToTheCurrentDefault() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("downloads", Context.MODE_PRIVATE)
        val states = listOf("COMPLETED", "FAILED", "PAUSED")
        prefs.edit().putString("entries", JSONArray().also { entries ->
            states.forEachIndexed { index, status ->
                entries.put(identityRecord(-900L - index, "https://example.test/$index", "$index.bin", status, "normal")
                    .put("destinationMode", "CUSTOM_DIRECTORY")
                    .put("customTreeUri", "content://provider/tree/revoked")
                    .put("destinationLabel", "Revoked"))
            }
        }.toString()).commit()
        val handler = DownloadHandler(context)
        try {
            states.forEachIndexed { index, _ ->
                val retried = requireNotNull(handler.retry(-900L - index))
                val entry = DownloadMetadataStore(prefs).load().entries.single { it.id == retried }
                assertEquals(DownloadDestinationMode.SYSTEM_DOWNLOADS, entry.destinationMode)
                assertNull(entry.customTreeUri)
                assertEquals(SYSTEM_DIRECTORY_LABEL, entry.destinationLabel)
            }
        } finally { handler.closeAndAwait() }
    }

    @Test fun ftpSourceLinksHideCredentialsWithoutChangingTheTransferAddress() {
        val context = RuntimeEnvironment.getApplication()
        val url = "ftp://user:p%40ss@example.test/a%20b.bin?q=x%2Fy#fragment"
        context.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit()
            .putString("entries", JSONArray().put(identityRecord(-90, url, "a.bin", "COMPLETED", "normal")).toString()).commit()
        val handler = DownloadHandler(context)
        try {
            val item = handler.downloads.value.single()
            assertEquals(url, item.url)
            assertEquals("ftp://example.test/a%20b.bin?q=x%2Fy#fragment", item.sourceUrl)
        } finally { handler.closeAndAwait() }
    }

    @Test fun ordinaryM3u8IsUnsupportedAndIsNotRetried() = runBlocking {
        val context = connectedContext()
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/radio.m3u8") { e ->
            requests.incrementAndGet()
            val body = "#EXTM3U\nhttps://radio.test/stream\n".toByteArray()
            e.sendResponseHeaders(200, body.size.toLong())
            e.responseBody.use { it.write(body) }; e.close()
        }
        server.start()
        val handler = DownloadHandler(context)
        try {
            val id = (handler.enqueueOrGetExisting("http://127.0.0.1:${server.address.port}/radio.m3u8", null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
            val failed = withTimeout(5000) { handler.downloads.first { list -> list.any { it.id == id && it.status == DownloadStatus.FAILED } } }.single { it.id == id }
            assertEquals(DownloadFailure.UNSUPPORTED, failed.failure)
            assertEquals(1, requests.get())
        } finally { handler.closeAndAwait(); server.stop(0) }
    }

    @Test fun ftpPermanentRepliesAreNotRetriedAndKeepTheirCategory() = runBlocking {
        val context = connectedContext()
        for (code in listOf(530, 550)) {
            FakeFtpServer(byteArrayOf(1), loginReply = if (code == 530) "530 denied" else "230 logged in",
                retrieveReply = "550 file unavailable").use { server ->
                val handler = DownloadHandler(context)
                try {
                    val id = (handler.enqueueOrGetExisting(server.url(), null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
                    val failed = withTimeout(5_000) {
                        handler.downloads.first { list -> list.any { it.id == id && it.status == DownloadStatus.FAILED } }
                    }.single { it.id == id }
                    assertEquals(if (code == 530) DownloadFailure.AUTHORIZATION else DownloadFailure.SERVER, failed.failure)
                    assertEquals(1, server.commands.count { it.startsWith("USER ") })
                } finally { handler.closeAndAwait() }
            }
        }
    }

    @Test fun httpRejectionsExposeAnActionableCategoryAndKeepItAfterRestart() = runBlocking {
        val context = connectedContext()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/denied") { exchange -> exchange.sendResponseHeaders(403, -1); exchange.close() }
        server.start()
        val handler = DownloadHandler(context)
        try {
            val id = (handler.enqueueOrGetExisting("http://127.0.0.1:${server.address.port}/denied", null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
            val failed = withTimeout(5000) { handler.downloads.first { list -> list.any { it.id == id && it.status == DownloadStatus.FAILED } } }.single { it.id == id }
            assertEquals(DownloadFailure.AUTHORIZATION, failed.failure)
            handler.closeAndAwait()
            val restored = DownloadMetadataStore(context.getSharedPreferences("downloads", Context.MODE_PRIVATE)).load()
            assertEquals(DownloadFailure.AUTHORIZATION, restored.entries.single { it.id == id }.failure)
        } finally { handler.closeAndAwait(); server.stop(0) }
    }
    @Test fun queuedLiveResponseExpiresWithoutReadingOrBypassingTheHostBudget() = runBlocking {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        val started = java.util.concurrent.CountDownLatch(2)
        val release = java.util.concurrent.CountDownLatch(1)
        fun blockingResponse() = DownloadResponse(object : java.io.InputStream() {
            private var signalled = false
            override fun read(): Int {
                if (!signalled) { signalled = true; started.countDown() }
                release.await()
                return -1
            }
            override fun close() { release.countDown() }
        }, -1)
        var closed = false
        val queued = DownloadResponse(object : java.io.InputStream() {
            override fun read(): Int = throw AssertionError("Queued response bypassed the host limit")
            override fun close() { closed = true }
        }, 1)
        try {
            for (i in 1..2) handler.enqueueOrGetExisting("https://queue.test/$i", null, null, null, response = blockingResponse())
            assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val id = (handler.enqueueOrGetExisting("https://queue.test/3", null, null, null, response = queued) as DownloadHandler.EnqueueOutcome.Started).id
            withTimeout(10_000) { handler.downloads.first { it.any { item -> item.id == id && item.status == DownloadStatus.FAILED } } }
            assertTrue(closed)
            assertEquals(DownloadResponse.Unavailable.EXPIRED, queued.unavailable.value)
        } finally { release.countDown(); handler.closeAndAwait() }
    }

    @Test fun meteredResponsesAreClosedAndOnlyAnExplicitRetryCanFetchAgain() = runBlocking {
        val context = connectedContext()
        DownloadSettingsRepository(context).importSettings(1, true, true)
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/once") { e -> requests.incrementAndGet(); e.sendResponseHeaders(403, -1); e.close() }
        server.start()
        var closed = false
        val response = DownloadResponse(object : java.io.ByteArrayInputStream(byteArrayOf(1)) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = throw AssertionError("Must not read a metered response")
            override fun close() { closed = true }
        }, 1)
        val handler = DownloadHandler(context)
        try {
            val outcome = handler.enqueueOrGetExisting("http://127.0.0.1:${server.address.port}/once", null, null, null, response = response)
            val id = (outcome as DownloadHandler.EnqueueOutcome.Started).id
            withTimeout(5000) { handler.downloads.first { it.any { item -> item.id == id && item.status == DownloadStatus.FAILED } } }
            assertTrue(closed)
            assertEquals(DownloadResponse.Unavailable.NETWORK, response.unavailable.value)
            assertEquals(0, requests.get())
            assertTrue(handler.downloads.value.single { it.id == id }.requiresNewRequest)
            handler.retry(id)
            assertFalse(handler.downloads.value.single { it.id == id }.requiresNewRequest)
            withTimeout(5000) { handler.downloads.first { it.any { item -> item.id == id && item.status == DownloadStatus.WAITING_NETWORK } } }
            assertEquals(0, requests.get())
            // Read the persisted running task as a new process would. Its retry is now an
            // ordinary HTTP transfer and must be eligible for automatic recovery.
            val restored = DownloadMetadataStore(context.getSharedPreferences("downloads", Context.MODE_PRIVATE)).load()
            assertTrue(id in restored.interruptedIds)
            assertFalse(restored.entries.single { it.id == id }.responseBacked)
            val budget = org.robolectric.util.ReflectionHelpers.getField<ConcurrencyBudget>(handler, "tasks")
            budget.updateLimits(total = 1, perHost = 1)
            budget.acquire("127.0.0.1").use {
                val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
                org.robolectric.Shadows.shadowOf(connectivity.getNetworkCapabilities(connectivity.activeNetwork))
                    .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                withTimeout(5000) { handler.downloads.first { rows -> rows.any { it.id == id && it.status == DownloadStatus.QUEUED } } }
                assertEquals(0, requests.get())
            }
            withTimeout(5000) { handler.downloads.first { it.any { item -> item.id == id && item.status == DownloadStatus.FAILED } } }
            assertEquals(1, requests.get())
        } finally { handler.closeAndAwait(); server.stop(0) }
    }

    @Test fun responseTasksDoNotAutomaticallyRefetchAfterProcessDeath() {
        val context = RuntimeEnvironment.getApplication()
        val data = """[{"version":1,"id":-21,"backend":"LOCAL","url":"https://once.test/file","filename":"once.bin","status":"DOWNLOADING","identity":"normal","responseBacked":true}]"""
        context.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit().putString("entries", data).commit()
        val handler = DownloadHandler(context)
        try {
            handler.resumeInterrupted()
            assertEquals(DownloadStatus.PAUSED, handler.downloads.value.single().status)
            assertTrue(handler.downloads.value.single().requiresNewRequest)
        } finally { handler.closeAndAwait() }
    }

    @Test fun repeatedPauseResumeKeepsTheSameTaskAndCancelCleansUpAfterWritersFinish() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val total = 4 * 1024 * 1024
        server.createContext("/file") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            val (first, last) = range?.removePrefix("bytes=")?.split('-')?.map(String::toInt)
                ?: listOf(0, total - 1)
            exchange.responseHeaders.add("ETag", "\"handler-stable\"")
            if (range != null) exchange.responseHeaders.add("Content-Range", "bytes $first-$last/$total")
            exchange.sendResponseHeaders(if (range == null) 200 else 206, (last - first + 1).toLong())
            runCatching { exchange.responseBody.use { output ->
                var remaining = last - first + 1
                val block = ByteArray(16384) { 3 }
                while (remaining > 0) {
                    val count = minOf(remaining, block.size)
                    output.write(block, 0, count); output.flush(); remaining -= count
                    Thread.sleep(5)
                }
            } }
        }
        server.executor = java.util.concurrent.Executors.newCachedThreadPool { task -> Thread(task).apply { isDaemon = true } }
        server.start()
        val context = RuntimeEnvironment.getApplication()
        val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
        val connectivityShadow = org.robolectric.Shadows.shadowOf(connectivity)
        connectivityShadow.setActiveNetworkInfo(org.robolectric.shadows.ShadowNetworkInfo.newInstance(
            android.net.NetworkInfo.DetailedState.CONNECTED, android.net.ConnectivityManager.TYPE_WIFI, 0, true, true))
        connectivityShadow.setNetworkCapabilities(connectivity.activeNetwork,
            org.robolectric.shadows.ShadowNetworkCapabilities.newInstance().also {
                org.robolectric.Shadows.shadowOf(it).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            })
        val handler = DownloadHandler(context)
        try {
            val id = (handler.enqueueOrGetExisting("http://127.0.0.1:${server.address.port}/file", null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
            withTimeout(10_000) { handler.downloads.first { list -> list.any { it.id == id && it.bytesDownloaded > 0 } } }
            repeat(10) {
                handler.pause(id)
                assertEquals(DownloadStatus.PAUSED, handler.downloads.value.single { it.id == id }.status)
                assertEquals(id, handler.retry(id))
            }
            handler.pause(id)
            delay(300)
            assertEquals(DownloadStatus.PAUSED, handler.downloads.value.single { it.id == id }.status)
            val directory = File(context.noBackupFilesDir, "browser-downloads/$id")
            assertTrue(directory.exists())
            handler.cancel(id)
            withTimeout(5_000) { while (directory.exists()) delay(20) }
            assertFalse(handler.downloads.value.any { it.id == id })
        } finally { handler.closeAndAwait(); server.stop(0); (server.executor as java.util.concurrent.ExecutorService).shutdownNow() }
    }

    @Test fun privateDownloadsKeepTheRecordButNotTheSourceUrlOrRefererOnDisk() {
        val context = RuntimeEnvironment.getApplication()
        val data = """[{"version":1,"id":-21,"backend":"LOCAL",""" +
            """"url":"https://private.example/file?token=secret-value&user=42",""" +
            """"filename":"private.bin","referer":"https://private.example/inbox?thread=99",""" +
            """"status":"DOWNLOADING","autoResumeAllowed":false,"privateScope":"private-1",""" +
            """"bytesDownloaded":123}]"""
        context.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit()
            .putString("entries", data).commit()
        val handler = DownloadHandler(context)
        try {
            // Restoring an interrupted record rewrites the snapshot, which is the moment the
            // record would otherwise carry the private session's URL onto disk.
            handler.resumeInterrupted()
            val saved = JSONArray(
                context.getSharedPreferences("downloads", Context.MODE_PRIVATE)
                    .getString("entries", "[]"),
            ).getJSONObject(0)
            assertEquals("", saved.getString("url"))
            assertEquals("", saved.getString("referer"))
            // The record itself survives, which is what the feature documentation promises.
            assertEquals("private.bin", saved.getString("filename"))
            assertEquals(DownloadStatus.PAUSED, handler.downloads.value.single().status)
        } finally {
            handler.closeAndAwait()
        }
    }

    /**
     * The whole resume boundary, from the manager's side: a private task is resumable only inside
     * the session that created it, while an ordinary task stays resumable anywhere. A normal task
     * may keep using the cookie jar because that is the identity it was started under.
     */
    @Test fun onlyTheSessionThatCreatedAPrivateTaskCanResumeIt() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        // A non-retryable failure puts the task into the retryable state immediately; a 5xx
        // would trigger the production backoff and make this identity test wait seconds.
        server.createContext("/gone") { exchange ->
            exchange.sendResponseHeaders(403, -1)
            exchange.responseBody.close()
        }
        server.executor = java.util.concurrent.Executors.newCachedThreadPool { task -> Thread(task).apply { isDaemon = true } }
        server.start()
        val context = connectedContext()
        val handler = DownloadHandler(context)
        try {
            val url = "http://127.0.0.1:${server.address.port}/gone"
            handler.rotatePrivateScope()
            val privateId = (handler.enqueueOrGetExisting(url, null, null, null, isPrivate = true) as DownloadHandler.EnqueueOutcome.Started).id
            withTimeout(10_000) {
                handler.downloads.first { list -> list.any { it.id == privateId && it.status == DownloadStatus.FAILED } }
            }
            assertEquals("its own session resumes it", privateId, handler.retry(privateId))

            val normalId = (handler.enqueueOrGetExisting("$url?normal", null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
            withTimeout(10_000) {
                handler.downloads.first { list -> list.any { it.id == normalId && it.status == DownloadStatus.FAILED } }
            }

            // The next private session did not create it...
            handler.endPrivateScope()
            handler.rotatePrivateScope()
            assertNull(handler.retry(privateId))
            // ...ordinary browsing did not either...
            handler.endPrivateScope()
            assertNull(handler.retry(privateId))
            // ...and the ordinary task is unaffected by either boundary.
            assertEquals(normalId, handler.retry(normalId))
        } finally {
            handler.closeAndAwait(); server.stop(0)
            (server.executor as java.util.concurrent.ExecutorService).shutdownNow()
        }
    }

    /** A paused private transfer keeps its partial data only until the session ends. */
    @Test fun leavingPrivateSessionDeletesPausedPartialFiles() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val total = 4 * 1024 * 1024
        // Ranges and a validator, so the transfer takes the segmented path — the one that writes a
        // sidecar before moving bytes. A plain 200 without a validator writes none at all.
        server.createContext("/big") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            val (first, last) = range?.removePrefix("bytes=")?.split('-')?.map(String::toInt)
                ?: listOf(0, total - 1)
            exchange.responseHeaders.add("ETag", "\"sidecar-stable\"")
            if (range != null) exchange.responseHeaders.add("Content-Range", "bytes $first-$last/$total")
            exchange.sendResponseHeaders(if (range == null) 200 else 206, (last - first + 1).toLong())
            runCatching { exchange.responseBody.use { output ->
                var remaining = last - first + 1
                val block = ByteArray(16384) { 5 }
                while (remaining > 0) {
                    val count = minOf(remaining, block.size)
                    output.write(block, 0, count); output.flush(); remaining -= count
                    Thread.sleep(5)
                }
            } }
        }
        server.executor = java.util.concurrent.Executors.newCachedThreadPool { task -> Thread(task).apply { isDaemon = true } }
        server.start()
        val context = connectedContext()
        val handler = DownloadHandler(context)
        try {
            val url = "http://127.0.0.1:${server.address.port}/big?token=secret-value&user=42"
            handler.rotatePrivateScope()
            val id = (handler.enqueueOrGetExisting(url, null, null, null, isPrivate = true) as DownloadHandler.EnqueueOutcome.Started).id
            withTimeout(10_000) { handler.downloads.first { list -> list.any { it.id == id && it.bytesDownloaded > 0 } } }
            handler.pause(id)
            assertEquals(DownloadStatus.PAUSED, handler.downloads.value.single { it.id == id }.status)

            val directory = File(context.noBackupFilesDir, "browser-downloads/$id")
            val sidecar = File(directory, "resume.properties")
            assertTrue("the paused task must have written a sidecar", sidecar.isFile)
            val text = sidecar.readText()
            assertFalse("the sidecar must not name the URL: $text", text.contains("token"))
            assertFalse(text.contains("secret-value"))
            assertFalse(text.contains("127.0.0.1"))
            handler.endPrivateScope()
            withTimeout(10_000) { while (directory.exists()) delay(20) }
        } finally {
            handler.closeAndAwait(); server.stop(0)
            (server.executor as java.util.concurrent.ExecutorService).shutdownNow()
        }
    }

    /**
     * A private task from another session can never be resumed, so its partial files — and the
     * sidecar older builds wrote with the URL in it — are removed when the process starts rather
     * than kept for a resume that cannot happen.
     */
    @Test fun startupDropsPartialFilesOfAPrivateTaskItCannotResume() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val records = org.json.JSONArray()
            .put(
                org.json.JSONObject().put("id", -80L).put("backend", "LOCAL")
                    .put("url", "https://private.example/kept").put("filename", "kept.bin")
                    .put("status", "PAUSED").put("identity", "private:previous-session"),
            )
            .put(
                org.json.JSONObject().put("id", -81L).put("backend", "LOCAL")
                    .put("url", "https://normal.example/download").put("filename", "normal.bin")
                    .put("status", "PAUSED").put("identity", "normal"),
            )
        context.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit()
            .putString("entries", records.toString()).commit()
        // The shape older builds left: a sidecar naming the URL, beside its partial bytes.
        val stale = File(context.noBackupFilesDir, "browser-downloads/-80").also { it.mkdirs() }
        File(stale, "resume.properties").writeText(
            "version=1\nurl=https://private.example/kept?token=secret-value\ntotal=4096\nvalidator=\"v\"\nthreads=1\n" +
                "entityUrl=https://private.example/kept?token=secret-value\n",
        )
        val resumable = File(context.noBackupFilesDir, "browser-downloads/-81").also { it.mkdirs() }

        val handler = DownloadHandler(context)
        try {
            // The cleanup runs off the init path, so wait for it rather than assuming it landed.
            withTimeout(10_000) { while (stale.exists()) delay(20) }
            assertTrue("a resumable task keeps its partial files", resumable.exists())
        } finally {
            handler.closeAndAwait()
        }
    }

    /**
     * A private task must run as its own session's identity: the cookie captured in memory, never
     * the ordinary profile's jar. Nothing asserted this, so the branch could have been replaced by
     * a jar read and the whole suite stayed green.
     */
    @Test fun privateCompletedCopiesKeepCredentialsUntilTheSessionEnds() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
        server.createContext("/private-copy") { exchange ->
            val cookie = exchange.requestHeaders.getFirst("Cookie").orEmpty()
            seen.add(cookie)
            if (cookie != "private=1") exchange.sendResponseHeaders(403, -1)
            else {
                exchange.sendResponseHeaders(200, 3)
                exchange.responseBody.write(byteArrayOf(1, 2, 3))
            }
            exchange.close()
        }
        server.start()
        val context = connectedContext()
        val handler = DownloadHandler(context)
        try {
            val url = "http://127.0.0.1:${server.address.port}/private-copy"
            handler.rotatePrivateScope()
            val id = (handler.enqueueOrGetExisting(url, null, null, null, referer = "https://private.test/page",
                isPrivate = true, cookieHeader = "private=1") as DownloadHandler.EnqueueOutcome.Started).id
            withTimeout(5_000) { handler.downloads.first { list -> list.any { it.id == id && it.status == DownloadStatus.COMPLETED } } }
            CookieManager.getInstance().setCookie(url, "ordinary=2")
            val copy = requireNotNull(handler.retry(id))
            withTimeout(5_000) { handler.downloads.first { list -> list.any { it.id == copy && it.status == DownloadStatus.COMPLETED } } }
            assertEquals(listOf("private=1", "private=1"), seen)
            handler.endPrivateScope()
            withTimeout(5_000) { handler.downloads.first { list -> list.filter { it.id == id || it.id == copy }.all { it.url.isEmpty() } } }
            val metadata = DownloadHandler::class.java.getDeclaredField("metadata").apply { isAccessible = true }
                .get(handler) as Map<*, *>
            listOf(id, copy).forEach { taskId ->
                val entry = metadata[taskId] as DownloadMetadata
                assertNull(entry.cookie)
                assertNull(entry.referer)
                assertEquals("", entry.url)
                assertEquals(DownloadStatus.COMPLETED, entry.status)
                assertNotNull(entry.destinationUri)
                assertNull(handler.retry(taskId))
            }
        } finally {
            handler.closeAndAwait(); server.stop(0)
            CookieManager.getInstance().removeAllCookies(null)
        }
    }

    @Test fun aPrivateRetryUsesTheSessionCookieAndNeverTheJar() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
        server.createContext("/private-cookie") { exchange ->
            seen.add(exchange.requestHeaders.getFirst("Cookie").orEmpty())
            exchange.sendResponseHeaders(403, -1)
            exchange.responseBody.close()
        }
        server.executor = java.util.concurrent.Executors.newCachedThreadPool { task -> Thread(task).apply { isDaemon = true } }
        server.start()
        val context = connectedContext()
        val handler = DownloadHandler(context)
        try {
            val url = "http://127.0.0.1:${server.address.port}/private-cookie"
            handler.rotatePrivateScope()
            val id = requireNotNull(
                handler.enqueueOrGetExisting(url, null, null, null, isPrivate = true, cookieHeader = "private=1")
                    .let { (it as? DownloadHandler.EnqueueOutcome.Started)?.id },
            )
            withTimeout(10_000) {
                handler.downloads.first { list -> list.any { it.id == id && it.status == DownloadStatus.FAILED } }
            }
            // Whatever the ordinary profile holds now must not reach this transfer.
            CookieManager.getInstance().setCookie(url, "ordinary=2")
            seen.clear()
            assertEquals(id, handler.retry(id))
            withTimeout(10_000) { while (seen.isEmpty()) delay(20) }
            assertEquals(listOf("private=1"), seen.distinct())
        } finally {
            handler.closeAndAwait(); server.stop(0)
            (server.executor as java.util.concurrent.ExecutorService).shutdownNow()
            CookieManager.getInstance().removeAllCookies(null)
        }
    }

    /**
     * A private completion is announced, but the posted notification never names the file: it
     * outlives the session and is readable from the lock screen.
     */
    @Test fun aPrivateCompletionIsAnnouncedWithoutNamingTheFile() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val payload = ByteArray(2_048) { 7 }
        server.createContext("/tiny") { exchange ->
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
        server.executor = java.util.concurrent.Executors.newCachedThreadPool { task -> Thread(task).apply { isDaemon = true } }
        server.start()
        val context = connectedContext()
        val notifications = org.robolectric.Shadows.shadowOf(
            context.getSystemService(android.app.NotificationManager::class.java),
        )
        notifications.setNotificationsEnabled(true)
        val handler = DownloadHandler(context)
        try {
            val url = "http://127.0.0.1:${server.address.port}/tiny"
            val normalId = (handler.enqueueOrGetExisting("$url?normal", null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
            withTimeout(10_000) {
                handler.downloads.first { list -> list.any { it.id == normalId && it.status == DownloadStatus.COMPLETED } }
            }
            withTimeout(5_000) { while (notifications.activeNotifications.isEmpty()) delay(20) }
            val afterNormal = notifications.activeNotifications.size

            handler.rotatePrivateScope()
            val privateId = (handler.enqueueOrGetExisting("$url?private", null, null, null, isPrivate = true) as DownloadHandler.EnqueueOutcome.Started).id
            withTimeout(10_000) {
                handler.downloads.first { list -> list.any { it.id == privateId && it.status == DownloadStatus.COMPLETED } }
            }
            withTimeout(5_000) {
                while (notifications.activeNotifications.none { it.id == privateId.hashCode() }) delay(20)
            }
            val posted = notifications.activeNotifications.single { it.id == privateId.hashCode() }
            assertEquals(context.getString(R.string.app_name),
                posted.notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString())
            assertEquals(afterNormal + 1, notifications.activeNotifications.size)
        } finally {
            handler.closeAndAwait(); server.stop(0)
            (server.executor as java.util.concurrent.ExecutorService).shutdownNow()
        }
    }

    /**
     * The persisted format after the identity replaced the flag pair: one field either way, and the
     * legacy names gone. Records seeded in the old shape are rewritten once, which is also what
     * applies the identity's redaction rule to a private URL written by an older build.
     */
    @Test fun persistedRecordsCarryTheIdentityAndDropTheLegacyPair() {
        val context = RuntimeEnvironment.getApplication()
        // Built with JSONObject rather than concatenated text: these fixtures assert on what the
        // reader makes of each shape, so a quoting slip in the fixture itself would be read as a
        // malformed record and silently delete the whole set.
        val records = org.json.JSONArray()
            .put(legacyRecord(-50, "https://normal.example/a?t=1", "a.bin", "COMPLETED", true, null)
                .put("referer", "https://normal.example/from"))
            .put(legacyRecord(-51, "https://private.example/b?token=2", "b.bin", "PAUSED", false, "private-77"))
            .put(legacyRecord(-52, "https://private.example/c#access_token=3", "c.bin", "PAUSED", false, "private-77"))
        context.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit()
            .putString("entries", records.toString()).commit()
        val handler = DownloadHandler(context)
        try {
            val saved = JSONArray(
                context.getSharedPreferences("downloads", Context.MODE_PRIVATE)
                    .getString("entries", "[]"),
            )
            // By name, not by index: the snapshot is ordered by timestamp and these were restored
            // in the same millisecond, so their relative order is not defined.
            val byName = (0 until saved.length()).associate {
                saved.getJSONObject(it).getString("filename") to saved.getJSONObject(it)
            }
            val normal = byName.getValue("a.bin")
            val private = byName.getValue("b.bin")

            assertEquals("normal", normal.getString("identity"))
            assertEquals("private:private-77", private.getString("identity"))
            for (index in 0 until saved.length()) {
                val record = saved.getJSONObject(index)
                assertFalse("the legacy pair must no longer be written", record.has("autoResumeAllowed"))
                assertFalse(record.has("privateScope"))
            }

            // The identity decides redaction: an ordinary record keeps its source URL and referer,
            // a private one keeps neither. The fragment case is here on purpose: a fragment can
            // carry a token the way a query can, and a fixture with a query only would not notice
            // the second cut being dropped.
            assertEquals("https://normal.example/a?t=1", normal.getString("url"))
            assertEquals("https://normal.example/from", normal.getString("referer"))
            assertEquals("", private.getString("url"))
            assertEquals("", private.getString("referer"))
            assertEquals("", byName.getValue("c.bin").getString("url"))
        } finally {
            handler.closeAndAwait()
        }
    }

    /** A record in the current shape. */
    private fun identityRecord(id: Long, url: String, filename: String, status: String, identity: String) =
        org.json.JSONObject()
            .put("id", id)
            .put("backend", "LOCAL")
            .put("url", url)
            .put("filename", filename)
            .put("status", status)
            .put("identity", identity)

    /** A record in the shape written before the identity field existed. */
    private fun legacyRecord(
        id: Long,
        url: String,
        filename: String,
        status: String,
        autoResumeAllowed: Boolean,
        privateScope: String?,
    ) = org.json.JSONObject()
        .put("id", id)
        .put("backend", "LOCAL")
        .put("url", url)
        .put("filename", filename)
        .put("status", status)
        .put("autoResumeAllowed", autoResumeAllowed)
        .apply { if (privateScope != null) put("privateScope", privateScope) }

    /**
     * A field that is present but unreadable is not the same as an absent one. Falling back to the
     * legacy pair would read a private record as an ordinary download — and then resume it against
     * the cookie jar, which is the boundary the identity exists to hold.
     */
    @Test fun aRecordWithAnUnreadableIdentityIsDroppedRatherThanReadAsOrdinary() {
        val context = RuntimeEnvironment.getApplication()
        val oversized = "s".repeat(DownloadIdentity.MAX_SCOPE_LENGTH + 1)
        val records = org.json.JSONArray()
            .put(identityRecord(-70, "https://private.example/c", "c.bin", "PAUSED", "private:$oversized"))
            .put(identityRecord(-71, "https://private.example/d", "d.bin", "PAUSED", "PRIVATE:7-1"))
            .put(identityRecord(-72, "https://normal.example/e", "e.bin", "COMPLETED", "normal"))
        context.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit()
            .putString("entries", records.toString()).commit()
        val handler = DownloadHandler(context)
        try {
            // The unreadable pair is gone; the readable record beside them is untouched.
            assertEquals(listOf("e.bin"), handler.downloads.value.map { it.filename })
            assertNull(handler.retry(-70))
            assertNull(handler.retry(-71))
        } finally {
            handler.closeAndAwait()
        }
    }

    /**
     * What the transfer service reads to decide the running notification's title. The identity
     * answers whether a task may be named at all; the item carries that conclusion so the service
     * never compares identities itself.
     */
    @Test fun onlyAnOrdinaryRecordIsProjectedAsNameableInNotifications() {
        val context = RuntimeEnvironment.getApplication()
        val records = org.json.JSONArray()
            .put(identityRecord(-60, "https://normal.example/a", "a.bin", "COMPLETED", "normal"))
            .put(identityRecord(-61, "https://private.example/b", "b.bin", "COMPLETED", "private:private-88"))
        context.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit()
            .putString("entries", records.toString()).commit()
        val handler = DownloadHandler(context)
        try {
            val items = handler.downloads.value.associateBy { it.filename }
            assertEquals(2, items.size)
            assertTrue(items.getValue("a.bin").showsFilenameInNotification)
            assertFalse(items.getValue("b.bin").showsFilenameInNotification)
            // The same projection tells the list what it may offer: no private session is running
            // here, so the record belongs to a session that is gone and cannot be resumed.
            assertTrue(items.getValue("a.bin").canResume)
            assertFalse(items.getValue("b.bin").canResume)
        } finally {
            handler.closeAndAwait()
        }
    }

    /**
     * Resumability follows the running session, and nothing about the task changes when the session
     * does — so the projection has to be rebuilt on the session boundary rather than only when a
     * download is touched. Without that rebuild the list kept offering "continue" for a task the
     * manager then refused.
     */
    /**
     * A launch that opens straight into private mode has no session start to mint a scope: the
     * first private request does, and every later request in that session has to join it. The
     * minting is a read-decide-write on the session identity, so this pins the contract the lock
     * around it protects — one session, one scope, whether or not anything announced the session.
     */
    @Test fun aPrivateSessionThatWasNeverStartedStillOwnsEveryRequestItMakes() {
        val context = RuntimeEnvironment.getApplication()
        val handler = DownloadHandler(context)
        try {
            // No rotatePrivateScope(): the first request mints the session.
            val first = (handler.enqueueOrGetExisting("https://private.example/a", null, null, null, isPrivate = true)
                as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(handler.enqueueOrGetExisting("https://private.example/b", null, null, null, isPrivate = true)
                is DownloadHandler.EnqueueOutcome.Started)
            // Both tasks belong to the session, so both are resumable inside it...
            assertTrue(handler.downloads.value.first { it.id == first }.canResume)
            // ...and the same URL asked again coalesces instead of starting a parallel copy, which
            // is only possible while every request resolves to the same identity.
            val again = handler.enqueueOrGetExisting("https://private.example/a", null, null, null, isPrivate = true)
            assertTrue(again is DownloadHandler.EnqueueOutcome.Existing)
        } finally {
            handler.closeAndAwait()
        }
    }

    @Test fun resumabilityFollowsTheRunningPrivateSession() {
        val context = RuntimeEnvironment.getApplication()
        val handler = DownloadHandler(context)
        try {
            handler.rotatePrivateScope()
            val id = (handler.enqueueOrGetExisting("https://private.example/c", null, null, null, isPrivate = true)
                as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(
                "the session that created the task resumes it",
                handler.downloads.value.single { it.id == id }.canResume,
            )
            handler.endPrivateScope()
            assertFalse(
                "the task is not resumable once its session has ended",
                handler.downloads.value.single { it.id == id }.canResume,
            )
            // Ordinary tasks are unaffected by either boundary.
            val normal = (handler.enqueueOrGetExisting("https://normal.example/d", null, null, null)
                as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(handler.downloads.value.single { it.id == normal }.canResume)
        } finally {
            handler.closeAndAwait()
        }
    }

    @Test fun aLegacyPrivateRecordIsSanitisedOnRestoreAndStaysUnresumable() {
        val context = RuntimeEnvironment.getApplication()
        // The shape written before the scope field existed: private, but with no privateScope.
        // Its scope therefore reads back as null, which is also what normal browsing has.
        val data = """[{"id":-40,"backend":"LOCAL","url":"https://private.example/f?token=secret&id=7",""" +
            """"filename":"f.bin","status":"PAUSED","autoResumeAllowed":false}]"""
        context.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit()
            .putString("entries", data).commit()
        val handler = DownloadHandler(context)
        try {
            // Restoring rewrites the snapshot in the current format, which is what applies the
            // current URL rule: without that, the token would sit in preferences until some
            // other write happened to occur, and a finished record reaches no other write.
            val saved = JSONArray(
                context.getSharedPreferences("downloads", Context.MODE_PRIVATE)
                    .getString("entries", "[]"),
            ).getJSONObject(0)
            assertEquals("", saved.getString("url"))
            assertEquals(1, saved.getInt("version"))
            // Normal browsing is not the session that created it, so it cannot be resumed —
            // the URL it would fetch is no longer the one the transfer started from.
            assertNull(handler.retry(-40))
        } finally {
            handler.closeAndAwait()
        }
    }

    @Test fun aRecordFromANewerSchemaIsDroppedRatherThanReinterpreted() {
        val context = RuntimeEnvironment.getApplication()
        val records = org.json.JSONArray()
            .put(
                org.json.JSONObject().put("version", 99).put("id", -30L)
                    .put("backend", "SOME_FUTURE_BACKEND").put("url", "https://example.org/a")
                    .put("filename", "a.bin").put("status", "COMPLETED"),
            )
            .put(
                org.json.JSONObject().put("version", 1).put("id", -31L)
                    .put("backend", "LOCAL").put("url", "https://example.org/b")
                    .put("filename", "b.bin").put("status", "UNKNOWN_STATUS"),
            )
            // Valid in every other respect, so only the version gate can be what drops it: beside a
            // bogus backend the enum check would take the blame instead.
            .put(identityRecord(-32, "https://example.org/c", "c.bin", "COMPLETED", "normal").put("version", 2))
        context.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit()
            .putString("entries", records.toString()).commit()
        val handler = DownloadHandler(context)
        try {
            // None of them may surface as a download this build thinks it can act on.
            assertTrue(handler.downloads.value.isEmpty())
        } finally {
            handler.closeAndAwait()
        }
    }

    @Test fun startupMarksInterruptedTasksPausedButDoesNotAutomaticallyResumePrivateTasks() {
        val context = RuntimeEnvironment.getApplication()
        val data = """[{"id":-15,"backend":"LOCAL","url":"https://private.example/file","filename":"private.bin","status":"DOWNLOADING","autoResumeAllowed":false,"bytesDownloaded":123}]"""
        context.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit().putString("entries", data).commit()
        val handler = DownloadHandler(context)
        try {
            assertEquals(DownloadStatus.PAUSED, handler.downloads.value.single().status)
            handler.resumeInterrupted()
            assertEquals(DownloadStatus.PAUSED, handler.downloads.value.single().status)
            val saved = JSONArray(context.getSharedPreferences("downloads", Context.MODE_PRIVATE).getString("entries", "[]"))
            assertFalse(saved.getJSONObject(0).has("cookie"))
        } finally { handler.closeAndAwait() }
    }

    /**
     * Progress ticks are coalesced, so a burst of them leaves one rebuild pending. A terminal
     * transition must not wait for it: the cancelled record is gone from the published list at
     * once, and what remains is the same projection, in the same order.
     */
    @Test fun aTerminalTransitionIsPublishedWithoutWaitingForTheProgressWindow() {
        val context = RuntimeEnvironment.getApplication()
        val records = JSONArray()
            .put(identityRecord(-200, "https://example.test/a", "a.bin", "PAUSED", "normal").put("timestamp", 3000))
            .put(identityRecord(-201, "https://example.test/b", "b.bin", "PAUSED", "normal").put("timestamp", 2000))
            .put(identityRecord(-202, "https://example.test/c", "c.bin", "COMPLETED", "normal").put("timestamp", 1000))
        context.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit()
            .putString("entries", records.toString()).commit()
        val handler = DownloadHandler(context)
        try {
            val publishProgress = DownloadHandler::class.java
                .getDeclaredMethod("publishProgress").apply { isAccessible = true }
            repeat(20) { publishProgress.invoke(handler) }
            val scheduled = DownloadHandler::class.java.getDeclaredField("progressPublishScheduled")
                .apply { isAccessible = true }.get(handler) as java.util.concurrent.atomic.AtomicBoolean
            assertTrue("a coalesced tick leaves one rebuild pending", scheduled.get())
            handler.cancel(-201)
            assertEquals(listOf("a.bin", "c.bin"), handler.downloads.value.map { it.filename })
            assertEquals(
                listOf(DownloadStatus.PAUSED, DownloadStatus.COMPLETED),
                handler.downloads.value.map { it.status },
            )
        } finally { handler.closeAndAwait() }
    }

    @Test fun failedCompletionCommitHandlesNonIoCauseRetryFailureAndNotifications() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/file.bin") { exchange ->
            exchange.sendResponseHeaders(200, 3)
            exchange.responseBody.use { it.write(byteArrayOf(1, 2, 3)) }
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}/file.bin"
        try {
            // 1) Non-IO recoverable storage exception (SQLException) -> overlays once, cleans temp, notifies once.
            val base1 = connectedContext()
            val notif1 = org.robolectric.Shadows.shadowOf(base1.getSystemService(android.app.NotificationManager::class.java))
            notif1.setNotificationsEnabled(true)
            val ctx1 = FailFirstDownloadCommit(base1, commitFailure = { throw android.database.SQLException("storage busy") })
            val h1 = DownloadHandler(ctx1)
            try {
                val id = (h1.enqueueOrGetExisting(url, null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
                withTimeout(10_000) {
                    h1.downloads.first { rows -> rows.any { it.id == id && it.status == DownloadStatus.COMPLETED } }
                }
                withTimeout(5_000) { while (notif1.activeNotifications.none { it.id == id.hashCode() }) delay(10) }
                assertTrue(ctx1.attempted.get())
                assertEquals(1, ctx1.overlayAttempts.get())
                val restored = DownloadMetadataStore(ctx1.prefs).load()
                assertEquals(DownloadStatus.COMPLETED, restored.entries.single { it.id == id }.status)
                assertFalse(File(base1.noBackupFilesDir, "browser-downloads/$id").exists())
                assertEquals(1, notif1.activeNotifications.count { it.id == id.hashCode() })
            } finally { h1.closeAndAwait() }

            // 1b) Programming error (IllegalStateException) -> must NOT be treated as recoverable overlay retry.
            val baseProg = connectedContext()
            baseProg.getSharedPreferences(DownloadMetadataStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
            val ctxProg = FailFirstDownloadCommit(baseProg, commitFailure = { throw IllegalStateException("programming bug") })
            val hProg = DownloadHandler(ctxProg)
            try {
                val id = (hProg.enqueueOrGetExisting(url, null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
                withTimeout(10_000) {
                    hProg.downloads.first { rows -> rows.any { it.id == id && it.status == DownloadStatus.COMPLETED } }
                }
                assertTrue(ctxProg.attempted.get())
                assertEquals("programming error must not trigger overlay retry", 0, ctxProg.overlayAttempts.get())
            } finally { hProg.closeAndAwait() }

            // 2) Overlay retry also fails -> still cleans temp parts, publishes COMPLETED, and notifies once.
            val base2 = connectedContext()
            base2.getSharedPreferences(DownloadMetadataStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
            val nm2 = base2.getSystemService(android.app.NotificationManager::class.java)
            nm2.cancelAll()
            val notif2 = org.robolectric.Shadows.shadowOf(nm2)
            notif2.setNotificationsEnabled(true)
            val ctx2 = FailFirstDownloadCommit(base2, failOverlayApply = true)
            val h2 = DownloadHandler(ctx2)
            try {
                val id = (h2.enqueueOrGetExisting(url, null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
                withTimeout(10_000) {
                    h2.downloads.first { rows -> rows.any { it.id == id && it.status == DownloadStatus.COMPLETED } }
                }
                withTimeout(5_000) { while (notif2.activeNotifications.none { it.id == id.hashCode() }) delay(10) }
                assertTrue(ctx2.attempted.get())
                assertEquals(1, ctx2.overlayAttempts.get())
                assertFalse(File(base2.noBackupFilesDir, "browser-downloads/$id").exists())
                assertEquals(1, notif2.activeNotifications.count { it.id == id.hashCode() })
            } finally { h2.closeAndAwait() }

            // 3) Notifications disabled -> still completes and cleans up without posting notifications.
            val base3 = connectedContext()
            base3.getSharedPreferences(DownloadMetadataStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
            val nm3 = base3.getSystemService(android.app.NotificationManager::class.java)
            nm3.cancelAll()
            val notif3 = org.robolectric.Shadows.shadowOf(nm3)
            notif3.setNotificationsEnabled(false)
            val ctx3 = FailFirstDownloadCommit(base3)
            val h3 = DownloadHandler(ctx3)
            try {
                val id = (h3.enqueueOrGetExisting(url, null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
                withTimeout(10_000) {
                    h3.downloads.first { rows -> rows.any { it.id == id && it.status == DownloadStatus.COMPLETED } }
                }
                delay(50)
                assertTrue(notif3.activeNotifications.isEmpty())
                assertFalse(File(base3.noBackupFilesDir, "browser-downloads/$id").exists())
            } finally { h3.closeAndAwait() }
        } finally {
            server.stop(0)
        }
    }

    @Test fun updateLinkRetriesTransient429And503WithoutRedoingCheckpointSwitch() = runBlocking {
        val context = connectedContext()
        val body = ByteArray(16 * 1024) { (it % 251).toByte() }
        val probeCalls = java.util.concurrent.atomic.AtomicInteger()
        val resumeCalls = java.util.concurrent.atomic.AtomicInteger()
        val notFoundCalls = java.util.concurrent.atomic.AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/ok") { exchange ->
                val range = requireNotNull(exchange.requestHeaders.getFirst("Range"))
                if (range == "bytes=0-0") {
                    if (probeCalls.incrementAndGet() == 1) {
                        exchange.sendResponseHeaders(429, -1); exchange.close(); return@createContext
                    }
                    exchange.responseHeaders.add("ETag", "\"stable\"")
                    exchange.responseHeaders.add("Content-Range", "bytes 0-0/${body.size}")
                    exchange.sendResponseHeaders(206, 1)
                    exchange.responseBody.use { it.write(body, 0, 1) }
                    exchange.close()
                    return@createContext
                }
                if (range == "bytes=1234-${body.lastIndex}" && resumeCalls.incrementAndGet() == 1) {
                    exchange.sendResponseHeaders(503, -1); exchange.close(); return@createContext
                }
                val (first, last) = range.removePrefix("bytes=").split('-').map(String::toInt)
                val slice = body.copyOfRange(first, last + 1)
                exchange.responseHeaders.add("ETag", "\"stable\"")
                exchange.responseHeaders.add("Content-Range", "bytes $first-$last/${body.size}")
                exchange.sendResponseHeaders(206, slice.size.toLong())
                runCatching { exchange.responseBody.use { it.write(slice) } }
                exchange.close()
            }
            createContext("/missing") { exchange ->
                notFoundCalls.incrementAndGet()
                exchange.sendResponseHeaders(404, -1)
                exchange.close()
            }
            start()
        }
        val id = -429503L
        val oldUrl = "http://expired.example/file"
        val okUrl = "http://127.0.0.1:${server.address.port}/ok"
        val missingUrl = "http://127.0.0.1:${server.address.port}/missing"
        context.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit().putString(
            "entries",
            JSONArray().put(identityRecord(id, oldUrl, "retry.bin", "FAILED", "normal")
                .put("bytesDownloaded", 1234).put("totalBytes", body.size)).toString(),
        ).commit()
        val directory = File(context.noBackupFilesDir, "browser-downloads/$id").apply { mkdirs() }
        File(directory, "part-0").writeBytes(body.copyOfRange(0, 1234))
        DownloadCheckpoint(DownloadCheckpoint.digest(oldUrl), body.size.toLong(), "\"stable\"", 1).save(directory)
        val handler = DownloadHandler(context)
        try {
            // Non-retryable 404 fails immediately without retry and preserves old checkpoint.
            assertTrue(handler.updateLink(id, missingUrl) { Result.success(null) })
            val failed = withTimeout(5_000) { handler.downloads.first { it.single().status == DownloadStatus.FAILED } }.single()
            assertEquals(DownloadFailure.NOT_FOUND, failed.failure)
            assertEquals(1, notFoundCalls.get())
            assertEquals(oldUrl, failed.url)

            // Transient 429 on probe + 503 on resume both retry; probe is NOT repeated after commit!
            assertTrue(handler.updateLink(id, okUrl) { Result.success(null) })
            val completed = withTimeout(15_000) { handler.downloads.first { it.single().status == DownloadStatus.COMPLETED } }.single()
            assertEquals(okUrl, completed.url)
            assertEquals(body.size.toLong(), completed.bytesDownloaded)
            assertEquals("probe retries once on 429 and is not redone after checkpoint commit", 2, probeCalls.get())
            assertEquals("resume retries once on 503", 2, resumeCalls.get())
        } finally {
            handler.closeAndAwait()
            server.stop(0)
            directory.deleteRecursively()
        }
    }

    @org.robolectric.annotation.Implements(android.app.DownloadManager::class)
    class BlockingLegacyQueryManager : org.robolectric.shadows.ShadowDownloadManager() {
        companion object {
            // The periodic legacy refresh can also query after the first refresh has completed.
            val beforeExportQuery = ThreadLocal<() -> Unit>()
        }

        @org.robolectric.annotation.Implementation
        override fun query(query: android.app.DownloadManager.Query): android.database.Cursor {
            beforeExportQuery.get()?.invoke()
            return super.query(query)
        }
    }

    @Config(shadows = [BlockingLegacyQueryManager::class])
    @Test fun exportRecordsRunsLegacyQueryOutsideTaskLock() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(android.app.DownloadManager::class.java)
        val req = android.app.DownloadManager.Request(android.net.Uri.parse("https://example.test/legacy.bin"))
        manager.remove(manager.enqueue(req))
        val legacyId = manager.enqueue(req)
        org.robolectric.Shadows.shadowOf(req).apply {
            setStatus(android.app.DownloadManager.STATUS_SUCCESSFUL)
            setBytesSoFar(512)
            setTotalSize(512)
        }
        DownloadMetadataStore(context.getSharedPreferences("downloads", Context.MODE_PRIVATE)).save(listOf(
            DownloadMetadata(legacyId, DownloadBackend.LEGACY_SYSTEM, "https://example.test/legacy.bin", "", null, null,
                "application/octet-stream", "legacy.bin", null, 2, DownloadStatus.COMPLETED),
            DownloadMetadata(-88, DownloadBackend.LOCAL, "https://example.test/local.bin", "", null, null,
                "application/octet-stream", "local.bin", null, 1, DownloadStatus.PAUSED),
        ))
        val handler = DownloadHandler(context)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        try {
            // Wait for initial refresh() before arming the blocking latch.
            org.robolectric.util.ReflectionHelpers.getField<kotlinx.coroutines.Job>(handler, "refreshJob").join()
            val exporter = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                val exportedFuture = exporter.submit<JSONArray> {
                    BlockingLegacyQueryManager.beforeExportQuery.set {
                        entered.countDown()
                        check(release.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "cancel blocked on taskLock" }
                    }
                    try {
                        handler.exportRecords()
                    } finally {
                        BlockingLegacyQueryManager.beforeExportQuery.remove()
                    }
                }
                assertTrue("exportRecords must enter queryLegacy", entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                // While queryLegacy is blocked, taskLock must be free for other operations (e.g. cancel).
                handler.cancel(-88)
                assertTrue(handler.downloads.value.none { it.id == -88L })
                release.countDown()
                val exported = exportedFuture.get(5, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(2, exported.length())
            } finally {
                release.countDown()
                exporter.shutdownNow()
            }
        } finally { handler.closeAndAwait() }
    }

    @Test fun nonCompletedSaveFailureAndReplacedOwnerOrMetadataNeverOverlayOrNotify() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/ok.bin") { exchange ->
            exchange.sendResponseHeaders(200, 4)
            exchange.responseBody.use { it.write(byteArrayOf(1, 2, 3, 4)) }
        }
        server.createContext("/fail.bin") { exchange ->
            exchange.sendResponseHeaders(403, -1)
            exchange.close()
        }
        server.start()
        val okUrl = "http://127.0.0.1:${server.address.port}/ok.bin"
        val failUrl = "http://127.0.0.1:${server.address.port}/fail.bin"
        try {
            // 1) Non-completed task (FAILED, confirmed=false) hits recoverable storage exception on saveLater() ->
            //    must NOT call persistChanges (overlayAttempts == 0) and must NOT send completion notification.
            val baseFailDirect = connectedContext()
            baseFailDirect.getSharedPreferences(DownloadMetadataStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
            val nmFail = baseFailDirect.getSystemService(android.app.NotificationManager::class.java)
            nmFail.cancelAll()
            val notifFail = org.robolectric.Shadows.shadowOf(nmFail).apply { setNotificationsEnabled(true) }
            val ctxFailDirect = FailFirstDownloadCommit(
                baseFailDirect,
                failFirstApply = { throw android.database.SQLException("non-completed storage fail") },
            )
            val hFail = DownloadHandler(ctxFailDirect)
            try {
                val id = -901L
                val failedEntry = DownloadMetadata(
                    id, DownloadBackend.LOCAL, failUrl, "", null, null,
                    "application/octet-stream", "denied.bin", null, 1L,
                    DownloadStatus.FAILED, failure = DownloadFailure.AUTHORIZATION,
                )
                val metaMap = DownloadHandler::class.java.getDeclaredField("metadata").apply { isAccessible = true }.get(hFail) as MutableMap<Long, DownloadMetadata>
                val jobsMap = DownloadHandler::class.java.getDeclaredField("jobs").apply { isAccessible = true }.get(hFail) as MutableMap<Long, kotlinx.coroutines.Job>
                val owner = kotlinx.coroutines.Job()
                metaMap[id] = failedEntry
                jobsMap[id] = owner
                val finish = DownloadHandler::class.java.getDeclaredMethod("finishTransfer", Long::class.javaPrimitiveType, kotlinx.coroutines.Job::class.java, kotlin.coroutines.Continuation::class.java)
                    .apply { isAccessible = true }
                kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont -> finish.invoke(hFail, id, owner, cont) }
                assertTrue("non-completed save path must have been exercised", ctxFailDirect.attempted.get())
                assertEquals("non-completed task must not trigger saveChanges overlay", 0, ctxFailDirect.overlayAttempts.get())
                assertTrue("non-completed task must not post completion notification", notifFail.activeNotifications.none { it.id == id.hashCode() })
            } finally { hFail.closeAndAwait() }

            // 2a) Replaced owner job during initial commit before exception returns -> no overlay, no notification, new record intact.
            run {
                val baseOwner = connectedContext()
                baseOwner.getSharedPreferences(DownloadMetadataStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
                val nmOwner = baseOwner.getSystemService(android.app.NotificationManager::class.java)
                nmOwner.cancelAll()
                val notifOwner = org.robolectric.Shadows.shadowOf(nmOwner).apply { setNotificationsEnabled(true) }
                lateinit var hOwner: DownloadHandler
                var targetId = 0L
                val replacementJob = kotlinx.coroutines.Job()
                val ctxOwner = FailFirstDownloadCommit(
                    baseOwner,
                    onCommitStart = {
                        val jobsMap = DownloadHandler::class.java.getDeclaredField("jobs").apply { isAccessible = true }.get(hOwner) as MutableMap<Long, kotlinx.coroutines.Job>
                        jobsMap[targetId] = replacementJob
                    },
                    commitFailure = { throw android.database.SQLException("owner replaced during commit") },
                )
                hOwner = DownloadHandler(ctxOwner)
                try {
                    targetId = -902L
                    val metaMap = DownloadHandler::class.java.getDeclaredField("metadata").apply { isAccessible = true }.get(hOwner) as MutableMap<Long, DownloadMetadata>
                    val jobsMap = DownloadHandler::class.java.getDeclaredField("jobs").apply { isAccessible = true }.get(hOwner) as MutableMap<Long, kotlinx.coroutines.Job>
                    val oldOwner = kotlinx.coroutines.Job()
                    val entry = DownloadMetadata(targetId, DownloadBackend.LOCAL, okUrl, "", null, null, "application/octet-stream", "owner.bin", "content://ok", 1L, DownloadStatus.COMPLETED)
                    metaMap[targetId] = entry
                    jobsMap[targetId] = oldOwner
                    val finish = DownloadHandler::class.java.getDeclaredMethod("finishTransfer", Long::class.javaPrimitiveType, kotlinx.coroutines.Job::class.java, kotlin.coroutines.Continuation::class.java)
                        .apply { isAccessible = true }
                    kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont -> finish.invoke(hOwner, targetId, oldOwner, cont) }
                    assertTrue(ctxOwner.attempted.get())
                    assertEquals("replaced owner must not overlay", 0, ctxOwner.overlayAttempts.get())
                    assertTrue("replaced owner must not notify", notifOwner.activeNotifications.none { it.id == targetId.hashCode() })
                    assertSame(replacementJob, jobsMap[targetId])
                } finally { hOwner.closeAndAwait() }
            }

            // 2b) Replaced metadata during initial commit before exception returns -> no overlay, no notification, new record intact.
            run {
                val baseMeta = connectedContext()
                baseMeta.getSharedPreferences(DownloadMetadataStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
                val nmMeta = baseMeta.getSystemService(android.app.NotificationManager::class.java)
                nmMeta.cancelAll()
                val notifMeta = org.robolectric.Shadows.shadowOf(nmMeta).apply { setNotificationsEnabled(true) }
                lateinit var hMeta: DownloadHandler
                var targetId = 0L
                val replacementMeta = DownloadMetadata(-903L, DownloadBackend.LOCAL, okUrl, "", null, null, "application/octet-stream", "newer.bin", null, 2L, DownloadStatus.DOWNLOADING)
                val ctxMeta = FailFirstDownloadCommit(
                    baseMeta,
                    onCommitStart = {
                        val metaMap = DownloadHandler::class.java.getDeclaredField("metadata").apply { isAccessible = true }.get(hMeta) as MutableMap<Long, DownloadMetadata>
                        metaMap[targetId] = replacementMeta
                    },
                    commitFailure = { throw android.database.SQLException("metadata replaced during commit") },
                )
                hMeta = DownloadHandler(ctxMeta)
                try {
                    targetId = -903L
                    val metaMap = DownloadHandler::class.java.getDeclaredField("metadata").apply { isAccessible = true }.get(hMeta) as MutableMap<Long, DownloadMetadata>
                    val jobsMap = DownloadHandler::class.java.getDeclaredField("jobs").apply { isAccessible = true }.get(hMeta) as MutableMap<Long, kotlinx.coroutines.Job>
                    val owner = kotlinx.coroutines.Job()
                    val oldEntry = DownloadMetadata(targetId, DownloadBackend.LOCAL, okUrl, "", null, null, "application/octet-stream", "old.bin", "content://old", 1L, DownloadStatus.COMPLETED)
                    metaMap[targetId] = oldEntry
                    jobsMap[targetId] = owner
                    val finish = DownloadHandler::class.java.getDeclaredMethod("finishTransfer", Long::class.javaPrimitiveType, kotlinx.coroutines.Job::class.java, kotlin.coroutines.Continuation::class.java)
                        .apply { isAccessible = true }
                    kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont -> finish.invoke(hMeta, targetId, owner, cont) }
                    assertTrue(ctxMeta.attempted.get())
                    assertEquals("replaced metadata must not overlay", 0, ctxMeta.overlayAttempts.get())
                    assertTrue("replaced metadata must not notify", notifMeta.activeNotifications.none { it.id == targetId.hashCode() })
                    assertSame(replacementMeta, metaMap[targetId])
                } finally { hMeta.closeAndAwait() }
            }
        } finally { server.stop(0) }
    }

    @Test fun updateLinkCancelDuringRetryBackoffAbortsWithoutRetrying() = runBlocking {
        val context = connectedContext()
        val body = ByteArray(4096) { (it and 0xFF).toByte() }
        val probeCalls = java.util.concurrent.atomic.AtomicInteger()
        val firstProbeEntered = java.util.concurrent.CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/slow-backoff") { exchange ->
                probeCalls.incrementAndGet()
                exchange.responseHeaders.add("Retry-After", "60")
                exchange.sendResponseHeaders(429, -1)
                exchange.close()
                firstProbeEntered.countDown()
            }
            start()
        }
        val id = -429999L
        val oldUrl = "http://expired.example/file"
        val newUrl = "http://127.0.0.1:${server.address.port}/slow-backoff"
        context.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit().putString(
            "entries",
            JSONArray().put(identityRecord(id, oldUrl, "cancel-backoff.bin", "FAILED", "normal")
                .put("bytesDownloaded", 1024).put("totalBytes", body.size)).toString(),
        ).commit()
        val directory = File(context.noBackupFilesDir, "browser-downloads/$id").apply { mkdirs() }
        File(directory, "part-0").writeBytes(body.copyOfRange(0, 1024))
        DownloadCheckpoint(DownloadCheckpoint.digest(oldUrl), body.size.toLong(), "\"stable\"", 1).save(directory)
        val handler = DownloadHandler(context)
        try {
            assertTrue(handler.updateLink(id, newUrl) { Result.success(null) })
            assertTrue("First 429 probe must execute", firstProbeEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            // Cancel while sleeping inside the retry backoff -> must abort immediately without a 2nd request.
            handler.cancel(id)
            withTimeout(5_000) { handler.downloads.first { rows -> rows.none { it.id == id } } }
            delay(200)
            assertEquals("Cancelled updateLink must not perform a second retry", 1, probeCalls.get())
        } finally {
            handler.closeAndAwait()
            server.stop(0)
            directory.deleteRecursively()
        }
    }
}
