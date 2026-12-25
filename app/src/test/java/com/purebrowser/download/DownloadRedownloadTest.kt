package com.purebrowser.download

import android.app.Application
import android.content.*
import android.database.Cursor
import android.net.Uri
import android.webkit.CookieManager
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DownloadRedownloadTest {
    private class OldFileProvider(val file: File) : ContentProvider() {
        val deletes = AtomicInteger()
        override fun onCreate() = true
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int {
            deletes.incrementAndGet(); return if (file.delete()) 1 else 0
        }
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
        override fun getType(uri: Uri) = "application/octet-stream"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    }

    @Test fun cancellingACompletedRecordLeavesItsLibraryEntryIntact() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val entry = JSONObject().put("id", -150).put("backend", "LOCAL")
            .put("url", "https://example.com/done.bin").put("filename", "done.bin")
            .put("status", "COMPLETED").put("autoResumeAllowed", true)
        context.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit()
            .putString("entries", JSONArray().put(entry).toString()).commit()
        val handler = DownloadHandler(context)
        try {
            // This is the notification cancel path racing a completion: the record is terminal,
            // and deleting it would also delete the user's finished file.
            handler.cancel(-150)
            assertTrue(handler.downloads.value.any { it.id == -150L && it.status == DownloadStatus.COMPLETED })
        } finally { handler.closeAndAwait() }
    }

    @Test fun aFailedFileDeletionKeepsTheRecordWithoutKeepingAnIdleMutex() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val provider = OldFileProvider(File(context.cacheDir, "missing.bin"))
        ShadowContentResolver.registerProviderInternal("redownload.test", provider)
        val entry = JSONObject().put("id", -124).put("backend", "LOCAL").put("url", "https://files.test/a")
            .put("filename", "missing.bin").put("status", "COMPLETED").put("autoResumeAllowed", true)
            .put("destinationUri", "content://redownload.test/original")
        context.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit()
            .putString("entries", JSONArray().put(entry).toString()).commit()
        val handler = DownloadHandler(context)
        val result = java.util.concurrent.atomic.AtomicReference<DownloadDeleteResult>()
        try {
            handler.delete(-124, true) { result.set(it) }
            withTimeout(5_000) {
                while (result.get() == null) {
                    shadowOf(android.os.Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
            assertEquals(DownloadDeleteResult(0, 1), result.get())
            assertTrue(handler.downloads.value.any { it.id == -124L })
            val locks = DownloadHandler::class.java.getDeclaredField("transferLocks").apply { isAccessible = true }
            assertFalse((locks.get(handler) as Map<*, *>).containsKey(-124L))
        } finally { handler.closeAndAwait() }
    }

    @Test fun deleteRemovesRecordOnlyWhenExternalFileIsConfirmedMissing() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        var behavior = "missing"
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "application/octet-stream"
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = when (behavior) {
                "permission" -> throw SecurityException("no permission")
                "unavailable" -> throw IllegalStateException("temporarily unavailable")
                else -> 0
            }
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?) =
                if (behavior == "missing") android.database.MatrixCursor(projection ?: arrayOf("_id")) else null
        }
        ShadowContentResolver.registerProviderInternal("delete-case.test", provider)
        val entries = JSONArray()
            .put(JSONObject().put("id", -201).put("backend", "LOCAL").put("url", "https://files.test/1")
                .put("filename", "gone.bin").put("status", "COMPLETED").put("autoResumeAllowed", true)
                .put("destinationUri", "content://delete-case.test/1"))
            .put(JSONObject().put("id", -202).put("backend", "LOCAL").put("url", "https://files.test/2")
                .put("filename", "denied.bin").put("status", "COMPLETED").put("autoResumeAllowed", true)
                .put("destinationUri", "content://delete-case.test/2"))
            .put(JSONObject().put("id", -203).put("backend", "LOCAL").put("url", "https://files.test/3")
                .put("filename", "down.bin").put("status", "COMPLETED").put("autoResumeAllowed", true)
                .put("destinationUri", "content://delete-case.test/3"))
        context.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit()
            .putString("entries", entries.toString()).commit()
        val handler = DownloadHandler(context)
        suspend fun runDelete(id: Long): DownloadDeleteResult {
            val ref = java.util.concurrent.atomic.AtomicReference<DownloadDeleteResult>()
            handler.delete(id, true) { ref.set(it) }
            withTimeout(5_000) {
                while (ref.get() == null) {
                    shadowOf(android.os.Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
            return ref.get()
        }
        try {
            behavior = "missing"
            assertEquals(DownloadDeleteResult(1, 0), runDelete(-201))
            assertTrue(handler.downloads.value.none { it.id == -201L })

            behavior = "permission"
            assertEquals(DownloadDeleteResult(0, 1), runDelete(-202))
            assertTrue(handler.downloads.value.any { it.id == -202L })

            behavior = "unavailable"
            assertEquals(DownloadDeleteResult(0, 1), runDelete(-203))
            assertTrue(handler.downloads.value.any { it.id == -203L })
        } finally { handler.closeAndAwait() }
    }

    @Test fun failedNewCopyRetainsOldFileAndUsesCurrentCookie() = exercise(cancelNew = false)
    @Test fun cancelledNewCopyRetainsOldFileAndRepeatedTapsCoalesce() = exercise(cancelNew = true)

    @Test fun restoringRecordsKeepsCompletedFilesAndDismissesTheirNotifications() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val file = File(context.cacheDir, "original.bin").apply { writeText("keep these original bytes") }
        val provider = OldFileProvider(file)
        ShadowContentResolver.registerProviderInternal("redownload.test", provider)
        DownloadMetadataStore(context.getSharedPreferences("downloads", Context.MODE_PRIVATE)).save(listOf(
            DownloadMetadata(-123, DownloadBackend.LOCAL, "https://files.test/original", "", null, null,
                "application/octet-stream", "original.bin", null, 1, DownloadStatus.COMPLETED,
                destinationUri = "content://redownload.test/original"),
        ))
        val handler = DownloadHandler(context)
        val notifications = shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
        notifications.setNotificationsEnabled(true)
        try {
            DownloadNotifications.completed(context, handler.downloads.value.single())
            assertTrue(notifications.activeNotifications.any { it.id == (-123L).hashCode() })
            handler.importRecords(JSONArray())
            withTimeout(5_000) { while (notifications.activeNotifications.isNotEmpty()) delay(20) }
            assertTrue(handler.downloads.value.isEmpty())
            assertEquals("keep these original bytes", file.readText())
            assertEquals(0, provider.deletes.get())
        } finally { handler.closeAndAwait() }
    }

    private fun exercise(cancelNew: Boolean) = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
        shadowOf(connectivity).setActiveNetworkInfo(org.robolectric.shadows.ShadowNetworkInfo.newInstance(
            android.net.NetworkInfo.DetailedState.CONNECTED, android.net.ConnectivityManager.TYPE_WIFI, 0, true, true))
        shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork,
            org.robolectric.shadows.ShadowNetworkCapabilities.newInstance().also {
                shadowOf(it).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            })
        val requested = CountDownLatch(1)
        val release = CountDownLatch(1)
        var cookie: String? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/file") { exchange ->
            cookie = exchange.requestHeaders.getFirst("Cookie")
            requested.countDown()
            release.await(5, TimeUnit.SECONDS)
            runCatching { exchange.sendResponseHeaders(403, -1); exchange.close() }
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}/file"
        val file = File(context.cacheDir, "original.bin").apply { writeText("keep these original bytes") }
        val provider = OldFileProvider(file)
        ShadowContentResolver.registerProviderInternal("redownload.test", provider)
        val entry = JSONObject().put("id", -123).put("backend", "LOCAL").put("url", url)
            .put("filename", "original.bin").put("status", "COMPLETED").put("autoResumeAllowed", true)
            .put("destinationUri", "content://redownload.test/original")
        context.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit().putString("entries", JSONArray().put(entry).toString()).commit()
        CookieManager.getInstance().setCookie(url, "session=fresh")
        val handler = DownloadHandler(context)
        try {
            val replacement = requireNotNull(handler.retry(-123))
            assertNotEquals(-123L, replacement)
            assertTrue(requested.await(3, TimeUnit.SECONDS))
            assertEquals(replacement, handler.retry(-123))
            assertEquals("session=fresh", cookie)
            if (cancelNew) handler.cancel(replacement)
            release.countDown()
            withTimeout(5000) {
                handler.downloads.first { rows ->
                    if (cancelNew) rows.none { it.id == replacement }
                    else rows.any { it.id == replacement && it.status == DownloadStatus.FAILED }
                }
            }
            assertTrue(handler.downloads.value.any { it.id == -123L && it.status == DownloadStatus.COMPLETED })
            assertEquals("keep these original bytes", file.readText())
            assertEquals(0, provider.deletes.get())
        } finally { release.countDown(); handler.closeAndAwait(); server.stop(0) }
    }
}
