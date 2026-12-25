package com.purebrowser.data

import android.app.Application
import com.purebrowser.backup.LibraryBackup
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/**
 * Tree-dependent folder/bookmark mutations validate and write in one database transaction.
 * A library restore runs in its own transaction, so pausing a mutation after validation must
 * hold the restore until that transaction commits instead of letting it replace the tree in
 * between.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BookmarkFolderTransactionsTest {
    private fun restoredLibrary(folderId: Long): JSONObject = JSONObject()
        .put("bookmark_folders", JSONArray().put(JSONArray(listOf(folderId, 0, "Restored", 0))))
        .put("bookmarks", JSONArray().put(JSONArray(listOf(1L, "Restored bookmark", "https://restored.test", JSONObject.NULL, 100L, folderId, 0))))
        .put("history", JSONArray())

    private fun assertValidTree(manager: BookmarkManager, expectedBookmarkCount: Int) {
        val folders = manager.getFolders()
        BookmarkFolders.validate(folders)
        val ids = folders.map { it.id }.toSet()
        assertTrue(folders.all { it.parentId == 0L || it.parentId in ids })
        val bookmarks = manager.getAllBookmarks()
        assertEquals(expectedBookmarkCount, bookmarks.size)
        assertTrue(bookmarks.all { it.folderId == 0L || it.folderId in ids })
    }

    /** Runs [mutation] paused after tree validation while a restore is attempted on another thread. */
    private fun assertRestoreWaitsForMutation(
        seed: (BookmarkManager) -> Long,
        mutation: BookmarkManager.(Long) -> Unit,
        expectedAfterRestore: (BookmarkManager) -> Unit,
    ) {
        val context = RuntimeEnvironment.getApplication()
        val manager = BookmarkManager(context)
        val workers = Executors.newFixedThreadPool(2)
        val release = CountDownLatch(1)
        try {
            val id = seed(manager)
            val paused = CountDownLatch(1)
            manager.afterTreeValidation = {
                manager.afterTreeValidation = null
                check(Thread.holdsLock(manager)) { "tree validation must run inside the synchronized mutation" }
                paused.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "mutation release timed out" }
            }
            val restoreEntered = CountDownLatch(1)
            val restoreThread = AtomicReference<Thread?>()
            val restored = AtomicBoolean(false)
            // Exceptions propagate through Future.get instead of a racy plain field.
            val mutating = workers.submit { manager.mutation(id) }
            assertTrue("validation point not reached", paused.await(5, TimeUnit.SECONDS))
            val restoring = workers.submit {
                restoreThread.set(Thread.currentThread())
                restoreEntered.countDown()
                LibraryBackup.restore(context, restoredLibrary(70))
                restored.set(true)
            }
            assertTrue("restore thread did not start", restoreEntered.await(5, TimeUnit.SECONDS))
            // Lock-state probe: wait until the restore thread has actually entered and is blocked
            // on the critical section held by the paused mutation, rather than sleeping a fixed time.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var state = restoreThread.get()!!.state
            while (state != Thread.State.BLOCKED && state != Thread.State.WAITING && state != Thread.State.TIMED_WAITING) {
                assertFalse("restore replaced the tree while the mutation was validating and writing", restored.get())
                assertTrue("restore never attempted the locked critical section (last state=$state)", System.nanoTime() < deadline)
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
                state = restoreThread.get()!!.state
            }
            assertFalse("restore completed without waiting for the mutation commit", restored.get())
            release.countDown()
            mutating.get(5, TimeUnit.SECONDS)
            restoring.get(5, TimeUnit.SECONDS)
            assertTrue("restore did not complete after mutation commit", restored.get())
            assertValidTree(manager, 1)
            expectedAfterRestore(manager)
        } finally {
            release.countDown()
            manager.close()
            workers.shutdownNow()
            workers.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test fun addingAFolderCannotInterleaveWithARestore() = assertRestoreWaitsForMutation(
        seed = { it.addFolder("Root") },
        mutation = { parent -> addFolder("Child", parent) },
        expectedAfterRestore = { manager ->
            // The restore committed afterwards and fully replaced the library.
            assertEquals(listOf("Restored"), manager.getFolders().map { it.title })
            assertEquals(listOf("Restored bookmark"), manager.getAllBookmarks().map { it.title })
        },
    )

    @Test fun renamingAndMovingAFolderCannotInterleaveWithARestore() = assertRestoreWaitsForMutation(
        seed = { manager -> manager.addFolder("Root").also { manager.addFolder("Other", it) } },
        mutation = { id -> updateFolder(id, "Renamed", 0) },
        expectedAfterRestore = { manager ->
            assertEquals(listOf("Restored"), manager.getFolders().map { it.title })
            assertValidTree(manager, 1)
        },
    )

    @Test fun removingAFolderCannotInterleaveWithARestore() = assertRestoreWaitsForMutation(
        seed = { manager ->
            val root = manager.addFolder("Root")
            val child = manager.addFolder("Child", root)
            manager.addBookmark("Inside", "https://inside.test").let { bookmark ->
                manager.moveBookmarks(setOf(bookmark), child)
            }
            root
        },
        mutation = { id -> removeFolder(id) },
        expectedAfterRestore = { manager ->
            assertEquals(listOf("Restored"), manager.getFolders().map { it.title })
            assertValidTree(manager, 1)
        },
    )

    @Test fun movingBookmarksCannotInterleaveWithARestore() = assertRestoreWaitsForMutation(
        seed = { manager ->
            val folder = manager.addFolder("Root")
            manager.addBookmark("Keep", "https://keep.test").also { manager.moveBookmarks(setOf(it), folder) }
            folder
        },
        mutation = { folder ->
            val bookmark = addBookmark("Extra", "https://extra.test")
            moveBookmarks(setOf(bookmark), folder)
        },
        expectedAfterRestore = { manager ->
            assertEquals(listOf("Restored"), manager.getFolders().map { it.title })
            assertEquals(1, manager.getAllBookmarks().size)
        },
    )
}
