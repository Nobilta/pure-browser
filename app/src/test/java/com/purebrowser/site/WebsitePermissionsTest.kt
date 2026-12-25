package com.purebrowser.site

import android.Manifest
import android.app.Application
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebsitePermissionsTest {
    @Test fun corruptStorageDoesNotReverseOneTimeConsentOrOverwriteOriginalBytes() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("site_settings", android.content.Context.MODE_PRIVATE)
        prefs.edit().putString("sites", "broken").commit()
        val repository = repo()
        assertTrue(repository.needsRepair.value)
        var errors = 0
        val gate = WebsitePermissions(this, { true }, { fail() }, { errors++ })
        for (allowed in listOf(true, false)) {
            val answer = CompletableDeferred<Boolean>()
            gate.request(Any(), "https://example.com", listOf(SiteCapability.CAMERA), false,
                repository, { true }) { answer.complete(it) }
            gate.respond(allowed, true)
            assertEquals(allowed, withTimeout(5000) { answer.await() })
        }
        assertEquals(2, errors)
        assertEquals("broken", prefs.getString("sites", null))
        assertTrue(repository.needsRepair.value)
        assertEquals(SitePermission.ASK, repository.get("https://example.com").camera)
    }
    private fun repo() = SiteSettingsRepository(RuntimeEnvironment.getApplication())

    @Test fun androidGrantStillRequiresWebsiteConsentAndRepeatedClicksCompleteOnce() = runBlocking {
        val replies = mutableListOf<Boolean>()
        val gate = WebsitePermissions(this, { true }, { fail("No OS prompt expected") }, { fail() })
        gate.request(1, "https://example.com", listOf(SiteCapability.CAMERA), false, repo(), { true }, replies::add)
        assertNotNull(gate.prompt)
        assertTrue(replies.isEmpty())
        gate.respond(true, false)
        gate.respond(false, false)
        yield()
        assertEquals(listOf(true), replies)
        assertNull(gate.prompt)
    }

    @Test fun cancelledAndroidResultCannotGrantALaterWebsite() = runBlocking {
        val granted = mutableSetOf<String>()
        val requested = mutableListOf<List<String>>()
        val replies = mutableListOf<Pair<Int, Boolean>>()
        val gate = WebsitePermissions(this, granted::contains, { requested += it.toList() }, { fail() })
        gate.request(1, "https://one.example", listOf(SiteCapability.CAMERA), false, repo(), { true }) { replies += 1 to it }
        gate.respond(true, true)
        gate.respond(true, true)
        assertEquals(1, requested.size)
        gate.cancel(1)
        gate.request(2, "https://two.example", listOf(SiteCapability.CAMERA), false, repo(), { true }) { replies += 2 to it }
        granted += Manifest.permission.CAMERA
        gate.onRuntimeResult()
        yield()
        assertEquals(listOf(1 to false, 2 to false), replies)
        assertEquals(SitePermission.ASK, repo().get("https://one.example").camera)
        gate.request(3, "https://two.example", listOf(SiteCapability.CAMERA), false, repo(), { true }) { replies += 3 to it }
        assertNotNull(gate.prompt)
        gate.cancel()
    }

    @Test fun rememberedChoiceIsSavedBeforeReplyAndBlockedSitesDoNotPrompt() = runBlocking {
        val repository = repo()
        val reply = CompletableDeferred<Boolean>()
        val gate = WebsitePermissions(this, { true }, { fail() }, { fail() })
        gate.request(1, "https://example.com", listOf(SiteCapability.MICROPHONE), false, repository, { true }) { reply.complete(it) }
        gate.respond(false, true)
        assertFalse(withTimeout(5_000) { reply.await() })
        assertEquals(SitePermission.BLOCK, repo().get("https://example.com").microphone)
        val blocked = mutableListOf<Boolean>()
        gate.request(2, "https://example.com", listOf(SiteCapability.MICROPHONE), false, repository, { true }, blocked::add)
        assertEquals(listOf(false), blocked)
        assertNull(gate.prompt)
    }

    @Test fun navigationAndInsecureOriginsCannotReceivePermission() = runBlocking {
        var current = true
        val replies = mutableListOf<Boolean>()
        val gate = WebsitePermissions(this, { true }, { fail() }, { fail() })
        gate.request(1, "http://example.com", listOf(SiteCapability.LOCATION), false, repo(), { true }, replies::add)
        gate.request(2, "https://example.com", listOf(SiteCapability.LOCATION), false, repo(), { current }, replies::add)
        current = false
        gate.respond(true, true)
        yield()
        assertEquals(listOf(false, false), replies)
        assertEquals(SitePermission.ASK, repo().get("https://example.com").location)
    }

    @Test fun approximateAndroidLocationIsEnoughAndOsDenialDoesNotBlockTheWebsite() = runBlocking {
        val granted = mutableSetOf<String>()
        val requested = mutableListOf<String>()
        val repository = repo()
        val gate = WebsitePermissions(this, granted::contains, { requested += it }, { fail() })
        val allowed = CompletableDeferred<Boolean>()
        gate.request(1, "https://example.com", listOf(SiteCapability.LOCATION), true, repository.privateSession(), { true }) { allowed.complete(it) }
        gate.respond(true, false)
        assertTrue(Manifest.permission.ACCESS_FINE_LOCATION in requested)
        assertTrue(Manifest.permission.ACCESS_COARSE_LOCATION in requested)
        granted += Manifest.permission.ACCESS_COARSE_LOCATION
        gate.onRuntimeResult()
        assertTrue(allowed.await())
        val denied = CompletableDeferred<Boolean>()
        gate.request(2, "https://example.com", listOf(SiteCapability.CAMERA), false, repository, { true }) { denied.complete(it) }
        gate.respond(true, true)
        gate.onRuntimeResult()
        assertFalse(denied.await())
        assertEquals(SitePermission.ASK, repository.get("https://example.com").camera)
    }

    @Test fun secondRequestDuringPersistenceIsReplayedWithTheSavedChoice() = runBlocking {
        val repository = repo()
        val release = CompletableDeferred<Unit>()
        val gate = WebsitePermissions(this, { true }, { fail("No OS prompt expected") }, { fail() })
        gate.persistChoice = { repo, origin, transform ->
            release.await()
            repo.update(origin, transform)
        }
        val replies = mutableListOf<Pair<Int, Boolean>>()
        gate.request(1, "https://example.com", listOf(SiteCapability.PROTECTED_MEDIA), false, repository,
            { true }) { replies += 1 to it }
        gate.respond(true, true)
        yield() // let the decision coroutine start and block on the write
        // The first decision is being written; a second request must neither cancel it nor bypass it.
        gate.request(2, "https://example.com", listOf(SiteCapability.PROTECTED_MEDIA), false, repository,
            { true }) { replies += 2 to it }
        assertTrue(replies.isEmpty())
        release.complete(Unit)
        withTimeout(5_000) { while (replies.size < 2) yield() }
        assertEquals(listOf(1 to true, 2 to true), replies)
        assertEquals(SitePermission.ALLOW, repo().get("https://example.com").protectedMedia)
    }

    @Test fun theLatestQueuedRequestWinsAndEveryCallbackStillCompletesOnce() = runBlocking {
        val repository = repo()
        val release = CompletableDeferred<Unit>()
        val gate = WebsitePermissions(this, { true }, { fail() }, { fail() })
        gate.persistChoice = { repo, origin, transform -> release.await(); repo.update(origin, transform) }
        val replies = mutableListOf<Pair<Int, Boolean>>()
        gate.request(1, "https://example.com", listOf(SiteCapability.PROTECTED_MEDIA), false, repository, { true }) { replies += 1 to it }
        gate.respond(true, true)
        yield()
        gate.request(2, "https://example.com", listOf(SiteCapability.PROTECTED_MEDIA), false, repository, { true }) { replies += 2 to it }
        gate.request(3, "https://example.com", listOf(SiteCapability.PROTECTED_MEDIA), false, repository, { true }) { replies += 3 to it }
        release.complete(Unit)
        withTimeout(5_000) { while (replies.size < 3) yield() }
        assertEquals(listOf(1 to true, 2 to false, 3 to true), replies.sortedBy { it.first })
    }

    @Test fun aRememberedSiteDoesNotGrantAnotherSiteOrTheNormalSession() = runBlocking {
        val normal = repo()
        val private = normal.privateSession()
        val replies = mutableListOf<String>()
        val gate = WebsitePermissions(this, { true }, { fail() }, { fail() })
        gate.request(1, "https://private.example", listOf(SiteCapability.PROTECTED_MEDIA), true, private,
            { true }) { replies += "private:$it" }
        gate.respond(true, true)
        withTimeout(5_000) { while (replies.isEmpty()) yield() }
        assertEquals(SitePermission.ALLOW, private.get("https://private.example").protectedMedia)
        assertEquals(SitePermission.ASK, normal.get("https://private.example").protectedMedia)
        // Another site still asks, even in the same private session overlay.
        gate.request(2, "https://other.example", listOf(SiteCapability.PROTECTED_MEDIA), true, private,
            { true }) { replies += "other:$it" }
        assertNotNull(gate.prompt)
        gate.cancel()
        yield()
        assertEquals(listOf("private:true", "other:false"), replies)
    }
    @Test fun cancellingThePromptRepliesFalseOnceAndNeverSavesTheChoice() = runBlocking {
        val repository = repo()
        val replies = mutableListOf<Boolean>()
        val gate = WebsitePermissions(this, { true }, { fail() }, { fail() })
        gate.request(1, "https://example.com", listOf(SiteCapability.CAMERA), false, repository, { true }, replies::add)
        assertNotNull(gate.prompt)
        gate.cancel(1)
        yield()
        assertEquals(listOf(false), replies)
        assertNull(gate.prompt)
        assertEquals(SitePermission.ASK, repo().get("https://example.com").camera)
    }

    @Test fun navigationWhileTheRememberedChoiceIsBeingWrittenRepliesOnceAndDoesNotSaveIt() = runBlocking {
        val repository = repo()
        val release = CompletableDeferred<Unit>()
        val gate = WebsitePermissions(this, { true }, { fail("No OS prompt expected") }, { fail() })
        gate.persistChoice = { repo, origin, transform -> release.await(); repo.update(origin, transform) }
        val replies = mutableListOf<Boolean>()
        gate.request(1, "https://example.com", listOf(SiteCapability.PROTECTED_MEDIA), false, repository,
            { true }) { replies += it }
        gate.respond(true, true)
        yield()
        gate.cancel(1) // navigation invalidates the prompt while the write is still pending
        assertEquals(listOf(false), replies)
        release.complete(Unit)
        repeat(20) { yield() }
        assertEquals("the late write must not re-enable a choice the page was never granted", listOf(false), replies)
        assertEquals(SitePermission.ASK, repo().get("https://example.com").protectedMedia)
    }

    @Test fun cancellingAQueuedRequestByIdRepliesFalseButTheFirstStillCompletes() = runBlocking {
        val repository = repo()
        val release = CompletableDeferred<Unit>()
        val gate = WebsitePermissions(this, { true }, { fail("No OS prompt expected") }, { fail() })
        gate.persistChoice = { repo, origin, transform -> release.await(); repo.update(origin, transform) }
        val replies = mutableListOf<Pair<Int, Boolean>>()
        gate.request(1, "https://example.com", listOf(SiteCapability.PROTECTED_MEDIA), false, repository,
            { true }) { replies += 1 to it }
        gate.respond(true, true)
        yield()
        gate.request(2, "https://example.com", listOf(SiteCapability.PROTECTED_MEDIA), false, repository,
            { true }) { replies += 2 to it }
        gate.cancel(2) // the second request is queued behind the first request's pending write
        assertEquals(listOf(2 to false), replies)
        release.complete(Unit)
        withTimeout(5_000) { while (replies.size < 2) yield() }
        assertEquals(listOf(1 to true, 2 to false), replies.sortedBy { it.first })
        assertEquals(SitePermission.ALLOW, repo().get("https://example.com").protectedMedia)
    }

    @Test fun navigationBeforeTheDecisionCoroutineStartsReleasesPendingAndLetsTheNextRequestThrough() = runBlocking {
        val repository = repo()
        var current = true
        val replies = mutableListOf<Pair<Int, Boolean>>()
        val gate = WebsitePermissions(this, { true }, { fail("No OS prompt expected") }, { fail() })
        gate.request(1, "https://example.com", listOf(SiteCapability.PROTECTED_MEDIA), false, repository,
            { current }) { replies += 1 to it }
        gate.respond(true, true)
        current = false // navigation before the launched persistence coroutine starts
        yield()
        assertEquals(listOf(1 to false), replies)
        assertNull(gate.prompt)
        current = true
        gate.request(2, "https://two.example", listOf(SiteCapability.CAMERA), false, repository,
            { true }) { replies += 2 to it }
        assertNotNull("a stale pending request must not swallow the next request", gate.prompt)
        gate.respond(true, false)
        yield()
        assertEquals(listOf(1 to false, 2 to true), replies)
        assertEquals(SitePermission.ASK, repository.get("https://example.com").protectedMedia)
    }

    @Test fun cancelledPersistReleasesPendingAndLetsTheNextRequestThrough() = runBlocking {
        val repository = repo()
        val gate = WebsitePermissions(this, { true }, { fail("No OS prompt expected") }, { fail() })
        gate.persistChoice = { _, _, _ -> throw kotlinx.coroutines.CancellationException("cancelled write") }
        val replies = mutableListOf<Pair<Int, Boolean>>()
        gate.request(1, "https://example.com", listOf(SiteCapability.PROTECTED_MEDIA), false, repository,
            { true }) { replies += 1 to it }
        gate.respond(true, true)
        repeat(20) { yield() }
        assertEquals(listOf(1 to false), replies)
        assertNull(gate.prompt)
        gate.request(2, "https://two.example", listOf(SiteCapability.PROTECTED_MEDIA), false, repository,
            { true }) { replies += 2 to it }
        assertNotNull("cancellation must not leave a stale pending request", gate.prompt)
        gate.respond(true, false)
        yield()
        assertEquals(listOf(1 to false, 2 to true), replies)
    }

    @Test fun globalCancelFromReplyDoesNotPromptTheQueuedRequest() = runBlocking {
        val repository = repo()
        val release = CompletableDeferred<Unit>()
        val gate = WebsitePermissions(this, { true }, { fail("No OS prompt expected") }, { fail() })
        gate.persistChoice = { repo, origin, transform -> release.await(); repo.update(origin, transform) }
        val replies = mutableListOf<Pair<Int, Boolean>>()
        gate.request(1, "https://example.com", listOf(SiteCapability.PROTECTED_MEDIA), false, repository,
            { true }) { allowed ->
                replies += 1 to allowed
                gate.cancel()
            }
        gate.respond(true, true)
        yield()
        gate.request(2, "https://two.example", listOf(SiteCapability.CAMERA), false, repository,
            { true }) { replies += 2 to it }
        release.complete(Unit)
        withTimeout(5_000) { while (replies.size < 2) yield() }
        repeat(10) { yield() }
        assertEquals(listOf(1 to true, 2 to false), replies.sortedBy { it.first })
        assertNull(gate.prompt)
    }

    @Test fun throwingQueuedCallbackDoesNotCorruptLaterRequests() = runBlocking {
        val repository = repo()
        val release = CompletableDeferred<Unit>()
        val gate = WebsitePermissions(this, { true }, { fail("No OS prompt expected") }, { fail() })
        gate.persistChoice = { repo, origin, transform -> release.await(); repo.update(origin, transform) }
        val replies = mutableListOf<Pair<Int, Boolean>>()
        gate.request(1, "https://example.com", listOf(SiteCapability.PROTECTED_MEDIA), false, repository,
            { true }) { replies += 1 to it }
        gate.respond(true, true)
        yield()
        gate.request(2, "https://two.example", listOf(SiteCapability.CAMERA), false, repository,
            { true }) { replies += 2 to it; throw IllegalStateException("callback failure") }
        gate.request(3, "https://three.example", listOf(SiteCapability.CAMERA), false, repository,
            { true }) { replies += 3 to it }
        assertEquals(listOf(2 to false), replies)
        release.complete(Unit)
        withTimeout(5_000) { while (gate.prompt == null) yield() }
        assertEquals(listOf(1 to true, 2 to false), replies.sortedBy { it.first })
        gate.respond(true, false) // request 3 is now waiting for its own prompt
        yield()
        assertEquals(listOf(1 to true, 2 to false, 3 to true), replies.sortedBy { it.first })
        // A throwing callback discarded by cancel must not block the next request either.
        val release2 = CompletableDeferred<Unit>()
        gate.persistChoice = { r, origin, transform -> release2.await(); r.update(origin, transform) }
        gate.request(4, "https://four.example", listOf(SiteCapability.PROTECTED_MEDIA), false, repository,
            { true }) { replies += 4 to it }
        gate.respond(true, true)
        yield()
        gate.request(5, "https://five.example", listOf(SiteCapability.CAMERA), false, repository,
            { true }) { replies += 5 to it; throw IllegalStateException("queued callback failure") }
        gate.cancel()
        assertNull(gate.prompt)
        assertEquals(listOf(1 to true, 2 to false, 3 to true, 4 to false, 5 to false), replies.sortedBy { it.first })
        release2.complete(Unit)
        repeat(20) { yield() }
        assertEquals(listOf(1 to true, 2 to false, 3 to true, 4 to false, 5 to false), replies.sortedBy { it.first })
        gate.request(6, "https://six.example", listOf(SiteCapability.CAMERA), false, repository,
            { true }) { replies += 6 to it }
        assertNotNull(gate.prompt)
        gate.respond(true, false)
        yield()
        assertEquals(6 to true, replies.last())
    }

    @Test fun navigationDuringPersistenceRepliesFalseOnceButCommittedChoiceStaysSavedAndNextRequestWorks() = runBlocking {
        val repository = repo()
        val release = CompletableDeferred<Unit>()
        var current = true
        val gate = WebsitePermissions(this, { true }, { fail("No OS prompt expected") }, { fail() })
        gate.persistChoice = { repo, origin, transform -> release.await(); repo.update(origin, transform) }
        val replies = mutableListOf<Pair<Int, Boolean>>()
        gate.request(1, "https://example.com", listOf(SiteCapability.PROTECTED_MEDIA), false, repository,
            { current }) { replies += 1 to it }
        gate.respond(true, true)
        yield()
        current = false // the page navigated while the confirmed choice was being written
        release.complete(Unit)
        withTimeout(5_000) { while (replies.isEmpty()) yield() }
        repeat(10) { yield() }
        assertEquals("reply of the invalidated request is always false and once", listOf(1 to false), replies)
        assertEquals("the user-confirmed preference is committed independently of request validity",
            SitePermission.ALLOW, repo().get("https://example.com").protectedMedia)
        current = true
        gate.request(2, "https://two.example", listOf(SiteCapability.CAMERA), false, repository,
            { true }) { replies += 2 to it }
        assertNotNull(gate.prompt)
        gate.respond(true, false)
        yield()
        assertEquals(listOf(1 to false, 2 to true), replies)
    }

    @Test fun cancellingTheOldRequestThenRequestingAgainPromptsNormally() = runBlocking {
        val granted = mutableSetOf<String>()
        val requested = mutableListOf<List<String>>()
        val replies = mutableListOf<Pair<Int, Boolean>>()
        val gate = WebsitePermissions(this, granted::contains, { requested += it.toList() }, { fail() })
        gate.request(1, "https://one.example", listOf(SiteCapability.CAMERA), false, repo(), { true }) { replies += 1 to it }
        assertNotNull(gate.prompt)
        gate.cancel(1)
        gate.request(2, "https://two.example", listOf(SiteCapability.CAMERA), false, repo(),
            { true }) { replies += 2 to it }
        assertNotNull("a new request after cancelling an unanswered prompt must prompt", gate.prompt)
        assertEquals(listOf(1 to false), replies)
        gate.onRuntimeResult() // no runtime prompt is active; a late result is ignored
        assertNotNull(gate.prompt)
        assertEquals(listOf(1 to false), replies)
        gate.respond(true, false)
        assertEquals(1, requested.size)
        granted += Manifest.permission.CAMERA
        gate.onRuntimeResult()
        yield()
        assertEquals(listOf(1 to false, 2 to true), replies)
        assertNull(gate.prompt)
    }

    @Test fun lateRuntimeResultForAnOldRequestDoesNotGrantTheNewOne() = runBlocking {
        val granted = mutableSetOf<String>()
        val replies = mutableListOf<Pair<Int, Boolean>>()
        val gate = WebsitePermissions(this, granted::contains, { }, { fail() })
        gate.request(1, "https://one.example", listOf(SiteCapability.CAMERA), false, repo(), { true }) { replies += 1 to it }
        gate.respond(true, false)
        gate.cancel() // Android prompt still outstanding for request 1
        granted += Manifest.permission.CAMERA
        gate.request(2, "https://two.example", listOf(SiteCapability.CAMERA), false, repo(), { true }) { replies += 2 to it }
        assertEquals(listOf(1 to false, 2 to false), replies)
        gate.onRuntimeResult() // belongs to the cancelled request 1
        yield()
        assertEquals(listOf(1 to false, 2 to false), replies)
        gate.request(3, "https://three.example", listOf(SiteCapability.CAMERA), false, repo(), { true }) { replies += 3 to it }
        assertNotNull(gate.prompt)
        gate.cancel()
        yield()
        assertEquals(listOf(1 to false, 2 to false, 3 to false), replies)
    }
    @Test fun requestDuringTheDismissalOfThePreviousOneKeepsTheLatestPromptAndCompletesEveryCallbackOnce() = runBlocking {
        val repository = repo()
        val replies = mutableListOf<Pair<Int, Boolean>>()
        val gate = WebsitePermissions(this, { true }, { fail("No OS prompt expected") }, { fail() })
        gate.request(1, "https://one.example", listOf(SiteCapability.CAMERA), false, repository,
            { true }) { allowed ->
            replies += 1 to allowed
            // The dismissed request's callback starts a third request while request 2 is still
            // inside its own replacement of request 1.
            gate.request(3, "https://three.example", listOf(SiteCapability.CAMERA), false, repository,
                { true }) { replies += 3 to it }
        }
        gate.request(2, "https://two.example", listOf(SiteCapability.CAMERA), false, repository,
            { true }) { replies += 2 to it }
        assertEquals("https://three.example", gate.prompt?.origin)
        gate.respond(false, false)
        yield()
        assertEquals(listOf(1 to false, 2 to false, 3 to false), replies.sortedBy { it.first })
        assertNull(gate.prompt)
        gate.request(4, "https://four.example", listOf(SiteCapability.CAMERA), false, repository,
            { true }) { replies += 4 to it }
        assertNotNull(gate.prompt)
        gate.respond(false, false)
        yield()
        assertEquals(listOf(1 to false, 2 to false, 3 to false, 4 to false), replies.sortedBy { it.first })
    }

}
