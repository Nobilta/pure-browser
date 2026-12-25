package com.purebrowser.password

import android.app.Application
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PasswordManualSaveTest {
    private val context get() = RuntimeEnvironment.getApplication() as Application
    private val alice = SavedPassword(id = "a", origin = "https://login.test", username = "alice", password = "pw-a")
    private val bob = SavedPassword(id = "b", origin = "https://login.test", username = "bob", password = "pw-b")

    private suspend fun vault(): PasswordStore {
        val store = PasswordStore(context)
        store.initialize(); store.protect("master".toCharArray())
        store.update { it.copy(entries = listOf(alice, bob)) }
        return store
    }

    @Test fun editingAnEntryOntoAnotherIdentityIsRejectedWithoutRemovingEitherEntry() = runBlocking {
        val store = vault()
        val file = File(context.noBackupFilesDir, "passwords.json")
        val ciphertext = file.readText()
        try {
            store.update { it.saveManualEntry(alice.copy(username = "bob", password = "pw-changed")) }
            fail("Duplicate identity")
        } catch (_: DuplicatePasswordException) { }
        assertEquals(listOf(alice, bob), store.snapshot().entries)
        assertEquals(ciphertext, file.readText())
    }

    @Test fun aNewEntryWithAnExistingWebsiteAndUsernameIsRejected() = runBlocking {
        val store = vault()
        try {
            store.update { it.saveManualEntry(SavedPassword(id = "c", origin = "https://login.test", username = "bob", password = "pw-c")) }
            fail("Duplicate identity")
        } catch (_: DuplicatePasswordException) { }
        assertEquals(listOf(alice, bob), store.snapshot().entries)
        store.update { it.saveManualEntry(SavedPassword(id = "c", origin = "https://login.test", username = "carol", password = "pw-c")) }
        assertEquals(listOf(alice, bob, SavedPassword(id = "c", origin = "https://login.test", username = "carol", password = "pw-c")),
            store.snapshot().entries)
    }

    @Test fun editingAnEntryToAFreeWebsiteAndUsernameUpdatesItInPlace() = runBlocking {
        val store = vault()
        val moved = alice.copy(origin = "https://other.test", username = "alice-2", password = "pw-new")
        store.update { it.saveManualEntry(moved) }
        assertEquals(listOf(moved, bob), store.snapshot().entries)
        assertEquals(listOf("a", "b"), store.snapshot().entries.map { it.id })
    }

    @Test fun changingOnlyThePasswordKeepsTheEntryAndSurvivesReopen() = runBlocking {
        val store = vault()
        val changed = alice.copy(password = "pw-changed")
        store.update { it.saveManualEntry(changed) }
        assertEquals(listOf(changed, bob), store.snapshot().entries)
        val cold = PasswordStore(context)
        cold.initialize()
        cold.unlock("master".toCharArray())
        assertEquals(listOf(changed, bob), cold.snapshot().entries)
    }
}
