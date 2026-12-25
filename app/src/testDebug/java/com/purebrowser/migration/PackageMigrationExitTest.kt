package com.purebrowser.migration

import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Looper
import com.purebrowser.App
import com.purebrowser.backup.ApplyResult
import com.purebrowser.migration.PackageMigrationModel.Stage
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/**
 * Exit paths of the one-shot receiver: a process restart, a reopen after a pre-write failure or
 * a partial write, and back from the result screens must keep the old app and never re-import.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
@LooperMode(LooperMode.Mode.PAUSED)
class PackageMigrationExitTest {
    private val app get() = RuntimeEnvironment.getApplication() as App
    private val pm get() = app.packageManager
    private lateinit var originalPackageName: String

    @Before fun setUp() {
        originalPackageName = app.packageName
        setPackageName(PackageMigration.NEW)
        PackageMigration.preferences(app).edit().clear().commit()
        PackageMigration.backupFile(app).delete()
        val signature = Signature("1234")
        shadowOf(pm).installPackage(packageInfo(PackageMigration.OLD, 115, signature))
        shadowOf(pm).installPackage(packageInfo(PackageMigration.NEW, 115, signature))
        val target = Intent().setComponent(android.content.ComponentName(PackageMigration.NEW,
            PackageMigrationActivity::class.java.name))
        shadowOf(pm).addResolveInfoForIntent(target, ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = PackageMigration.NEW
                name = PackageMigrationActivity::class.java.name
                exported = true
            }
        })
    }

    @After fun close() {
        PackageMigration.preferences(app).edit().clear().commit()
        PackageMigration.backupFile(app).delete()
        setPackageName(originalPackageName)
        app.downloadHandler.close()
        app.filterController.close()
        app.bookmarks.close()
        app.history.close()
    }

    private fun packageInfo(name: String, code: Long, signature: Signature) = PackageInfo().apply {
        packageName = name
        longVersionCode = code
        signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(signature)) }
    }

    private fun setPackageName(name: String) {
        val base = field(app, ContextWrapper::class.java, "mBase")
        val loaded = field(base, base.javaClass, "mPackageInfo")
        loaded.javaClass.getDeclaredField("mPackageName").apply { isAccessible = true }.set(loaded, name)
        assertEquals(name, app.packageName)
    }

    private fun field(target: Any, type: Class<*>, name: String): Any {
        var current: Class<*>? = type
        while (current != null) {
            try {
                return current.getDeclaredField(name).apply { isAccessible = true }.get(target)!!
            } catch (_: NoSuchFieldException) { current = current.superclass }
        }
        error("Missing field $name")
    }

    private fun idle() {
        val deadline = System.currentTimeMillis() + 5_000
        var quiet = 0
        while (quiet < 4 && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
            quiet++
        }
    }

    private fun launchModel(): PackageMigrationModel = PackageMigrationModel(app).also {
        val deadline = System.currentTimeMillis() + 5_000
        while (it.stage == Stage.CHECKING && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        idle()
    }

    /** A reopen sees the same persisted preferences, as the next process launch would. */
    private fun reopen(): PackageMigrationModel = launchModel()

    @Test fun claimedAttemptSurvivesAProcessExitWithoutRunningAgain() {
        assertTrue(PackageMigration.beginReceiving(app))
        val prefs = PackageMigration.preferences(app)
        assertTrue(prefs.getBoolean("finished_ui", false))
        // Simulated crash before any read or write: new process, same claimed state.
        val reopened = reopen()
        assertEquals(Stage.OPEN, reopened.stage)
        assertFalse(PackageMigration.beginReceiving(app))
        assertFalse(prefs.contains("imported"))
        assertFalse(prefs.getBoolean("restore_tabs", false))
    }

    @Test fun backFromRetryableKeepsTheOldAppAndDoesNotRetryOnReopen() {
        PackageMigration.preferences(app).edit()
            .putString("secret", "secret").putString("digest", "digest").commit()
        assertTrue(PackageMigration.beginReceiving(app))
        val failed = ApplyResult(emptyList(), listOf("browser", "passwords"))
        // Before the first write the result is RETRYABLE in the same window.
        assertEquals(Stage.RETRYABLE, PackageMigrationModel.receptionStage(false, failed, false))
        assertFalse(PackageMigration.finishReceiving(app, failed, "digest") { error("No acknowledgement") })
        val prefs = PackageMigration.preferences(app)
        // Back finishes the window without calling beginBrowsing: the claim remains.
        assertTrue(prefs.getBoolean("finished_ui", false))
        assertFalse(prefs.contains("imported"))
        assertEquals("digest", PackageMigration.pending(app)?.getString("digest"))

        val reopened = reopen()
        assertEquals(Stage.OPEN, reopened.stage)
        assertFalse(PackageMigration.beginReceiving(app))
        // The old app and the undelivered handoff are still intact for a manual backup.
        assertTrue(PackageMigration.trustedPeer(app, PackageMigration.OLD))
        assertFalse(prefs.getBoolean("delivered", false))
        assertFalse(PackageMigration.shouldReceiveOnLaunch(app))
    }

    @Test fun backFromIncompleteKeepsPartialWritesAndTheOldAppWithoutARepeatedImport() {
        assertTrue(PackageMigration.beginReceiving(app))
        val partial = ApplyResult(listOf("tabs"), listOf("passwords", "browser"))
        assertEquals(Stage.INCOMPLETE, PackageMigrationModel.receptionStage(true, partial, false))
        assertFalse(PackageMigration.finishReceiving(app, partial, "digest") { error("No acknowledgement") })
        val prefs = PackageMigration.preferences(app)
        assertTrue("successful tab write stays marked for the first launch", prefs.getBoolean("restore_tabs", false))
        assertFalse(prefs.contains("imported"))
        assertTrue(prefs.getBoolean("finished_ui", false))

        val reopened = reopen()
        // No failure screen is shown again and the import is not repeated.
        assertEquals(Stage.OPEN, reopened.stage)
        assertFalse(PackageMigration.beginReceiving(app))
        assertTrue(prefs.getBoolean("restore_tabs", false))
        assertTrue(PackageMigration.trustedPeer(app, PackageMigration.OLD))
    }

    @Test fun unexpectedReturnFromApplyWithoutAResultLandsInIncompleteThenOpensWithoutReimport() {
        assertTrue(PackageMigration.beginReceiving(app))
        // `receive` only calls finishReceiving with an outcome; an exception after writing starts
        // leaves the persisted state at the claimed attempt with no import recorded.
        assertEquals(Stage.INCOMPLETE, PackageMigrationModel.receptionStage(true, null, false))
        val prefs = PackageMigration.preferences(app)
        // Unknown outcome keeps the old app and does not record a completed import.
        assertFalse(prefs.contains("imported"))
        assertFalse(prefs.getBoolean("restore_tabs", false))
        assertFalse(prefs.getBoolean("delivered", false))
        assertTrue(prefs.getBoolean("finished_ui", false))
        assertEquals(Stage.OPEN, reopen().stage)
        assertFalse(PackageMigration.beginReceiving(app))
    }

    @Test fun aCompletedOrUnconfirmedImportOpensTheBrowserWithoutRequestingAnotherImport() {
        for (acknowledged in listOf(true, false)) {
            PackageMigration.preferences(app).edit().clear().commit()
            assertTrue(PackageMigration.beginReceiving(app))
            val done = ApplyResult(listOf("tabs"), emptyList())
            val confirmed = PackageMigration.finishReceiving(app, done, "digest") { if (acknowledged) android.os.Bundle.EMPTY else null }
            assertEquals(acknowledged, confirmed)
            val prefs = PackageMigration.preferences(app)
            if (acknowledged) {
                assertEquals("digest", prefs.getString("imported", null))
                assertFalse(prefs.getBoolean("finished_ui", false))
                assertEquals(Stage.DONE, reopen().stage)
            } else {
                // The receipt failed but the committed import remains recorded.
                assertEquals("digest", prefs.getString("imported", null))
                assertEquals(Stage.DONE, reopen().stage)
            }
            assertFalse(PackageMigration.beginReceiving(app))
            assertFalse(PackageMigration.shouldReceiveOnLaunch(app))
        }
    }

    @Test fun backIsOnlyInterceptedForReplacementConsent() {
        PackageMigration.preferences(app).edit().putBoolean("finished_ui", true).commit()
        val controller = Robolectric.buildActivity(PackageMigrationActivity::class.java).setup()
        try {
            idle()
            assertEquals("non-REPLACE stages let system back leave the window",
                false, controller.get().onBackPressedDispatcher.hasEnabledCallbacks())
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
