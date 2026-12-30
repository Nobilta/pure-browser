package com.purebrowser.password

import android.app.Application
import java.io.File
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PasswordAccessTest {
    @Test fun leavingTheWindowDiscardsAnActionWaitingForVaultInitialization() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val store = PasswordStore(context)
        val messages = mutableListOf<String>()
        val access = PasswordAccess(context, this, store, messages::add)
        var executed = false
        var cancelled = 0
        access.run(onCancel = { cancelled++ }) { executed = true }
        access.clear() // MainActivity.onStop clears the current window's password interaction.
        coroutineContext.job.children.toList().joinAll()
        assertFalse(executed)
        assertEquals(1, cancelled)
        assertTrue(messages.isEmpty())

        access.run { executed = true } // A fresh foreground action still works.
        coroutineContext.job.children.toList().joinAll()
        assertTrue(executed)
        assertEquals(1, cancelled)
    }

    @Test fun discardingLockedActionsReleasesTheirPendingResourcesOnce() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val store = PasswordStore(context)
        store.initialize()
        store.protect("master".toCharArray())
        store.lock()
        val access = PasswordAccess(context, this, store) { fail(it) }
        var cancelled = 0
        access.run(onCancel = { cancelled++ }) { fail("Locked action ran") }
        coroutineContext.job.children.toList().joinAll()
        access.clear()
        access.clear()
        assertEquals(1, cancelled)
    }
    @Test fun damagedVaultCanStillContinueToPartialBackupButOrdinaryPasswordActionsAbort() = runTest {
        val context = RuntimeEnvironment.getApplication()
        File(context.noBackupFilesDir, "passwords.json").writeText("{not json")
        val store = PasswordStore(context)
        val messages = mutableListOf<String>()
        val access = PasswordAccess(context, this, store, messages::add)
        var executed = false
        var cancelled = 0
        access.run(onCancel = { cancelled++ }, allowUnreadable = true) { executed = true }
        coroutineContext.job.children.toList().joinAll()
        assertTrue(access.loadFailed)
        assertTrue(executed)
        assertEquals(0, cancelled)
        assertTrue(messages.isEmpty())

        val ordinary = PasswordAccess(context, this, PasswordStore(context), messages::add)
        ordinary.run(onCancel = { cancelled++ }) { fail("ordinary action must not run on a damaged vault") }
        coroutineContext.job.children.toList().joinAll()
        assertEquals(1, cancelled)
        assertFalse(messages.isEmpty())
    }

    @Test fun aDamagedVaultContinuationIsCancelledIfTheWindowLeavesDuringInitialization() = runTest {
        val context = RuntimeEnvironment.getApplication()
        File(context.noBackupFilesDir, "passwords.json").writeText("{not json")
        val access = PasswordAccess(context, this, PasswordStore(context), { fail(it) })
        var executed = false
        var cancelled = 0
        access.run(onCancel = { cancelled++ }, allowUnreadable = true) { executed = true }
        access.clear() // the activity leaves before the failed initialize continuation resumes
        runCurrent()
        coroutineContext.job.children.toList().joinAll()
        assertFalse("a continuation from a cleared window must not start the export", executed)
        assertEquals(1, cancelled)
    }

    @Test fun awaitUnlockedCompletesOnClearWithoutLeavingAPendingDialog() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val store = PasswordStore(context)
        store.initialize()
        store.protect("master".toCharArray())
        store.lock()
        val access = PasswordAccess(context, this, store) { fail(it) }
        var outcome: Boolean? = null
        val waiter = launch { outcome = access.awaitUnlocked() }
        runCurrent()
        assertFalse(waiter.isCompleted)
        access.clear()
        runCurrent()
        waiter.join()
        assertEquals(false, outcome)
    }

    @Test fun cancellingScopeDuringInitializeInvokesOnCancel() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val childScope = kotlinx.coroutines.CoroutineScope(coroutineContext + kotlinx.coroutines.Job())
        val access = PasswordAccess(context, childScope, PasswordStore(context)) { fail(it) }
        var executed = false
        var cancelled = 0
        access.run(onCancel = { cancelled++ }) { executed = true }
        childScope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        runCurrent()
        assertFalse(executed)
        assertEquals(1, cancelled)
    }

}
