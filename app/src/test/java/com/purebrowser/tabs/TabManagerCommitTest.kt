package com.purebrowser.tabs

import android.app.Application
import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TabManagerCommitTest.CommitApp::class)
class TabManagerCommitTest {
    class CommitApp : Application() {
        @Volatile var failNextCommit = false
        val rejectedCommits = AtomicInteger()
        private val wrappers = mutableMapOf<String, SharedPreferences>()

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val delegate = super.getSharedPreferences(name, mode)
            if (name != "commit_tabs") return delegate
            return synchronized(wrappers) { wrappers.getOrPut(name) { wrapPreferences(delegate) } }
        }

        private fun wrapPreferences(delegate: SharedPreferences): SharedPreferences = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            val result = invoke(delegate, method, args)
            if (method.name == "edit") wrapEditor(result as SharedPreferences.Editor) else result
        } as SharedPreferences

        private fun wrapEditor(delegate: SharedPreferences.Editor): SharedPreferences.Editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader, arrayOf(SharedPreferences.Editor::class.java),
        ) { proxy, method, args ->
            // Expose the changed map before reporting failure, as Android does before disk I/O.
            // The writer must undo that value before the next read or grant comparison.
            if (method.name == "commit" && failNextCommit) {
                failNextCommit = false
                delegate.apply()
                rejectedCommits.incrementAndGet()
                false
            } else {
                val result = invoke(delegate, method, args)
                if (method.name in setOf("putString", "putInt", "putLong", "remove", "clear")) proxy else result
            }
        } as SharedPreferences.Editor

        private fun invoke(target: Any, method: Method, args: Array<Any?>?): Any? = try {
            method.invoke(target, *(args.orEmpty()))
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }

    @Test fun identicalRetryAfterFailedPinWriteStillAcquiresAndReleasesTheGrant() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as CommitApp
        val manager = TabManager()
        val uri = android.net.Uri.parse("content://files.example/index.html")
        fun hasAccess() = app.contentResolver.persistedUriPermissions.any { it.uri == uri }
        try {
            manager.currentTab!!.localDocumentUri = uri
            manager.setPinned(0, true)
            for (pinned in listOf(true, false)) {
                if (!pinned) manager.setPinned(0, false)
                app.failNextCommit = true
                manager.saveMetadata(app, "commit_tabs").join()
                assertEquals(!pinned, hasAccess())
                manager.saveMetadata(app, "commit_tabs").join()
                assertEquals(pinned, hasAccess())
            }
        } finally {
            manager.cleanup()
        }
    }

    @Test fun failedCommitPreservesStoredStateAndTheNextSaveRetriesTheLatestSnapshot() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as CommitApp
        val prefs = app.getSharedPreferences("commit_tabs", Application.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val manager = TabManager()
        val baselineReader = TabManager()
        val afterFailureReader = TabManager()
        val restored = TabManager()
        ShadowLog.reset()
        try {
            // 1. Persist a known baseline snapshot.
            manager.currentTab!!.url = "https://persisted-before.example/"
            withTimeout(2_000) { manager.saveMetadata(app, "commit_tabs").join() }
            val baselineTabs = prefs.getString("tabs", null)
            assertNotNull(baselineTabs)
            assertTrue(baselineReader.restoreMetadata(app, "commit_tabs"))
            assertEquals(listOf("https://persisted-before.example/"), baselineReader.tabs.map { it.url })

            // 2. A failed commit on a modified snapshot leaves the previously stored bytes intact.
            manager.createTab("https://draft-during-failure.example/")
            app.failNextCommit = true
            val failedSave = manager.saveMetadata(app, "commit_tabs")
            withTimeout(2_000) { failedSave.join() }
            assertFalse(failedSave.isCancelled)
            assertFalse("forced failure was not exercised", app.failNextCommit)
            assertEquals(1, app.rejectedCommits.get())
            assertEquals(baselineTabs, prefs.getString("tabs", null))
            assertTrue(ShadowLog.getLogsForTag("TabManager").any { it.msg.contains("commit failed") })

            // Restoring from storage yields the old state, not the rejected snapshot.
            assertTrue(afterFailureReader.restoreMetadata(app, "commit_tabs"))
            assertEquals(listOf("https://persisted-before.example/"), afterFailureReader.tabs.map { it.url })
            assertEquals(0, afterFailureReader.currentIndex)

            // 3. Retrying after further in-memory changes persists the complete latest snapshot.
            manager.currentTab!!.url = "https://latest.example/"
            val retriedSave = manager.saveMetadata(app, "commit_tabs")
            withTimeout(2_000) { retriedSave.join() }
            assertFalse(retriedSave.isCancelled)
            assertNotEquals(baselineTabs, prefs.getString("tabs", null))
            assertTrue(restored.restoreMetadata(app, "commit_tabs"))
            assertEquals(
                listOf("https://persisted-before.example/", "https://latest.example/"),
                restored.tabs.map { it.url },
            )
            assertEquals(manager.currentIndex, restored.currentIndex)
        } finally {
            manager.cleanup()
            baselineReader.cleanup()
            afterFailureReader.cleanup()
            restored.cleanup()
            prefs.edit().clear().commit()
            ShadowLog.reset()
        }
    }
}
