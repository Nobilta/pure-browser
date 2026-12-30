package com.purebrowser.download

import android.app.Application
import android.content.Context
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.first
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
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/**
 * Dedup semantics of the confirmation gate: one dialog per identity, a prompt before a
 * second copy of an unfinished task, and bounded interception for everything else.
 * A slow local server keeps the tasks alive so status checks are deterministic.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DownloadDedupTest {
    @Test fun requestsThatGetNoDialogReleaseTheirSources() {
        var cancelled = 0
        val source = object : PageFileSource {
            override fun start(id: Long, url: String, size: Long, sink: PageFileSink) = false
            override fun requestNext(id: Long, written: Long) = false
            override fun isTransferring(id: Long) = false
            override fun cancel() { cancelled++ }
        }
        val capture = request(url("?capture")).copy(cookieHeader = "old=secret",
            pageFile = PageFileOffer("capture", url(), "multipart/related", 100, "page.mhtml"),
            pageFileSource = source)
        assertTrue(coordinator.submit(request(url("?pending"))) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertTrue(coordinator.submit(capture) is DownloadRequestCoordinator.SubmitResult.Intercepted)
        assertEquals(1, cancelled)
        coordinator.rejectPending()
        coordinator.resetTransientState()
        assertEquals("an intercepted capture is released once and never retained", 1, cancelled)
    }

    @Test fun appOwnedCaptureFollowsTheConfirmationUntilTheDownloadTakesOwnership() {
        var cancelled = 0
        val source = object : PageFileSource {
            override fun start(id: Long, url: String, size: Long, sink: PageFileSink) = true
            override fun requestNext(id: Long, written: Long) = false
            override fun isTransferring(id: Long) = false
            override fun cancel() { cancelled++ }
        }
        val capture = request(url()).copy(pageFile = PageFileOffer("capture", url(), "multipart/related", 100, "page.mhtml"),
            pageFileSource = source)
        coordinator.submitFromUser(capture)
        coordinator.selectTab("other")
        assertEquals(0, cancelled)
        coordinator.selectTab("initial")
        coordinator.rejectPending()
        assertEquals(1, cancelled)
        coordinator.submitFromUser(capture)
        coordinator.startDocument("initial")
        assertEquals(2, cancelled)
        coordinator.submitFromUser(capture)
        val outcome = coordinator.confirmPending()
        assertTrue(outcome is DownloadHandler.EnqueueOutcome.Started)
        coordinator.resetTransientState()
        assertEquals(2, cancelled)
    }
    @Test fun confirmationOverridesOnlyThisTasksNameAndDestination() = runBlocking {
        val defaults = DownloadSettingsRepository(context).load()
        coordinator.submit(request(url()))
        val target = DownloadDestination(DownloadDestinationMode.CUSTOM_DIRECTORY,
            "content://test/tree/task", "Task folder")
        val outcome = coordinator.confirmPending(filename = " chosen?.bin ", destination = target) as DownloadHandler.EnqueueOutcome.Started
        val item = handler.downloads.value.single { it.id == outcome.id }
        assertEquals(FilenameParser.sanitize("chosen?.bin"), item.filename)
        assertEquals("Task folder", item.destinationLabel)
        assertEquals(defaults, DownloadSettingsRepository(context).load())
    }
    @Test fun expiryAfterDownloadWasDisplayedDoesNotAuthorizeANewRequest() = runBlocking {
        val response = DownloadResponse(java.io.ByteArrayInputStream(byteArrayOf(1)), 1)
        assertTrue(coordinator.submit(request(url()).copy(response = response)) is DownloadRequestCoordinator.SubmitResult.Confirm)
        response.discard(DownloadResponse.Unavailable.EXPIRED)
        val started = coordinator.confirmPending() as DownloadHandler.EnqueueOutcome.Started
        withTimeout(5_000) { handler.downloads.first { list -> list.any { it.id == started.id && it.status == DownloadStatus.FAILED } } }
        assertEquals(0, requests.get())
    }

    @Test fun explicitRetryFromAnExpiredConfirmationCreatesAnOrdinaryRecoverableTransfer() = runBlocking {
        val response = DownloadResponse(java.io.ByteArrayInputStream(byteArrayOf(1)), 1)
        assertTrue(coordinator.submit(request(url()).copy(response = response)) is DownloadRequestCoordinator.SubmitResult.Confirm)
        response.discard(DownloadResponse.Unavailable.EXPIRED)
        val started = coordinator.confirmPending(retryResponse = true) as DownloadHandler.EnqueueOutcome.Started
        awaitDownloading(started.id)
        assertFalse(handler.downloads.value.single { it.id == started.id }.requiresNewRequest)
        val restored = DownloadMetadataStore(context.getSharedPreferences("downloads", Context.MODE_PRIVATE)).load()
        assertTrue(started.id in restored.interruptedIds)
        handler.pause(started.id)
        assertFalse(handler.downloads.value.single { it.id == started.id }.requiresNewRequest)
    }

    @Test fun unclaimedResponsesCloseOnRejectionSuppressionAndDocumentRemoval() {
        fun offer(suffix: String): Pair<DownloadRequestCoordinator.Request, () -> Boolean> {
            var closed = false
            val body = object : java.io.ByteArrayInputStream(byteArrayOf(1)) {
                override fun close() { closed = true; super.close() }
            }
            return request(url(suffix)).copy(response = DownloadResponse(body, 1)) to { closed }
        }
        val first = offer("?first")
        assertTrue(coordinator.submit(first.first) is DownloadRequestCoordinator.SubmitResult.Confirm)
        val duplicate = offer("?first")
        coordinator.submit(duplicate.first)
        assertTrue(duplicate.second())
        assertFalse(first.second())
        coordinator.rejectPending()
        assertTrue(first.second())
        val next = offer("?next")
        coordinator.submit(next.first)
        coordinator.startDocument("initial")
        assertTrue(next.second())
        val last = offer("?last")
        coordinator.submit(last.first)
        coordinator.resetTransientState()
        assertTrue(last.second())
    }

    @Test fun anUnfinishedTaskPromptsAndConfirmingStartsAnotherCopy() = runBlocking {
        val item = request(url("?existing"))
        val id = (handler.enqueueOrGetExisting(item.url, null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
        awaitDownloading(id)
        assertTrue(coordinator.submit(item) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertTrue(coordinator.pending.value!!.isDuplicate)
        assertFalse(coordinator.pending.value!!.isNewCopy)
        val second = coordinator.confirmPending() as DownloadHandler.EnqueueOutcome.Started
        assertNotEquals(id, second.id)
        assertEquals(2, handler.downloads.value.count { it.url == item.url })
    }

    @Test fun aCompletedTaskPromptsForANewCopyAndConfirmingStartsOne() = runBlocking {
        val item = request(url("?completed"))
        val id = (handler.enqueueOrGetExisting(item.url, null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
        awaitCompleted(id)
        assertTrue(coordinator.submit(item) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertTrue(coordinator.pending.value!!.isNewCopy)
        assertFalse(coordinator.pending.value!!.isDuplicate)
        val second = coordinator.confirmPending() as DownloadHandler.EnqueueOutcome.Started
        assertNotEquals(id, second.id)
        assertEquals(2, handler.downloads.value.count { it.url == item.url })
    }

    @Test fun anUnfinishedRecordOlderThanACompletedOneStillOwnsThePrompt() = runBlocking {
        val item = request(url("?mixed"))
        val unfinished = (handler.enqueueOrGetExisting(item.url, null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
        awaitDownloading(unfinished)
        handler.pause(unfinished)
        val completed = (handler.enqueueOrGetExisting(item.url, null, null, null, newCopy = true, parallel = true)
            as DownloadHandler.EnqueueOutcome.Started).id
        awaitCompleted(completed)
        assertTrue(coordinator.submit(item) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertTrue(coordinator.pending.value!!.isDuplicate)
        assertFalse(coordinator.pending.value!!.isNewCopy)
        val third = coordinator.confirmPending() as DownloadHandler.EnqueueOutcome.Started
        assertNotEquals(unfinished, third.id)
        assertNotEquals(completed, third.id)
    }

    @Test fun skippingAnUnfinishedTaskStartsNothing() = runBlocking {
        val item = request(url("?skip"))
        val id = (handler.enqueueOrGetExisting(item.url, null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
        awaitDownloading(id)
        assertTrue(coordinator.submit(item) is DownloadRequestCoordinator.SubmitResult.Confirm)
        coordinator.rejectPending()
        assertNull(coordinator.pending.value)
        assertEquals(1, handler.downloads.value.count { it.url == item.url })
    }

    @Test fun cancellingDoesNotBlockTheSameRequestButStillSpendsTheDocumentBudget() {
        val item = request(url("?rejected"))
        repeat(3) {
            assertTrue(coordinator.submit(item) is DownloadRequestCoordinator.SubmitResult.Confirm)
            coordinator.rejectPending()
        }
        // Cancelling never suppresses the same URL; only the budget stops the fourth dialog.
        assertTrue(coordinator.submit(item) is DownloadRequestCoordinator.SubmitResult.Intercepted)
    }

    @Test fun theSecondConsecutiveCancelForAnOriginAsksAboutBlockingItAndAConfirmationClearsIt() {
        val item = request(url("?block"))
        assertTrue(coordinator.submit(item) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertNull(coordinator.rejectPending())
        // The origin's cancel history outlives the document that cancelled.
        coordinator.startDocument("initial")
        assertTrue(coordinator.submit(item) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertEquals(item.sourceOrigin, coordinator.rejectPending())
        // A confirmation clears the origin's cancel history, so the next cancel is a first one again.
        coordinator.startDocument("initial")
        assertTrue(coordinator.submit(item) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertTrue(coordinator.confirmPending() is DownloadHandler.EnqueueOutcome.Started)
        coordinator.startDocument("initial")
        assertTrue(coordinator.submit(item) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertNull(coordinator.rejectPending())
    }

    @Test fun notNowForgetsTheOriginSoTheNextSingleCancelDoesNotAskAgain() {
        val item = request(url("?not-now"))
        assertTrue(coordinator.submit(item) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertNull(coordinator.rejectPending())
        coordinator.startDocument("initial")
        assertTrue(coordinator.submit(item) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertEquals(item.sourceOrigin, coordinator.rejectPending())
        coordinator.forgetCancelledOrigin(item.sourceOrigin!!)
        coordinator.startDocument("initial")
        assertTrue(coordinator.submit(item) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertNull(coordinator.rejectPending())
    }

    @Test fun anExplicitCancelAsksAboutBlockingOnItsSecondConsecutiveOne() {
        val item = request(url("?explicit"))
        repeat(2) { index ->
            coordinator.startDocument("initial")
            assertTrue(coordinator.submitFromUser(item) is DownloadRequestCoordinator.SubmitResult.Confirm)
            if (index == 0) assertNull(coordinator.rejectPending())
            else assertEquals(item.sourceOrigin, coordinator.rejectPending())
        }
    }

    @Test fun aDuplicatePromptCancelAsksAboutBlockingOnItsSecondConsecutiveOne() = runBlocking {
        val item = request(url("?duplicate-block"))
        val id = (handler.enqueueOrGetExisting(item.url, null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
        awaitDownloading(id)
        repeat(2) { index ->
            coordinator.startDocument("initial")
            assertTrue(coordinator.submit(item) is DownloadRequestCoordinator.SubmitResult.Confirm)
            assertTrue(coordinator.pending.value!!.isDuplicate)
            if (index == 0) assertNull(coordinator.rejectPending())
            else assertEquals(item.sourceOrigin, coordinator.rejectPending())
        }
    }

    @Test fun anotherOriginNeverInheritsACancelHistory() {
        val item = request(url("?origin"))
        assertTrue(coordinator.submit(item) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertNull(coordinator.rejectPending())
        val other = request(url("?origin-other")).copy(sourceOrigin = "https://other.example")
        assertTrue(coordinator.submit(other) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertNull(coordinator.rejectPending())
    }

    @Test fun endedPrivateDownloadSessionCannotClaimTheSameUrlInTheNextSession() {
        val target = url("?private-session")
        handler.rotatePrivateScope()
        val first = handler.enqueueOrGetExisting(target, null, null, null, isPrivate = true)
        assertTrue(first is DownloadHandler.EnqueueOutcome.Started)
        assertNotNull(handler.existingTaskFor(target, true))
        handler.endPrivateScope()
        assertNull(handler.existingTaskFor(target, true))
        // Entering the next session: its scope is unique (DownloadIdentityTest pins that), so the
        // previous session's record is not claimed and the same URL starts a fresh task below.
        handler.rotatePrivateScope()
        assertNull(handler.existingTaskFor(target, true))
        val next = handler.enqueueOrGetExisting(target, null, null, null, isPrivate = true)
        assertTrue(next is DownloadHandler.EnqueueOutcome.Started)
        assertNotEquals((first as DownloadHandler.EnqueueOutcome.Started).id,
            (next as DownloadHandler.EnqueueOutcome.Started).id)
    }
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var server: HttpServer
    private val requests = java.util.concurrent.atomic.AtomicInteger()
    private lateinit var handler: DownloadHandler
    private lateinit var coordinator: DownloadRequestCoordinator

    @Before fun setUp() {
        context.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit().clear().commit()
        // Robolectric starts with no usable network; the engine would sit in WAITING_NETWORK.
        val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
        val connectivityShadow = org.robolectric.Shadows.shadowOf(connectivity)
        connectivityShadow.setActiveNetworkInfo(org.robolectric.shadows.ShadowNetworkInfo.newInstance(
            android.net.NetworkInfo.DetailedState.CONNECTED, android.net.ConnectivityManager.TYPE_WIFI, 0, true, true))
        connectivityShadow.setNetworkCapabilities(connectivity.activeNetwork,
            org.robolectric.shadows.ShadowNetworkCapabilities.newInstance().also {
                org.robolectric.Shadows.shadowOf(it).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            })
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool { task -> Thread(task).apply { isDaemon = true } }
        server.createContext("/file") { exchange ->
            requests.incrementAndGet()
            val total = 4 * 1024 * 1024
            exchange.responseHeaders.add("ETag", "\"dedup-stable\"")
            exchange.sendResponseHeaders(200, total.toLong())
            runCatching { exchange.responseBody.use { output ->
                val block = ByteArray(16384) { 7 }
                var remaining = total
                while (remaining > 0) {
                    val count = minOf(remaining, block.size)
                    output.write(block, 0, count); output.flush(); remaining -= count
                    Thread.sleep(20)
                }
            } }
        }
        server.start()
        handler = DownloadHandler(context)
        coordinator = DownloadRequestCoordinator(handler)
    }

    @After fun tearDown() {
        handler.closeAndAwait()
        server.stop(0)
    }

    private fun url(suffix: String = "") = "http://127.0.0.1:${server.address.port}/file$suffix"

    private fun request(target: String, name: String = "file.bin", isPrivate: Boolean = false) =
        DownloadRequestCoordinator.Request(
            url = target, filename = name, mimeType = "application/octet-stream", userAgent = null,
            contentDisposition = null, referer = "https://example.com/page", isPrivate = isPrivate,
            cookieHeader = null, sourceOrigin = "https://example.com",
        )

    private suspend fun awaitDownloading(id: Long) {
        withTimeout(10_000) { handler.downloads.first { list -> list.any { it.id == id && it.bytesDownloaded > 0 } } }
    }

    private suspend fun awaitCompleted(id: Long) {
        withTimeout(30_000) {
            handler.downloads.first { list -> list.any { it.id == id && it.status == DownloadStatus.COMPLETED } }
        }
    }

    @Test fun coldStartReservesTheOriginalDocumentUntilDuplicateChecksCanRun() {
        seedCompleted()
        val waiting = mutableListOf<() -> Unit>()
        coordinator = DownloadRequestCoordinator(handler) { waiting += it }
        coordinator.selectTab("A")
        assertTrue(coordinator.submit(request(url())) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertTrue(coordinator.submit(request(url())) is DownloadRequestCoordinator.SubmitResult.Suppressed)
        assertNull(coordinator.pending.value)
        assertEquals(DownloadHandler.EnqueueOutcome.Rejected, coordinator.confirmPending())
        coordinator.selectTab("B")
        waiting.removeAt(0).invoke()
        assertNull(coordinator.pending.value)
        coordinator.selectTab("A")
        assertTrue(coordinator.pending.value!!.isNewCopy)
        coordinator.rejectPending()
        coordinator.submit(request(url()))
        coordinator.startDocument("A")
        waiting.removeAt(0).invoke()
        assertNull(coordinator.pending.value)
        coordinator.submit(request(url()))
        coordinator.rejectPending()
        waiting.removeAt(0).invoke()
        assertNull(coordinator.pending.value)
    }

    @Test fun repeatedSubmitsCollapseIntoOneConfirmationAndOneTask() = runBlocking {
        // Ten rapid callbacks for the same URL: one dialog, nothing else.
        repeat(10) { index ->
            val result = coordinator.submit(request(url()))
            when (index) {
                0 -> assertTrue(result is DownloadRequestCoordinator.SubmitResult.Confirm)
                else -> assertTrue("index $index gave $result", result is DownloadRequestCoordinator.SubmitResult.Suppressed)
            }
        }
        val outcome = coordinator.confirmPending()
        assertTrue(outcome is DownloadHandler.EnqueueOutcome.Started)
        val id = (outcome as DownloadHandler.EnqueueOutcome.Started).id
        awaitDownloading(id)
        // The same file again while it transfers: one prompt, then silence while it is open.
        assertTrue(coordinator.submit(request(url())) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertTrue(coordinator.pending.value!!.isDuplicate)
        repeat(5) { assertTrue(coordinator.submit(request(url())) is DownloadRequestCoordinator.SubmitResult.Suppressed) }
        // Still exactly one task for this URL in the normal context.
        assertEquals(1, handler.downloads.value.count { it.url == url() })
    }

    @Test fun returningFromSpecificAppOffersConfirmationWithoutRepeatingAutomaticLaunch() {
        var launches = 0
        fun click() = coordinator.submitDirectExternal(request(url()), recipient = "app") { launches++; true }
        click()
        assertEquals(DownloadRequestCoordinator.SubmitResult.Suppressed, click())
        assertNull(coordinator.pending.value)
        coordinator.onBrowserResumed()
        assertTrue(click() is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertEquals(DownloadRequestCoordinator.SubmitResult.Suppressed, click())
        val retry = requireNotNull(coordinator.pending.value).request
        assertEquals(1, launches)
        assertTrue(coordinator.launchPendingExternally(retry, retry.filename) { launches++; true })
        assertEquals(2, launches)
        assertNull(coordinator.pending.value)
        coordinator.onBrowserResumed()
        click()
        coordinator.rejectPending()
        assertTrue(click() is DownloadRequestCoordinator.SubmitResult.Intercepted)
        assertEquals(2, launches)
    }

    @Test fun returningFromChooserAllowsTheSameLinkAgain() {
        var launches = 0
        fun click() = coordinator.submitDirectExternal(request(url()), chooser = true) { launches++; true }
        click()
        assertEquals(DownloadRequestCoordinator.SubmitResult.Suppressed, click())
        coordinator.onChooserReturned()
        click()
        assertEquals(2, launches)
    }

    @Test fun changingRecipientAndImmediateChooserReturnAllowAnotherHandoff() {
        val launches = mutableListOf<String>()
        fun submit(recipient: String, chooser: Boolean = false) =
            coordinator.submitDirectExternal(request(url()), chooser = chooser, recipient = recipient) {
                launches += recipient
                if (chooser) coordinator.onChooserReturned()
                true
            }
        submit("first")
        submit("first")
        submit("second")
        submit("chooser", true)
        assertEquals(listOf("first", "second", "chooser"), launches)
        coordinator.startDocument("initial")
        submit("chooser", true)
        assertEquals(4, launches.size)
    }

    @Test fun aSecondLinkCannotReplaceTheOpenSystemChooser() {
        val launches = mutableListOf<String>()
        fun click(suffix: String) = coordinator.submitDirectExternal(request(url(suffix)), chooser = true) {
            launches += it.url
            true
        }
        click("?first")
        click("?second")
        assertEquals(listOf(url("?first")), launches)
        coordinator.onChooserReturned()
        click("?first")
        coordinator.startDocument("initial")
        click("?second")
        assertEquals(listOf(url("?first"), url("?first")), launches)
        coordinator.onChooserReturned()
        click("?second")
        assertEquals(url("?second"), launches.last())
    }

    @Test fun directExternalHandoffsDeduplicateWithinOneDocumentWithoutSpendingExtraBudget() {
        val launches = mutableListOf<String>()
        fun submit(suffix: String) = coordinator.submitDirectExternal(request(url(suffix))) {
            launches += it.url
            true
        }
        assertTrue(submit("#first") is DownloadRequestCoordinator.SubmitResult.Confirm)
        repeat(4) { assertEquals(DownloadRequestCoordinator.SubmitResult.Suppressed, submit("#repeat")) }
        assertTrue(submit("?next=1") is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertTrue(submit("?next=2") is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertTrue(submit("?next=3") is DownloadRequestCoordinator.SubmitResult.Intercepted)
        assertEquals(3, launches.size)
        assertTrue(coordinator.submitFromUser(request(url())) is DownloadRequestCoordinator.SubmitResult.Confirm)
        coordinator.rejectPending()
        coordinator.selectTab("other")
        assertTrue(submit("") is DownloadRequestCoordinator.SubmitResult.Confirm)
        coordinator.selectTab("initial")
        assertEquals(DownloadRequestCoordinator.SubmitResult.Suppressed, submit(""))
        coordinator.startDocument("initial")
        assertTrue(submit("") is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertEquals(5, launches.size)
    }

    @Test fun backgroundingBeforeMetadataIsReadyKeepsTheRequestForItsPage() {
        lateinit var completeMetadata: () -> Unit
        coordinator = DownloadRequestCoordinator(handler) { completeMetadata = it }
        val original = request(url())
        var resumed = true
        var launches = 0
        coordinator.submitDirectExternal(original, canLaunch = { resumed }) {
            launches++
            true
        }
        resumed = false
        completeMetadata()
        assertEquals(0, launches)
        assertSame(original, coordinator.pending.value?.request)
        coordinator.selectTab("other")
        assertNull(coordinator.pending.value)
        coordinator.selectTab("initial")
        assertSame(original, coordinator.pending.value?.request)
    }

    @Test fun directDispatchHonorsRestoredCopiesAndDoesNotLaunchBehindAnotherTab() {
        seedCompleted()
        val waiting = mutableListOf<() -> Unit>()
        coordinator = DownloadRequestCoordinator(handler) { waiting += it }
        fun submit(target: String) = coordinator.submitDirectExternal(request(target)) { error("Unexpected launch") }
        submit(url())
        assertEquals(DownloadRequestCoordinator.SubmitResult.Suppressed, submit(url()))
        waiting.removeAt(0).invoke()
        assertTrue(coordinator.pending.value!!.isNewCopy)
        coordinator.rejectPending()
        submit(url("?background"))
        coordinator.selectTab("other")
        waiting.removeAt(0).invoke()
        assertNull(coordinator.pending.value)
        coordinator.selectTab("initial")
        assertEquals(url("?background"), coordinator.pending.value!!.request.url)
        coordinator.rejectPending()
        submit(url("?navigated"))
        coordinator.startDocument("initial")
        waiting.removeAt(0).invoke()
        assertNull(coordinator.pending.value)
    }

    @Test fun directDispatchOffersDuplicatePromptForUnfinishedBuiltInTask() = runBlocking {
        val id = (handler.enqueueOrGetExisting(url(), null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
        awaitDownloading(id)
        coordinator.submitDirectExternal(request(url())) { error("An active task must prompt") }
        assertTrue(coordinator.pending.value!!.isDuplicate)
    }

    @Test fun cancellingNeverSuppressesLaterRequestsForTheSameUrl() {
        assertTrue(coordinator.submit(request(url())) is DownloadRequestCoordinator.SubmitResult.Confirm)
        coordinator.rejectPending()
        assertTrue(coordinator.submit(request(url())) is DownloadRequestCoordinator.SubmitResult.Confirm)
        // A page hammering the same link while the dialog is open still gets one dialog.
        repeat(5) { assertTrue(coordinator.submit(request(url())) is DownloadRequestCoordinator.SubmitResult.Suppressed) }
    }

    @Test fun newRequestsWhileADialogIsUpAreInterceptedAndBounded() = runBlocking {
        assertTrue(coordinator.submit(request(url())) is DownloadRequestCoordinator.SubmitResult.Confirm)
        val others = (1..7).map { request(url("?variant=$it"), name = "file-$it.bin") }
        val results = others.map { coordinator.submit(it) }
        assertTrue(results.all { it is DownloadRequestCoordinator.SubmitResult.Intercepted })
        assertTrue((results.first() as DownloadRequestCoordinator.SubmitResult.Intercepted).firstNotice)
        assertTrue(results.drop(1).none { (it as DownloadRequestCoordinator.SubmitResult.Intercepted).firstNotice })
        // The page leaving clears pending state and its budget.
        coordinator.resetTransientState()
        assertNull(coordinator.pending.value)
        assertTrue(coordinator.submit(request(url("?variant=1"))) is DownloadRequestCoordinator.SubmitResult.Confirm)
    }

    @Test fun automaticDialogBudgetRunsOutAndNotifiesOnce() = runBlocking {
        // Three automatic dialogs per document, each answered before the next arrives.
        repeat(3) { index ->
            val result = coordinator.submit(request(url("?auto=$index"), name = "auto-$index.bin"))
            assertTrue("index $index gave $result", result is DownloadRequestCoordinator.SubmitResult.Confirm)
            assertTrue(coordinator.confirmPending() is DownloadHandler.EnqueueOutcome.Started)
        }
        // The fourth new identity gets no automatic dialog: intercepted, notified once.
        val intercepted = coordinator.submit(request(url("?auto=3"), name = "auto-3.bin"))
        assertTrue(intercepted is DownloadRequestCoordinator.SubmitResult.Intercepted)
        assertTrue((intercepted as DownloadRequestCoordinator.SubmitResult.Intercepted).firstNotice)
        assertEquals(1, intercepted.count)
        // Further intercepts stay quiet.
        val quiet = coordinator.submit(request(url("?auto=4"), name = "auto-4.bin"))
        assertTrue(quiet is DownloadRequestCoordinator.SubmitResult.Intercepted)
        assertFalse((quiet as DownloadRequestCoordinator.SubmitResult.Intercepted).firstNotice)
        assertEquals(2, (quiet as DownloadRequestCoordinator.SubmitResult.Intercepted).count)
        // The user's explicit pick bypasses the exhausted budget with a fresh dialog.
        assertTrue(coordinator.submitFromUser(request(url("?auto=3"))) is DownloadRequestCoordinator.SubmitResult.Confirm)
    }

    @Test fun identitySeparatesPrivateContextsAndMergesOnlyFragments() = runBlocking {
        val normal = handler.enqueueOrGetExisting(url(), null, null, "application/octet-stream")
        val normalId = (normal as DownloadHandler.EnqueueOutcome.Started).id
        awaitDownloading(normalId)
        // Same URL and fragment-only variants merge into the existing task.
        assertTrue(handler.enqueueOrGetExisting(url(), null, null, null) is DownloadHandler.EnqueueOutcome.Existing)
        assertTrue(handler.enqueueOrGetExisting(url("#section"), null, null, null) is DownloadHandler.EnqueueOutcome.Existing)
        // A different query is a different resource; the private context never merges.
        val otherVariant = handler.enqueueOrGetExisting(url("?variant=2"), null, null, null)
        assertTrue(otherVariant is DownloadHandler.EnqueueOutcome.Started)
        val privateTask = handler.enqueueOrGetExisting(url(), null, null, null, isPrivate = true)
        assertTrue(privateTask is DownloadHandler.EnqueueOutcome.Started)
        assertNotEquals(normalId, (privateTask as DownloadHandler.EnqueueOutcome.Started).id)
    }

    /**
     * Within one private session the same URL coalesces like any other, and that is what the
     * session's identity has to provide: a fresh scope per enqueue would still satisfy every other
     * test in this file while starting a parallel copy of the same file on every re-request.
     */
    @Test fun theSameUrlInsideOnePrivateSessionMergesIntoTheExistingTask() {
        val target = url("?private-same-session")
        handler.rotatePrivateScope()
        val first = handler.enqueueOrGetExisting(target, null, null, null, isPrivate = true)
        assertTrue(first is DownloadHandler.EnqueueOutcome.Started)
        val firstId = (first as DownloadHandler.EnqueueOutcome.Started).id

        assertTrue(
            handler.enqueueOrGetExisting(target, null, null, null, isPrivate = true)
                is DownloadHandler.EnqueueOutcome.Existing,
        )
        // A fragment is the same resource, as it is outside a private session.
        assertTrue(
            handler.enqueueOrGetExisting("$target#frag", null, null, null, isPrivate = true)
                is DownloadHandler.EnqueueOutcome.Existing,
        )
        assertEquals(firstId, handler.existingTaskFor(target, true)?.first)

        // A new session reusing the identical URL starts its own task rather than joining this one.
        handler.endPrivateScope()
        handler.rotatePrivateScope()
        val next = handler.enqueueOrGetExisting(target, null, null, null, isPrivate = true)
        assertTrue(next is DownloadHandler.EnqueueOutcome.Started)
        assertNotEquals(firstId, (next as DownloadHandler.EnqueueOutcome.Started).id)
    }

    @Test fun previewFilenameMatchesTheEngineSanitization() {
        assertEquals("file.bin", handler.previewFilename(url(), null, "application/octet-stream"))
        assertNull(handler.previewFilename("javascript:alert(1)", null, null))
    }
    @Test fun budgetsAndPendingConfirmationsFollowTheirOwnTabDocument() {
        coordinator.selectTab("A")
        repeat(3) { index -> coordinator.submit(request(url("?a=$index"))); coordinator.rejectPending() }
        assertTrue(coordinator.submit(request(url("?a=4"))) is DownloadRequestCoordinator.SubmitResult.Intercepted)
        coordinator.selectTab("B")
        assertTrue(coordinator.submit(request(url("?b=1"))) is DownloadRequestCoordinator.SubmitResult.Confirm)
        coordinator.selectTab("A")
        assertNull(coordinator.pending.value)
        assertTrue(coordinator.submit(request(url("?a=5"))) is DownloadRequestCoordinator.SubmitResult.Intercepted)
        coordinator.startDocument("A")
        assertTrue(coordinator.submit(request(url("?a=new"))) is DownloadRequestCoordinator.SubmitResult.Confirm)
        coordinator.selectTab("B")
        assertEquals(url("?b=1"), coordinator.pending.value!!.request.url)
        coordinator.retainTabs(setOf("A"))
        coordinator.selectTab("B")
        assertNull(coordinator.pending.value)
    }

    @Test fun anExplicitRequestKeepsItsOwnCredentialsAndContentLength() {
        repeat(3) { index -> coordinator.submit(request(url("?limit=$index"))); coordinator.rejectPending() }
        val target = request(url("?explicit=1")).copy(contentLength = 12345, cookieHeader = "fresh=1")
        assertTrue(coordinator.submitFromUser(target) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertEquals(12345L, coordinator.pending.value!!.request.contentLength)
        assertEquals("fresh=1", coordinator.pending.value!!.request.cookieHeader)
        coordinator.rejectPending()
        // An explicit dialog does not refill the document's automatic budget.
        assertTrue(coordinator.submit(target) is DownloadRequestCoordinator.SubmitResult.Intercepted)
    }

    @Test fun completedUrlKeepsAnExplicitNewCopyActionWithoutDeletingTheOldTask() {
        handler.closeAndAwait()
        val entry = org.json.JSONObject().put("id", -99).put("backend", "LOCAL").put("url", url())
            .put("filename", "old.bin").put("status", "COMPLETED").put("autoResumeAllowed", true)
        context.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit().putString("entries", org.json.JSONArray().put(entry).toString()).commit()
        handler = DownloadHandler(context)
        coordinator = DownloadRequestCoordinator(handler)
        // A finished file is not an unfinished task: no "download again" prompt, just the confirmation.
        assertTrue(coordinator.submit(request(url())) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertTrue(coordinator.pending.value!!.isNewCopy)
        assertFalse(coordinator.pending.value!!.isDuplicate)
        coordinator.rejectPending()
        assertTrue(coordinator.submitFromUser(request(url())) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertTrue(coordinator.confirmPending() is DownloadHandler.EnqueueOutcome.Started)
        assertTrue(handler.downloads.value.any { it.id == -99L && it.status == DownloadStatus.COMPLETED })
    }

    @Test fun explicitCompletedImageConfirmsCopyLocallyOnEveryAttempt() {
        seedCompleted()
        val image = request(url()).copy(cookieHeader = "image=current")
        repeat(2) {
            assertTrue(coordinator.submitFromUser(image) is DownloadRequestCoordinator.SubmitResult.Confirm)
            assertTrue(coordinator.pending.value!!.isNewCopy)
            assertEquals("image=current", coordinator.pending.value!!.request.cookieHeader)
            assertEquals(1, handler.downloads.value.size) // No transfer before confirmation.
            coordinator.rejectPending()
        }
        // Cancelling an explicit dialog no longer suppresses the page's own request.
        assertTrue(coordinator.submit(image) is DownloadRequestCoordinator.SubmitResult.Confirm)
        coordinator.rejectPending()
        assertTrue(coordinator.submitFromUser(image) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertTrue(coordinator.confirmPending() is DownloadHandler.EnqueueOutcome.Started)
        assertTrue(handler.downloads.value.any { it.id == -99L && it.status == DownloadStatus.COMPLETED })
    }

    @Test fun explicitImagesNeitherSpendNorDependOnAutomaticBudget() {
        repeat(4) { index ->
            assertTrue(coordinator.submitFromUser(request(url("?manual=$index"))) is DownloadRequestCoordinator.SubmitResult.Confirm)
            assertFalse(coordinator.pending.value!!.isNewCopy)
            coordinator.rejectPending()
        }
        repeat(3) { index ->
            assertTrue(coordinator.submit(request(url("?auto=$index"))) is DownloadRequestCoordinator.SubmitResult.Confirm)
            coordinator.rejectPending()
        }
        assertTrue(coordinator.submit(request(url("?auto=3"))) is DownloadRequestCoordinator.SubmitResult.Intercepted)
        // The same cancelled URL is still usable from a new deliberate long-press.
        assertTrue(coordinator.submitFromUser(request(url("?manual=0"))) is DownloadRequestCoordinator.SubmitResult.Confirm)
    }

    @Test fun anExplicitRequestForAnUnfinishedFilePromptsInsteadOfNotifying() = runBlocking {
        val id = (handler.enqueueOrGetExisting(url(), null, null, null) as DownloadHandler.EnqueueOutcome.Started).id
        awaitDownloading(id)
        assertTrue(coordinator.submitFromUser(request(url())) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertTrue(coordinator.pending.value!!.isDuplicate)
        coordinator.rejectPending()
        handler.pause(id)
        assertTrue(coordinator.submitFromUser(request(url())) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertTrue(coordinator.pending.value!!.isDuplicate)
        assertEquals(1, handler.downloads.value.size)
    }

    @Test fun explicitRequestDoesNotReplaceAnUnansweredConfirmation() {
        val first = request(url("?first"))
        coordinator.submit(first)
        assertEquals(DownloadRequestCoordinator.SubmitResult.ConfirmationBusy,
            coordinator.submitFromUser(request(url("?second"))))
        assertEquals(first, coordinator.pending.value!!.request)
    }

    @Test fun explicitPrivateImageDoesNotReuseANormalCompletedDownload() {
        seedCompleted()
        val image = request(url(), isPrivate = true).copy(cookieHeader = "private=current")
        assertTrue(coordinator.submitFromUser(image) is DownloadRequestCoordinator.SubmitResult.Confirm)
        assertFalse(coordinator.pending.value!!.isNewCopy)
        assertTrue(coordinator.pending.value!!.request.isPrivate)
        assertEquals("private=current", coordinator.pending.value!!.request.cookieHeader)
    }

    private fun seedCompleted() {
        handler.closeAndAwait()
        val entry = org.json.JSONObject().put("id", -99).put("backend", "LOCAL").put("url", url())
            .put("filename", "old.bin").put("status", "COMPLETED").put("autoResumeAllowed", true)
        context.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit()
            .putString("entries", org.json.JSONArray().put(entry).toString()).commit()
        handler = DownloadHandler(context)
        coordinator = DownloadRequestCoordinator(handler)
    }
}
