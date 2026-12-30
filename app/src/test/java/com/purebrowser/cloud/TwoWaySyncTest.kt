package com.purebrowser.cloud

import android.app.Application
import com.purebrowser.App
import com.purebrowser.backup.BackupBrowser
import com.purebrowser.backup.BackupSettings
import com.purebrowser.backup.LibraryBackup
import com.purebrowser.backup.SettingsBackup
import com.purebrowser.backup.SettingsTransfer
import com.purebrowser.R
import com.purebrowser.cloud.CloudSyncCoordinator.PullResult
import com.purebrowser.data.BookmarkManager
import com.purebrowser.download.closeAndAwait
import com.purebrowser.webdav.FloccusCrypto
import com.purebrowser.webdav.WebDavClient
import com.purebrowser.webdav.WebDavConfig
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TwoWaySyncTest {
    private val context = RuntimeEnvironment.getApplication()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
    private val library = BookmarkManager(context)
    private val repo = CloudSyncSettingsRepository(context)
    private val secrets = CloudSecretStore(context)
    private val base = "http://127.0.0.1:${server.address.port}/"
    private val config = CloudSyncConfig(serverUrl = base, username = "one", allowCleartextHttp = true,
        bookmarkPath = "bookmarks.xbel", bookmarkStrategy = CloudBookmarkStrategy.TWO_WAY)
    @Volatile private var importing = false
    private val coordinator = CloudSyncCoordinator(context, null, scope, bookmarksOverride = library,
        configRepo = repo, secretStore = secrets, message = {}, onBookmarksChanged = {}, isImportRunning = { importing })
    @Volatile private var file: String? = null
    @Volatile private var fileCharset = Charsets.UTF_8
    @Volatile private var lock: String? = null
    @Volatile private var failUnlock = false
    @Volatile private var replaceBeforeDelete = false
    @Volatile private var lockTag: String? = "\"lock\""
    private val lockDeletes = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var tag: String? = "\"1\""
    @Volatile private var puts = 0
    @Volatile private var refusedProbeMethod: String? = null
    private val probeCreates = java.util.concurrent.atomic.AtomicInteger()
    private val probes = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val requests = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var conflict: String? = null
    @Volatile private var onRead: () -> Unit = {}
    @Volatile private var onUpload: () -> Unit = {}
    private val xml = """<xbel><bookmark id="10" href="https://desktop.test/"><title>Desktop</title></bookmark></xbel>"""

    @Before fun start() {
        repo.save(config)
        secrets.save("password")
        server.createContext("/") { exchange ->
            requests.incrementAndGet()
            val isLock = exchange.requestURI.path.endsWith(".lock")
            fun respond(status: Int, body: String? = null, etag: String? = null) {
                if (etag != null) exchange.responseHeaders.add("ETag", etag)
                val bytes = body?.toByteArray(if (!isLock && exchange.requestMethod == "GET") fileCharset else Charsets.UTF_8)
                exchange.sendResponseHeaders(status, bytes?.size?.toLong() ?: -1)
                if (bytes != null) exchange.responseBody.use { it.write(bytes) }
                exchange.close()
            }
            val path = exchange.requestURI.path
            if (isLock && ".lock." in path) {
                if (exchange.requestMethod == "PUT") probeCreates.incrementAndGet()
                if (exchange.requestMethod == refusedProbeMethod) {
                    respond(412)
                    return@createContext
                }
                when (exchange.requestMethod) {
                    "PUT" -> {
                        if (exchange.requestHeaders.getFirst("If-None-Match") != "*") {
                            respond(428)
                            return@createContext
                        }
                        val owner = exchange.requestBody.bufferedReader().use { it.readText() }
                        respond(if (probes.putIfAbsent(path, owner) == null) 201 else 412)
                    }
                    "GET" -> probes[path]?.let { respond(200, it, lockTag) } ?: respond(404)
                    "DELETE" -> if (exchange.requestHeaders.getFirst("If-Match") == null) respond(428)
                        else { probes.remove(path); respond(204) }
                    else -> respond(405)
                }
                return@createContext
            }
            val current = if (isLock) lock else file
            val rev = if (isLock) lockTag else tag
            val match = exchange.requestHeaders.getFirst("If-Match")
            val create = exchange.requestHeaders.getFirst("If-None-Match") == "*"
            when (exchange.requestMethod) {
                "PROPFIND" -> if (current == null) respond(404) else respond(207,
                    """<multistatus xmlns="DAV:"><response><href>${exchange.requestURI.path}</href><propstat>
                        <prop><getetag>$rev</getetag></prop><status>HTTP/1.1 200 OK</status></propstat></response></multistatus>""")
                "GET" -> {
                    if (!isLock) onRead()
                    if (current == null) respond(404) else respond(200, current, rev)
                }
                "PUT" -> {
                    val text = exchange.requestBody.bufferedReader().use { it.readText() }
                    if (isLock) {
                        if (current == null && create) {
                            lock = text
                            respond(201, etag = rev)
                        } else respond(412)
                    } else if (conflict != null) {
                        file = conflict
                        conflict = null
                        tag = "\"changed\""
                        respond(412)
                    } else if (lock == null || (current == null && !create) ||
                        (current != null && (match == null || match != rev))) respond(412)
                    else {
                        file = text
                        fileCharset = Charsets.UTF_8
                        onUpload()
                        tag = "\"revision-${++puts}\""
                        respond(201, etag = tag)
                    }
                }
                "DELETE" -> {
                    lockDeletes.incrementAndGet()
                    if (replaceBeforeDelete) {
                        lock = "desktop"
                        lockTag = "\"desktop\""
                        replaceBeforeDelete = false
                    }
                    when {
                        failUnlock -> respond(503)
                        isLock && match != null && match == lockTag -> {
                            lock = null
                            respond(204)
                        }
                        else -> respond(412)
                    }
                }
                else -> respond(405)
            }
        }
        server.start()
    }

    @After fun close() {
        scope.cancel()
        server.stop(0)
        library.close()
        if (context is App) {
            context.appScope.cancel()
            context.downloadHandler.closeAndAwait()
            context.filterController.close()
            context.bookmarks.close()
            context.history.close()
        }
    }

    @Test fun newCoordinatorRecoversAfterUnlockFailureBeforeANoOpSync() = runBlocking {
        failUnlock = true
        library.addBookmark("Phone", "https://phone.test/")
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        assertNotNull(lock)
        failUnlock = false
        val restarted = CloudSyncCoordinator(context, null, scope, bookmarksOverride = library,
            configRepo = CloudSyncSettingsRepository(context), secretStore = secrets,
            message = {}, onBookmarksChanged = {}, isImportRunning = { false })
        assertTrue(restarted.performBookmarkPull(true) is PullResult.Applied)
        assertNull(lock)
        assertEquals(1, puts)
    }

    @Test fun interruptedOwnerRequiresMatchingBodyAndStrongUnchangedLockRevision() = runBlocking {
        val client = WebDavClient(WebDavConfig(base, "one", "password", true))
        val interrupted = BookmarkSyncLock(context, config, client, config.bookmarkPath)
        val token = interrupted.prepare()
        client.putRevision(interrupted.path, token.toByteArray(), null, "text/plain")
        // The original process exits before its finally block.
        lock = "desktop"
        assertEquals(PullResult.Locked, coordinator.performBookmarkPull(false))
        assertEquals("desktop", lock)
        lock = token
        for (validator in listOf(null, "W/\"weak\"")) {
            lockTag = validator
            assertEquals(PullResult.Locked, coordinator.performBookmarkPull(false))
            assertEquals(token, lock)
        }
        assertEquals(0, lockDeletes.get())
        lockTag = "\"ours\""
        replaceBeforeDelete = true
        assertEquals(PullResult.Locked, coordinator.performBookmarkPull(false))
        assertEquals("desktop", lock)
        assertEquals(1, lockDeletes.get())
        assertEquals(0, puts)
    }

    @Test fun desktopOnlyReplacementAndLocalRenameKeepBothBookmarksAndStableIds() = runBlocking {
        file = xml
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        val local = library.getAllBookmarks().single()
        assertTrue(library.updateBookmark(local.id, "Phone title", local.url))
        file = xml.replace("https://desktop.test/", "mailto:desktop@example.test")
            .replace("</xbel>", """<bookmark href="https://new.test/"/></xbel>""")
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        val saved = requireNotNull(file)
        assertTrue("mailto:desktop@example.test" in saved)
        val written = SyncXbel(saved, emptySet())
        assertFalse(written.assignedIds)
        val kept = written.items.single { it.url == local.url }
        assertNotEquals("10", kept.id)
        assertEquals("Phone title", kept.title)
        assertEquals(local.url, kept.url)
        assertEquals(local.id, library.findBookmark(local.url)!!.id)
        assertNotNull(library.findBookmark("https://new.test/"))
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        assertEquals(saved, file)
        assertEquals(1, puts)
    }

    @Test fun desktopOnlyChildKeepsItsDeletedLocalAncestors() = runBlocking {
        file = """<xbel><folder id="top"><title>Top</title><folder id="-2"><title>Tools</title>
            <bookmark id="3" href="mailto:desktop@example.test"/></folder></folder></xbel>"""
        val original = file
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        library.removeFolder(library.getFolders().single { it.title == "Tools" }.id)
        library.removeFolder(library.getFolders().single().id)
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        assertEquals(setOf("Top", "Tools"), library.getFolders().map { it.title }.toSet())
        assertEquals(original, file)
    }

    @Test fun unsupportedServerLeavesNoSharedLockOnFirstUpload() = runBlocking {
        lockTag = null
        library.addBookmark("Phone", "https://phone.test/")
        assertEquals(PullResult.Failure(context.getString(R.string.bookmark_sync_server)), coordinator.performBookmarkPull(false))
        assertNull(file)
        assertNull(lock)
        // The private probe has no revision to guard a DELETE. Reuse it until the server supplies one.
        assertEquals(1, probes.size)
        lockTag = "W/\"weak\""
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Failure)
        assertEquals(1, probes.size)
        lockTag = "\"strong\""
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        assertTrue(probes.isEmpty())
    }

    @Test fun probeReportsTheReadErrorAndAlsoExposesCleanupFailure() = runBlocking {
        val readCode = java.util.concurrent.atomic.AtomicInteger(403)
        server.createContext("/denied/") { exchange ->
            val code = when (exchange.requestMethod) {
                "PUT" -> { exchange.responseHeaders.add("ETag", "\"created\""); 201 }
                "GET" -> readCode.get()
                else -> 503
            }
            val owner = exchange.requestURI.path.substringAfterLast(".lock.").removeSuffix(".lock").toByteArray()
            exchange.sendResponseHeaders(code, if (code == 200) owner.size.toLong() else -1)
            if (code == 200) exchange.responseBody.use { it.write(owner) }
            exchange.close()
        }
        val client = WebDavClient(WebDavConfig(base, "one", "password", true))
        val probe = BookmarkSyncLock(context, config, client, "denied/bookmarks.xbel")
        fun httpCode(error: Throwable?) = (error as? com.purebrowser.webdav.WebDavHttpException)?.code
        val failure = runCatching { probe.supportsLock() }.exceptionOrNull()
        assertEquals(403, httpCode(failure))
        assertEquals(503, httpCode(failure?.suppressed?.single()))
        readCode.set(200)
        assertEquals(503, httpCode(runCatching { probe.supportsLock() }.exceptionOrNull()))
    }

    @Test fun remoteWriteDoesNotBlockOtherLibraryWork() = runBlocking {
        val available = CompletableDeferred<Boolean>()
        library.addBookmark("Phone", "https://phone.test/")
        onUpload = {
            available.complete(runBlocking { SettingsTransfer.tryWithCloudLibrary { true } == true })
        }
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        assertTrue(available.await())
    }

    @Test @Config(application = App::class)
    fun settingsOnlyImportDuringUploadPreservesBookmarkIdentity() = runBlocking {
        val transfer = (context as App).settingsTransfer
        val backup = SettingsBackup(SettingsBackup.FORMAT_ID, SettingsBackup.SCHEMA_VERSION, "test",
            "2026-12-30T00:00:00Z", BackupSettings(browser = BackupBrowser(theme = "DARK")))
        val imported = CompletableDeferred<Boolean>()
        val phone = library.addBookmark("Phone", "https://phone.test/")
        file = xml
        onUpload = {
            imported.complete(runBlocking { "browser" in transfer.apply(backup).applied })
        }
        val result = coordinator.performBookmarkPull(false)
        assertTrue(withTimeout(5000) { imported.await() })
        assertTrue(result is PullResult.Applied)
        assertTrue("b$phone" in BookmarkSyncStore(library, config).snapshot().localIds.values)
        onUpload = {}
        library.deleteBookmarks(setOf(phone))
        val review = coordinator.performBookmarkPull(false) as PullResult.NeedRemovalConfirm
        assertTrue(coordinator.performBookmarkPull(false, review.review) is PullResult.Applied)
        assertEquals(listOf("Desktop"), library.getAllBookmarks().map { it.title })
        assertEquals(listOf("Desktop"), SyncXbel(file!!, emptySet()).items.map { it.title })
    }

    @Test fun libraryReplacedDuringUploadNeverReceivesTheEarlierMerge() = runBlocking {
        val replacement = LibraryBackup.collectSnapshot(context)
        library.addBookmark("Phone", "https://phone.test/")
        file = xml
        onUpload = { LibraryBackup.restore(context, replacement) }
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Failure)
        assertEquals(1, puts)
        assertNull(lock)
        assertTrue(library.getAllBookmarks().isEmpty())
        assertFalse(BookmarkSyncStore(library, config).snapshot().linked)
        assertEquals(0L, repo.load().lastSyncAt)
    }

    @Test fun successfulUploadFinishesEvenIfAutomaticSyncIsSwitchedOff() = runBlocking {
        repo.save(config.copy(autoSyncOnStart = true))
        file = xml
        library.addBookmark("Phone", "https://phone.test/")
        onUpload = { repo.save(config.copy(autoSyncOnStart = false)) }
        assertTrue(coordinator.performBookmarkPull(true, requireEnabled = true) is PullResult.Applied)
        val persisted = BookmarkSyncStore(library, config).snapshot()
        assertTrue(persisted.linked)
        assertEquals(2, persisted.baseline.size)
        assertFalse(repo.load().autoSyncOnStart)
    }

    @Test fun singleImportAndTwoWayRewritePreserveTheDeclaredXmlEncoding() = runBlocking {
        file = """<?xml version="1.0" encoding="ISO-8859-1"?>""" + xml.replace("Desktop", "Café")
        fileCharset = Charsets.ISO_8859_1
        repo.save(config.copy(bookmarkStrategy = CloudBookmarkStrategy.MERGE))
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        assertEquals("Café", library.getAllBookmarks().single().title)
        repo.save(config)
        library.addBookmark("Phone", "https://phone.test/")
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        assertTrue(file!!.contains("encoding=\"UTF-8\""))
        assertEquals("Café", SyncXbel(file!!, emptySet()).items.single { it.id == "10" }.title)
        fileCharset = Charsets.ISO_8859_1 // Bytes now disagree with the UTF-8 declaration.
        assertThrows(IllegalArgumentException::class.java) { runBlocking { coordinator.performBookmarkPull(false) } }
        assertEquals(1, puts)
    }

    @Test fun xmlProcessingInstructionCannotChangeTheEncodingOnRewrite() = runBlocking {
        file = """<?xmeta encoding="ISO-8859-1"?>""" + xml.replace("Desktop", "Café")
        library.addBookmark("Phone", "https://phone.test/")
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        assertEquals(1, puts)
        assertEquals("Café", SyncXbel(file!!, emptySet()).items.single { it.id == "10" }.title)
    }

    @Test fun blankPassphraseCannotReplaceAnExistingSecret() = runBlocking {
        secrets.save(floccusPassphrase = "existing")
        val saved = CompletableDeferred<Boolean>()
        coordinator.saveConnectionAndConfig(base, "one", true, "PureBrowser", 5, config.bookmarkPath,
            CloudBookmarkFormat.AUTO, CloudBookmarkEncryption.FLOCCUS, true, config.bookmarkStrategy,
            false, null, "   ", onDone = { saved.complete(it) })
        assertFalse(saved.await())
        assertEquals("existing", secrets.load().floccusPassphrase)
        assertEquals(config, repo.load())
    }

    @Test fun unchangedEncryptionSurvivesSavingBeforeSecretPresenceLoads() = runBlocking {
        repo.save(config.copy(bookmarkEncryption = CloudBookmarkEncryption.FLOCCUS))
        secrets.save(floccusPassphrase = "desktop")
        coordinator.refreshStatus()
        assertFalse(coordinator.hasSavedFloccusPassphrase)
        val saved = CompletableDeferred<Boolean>()
        coordinator.saveConnectionAndConfig(base, "one", true, "PureBrowser", 5, config.bookmarkPath,
            CloudBookmarkFormat.AUTO, null, true, config.bookmarkStrategy, false, null, null,
            onDone = { saved.complete(it) })
        assertTrue(saved.await())
        assertEquals(CloudBookmarkEncryption.FLOCCUS, repo.load().bookmarkEncryption)
        assertEquals("desktop", secrets.load().floccusPassphrase)
    }

    @Test fun failedProbeCleanupReusesOnePrivateFileAndRecovers() = runBlocking {
        library.addBookmark("Phone", "https://phone.test/")
        refusedProbeMethod = "DELETE"
        repeat(2) {
            assertTrue(coordinator.performBookmarkPull(true) is PullResult.Failure)
            assertEquals(1, probes.size)
            assertNull(lock)
        }
        val entry = probes.entries.single()
        probes[entry.key] = "other"
        refusedProbeMethod = null
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Failure)
        assertEquals("other", probes[entry.key])
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        assertEquals(mapOf(entry.key to "other"), probes)
        assertEquals(1, puts)
    }

    @Test fun plaintextModeIgnoresStoredPassphraseAndOnlyMigratesAKnownPlainLinkOnce() = runBlocking {
        secrets.save(floccusPassphrase = "bookmarks")
        file = xml
        library.addBookmark("Phone", "https://phone.test/")
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        assertFalse(FloccusCrypto.isEnvelope(file!!))
        repo.save(config.copy(bookmarkEncryption = CloudBookmarkEncryption.FLOCCUS))
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        assertTrue(FloccusCrypto.isEnvelope(file!!))
        val writes = puts
        file = xml
        val result = runCatching { coordinator.performBookmarkPull(false) }
        assertTrue(result.exceptionOrNull() is com.purebrowser.webdav.BookmarkParseException)
        assertEquals(writes, puts)
        assertEquals(2, library.getFolderBookmarks(0).size)
    }

    @Test fun refusedLockProbeDoesNotRetryTheBookmarkFile() = runBlocking {
        library.addBookmark("Phone", "https://phone.test/")
        for (method in listOf("PUT", "GET", "DELETE")) {
            refusedProbeMethod = method
            val before = probeCreates.get()
            assertEquals(PullResult.Failure(context.getString(R.string.bookmark_sync_server)), coordinator.performBookmarkPull(false))
            assertEquals(before + 1, probeCreates.get())
            assertNull(file)
            assertNull(lock)
        }
    }

    @Test @Config(application = App::class)
    fun automaticSyncAndBackupMakeNoRequestsWhilePrivate() = runBlocking {
        val app = context as App
        try {
            repo.save(config.copy(autoSyncOnStart = true, backupDays = 1))
            secrets.save(backupPassword = "backup")
            app.privacyMode.enter()
            assertTrue(app.privacyMode.isIncognito)
            assertTrue(app.cloudTasks.run(backup = false))
            assertTrue(app.cloudTasks.run(backup = true))
            assertEquals(0, requests.get())
            assertFalse(repo.load().lastBackupFailed)
        } finally {
            app.downloadHandler.closeAndAwait()
        }
    }

    @Test fun lockValidatorsMustBeUsableInAnHttpHeader() {
        assertTrue(strongEtag("\"revision-1\""))
        for (tag in listOf("W/\"v1\"", "\"line\r\nbreak\"", "\"a\u007fb\"", "\"a\"b\"")) assertFalse(strongEtag(tag))
    }

    @Test fun encryptedUnionThenRemoteRenameLocalMoveAndStableNoOp() = runBlocking {
        val root = library.addFolder("Selected")
        val item = library.addBookmark("Phone", "https://phone.test/", folderId = root)
        library.addBookmark("Excluded", "https://outside.test/")
        repo.save(config.copy(folderId = root, bookmarkEncryption = CloudBookmarkEncryption.FLOCCUS))
        secrets.save(floccusPassphrase = "共享密碼")
        fun desktop() = FloccusCrypto.decryptEnvelope("共享密碼", file!!)
        file = FloccusCrypto.encryptEnvelope("共享密碼", xml)
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        val first = desktop()
        assertFalse("outside.test" in first)
        assertTrue("phone.test" in first)
        assertEquals(2, library.getFolderBookmarks(root).size)
        val desktopId = library.findBookmark("https://desktop.test/")!!.id
        val folder = library.addFolder("Projects", root)
        library.moveBookmarks(setOf(item), folder)
        file = FloccusCrypto.encryptEnvelope("共享密碼", first.replace("Desktop", "Laptop"))
        assertTrue(coordinator.performBookmarkPull(true) is PullResult.Applied)
        assertEquals("Laptop", library.findBookmarks(setOf(desktopId)).single().title)
        val items = SyncXbel(desktop(), emptySet()).items
        assertEquals(items.single { it.title == "Projects" }.id, items.single { it.title == "Phone" }.parent)
        assertEquals(2, puts)
        assertTrue(coordinator.performBookmarkPull(true) is PullResult.Applied)
        assertEquals(2, puts)
        assertNull(lock)
    }

    @Test fun deletionDuringSuccessfulUploadSurvivesRetryAlongsideRemoteOnlyAddition() = runBlocking {
        file = xml
        val deleted = library.addBookmark("Phone", "https://phone.test/")
        onUpload = { library.deleteBookmarks(setOf(deleted)) }
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Failure)
        onUpload = {}
        assertTrue("phone.test" in file!!)
        assertEquals(0, library.countBookmarks())

        val review = coordinator.performBookmarkPull(false) as PullResult.NeedRemovalConfirm
        assertEquals(1, review.review.plan.removals)
        assertTrue(coordinator.performBookmarkPull(false, review.review) is PullResult.Applied)
        assertEquals(listOf("Desktop"), library.getAllBookmarks().map { it.title })
        assertEquals(listOf("Desktop"), SyncXbel(file!!, emptySet()).items.map { it.title })
        assertEquals(2, puts)
    }

    @Test fun idlessAdditionGetsStableIdWhileLostBaselineIdRequiresIntervention() = runBlocking {
        file = xml
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        val existing = library.findBookmark("https://desktop.test/")!!
        library.updateBookmark(existing.id, "Edited", existing.url)
        file = xml.replace("</xbel>", """<bookmark href="https://new.test/"/></xbel>""")
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        val written = SyncXbel(file!!, emptySet())
        assertFalse(written.assignedIds)
        assertEquals("Edited", written.items.single { it.id == "10" }.title)
        assertNotEquals("10", written.items.single { it.url == "https://new.test/" }.id)
        assertNotNull(library.findBookmark("https://new.test/"))
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        assertEquals(1, puts)

        file = file!!.replace("id=\"10\"", "")
        assertEquals(PullResult.Failure(context.getString(R.string.bookmark_sync_missing_ids)),
            coordinator.performBookmarkPull(false))
        assertEquals(PullResult.Failure(context.getString(R.string.bookmark_sync_missing_ids)),
            coordinator.performBookmarkPull(false))
        assertEquals(1, puts)
        assertEquals(2, library.countBookmarks())
    }

    @Test fun reusedRemoteIdUrlReplacementNeedsConfirmationBeforeChangingLocal() = runBlocking {
        file = xml
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        file = xml.replace("https://desktop.test/", "https://reused.test/")
        val review = coordinator.performBookmarkPull(false) as PullResult.NeedRemovalConfirm
        assertEquals(1, review.review.plan.urlReplacements)
        assertEquals(0, review.review.plan.removals)
        assertNotNull(library.findBookmark("https://desktop.test/"))
        assertNull(library.findBookmark("https://reused.test/"))
        assertTrue(coordinator.performBookmarkPull(false, review.review) is PullResult.Applied)
        assertNotNull(library.findBookmark("https://reused.test/"))
        assertNull(library.findBookmark("https://desktop.test/"))
        assertEquals(0, puts)
    }

    @Test fun noWritesWithoutStrongValidatorAndRetryRebasesOnDesktopChanges() = runBlocking {
        file = xml
        library.addBookmark("Phone", "https://phone.test")
        tag = "W/\"weak\""
        assertEquals(PullResult.Failure(context.getString(R.string.bookmark_sync_server)), coordinator.performBookmarkPull(false))
        assertEquals(0, puts)
        assertEquals(1, library.countBookmarks())
        tag = "\"strong\""
        conflict = xml.replace("Desktop", "Concurrent")
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        assertEquals("Concurrent", library.findBookmark("https://desktop.test/")!!.title)
        assertEquals(1, puts)
        assertNull(lock)
    }

    @Test fun missingFileIsOnlyCreatedOnInitialLinkAndMassRemovalNeedsFreshApproval() = runBlocking {
        val one = library.addBookmark("Phone", "https://phone.test")
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        assertEquals(1, puts)
        assertNull(lock)
        file = null
        assertTrue(coordinator.performBookmarkPull(true) is PullResult.Failure)
        assertNull(file)
        file = "<xbel/>"
        assertTrue(coordinator.performBookmarkPull(true) is PullResult.Failure)
        val review = coordinator.performBookmarkPull(false) as PullResult.NeedRemovalConfirm
        assertEquals(1, review.review.plan.removals)
        assertEquals(1, library.countBookmarks())
        tag = "\"another-revision\""
        val fresh = coordinator.performBookmarkPull(false, review.review) as PullResult.NeedRemovalConfirm
        assertEquals(one, library.getAllBookmarks().single().id)
        assertTrue(coordinator.performBookmarkPull(false, fresh.review) is PullResult.Applied)
        assertEquals(0, library.countBookmarks())
        file = null
        assertTrue(coordinator.performBookmarkPull(true) is PullResult.Failure)
        assertNull(file)
    }

    @Test fun initialEmptyLinkIsRememberedWhenRemoteFileDisappears() = runBlocking {
        file = "<xbel/>"
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        file = null
        library.addBookmark("New", "https://phone.test/")
        assertTrue(coordinator.performBookmarkPull(true) is PullResult.Failure)
        assertNull(file)
        assertEquals(0, puts)
    }

    @Test fun changingFolderDuringMergeDoesNotMarkTheNewFolderAsSynced() = runBlocking {
        val first = library.addFolder("First")
        val second = library.addFolder("Second")
        val merge = config.copy(bookmarkStrategy = CloudBookmarkStrategy.MERGE, folderId = first, autoSyncOnStart = true)
        repo.save(merge)
        file = xml.replace("<xbel>", """<xbel><folder id="20"><title>Child</title></folder>""")
        library.afterTreeValidation = {
            library.afterTreeValidation = null
            val saved = CompletableDeferred<Unit>()
            coordinator.savePreferencesOnly(merge.keepSnapshots, merge.bookmarkFormat, merge.bookmarkEncryption,
                merge.respectLockFile, merge.bookmarkStrategy, true, second) { saved.complete(Unit) }
            runBlocking { withTimeout(5000) { saved.await() } }
        }
        assertTrue(coordinator.runAutomaticSync())
        assertEquals(second, repo.load().folderId)
        assertEquals("Desktop", library.getFolderBookmarks(first).single().title)
        assertTrue(library.getFolderBookmarks(second).isEmpty())

        assertTrue(coordinator.runAutomaticSync())
        assertEquals(listOf("Desktop"), library.getFolderBookmarks(second).map { it.title })
        assertEquals(tag, repo.load().lastBookmarkEtag)
    }

    @Test fun mergeReportsInsertedCountAndRefusesConcurrentRestore() = runBlocking {
        repo.save(config.copy(bookmarkStrategy = CloudBookmarkStrategy.MERGE))
        file = xml
        onRead = { importing = true }
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Failure)
        assertEquals(0, library.countBookmarks())
        assertEquals("", repo.load().lastBookmarkEtag)
        onRead = {}
        importing = false
        assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
        assertEquals(context.getString(R.string.bookmark_sync_merged, 0, 1),
            (coordinator.performBookmarkPull(false) as PullResult.Applied).note)
        secrets.save(floccusPassphrase = "old", backupPassword = "old")
        val completed = CompletableDeferred<Boolean>()
        coordinator.saveConnectionAndConfig(base, "two", true, "PureBrowser", 5, "bookmarks.xbel",
            CloudBookmarkFormat.AUTO, CloudBookmarkEncryption.NONE, true, CloudBookmarkStrategy.MERGE,
            false, null, null, onDone = { completed.complete(it) })
        assertTrue(completed.await())
        assertEquals(CloudSecrets(), secrets.load())
        assertEquals("", repo.load().lastBookmarkEtag)
    }

    @Test fun enablingAutomaticSyncRequiresTheTargetAccountsPassword() = runBlocking {
        suspend fun save(user: String, password: String?, automatic: Boolean = true): Boolean {
            val done = CompletableDeferred<Boolean>()
            coordinator.saveConnectionAndConfig(base, user, true, "PureBrowser", 5, "bookmarks.xbel",
                CloudBookmarkFormat.AUTO, CloudBookmarkEncryption.NONE, true, CloudBookmarkStrategy.MERGE,
                automatic, password, null, onDone = { done.complete(it) })
            return done.await()
        }
        secrets.save(webdavPassword = "")
        assertFalse(save("one", null))
        assertFalse(repo.load().autoSyncOnStart)
        assertTrue(save("one", "first-password"))
        assertTrue(save("one", null))
        assertFalse(save("two", null))
        assertEquals("one", repo.load().username)
        assertEquals("first-password", secrets.load().webdavPassword)
        assertTrue(save("two", "second-password"))
        assertEquals("second-password", secrets.load().webdavPassword)
        secrets.save(webdavPassword = "")
        assertTrue(save("two", null, automatic = false))
        assertFalse(repo.load().autoSyncOnStart)
    }

    @Test @Config(application = App::class)
    fun retentionSkipsUnguardedAndMalformedEntriesAndContinues() = runBlocking {
        val app = context as App
        app.passwords.initialize()
        com.purebrowser.home.HomeRepository(app).importSettings(null, null, false)
        secrets.save(backupPassword = "backup-password")
        repo.save(config.copy(backupDays = 1, keepSnapshots = 1))
        val deleted = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, String?>>()
        val uploaded = java.util.concurrent.atomic.AtomicReference<String>()
        val old = (1..3).map { "/PureBrowser/PureBrowser-2020010$it-000000-000.pb" }
        server.createContext("/PureBrowser") { exchange ->
            exchange.use {
                val path = it.requestURI.path
                when (it.requestMethod) {
                    "MKCOL" -> it.sendResponseHeaders(201, -1)
                    "PUT" -> {
                        it.requestBody.readBytes()
                        uploaded.set(path)
                        it.sendResponseHeaders(201, -1)
                    }
                    "PROPFIND" -> {
                        fun entry(name: String, props: String = "") =
                            "<response><href>$name</href><propstat><prop>$props</prop></propstat></response>"
                        val entries = entry(old[0]) + entry(old[1], "<getetag>W/\"2\"</getetag><getlastmodified>星期一</getlastmodified>") +
                            entry(old[2], "<getetag>\"3\"</getetag>") + entry(uploaded.get())
                        val body = """<multistatus xmlns="DAV:">$entries</multistatus>""".toByteArray()
                        it.sendResponseHeaders(207, body.size.toLong())
                        it.responseBody.write(body)
                    }
                    "DELETE" -> {
                        deleted.add(path to it.requestHeaders.getFirst("If-Match"))
                        it.sendResponseHeaders(204, -1)
                    }
                    else -> it.sendResponseHeaders(405, -1)
                }
            }
        }
        assertTrue(app.cloudTasks.run(backup = true))
        assertEquals(listOf(old[2] to "\"3\""), deleted.toList())
    }

    @Test @Config(application = App::class)
    fun disablingAutomaticBackupDuringCollectionCreationSkipsUpload() = runBlocking {
        val app = context as App
        app.passwords.initialize()
        com.purebrowser.home.HomeRepository(app).importSettings(null, null, false)
        secrets.save(backupPassword = "backup-password")
        repo.save(config.copy(backupDays = 1))
        val creatingDirectory = CompletableDeferred<Unit>()
        val releaseDirectory = CountDownLatch(1)
        val uploads = java.util.concurrent.atomic.AtomicInteger()
        server.createContext("/PureBrowser") { exchange ->
            exchange.use {
                val status = when (it.requestMethod) {
                    "MKCOL" -> {
                        creatingDirectory.complete(Unit)
                        if (releaseDirectory.await(15, TimeUnit.SECONDS)) 201 else 503
                    }
                    "PUT" -> { uploads.incrementAndGet(); 201 }
                    else -> 405
                }
                it.sendResponseHeaders(status, -1)
            }
        }
        val backup = async(Dispatchers.IO) { app.cloudTasks.run(backup = true) }
        try {
            withTimeout(10000) { creatingDirectory.await() }
            coordinator.setAutomaticBackup(0)
            withTimeout(5000) { while (repo.load().backupDays != 0) delay(10) }
        } finally {
            releaseDirectory.countDown()
        }
        assertTrue(backup.await())
        assertEquals(0, uploads.get())
        assertEquals(0L, repo.load().lastBackup)
    }

    @Test fun bothLibraryRestorePathsInvalidateScopeAndStopAutomaticRequests() = runBlocking {
        val folder = library.addFolder("Shared")
        val saved = config.copy(folderId = folder, autoSyncOnStart = true)
        val snapshot = LibraryBackup.collectSnapshot(context)
        for (streaming in listOf(false, true)) {
            repo.save(saved)
            file = xml
            assertTrue(coordinator.performBookmarkPull(false) is PullResult.Applied)
            assertTrue(BookmarkSyncStore(library, saved).snapshot().baseline.isNotEmpty())
            val oldDraft = repo.load()
            if (streaming) LibraryBackup.restore(context, snapshot)
            else LibraryBackup.restore(context, snapshot.toJsonObject())
            val restored = repo.load()
            coordinator.libraryRestored()
            val result = CompletableDeferred<Boolean>()
            coordinator.saveConnectionAndConfig(base, "one", true, "PureBrowser", 5, config.bookmarkPath,
                CloudBookmarkFormat.AUTO, null, true, config.bookmarkStrategy, true, "password", null,
                folderId = folder, libraryRevision = oldDraft.libraryRevision, onDone = { result.complete(it) })
            assertFalse(result.await())
            assertEquals(restored, repo.load())
            assertEquals(CloudSyncConfig.MISSING_FOLDER, restored.folderId)
            assertFalse(restored.autoSyncOnStart)
            assertEquals("", restored.lastBookmarkEtag)
            assertEquals(0L, restored.lastSyncAt)
            assertTrue(BookmarkSyncStore(library, saved).snapshot().baseline.isEmpty())
            val count = requests.get()
            assertTrue(coordinator.runAutomaticSync())
            assertTrue(coordinator.performBookmarkPull(false) is PullResult.Failure)
            assertEquals(count, requests.get())
        }
    }

    @Test fun changingWebDavDirectoryKeepsCredentialsAndAccountChangeRevokesAuthorization() = runBlocking {
        repo.save(config.copy(backupDays = 7))
        secrets.save(floccusPassphrase = "shared", backupPassword = "backup")
        val before = secrets.load()
        suspend fun saveAccount(username: String) {
            val completed = CompletableDeferred<Boolean>()
            coordinator.saveConnectionAndConfig(base + "other/", username, true, "PureBrowser", 5,
                "bookmarks.xbel", CloudBookmarkFormat.AUTO, CloudBookmarkEncryption.FLOCCUS, true,
                CloudBookmarkStrategy.MERGE, false, null, null, onDone = { completed.complete(it) })
            assertTrue(completed.await())
        }
        saveAccount("one")
        assertEquals(before, secrets.load())
        assertEquals(7, repo.load().backupDays)
        saveAccount("two")
        assertEquals(CloudSecrets(), secrets.load())
        assertEquals(0, repo.load().backupDays)
    }

    @Test fun cancelDuringStreamingClosesCallAndDropsPartialFile() = runBlocking {
        val started = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        server.createContext("/slow") {
            it.sendResponseHeaders(200, 4096)
            it.responseBody.write(0)
            it.responseBody.flush()
            started.countDown()
            unblock.await(12, TimeUnit.SECONDS)
            it.close()
        }
        val client = WebDavClient(WebDavConfig(base, "one", "password", true))
        val dest = java.io.File(context.cacheDir, "partial.pb")
        val job = launch(Dispatchers.IO) { client.getToFile("slow", dest) }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            withTimeout(3000) { job.cancelAndJoin() }
            assertFalse(dest.exists())
        } finally {
            unblock.countDown()
        }
    }
}
