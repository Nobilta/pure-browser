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
import com.purebrowser.migration.PackageMigrationModel.Stage
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Bridge entry after a delivered handoff, including a new app later upgraded to a regular release. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
@LooperMode(LooperMode.Mode.PAUSED)
class PackageMigrationEntryTest {
    private val app get() = RuntimeEnvironment.getApplication() as App
    private val pm get() = app.packageManager
    private lateinit var originalPackageName: String

    @Before fun setUp() {
        originalPackageName = app.packageName
        clear()
        setPackageName(PackageMigration.OLD)
        val signature = Signature("1234")
        shadowOf(pm).installPackage(packageInfo(PackageMigration.OLD, 115, signature))
        installNew(116, receiver = false)
    }

    @After fun close() {
        clear()
        setPackageName(originalPackageName)
        app.downloadHandler.close()
        app.filterController.close()
        app.bookmarks.close()
        app.history.close()
    }

    private fun clear() {
        PackageMigration.preferences(app).edit().clear().commit()
        PackageMigration.backupFile(app).delete()
        app.getSharedPreferences("onboarding", 0).edit().clear().commit()
        app.deleteDatabase("browser.db")
    }

    private fun packageInfo(name: String, code: Long, signature: Signature) = PackageInfo().apply {
        packageName = name
        longVersionCode = code
        signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(signature)) }
    }

    private fun installNew(code: Long = 116, receiver: Boolean = false) {
        shadowOf(pm).installPackage(packageInfo(PackageMigration.NEW, code, Signature("1234")))
        val target = Intent().setComponent(android.content.ComponentName(PackageMigration.NEW,
            PackageMigrationActivity::class.java.name))
        shadowOf(pm).removeResolveInfosForIntent(target, PackageMigration.NEW)
        if (receiver) {
            val info = ResolveInfo().apply {
                activityInfo = ActivityInfo().apply {
                    packageName = PackageMigration.NEW
                    name = PackageMigrationActivity::class.java.name
                    exported = true
                }
            }
            shadowOf(pm).addResolveInfoForIntent(target, info)
        }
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

    /** Runs the ViewModel's background work until it leaves the transient extracting stage. */
    private fun awaitStage(model: PackageMigrationModel, condition: (Stage) -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition(model.stage)) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.currentTimeMillis() < deadline) { "Timed out in stage ${model.stage}" }
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun assertNoSecondHandoff() {
        val prefs = PackageMigration.preferences(app)
        assertNull("no new secret may be prepared", prefs.getString("secret", null))
        assertNull("no new handoff may be offered", PackageMigration.pending(app))
        assertFalse("no handoff file may be rebuilt", PackageMigration.backupFile(app).exists())
    }

    @Test fun receiverFixtureMatchesTheInstalledReceiverActivity() {
        assertTrue("new app must be trusted", PackageMigration.trustedPeer(app, PackageMigration.NEW))
        assertTrue("new app must be ready", PackageMigration.newAppReady(app))
        assertNull("a regular release has no exported receiver", PackageMigration.receiver(app))
        installNew(115, receiver = true)
        assertNotNull("the receiver activity must resolve when exported", PackageMigration.receiver(app))
        installNew(116, receiver = false)
        assertNull(PackageMigration.receiver(app))
    }

    @Test fun deliveredHandoffOpensTheUpgradedRegularReleaseDirectly() {
        val prefs = PackageMigration.preferences(app)
        prefs.edit().putBoolean("delivered", true).commit()
        val model = PackageMigrationModel(app)
        assertNotEquals(Stage.MANUAL, model.stage)
        awaitStage(model) { it == Stage.OPEN }
        assertEquals(Stage.OPEN, model.stage)
        assertNoSecondHandoff()
        // The regular release has no receiver: a delivered handoff never re-opens the import UI.
        setPackageName(PackageMigration.NEW)
        prefs.edit().putString("imported", "digest").commit()
        assertFalse(PackageMigration.shouldReceiveOnLaunch(app))
    }

    @Test fun regularReleaseInstalledWithoutEverUsingTheReceiverStillOffersManualExport() {
        val model = PackageMigrationModel(app)
        assertEquals(Stage.MANUAL, model.stage)
        assertNoSecondHandoff()
    }

    @Test fun userWhoSkippedTheHandoffKeepsTheOriginalBehaviour() {
        PackageMigration.preferences(app).edit().putBoolean("skipped", true).commit()
        val model = PackageMigrationModel(app)
        assertEquals(Stage.MANUAL, model.stage)
        assertNoSecondHandoff()

        // Returning from the system installer without migrating goes straight to the new app.
        model.installationReturned()
        assertEquals(Stage.OPEN, model.stage)
        assertNoSecondHandoff()
    }

    @Test fun uninstalledNewAppKeepsTheOriginalInstallPathForADeliveredHandoff() {
        PackageMigration.preferences(app).edit().putBoolean("delivered", true).commit()
        shadowOf(pm).removePackage(PackageMigration.NEW)
        assertFalse(PackageMigration.newAppReady(app))
        val model = PackageMigrationModel(app)
        awaitStage(model) { it != Stage.EXTRACTING && it != Stage.CHECKING && it != Stage.PREPARING }
        // The debug build has no embedded APK, so offering the install fails as before.
        assertEquals(Stage.INSTALL_FAILED, model.stage)
        assertNoSecondHandoff()
        assertTrue(PackageMigration.preferences(app).getBoolean("delivered", false))

        model.installationReturned()
        assertEquals(Stage.INSTALL, model.stage)
    }

    @Test fun installationReturnedChecksDeliveredBeforeOfferingManualExport() {
        PackageMigration.preferences(app).edit().putBoolean("delivered", true).commit()
        val model = PackageMigrationModel(app)
        model.installationReturned()
        assertEquals(Stage.OPEN, model.stage)

        // An undelivered handoff with a regular release still needs the manual export path.
        PackageMigration.preferences(app).edit().clear().commit()
        model.installationReturned()
        assertEquals(Stage.MANUAL, model.stage)
    }

    @Test fun firstHandoffWithReceiverAutoTransfersThenReopenLandsInManualWhenUnconfirmed() {
        installNew(115, receiver = true)
        val prefs = PackageMigration.preferences(app)
        prefs.edit().putString("secret", "sec").putString("digest", "dig1").commit()
        PackageMigration.backupFile(app).writeText("handoff", Charsets.UTF_8)

        // First open with receiver installed and handoff not yet started -> automatic TRANSFER.
        val first = PackageMigrationModel(app)
        awaitStage(first) { it == Stage.TRANSFER }
        assertEquals(Stage.TRANSFER, first.stage)
        assertFalse(PackageMigration.handoffStarted(app))

        // Dispatching transfer marks handoff_started and moves the old bridge to MANUAL.
        first.markHandoffStarted()
        first.handoffDispatched()
        assertTrue(PackageMigration.handoffStarted(app))
        assertEquals(Stage.MANUAL, first.stage)
        assertTrue(first.hasUnconfirmedReceiver)

        // Reopening the old bridge after the receiver failed or exited unconfirmed lands directly in MANUAL,
        // never auto-redirecting back to TRANSFER, and keeps the pending handoff intact.
        val reopened = PackageMigrationModel(app)
        assertEquals(Stage.MANUAL, reopened.stage)
        assertTrue(reopened.hasUnconfirmedReceiver)
        assertEquals("dig1", PackageMigration.pending(app)?.getString("digest"))
        assertTrue(PackageMigration.backupFile(app).exists())
        assertFalse(reopened.delivered)

        // Even installationReturned() stays in MANUAL while unconfirmed and already started.
        reopened.installationReturned()
        assertEquals(Stage.MANUAL, reopened.stage)
    }

    @Test fun deliveredHandoffWithReceiverStillInstalledPreservesTransferToDoneScreen() {
        installNew(115, receiver = true)
        PackageMigration.preferences(app).edit().putBoolean("delivered", true).commit()

        // User cancelled uninstall on DONE and reopens old bridge -> must still enter TRANSFER to reach DONE/remove.
        val model = PackageMigrationModel(app)
        awaitStage(model) { it == Stage.TRANSFER }
        assertEquals(Stage.TRANSFER, model.stage)
        assertTrue(model.delivered)
        assertFalse(model.hasUnconfirmedReceiver)
    }

    @Test fun directOpenQuerySetsHandoffStartedSoReopeningBridgeOffersManualExport() {
        installNew(115, receiver = true)
        PackageMigration.preferences(app).edit().putString("secret", "sec").putString("digest", "dig2").commit()
        PackageMigration.backupFile(app).writeText("handoff", Charsets.UTF_8)

        // Simulate receiver querying pending during --direct-open.
        PackageMigration.markHandoffStarted(app, "dig2")
        assertTrue(PackageMigration.handoffStarted(app))

        val reopened = PackageMigrationModel(app)
        assertEquals(Stage.MANUAL, reopened.stage)
        assertTrue(reopened.hasUnconfirmedReceiver)
    }

    @Test fun refreshDeliveredTransitionsManualToTransferOrOpenOnceCompleted() {
        installNew(115, receiver = true)
        val prefs = PackageMigration.preferences(app)
        prefs.edit().putString("secret", "sec").putString("digest", "dig3").putString("handoff_started", "dig3").commit()
        val model = PackageMigrationModel(app)
        assertEquals(Stage.MANUAL, model.stage)

        // Receiver completes handoff while bridge was in MANUAL.
        PackageMigration.complete(app, "dig3")
        model.refreshDelivered()
        assertEquals(Stage.TRANSFER, model.stage)

        // After upgrading to 1.0.0 regular release, reopening opens regular browser.
        installNew(116, receiver = false)
        val afterUpgrade = PackageMigrationModel(app)
        awaitStage(afterUpgrade) { it == Stage.OPEN }
        assertEquals(Stage.OPEN, afterUpgrade.stage)
    }

    @Test fun reextractApkHandlesMissingCachedApkCleanly() {
        PackageMigration.preferences(app).edit().putBoolean("delivered", true).commit()
        shadowOf(pm).removePackage(PackageMigration.NEW)
        val model = PackageMigrationModel(app)
        awaitStage(model) { it == Stage.INSTALL_FAILED }
        model.installationReturned()
        assertEquals(Stage.INSTALL, model.stage)
        // Debug build has no embedded APK asset; re-extracting a cleaned cached APK fails cleanly without crashing.
        model.reextractApk()
        awaitStage(model) { it == Stage.INSTALL_FAILED }
        assertEquals(Stage.INSTALL_FAILED, model.stage)
    }

    @Test fun activityDispatchHandoffMovesTransferToManualWhenUndelivered() {
        PackageMigration.preferences(app).edit()
            .putString("secret", "sec")
            .putString("digest", "dig-activity")
            .putBoolean("delivered", false)
            .commit()
        installNew(115, receiver = true)
        val controller = org.robolectric.Robolectric.buildActivity(PackageMigrationActivity::class.java).setup()
        try {
            val activity = controller.get()
            val model = androidx.lifecycle.ViewModelProvider(activity)[PackageMigrationModel::class.java]
            awaitStage(model) { it == Stage.TRANSFER || it == Stage.MANUAL }
            // Directly invoke dispatchHandoff() from Stage.TRANSFER and confirm transition to Stage.MANUAL.
            val stageSetter = PackageMigrationModel::class.java.getDeclaredField("stage\$delegate")
                .apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (stageSetter.get(model) as androidx.compose.runtime.MutableState<Stage>).value = Stage.TRANSFER
            val dispatch = PackageMigrationActivity::class.java.getDeclaredMethod("dispatchHandoff")
                .apply { isAccessible = true }
            dispatch.invoke(activity)
            assertTrue("dispatchHandoff must persist handoff_started", PackageMigration.handoffStarted(app))
            assertEquals("successful handoff dispatch must move undelivered bridge to MANUAL", Stage.MANUAL, model.stage)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
