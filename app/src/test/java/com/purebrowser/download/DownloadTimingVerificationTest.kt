package com.purebrowser.download

import android.app.Application
import android.app.Notification
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import com.purebrowser.R
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** SharedPreferences whose full-snapshot write fails once on the metadata writer thread. */
internal class FailingSnapshotContext(base: Context) : ContextWrapper(base) {
    val prefs = base.getSharedPreferences(DownloadMetadataStore.PREFS_NAME, Context.MODE_PRIVATE)
    @Volatile var failNextWriterApply = false
    private val wrapped = object : SharedPreferences by prefs {
        override fun edit(): SharedPreferences.Editor {
            val editor = prefs.edit()
            if (!failNextWriterApply || Thread.currentThread().name != "download-metadata") return editor
            return object : SharedPreferences.Editor by editor {
                override fun apply() {
                    failNextWriterApply = false
                    throw java.io.IOException("Simulated snapshot write failure")
                }
            }
        }
    }

    override fun getApplicationContext(): Context = this
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        if (name == DownloadMetadataStore.PREFS_NAME) wrapped else super.getSharedPreferences(name, mode)
}

/** Dispatches every task only when the test explicitly runs it. */
internal class QueuedDispatcher : CoroutineDispatcher() {
    private val tasks = ArrayDeque<Runnable>()
    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
        synchronized(tasks) { tasks.addLast(block) }
    }
    fun runNext(): Boolean {
        val task = synchronized(tasks) { tasks.removeFirstOrNull() } ?: return false
        task.run()
        return true
    }
    fun runAll(): Int {
        var count = 0
        while (runNext()) count++
        return count
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DownloadTimingVerificationTest {
    @Test fun failedTransferWhoseRecordWriteFailsStillPublishesFailureAndLinkPrompt() = runBlocking {
        val context = FailingSnapshotContext(connectedContext())
        val notifications = shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
        notifications.setNotificationsEnabled(true)
        val denied = java.util.concurrent.atomic.AtomicBoolean(false)
        val total = 2 * 1024 * 1024
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool { task -> Thread(task).apply { isDaemon = true } }
            createContext("/file") { exchange ->
                if (denied.get()) { exchange.sendResponseHeaders(403, -1); exchange.close(); return@createContext }
                val range = exchange.requestHeaders.getFirst("Range")
                val (first, last) = range?.removePrefix("bytes=")?.split('-')?.map(String::toInt)
                    ?: listOf(0, total - 1)
                exchange.responseHeaders.add("ETag", "\"timing-stable\"")
                if (range != null) exchange.responseHeaders.add("Content-Range", "bytes $first-$last/$total")
                exchange.sendResponseHeaders(if (range == null) 200 else 206, (last - first + 1).toLong())
                runCatching { exchange.responseBody.use { output ->
                    var remaining = last - first + 1
                    val block = ByteArray(16384) { 4 }
                    while (remaining > 0) {
                        val count = minOf(remaining, block.size)
                        output.write(block, 0, count); output.flush(); remaining -= count
                        Thread.sleep(5)
                    }
                } }
                exchange.close()
            }
            start()
        }
        val handler = DownloadHandler(context)
        try {
            val id = (handler.enqueueOrGetExisting("http://127.0.0.1:${server.address.port}/file", null, null, null)
                as DownloadHandler.EnqueueOutcome.Started).id
            while (handler.downloads.value.single { it.id == id }.bytesDownloaded <= 0) delay(20)
            handler.pause(id)
            assertEquals(DownloadStatus.PAUSED, handler.downloads.value.single { it.id == id }.status)
            assertTrue(handler.canUpdateLink(id))
            denied.set(true)
            context.failNextWriterApply = true
            assertEquals(id, handler.retry(id))
            withTimeout(10_000) { while (registry(handler, "jobs").containsKey(id)) delay(20) }
            delay(300)
            val failed = handler.downloads.value.single { it.id == id }
            assertEquals(DownloadFailure.AUTHORIZATION, failed.failure)
            assertEquals(DownloadStatus.FAILED, failed.status)
            assertTrue(handler.canUpdateLink(id))
            assertTrue("An actionable failure must still notify after a failed record write",
                notifications.activeNotifications.any { it.id == id.hashCode() && isLinkPrompt(context, it.notification) })
        } finally {
            handler.closeAndAwait(); server.stop(0)
            (server.executor as java.util.concurrent.ExecutorService).shutdownNow()
        }
    }

    @Test fun completedCommitFailureStillPostsTheCompletionNotice() = runBlocking {
        val context = FailFirstDownloadCommit(connectedContext())
        val notifications = shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
        notifications.setNotificationsEnabled(true)
        val payload = ByteArray(2048) { 8 }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/file.bin") { exchange ->
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
        server.start()
        val handler = DownloadHandler(context)
        try {
            val id = (handler.enqueueOrGetExisting("http://127.0.0.1:${server.address.port}/file.bin", null, null, null)
                as DownloadHandler.EnqueueOutcome.Started).id
            withTimeout(5_000) {
                while (handler.downloads.value.none { it.id == id && it.status == DownloadStatus.COMPLETED }) delay(20)
            }
            assertTrue(context.attempted.get())
            withTimeout(5_000) {
                while (notifications.activeNotifications.none { it.id == id.hashCode() }) delay(20)
            }
            assertTrue("A published completion must still notify",
                notifications.activeNotifications.any { it.id == id.hashCode() && isCompleted(context, it.notification) })
        } finally { handler.closeAndAwait(); server.stop(0) }
    }

    @Test fun replacementLinkCanBeRetriedAfterATransientProbeFailure() = runBlocking {
        val context = connectedContext()
        val body = ByteArray(256 * 1024) { (it % 251).toByte() }
        val probes = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool { task -> Thread(task).apply { isDaemon = true } }
            createContext("/new") { exchange ->
                // Exhaust retryTransfer (initial attempt + 2 retries) before succeeding on the manual retry.
                if (probes.incrementAndGet() <= 3) {
                    exchange.sendResponseHeaders(503, -1); exchange.close(); return@createContext
                }
                val range = requireNotNull(exchange.requestHeaders.getFirst("Range"))
                val (first, last) = range.removePrefix("bytes=").split('-').map(String::toInt)
                exchange.responseHeaders.add("ETag", "\"stable\"")
                exchange.responseHeaders.add("Content-Range", "bytes $first-$last/${body.size}")
                exchange.sendResponseHeaders(206, (last - first + 1).toLong())
                runCatching { exchange.responseBody.use { it.write(body, first, last - first + 1) } }
                exchange.close()
            }
            start()
        }
        val id = -321L
        val oldUrl = "http://expired.example/file"
        val newUrl = "http://127.0.0.1:${server.address.port}/new"
        val prefs = context.getSharedPreferences("downloads", Context.MODE_PRIVATE)
        prefs.edit().putString("entries", JSONArray().put(org.json.JSONObject()
            .put("version", 1).put("id", id).put("backend", "LOCAL").put("url", oldUrl)
            .put("filename", "kept.bin").put("status", "FAILED").put("identity", "normal")
            .put("bytesDownloaded", 1234).put("totalBytes", body.size).put("timestamp", 1)
            .put("failure", "AUTHORIZATION")).toString()).commit()
        val directory = File(context.noBackupFilesDir, "browser-downloads/$id").apply { mkdirs() }
        File(directory, "part-0").writeBytes(body.copyOfRange(0, 1234))
        DownloadCheckpoint(DownloadCheckpoint.digest(oldUrl), body.size.toLong(), "\"stable\"", 1).save(directory)
        val handler = DownloadHandler(context)
        try {
            assertTrue(handler.canUpdateLink(id))
            assertTrue(handler.updateLink(id, newUrl) { error("Normal task must not query private cookies") })
            withTimeout(5_000) {
                while (handler.downloads.value.single { it.id == id }.status != DownloadStatus.FAILED) delay(20)
            }
            val first = handler.downloads.value.single { it.id == id }
            assertEquals(DownloadFailure.SERVER, first.failure)
            assertTrue(handler.canUpdateLink(id))
            assertNotNull(DownloadCheckpoint.read(directory, oldUrl))
            assertArrayEquals(body.copyOfRange(0, 1234), File(directory, "part-0").readBytes())
            assertTrue(handler.updateLink(id, newUrl) { error("Normal task must not query private cookies") })
            withTimeout(10_000) {
                while (handler.downloads.value.single { it.id == id }.status != DownloadStatus.COMPLETED) delay(20)
            }
            val completed = handler.downloads.value.single { it.id == id }
            assertEquals(newUrl, completed.url)
            assertEquals(body.size.toLong(), completed.bytesDownloaded)
        } finally {
            handler.closeAndAwait(); server.stop(0); directory.deleteRecursively()
            (server.executor as java.util.concurrent.ExecutorService).shutdownNow()
        }
    }

    @Test fun importingRecordsWhileATransferRunsIsRejectedAndLeavesItIntact() = runBlocking {
        val context = connectedContext()
        val reading = java.util.concurrent.CountDownLatch(1)
        val proceed = java.util.concurrent.CountDownLatch(1)
        val payload = ByteArray(1024) { 1 }
        val response = DownloadResponse(object : ByteArrayInputStream(payload) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                reading.countDown()
                proceed.await(5, java.util.concurrent.TimeUnit.SECONDS)
                return super.read(buffer, offset, length)
            }
            override fun close() { proceed.countDown(); super.close() }
        }, payload.size.toLong())
        val handler = DownloadHandler(context)
        try {
            val id = (handler.enqueueOrGetExisting("https://files.test/running.bin", null, null, null,
                response = response) as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(reading.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse(handler.canImportRecords())
            var rejected = false
            try { handler.importRecords(JSONArray()) } catch (_: IllegalStateException) { rejected = true }
            assertTrue("A running transfer must block a record import", rejected)
            assertTrue(handler.downloads.value.single { it.id == id }.status.active)
            assertTrue(registry(handler, "jobs").containsKey(id))
            proceed.countDown()
            withTimeout(5_000) {
                while (handler.downloads.value.single { it.id == id }.status != DownloadStatus.COMPLETED) delay(20)
            }
            handler.importRecords(JSONArray())
            assertTrue(handler.downloads.value.isEmpty())
        } finally { proceed.countDown(); handler.closeAndAwait() }
    }

    @Test fun pageFileFailureKeepsItsWriterLockUntilCleanupFinishes() = runBlocking {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        val dispatcher = QueuedDispatcher()
        val manualScope = CoroutineScope(SupervisorJob() + dispatcher)
        DownloadHandler::class.java.getDeclaredField("transferScope").apply { isAccessible = true }
            .set(handler, manualScope)
        val offer = PageFileOffer("blob:https://example.com/manual", "https://example.com/page",
            "application/octet-stream", 1024, "manual.bin")
        try {
            val id = (handler.enqueueOrGetExisting("page-file://manual", null, null, null,
                pageFile = offer) as DownloadHandler.EnqueueOutcome.Started).id
            val source = object : PageFileSource {
                override fun start(id: Long, url: String, size: Long, sink: PageFileSink) = true
                override fun requestNext(id: Long, written: Long) = true
                override fun isTransferring(id: Long) = true
                override fun cancel() = Unit
            }
            assertTrue(handler.startPageFile(id, offer, source))
            assertEquals(DownloadStatus.DOWNLOADING, handler.downloads.value.single { it.id == id }.status)
            val writerLock = registry(handler, "transferLocks")[id]
            assertNotNull(writerLock)
            // The pump has not started yet, so the failure takes the uncontended branch directly.
            handler.failPageFile(id, "unavailable")
            assertEquals(DownloadStatus.FAILED, handler.downloads.value.single { it.id == id }.status)
            assertTrue("Writer lock must stay reserved while its cleanup is still queued",
                registry(handler, "transferLocks")[id] === writerLock)
            dispatcher.runAll()
            assertFalse(registry(handler, "transferLocks").containsKey(id))
        } finally {
            dispatcher.runAll()
            handler.closeAndAwait()
        }
    }

    private fun isLinkPrompt(context: Context, notification: Notification): Boolean =
        notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ==
            context.getString(R.string.download_link_attention)

    private fun isCompleted(context: Context, notification: Notification): Boolean =
        notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ==
            context.getString(R.string.download_complete_notification)

    private fun connectedContext(): Context {
        val context = RuntimeEnvironment.getApplication()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val shadow = shadowOf(connectivity)
        shadow.setActiveNetworkInfo(org.robolectric.shadows.ShadowNetworkInfo.newInstance(
            NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, true))
        shadow.setNetworkCapabilities(connectivity.activeNetwork,
            org.robolectric.shadows.ShadowNetworkCapabilities.newInstance().also {
                shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            })
        return context
    }

    private fun registry(handler: DownloadHandler, name: String): Map<*, *> =
        DownloadHandler::class.java.getDeclaredField(name).apply { isAccessible = true }.get(handler) as Map<*, *>
}
