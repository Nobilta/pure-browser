package com.purebrowser.migration

import android.app.Application
import android.content.Context
import android.os.Bundle
import com.purebrowser.R
import com.purebrowser.backup.ApplyResult
import com.purebrowser.migration.PackageMigrationModel.Stage
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PackageMigrationTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun failedGroupsKeepMigrationWordingAndRecognizeDetailedSearchErrors() {
        assertEquals(R.string.package_migration_group_search, groupLabel("search"))
        assertEquals(R.string.search_engine_web, groupLabel("webSearch"))
        assertEquals(R.string.context_search_image, groupLabel("imageSearch"))
        assertEquals(groupLabel("library"), groupLabel("bookmarks"))
        assertEquals(groupLabel("library"), groupLabel("history"))
        assertEquals(R.string.package_migration_group_other, groupLabel("unrecognized"))
    }

    @Test fun onlyTheAcknowledgedSnapshotCanBeDiscardedAndAcknowledgementIsRepeatable() {
        val prefs = PackageMigration.preferences(context)
        prefs.edit().putString("secret", "secret").putString("digest", "expected").commit()
        val file = PackageMigration.backupFile(context)
        file.writeText("encrypted backup")
        assertThrows(IllegalArgumentException::class.java) { PackageMigration.complete(context, "wrong") }
        assertTrue(file.exists())
        assertNotNull(PackageMigration.pending(context))
        PackageMigration.complete(context, "expected")
        PackageMigration.complete(context, "expected")
        assertFalse(file.exists())
        assertNull(PackageMigration.pending(context))
        assertTrue(prefs.getBoolean("delivered", false))
    }

    @Test fun skipDisablesHandoffWithoutRemovingOriginalDataOrAcknowledgingIt() {
        val prefs = PackageMigration.preferences(context)
        prefs.edit().putBoolean("prepare_failed", true).putString("secret", "secret").putString("digest", "digest").commit()
        val tabs = context.getSharedPreferences("normal_tabs", Context.MODE_PRIVATE)
        tabs.edit().putString("tabs", "old tabs").commit()
        PackageMigration.backupFile(context).writeText("temporary file")
        PackageMigration.skip(context)
        assertTrue(prefs.getBoolean("skipped", false))
        assertFalse(prefs.contains("prepare_failed"))
        assertFalse(prefs.contains("delivered"))
        assertNull(PackageMigration.pending(context))
        assertFalse(PackageMigration.backupFile(context).exists())
        assertEquals("old tabs", tabs.getString("tabs", null))
    }

    @Test fun interruptedAttemptCannotAutomaticallyRunAgain() {
        assertTrue(PackageMigration.beginReceiving(context))
        assertFalse(PackageMigration.beginReceiving(context))
        assertFalse(PackageMigration.preferences(context).contains("imported"))
    }

    @Test fun partialImportKeepsRestoredTabsWithoutAcknowledgingOrRepeatingTheImport() {
        val prefs = PackageMigration.preferences(context)
        assertTrue(PackageMigration.beginReceiving(context))
        val partial = ApplyResult(listOf("tabs"), listOf("passwords"))
        assertFalse(PackageMigration.finishReceiving(context, partial, "digest") { error("Unexpected acknowledgement") })
        assertTrue(prefs.getBoolean("restore_tabs", false))
        assertFalse(prefs.contains("imported"))
        assertFalse(PackageMigration.beginReceiving(context))
    }

    @Test fun failedTabWriteDoesNotForceRestorationOfPreviousTabs() {
        val result = ApplyResult(listOf("browser"), listOf("tabs"))
        assertFalse(PackageMigration.finishReceiving(context, result, "digest") { error("Unexpected acknowledgement") })
        assertFalse(PackageMigration.preferences(context).contains("restore_tabs"))
    }

    @Test fun onlyNonNullReceiptAfterCommittedImportPermitsAutomaticRemoval() {
        val prefs = PackageMigration.preferences(context)
        val success = ApplyResult(listOf("tabs"), emptyList())
        for (reply in listOf(null, Bundle.EMPTY)) {
            prefs.edit().clear().commit()
            assertTrue(PackageMigration.beginReceiving(context))
            val confirmed = PackageMigration.finishReceiving(context, success, "digest") { digest ->
                assertEquals("digest", digest)
                assertEquals(digest, prefs.getString("imported", null))
                assertTrue(prefs.getBoolean("restore_tabs", false))
                reply
            }
            assertEquals(reply != null, confirmed)
            assertFalse(PackageMigration.beginReceiving(context))
        }
    }

    @Test fun providerFailureCannotInvalidateACompletedImport() {
        val prefs = PackageMigration.preferences(context)
        assertTrue(PackageMigration.beginReceiving(context))
        assertThrows(SecurityException::class.java) {
            PackageMigration.finishReceiving(context, ApplyResult(listOf("tabs"), emptyList()), "digest") {
                throw SecurityException("Provider removed")
            }
        }
        assertTrue(prefs.getBoolean("restore_tabs", false))
        assertEquals("digest", prefs.getString("imported", null))
        assertFalse(PackageMigration.beginReceiving(context))
    }

    @Test fun onlyConfirmedPreWriteFailuresPermitRetry() {
        val noGroupsCompleted = ApplyResult(emptyList(), listOf("browser"))
        val restored = ApplyResult(listOf("tabs"), emptyList())
        val partial = ApplyResult(listOf("tabs"), listOf("passwords"))
        assertEquals(Stage.RETRYABLE, PackageMigrationModel.receptionStage(false, null, false))
        assertEquals(Stage.RETRYABLE, PackageMigrationModel.receptionStage(true,
            noGroupsCompleted.copy(rejectedBeforeWrite = true), false))
        assertEquals(Stage.INCOMPLETE, PackageMigrationModel.receptionStage(true, noGroupsCompleted, false))
        assertEquals(Stage.INCOMPLETE, PackageMigrationModel.receptionStage(true, null, false))
        assertEquals(Stage.INCOMPLETE, PackageMigrationModel.receptionStage(true, partial, false))
        assertEquals(Stage.UNCONFIRMED, PackageMigrationModel.receptionStage(true, restored, false))
        assertEquals(Stage.DONE, PackageMigrationModel.receptionStage(true, restored, true))
    }

    @Test fun previouslyUsedNewAppRequiresReplacementConsent() {
        assertFalse(PackageMigration.hasBrowserData(context))
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("welcome_seen", true).commit()
        assertTrue(PackageMigration.hasBrowserData(context))
    }

    @Test fun incompletePreparationIsNeverOffered() {
        val prefs = PackageMigration.preferences(context)
        prefs.edit().putString("secret", "secret").commit()
        PackageMigration.backupFile(context).writeText("partial")
        assertNull(PackageMigration.pending(context))
    }
}
