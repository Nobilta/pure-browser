package com.purebrowser.cloud

import android.app.Application
import android.os.Bundle
import com.purebrowser.data.BookmarkManager
import com.purebrowser.R
import com.purebrowser.data.ImportedBookmark
import com.purebrowser.password.PasswordCrypto
import com.purebrowser.webdav.WebDavEntry
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CloudPullAndSecretReviewTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()

    @Test fun permanentKeyLossRebuildReadsRetainedBeforeResetKey() {
        context.deleteSharedPreferences("webdav_secret_store")
        val provider = FakeGenerationKeys()
        val failNext = AtomicInteger(0)
        val store = CloudSecretStore(context, provider) { bytes, key, aad ->
            if (failNext.getAndSet(0) > 0) throw android.security.keystore.KeyPermanentlyInvalidatedException("simulated wipe")
            PasswordCrypto.seal(bytes, key, aad)
        }
        store.save(webdavPassword = "old-dav", floccusPassphrase = "keep-floccus")
        failNext.set(1)
        // Partial update of only WebDAV password while old key is permanently invalidated.
        store.save(webdavPassword = "new-dav")
        val loaded = store.load()
        assertEquals("new-dav", loaded.webdavPassword)
        assertEquals("keep-floccus", loaded.floccusPassphrase)
        assertFalse(store.lastLoadKeyError)
    }

    @Test fun failedAccountSaveAfterKeyRotationKeepsOldCredentialsAndFailureState() {
        context.deleteSharedPreferences("webdav_secret_store")
        val provider = FakeGenerationKeys()
        val rotate = AtomicBoolean()
        val store = CloudSecretStore(context, provider) { bytes, key, aad ->
            if (rotate.getAndSet(false)) throw android.security.keystore.KeyPermanentlyInvalidatedException()
            PasswordCrypto.seal(bytes, key, aad)
        }
        store.save("old-dav", "old-floccus")
        context.getSharedPreferences("webdav_secret_store", 0).edit().putString("enc_backup_password", "broken").apply()
        val expected = store.load()
        assertTrue(store.lastLoadKeyError)
        rotate.set(true)
        assertThrows(java.io.IOException::class.java) {
            store.updatingSecrets(dav = "new-dav") { throw java.io.IOException("settings commit failed") }
        }
        assertTrue(store.lastLoadKeyError)
        store.clearUnreadableSecrets()
        assertEquals(CloudSecrets("old-dav", "old-floccus"), expected)
        assertEquals(expected, CloudSecretStore(context, provider).load())
        assertFalse(store.lastLoadKeyError)
        repeat(2) {
            rotate.set(true)
            store.save("updated-$it")
            assertEquals(expected.copy(webdavPassword = "updated-$it"), CloudSecretStore(context, provider).load())
        }
    }

    @Test fun cloudSnapshotItemsUseUrlBasenameNotDisplayName() {
        val items = listOf(
            WebDavEntry("/PureBrowser/a", "PureBrowser/PureBrowser-20261228-120000-000.pb", false, 100, "m", "e", "my-notes-label"),
            WebDavEntry("/PureBrowser/b", "PureBrowser/notes.txt", false, 50, "m", "e", "PureBrowser-20990101-000000-000.pb"),
        )
        val mapped = cloudSnapshotItems(items)
        assertEquals(1, mapped.size)
        assertEquals("PureBrowser-20261228-120000-000.pb", mapped[0].fileName)
        assertEquals("PureBrowser/PureBrowser-20261228-120000-000.pb", mapped[0].remotePath)
    }

    @Test fun pullGuardsStartupMirrorSkipEmptyMirrorProtectsDataAndParsesFloccusDoctype() = runBlocking {
        context.deleteSharedPreferences("cloud_sync_settings")
        context.deleteSharedPreferences("webdav_secret_store")
        val bookmarks = BookmarkManager(context)
        bookmarks.importBookmarks(listOf(ImportedBookmark("LocalKeep", "https://local.example/keep")))

        val body = AtomicReference(xbelWithDoctype("RemoteItem", "https://remote.example/one"))
        val getCount = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            if (ex.requestMethod == "PROPFIND") {
                val isFile = path == "/sync/bookmarks.xbel"
                val xml = if (isFile) {
                    """<d:multistatus xmlns:d="DAV:"><d:response><d:href>$path</d:href><d:propstat><d:prop><d:getcontentlength>${body.get().toByteArray().size}</d:getcontentlength><d:getetag>"etag-1"</d:getetag><d:getlastmodified>Tue, 28 Dec 2026 10:00:00 GMT</d:getlastmodified></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""
                } else {
                    ex.sendResponseHeaders(404, -1); ex.close(); return@createContext
                }
                val b = xml.toByteArray()
                ex.sendResponseHeaders(207, b.size.toLong())
                ex.responseBody.use { it.write(b) }
            } else if (ex.requestMethod == "GET") {
                getCount.incrementAndGet()
                val b = body.get().toByteArray()
                ex.sendResponseHeaders(200, b.size.toLong())
                ex.responseBody.use { it.write(b) }
            }
        }
        server.start()
        try {
            val repo = CloudSyncSettingsRepository(context)
            val secrets = CloudSecretStore(context)
            secrets.save(webdavPassword = "pw")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val coordinator = CloudSyncCoordinator(
                appContext = context, app = null, scope = scope, bookmarksOverride = bookmarks,
                settingsDocuments = null, passwords = null,
                configRepo = repo, secretStore = secrets, message = {}, onBookmarksChanged = {},
            )
            try {
                // Startup MIRROR strategy must skip before downloading, never prompt, never advance ETag.
                repo.save(CloudSyncConfig(
                    serverUrl = "http://127.0.0.1:${server.address.port}/", username = "u", allowCleartextHttp = true,
                    bookmarkPath = "sync/bookmarks.xbel", bookmarkFormat = CloudBookmarkFormat.AUTO,
                    bookmarkStrategy = CloudBookmarkStrategy.MIRROR, respectLockFile = true,
                ))
                val r1 = coordinator.performBookmarkPull(fromAutoStart = true)
                assertTrue(r1 is CloudSyncCoordinator.PullResult.Unchanged)
                assertEquals(0, getCount.get())
                assertEquals("", repo.load().lastBookmarkEtag)
                assertNull(coordinator.pendingMirrorPrompt)
                assertEquals(context.getString(R.string.bookmark_auto_mirror_skipped), repo.load().lastSyncNote)

                // Empty remote XBEL in manual MIRROR pull returns Failure rather than wiping local bookmarks.
                body.set("<xbel version=\"1.0\"></xbel>")
                val r2 = coordinator.performBookmarkPull(fromAutoStart = false)
                assertTrue(r2 is CloudSyncCoordinator.PullResult.Failure)
                assertTrue(bookmarks.getAllBookmarks().any { it.url == "https://local.example/keep" })

                // Real Floccus createXBEL payload (with DOCTYPE) pulls and merges cleanly.
                body.set(xbelWithDoctype("RemoteItem", "https://remote.example/one"))
                repo.save(repo.load().copy(bookmarkStrategy = CloudBookmarkStrategy.MERGE))
                val r3 = coordinator.performBookmarkPull(fromAutoStart = false)
                assertTrue(r3 is CloudSyncCoordinator.PullResult.Applied)
                assertTrue(bookmarks.getAllBookmarks().any { it.url == "https://remote.example/one" && it.title == "RemoteItem" })

                // Saving a changed bookmark path clears cached ETag/Last-Modified.
                assertEquals("\"etag-1\"", repo.load().lastBookmarkEtag)
                val done = kotlinx.coroutines.CompletableDeferred<Boolean>()
                coordinator.saveConnectionAndConfig(
                    serverUrl = "http://127.0.0.1:${server.address.port}/", username = "u", allowHttp = true,
                    backupSubdir = "PureBrowser", keepSnapshots = 5, bookmarkPath = "other/bookmarks.xbel",
                    bookmarkFormat = CloudBookmarkFormat.AUTO, bookmarkEncryption = CloudBookmarkEncryption.NONE,
                    respectLock = true, strategy = CloudBookmarkStrategy.MERGE, autoSync = false,
                    newDavPassword = null, newFloccusPassphrase = null,
                    onDone = { done.complete(it) },
                )
                assertTrue(done.await())
                assertEquals("", repo.load().lastBookmarkEtag)
                assertEquals("", repo.load().lastBookmarkModified)
            } finally {
                scope.cancel()
                bookmarks.close()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun refreshSnapshotsDoesNotMkcolAndLastModifiedOnlyShortCircuits() = runBlocking {
        context.deleteSharedPreferences("cloud_sync_settings")
        context.deleteSharedPreferences("webdav_secret_store")
        val bookmarks = BookmarkManager(context)
        val mkcolCount = AtomicInteger()
        val getCount = AtomicInteger()
        val body = xbelWithDoctype("LmItem", "https://lm.example/1")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            when (ex.requestMethod) {
                "MKCOL" -> { mkcolCount.incrementAndGet(); ex.sendResponseHeaders(403, -1); ex.close() }
                "PROPFIND" -> {
                    val path = ex.requestURI.path
                    if (path == "/lm.xbel") {
                        // Server omits ETag and provides only Last-Modified.
                        val xml = """<d:multistatus xmlns:d="DAV:"><d:response><d:href>/lm.xbel</d:href><d:propstat><d:prop><d:getcontentlength>${body.toByteArray().size}</d:getcontentlength><d:getlastmodified>Wed, 29 Dec 2026 01:00:00 GMT</d:getlastmodified></d:prop></d:propstat></d:response></d:multistatus>"""
                        val b = xml.toByteArray()
                        ex.sendResponseHeaders(207, b.size.toLong())
                        ex.responseBody.use { it.write(b) }
                    } else {
                        ex.sendResponseHeaders(404, -1); ex.close()
                    }
                }
                "GET" -> {
                    getCount.incrementAndGet()
                    val b = body.toByteArray()
                    ex.sendResponseHeaders(200, b.size.toLong())
                    ex.responseBody.use { it.write(b) }
                }
                else -> { ex.sendResponseHeaders(405, -1); ex.close() }
            }
        }
        server.start()
        try {
            val repo = CloudSyncSettingsRepository(context)
            val secrets = CloudSecretStore(context)
            secrets.save(webdavPassword = "pw")
            repo.save(CloudSyncConfig(
                serverUrl = "http://127.0.0.1:${server.address.port}/", username = "u", allowCleartextHttp = true,
                backupSubdir = "PureBrowser", bookmarkPath = "lm.xbel",
                bookmarkFormat = CloudBookmarkFormat.AUTO, bookmarkStrategy = CloudBookmarkStrategy.MERGE,
            ))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val coordinator = CloudSyncCoordinator(
                appContext = context, app = null, scope = scope, bookmarksOverride = bookmarks,
                settingsDocuments = null, passwords = null,
                configRepo = repo, secretStore = secrets, message = {}, onBookmarksChanged = {},
            )
            try {
                // First pull populates Last-Modified marker.
                assertTrue(coordinator.performBookmarkPull(fromAutoStart = false) is CloudSyncCoordinator.PullResult.Applied)
                assertEquals(1, getCount.get())
                // Second startup pull short-circuits via Last-Modified even without ETag.
                assertTrue(coordinator.performBookmarkPull(fromAutoStart = true) is CloudSyncCoordinator.PullResult.Unchanged)
                assertEquals(1, getCount.get())
                // refreshSnapshots on a 404 backup directory returns empty without issuing MKCOL.
                coordinator.refreshSnapshots(silent = true)
                val deadline = System.currentTimeMillis() + 5_000
                while (coordinator.busy && System.currentTimeMillis() < deadline) {
                    kotlinx.coroutines.delay(25)
                }
                assertFalse(coordinator.busy)
                assertEquals(0, mkcolCount.get())
                assertTrue(coordinator.snapshots.isEmpty())

                // Saving an https:// URL clears allowCleartextHttp and clears the old origin's saved password.
                val switched = kotlinx.coroutines.CompletableDeferred<Boolean>()
                coordinator.saveConnectionAndConfig(
                    serverUrl = "https://dav.example.com/dav/", username = "u", allowHttp = false,
                    backupSubdir = "PureBrowser", keepSnapshots = 5, bookmarkPath = "lm.xbel",
                    bookmarkFormat = CloudBookmarkFormat.AUTO, bookmarkEncryption = CloudBookmarkEncryption.NONE,
                    respectLock = true, strategy = CloudBookmarkStrategy.MERGE, autoSync = false,
                    newDavPassword = null, newFloccusPassphrase = null,
                    onDone = { switched.complete(it) },
                )
                assertTrue(switched.await())
                assertFalse(repo.load().allowCleartextHttp)
                assertEquals("", secrets.load().webdavPassword)

                // Clearing saved Floccus passphrase succeeds independently of URL validity.
                secrets.save(floccusPassphrase = "top-secret")
                val cleared = kotlinx.coroutines.CompletableDeferred<Unit>()
                coordinator.clearFloccusPassphrase { cleared.complete(Unit) }
                cleared.await()
                assertEquals("", secrets.load().floccusPassphrase)
            } finally {
                scope.cancel()
                bookmarks.close()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun originChangeClearsPasswordKeystoreSaveIsAtomicAndImportGuardsHold(): Unit = runBlocking {
        context.deleteSharedPreferences("cloud_sync_settings")
        context.deleteSharedPreferences("webdav_secret_store")

        // Origin helper semantics: same host/port/scheme matches across paths; different host, port, or scheme differs.
        assertTrue(sameWebDavOrigin("https://dav.a.com/u1", "https://dav.a.com/u2"))
        assertFalse(sameWebDavOrigin("https://dav.a.com/u1", "https://dav.b.com/u1"))
        assertFalse(sameWebDavOrigin("http://192.168.1.2:8080/dav", "http://192.168.1.2:9090/dav"))
        assertFalse(sameWebDavOrigin("http://dav.a.com/dav", "https://dav.a.com/dav"))
        assertEquals("http://192.168.1.2:80", webDavHttpOrigin("http://192.168.1.2/dav"))
        assertNull(webDavHttpOrigin("https://dav.a.com/dav"))

        val repo = CloudSyncSettingsRepository(context)
        val failSeal = AtomicInteger(0)
        val secrets = CloudSecretStore(context, FakeGenerationKeys()) { bytes, key, aad ->
            if (failSeal.getAndSet(0) > 0) throw RuntimeException("transient keystore failure")
            PasswordCrypto.seal(bytes, key, aad)
        }
        val bookmarks = BookmarkManager(context)
        val messages = java.util.concurrent.CopyOnWriteArrayList<String>()
        val importRunning = AtomicBoolean()
        val getHits = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            when (ex.requestMethod) {
                "GET" -> {
                    getHits.incrementAndGet()
                    ex.sendResponseHeaders(200, 0)
                    ex.responseBody.close()
                }
                "DELETE" -> {
                    ex.sendResponseHeaders(204, -1)
                    ex.close()
                }
                "PROPFIND" -> {
                    val xml = """<d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav2/PureBrowser/PureBrowser-20261229-000000-000.pb</d:href><d:propstat><d:prop><d:getcontentlength>128</d:getcontentlength></d:prop></d:propstat></d:response></d:multistatus>"""
                    val b = xml.toByteArray()
                    ex.sendResponseHeaders(207, b.size.toLong())
                    ex.responseBody.use { it.write(b) }
                }
                else -> { ex.sendResponseHeaders(405, -1); ex.close() }
            }
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val coordinator = CloudSyncCoordinator(
                appContext = context, app = null, scope = scope, bookmarksOverride = bookmarks,
                settingsDocuments = null, passwords = null,
                configRepo = repo, secretStore = secrets,
                message = { messages += it }, onBookmarksChanged = {},
                isImportRunning = { importRunning.get() },
            )
            // Initial save with password.
            val baseUrl = "http://127.0.0.1:${server.address.port}/dav1"
            val d1 = kotlinx.coroutines.CompletableDeferred<Boolean>()
            coordinator.saveConnectionAndConfig(
                serverUrl = baseUrl, username = "u", allowHttp = true,
                backupSubdir = "PureBrowser", keepSnapshots = 5, bookmarkPath = "b.xbel",
                bookmarkFormat = CloudBookmarkFormat.AUTO, bookmarkEncryption = CloudBookmarkEncryption.NONE,
                respectLock = true, strategy = CloudBookmarkStrategy.MERGE, autoSync = false,
                newDavPassword = "secret-a", newFloccusPassphrase = null,
                onDone = { d1.complete(it) },
            )
            assertTrue(d1.await())
            assertEquals("secret-a", secrets.load().webdavPassword)

            // Same origin subpath change keeps saved password.
            val d2 = kotlinx.coroutines.CompletableDeferred<Boolean>()
            coordinator.saveConnectionAndConfig(
                serverUrl = "http://127.0.0.1:${server.address.port}/dav2", username = "u", allowHttp = true,
                backupSubdir = "PureBrowser", keepSnapshots = 5, bookmarkPath = "b.xbel",
                bookmarkFormat = CloudBookmarkFormat.AUTO, bookmarkEncryption = CloudBookmarkEncryption.NONE,
                respectLock = true, strategy = CloudBookmarkStrategy.MERGE, autoSync = false,
                newDavPassword = null, newFloccusPassphrase = null,
                onDone = { d2.complete(it) },
            )
            assertTrue(d2.await())
            assertEquals("secret-a", secrets.load().webdavPassword)

            // Transient Keystore failure must NOT persist updated URL and must report Keystore error (not invalid config).
            failSeal.set(1)
            messages.clear()
            val d3 = kotlinx.coroutines.CompletableDeferred<Boolean>()
            coordinator.saveConnectionAndConfig(
                serverUrl = "https://other.example.com/dav", username = "u2", allowHttp = false,
                backupSubdir = "PureBrowser", keepSnapshots = 5, bookmarkPath = "b.xbel",
                bookmarkFormat = CloudBookmarkFormat.AUTO, bookmarkEncryption = CloudBookmarkEncryption.NONE,
                respectLock = true, strategy = CloudBookmarkStrategy.MERGE, autoSync = false,
                newDavPassword = "secret-b", newFloccusPassphrase = null,
                onDone = { d3.complete(it) },
            )
            assertFalse(d3.await())
            assertEquals("http://127.0.0.1:${server.address.port}/dav2", repo.load().serverUrl)
            assertEquals("u", repo.load().username)
            assertEquals(listOf(context.getString(R.string.cloud_password_keystore_error)), messages)

            // savePreferencesOnly persists dropdown/toggle changes independently without clobbering serverUrl.
            val prefDone = kotlinx.coroutines.CompletableDeferred<Unit>()
            coordinator.savePreferencesOnly(
                keepSnapshots = 10, bookmarkFormat = CloudBookmarkFormat.XBEL,
                bookmarkEncryption = CloudBookmarkEncryption.NONE, respectLock = false,
                strategy = CloudBookmarkStrategy.MIRROR, autoSync = true,
                onDone = { prefDone.complete(Unit) },
            )
            prefDone.await()
            assertEquals(10, repo.load().keepSnapshots)
            assertEquals(CloudBookmarkFormat.XBEL, repo.load().bookmarkFormat)
            assertEquals("http://127.0.0.1:${server.address.port}/dav2", repo.load().serverUrl)

            // deleteSnapshot emits explicit feedback message.
            messages.clear()
            coordinator.deleteSnapshot(CloudSnapshot("PureBrowser/PureBrowser-20261229-000000-000.pb", "PureBrowser-20261229-000000-000.pb", 10, ""))
            awaitIdle(coordinator)
            assertTrue(context.getString(R.string.cloud_snapshot_deleted) in messages)

            // restoreSnapshot short-circuits before downloading when an import is already running.
            importRunning.set(true)
            messages.clear()
            coordinator.restoreSnapshot(CloudSnapshot("PureBrowser/PureBrowser-20261229-000000-000.pb", "PureBrowser-20261229-000000-000.pb", 10, ""))
            assertEquals(0, getHits.get())
            assertEquals(listOf(context.getString(R.string.ui_in_progress)), messages)

            // Switching serverUrl clears stale snapshot list so old items cannot be restored/deleted against the new server.
            coordinator.refreshSnapshots(silent = true)
            awaitIdle(coordinator)
            assertEquals(1, coordinator.snapshots.size)
            val d4 = kotlinx.coroutines.CompletableDeferred<Boolean>()
            coordinator.saveConnectionAndConfig(
                serverUrl = "https://other-server.example.com/dav", username = "u", allowHttp = false,
                backupSubdir = "PureBrowser", keepSnapshots = 5, bookmarkPath = "b.xbel",
                bookmarkFormat = CloudBookmarkFormat.AUTO, bookmarkEncryption = CloudBookmarkEncryption.NONE,
                respectLock = true, strategy = CloudBookmarkStrategy.MERGE, autoSync = false,
                newDavPassword = "pw2", newFloccusPassphrase = null,
                onDone = { d4.complete(it) },
            )
            assertTrue(d4.await())
            assertTrue(coordinator.snapshots.isEmpty())
        } finally {
            scope.cancel()
            bookmarks.close()
            server.stop(0)
        }
    }

    @Test fun confirmPendingMirrorPreservesPromptWhenImportStartsConcurrently(): Unit = runBlocking {
        context.deleteSharedPreferences("cloud_sync_settings")
        context.deleteSharedPreferences("webdav_secret_store")
        val bookmarks = BookmarkManager(context)
        val remoteVersion = java.util.concurrent.atomic.AtomicInteger(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val version = remoteVersion.get()
            val body = xbelWithDoctype("Mirrored", "https://mirror.example/$version")
            when (ex.requestMethod) {
                "PROPFIND" -> {
                    if (ex.requestURI.path == "/m.xbel") {
                        val xml = """<d:multistatus xmlns:d="DAV:"><d:response><d:href>/m.xbel</d:href><d:propstat><d:prop><d:getcontentlength>${body.toByteArray().size}</d:getcontentlength><d:getetag>"e$version"</d:getetag></d:prop></d:propstat></d:response></d:multistatus>"""
                        val b = xml.toByteArray()
                        ex.sendResponseHeaders(207, b.size.toLong())
                        ex.responseBody.use { it.write(b) }
                    } else {
                        ex.sendResponseHeaders(404, -1)
                        ex.close()
                    }
                }
                "GET" -> {
                    val b = body.toByteArray()
                    ex.sendResponseHeaders(200, b.size.toLong())
                    ex.responseBody.use { it.write(b) }
                }
                else -> { ex.sendResponseHeaders(404, -1); ex.close() }
            }
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val repo = CloudSyncSettingsRepository(context)
            val secrets = CloudSecretStore(context)
            secrets.save(webdavPassword = "pw")
            repo.save(CloudSyncConfig(
                serverUrl = "http://127.0.0.1:${server.address.port}/", username = "u", allowCleartextHttp = true,
                bookmarkPath = "m.xbel", bookmarkFormat = CloudBookmarkFormat.AUTO,
                bookmarkStrategy = CloudBookmarkStrategy.MIRROR, respectLockFile = false,
            ))
            val importCheckCount = AtomicInteger()
            val failOnSecondCheck = AtomicBoolean()
            val messages = java.util.concurrent.CopyOnWriteArrayList<String>()
            val coordinator = CloudSyncCoordinator(
                appContext = context, app = null, scope = scope, bookmarksOverride = bookmarks,
                settingsDocuments = null, passwords = null,
                configRepo = repo, secretStore = secrets,
                message = { messages += it }, onBookmarksChanged = {},
                isImportRunning = {
                    if (!failOnSecondCheck.get()) false
                    else importCheckCount.incrementAndGet() >= 2
                },
            )
            coordinator.syncBookmarksNow()
            awaitIdle(coordinator)
            val initialPrompt = coordinator.pendingMirrorPrompt
            assertNotNull(initialPrompt)

            // Simulate import starting after initial check passes but before mutex body runs.
            failOnSecondCheck.set(true)
            messages.clear()
            coordinator.confirmPendingMirror()
            awaitIdle(coordinator)
            assertEquals(initialPrompt, coordinator.pendingMirrorPrompt)
            assertTrue(context.getString(R.string.ui_in_progress) in messages)

            // Once import is no longer running, confirming again applies the preserved mirror.
            remoteVersion.set(2)
            failOnSecondCheck.set(false)
            coordinator.confirmPendingMirror()
            awaitIdle(coordinator)
            assertNull(coordinator.pendingMirrorPrompt)
            assertEquals(listOf("https://mirror.example/1"), bookmarks.getAllBookmarks().map { it.url })
            assertEquals("\"e1\"", repo.load().lastBookmarkEtag)
        } finally {
            scope.cancel()
            bookmarks.close()
            server.stop(0)
        }
    }

    @Test fun clearingCorruptedSecretsDisablesOnlyUnusableAutomaticTasksAndPreservesEncryptionMode(): Unit = runBlocking {
        val cases = listOf(
            Triple("enc_webdav_password", Triple("", "good-floccus", ""), false to 0),
            Triple("enc_floccus_passphrase", Triple("good-dav", "", "good-backup"), false to 7),
            Triple("enc_backup_password", Triple("good-dav", "good-floccus", ""), true to 0),
        )
        for ((corruptField, expectedSecrets, expectedSchedule) in cases) {
            context.deleteSharedPreferences("cloud_sync_settings")
            context.deleteSharedPreferences("webdav_secret_store")
            val repo = CloudSyncSettingsRepository(context)
            val secrets = CloudSecretStore(context)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                secrets.save(
                    webdavPassword = "good-dav",
                    floccusPassphrase = "good-floccus",
                    backupPassword = "good-backup",
                )
                context.getSharedPreferences("webdav_secret_store", 0).edit()
                    .putString(corruptField, "{\"iv\":\"AAAA\",\"data\":\"BBBB\"}")
                    .commit()
                repo.save(CloudSyncConfig(
                    serverUrl = "https://dav.example/", username = "u",
                    bookmarkPath = "bookmarks.xbel",
                    bookmarkEncryption = CloudBookmarkEncryption.FLOCCUS,
                    autoSyncOnStart = true, backupDays = 7,
                ))
                val coordinator = CloudSyncCoordinator(
                    appContext = context, app = null, scope = scope,
                    configRepo = repo, secretStore = secrets,
                    message = {}, onBookmarksChanged = {},
                )
                val done = kotlinx.coroutines.CompletableDeferred<Unit>()
                coordinator.clearCorruptedSecrets { done.complete(Unit) }
                kotlinx.coroutines.withTimeout(5_000) { done.await() }

                val cfg = repo.load()
                val loaded = secrets.load()
                assertEquals(corruptField, expectedSchedule.first, cfg.autoSyncOnStart)
                assertEquals(corruptField, expectedSchedule.second, cfg.backupDays)
                assertEquals(corruptField, CloudBookmarkEncryption.FLOCCUS, cfg.bookmarkEncryption)
                assertEquals(corruptField, expectedSecrets.first, loaded.webdavPassword)
                assertEquals(corruptField, expectedSecrets.second, loaded.floccusPassphrase)
                assertEquals(corruptField, expectedSecrets.third, loaded.backupPassword)
                assertFalse(corruptField, secrets.lastLoadKeyError)
            } finally {
                scope.cancel()
            }
        }
    }

    private suspend fun awaitIdle(coordinator: CloudSyncCoordinator) {
        kotlinx.coroutines.withTimeout(5_000) {
            while (coordinator.busy) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                kotlinx.coroutines.delay(20)
            }
        }
        assertFalse(coordinator.busy)
    }

    private fun xbelWithDoctype(title: String, url: String) = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE xbel PUBLIC "+//IDN python.org//DTD XML Bookmark Exchange Language 1.0//EN//XML" "http://pyxml.sourceforge.net/topics/dtds/xbel.dtd">
<xbel version="1.0"><bookmark id="2" href="$url"><title>$title</title></bookmark></xbel>"""

    private class FakeGenerationKeys : CloudKeyProvider {
        private var generation = 0
        private val keys = mutableMapOf<Boolean, SecretKey>()
        override fun getKey(create: Boolean, secondary: Boolean): SecretKey = keys.getOrPut(secondary) {
            check(create) { "Keystore alias deleted" }
            generation++
            SecretKeySpec(ByteArray(32) { (it * 5 + generation).toByte() }, "AES")
        }
        override fun resetKey(secondary: Boolean) {
            keys.remove(secondary)
        }
    }
}
