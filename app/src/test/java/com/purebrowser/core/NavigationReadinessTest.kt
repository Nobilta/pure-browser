package com.purebrowser.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NavigationReadinessTest {
    private class PendingNavigation(scope: TestScope) {
        val privacy = CompletableDeferred<Boolean>()
        val scripts = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val readiness = NavigationReadiness(
            scope = scope,
            privacyReady = { privacy.isCompleted },
            preparePrivacy = { privacy.await() },
            scriptsReady = { scripts.isCompleted },
            prepareScripts = { scripts.await() },
            refreshScripts = { events += "refresh" },
        )
    }

    @Test fun onlyTheLatestPrivacyNavigationRunsAfterCleanup() = runTest {
        val pending = PendingNavigation(this)
        assertTrue(pending.readiness.awaitPrivacy { pending.events += "old" })
        runCurrent()
        assertTrue(pending.readiness.awaitPrivacy { pending.events += "new" })
        runCurrent()
        pending.privacy.complete(true)
        runCurrent()
        assertEquals(listOf("new"), pending.events)
        assertFalse(pending.readiness.awaitPrivacy { fail("ready actions belong to the caller") })
    }

    @Test fun incomingActionDuringCleanupDoesNotReplaceInitialRestore() = runTest {
        val pending = PendingNavigation(this)
        pending.readiness.restoreInitialTab { pending.events += "restore" }
        runCurrent()
        assertTrue(pending.readiness.awaitPrivacy { pending.events += "incoming" })
        pending.privacy.complete(true)
        runCurrent()
        assertEquals(listOf("restore", "incoming"), pending.events)
    }

    @Test fun retryRestoresTheAttachedTabBeforeOpeningOnlyTheLatestWaitingLink() = runTest {
        val pending = PendingNavigation(this)
        pending.readiness.restoreInitialTab { fail("stale restore") }
        pending.readiness.awaitPrivacy(onDiscard = { pending.events += "superseded" }) { fail("old link") }
        runCurrent()
        pending.readiness.awaitPrivacy(onDiscard = { fail("retry discarded the link") }) { pending.events += "link" }
        runCurrent()
        pending.privacy.complete(true)
        pending.readiness.restoreAfterProfileRetry { pending.events += "attached" }
        runCurrent()
        assertEquals(listOf("superseded", "attached", "link"), pending.events)
    }

    @Test fun leavingTheFailedProfileCancelsItsLinkAndRestoreEvenIfReadinessArrives() = runTest {
        val pending = PendingNavigation(this)
        pending.readiness.restoreInitialTab { fail("private restore") }
        pending.readiness.awaitPrivacy(onDiscard = { pending.events += "discard" }) { fail("private link") }
        runCurrent()
        pending.readiness.cancelPrivacy()
        pending.privacy.complete(true)
        runCurrent()
        pending.readiness.restoreAfterProfileRetry { pending.events += "normal" }
        assertEquals(listOf("discard", "normal"), pending.events)
    }

    @Test fun scriptsRefreshBeforeOnlyTheLatestDeferredNavigation() = runTest {
        val pending = PendingNavigation(this)
        pending.readiness.awaitScripts { pending.events += "old" }
        runCurrent()
        pending.readiness.awaitScripts { pending.events += "new" }
        runCurrent()
        pending.scripts.complete(Unit)
        runCurrent()
        assertEquals(listOf("refresh", "new"), pending.events)
        assertFalse(pending.readiness.awaitScripts { fail("already initialized") })
        assertEquals(listOf("refresh", "new", "refresh"), pending.events)
    }

    @Test fun selectedTabRestoresBeforeTheLatestActionAtBothBoundaries() = runTest {
        for (privacyBoundary in listOf(true, false)) {
            val pending = PendingNavigation(this)
            if (privacyBoundary) {
                pending.readiness.awaitTabPrivacy { pending.events += "old-tab" }
                pending.readiness.awaitPrivacy { pending.events += "obsolete" }
                pending.readiness.awaitTabPrivacy { pending.events += "selected-tab" }
                pending.readiness.awaitPrivacy { pending.events += "latest" }
                pending.privacy.complete(true)
            } else {
                pending.readiness.awaitTabScripts { pending.events += "old-tab" }
                pending.readiness.awaitScripts { pending.events += "obsolete" }
                pending.readiness.awaitTabScripts { pending.events += "selected-tab" }
                pending.readiness.awaitScripts { pending.events += "latest" }
                pending.scripts.complete(Unit)
            }
            runCurrent()
            assertEquals(listOf("selected-tab", "latest"), pending.events.filterNot { it == "refresh" })
        }
    }

    @Test fun cancellingScriptPreparationAlsoDropsTheOldProfilesRestore() = runTest {
        val pending = PendingNavigation(this)
        pending.readiness.awaitTabScripts { fail("old profile") }
        runCurrent()
        pending.readiness.cancelScripts()
        pending.readiness.awaitScripts { pending.events += "new-profile" }
        pending.scripts.complete(Unit)
        runCurrent()
        assertEquals(listOf("refresh", "new-profile"), pending.events)
    }

    @Test fun aReadyRequestSupersedesWorkStillQueuedOnTheMainDispatcher() = runTest {
        for (privacyBoundary in listOf(true, false)) {
            val pending = PendingNavigation(this)
            if (privacyBoundary) {
                pending.readiness.awaitTabPrivacy { pending.events += "restore" }
                pending.readiness.awaitPrivacy { pending.events += "obsolete" }
                runCurrent()
                pending.privacy.complete(true)
                if (!pending.readiness.awaitPrivacy { pending.events += "latest" }) pending.events += "latest"
            } else {
                pending.readiness.awaitTabScripts { pending.events += "restore" }
                pending.readiness.awaitScripts { pending.events += "obsolete" }
                runCurrent()
                pending.scripts.complete(Unit)
                if (!pending.readiness.awaitScripts { pending.events += "latest" }) pending.events += "latest"
            }
            runCurrent()
            assertEquals(listOf("restore", "latest"), pending.events.filterNot { it == "refresh" })
        }
    }

    @Test fun switchingProfilesCancelsScriptsButCanFinishPrivacyCleanup() = runTest {
        val pending = PendingNavigation(this)
        pending.readiness.awaitPrivacy { pending.events += "privacy" }
        pending.readiness.awaitScripts { pending.events += "old-profile" }
        runCurrent()
        pending.readiness.cancelScripts()
        pending.scripts.complete(Unit)
        pending.privacy.complete(true)
        runCurrent()
        assertEquals(listOf("privacy"), pending.events)
    }

    @Test fun failedPreparationWaitsForAnotherNavigationInsteadOfRetryingAutomatically() = runTest {
        var ready = false
        var attempts = 0
        val events = mutableListOf<String>()
        val readiness = NavigationReadiness(this, { true }, { true }, { ready },
            { attempts++ }, { events += "refresh" })
        assertTrue(readiness.awaitScripts { events += "failed action" })
        runCurrent()
        assertEquals(1, attempts)
        assertTrue(events.isEmpty())
        assertTrue(readiness.awaitScripts { events += "retry" })
        ready = true
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(listOf("refresh", "retry"), events)
    }

    @Test fun finishingHostCanDeclineNavigationAfterPrivacyCleanup() = runTest {
        val pending = PendingNavigation(this)
        pending.readiness.awaitPrivacy { fail("host is finishing") }
        runCurrent()
        pending.privacy.complete(false)
        runCurrent()
        assertTrue(pending.events.isEmpty())
    }

    @Test fun destroyingTheOwningScopeCancelsBothWaits() = runTest {
        val window = TestScope(testScheduler)
        val pending = PendingNavigation(window)
        var discarded = 0
        pending.readiness.awaitPrivacy(onDiscard = { discarded++ }) { fail("window was destroyed") }
        pending.readiness.awaitScripts(onDiscard = { discarded++ }) { fail("window was destroyed") }
        runCurrent()
        window.cancel()
        pending.privacy.complete(true)
        pending.scripts.complete(Unit)
        runCurrent()
        assertTrue(pending.events.isEmpty())
        assertEquals(0, discarded)
    }

    @Test fun replacingAWaitDiscardsOnlyTheSupersededRequest() = runTest {
        for (privacyBoundary in listOf(true, false)) {
            val pending = PendingNavigation(this)
            val discarded = mutableListOf<String>()
            if (privacyBoundary) {
                pending.readiness.awaitPrivacy(onDiscard = { discarded += "old" }) { pending.events += "old" }
                runCurrent()
                pending.readiness.awaitPrivacy { pending.events += "new" }
            } else {
                pending.readiness.awaitScripts(onDiscard = { discarded += "old" }) { pending.events += "old" }
                runCurrent()
                pending.readiness.awaitScripts { pending.events += "new" }
            }
            runCurrent()
            assertEquals(listOf("old"), discarded)
            pending.privacy.complete(true)
            pending.scripts.complete(Unit)
            runCurrent()
            assertEquals(listOf("new"), pending.events.filterNot { it == "refresh" })
            assertEquals(listOf("old"), discarded)
        }
    }
}
