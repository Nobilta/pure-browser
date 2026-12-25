package com.purebrowser.download

import android.app.Application
import android.content.Context
import android.net.Uri
import com.purebrowser.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DownloadLifecycleRegressionTest {
    @Test fun slowDirectoryQueryDoesNotBlockTaskControlOrCommitACancelledSelection() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val controlled = CountDownLatch(1)
        val tree = slowDirectory(context, entered, release)
        val handler = DownloadHandler(context)
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val selection = handler.directorySelection()
        val pending = launch(Dispatchers.IO) { selection.select(tree) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val control = executor.submit {
                handler.cancel(-999)
                selection.close()
                pending.cancel()
                controlled.countDown()
            }
            assertTrue("Task control must not wait for DocumentProvider.query", controlled.await(2, TimeUnit.SECONDS))
            control.get()
            release.countDown()
            pending.join()
            assertNull(selection.destination)
            assertTrue(context.contentResolver.persistedUriPermissions.isEmpty())
        } finally {
            release.countDown()
            pending.cancel()
            pending.join()
            executor.shutdownNow()
            handler.closeAndAwait()
        }
    }

    @Test fun aCancelledDefaultFolderCannotOverrideTheNewerSystemChoice() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val tree = slowDirectory(context, entered, release)
        val handler = DownloadHandler(context)
        val pending = launch(Dispatchers.IO) { handler.setDefaultDirectory(tree) }
        try {
            assertTrue("The earlier folder lookup should still be running", entered.await(5, TimeUnit.SECONDS))
            pending.cancel()
            assertEquals(DownloadDestinationMode.SYSTEM_DOWNLOADS, handler.setDefaultDirectory(null).destinationMode)
            release.countDown()
            pending.join()
            val settings = DownloadSettingsRepository(context).load()
            assertEquals(DownloadDestinationMode.SYSTEM_DOWNLOADS, settings.destinationMode)
            assertNull(settings.customTreeUri)
            assertTrue(context.contentResolver.persistedUriPermissions.isEmpty())
        } finally {
            release.countDown()
            pending.cancel()
            pending.join()
            handler.closeAndAwait()
        }
    }

    private fun slowDirectory(context: Context, entered: CountDownLatch, release: CountDownLatch): Uri {
        val provider = object : android.content.ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): android.database.Cursor {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                return android.database.MatrixCursor(arrayOf("_display_name")).apply { addRow(arrayOf("Slow folder")) }
            }
            override fun getType(uri: Uri) = null
            override fun insert(uri: Uri, values: android.content.ContentValues?) = null
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
            override fun update(uri: Uri, values: android.content.ContentValues?, selection: String?, args: Array<out String>?) = 0
        }
        provider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "slow.directory" })
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("slow.directory", provider)
        return Uri.parse("content://slow.directory/tree/opaque-id")
    }

    @Test fun anEndedPrivateShareDoesNotCreateFilesOrStartARequest() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        assertFalse(ImageSharing.share(context, "https://files.test/image", "test", null, "private=secret", "Share",
            privateSession = true, sessionActive = { false }, engine = HttpDownloadEngine()))
        assertFalse(File(context.cacheDir, "web-capture/private").exists())
    }

    @Test fun aRefusedServiceDoesNotRetainALazyJobOrMutex() {
        val context = object : android.content.ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun startForegroundService(service: android.content.Intent): android.content.ComponentName? {
                throw IllegalStateException("Foreground start refused")
            }
        }
        val handler = DownloadHandler(context)
        try {
            val id = (handler.enqueueOrGetExisting("https://files.test/a", null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
            assertEquals(DownloadStatus.PAUSED, handler.downloads.value.single { it.id == id }.status)
            assertTrue(registry(handler, "jobs").isEmpty())
            assertTrue(registry(handler, "transferLocks").isEmpty())
        } finally { handler.closeAndAwait() }
    }

    @Test fun batchPauseAndRetryEachApplyOneEditAndPreserveAllRows() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences(DownloadMetadataStore.PREFS_NAME, Context.MODE_PRIVATE)
        val handler = DownloadHandler(context)
        try {
            val ids = (1..3).map {
                (handler.enqueueOrGetExisting("https://files.test/$it", null, null, null)
                    as DownloadHandler.EnqueueOutcome.Started).id
            }
            val writes = java.util.concurrent.atomic.AtomicInteger()
            val counting = object : android.content.SharedPreferences by prefs {
                override fun edit(): android.content.SharedPreferences.Editor {
                    writes.incrementAndGet()
                    return prefs.edit()
                }
            }
            DownloadHandler::class.java.getDeclaredField("metadataStore").apply { isAccessible = true }
                .set(handler, DownloadMetadataStore(counting))
            handler.pause(ids)
            assertEquals(1, writes.get())
            assertEquals(ids.toSet(), handler.downloads.value.filter { it.status == DownloadStatus.PAUSED }.map { it.id }.toSet())
            assertTrue(handler.activeTransfers.value.isEmpty())
            assertTrue(handler.retry(ids))
            assertEquals(2, writes.get())
            assertEquals(ids.toSet(), handler.activeTransfers.value.map { it.id }.toSet())
        } finally { handler.closeAndAwait() }
    }

    @Test fun progressReusesUnchangedRowsAndDoesNotMutateThePreviousSnapshot() {
        val context = RuntimeEnvironment.getApplication()
        val handler = DownloadHandler(context)
        try {
            fun accept(index: Int): Long {
                val offer = PageFileOffer("blob:https://example.com/$index", "https://example.com/page",
                    "application/pdf", 100L, "file-$index.bin")
                return (handler.enqueueOrGetExisting("page-file://$index", null, null, null,
                    pageFile = offer) as DownloadHandler.EnqueueOutcome.Started).id
            }
            val finished = accept(1)
            handler.failPageFile(finished, "unavailable")
            val active = accept(2)
            val previous = handler.downloads.value
            handler.onPageFileProgress(active, 25)
            handler.javaClass.getDeclaredMethod("updateProgressRows").apply { isAccessible = true }.invoke(handler)
            val latest = handler.downloads.value
            assertSame(previous.single { it.id == finished }, latest.single { it.id == finished })
            assertEquals(0, previous.single { it.id == active }.progress)
            assertEquals(25, latest.single { it.id == active }.progress)
            assertEquals(25, handler.activeTransfers.value.single().progress)
        } finally { handler.closeAndAwait() }
    }

    @Test fun finishedRecordsAreNeverTrimmedFromTheList() = runBlocking {
        val context = connectedContext()
        val handler = DownloadHandler(context)
        try {
            // Page files never start a transfer here, so 300 accepted records cost no network.
            val ids = (1..300).map { index ->
                val offer = PageFileOffer("blob:https://example.com/$index", "https://example.com/page",
                    "application/pdf", 1L, "file-$index.bin")
                (handler.enqueueOrGetExisting("page-file://$index", null, null, null,
                    pageFile = offer) as DownloadHandler.EnqueueOutcome.Started).id
            }
            ids.forEach { handler.failPageFile(it, "unavailable") }
            // An accepted download leaves the list only when the user removes it; the old trim
            // dropped the oldest finished rows once 256 of them existed.
            assertEquals(300, handler.downloads.value.size)
            val raw = requireNotNull(context.getSharedPreferences(DownloadMetadataStore.PREFS_NAME,
                Context.MODE_PRIVATE).getString("entries", null))
            assertEquals(300, org.json.JSONArray(raw).length())
        } finally { handler.closeAndAwait() }
    }

    @Test fun anExitPathSnapshotIsOnDiskWhenTheCallReturns() {
        val context = RuntimeEnvironment.getApplication()
        val handler = DownloadHandler(context)
        try {
            // A page file never starts a transfer here, so the record is still QUEUED when the
            // handler saves on its way out; only that last snapshot can show it paused.
            val offer = PageFileOffer("blob:https://example.com/exit", "https://example.com/page",
                "application/pdf", 1L, "exit.bin")
            val id = (handler.enqueueOrGetExisting("page-file://exit", null, null, null,
                pageFile = offer) as DownloadHandler.EnqueueOutcome.Started).id
            handler.close()
            val saved = org.json.JSONArray(context.getSharedPreferences(DownloadMetadataStore.PREFS_NAME,
                Context.MODE_PRIVATE).getString("entries", "[]"))
            assertEquals(id, saved.getJSONObject(0).getLong("id"))
            assertEquals("PAUSED", saved.getJSONObject(0).getString("status"))
        } finally { handler.closeAndAwait() }
    }

    @Test fun cancellingAReplacementWaitsForTheOriginalWriterBeforeDeletingItsDirectory() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
        shadowOf(connectivity).setActiveNetworkInfo(org.robolectric.shadows.ShadowNetworkInfo.newInstance(
            android.net.NetworkInfo.DetailedState.CONNECTED, android.net.ConnectivityManager.TYPE_WIFI, 0, true, true))
        shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork,
            org.robolectric.shadows.ShadowNetworkCapabilities.newInstance().also {
                shadowOf(it).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            })
        val reading = CountDownLatch(1)
        val finishRead = CountDownLatch(1)
        val response = DownloadResponse(object : ByteArrayInputStream(ByteArray(32)) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                reading.countDown()
                check(finishRead.await(5, TimeUnit.SECONDS))
                return super.read(buffer, offset, length)
            }
            // A kernel/provider read can still be unwinding after close/cancellation returns.
            override fun close() = Unit
        }, 32)
        val handler = DownloadHandler(context)
        try {
            val id = (handler.enqueueOrGetExisting("https://files.test/a", null, null, null,
                response = response) as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            val writerLock = registry(handler, "transferLocks")[id]
            val directory = File(context.noBackupFilesDir, "browser-downloads/$id")
            handler.pause(id)
            assertEquals(id, handler.retry(id))
            handler.cancel(id)
            withTimeout(5_000) { while (registry(handler, "jobs").containsKey(id)) delay(10) }
            delay(100)
            assertSame(writerLock, registry(handler, "transferLocks")[id])
            assertTrue(directory.exists())
            finishRead.countDown()
            withTimeout(5_000) {
                while (directory.exists() || registry(handler, "transferLocks").containsKey(id)) delay(10)
            }
        } finally { finishRead.countDown(); handler.closeAndAwait() }
    }

    @Test fun pendingDirectoriesSurviveCleanupAndReleaseOnlyAfterTheirOwnerFinishes() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val handler = DownloadHandler(context)
        try {
            val first = handler.directorySelection()
            val second = handler.directorySelection()
            val tree = Uri.parse("content://provider/tree/pending")
            assertNotNull(first.select(tree))
            assertNotNull(second.select(tree))
            handler.releaseUnusedDirectoryGrants()
            assertTrue(DownloadSettingsRepository.hasWritableGrant(context, tree.toString()))
            first.close()
            handler.releaseUnusedDirectoryGrants()
            assertTrue(DownloadSettingsRepository.hasWritableGrant(context, tree.toString()))
            second.close()
            handler.releaseUnusedDirectoryGrants()
            assertFalse(DownloadSettingsRepository.hasWritableGrant(context, tree.toString()))
            assertNull(second.select(tree))
        } finally { handler.closeAndAwait() }
    }

    @Test fun cancelledDirectorySelectionCannotReplaceTheCurrentGrant() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val handler = DownloadHandler(context)
        try {
            val selection = handler.directorySelection()
            val lock = DownloadHandler::class.java.getDeclaredField("taskLock").apply { isAccessible = true }.get(handler)
            val stale = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
            val queued = CountDownLatch(1)
            val old = synchronized(lock) {
                val job = stale.launch {
                    queued.countDown()
                    selection.select(Uri.parse("content://provider/tree/old"))
                }
                assertTrue(queued.await(5, TimeUnit.SECONDS))
                job.cancel()
                job
            }
            old.join()
            val tree = Uri.parse("content://provider/tree/new")
            assertEquals(tree.toString(), selection.select(tree)?.treeUri)
            handler.releaseUnusedDirectoryGrants()
            assertEquals(tree.toString(), selection.destination?.treeUri)
            assertTrue(DownloadSettingsRepository.hasWritableGrant(context, tree.toString()))
            selection.close()
        } finally { handler.closeAndAwait() }
    }

    @Test fun sourceDisplaySkipsBlankPagesAndRedactsCredentials() {
        assertEquals("ftp://files.test/a", DownloadValidation.displaySource(null, "about:blank", "ftp://user:secret@files.test/a#fragment"))
        assertEquals("https://page.test/path", DownloadValidation.displaySource(null, "https://user:secret@page.test/path", "https://files.test/a"))
    }


    /**
     * A blocked transfer that the user may still pause is paused by the service timeout, never
     * failed for link replacement, and posts no link prompt.
     */
    @Test fun aTimeoutPausesAPausableTransferWithoutALinkPrompt() = runBlocking {
        val context = connectedContext()
        val notifications = shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
        notifications.setNotificationsEnabled(true)
        val reading = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val payload = ByteArray(2048) { 5 }
        val response = DownloadResponse(object : ByteArrayInputStream(payload) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                reading.countDown()
                check(proceed.await(5, TimeUnit.SECONDS)) { "Test did not release the response" }
                return super.read(buffer, offset, length)
            }
            override fun close() { proceed.countDown(); super.close() }
        }, payload.size.toLong())
        val handler = DownloadHandler(context)
        try {
            val id = (handler.enqueueOrGetExisting("https://files.test/pausable.bin", null, null, null,
                response = response) as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            handler.pauseActiveTransfers()
            val paused = handler.downloads.value.single { it.id == id }
            assertEquals(DownloadStatus.PAUSED, paused.status)
            assertTrue(paused.canResume)
            assertTrue(handler.canUpdateLink(id).not()) // A paused task without a checkpoint offers neither.
            delay(200)
            assertFalse("A paused task must not receive a link prompt",
                notifications.activeNotifications.any { it.id == id.hashCode() })
            handler.pause(id)
            assertEquals(DownloadStatus.PAUSED, handler.downloads.value.single { it.id == id }.status)
        } finally {
            proceed.countDown()
            handler.closeAndAwait()
        }
    }

    /** Inside an active private session a timed-out transfer is still pausable, not a dead end. */
    @Test fun aPrivateTimeoutInsideItsSessionPausesInsteadOfPromptingForALink() = runBlocking {
        val context = connectedContext()
        val notifications = shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
        notifications.setNotificationsEnabled(true)
        val reading = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val payload = ByteArray(2048) { 6 }
        val response = DownloadResponse(object : ByteArrayInputStream(payload) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                reading.countDown()
                check(proceed.await(5, TimeUnit.SECONDS)) { "Test did not release the response" }
                return super.read(buffer, offset, length)
            }
            override fun close() { proceed.countDown(); super.close() }
        }, payload.size.toLong())
        val handler = DownloadHandler(context)
        try {
            handler.rotatePrivateScope()
            val id = (handler.enqueueOrGetExisting("https://private.test/pausable.bin", null, null, null,
                isPrivate = true, response = response) as DownloadHandler.EnqueueOutcome.Started).id
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            handler.pauseActiveTransfers()
            val paused = handler.downloads.value.single { it.id == id }
            assertEquals(DownloadStatus.PAUSED, paused.status)
            assertTrue(paused.canResume)
            delay(200)
            assertFalse("An in-session pause must not receive a link prompt",
                notifications.activeNotifications.any { it.id == id.hashCode() })
        } finally {
            proceed.countDown()
            handler.closeAndAwait()
        }
    }

    /** A permanent failure with no partial bytes has nothing to replace, so no link is offered. */
    @Test fun anAuthorizationFailureWithoutACheckpointPostsNoLinkPrompt() = runBlocking {
        val context = connectedContext()
        val notifications = shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
        notifications.setNotificationsEnabled(true)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/denied") { exchange -> exchange.sendResponseHeaders(403, -1); exchange.close() }
            start()
        }
        val handler = DownloadHandler(context)
        try {
            val id = (handler.enqueueOrGetExisting("http://127.0.0.1:${server.address.port}/denied", null, null, null)
                as DownloadHandler.EnqueueOutcome.Started).id
            val failed = withTimeout(5_000) {
                handler.downloads.first { rows -> rows.any { it.id == id && it.status == DownloadStatus.FAILED } }
            }.single { it.id == id }
            assertEquals(DownloadFailure.AUTHORIZATION, failed.failure)
            assertFalse(handler.canUpdateLink(id))
            delay(300)
            assertFalse("No checkpoint means no actionable link prompt",
                notifications.activeNotifications.any { it.id == id.hashCode() })
        } finally { handler.closeAndAwait(); server.stop(0) }
    }

    /** A permanent failure that kept its partial bytes can be repaired through a new link, and says so. */
    @Test fun anAuthorizationFailureWithACheckpointPostsTheLinkPrompt() = runBlocking {
        val context = connectedContext()
        val notifications = shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
        notifications.setNotificationsEnabled(true)
        val denied = java.util.concurrent.atomic.AtomicBoolean(false)
        val total = 2 * 1024 * 1024
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = java.util.concurrent.Executors.newCachedThreadPool { task -> Thread(task).apply { isDaemon = true } }
            createContext("/file") { exchange ->
                if (denied.get()) { exchange.sendResponseHeaders(403, -1); exchange.close(); return@createContext }
                val range = exchange.requestHeaders.getFirst("Range")
                val (first, last) = range?.removePrefix("bytes=")?.split('-')?.map(String::toInt)
                    ?: listOf(0, total - 1)
                exchange.responseHeaders.add("ETag", "\"lifecycle-stable\"")
                if (range != null) exchange.responseHeaders.add("Content-Range", "bytes $first-$last/$total")
                exchange.sendResponseHeaders(if (range == null) 200 else 206, (last - first + 1).toLong())
                runCatching { exchange.responseBody.use { output ->
                    var remaining = last - first + 1
                    val block = ByteArray(16384) { 9 }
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
            withTimeout(10_000) { handler.downloads.first { rows -> rows.any { it.id == id && it.bytesDownloaded > 0 } } }
            handler.pause(id)
            assertEquals(DownloadStatus.PAUSED, handler.downloads.value.single { it.id == id }.status)
            assertTrue(handler.canUpdateLink(id))
            denied.set(true)
            assertEquals(id, handler.retry(id))
            val failed = withTimeout(10_000) {
                handler.downloads.first { rows -> rows.any { it.id == id && it.status == DownloadStatus.FAILED } }
            }.single { it.id == id }
            assertEquals(DownloadFailure.AUTHORIZATION, failed.failure)
            assertTrue(handler.canUpdateLink(id))
            withTimeout(5_000) {
                while (notifications.activeNotifications.none { it.id == id.hashCode() }) delay(20)
            }
            val posted = notifications.activeNotifications.single { it.id == id.hashCode() }
            assertEquals(context.getString(R.string.download_link_attention),
                posted.notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString())
        } finally { handler.closeAndAwait(); server.stop(0)
            (server.executor as java.util.concurrent.ExecutorService).shutdownNow() }
    }

    /** A normal completion keeps posting the completion notice, with no link prompt. */
    @Test fun aNormalCompletionPostsOnlyTheCompletionNotice() = runBlocking {
        val context = connectedContext()
        val notifications = shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
        notifications.setNotificationsEnabled(true)
        val payload = ByteArray(1024) { 3 }
        val handler = DownloadHandler(context)
        try {
            val id = (handler.enqueueOrGetExisting("https://files.test/done.bin", null, null, null,
                response = DownloadResponse(ByteArrayInputStream(payload), payload.size.toLong()))
                as DownloadHandler.EnqueueOutcome.Started).id
            withTimeout(5_000) {
                handler.downloads.first { rows -> rows.any { it.id == id && it.status == DownloadStatus.COMPLETED } }
            }
            withTimeout(5_000) {
                while (notifications.activeNotifications.none { it.id == id.hashCode() }) delay(20)
            }
            val posted = notifications.activeNotifications.single { it.id == id.hashCode() }
            assertEquals(context.getString(R.string.download_complete_notification),
                posted.notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString())
            assertEquals(1, notifications.activeNotifications.size)
        } finally { handler.closeAndAwait() }
    }

    private fun registry(handler: DownloadHandler, name: String): Map<*, *> =
        DownloadHandler::class.java.getDeclaredField(name).apply { isAccessible = true }.get(handler) as Map<*, *>
}
