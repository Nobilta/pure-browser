package com.purebrowser.migration

import android.content.Context
import com.purebrowser.App
import com.purebrowser.backup.SettingsBackupException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** The bridge's automatic migration must fail as a whole when any required group is unreadable. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
@LooperMode(LooperMode.Mode.PAUSED)
class PackageMigrationPrepareTest {
    private val app get() = RuntimeEnvironment.getApplication() as App

    @After fun close() {
        app.downloadHandler.close()
        app.filterController.close()
        app.bookmarks.close()
        app.history.close()
    }

    @Test fun unreadableGroupFailsPreparationWithoutWritingAHandoffFile() {
        runBlocking { app.passwords.initialize() }
        app.getSharedPreferences("search_engines", Context.MODE_PRIVATE).edit()
            .putString("custom_engines", "{not json").commit()
        val error = assertThrows(SettingsBackupException::class.java) {
            runBlocking { PackageMigration.prepare(app) }
        }
        assertEquals(listOf("webSearch"), error.groups)
        assertNull("no prepared secret may be offered", PackageMigration.pending(app))
        assertFalse("no partial handoff file may exist", PackageMigration.backupFile(app).exists())
    }
}
