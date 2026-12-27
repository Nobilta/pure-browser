package com.purebrowser.text

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import com.purebrowser.download.closeAndAwait
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import com.purebrowser.App
import com.purebrowser.tabs.BrowserSessionState
import com.purebrowser.tabs.BrowserSessionStateTest
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 34], application = Application::class)
class LocalHtmlResourcesTest {
    @Test fun slowDirectoryQueryDoesNotBlockDownloadCleanup() {
        val context = RuntimeEnvironment.getApplication()
        val querying = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val provider = ResourcesProvider {
            querying.countDown()
            check(proceed.await(10, TimeUnit.SECONDS))
        }
        provider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "html.resources.test" })
        ShadowContentResolver.registerProviderInternal("html.resources.test", provider)
        shadowOf(context).grantPermissions(context.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val downloads = com.purebrowser.download.DownloadHandler(context)
        val executor = Executors.newFixedThreadPool(2)
        val tree = DocumentsContract.buildTreeDocumentUri("html.resources.test", "root")
        try {
            val saving = executor.submit { LocalHtmlResources.remember(context, Uri.parse("content://html.resources.test/main"), tree) }
            assertTrue(querying.await(5, TimeUnit.SECONDS))
            executor.submit { downloads.releaseUnusedDirectoryGrants() }.get(2, TimeUnit.SECONDS)
            assertFalse(saving.isDone)
            proceed.countDown()
            saving.get(5, TimeUnit.SECONDS)
            downloads.releaseUnusedDirectoryGrants()
            assertTrue(context.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission })
        } finally {
            proceed.countDown()
            executor.shutdown()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            downloads.closeAndAwait()
        }
    }

    // Each test passes an explicit factory: the default factory caches the prior test's Application.
    class SessionHost : ComponentActivity()

    // Robolectric has no GeolocationPermissions provider; only its platform cleanup is stubbed.
    @Implements(android.webkit.GeolocationPermissions::class)
    class GeolocationPermissionsShadow {
        companion object {
            @JvmStatic @Implementation fun getInstance(): android.webkit.GeolocationPermissions =
                org.robolectric.shadow.api.Shadow.newInstanceOf(android.webkit.GeolocationPermissions::class.java)
        }
        @Implementation fun clearAll() = Unit
    }

    @Test
    @Config(application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
    fun initialOpenSurvivesRecreationAndRetainsMultipleResultsUntilConsumed() {
        val app = RuntimeEnvironment.getApplication() as App
        shadowOf(app).grantPermissions(app.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val opening = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val provider = ResourcesProvider(beforeOpen = {
            opening.countDown()
            check(proceed.await(10, TimeUnit.SECONDS))
        })
        provider.attachInfo(app, android.content.pm.ProviderInfo().apply { authority = "html.resources.test" })
        ShadowContentResolver.registerProviderInternal("html.resources.test", provider)
        val controller = Robolectric.buildActivity(SessionHost::class.java).setup()
        val session = ViewModelProvider(controller.get(), ViewModelProvider.AndroidViewModelFactory(app))[BrowserSessionState::class.java]
        val uri = DocumentsContract.buildDocumentUri("html.resources.test", "main")
        try {
            val target = session.normalTabs.currentTab!!.id
            session.openLocalHtml(uri, target, userInitiated = false)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(opening.await(5, TimeUnit.SECONDS))
            controller.recreate()
            val retained = ViewModelProvider(controller.get(), ViewModelProvider.AndroidViewModelFactory(app))[BrowserSessionState::class.java]
            assertSame(session, retained)
            assertTrue(retained.localHtmlOpenResults.value.isEmpty())
            assertEquals(setOf(target), retained.openingLocalHtmlTabs)
            retained.openLocalHtml(uri, target, userInitiated = false)
            proceed.countDown()
            awaitMain { retained.localHtmlOpenResults.value.size == 1 }
            retained.openLocalHtml(uri)
            awaitMain { retained.localHtmlOpenResults.value.size == 2 }
            val results = retained.localHtmlOpenResults.value
            assertEquals(listOf(target, null), results.map { it.targetTabId })
            assertEquals(listOf(false, true), results.map { it.userInitiated })
            assertEquals(2, results.map { it.document!!.url }.toSet().size)
            for (result in results) {
                assertSame(retained.normalTabs, result.owner)
                val document = requireNotNull(result.document)
                assertEquals(uri, document.uri)
                assertEquals("<p>original</p>", document.loader(app).shouldInterceptRequest(Uri.parse(document.url))!!
                    .data.bufferedReader().readText())
            }
            retained.consumeLocalHtmlOpenResults()
            assertTrue(retained.openingLocalHtmlTabs.isEmpty())
            assertTrue(retained.localHtmlOpenResults.value.isEmpty())
        } finally {
            proceed.countDown()
            controller.pause().stop().destroy()
            app.downloadHandler.closeAndAwait()
        }
    }

    @Test
    @Config(application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class, GeolocationPermissionsShadow::class])
    fun pendingPrivateHtmlOpenCannotReturnIntoANewSession() {
        val app = RuntimeEnvironment.getApplication() as App
        shadowOf(app).grantPermissions(app.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val opening = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val provider = ResourcesProvider(beforeOpen = {
            opening.countDown()
            check(proceed.await(10, TimeUnit.SECONDS))
        })
        provider.attachInfo(app, android.content.pm.ProviderInfo().apply { authority = "html.resources.test" })
        ShadowContentResolver.registerProviderInternal("html.resources.test", provider)
        val controller = Robolectric.buildActivity(SessionHost::class.java).setup()
        val session = ViewModelProvider(controller.get(), ViewModelProvider.AndroidViewModelFactory(app))[BrowserSessionState::class.java]
        try {
            session.beginPrivateSession()
            session.openLocalHtml(DocumentsContract.buildDocumentUri("html.resources.test", "main"))
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(opening.await(5, TimeUnit.SECONDS))
            val job = session.viewModelScope.coroutineContext[Job]!!.children.single()
            session.endPrivateSession()
            awaitMain { !session.privacy.isTransitioning }
            session.beginPrivateSession()
            proceed.countDown()
            awaitMain { job.isCompleted }
            // A cancelled open has a visible outcome but carries no document into the new session.
            val late = session.consumeLocalHtmlOpenResults().single()
            assertNull(late.document)
            assertNull(late.owner)

            session.openLocalHtml(DocumentsContract.buildDocumentUri("html.resources.test", "main"))
            awaitMain { session.localHtmlOpenResults.value.size == 1 }
            assertSame(session.privateTabs, session.localHtmlOpenResults.value.single().owner)
            session.endPrivateSession()
            val queued = session.consumeLocalHtmlOpenResults().single()
            assertNull(queued.document)
            assertNull(queued.owner)

            awaitMain { !session.privacy.isTransitioning }
            val target = session.normalTabs.currentTab!!.id
            session.openLocalHtml(DocumentsContract.buildDocumentUri("html.resources.test", "main"),
                target, userInitiated = false)
            awaitMain { session.localHtmlOpenResults.value.size == 1 }
            session.beginPrivateSession()
            assertTrue(session.consumeLocalHtmlOpenResults().isEmpty())
            assertTrue(session.openingLocalHtmlTabs.isEmpty())
            session.endPrivateSession()
        } finally {
            proceed.countDown()
            controller.pause().stop().destroy()
            app.downloadHandler.closeAndAwait()
        }
    }

    private fun awaitMain(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("Timed out waiting for the session", condition())
    }

    @Test
    @Config(application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
    fun rejectedProviderOperationsReportFailureToTheRetainedSession() {
        val app = RuntimeEnvironment.getApplication() as App
        shadowOf(app).grantPermissions(app.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val controller = Robolectric.buildActivity(SessionHost::class.java).setup()
        val session = ViewModelProvider(controller.get(), ViewModelProvider.AndroidViewModelFactory(app))[BrowserSessionState::class.java]
        val uri = DocumentsContract.buildDocumentUri("html.resources.test", "main")
        val tree = DocumentsContract.buildTreeDocumentUri("html.resources.test", "root")
        var openingFailure: RuntimeException? = null
        var directoryFailure: RuntimeException? = null
        val provider = ResourcesProvider(beforeOpen = { openingFailure?.let { throw it } },
            beforeRootQuery = { directoryFailure?.let { throw it } })
        provider.attachInfo(app, android.content.pm.ProviderInfo().apply { authority = "html.resources.test" })
        ShadowContentResolver.registerProviderInternal("html.resources.test", provider)
        val document = LocalHtmlDocument.open(app, uri)
        session.normalTabs.createTab(document.url)
        session.normalTabs.currentTab!!.localHtml = document
        try {
            for (failure in providerFailures()) {
                openingFailure = failure
                session.openLocalHtml(uri)
                awaitMain { session.localHtmlOpenResults.value.isNotEmpty() }
                assertNull(session.localHtmlOpenResults.value.single().document)
                session.consumeLocalHtmlOpenResults()
                openingFailure = null

                directoryFailure = failure
                session.saveLocalHtmlDirectory(document, tree)
                awaitMain { session.localHtmlDirectoryResult.value != null }
                assertFalse(session.localHtmlDirectoryResult.value!!.saved)
                assertNull(document.resourceTree)
                session.consumeLocalHtmlDirectoryResult()
                directoryFailure = null
            }
        } finally {
            controller.pause().stop().destroy()
            app.downloadHandler.closeAndAwait()
        }
    }

    @Test fun unavailableProviderResourcesReturnMissingWhileCancellationStillPropagates() {
        val context = RuntimeEnvironment.getApplication()
        var openingFailure: RuntimeException? = null
        var listingFailure: RuntimeException? = null
        val provider = ResourcesProvider(beforeOpen = { openingFailure?.let { throw it } },
            beforeChildrenQuery = { listingFailure?.let { throw it } })
        provider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "html.resources.test" })
        ShadowContentResolver.registerProviderInternal("html.resources.test", provider)
        val uri = DocumentsContract.buildDocumentUri("html.resources.test", "main")
        val document = LocalHtmlDocument.open(context, uri)
        document.applyDirectory(DocumentsContract.buildTreeDocumentUri("html.resources.test", "root"), "")
        val loader = document.loader(context)
        val main = Uri.parse(document.url)
        val resource = main.buildUpon().path("/assets/app.js").build()
        for (failure in providerFailures()) {
            openingFailure = failure
            assertEquals(failure.javaClass.simpleName, 404, loader.shouldInterceptRequest(main)!!.statusCode)
            openingFailure = null
            listingFailure = failure
            assertEquals(failure.javaClass.simpleName, 404, loader.shouldInterceptRequest(resource)!!.statusCode)
            listingFailure = null
        }
        val cancelled = kotlinx.coroutines.CancellationException("Document closed")
        openingFailure = cancelled
        assertSame(cancelled, assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            loader.shouldInterceptRequest(main)
        })
        openingFailure = null
        listingFailure = cancelled
        assertSame(cancelled, assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            loader.shouldInterceptRequest(resource)
        })
    }

    @Test fun aBrokenRetainedDirectoryDoesNotPreventOpeningTheSeparatelyGrantedHtml() {
        val context = RuntimeEnvironment.getApplication()
        var listingFailure: RuntimeException? = null
        var queries = 0
        val provider = ResourcesProvider(beforeChildrenQuery = { queries++; listingFailure?.let { throw it } })
        val info = android.content.pm.ProviderInfo().apply {
            authority = "html.resources.test"
            packageName = context.packageName
            name = ResourcesProvider::class.java.name
            applicationInfo = context.applicationInfo
        }
        provider.attachInfo(context, info)
        ShadowContentResolver.registerProviderInternal(info.authority, provider)
        shadowOf(context.packageManager).addResolveInfoForIntent(Intent(DocumentsContract.PROVIDER_INTERFACE),
            android.content.pm.ResolveInfo().apply { providerInfo = info })
        val uri = DocumentsContract.buildDocumentUri(info.authority, "main")
        val tree = DocumentsContract.buildTreeDocumentUri(info.authority, "root")
        // Save a folder for another document, so opening this file must inspect its children.
        LocalHtmlResources.remember(context, DocumentsContract.buildDocumentUri(info.authority, "image"), tree)
        assertTrue(DocumentsContract.isDocumentUri(context, uri))
        assertEquals(tree, LocalHtmlResources.find(context, uri))
        for (failure in providerFailures()) {
            listingFailure = failure
            val previousQueries = queries
            val document = LocalHtmlDocument.open(context, uri)
            assertTrue(queries > previousQueries)
            assertNull(document.resourceTree)
            assertEquals("<p>original</p>", document.loader(context).shouldInterceptRequest(Uri.parse(document.url))!!
                .data.bufferedReader().use { it.readText() })
        }
        val cancelled = kotlinx.coroutines.CancellationException("Opening cancelled")
        listingFailure = cancelled
        assertSame(cancelled, assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            LocalHtmlResources.find(context, uri)
        })
    }

    @Test
    @Config(application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
    fun cancelledProviderCallsDoNotPublishFailureResults() {
        val app = RuntimeEnvironment.getApplication() as App
        shadowOf(app).grantPermissions(app.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val controller = Robolectric.buildActivity(SessionHost::class.java).setup()
        val session = ViewModelProvider(controller.get(), ViewModelProvider.AndroidViewModelFactory(app))[BrowserSessionState::class.java]
        var beforeCall: () -> Unit = {}
        val provider = ResourcesProvider(beforeOpen = { beforeCall() }, beforeRootQuery = { beforeCall() })
        provider.attachInfo(app, android.content.pm.ProviderInfo().apply { authority = "html.resources.test" })
        ShadowContentResolver.registerProviderInternal("html.resources.test", provider)
        val uri = DocumentsContract.buildDocumentUri("html.resources.test", "main")
        val tree = DocumentsContract.buildTreeDocumentUri("html.resources.test", "root")
        val document = LocalHtmlDocument.open(app, uri)
        session.normalTabs.createTab(document.url)
        session.normalTabs.currentTab!!.localHtml = document
        try {
            for (saveDirectory in listOf(false, true)) {
                val entered = CountDownLatch(1)
                val proceed = CountDownLatch(1)
                beforeCall = {
                    entered.countDown()
                    check(proceed.await(5, TimeUnit.SECONDS))
                    throw kotlinx.coroutines.CancellationException("Provider operation cancelled")
                }
                try {
                    if (saveDirectory) session.saveLocalHtmlDirectory(document, tree) else session.openLocalHtml(uri)
                    shadowOf(android.os.Looper.getMainLooper()).idle()
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    val job = session.viewModelScope.coroutineContext[Job]!!.children.single()
                    proceed.countDown()
                    awaitMain { job.isCompleted }
                    assertTrue(job.isCancelled)
                    assertTrue(session.localHtmlOpenResults.value.isEmpty())
                    assertNull(session.localHtmlDirectoryResult.value)
                    assertNull(document.resourceTree)
                } finally { proceed.countDown() }
            }
        } finally {
            controller.pause().stop().destroy()
            app.downloadHandler.closeAndAwait()
        }
    }

    private fun providerFailures(): List<RuntimeException> = listOf(
        IllegalArgumentException("Document removed"), UnsupportedOperationException("Provider unavailable"),
        IllegalStateException("Provider closed"), NullPointerException("Invalid provider response"),
        android.database.sqlite.SQLiteException("Provider database unavailable"),
    )

    @Test
    @Config(application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
    fun directorySaveSurvivesActivityRecreationAndRetainsItsResult() {
        val app = RuntimeEnvironment.getApplication() as App
        shadowOf(app).grantPermissions(app.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val querying = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val provider = ResourcesProvider {
            querying.countDown()
            check(proceed.await(10, TimeUnit.SECONDS))
        }
        provider.attachInfo(app, android.content.pm.ProviderInfo().apply { authority = "html.resources.test" })
        ShadowContentResolver.registerProviderInternal("html.resources.test", provider)
        val controller = Robolectric.buildActivity(SessionHost::class.java).setup()
        val session = ViewModelProvider(controller.get(), ViewModelProvider.AndroidViewModelFactory(app))[BrowserSessionState::class.java]
        val tree = DocumentsContract.buildTreeDocumentUri("html.resources.test", "root")
        val document = LocalHtmlDocument.open(app, DocumentsContract.buildDocumentUri("html.resources.test", "main"))
        session.normalTabs.createTab(document.url)
        session.normalTabs.currentTab!!.localHtml = document
        val sourceTab = session.normalTabs.currentTab!!
        try {
            session.saveLocalHtmlDirectory(document, tree)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(querying.await(5, TimeUnit.SECONDS))
            controller.recreate()
            val retained = ViewModelProvider(controller.get(), ViewModelProvider.AndroidViewModelFactory(app))[BrowserSessionState::class.java]
            assertSame(session, retained)
            assertNull(document.resourceTree)
            session.normalTabs.createTab("https://example.com/other")
            proceed.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (retained.localHtmlDirectoryResult.value == null && System.nanoTime() < deadline) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            val result = requireNotNull(retained.localHtmlDirectoryResult.value)
            assertTrue(result.saved)
            assertSame(document, result.document)
            assertEquals(tree, document.resourceTree)
            assertTrue(sourceTab.reloadOnSelect)
            assertFalse(session.normalTabs.currentTab!!.reloadOnSelect)
            assertEquals(tree, LocalHtmlResources.find(app, document.uri))
            val js = document.loader(app).shouldInterceptRequest(Uri.parse(document.url).buildUpon().path("/assets/app.js").build())!!
            assertEquals("window.ready=true", js.data.bufferedReader().readText())
            retained.consumeLocalHtmlDirectoryResult()
            assertNull(retained.localHtmlDirectoryResult.value)
        } finally {
            proceed.countDown()
            controller.pause().stop().destroy()
            app.downloadHandler.closeAndAwait()
        }
    }

    @Test
    @Config(application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
    fun directoryGrantUpdatesIndependentOpeningsByUriAndReloadsOnlyTheirOwnPages() {
        val app = RuntimeEnvironment.getApplication() as App
        shadowOf(app).grantPermissions(app.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val provider = ResourcesProvider()
        provider.attachInfo(app, android.content.pm.ProviderInfo().apply { authority = "html.resources.test" })
        ShadowContentResolver.registerProviderInternal("html.resources.test", provider)
        val controller = Robolectric.buildActivity(SessionHost::class.java).setup()
        val session = ViewModelProvider(controller.get(), ViewModelProvider.AndroidViewModelFactory(app))[BrowserSessionState::class.java]
        val tree = DocumentsContract.buildTreeDocumentUri("html.resources.test", "root")
        val file = DocumentsContract.buildDocumentUri("html.resources.test", "main")
        fun open(uri: Uri, tabs: com.purebrowser.tabs.TabManager = session.normalTabs): com.purebrowser.tabs.TabState {
            val document = LocalHtmlDocument.open(app, uri)
            tabs.createTab(document.url)
            return tabs.currentTab!!.apply { localHtml = document }
        }
        fun script(document: LocalHtmlDocument) = document.loader(app).shouldInterceptRequest(
            Uri.parse(document.url).buildUpon().path("/assets/app.js").build(),
        )!!
        try {
            val source = open(file)
            val first = requireNotNull(source.localHtml)
            val second = open(file.buildUpon().scheme("CONTENT").build())
            val otherOpening = requireNotNull(second.localHtml)
            second.url += "#section"
            val navigated = open(file).apply { url = "https://example.org/" }
            val privateOpening = open(file, session.privateTabs)
            val otherFile = open(DocumentsContract.buildDocumentUri("html.resources.test", "other-file"))
            assertNotEquals(first.url, otherOpening.url)
            assertEquals(first.name, otherFile.localHtml!!.name)
            assertEquals(404, script(otherOpening).statusCode)
            assertNotNull(otherOpening.needsDirectory.value)
            assertEquals(404, script(first).statusCode)
            first.directoryPrompted = true
            session.pendingLocalHtmlDirectory = first
            session.saveLocalHtmlDirectory(first, tree)
            awaitMain { session.localHtmlDirectoryResult.value != null }
            assertTrue(session.localHtmlDirectoryResult.value!!.saved)
            assertNull(session.pendingLocalHtmlDirectory)
            for (tab in listOf(source, second, navigated, privateOpening)) {
                val document = requireNotNull(tab.localHtml)
                assertEquals(tree, document.resourceTree)
                assertNull(document.needsDirectory.value)
                assertEquals("window.ready=true", script(document).data.bufferedReader().use { it.readText() })
                assertEquals(tab !== navigated, tab.reloadOnSelect)
            }
            assertNull(otherFile.localHtml!!.resourceTree)
            assertFalse(otherFile.reloadOnSelect)
            assertEquals(404, script(otherFile.localHtml!!).statusCode)
            assertNotNull(otherFile.localHtml!!.needsDirectory.value)
            // Only the instance that actually showed the prompt has spent its one-shot prompt.
            assertFalse(otherOpening.directoryPrompted)
            app.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val reopened = LocalHtmlDocument.open(app, file)
            assertEquals(404, script(reopened).statusCode)
            assertNotNull(reopened.needsDirectory.value)
        } finally {
            controller.pause().stop().destroy()
            app.downloadHandler.closeAndAwait()
        }
    }

    @Test fun explicitlyChosenFolderServesNestedResourcesAndPersistsWithoutWideningFileAccess() {
        val context = RuntimeEnvironment.getApplication()
        // Robolectric's API 29 MIME map starts empty; real Android registers these types.
        org.robolectric.Shadows.shadowOf(android.webkit.MimeTypeMap.getSingleton()).apply {
            addExtensionMimeTypeMapping("css", "text/css")
            addExtensionMimeTypeMapping("svg", "image/svg+xml")
        }
        val provider = ResourcesProvider()
        provider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "html.resources.test" })
        ShadowContentResolver.registerProviderInternal("html.resources.test", provider)
        val tree = DocumentsContract.buildTreeDocumentUri("html.resources.test", "root")
        val main = DocumentsContract.buildDocumentUri("html.resources.test", "main")
        val document = LocalHtmlDocument.open(context, main)
        val loader = document.loader(context)
        fun response(path: String) = loader.shouldInterceptRequest(Uri.parse(document.url).buildUpon().encodedPath(path).build())!!
        assertNull(document.needsDirectory.value)
        assertEquals(404, response("/favicon.ico").statusCode)
        assertNull(document.needsDirectory.value)
        assertEquals(404, response("/assets/theme.css").statusCode)
        assertEquals("assets/theme.css", document.needsDirectory.value)
        val wrong = DocumentsContract.buildTreeDocumentUri("html.resources.test", "other")
        org.junit.Assert.assertThrows(java.io.IOException::class.java) { document.rememberDirectory(context, wrong) }
        assertNull(LocalHtmlResources.find(context, main))
        val dir = document.rememberDirectory(context, tree)
        assertEquals("", dir)
        document.applyDirectory(tree, dir)
        assertEquals("/index.html", Uri.parse(document.url).path)
        assertEquals(tree, document.resourceTree)
        assertEquals("", document.relativeDir)
        val css = response("/assets/theme.css")
        assertEquals("text/css", css.mimeType)
        assertEquals("application/octet-stream", response("/css").mimeType)
        assertEquals("p{color:green}", css.data.bufferedReader().readText())
        assertEquals("window.ready=true", response("/assets/app.js").data.bufferedReader().readText())
        assertEquals("image/svg+xml", response("/image.svg").mimeType)
        assertEquals("space 中文", response("/assets/a%20b.txt").data.bufferedReader().readText())
        for (path in listOf("/../outside.txt", "/assets/%2e%2e/outside.txt", "/assets/missing.css", "/assets%5coutside.txt", "/css/child.txt")) {
            assertEquals(path, 404, response(path).statusCode)
        }
        assertEquals(tree, LocalHtmlDocument.open(context, main).resourceTree)
        assertEquals(setOf(tree.toString()), LocalHtmlResources.retainedTrees(context))
        org.robolectric.Shadows.shadowOf(context).grantPermissions(context.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val downloads = com.purebrowser.download.DownloadHandler(context)
        try {
            downloads.releaseUnusedDirectoryGrants()
            assertTrue(context.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission })
        } finally { downloads.closeAndAwait() }
        context.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val reopened = LocalHtmlDocument.open(context, main)
        assertNull(reopened.resourceTree)
        assertEquals(404, reopened.loader(context)
            .shouldInterceptRequest(Uri.parse(reopened.url).buildUpon().path("/assets/theme.css").build())!!.statusCode)
    }

    @Test fun replacingAFolderKeepsOnlyTheNewGrantAndTheFilesStillUsingIt() {
        val context = RuntimeEnvironment.getApplication()
        val provider = ResourcesProvider()
        provider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "html.resources.test" })
        ShadowContentResolver.registerProviderInternal("html.resources.test", provider)
        shadowOf(context).grantPermissions(context.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val tree = DocumentsContract.buildTreeDocumentUri("html.resources.test", "root")
        val other = DocumentsContract.buildTreeDocumentUri("html.resources.test", "assets")
        val main = Uri.parse("content://html.resources.test/main")
        val second = Uri.parse("content://html.resources.test/image")
        shadowOf(context).grantPermissions(context.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val downloads = com.purebrowser.download.DownloadHandler(context)
        try {
            LocalHtmlResources.remember(context, main, tree)
            LocalHtmlResources.remember(context, second, tree)
            assertEquals(setOf(tree.toString()), LocalHtmlResources.retainedTrees(context))
            // Changing one file's folder keeps the other file's binding to the first tree.
            LocalHtmlResources.remember(context, main, other)
            assertEquals(setOf(tree.toString(), other.toString()), LocalHtmlResources.retainedTrees(context))
            downloads.releaseUnusedDirectoryGrants()
            assertTrue(context.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission })
            // Changing the last file using the first tree releases that folder too.
            LocalHtmlResources.remember(context, second, other)
            assertEquals(setOf(other.toString()), LocalHtmlResources.retainedTrees(context))
            downloads.releaseUnusedDirectoryGrants()
            assertFalse(context.contentResolver.persistedUriPermissions.any { it.uri == tree })
            assertTrue(context.contentResolver.persistedUriPermissions.any { it.uri == other && it.isReadPermission })
        } finally { downloads.closeAndAwait() }
    }

    @Test fun revokedFolderBindingsAreForgottenButAnUnavailableProviderIsNotRevocation() {
        val context = RuntimeEnvironment.getApplication()
        val provider = ResourcesProvider()
        provider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "html.resources.test" })
        ShadowContentResolver.registerProviderInternal("html.resources.test", provider)
        val tree = DocumentsContract.buildTreeDocumentUri("html.resources.test", "root")
        val main = Uri.parse("content://html.resources.test/main")
        shadowOf(context).grantPermissions(context.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val downloads = com.purebrowser.download.DownloadHandler(context)
        try {
            LocalHtmlResources.remember(context, main, tree)
            val prefs = context.getSharedPreferences("local_html_resources", 0)
            // While the persisted grant exists a failing provider query changes nothing.
            val failing = object : ContentProvider() {
                override fun onCreate() = true
                override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? =
                    throw IllegalStateException("provider temporarily unavailable")
                override fun getType(uri: Uri): String? = null
                override fun insert(uri: Uri, values: ContentValues?): Uri? = null
                override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
                override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
            }
            failing.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "html.resources.test" })
            downloads.releaseUnusedDirectoryGrants()
            assertTrue(prefs.all.isNotEmpty())
            assertEquals(setOf(tree.toString()), LocalHtmlResources.retainedTrees(context))
            assertNotNull(LocalHtmlResources.find(context, main))

            // System revocation is separate from a provider failure and clears both mappings.
            context.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            downloads.releaseUnusedDirectoryGrants()
            assertTrue(LocalHtmlResources.retainedTrees(context).isEmpty())
            assertNull(prefs.getString("file:$main", null))
            assertFalse(prefs.all.keys.any { it.startsWith("tree:") || it.startsWith("file:") })
        } finally { downloads.closeAndAwait() }
    }

    @Test fun parentDirectoryReferencesRequireParentTreeAndRemapDocumentPath() {
        val context = RuntimeEnvironment.getApplication()
        val files = mapOf(
            "page" to ("index.html" to "<link href=../common/style.css><script src=./local.js></script>"),
            "local-js" to ("local.js" to "window.local=1"),
            "parent-css" to ("style.css" to "body{color:blue}"),
        )
        val children = mapOf(
            "project" to listOf("pages", "common"),
            "pages" to listOf("page", "local-js"),
            "common" to listOf("parent-css"),
        )
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "application/octet-stream"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor {
                val columns = projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val id = DocumentsContract.getDocumentId(uri)
                val ids = if (uri.lastPathSegment == "children") children[id].orEmpty() else listOf(id)
                return MatrixCursor(columns).apply {
                    for (entry in ids) addRow(columns.map { col ->
                        val value: Any? = when (col) {
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID -> entry
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME -> files[entry]?.first ?: entry
                            DocumentsContract.Document.COLUMN_MIME_TYPE ->
                                if (entry in children) DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream"
                            DocumentsContract.Document.COLUMN_SIZE -> files[entry]?.second?.toByteArray()?.size?.toLong()
                            else -> null
                        }
                        value
                    }.toTypedArray())
                }
            }
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                val id = DocumentsContract.getDocumentId(uri)
                val file = File(context.cacheDir, "parent-resource-$id")
                file.writeText(files.getValue(id).second)
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Read only")
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("Read only")
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("Read only")
        }
        val info = android.content.pm.ProviderInfo().apply {
            authority = "html.parent.test"
            packageName = context.packageName
            name = provider.javaClass.name
            applicationInfo = context.applicationInfo
        }
        provider.attachInfo(context, info)
        ShadowContentResolver.registerProviderInternal(info.authority, provider)
        shadowOf(context.packageManager).addResolveInfoForIntent(Intent(DocumentsContract.PROVIDER_INTERFACE),
            android.content.pm.ResolveInfo().apply { providerInfo = info })

        val pageUri = DocumentsContract.buildDocumentUri(info.authority, "page")
        val shallowTree = DocumentsContract.buildTreeDocumentUri(info.authority, "pages")
        val projectTree = DocumentsContract.buildTreeDocumentUri(info.authority, "project")
        val document = LocalHtmlDocument.open(context, pageUri)
        val loader = document.loader(context)

        // Resolve "../common/style.css" against the probe URL.
        val parentProbe = Uri.parse(document.url).resolve("../common/style.css")
        assertEquals(404, loader.shouldInterceptRequest(parentProbe)!!.statusCode)
        assertEquals("common/style.css", document.needsDirectory.value)
        assertEquals(1, document.neededUpLevels.value)

        // Selecting the shallow "pages" folder fails with TOO_SHALLOW.
        val err = assertThrows(LocalHtmlDocument.DirectoryException::class.java) {
            document.rememberDirectory(context, shallowTree)
        }
        assertEquals(LocalHtmlDocument.DirectoryFailure.TOO_SHALLOW, err.failure)

        // Selecting the parent "project" folder succeeds and remaps the document to /pages/index.html.
        val staleProbeUrl = Uri.parse(document.url)
        val dir = document.rememberDirectory(context, projectTree)
        assertEquals("pages", dir)
        document.applyDirectory(projectTree, dir)
        assertEquals("/pages/index.html", Uri.parse(document.url).path)
        assertEquals(1, document.neededUpLevels.value)
        assertNull(document.needsDirectory.value)

        // Replacing with a shallower folder still enforces TOO_SHALLOW.
        val replaceErr = assertThrows(LocalHtmlDocument.DirectoryException::class.java) {
            document.rememberDirectory(context, shallowTree)
        }
        assertEquals(LocalHtmlDocument.DirectoryFailure.TOO_SHALLOW, replaceErr.failure)

        // Stale probe history entries still resolve to the remapped document.
        val staleResponse = loader.shouldInterceptRequest(staleProbeUrl)!!
        assertEquals("text/html", staleResponse.mimeType)
        assertTrue(staleResponse.data.bufferedReader().readText().contains("../common/style.css"))

        val siblingJs = loader.shouldInterceptRequest(Uri.parse(document.url).resolve("./local.js"))!!
        assertEquals("window.local=1", siblingJs.data.bufferedReader().readText())
        val parentCss = loader.shouldInterceptRequest(Uri.parse(document.url).resolve("../common/style.css"))!!
        assertEquals("body{color:blue}", parentCss.data.bufferedReader().readText())
        val outside = loader.shouldInterceptRequest(Uri.parse(document.url).buildUpon().encodedPath("/../outside.txt").build())!!
        assertEquals(404, outside.statusCode)

        val reopened = LocalHtmlDocument.open(context, pageUri)
        assertEquals("pages", reopened.relativeDir)
        assertEquals("/pages/index.html", Uri.parse(reopened.url).path)
    }

    @Test fun nonDocumentMediaUriLocatesHtmlByFingerprintAndPersistsRelativeDirectory() {
        val context = RuntimeEnvironment.getApplication()
        val htmlContent = "<html><body><p>media-doc</p></body></html>"
        val files = mapOf(
            "decoy" to ("index.html" to "<html><body><p>different</p></body></html>"),
            "target" to ("index.html" to htmlContent),
        )
        val children = mapOf(
            "root" to listOf("decoy", "sub"),
            "sub" to listOf("target"),
        )
        val treeProvider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "application/octet-stream"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor {
                val columns = projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val id = DocumentsContract.getDocumentId(uri)
                val ids = if (uri.lastPathSegment == "children") children[id].orEmpty() else listOf(id)
                return MatrixCursor(columns).apply {
                    for (entry in ids) addRow(columns.map { col ->
                        val value: Any? = when (col) {
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID -> entry
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME -> files[entry]?.first ?: entry
                            DocumentsContract.Document.COLUMN_MIME_TYPE ->
                                if (entry in children) DocumentsContract.Document.MIME_TYPE_DIR else "text/html"
                            DocumentsContract.Document.COLUMN_SIZE -> files[entry]?.second?.toByteArray()?.size?.toLong()
                            else -> null
                        }
                        value
                    }.toTypedArray())
                }
            }
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                val id = DocumentsContract.getDocumentId(uri)
                val file = File(context.cacheDir, "media-tree-$id")
                file.writeText(files.getValue(id).second)
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Read only")
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("Read only")
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("Read only")
        }
        treeProvider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "html.media.tree" })
        ShadowContentResolver.registerProviderInternal("html.media.tree", treeProvider)

        val mediaUri = Uri.parse("content://media/external/file/123")
        val mediaProvider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "text/html"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor =
                throw SecurityException("Metadata hidden")
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                val file = File(context.cacheDir, "media-source-123.html")
                file.writeText(htmlContent)
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Read only")
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("Read only")
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("Read only")
        }
        mediaProvider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "media" })
        ShadowContentResolver.registerProviderInternal("media", mediaProvider)

        val tree = DocumentsContract.buildTreeDocumentUri("html.media.tree", "root")
        val document = LocalHtmlDocument.open(context, mediaUri)
        val dir = document.rememberDirectory(context, tree)
        assertEquals("sub", dir)

        val saved = LocalHtmlResources.findDirectory(context, mediaUri)
        assertEquals(tree, saved?.tree)
        assertEquals("sub", saved?.relativeDir)

        val reopened = LocalHtmlDocument.open(context, mediaUri)
        assertEquals(tree, reopened.resourceTree)
        assertEquals("sub", reopened.relativeDir)
        assertEquals("/sub/index.html", Uri.parse(reopened.url).path)
    }

    @Test fun resolveFallsBackToCaseInsensitiveMatch() {
        val context = RuntimeEnvironment.getApplication()
        val provider = ResourcesProvider()
        provider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "html.resources.test" })
        ShadowContentResolver.registerProviderInternal("html.resources.test", provider)
        val tree = DocumentsContract.buildTreeDocumentUri("html.resources.test", "root")
        val resolved = LocalHtmlResources.resolve(context, tree, "ASSETS/Theme.CSS")
        assertNotNull(resolved)
        assertEquals("css", DocumentsContract.getDocumentId(resolved))
        assertNull(LocalHtmlResources.resolve(context, tree, "CSS/Child.TXT"))
    }

    @Test fun parentReferencesReachFiveLevelsByDocumentIdAndFingerprint() {
        val context = RuntimeEnvironment.getApplication()
        val files = mapOf("page" to ("index.html" to "<p>deep</p>"))
        val children = mapOf(
            "root" to listOf("d1"),
            "d1" to listOf("d2"),
            "d2" to listOf("d3"),
            "d3" to listOf("d4"),
            "d4" to listOf("d5"),
            "d5" to listOf("page"),
        )
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "application/octet-stream"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor {
                val columns = projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val id = DocumentsContract.getDocumentId(uri)
                val ids = if (uri.lastPathSegment == "children") children[id].orEmpty() else listOf(id)
                return MatrixCursor(columns).apply {
                    for (entry in ids) addRow(columns.map { col ->
                        val value: Any? = when (col) {
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID -> entry
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME -> files[entry]?.first ?: entry
                            DocumentsContract.Document.COLUMN_MIME_TYPE ->
                                if (entry in children) DocumentsContract.Document.MIME_TYPE_DIR else "text/html"
                            else -> null
                        }
                        value
                    }.toTypedArray())
                }
            }
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                val file = File(context.cacheDir, "deep-page.html")
                file.writeText(files.getValue("page").second)
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Read only")
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("Read only")
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("Read only")
        }
        val info = android.content.pm.ProviderInfo().apply {
            authority = "html.deep.test"
            packageName = context.packageName
            name = provider.javaClass.name
            applicationInfo = context.applicationInfo
        }
        provider.attachInfo(context, info)
        ShadowContentResolver.registerProviderInternal(info.authority, provider)
        shadowOf(context.packageManager).addResolveInfoForIntent(Intent(DocumentsContract.PROVIDER_INTERFACE),
            android.content.pm.ResolveInfo().apply { providerInfo = info })

        val pageUri = DocumentsContract.buildDocumentUri(info.authority, "page")
        val sameNamedDoc = LocalHtmlDocument.open(context, pageUri)
        sameNamedDoc.loader(context).shouldInterceptRequest(Uri.parse(sameNamedDoc.url).resolve("../index.html"))
        assertEquals("index.html", sameNamedDoc.needsDirectory.value)
        assertEquals(1, sameNamedDoc.neededUpLevels.value)

        val deepDoc = LocalHtmlDocument.open(context, pageUri)
        deepDoc.loader(context).shouldInterceptRequest(Uri.parse(deepDoc.url).resolve("../../../../shared.css"))
        assertEquals("shared.css", deepDoc.needsDirectory.value)
        assertEquals(4, deepDoc.neededUpLevels.value)

        deepDoc.loader(context).shouldInterceptRequest(Uri.parse(deepDoc.url).resolve("../../../../../shared.css"))
        assertEquals(5, deepDoc.neededUpLevels.value)
        val shallowTree = DocumentsContract.buildTreeDocumentUri(info.authority, "d1")
        val err = assertThrows(LocalHtmlDocument.DirectoryException::class.java) {
            deepDoc.rememberDirectory(context, shallowTree)
        }
        assertEquals(LocalHtmlDocument.DirectoryFailure.TOO_SHALLOW, err.failure)
        val tree = DocumentsContract.buildTreeDocumentUri(info.authority, "root")
        val expected = "d1/d2/d3/d4/d5"
        assertEquals(expected, deepDoc.rememberDirectory(context, tree))
        val plainUri = Uri.parse("content://html.deep.test/file/index.html")
        assertEquals(expected, LocalHtmlResources.locateFile(context, tree, plainUri, "index.html"))
    }

    @Test fun cyclicTreeStillLocatesFileAndDoesNotSkipZeroSizeCandidate() {
        val context = RuntimeEnvironment.getApplication()
        val htmlContent = "<html><body>cyclic</body></html>"
        val children = mapOf(
            "root" to listOf("loop", "sub"),
            "loop" to listOf("root"),
            "sub" to listOf("target"),
        )
        var queriedLoop = 0
        val treeProvider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "application/octet-stream"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor {
                val columns = projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val id = DocumentsContract.getDocumentId(uri)
                if (id == "loop") queriedLoop++
                val ids = if (uri.lastPathSegment == "children") children[id].orEmpty() else listOf(id)
                return MatrixCursor(columns).apply {
                    for (entry in ids) addRow(columns.map { col ->
                        val value: Any? = when (col) {
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID -> entry
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME -> if (entry == "target") "index.html" else entry
                            DocumentsContract.Document.COLUMN_MIME_TYPE ->
                                if (entry in children) DocumentsContract.Document.MIME_TYPE_DIR else "text/html"
                            DocumentsContract.Document.COLUMN_SIZE -> if (entry == "target") 0L else null
                            else -> null
                        }
                        value
                    }.toTypedArray())
                }
            }
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                val file = File(context.cacheDir, "cyclic-target.html")
                file.writeText(htmlContent)
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Read only")
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("Read only")
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("Read only")
        }
        treeProvider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "html.cyclic.tree" })
        ShadowContentResolver.registerProviderInternal("html.cyclic.tree", treeProvider)

        val mediaUri = Uri.parse("content://media.cyclic/external/file/9")
        val mediaProvider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "text/html"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? = null
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                val file = File(context.cacheDir, "cyclic-source.html")
                file.writeText(htmlContent)
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Read only")
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("Read only")
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("Read only")
        }
        mediaProvider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "media.cyclic" })
        ShadowContentResolver.registerProviderInternal("media.cyclic", mediaProvider)

        val tree = DocumentsContract.buildTreeDocumentUri("html.cyclic.tree", "root")
        val found = LocalHtmlResources.locateFile(context, tree, mediaUri, "index.html")
        assertEquals("sub", found)
        assertEquals(1, queriedLoop)
    }

    @Test
    @Config(application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
    fun saveLocalHtmlDirectoryRemapsSameOriginOtherPageUrl() {
        val app = RuntimeEnvironment.getApplication() as App
        shadowOf(app).grantPermissions(app.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val files = mapOf("page" to ("index.html" to "<a href=other.html>other</a>"))
        val children = mapOf("project" to listOf("pages"), "pages" to listOf("page"))
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "text/html"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor {
                val columns = projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val id = DocumentsContract.getDocumentId(uri)
                val ids = if (uri.lastPathSegment == "children") children[id].orEmpty() else listOf(id)
                return MatrixCursor(columns).apply {
                    for (entry in ids) addRow(columns.map { col ->
                        val value: Any? = when (col) {
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID -> entry
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME -> files[entry]?.first ?: entry
                            DocumentsContract.Document.COLUMN_MIME_TYPE ->
                                if (entry in children) DocumentsContract.Document.MIME_TYPE_DIR else "text/html"
                            else -> null
                        }
                        value
                    }.toTypedArray())
                }
            }
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                val file = File(app.cacheDir, "remap-page.html")
                file.writeText(files.getValue("page").second)
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Read only")
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("Read only")
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("Read only")
        }
        val info = android.content.pm.ProviderInfo().apply {
            authority = "html.remap.test"
            packageName = app.packageName
            name = provider.javaClass.name
            applicationInfo = app.applicationInfo
        }
        provider.attachInfo(app, info)
        ShadowContentResolver.registerProviderInternal(info.authority, provider)
        shadowOf(app.packageManager).addResolveInfoForIntent(Intent(DocumentsContract.PROVIDER_INTERFACE),
            android.content.pm.ResolveInfo().apply { providerInfo = info })

        val controller = Robolectric.buildActivity(SessionHost::class.java).setup()
        val session = ViewModelProvider(controller.get(), ViewModelProvider.AndroidViewModelFactory(app))[BrowserSessionState::class.java]
        val pageUri = DocumentsContract.buildDocumentUri(info.authority, "page")
        val projectTree = DocumentsContract.buildTreeDocumentUri(info.authority, "project")
        try {
            val document = LocalHtmlDocument.open(app, pageUri)
            val otherProbeUrl = Uri.parse(document.url).resolve("other.html?tab=1#top").toString()
            session.normalTabs.createTab(otherProbeUrl)
            val tab = session.normalTabs.currentTab!!.apply { localHtml = document }
            session.saveLocalHtmlDirectory(document, projectTree)
            awaitMain { session.localHtmlDirectoryResult.value != null }
            assertTrue(session.localHtmlDirectoryResult.value!!.saved)
            assertEquals("https://${document.host}/pages/other.html?tab=1#top", tab.url)
            assertTrue(tab.reloadOnSelect)
        } finally {
            controller.pause().stop().destroy()
            app.downloadHandler.closeAndAwait()
        }
    }

    @Test
    @Config(application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
    fun h3RemapUrlWhenSwitchingToHigherAncestorAndFallbackWhenUnmappable() {
        val app = RuntimeEnvironment.getApplication() as App
        shadowOf(app).grantPermissions(app.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val files = mapOf("page" to ("index.html" to "<a href=../common/guide.html>guide</a>"))
        val children = mapOf(
            "workspace" to listOf("project"),
            "project" to listOf("pages", "common"),
            "pages" to listOf("page"),
            "common" to emptyList(),
        )
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "text/html"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor {
                val columns = projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val id = DocumentsContract.getDocumentId(uri)
                val ids = if (uri.lastPathSegment == "children") children[id].orEmpty() else listOf(id)
                return MatrixCursor(columns).apply {
                    for (entry in ids) addRow(columns.map { col ->
                        val value: Any? = when (col) {
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID -> entry
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME -> files[entry]?.first ?: entry
                            DocumentsContract.Document.COLUMN_MIME_TYPE ->
                                if (entry in children) DocumentsContract.Document.MIME_TYPE_DIR else "text/html"
                            else -> null
                        }
                        value
                    }.toTypedArray())
                }
            }
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                val file = File(app.cacheDir, "h3-page.html")
                file.writeText(files.getValue("page").second)
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Read only")
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("Read only")
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("Read only")
        }
        val info = android.content.pm.ProviderInfo().apply {
            authority = "html.h3.test"
            packageName = app.packageName
            name = provider.javaClass.name
            applicationInfo = app.applicationInfo
        }
        provider.attachInfo(app, info)
        ShadowContentResolver.registerProviderInternal(info.authority, provider)
        shadowOf(app.packageManager).addResolveInfoForIntent(Intent(DocumentsContract.PROVIDER_INTERFACE),
            android.content.pm.ResolveInfo().apply { providerInfo = info })

        val controller = Robolectric.buildActivity(SessionHost::class.java).setup()
        val session = ViewModelProvider(controller.get(), ViewModelProvider.AndroidViewModelFactory(app))[BrowserSessionState::class.java]
        val pageUri = DocumentsContract.buildDocumentUri(info.authority, "page")
        val projectTree = DocumentsContract.buildTreeDocumentUri(info.authority, "project")
        val workspaceTree = DocumentsContract.buildTreeDocumentUri(info.authority, "workspace")
        val pagesTree = DocumentsContract.buildTreeDocumentUri(info.authority, "pages")
        try {
            val document = LocalHtmlDocument.open(app, pageUri)
            document.applyDirectory(projectTree, "pages")
            val siblingUrl = "https://${document.host}/common/guide.html?v=2#sec"
            session.normalTabs.createTab(siblingUrl)
            val tab = session.normalTabs.currentTab!!.apply { localHtml = document }
            session.normalTabs.createTab()
            tab.savedState = android.os.Bundle()
            tab.thumbnail = android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)

            // Enlarge from "project" to "workspace": sibling path must shift by the new prefix.
            session.saveLocalHtmlDirectory(document, workspaceTree)
            awaitMain { session.localHtmlDirectoryResult.value != null }
            assertNull(tab.savedState)
            assertNull(tab.thumbnail)
            val stale = android.webkit.WebView(controller.get())
            try {
                stale.loadUrl(siblingUrl)
                assertEquals(siblingUrl, stale.url)
                session.normalTabs.saveState(tab, stale)
                session.normalTabs.refreshMetadata(tab, stale)
                assertNull(tab.savedState)
            } finally { stale.destroy() }
            assertEquals("https://${document.host}/project/common/guide.html?v=2#sec", tab.url)
            session.consumeLocalHtmlDirectoryResult()

            // Shrink to "pages": "/project/common/guide.html" is outside "pages" and must fall back to document.url.
            tab.savedState = android.os.Bundle()
            session.saveLocalHtmlDirectory(document, pagesTree)
            awaitMain { session.localHtmlDirectoryResult.value != null }
            assertEquals(document.url, tab.url)
            assertNull(tab.savedState)
        } finally {
            controller.pause().stop().destroy()
            app.downloadHandler.closeAndAwait()
        }
    }

    @Test fun h4FingerprintScanRespectsCandidateCountBudget() {
        val context = RuntimeEnvironment.getApplication()
        var opens = 0
        val count = 120
        val ids = (1..count).map { "f$it" }
        val treeProvider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "text/html"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor {
                val columns = projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val id = DocumentsContract.getDocumentId(uri)
                val rows = if (uri.lastPathSegment == "children" && id == "root") ids else listOf(id)
                return MatrixCursor(columns).apply {
                    for (entry in rows) addRow(columns.map { col ->
                        val value: Any? = when (col) {
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID -> entry
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME -> "index.html"
                            DocumentsContract.Document.COLUMN_MIME_TYPE ->
                                if (entry == "root") DocumentsContract.Document.MIME_TYPE_DIR else "text/html"
                            DocumentsContract.Document.COLUMN_SIZE -> 12L
                            else -> null
                        }
                        value
                    }.toTypedArray())
                }
            }
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                opens++
                val file = File(context.cacheDir, "h4-decoy.html")
                file.writeText("0123456789ab")
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Read only")
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("Read only")
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("Read only")
        }
        treeProvider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "html.h4.tree" })
        ShadowContentResolver.registerProviderInternal("html.h4.tree", treeProvider)

        val mediaUri = Uri.parse("content://media.h4/external/file/1")
        val mediaProvider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "text/html"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? = null
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                val file = File(context.cacheDir, "h4-target.html")
                file.writeText("TARGET_DATA!")
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Read only")
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("Read only")
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("Read only")
        }
        mediaProvider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "media.h4" })
        ShadowContentResolver.registerProviderInternal("media.h4", mediaProvider)

        val tree = DocumentsContract.buildTreeDocumentUri("html.h4.tree", "root")
        assertNull(LocalHtmlResources.locateFile(context, tree, mediaUri, "index.html"))
        assertTrue("Expected bounded candidate opens (<= 64), got $opens", opens <= 64)
    }

    @Test
    @Config(application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
    fun pinnedSameDirectorySubpageRoundTripsAndRestoresOrFallsBackWhenUnavailable() {
        val app = RuntimeEnvironment.getApplication() as App
        shadowOf(app).grantPermissions(app.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val provider = ResourcesProvider()
        provider.attachInfo(app, android.content.pm.ProviderInfo().apply { authority = "html.subpage.test" })
        ShadowContentResolver.registerProviderInternal("html.subpage.test", provider)
        val entryUri = DocumentsContract.buildDocumentUri("html.subpage.test", "main")
        val tree = DocumentsContract.buildTreeDocumentUri("html.subpage.test", "root")
        val document = LocalHtmlDocument.open(app, entryUri)
        val located = document.rememberDirectory(app, tree)
        document.applyDirectory(tree, located)

        // Navigating to a sibling file inside the granted folder preserves pin metadata on cold start.
        val subpageUrl = document.subpageUrl("assets/a b.txt")!!
        assertEquals("assets/a b.txt", document.subpagePath(subpageUrl))
        assertNull(document.subpagePath(document.url))

        val prefsName = "pinned_subpage_test"
        app.getSharedPreferences(prefsName, android.content.Context.MODE_PRIVATE).edit().clear().commit()
        val original = com.purebrowser.tabs.TabManager()
        val restored = com.purebrowser.tabs.TabManager()
        val controller = Robolectric.buildActivity(SessionHost::class.java).setup()
        val session = ViewModelProvider(controller.get(), ViewModelProvider.AndroidViewModelFactory(app))[BrowserSessionState::class.java]
        try {
            val tabId = original.currentTab!!.id
            original.currentTab!!.apply {
                localHtml = document
                url = subpageUrl
                title = "a b.txt"
            }
            assertTrue(original.setPinned(0, true))
            val captured = original.captureMetadata()
            assertEquals(1, captured.localHtmlPins.size)
            assertEquals(entryUri, captured.localHtmlPins.single().uri)
            assertEquals("assets/a b.txt", captured.localHtmlPins.single().subpagePath)
            // Exported backup snapshot still omits local file paths.
            val exported = original.snapshotMetadata().getString("tabs").orEmpty()
            assertFalse(exported.contains("assets/a"))
            assertFalse(exported.contains("content://"))

            kotlinx.coroutines.runBlocking {
                original.saveMetadata(app, prefsName).join()
                assertTrue(restored.restoreMetadata(app, prefsName))
            }
            val restoredTab = restored.tabs.single()
            assertEquals(tabId, restoredTab.id)
            assertTrue(restoredTab.pinned)
            assertEquals(entryUri, restoredTab.localDocumentUri)
            assertEquals("assets/a b.txt", restoredTab.localSubpagePath)
            assertEquals("a b.txt", restoredTab.title)

            // Valid subpage restores via sessionState.openLocalHtml and serves subpage content.
            session.openLocalHtml(entryUri, tabId, userInitiated = false, subpagePath = restoredTab.localSubpagePath)
            awaitMain { session.localHtmlOpenResults.value.size == 1 }
            val ok = session.consumeLocalHtmlOpenResults().single()
            assertNotNull(ok.document)
            assertEquals("assets/a b.txt", ok.subpagePath)
            val reopenedUrl = ok.document!!.subpageUrl(ok.subpagePath!!)!!
            val response = ok.document!!.loader(app).shouldInterceptRequest(Uri.parse(reopenedUrl))!!
            assertEquals("space 中文", response.data.readBytes().toString(Charsets.UTF_8))

            // Missing subpage fails auto-restore cleanly so the tab stays on the reselect card.
            session.openLocalHtml(entryUri, tabId, userInitiated = false, subpagePath = "assets/deleted.html")
            awaitMain { session.localHtmlOpenResults.value.size == 1 }
            val missing = session.consumeLocalHtmlOpenResults().single()
            assertNull(missing.document)
        } finally {
            original.cleanup()
            restored.cleanup()
            controller.pause().stop().destroy()
            app.downloadHandler.closeAndAwait()
        }
    }

    private fun Uri.resolve(relative: String): Uri = Uri.parse(java.net.URI(toString()).resolve(relative).toString())

    internal class ResourcesProvider(private val beforeOpen: () -> Unit = {}, private val beforeChildrenQuery: () -> Unit = {},
        private val beforeRootQuery: () -> Unit = {}) : ContentProvider() {
        private val files = mapOf("main" to ("index.html" to "<p>original</p>"),
            "other-file" to ("index.html" to "<p>other</p>"),
            "css" to ("theme.css" to "p{color:green}"), "js" to ("app.js" to "window.ready=true"),
            "image" to ("image.svg" to "<svg/>"), "space" to ("a b.txt" to "space 中文"),
            "extensionless" to ("css" to "plain data"))
        private val children = mapOf("root" to listOf("main", "assets", "image", "extensionless"), "assets" to listOf("css", "js", "space"))
        override fun onCreate() = true
        override fun getType(uri: Uri) = "application/octet-stream"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor {
            val columns = projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val id = DocumentsContract.getDocumentId(uri)
            if (id == "root" && uri.lastPathSegment != "children") beforeRootQuery()
            if (uri.lastPathSegment == "children") beforeChildrenQuery()
            val ids = if (uri.lastPathSegment == "children") children[id].orEmpty() else listOf(id)
            return MatrixCursor(columns).apply {
                for (entry in ids) addRow(columns.map { column -> when (column) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> entry
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> files[entry]?.first ?: entry
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> if (entry in children) DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream"
                    else -> null
                } }.toTypedArray())
            }
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            beforeOpen()
            val id = DocumentsContract.getDocumentId(uri)
            val file = File(RuntimeEnvironment.getApplication().cacheDir, "resource-$id")
            file.writeText(files.getValue(id).second)
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Read only")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("Read only")
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("Read only")
    }
}
