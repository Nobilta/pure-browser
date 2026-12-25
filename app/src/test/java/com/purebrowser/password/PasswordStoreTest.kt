package com.purebrowser.password

import android.app.Application
import java.io.File
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PasswordStoreTest {
    private val context get() = RuntimeEnvironment.getApplication() as Application
    private val entry = SavedPassword(origin = "https://login.test", username = "alice", password = "only-in-memory")

    @Test
    @Config(sdk = [29, 34])
    fun interruptedAtomicWriteRecoversThePreviousVault() = runBlocking {
        val store = PasswordStore(context)
        store.initialize(); store.protect("master".toCharArray())
        store.update { it.copy(entries = listOf(entry)) }
        val file = File(context.noBackupFilesDir, "passwords.json")
        val ciphertext = file.readBytes()
        // Android 10 first renames the committed file, then creates the new one.
        // A process death or failed create between these steps leaves only .bak.
        val backup = File(context.noBackupFilesDir, "passwords.json.bak")
        assertTrue(file.renameTo(backup))
        val cold = PasswordStore(context)
        cold.initialize()
        assertTrue(cold.state.value.protected)
        assertNull(cold.state.value.data)
        cold.unlock("master".toCharArray())
        assertEquals(listOf(entry), cold.snapshot().entries)
        assertArrayEquals(ciphertext, file.readBytes())
        assertFalse(backup.exists())
    }

    @Test fun rejectedUpdateRetainsThePublishedDataAndCiphertext() = runBlocking {
        val store = PasswordStore(context)
        store.initialize(); store.protect("master".toCharArray())
        store.update { it.copy(entries = listOf(entry)) }
        val before = store.snapshot()
        val file = File(context.noBackupFilesDir, "passwords.json")
        val ciphertext = file.readText()
        try {
            store.update { it.copy(entries = listOf(entry, entry)) }
            fail("Duplicate identity")
        } catch (_: IllegalArgumentException) { }
        assertEquals(before, store.snapshot())
        assertEquals(ciphertext, file.readText())
    }

    @Test fun wrongPasswordCannotChangeDataAndLockedVaultCannotExport() = runBlocking {
        val store = PasswordStore(context)
        store.initialize()
        store.protect("master".toCharArray())
        store.update { it.copy(entries = listOf(entry)) }
        assertFalse(File(context.noBackupFilesDir, "passwords.json").readText().contains(entry.password))
        store.lock()
        assertNull(store.state.value.data)
        try { store.snapshot(); fail("Locked export") } catch (_: IllegalStateException) { }
        try { store.unlock("wrong".toCharArray()); fail("Wrong password") } catch (_: AEADBadTagException) { }
        assertNull(store.state.value.data)
        store.unlock("master".toCharArray())
        assertEquals(listOf(entry), store.snapshot().entries)
        store.protect("changed".toCharArray())
        val cold = PasswordStore(context)
        cold.initialize()
        cold.unlock("changed".toCharArray())
        assertEquals(listOf(entry), cold.snapshot().entries)
    }

    @Test fun preparedImportSurvivesLockButCannotUndoAProtectionChange() = runBlocking {
        val store = PasswordStore(context)
        store.initialize(); store.protect("master".toCharArray())
        val imported = PasswordData(listOf(entry), setOf("https://ignored.test"), false)
        val prepared = store.prepareImport(imported)
        store.lock(); store.applyImport(prepared)
        assertNull(store.state.value.data)
        assertFalse(store.state.value.enabled)
        store.unlock("master".toCharArray())
        assertEquals(imported, store.snapshot())
        val empty = store.prepareImport(PasswordData())
        store.protect("changed".toCharArray())
        try { store.applyImport(empty); fail("Old protection") } catch (_: IllegalStateException) { }
        assertEquals(imported, store.snapshot())
    }

    @Test fun corruptVaultBlocksImportPreparationAndPreservesOriginalBytes() = runBlocking {
        val file = File(context.noBackupFilesDir, "passwords.json")
        val backup = File(file.path + ".bak")
        file.parentFile?.mkdirs()
        backup.delete()
        file.writeText("{corrupt-json-not-valid", Charsets.UTF_8)
        try {
            val store = PasswordStore(context)
            val result = runCatching { store.prepareImport(PasswordData(listOf(entry))) }
            assertTrue("Corrupt vault must fail prepareImport rather than silently resetting", result.isFailure)
            assertEquals("{corrupt-json-not-valid", file.readText(Charsets.UTF_8))
            assertNull("Failed load must not publish an empty vault", store.state.value.data)
        } finally {
            file.delete()
            backup.delete()
        }
    }

    @Test fun originsDoNotMergePortsSchemesOrSubdomains() {
        assertEquals("https://example.test", PasswordDataCodec.origin("HTTPS://EXAMPLE.TEST:443/path"))
        assertEquals("https://example.test:444", PasswordDataCodec.origin("https://example.test:444/path"))
        assertNotEquals(PasswordDataCodec.origin("https://a.example.test"), PasswordDataCodec.origin("https://b.example.test"))
        assertNotEquals(PasswordDataCodec.origin("http://example.test"), PasswordDataCodec.origin("https://example.test"))
        assertNull(PasswordDataCodec.origin("https://name:secret@example.test"))
        assertNull(PasswordDataCodec.origin("file:///private.html"))
    }

    @Test fun tamperedCiphertextAndWrongPurposeAreRejected() {
        val key = PasswordCrypto.derive("backup".toCharArray(), PasswordCrypto.salt())
        val encrypted = PasswordCrypto.seal("private".toByteArray(), key, "backup")
        assertEquals("private", PasswordCrypto.open(encrypted, key, "backup").toString(Charsets.UTF_8))
        assertThrows(AEADBadTagException::class.java) { PasswordCrypto.open(encrypted, key, "vault") }
        val bytes = PasswordCrypto.decode(encrypted.getString("data"))
        bytes[0] = (bytes[0].toInt() xor 1).toByte()
        encrypted.put("data", PasswordCrypto.encode(bytes))
        assertThrows(AEADBadTagException::class.java) { PasswordCrypto.open(encrypted, key, "backup") }
    }
}
