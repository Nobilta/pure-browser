package com.purebrowser.download

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * The page-file path: a task whose bytes come from the document rather than from an address.
 *
 * The transfer is driven by a fake [PageFileDownload] because the real one needs a WebView, and what
 * is being tested here is everything downstream of it — the record, the slice pump, the temporary
 * file and what happens when the page stops early. The page half itself is covered by
 * `validation/node/blob-download.test.cjs`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PageFileDownloadTest {
    @Test fun aFailedOldWriterCannotCancelTheNextTransferOnTheSameSource() = runBlocking {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        val requested = java.util.concurrent.CountDownLatch(1)
        val proceed = java.util.concurrent.CountDownLatch(1)
        val current = java.util.concurrent.atomic.AtomicLong()
        val unscopedCancellations = java.util.concurrent.atomic.AtomicInteger()
        val source = object : PageFileSource {
            private var firstId = 0L
            private var sink: PageFileSink? = null
            override fun start(id: Long, url: String, size: Long, sink: PageFileSink): Boolean {
                if (!current.compareAndSet(0L, id)) return false
                if (firstId == 0L) firstId = id
                this.sink = sink
                return true
            }
            override fun requestNext(id: Long, written: Long): Boolean {
                if (id != firstId) return isTransferring(id)
                if (written == 0L) { sink!!.write(byteArrayOf(1)); return true }
                requested.countDown()
                check(proceed.await(10, java.util.concurrent.TimeUnit.SECONDS))
                return false
            }
            override fun isTransferring(id: Long) = current.get() == id
            override fun cancel() { unscopedCancellations.incrementAndGet(); current.set(0L) }
            override fun cancel(id: Long) { current.compareAndSet(id, 0L) }
        }
        try {
            val firstOffer = offer(2L).copy(url = "blob:https://example.com/old-writer")
            val oldId = (handler.enqueueOrGetExisting("page-file://old-writer", null, null, null,
                pageFile = firstOffer) as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(handler.startPageFile(oldId, firstOffer, source))
            assertTrue(requested.await(5, java.util.concurrent.TimeUnit.SECONDS))
            // The document has ended the old transfer; its writer has not finished cleaning up.
            assertTrue(current.compareAndSet(oldId, 0L))
            val nextOffer = offer(2L).copy(url = "blob:https://example.com/new-writer")
            val nextId = (handler.enqueueOrGetExisting("page-file://new-writer", null, null, null,
                pageFile = nextOffer) as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(handler.startPageFile(nextId, nextOffer, source))
            handler.failPageFile(oldId, "write")
            assertTrue(source.isTransferring(nextId))
            proceed.countDown()
            withTimeout(5_000) {
                handler.downloads.first { rows -> rows.any { it.id == oldId && it.status == DownloadStatus.FAILED } }
            }
            assertTrue(source.isTransferring(nextId))
            assertEquals(DownloadStatus.DOWNLOADING, handler.downloads.value.single { it.id == nextId }.status)
            assertEquals(0, unscopedCancellations.get())
        } finally {
            proceed.countDown()
            handler.closeAndAwait()
        }
    }

    @Test fun aRefusedForegroundServiceStopsThePageFile() = runBlocking {
        val context = object : android.content.ContextWrapper(connectedContext()) {
            override fun getApplicationContext(): Context = this
            override fun startForegroundService(service: android.content.Intent): android.content.ComponentName? {
                throw IllegalStateException("Background service start denied")
            }
        }
        val handler = DownloadHandler(context)
        val source = WaitingSource(ByteArray(1024))
        try {
            val id = (handler.enqueueOrGetExisting("page-file://service-denied", null, null, null,
                pageFile = offer(4096)) as DownloadHandler.EnqueueOutcome.Started).id
            assertFalse(handler.startPageFile(id, offer(4096), source))
            withTimeout(5_000) {
                handler.downloads.first { rows -> rows.any { it.id == id && it.status == DownloadStatus.FAILED } }
            }
            assertFalse(source.isTransferring(id))
            assertFalse(tempDirectory(context, id).exists())
        } finally { handler.closeAndAwait() }
    }

    @Test fun serviceTimeoutLeavesAnUnresumablePageFileToItsOwnPump() = runBlocking {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        val source = WaitingSource(ByteArray(1024))
        try {
            val id = (handler.enqueueOrGetExisting("page-file://service-timeout", null, null, null,
                pageFile = offer(4096)) as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(handler.startPageFile(id, offer(4096), source))
            val part = File(tempDirectory(context, id), "part-0")
            withTimeout(5_000) { while (!part.isFile || part.length() == 0L) delay(10) }
            handler.pauseActiveTransfers()
            // The budget expiring cannot make the document hand its bytes over a second time, so the
            // accepted transfer keeps running: what already reached the disk stays there, and the
            // record keeps saying what is happening.
            val item = handler.downloads.value.single { it.id == id }
            assertEquals(DownloadStatus.DOWNLOADING, item.status)
            assertFalse(item.canPause)
            assertTrue(source.isTransferring(id))
            assertEquals(1024L, part.length())
        } finally { handler.closeAndAwait() }
    }

    @Test fun cancellingAnActiveWriterRemovesItsPartsAndLock() = runBlocking {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        val written = kotlinx.coroutines.CompletableDeferred<Unit>()
        val live = java.util.concurrent.atomic.AtomicBoolean(true)
        val source = object : PageFileSource {
            lateinit var sink: PageFileSink
            override fun start(id: Long, url: String, size: Long, sink: PageFileSink): Boolean {
                this.sink = sink
                return true
            }
            override fun requestNext(id: Long, bytes: Long): Boolean {
                if (bytes == 0L) sink.write(ByteArray(1024)) else written.complete(Unit)
                return live.get()
            }
            override fun isTransferring(id: Long): Boolean = live.get()
            override fun cancel() { live.set(false) }
        }
        try {
            val id = (handler.enqueueOrGetExisting("page-file://cancel-lock", null, null, null,
                pageFile = offer(4096)) as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(handler.startPageFile(id, offer(4096), source))
            withTimeout(5_000) { written.await() }
            val locks = DownloadHandler::class.java.getDeclaredField("transferLocks").apply { isAccessible = true }
                .get(handler) as Map<*, *>
            handler.cancel(id)
            withTimeout(5_000) {
                while (tempDirectory(context, id).exists() || locks.containsKey(id)) delay(10)
            }
            assertFalse(live.get())
            assertTrue(handler.downloads.value.none { it.id == id })
        } finally { handler.closeAndAwait() }
    }

    private fun connectedContext(): Context {
        val context = RuntimeEnvironment.getApplication()
        val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
        val shadow = org.robolectric.Shadows.shadowOf(connectivity)
        shadow.setActiveNetworkInfo(
            org.robolectric.shadows.ShadowNetworkInfo.newInstance(
                android.net.NetworkInfo.DetailedState.CONNECTED, android.net.ConnectivityManager.TYPE_WIFI, 0, true, true,
            ),
        )
        shadow.setNetworkCapabilities(
            connectivity.activeNetwork,
            org.robolectric.shadows.ShadowNetworkCapabilities.newInstance().also {
                org.robolectric.Shadows.shadowOf(it).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            },
        )
        return context
    }

    private fun offer(size: Long, name: String = "report.bin") = PageFileOffer(
        url = "blob:https://example.com/abc",
        pageUrl = "https://example.com/page",
        mimeType = "application/pdf",
        size = size,
        name = name,
    )

    /**
     * A [PageFileDownload] stand-in that hands slices over the way the real one does: the sink is
     * called on a background thread, and the next slice only after the owner asked for it.
     */
    /**
     * A [PageFileSource] stand-in that behaves like the real channel: the slice for a request is
     * handed to the sink before the request returns, and the request that follows the last one is
     * answered with the page's own end marker.
     */
    private open class FakeSource(
        private val body: ByteArray,
        private val chunk: Int = 64 * 1024,
    ) : PageFileSource {
        private var sink: PageFileSink? = null
        private var live = true

        override fun start(id: Long, url: String, size: Long, sink: PageFileSink): Boolean {
            this.sink = sink
            return true
        }

        override fun requestNext(id: Long, written: Long): Boolean {
            val target = sink ?: return false
            if (written >= body.size) { live = false; return false }
            val end = minOf(body.size, written.toInt() + chunk)
            target.write(body.copyOfRange(written.toInt(), end))
            return true
        }

        override fun isTransferring(id: Long): Boolean = live
        override fun cancel() { live = false }
    }

    /**
     * Sends one slice and then waits: the pump is genuinely in flight, instead of racing a
     * synchronous fake that may finish the whole file before the test can cancel it.
     */
    private class WaitingSource(private val body: ByteArray) : PageFileSource {
        private var sink: PageFileSink? = null
        private var started = false
        private var live = true
        override fun start(id: Long, url: String, size: Long, sink: PageFileSink): Boolean {
            this.sink = sink
            return true
        }
        override fun requestNext(id: Long, written: Long): Boolean {
            if (started) return true
            started = true
            sink?.write(body)
            return true
        }
        override fun isTransferring(id: Long): Boolean = live
        override fun cancel() { live = false }
    }

    private fun tempDirectory(context: Context, id: Long) =
        File(context.noBackupFilesDir, "browser-downloads/$id")

    @Test fun aPageFileIsRecordedAndPublishedWithoutAnyAddress() = runBlocking {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        val body = ByteArray(150_000) { (it % 251).toByte() }
        val source = FakeSource(body)
        try {
            val outcome = handler.enqueueOrGetExisting(
                url = "page-file://placeholder", userAgent = null, contentDisposition = null,
                mimeType = "application/pdf", pageFile = offer(body.size.toLong()),
            )
            val id = (outcome as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(handler.startPageFile(id, offer(body.size.toLong()), source))
            // The pump writes on its own coroutine; the temporary file is the observable proof.
            withTimeout(10_000) {
                handler.downloads.first { list ->
                    list.any { it.id == id && (it.status == DownloadStatus.COMPLETED || it.status == DownloadStatus.FAILED) }
                }
            }
            val item = handler.downloads.value.single { it.id == id }
            assertEquals(DownloadStatus.COMPLETED, item.status)
            assertEquals(body.size.toLong(), item.totalBytes)
            handler.failPageFile(id, "stale")
            assertEquals(DownloadStatus.COMPLETED, handler.downloads.value.single { it.id == id }.status)
            // A page file is never offered a pause or a resume it cannot honour.
            assertFalse(item.canPause)
            assertFalse(item.canResume)
            assertFalse(tempDirectory(context, id).exists())
        } finally {
            handler.closeAndAwait()
        }
    }

    @Test fun failedCompletionCommitKeepsPublishedRecordAndReleasesParts() = runBlocking {
        val context = FailFirstDownloadCommit(connectedContext())
        val handler = DownloadHandler(context)
        try {
            val file = offer(100)
            val outcome = handler.enqueueOrGetExisting("page-file://commit", null, null, null, pageFile = file)
            val id = (outcome as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(handler.startPageFile(id, file, FakeSource(ByteArray(100))))
            withTimeout(10_000) {
                handler.downloads.first { rows -> rows.any { it.id == id && it.status == DownloadStatus.COMPLETED } }
            }
            assertTrue(context.attempted.get())
            val restored = DownloadMetadataStore(context.prefs).load()
            assertEquals(DownloadStatus.COMPLETED, restored.entries.single { it.id == id }.status)
            assertFalse(restored.entries.single { it.id == id }.destinationUri.isNullOrEmpty())
            assertFalse(tempDirectory(context, id).exists())
        } finally {
            handler.closeAndAwait()
        }
    }

    @Test fun aShortPageFileIsFailedAndItsPartialFileRemoved() = runBlocking {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        // The page promises more than it hands over: the pump reports short, and nothing is published.
        val source = FakeSource(ByteArray(1_000))
        try {
            val outcome = handler.enqueueOrGetExisting(
                url = "page-file://placeholder-2", userAgent = null, contentDisposition = null,
                mimeType = null, pageFile = offer(9_000, "short.bin").copy(url = "blob:https://example.com/short"),
            )
            val id = (outcome as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(handler.startPageFile(id, offer(9_000).copy(url = "blob:https://example.com/short"), source))
            withTimeout(10_000) {
                handler.downloads.first { list -> list.any { it.id == id && it.status == DownloadStatus.FAILED } }
            }
            assertFalse(tempDirectory(context, id).exists())
        } finally {
            handler.closeAndAwait()
        }
    }

    @Test fun aFailedPublishMarksTheTaskFailedAndRemovesItsParts() = runBlocking {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        try {
            // A destination the system will not create. The write must fail at publish time, not at
            // creation time, so the tree carries a persisted write grant and looks writable to the
            // settings layer while no provider answers for it. This is deliberately not a trick with
            // the part file: a directory reports a size on Linux and macOS but zero on Windows, so
            // the previous version of this test passed on two hosts and failed on the third.
            val tree = "content://com.example.missing/tree/nothing".toUri()
            // Use the settings UI's atomic grant-and-selection path so startup cleanup cannot
            // release the grant between taking it and recording the selected directory.
            val settings = handler.setDefaultDirectory(tree)
            assertEquals(DownloadDestinationMode.CUSTOM_DIRECTORY, settings.destinationMode)
            val outcome = handler.enqueueOrGetExisting(
                url = "page-file://publish", userAgent = null, contentDisposition = null, mimeType = null,
                pageFile = offer(64, "publish.bin").copy(url = "blob:https://example.com/publish"),
            )
            val id = (outcome as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(handler.startPageFile(id, offer(64), FakeSource(ByteArray(64))))
            val completed = withTimeout(5_000) {
                handler.downloads.first { list -> list.any { it.id == id &&
                    (it.status == DownloadStatus.FAILED || it.status == DownloadStatus.COMPLETED) } }
            }.single { it.id == id }
            assertEquals(DownloadStatus.FAILED, completed.status)
            assertFalse(tempDirectory(context, id).exists())
        } finally { handler.closeAndAwait() }
    }

    @Test fun aPageFileIsNeverResumedAndItsPlaceholderIsNeverFetched() {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        try {
            val outcome = handler.enqueueOrGetExisting(
                url = "page-file://placeholder-3", userAgent = null, contentDisposition = null, mimeType = null,
                pageFile = offer(10, "x.bin").copy(url = "blob:https://example.com/x"),
            )
            val id = (outcome as DownloadHandler.EnqueueOutcome.Started).id
            // Nothing may fetch the placeholder, and the record offers no second attempt.
            assertNull(handler.retry(id))
            handler.pause(id)
            assertNotEquals(DownloadStatus.PAUSED, handler.downloads.value.single { it.id == id }.status)
            handler.cancel(id)
            assertTrue(handler.downloads.value.none { it.id == id })
        } finally {
            handler.closeAndAwait()
        }
    }

    @Test fun cancellingAPageFileStopsTheTransfer() = runBlocking {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        val source = WaitingSource(ByteArray(64 * 1024))
        try {
            val outcome = handler.enqueueOrGetExisting(
                url = "page-file://placeholder-4", userAgent = null, contentDisposition = null, mimeType = null,
                pageFile = offer(4L * 1024 * 1024, "big.bin").copy(url = "blob:https://example.com/big"),
            )
            val id = (outcome as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(handler.startPageFile(id, offer(4L * 1024 * 1024), source))
            delay(120)
            handler.cancel(id)
            withTimeout(5_000) { while (tempDirectory(context, id).exists()) delay(20) }
            assertTrue(handler.downloads.value.none { it.id == id })
        } finally {
            handler.closeAndAwait()
        }
    }

    @Test fun aNavigationEndsAnInFlightPageFile() = runBlocking {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        val body = ByteArray(2 * 1024 * 1024)
        // A source that never hands over anything: the writer would poll forever if the navigation
        // did not end the transfer.
        val source = object : PageFileSource {
            var live = true
            var sink: PageFileSink? = null
            override fun start(id: Long, url: String, size: Long, sink: PageFileSink): Boolean {
                this.sink = sink
                return true
            }
            override fun requestNext(id: Long, written: Long): Boolean = live
            override fun isTransferring(id: Long): Boolean = live
            override fun cancel() { live = false }
        }
        try {
            val outcome = handler.enqueueOrGetExisting(
                url = "page-file://navigate", userAgent = null, contentDisposition = null, mimeType = null,
                pageFile = offer(body.size.toLong(), "nav.bin").copy(url = "blob:https://example.com/nav"),
            )
            val id = (outcome as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(handler.startPageFile(id, offer(body.size.toLong()), source))
            delay(100)
            // What onDocumentChanged() does at the channel level: stop the source. The handler then
            // has to notice on its own poll and fail the task.
            source.cancel()
            withTimeout(10_000) {
                handler.downloads.first { list -> list.any { it.id == id && it.status == DownloadStatus.FAILED } }
            }
            assertFalse(tempDirectory(context, id).exists())
        } finally { handler.closeAndAwait() }
    }

    @Test fun aRefusedFirstSliceFailsTheTaskAndBindsNothing() = runBlocking {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        // start() succeeds, so the transfer looks alive, but the source then refuses the first
        // request — the shape of a channel that closed between the two calls.
        val source = object : PageFileSource {
            override fun start(id: Long, url: String, size: Long, sink: PageFileSink): Boolean = true
            override fun requestNext(id: Long, written: Long): Boolean = false
            override fun isTransferring(id: Long): Boolean = true
            override fun cancel() = Unit
        }
        try {
            val outcome = handler.enqueueOrGetExisting(
                url = "page-file://refused", userAgent = null, contentDisposition = null, mimeType = null,
                pageFile = offer(1_024, "refused.bin").copy(url = "blob:https://example.com/refused"),
            )
            val id = (outcome as DownloadHandler.EnqueueOutcome.Started).id
            // False: the caller must not treat a task that has already failed as started.
            assertFalse(handler.startPageFile(id, offer(1_024), source))
            val item = handler.downloads.value.single { it.id == id }
            assertEquals(DownloadStatus.FAILED, item.status)
            assertFalse(tempDirectory(context, id).exists())
        } finally { handler.closeAndAwait() }
    }

    @Test fun aFailedWriteStopsThePageSource() = runBlocking {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        val body = ByteArray(64_000)
        val source = object : PageFileSource {
            var cancelled = false
            override fun start(id: Long, url: String, size: Long, sink: PageFileSink): Boolean = true
            override fun requestNext(id: Long, written: Long): Boolean = true
            override fun isTransferring(id: Long): Boolean = true
            override fun cancel() { cancelled = true }
        }
        try {
            val outcome = handler.enqueueOrGetExisting(
                url = "page-file://stops", userAgent = null, contentDisposition = null, mimeType = null,
                pageFile = offer(body.size.toLong(), "stops.bin").copy(url = "blob:https://example.com/stops"),
            )
            val id = (outcome as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(handler.startPageFile(id, offer(body.size.toLong()), source))
            // A write failure ends the task; the source must be told, or the page keeps a transfer
            // open and refuses its next blob download.
            handler.failPageFile(id, "write")
            assertTrue("the page transfer has to be stopped", source.cancelled)
        } finally { handler.closeAndAwait() }
    }

    @Test fun aRestartedHandlerDoesNotKeepAPageFilesPartialBytes() = runBlocking {
        val context = connectedContext()
        val first = DownloadHandler(context)
        val outcome = first.enqueueOrGetExisting(
            url = "page-file://orphan", userAgent = null, contentDisposition = null, mimeType = null,
            pageFile = offer(4_096, "orphan.bin").copy(url = "blob:https://example.com/orphan"),
        ) as DownloadHandler.EnqueueOutcome.Started
        val directory = tempDirectory(context, outcome.id)
        directory.mkdirs()
        File(directory, "part-0").writeBytes(ByteArray(16))
        first.closeAndAwait()
        // A page file can never be resumed, so a restart must not keep its partial data. Startup
        // cleanup runs on its own coroutine, so the assertion waits for it rather than racing it.
        val second = DownloadHandler(context)
        try {
            // Give the new handler's startup cleanup a chance to run before closing it; closing
            // immediately would cancel the cleanup job and make this assertion a race.
            withTimeout(10_000) { while (directory.exists()) delay(20) }
        } finally {
            second.closeAndAwait()
        }
        assertFalse("partial bytes of a page file must not survive a restart", directory.exists())
    }

    @Test fun aSourceIsNotLeftBoundAfterAnImmediateFailure() = runBlocking {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        // start() accepts and then the first slice is refused: the task fails inside startPageFile,
        // which must not leave a source behind for a later cancel or delete to reach.
        val source = object : PageFileSource {
            override fun start(id: Long, url: String, size: Long, sink: PageFileSink): Boolean = true
            override fun requestNext(id: Long, written: Long): Boolean = false
            override fun isTransferring(id: Long): Boolean = true
            override fun cancel() = Unit
        }
        try {
            val outcome = handler.enqueueOrGetExisting(
                url = "page-file://bind", userAgent = null, contentDisposition = null, mimeType = null,
                pageFile = offer(100, "bind.bin").copy(url = "blob:https://example.com/bind"),
            )
            val id = (outcome as DownloadHandler.EnqueueOutcome.Started).id
            assertFalse(handler.startPageFile(id, offer(100), source))
            assertEquals(DownloadStatus.FAILED, handler.downloads.value.single { it.id == id }.status)
        } finally { handler.closeAndAwait() }
    }

    @Test fun aWriteFailureThroughThePumpStillStopsTheSource() = runBlocking {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        val source = object : PageFileSource {
            var cancelled = false
            override fun start(id: Long, url: String, size: Long, sink: PageFileSink): Boolean = true
            override fun requestNext(id: Long, written: Long): Boolean = true
            override fun isTransferring(id: Long): Boolean = true
            override fun cancel() { cancelled = true }
        }
        try {
            val outcome = handler.enqueueOrGetExisting(
                url = "page-file://pump-fail", userAgent = null, contentDisposition = null, mimeType = null,
                pageFile = offer(4_096, "pump-fail.bin").copy(url = "blob:https://example.com/pump-fail"),
            )
            val id = (outcome as DownloadHandler.EnqueueOutcome.Started).id
            // A file where the task directory belongs makes the actual writer fail.
            tempDirectory(context, id).apply { parentFile!!.mkdirs(); writeText("occupied") }
            assertTrue(handler.startPageFile(id, offer(4_096), source))
            withTimeout(5_000) {
                handler.downloads.first { list -> list.any { it.id == id && it.status == DownloadStatus.FAILED } }
            }
            assertTrue("a failed transfer has to stop the page source", source.cancelled)
        } finally { handler.closeAndAwait() }
    }

    @Test fun aRestoredPageFileRecordOffersNoResume() {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        try {
            handler.enqueueOrGetExisting(
                url = "page-file://restored", userAgent = null, contentDisposition = null, mimeType = null,
                pageFile = offer(4_096, "restored.bin").copy(url = "blob:https://example.com/restored"),
            )
        } finally {
            handler.closeAndAwait()
        }
        // A second handler sees the same persisted records, which is what a process restart does.
        val restarted = DownloadHandler(context)
        try {
            val item = restarted.downloads.value.first { it.filename == "restored.bin" }
            assertFalse(item.canResume)
            assertFalse(item.canPause)
            assertNull(restarted.retry(item.id))
        } finally {
            restarted.closeAndAwait()
        }
    }
    /**
     * The publish half must not run for a transfer that has been superseded.
     *
     * Pausing and retrying a task replaces its coroutine but keeps its id and its temporary
     * directory. A transfer that was already finishing then published its stale parts under the
     * retry's record, marked it COMPLETED, and deleted the directory the retry was writing into.
     */
    @Test fun aSupersededTransferDoesNotPublish() = runBlocking {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        val source = object : PageFileSource {
            var live = true
            override fun start(id: Long, url: String, size: Long, sink: PageFileSink): Boolean = true
            override fun requestNext(id: Long, written: Long): Boolean = live
            override fun isTransferring(id: Long): Boolean = live
            override fun cancel() { live = false }
        }
        try {
            val outcome = handler.enqueueOrGetExisting(
                url = "page-file://superseded", userAgent = null, contentDisposition = null, mimeType = null,
                pageFile = offer(2_000, "superseded.bin").copy(url = "blob:https://example.com/superseded"),
            )
            val id = (outcome as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(handler.startPageFile(id, offer(2_000), source))
            // A part that satisfies the declared size, so nothing but the ownership check can
            // decide the outcome: without that check these bytes would be published and the task
            // marked COMPLETED.
            val part = File.createTempFile("superseded", ".bin", context.cacheDir)
            part.writeBytes(ByteArray(2_000))
            // The job the pump reports with is the one it actually ran as; this is a different
            // one, which is what a retry leaves behind.
            val supersededJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
                .launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { }
            withTimeout(2_000) { handler.finishPageFileLocked(id, null, listOf(part), publishing = supersededJob) }
            part.delete()
            supersededJob.cancel()
            val item = handler.downloads.value.single { it.id == id }
            assertNotEquals("a superseded transfer must not publish", DownloadStatus.COMPLETED, item.status)
        } finally { handler.closeAndAwait() }
    }

    @Test fun aZeroBytePageFileThatFailsOrCancelsIsNotMarkedCompleted() = runBlocking {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        val source = object : PageFileSource {
            var live = true
            override fun start(id: Long, url: String, size: Long, sink: PageFileSink): Boolean = true
            override fun requestNext(id: Long, written: Long): Boolean = live
            override fun isTransferring(id: Long): Boolean = live
            override fun failureReason(id: Long): String? = if (live) null else "read"
            override fun cancel() { live = false }
        }
        try {
            val outcome = handler.enqueueOrGetExisting(
                url = "page-file://zero-fail", userAgent = null, contentDisposition = null, mimeType = null,
                pageFile = offer(0L, "zero-fail.bin").copy(url = "blob:https://example.com/zero-fail"),
            )
            val id = (outcome as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(handler.startPageFile(id, offer(0L), source))
            delay(50)
            handler.onPageFileFailed(id, "read")
            source.cancel()
            withTimeout(10_000) {
                handler.downloads.first { list ->
                    list.any { it.id == id && (it.status == DownloadStatus.FAILED || it.status == DownloadStatus.COMPLETED) }
                }
            }
            val item = handler.downloads.value.single { it.id == id }
            assertEquals("a failed 0-byte page file must not publish as COMPLETED", DownloadStatus.FAILED, item.status)
            assertFalse(tempDirectory(context, id).exists())
        } finally { handler.closeAndAwait() }
    }

    @Test fun failedPageFileCommitHandlesNonIoCauseRetryFailureAndSingleNotification() = runBlocking {
        // Non-IO recoverable storage exception (SQLException) -> overlays once, cleans temp, notifies once.
        val base1 = connectedContext()
        val nm1 = base1.getSystemService(android.app.NotificationManager::class.java)
        nm1.cancelAll()
        val notif1 = org.robolectric.Shadows.shadowOf(nm1)
        notif1.setNotificationsEnabled(true)
        val ctx1 = FailFirstDownloadCommit(base1, commitFailure = { throw android.database.SQLException("storage locked") })
        val h1 = DownloadHandler(ctx1)
        try {
            val file = offer(128, "non-io.bin").copy(url = "blob:https://example.com/non-io")
            val id = (h1.enqueueOrGetExisting("page-file://non-io", null, null, null, pageFile = file) as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(h1.startPageFile(id, file, FakeSource(ByteArray(128))))
            withTimeout(10_000) { h1.downloads.first { rows -> rows.any { it.id == id && it.status == DownloadStatus.COMPLETED } } }
            withTimeout(5_000) { while (notif1.activeNotifications.none { it.id == id.hashCode() }) delay(10) }
            assertEquals(1, ctx1.overlayAttempts.get())
            assertEquals(DownloadStatus.COMPLETED, DownloadMetadataStore(ctx1.prefs).load().entries.single { it.id == id }.status)
            assertFalse(tempDirectory(base1, id).exists())
            assertEquals(1, notif1.activeNotifications.count { it.id == id.hashCode() })
        } finally { h1.closeAndAwait() }

        // Programming error (IllegalStateException) -> must NOT trigger overlay retry.
        val baseProg = connectedContext()
        baseProg.getSharedPreferences(DownloadMetadataStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        val ctxProg = FailFirstDownloadCommit(baseProg, commitFailure = { throw IllegalStateException("programming bug") })
        val hProg = DownloadHandler(ctxProg)
        try {
            val file = offer(128, "prog-err.bin").copy(url = "blob:https://example.com/prog-err")
            val id = (hProg.enqueueOrGetExisting("page-file://prog-err", null, null, null, pageFile = file) as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(hProg.startPageFile(id, file, FakeSource(ByteArray(128))))
            withTimeout(10_000) { hProg.downloads.first { rows -> rows.any { it.id == id && it.status == DownloadStatus.COMPLETED } } }
            assertEquals("programming error must not trigger overlay retry", 0, ctxProg.overlayAttempts.get())
        } finally { hProg.closeAndAwait() }

        // Retry overlay also fails -> still cleans temp dir, publishes COMPLETED, and notifies once.
        val base2 = connectedContext()
        base2.getSharedPreferences(DownloadMetadataStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        val nm2 = base2.getSystemService(android.app.NotificationManager::class.java)
        nm2.cancelAll()
        val notif2 = org.robolectric.Shadows.shadowOf(nm2)
        notif2.setNotificationsEnabled(true)
        val ctx2 = FailFirstDownloadCommit(base2, failOverlayApply = true)
        val h2 = DownloadHandler(ctx2)
        try {
            val file = offer(128, "retry-fail.bin").copy(url = "blob:https://example.com/retry-fail")
            val id = (h2.enqueueOrGetExisting("page-file://retry-fail", null, null, null, pageFile = file) as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(h2.startPageFile(id, file, FakeSource(ByteArray(128))))
            withTimeout(10_000) { h2.downloads.first { rows -> rows.any { it.id == id && it.status == DownloadStatus.COMPLETED } } }
            withTimeout(5_000) { while (notif2.activeNotifications.none { it.id == id.hashCode() }) delay(10) }
            assertEquals(1, ctx2.overlayAttempts.get())
            assertFalse(tempDirectory(base2, id).exists())
            assertEquals(1, notif2.activeNotifications.count { it.id == id.hashCode() })
        } finally { h2.closeAndAwait() }
    }

    @Test fun cancellingPageFileDuringLargeSaveInterruptsCopyAndCleansUp() = runBlocking {
        val context = connectedContext()
        val collection = android.provider.MediaStore.Downloads.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val itemUri = Uri.withAppendedPath(collection, "777")
        val enteredCopy = java.util.concurrent.CountDownLatch(1)
        val deletedPublished = java.util.concurrent.atomic.AtomicBoolean(false)
        val writeCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val provider = object : android.content.ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "application/octet-stream"
            override fun insert(uri: Uri, values: android.content.ContentValues?): Uri = itemUri
            override fun update(uri: Uri, values: android.content.ContentValues?, selection: String?, args: Array<out String>?) = 1
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int {
                if (uri == itemUri) deletedPublished.set(true)
                return 1
            }
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?) = null
        }
        provider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = android.provider.MediaStore.AUTHORITY })
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(android.provider.MediaStore.AUTHORITY, provider)
        org.robolectric.Shadows.shadowOf(context.contentResolver).registerOutputStreamSupplier(itemUri) {
            object : java.io.OutputStream() {
                override fun write(b: Int) = Unit
                override fun write(b: ByteArray, off: Int, len: Int) {
                    writeCalls.incrementAndGet()
                    enteredCopy.countDown()
                    Thread.sleep(20)
                }
            }
        }
        val handler = DownloadHandler(context)
        try {
            // 2 MiB file -> 32 chunks of 64 KiB; cancelling after the first chunk must abort quickly without copying all chunks.
            val payload = ByteArray(2 * 1024 * 1024) { 7 }
            val file = offer(payload.size.toLong(), "large.bin").copy(url = "blob:https://example.com/large")
            val id = (handler.enqueueOrGetExisting("page-file://large-cancel", null, null, null, pageFile = file) as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(handler.startPageFile(id, file, FakeSource(payload, chunk = 512 * 1024)))
            assertTrue("copy must start saving", enteredCopy.await(5, java.util.concurrent.TimeUnit.SECONDS))
            handler.cancel(id)
            withTimeout(5_000) {
                while (tempDirectory(context, id).exists() || !deletedPublished.get()) delay(10)
            }
            assertTrue("record must be removed", handler.downloads.value.none { it.id == id })
            assertTrue("partial published destination must be deleted", deletedPublished.get())
            assertTrue("copy must stop early instead of writing all 32 chunks: ${writeCalls.get()}", writeCalls.get() < 20)
        } finally { handler.closeAndAwait() }
    }

    @org.robolectric.annotation.Implements(android.app.NotificationManager::class)
    class CountingNotificationManager : org.robolectric.shadows.ShadowNotificationManager() {
        companion object {
            val notifyCalls = java.util.concurrent.atomic.AtomicInteger(0)
        }

        @org.robolectric.annotation.Implementation
        override fun notify(tag: String?, id: Int, notification: android.app.Notification) {
            notifyCalls.incrementAndGet()
            super.notify(tag, id, notification)
        }
    }

    @Config(shadows = [CountingNotificationManager::class])
    @Test fun failedPageFileCommitPostsCompletionNotificationExactlyOnceAndRespectsDisabledNotifications() = runBlocking {
        // 1) Notifications enabled: exact notify() call count == 1 even when initial commit fails and overlays.
        CountingNotificationManager.notifyCalls.set(0)
        val base1 = connectedContext()
        base1.getSharedPreferences(DownloadMetadataStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        val nm1 = base1.getSystemService(android.app.NotificationManager::class.java)
        nm1.cancelAll()
        org.robolectric.Shadows.shadowOf(nm1).setNotificationsEnabled(true)
        val ctx1 = FailFirstDownloadCommit(base1, commitFailure = { throw android.database.SQLException("storage locked") })
        val h1 = DownloadHandler(ctx1)
        try {
            val file = offer(128, "notify-once.bin").copy(url = "blob:https://example.com/notify-once")
            val id = (h1.enqueueOrGetExisting("page-file://notify-once", null, null, null, pageFile = file) as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(h1.startPageFile(id, file, FakeSource(ByteArray(128))))
            withTimeout(10_000) { h1.downloads.first { rows -> rows.any { it.id == id && it.status == DownloadStatus.COMPLETED } } }
            withTimeout(5_000) { while (CountingNotificationManager.notifyCalls.get() < 1) delay(10) }
            delay(150)
            assertEquals("Completion notification must be posted exactly once", 1, CountingNotificationManager.notifyCalls.get())
        } finally { h1.closeAndAwait() }

        // 2) Notifications disabled: completes and cleans up with 0 notify() calls.
        CountingNotificationManager.notifyCalls.set(0)
        val base2 = connectedContext()
        base2.getSharedPreferences(DownloadMetadataStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        val nm2 = base2.getSystemService(android.app.NotificationManager::class.java)
        nm2.cancelAll()
        org.robolectric.Shadows.shadowOf(nm2).setNotificationsEnabled(false)
        val ctx2 = FailFirstDownloadCommit(base2, commitFailure = { throw android.database.SQLException("storage locked") })
        val h2 = DownloadHandler(ctx2)
        try {
            val file = offer(128, "notify-off.bin").copy(url = "blob:https://example.com/notify-off")
            val id = (h2.enqueueOrGetExisting("page-file://notify-off", null, null, null, pageFile = file) as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(h2.startPageFile(id, file, FakeSource(ByteArray(128))))
            withTimeout(10_000) { h2.downloads.first { rows -> rows.any { it.id == id && it.status == DownloadStatus.COMPLETED } } }
            delay(150)
            assertEquals("Disabled notifications must not post any notification", 0, CountingNotificationManager.notifyCalls.get())
            assertFalse(tempDirectory(base2, id).exists())
        } finally { h2.closeAndAwait() }
    }
}
