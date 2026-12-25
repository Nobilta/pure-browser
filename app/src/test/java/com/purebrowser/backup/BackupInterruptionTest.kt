package com.purebrowser.backup

import com.purebrowser.App
import com.purebrowser.tabs.TabManager
import com.purebrowser.download.closeAndAwait
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** An interrupted export must not turn its partial bytes into an importable backup. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
@LooperMode(LooperMode.Mode.PAUSED)
class BackupInterruptionTest {
    private val app get() = RuntimeEnvironment.getApplication() as App

    @Before fun vault() = runBlocking {
        app.passwords.initialize()
        app.passwords.protect("interrupt-master".toCharArray())
    }

    @After fun close() {
        app.downloadHandler.closeAndAwait()
        app.filterController.close()
        app.bookmarks.close()
        app.history.close()
    }

    @Test fun encodedStreamCutMidwayIsRejectedAndLeavesTheSourceDataAlone() {
        val export = runBlocking { app.settingsTransfer.collectMigration("test", TabManager().snapshotMetadata()) }
        val bookmarksBefore = app.bookmarks.countBookmarks()
        val historyBefore = app.history.countHistory()
        val fullBytes = EncryptedBackup.encode(export, "interrupt-test".toCharArray()).toByteArray()
        val buffer = ByteArrayOutputStream()
        val limit = fullBytes.size / 2
        val cut = object : OutputStream() {
            var written = 0
            override fun write(b: Int) {
                if (written >= limit) throw IOException("simulated process cut")
                buffer.write(b); written++
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (written + len > limit) {
                    val take = limit - written
                    if (take > 0) buffer.write(b, off, take)
                    written = limit
                    throw IOException("simulated process cut")
                }
                buffer.write(b, off, len); written += len
            }
        }
        assertThrows(IOException::class.java) {
            EncryptedBackup.encode(export, "interrupt-test".toCharArray(), cut)
        }
        val partial = buffer.toByteArray()
        assertEquals(limit, partial.size)
        val failure = runCatching {
            EncryptedBackup.decode({ ByteArrayInputStream(partial) }, "interrupt-test".toCharArray())
        }.exceptionOrNull()
        assertNotNull("an interrupted file must not decode", failure)
        assertEquals(bookmarksBefore, app.bookmarks.countBookmarks())
        assertEquals(historyBefore, app.history.countHistory())
    }
}
