package com.purebrowser.download

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import com.purebrowser.backup.BackupDownloads
import com.purebrowser.backup.BackupSettings
import com.purebrowser.backup.SettingsBackup
import com.purebrowser.backup.SettingsBackupCodec
import com.purebrowser.backup.SettingsBackupException
import java.io.ByteArrayInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ExternalDownloaderIntegrationTest {
    private fun installShareActivity(pkg: String): android.content.ComponentName {
        val shadow = org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication().packageManager)
        val component = android.content.ComponentName(pkg, "$pkg.Share")
        val appInfo = android.content.pm.ApplicationInfo().apply {
            packageName = pkg
            nonLocalizedLabel = "Local receiver"
        }
        shadow.installPackage(android.content.pm.PackageInfo().apply { packageName = pkg; applicationInfo = appInfo })
        shadow.addOrUpdateActivity(android.content.pm.ActivityInfo().apply {
            packageName = pkg
            name = component.className
            exported = true
            applicationInfo = appInfo
        })
        shadow.addIntentFilterForActivity(component, android.content.IntentFilter(Intent.ACTION_SEND).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addDataType("text/plain")
        })
        return component
    }

    @Test fun externalSettingsPersistAndRoundTripThroughBackupCodec() {
        val context = RuntimeEnvironment.getApplication()
        val repo = DownloadSettingsRepository(context)
        repo.setExternalTarget("org.freedownloadmanager.fdm", null)
        repo.setExternalProtocol(ExternalLaunchProtocol.SEND)
        repo.setExternalSkipConfirm(true)
        repo.setExternalPassHeaders(true)
        repo.setExternalPassCookies(true)
        val loaded = repo.load()
        assertEquals(ExternalDownloaderMode.SPECIFIC_APP, loaded.externalMode)
        assertEquals("org.freedownloadmanager.fdm", loaded.externalPackageName)
        assertEquals(ExternalLaunchProtocol.SEND, loaded.externalProtocol)
        assertTrue(loaded.externalSkipConfirm && loaded.externalPassCookies)
        assertEquals("org.freedownloadmanager.fdm", loaded.externalConfig().packageName)

        val backup = SettingsBackup(
            format = SettingsBackup.FORMAT_ID, schemaVersion = SettingsBackup.SCHEMA_VERSION,
            appVersion = "1.2.0", exportedAt = "2026-12-28T00:00:00Z",
            settings = BackupSettings(downloads = BackupDownloads(
                threadCount = 6, unmeteredOnly = true, directoryModeHint = "SYSTEM_DOWNLOADS",
                maxConcurrentDownloads = 4, speedLimitKib = 1024,
                externalMode = "CHOOSER", externalPackageName = "idm.internet.download.manager",
                externalActivityName = "", externalAppLabel = "1DM", externalProtocol = "VIEW",
                externalSkipConfirm = true, externalPassHeaders = true, externalPassCookies = false,
            )),
        )
        val decoded = decodeText(SettingsBackupCodec.encode(backup))
        val d = decoded.settings.downloads!!
        assertEquals("CHOOSER", d.externalMode)
        assertEquals("idm.internet.download.manager", d.externalPackageName)
        assertEquals("VIEW", d.externalProtocol)
        assertEquals(true, d.externalSkipConfirm)
        assertEquals(false, d.externalPassCookies)

        installShareActivity("idm.internet.download.manager")
        repo.importSettings(
            6, true, true, 4, 1024,
            externalMode = d.externalMode, externalPackageName = d.externalPackageName,
            externalActivityName = d.externalActivityName, externalAppLabel = d.externalAppLabel,
            externalProtocol = d.externalProtocol, externalSkipConfirm = d.externalSkipConfirm,
            externalPassHeaders = d.externalPassHeaders, externalPassCookies = d.externalPassCookies,
        )
        val imported = repo.load()
        assertEquals(ExternalDownloaderMode.CHOOSER, imported.externalMode)
        assertEquals("idm.internet.download.manager", imported.externalPackageName)
        assertFalse(imported.externalPassCookies)

        // Legacy backup without new fields leaves current external preferences unchanged.
        val legacy = SettingsBackup(
            format = SettingsBackup.FORMAT_ID, schemaVersion = SettingsBackup.SCHEMA_VERSION,
            appVersion = "1.1.0", exportedAt = "2026-12-28T00:00:00Z",
            settings = BackupSettings(downloads = BackupDownloads(threadCount = 4)),
        )
        val legacyD = decodeText(SettingsBackupCodec.encode(legacy)).settings.downloads!!
        assertNull(legacyD.externalMode)
        assertNull(legacyD.externalPassCookies)

        // Unknown external mode in a crafted file is rejected at decode time.
        val badJson = org.json.JSONObject(SettingsBackupCodec.encode(legacy)).apply {
            getJSONObject("settings").put("downloads", org.json.JSONObject().put("externalMode", "EVIL"))
        }.toString()
        assertThrows(SettingsBackupException::class.java) { decodeText(badJson) }
    }

    @Test fun directExternalSharesImplicitBudgetAndLeavesFailedHandoffClosed() {
        val handler = DownloadHandler(RuntimeEnvironment.getApplication())
        try {
            val coordinator = DownloadRequestCoordinator(handler, afterMetadataLoaded = { it() })
            fun req(url: String) = DownloadRequestCoordinator.Request(
                url = url, filename = "file.bin", mimeType = "application/octet-stream",
                userAgent = null, contentDisposition = null, referer = null, isPrivate = false,
                cookieHeader = null, sourceOrigin = "https://example.com",
            )
            var launched = 0
            for (i in 1..3) {
                val r = coordinator.submitDirectExternal(req("https://example.com/$i.bin")) { launched++; true }
                assertTrue(r is DownloadRequestCoordinator.SubmitResult.Confirm)
                assertNull(coordinator.pending.value)
            }
            assertEquals(3, launched)
            // Fourth implicit direct request exceeds MAX_IMPLICIT_DIALOGS (3) and never fires external intent.
            val blocked = coordinator.submitDirectExternal(req("https://example.com/4.bin")) { launched++; true }
            assertTrue(blocked is DownloadRequestCoordinator.SubmitResult.Intercepted)
            assertEquals(3, launched)

            coordinator.selectTab("tab-2")
            coordinator.submitDirectExternal(req("https://example.com/retry.bin")) { false }
            assertNull(coordinator.pending.value)
        } finally {
            handler.close()
        }
    }

    @Test fun explicitExternalFailureKeepsInlineResponseEditsAndDirectory() = runBlocking {
        val handler = DownloadHandler(RuntimeEnvironment.getApplication())
        try {
            val coordinator = DownloadRequestCoordinator(handler, afterMetadataLoaded = { it() })
            val stream = TrackingInputStream(byteArrayOf(1, 2, 3))
            val network = org.robolectric.shadows.ShadowNetwork.newInstance(17)
            val connectivity = RuntimeEnvironment.getApplication().getSystemService(android.net.ConnectivityManager::class.java)
            val capabilities = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
            org.robolectric.Shadows.shadowOf(capabilities).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            org.robolectric.Shadows.shadowOf(connectivity).setNetworkCapabilities(network, capabilities)
            val inline = DownloadResponse(stream, 3, network)
            val request = DownloadRequestCoordinator.Request(
                url = "https://example.com/post-result", filename = "out.zip", mimeType = "application/zip",
                userAgent = "UA", contentDisposition = null, referer = "https://example.com/page", isPrivate = false,
                cookieHeader = "sid=secret", sourceOrigin = "https://example.com",
                response = inline,
            )
            coordinator.submitFromUser(request)
            val directory = coordinator.pending.value!!.directory
            val uri = android.net.Uri.parse("content://provider/tree/primary%3AFilms")
            val destination = directory.select(uri)
            assertNotNull(destination)

            val messages = mutableListOf<String>()
            var launchedIntents = 0
            val launcher = ExternalDownloadCoordinator(
                RuntimeEnvironment.getApplication(),
                startActivity = { intent ->
                    assertFalse(stream.closed)
                    assertEquals("renamed.zip", intent.getStringExtra("extra_filename"))
                    launchedIntents++
                    throw ActivityNotFoundException("uninstalled")
                },
                message = { messages += it },
            )
            val settings = DownloadSettings(
                externalMode = ExternalDownloaderMode.SPECIFIC_APP,
                externalPackageName = "missing.downloader.app",
                externalAppLabel = "Missing App",
                externalPassHeaders = true,
                externalPassCookies = true,
            )
            val ok = launcher.launchExplicitFromPending(
                requestCoordinator = coordinator, request = request, filename = "renamed.zip",
                useSystemChooser = false, settings = settings,
            )
            assertFalse(ok)
            assertEquals(2, launchedIntents)
            val fallback = coordinator.pending.value!!
            assertTrue(fallback.externalUnavailable)
            assertEquals("renamed.zip", fallback.request.filename)
            assertSame(inline, fallback.request.response)
            assertSame(directory, fallback.directory)
            assertEquals(destination, fallback.directory.destination)
            assertEquals(1, messages.size)

            // A second failure with the same filename leaves an equal confirmation in StateFlow.
            val unavailableChooser = ExternalDownloadCoordinator(
                RuntimeEnvironment.getApplication(),
                startActivity = { throw ActivityNotFoundException("no chooser") },
                message = { messages += it },
            )
            assertFalse(unavailableChooser.launchExplicitFromPending(coordinator, fallback.request, "renamed.zip", true, settings))
            assertEquals(2, messages.size)
            assertFalse(stream.closed)
            val retry = coordinator.pending.value!!
            assertEquals(destination, retry.directory.destination)

            // A retry through the one-off chooser may not inherit the missing app's cookie grant.
            val launched = mutableListOf<Intent>()
            val chooser = ExternalDownloadCoordinator(
                RuntimeEnvironment.getApplication(), startActivity = { launched += it }, message = { fail(it) },
            )
            assertTrue(chooser.launchExplicitFromPending(coordinator, retry.request, "renamed.zip", true, settings))
            assertTrue(stream.closed)
            val inner = androidx.core.content.IntentCompat.getParcelableExtra(
                launched.single(), Intent.EXTRA_INTENT, Intent::class.java,
            )!!
            assertFalse(inner.hasExtra("extra_cookies"))
            assertFalse(inner.getStringArrayExtra("headers")!!.contains("Cookie"))
            assertNull(coordinator.pending.value)
            assertNull(directory.select(uri))
        } finally {
            handler.closeAndAwait()
        }
    }

    @Test fun cookiePermissionIsLocalAndBoundToTheChosenRecipient() {
        val context = RuntimeEnvironment.getApplication()
        val repo = DownloadSettingsRepository(context)
        repo.setExternalTarget("com.dv.adm", null)
        assertTrue(repo.setExternalPassCookies(true).externalConfig().passCookies)
        assertTrue(repo.setExternalTarget("com.dv.adm", null).externalPassCookies)
        repo.importSettings(4, false, true, externalPassHeaders = false)
        assertTrue(repo.load().externalPassCookies)
        assertFalse(repo.setExternalTarget("com.dv.adm", "com.dv.adm.AEditor").externalPassCookies)
        repo.setExternalPassCookies(true)
        assertFalse(repo.setExternalTarget("org.downloader", null).externalPassCookies)
        repo.setExternalPassCookies(true)
        assertFalse(repo.setExternalMode(ExternalDownloaderMode.INTERNAL).externalPassCookies)
        assertFalse(repo.setExternalMode(ExternalDownloaderMode.SPECIFIC_APP).externalPassCookies)
        repo.setExternalPassCookies(true)
        assertFalse(repo.setExternalMode(ExternalDownloaderMode.CHOOSER).externalPassCookies)
        assertFalse(repo.setExternalPassCookies(true).externalConfig().passCookies)

        repo.importSettings(4, false, true, externalMode = "SPECIFIC_APP",
            externalPackageName = "android", externalActivityName = "", externalPassCookies = true)
        assertFalse(repo.load().externalConfig().passCookies)
        repo.setExternalTarget("org.downloader", null)
        repo.setExternalPassCookies(true)
        repo.importSettings(4, false, true, externalPackageName = "com.dv.adm", externalPassCookies = true)
        assertFalse(repo.load().externalConfig().passCookies)
    }

    @Test fun invalidRememberedTargetIsDiscardedWithoutChangingInternalOrChooserMode() {
        val context = RuntimeEnvironment.getApplication()
        val repo = DownloadSettingsRepository(context)
        val installed = installShareActivity("org.example.downloader")
        for (mode in listOf(ExternalDownloaderMode.INTERNAL, ExternalDownloaderMode.CHOOSER)) {
            for (pkg in listOf(context.packageName, "org.example.missing", installed.packageName, "")) {
                repo.setExternalTarget(installed.packageName, installed.className)
                repo.setExternalPassCookies(true)
                repo.importSettings(null, null, false, externalMode = mode.name,
                    externalPackageName = pkg, externalActivityName = ".Missing", externalPassCookies = true)
                val restored = repo.load()
                assertEquals(mode, restored.externalMode)
                assertEquals("", restored.externalPackageName)
                assertEquals("", restored.externalActivityName)
                assertFalse(restored.externalPassCookies)
                assertEquals("", repo.setExternalMode(ExternalDownloaderMode.SPECIFIC_APP).externalPackageName)
            }
        }
    }

    @Test fun restoredRecipientUsesLocalLabelAndOnlyItsMatchingExportedActivity() {
        val context = RuntimeEnvironment.getApplication()
        val pkg = "org.example.downloader"
        val component = installShareActivity(pkg)
        val repo = DownloadSettingsRepository(context)
        repo.setExternalTarget(pkg, component.className)
        repo.importSettings(null, null, false, externalMode = "SPECIFIC_APP", externalAppLabel = "From backup")
        assertEquals(pkg, repo.load().externalPackageName)
        assertEquals("Local receiver", repo.load().externalAppLabel)
        val sent = mutableListOf<Intent>()
        val launcher = ExternalDownloadCoordinator(context, { sent += it }, { fail(it) })
        val params = ExternalDownloadParams("https://files.example/a")
        assertTrue(launcher.tryLaunch(params, repo.load().externalConfig()))
        assertEquals(Intent.ACTION_SEND, sent.single().action)
        assertEquals(component, sent.single().component)
        repo.importSettings(null, null, false, externalActivityName = ".Missing")
        assertEquals(ExternalDownloaderMode.INTERNAL, repo.load().externalMode)
        repo.setExternalTarget(pkg, null)
        repo.importSettings(null, null, false, externalPackageName = context.packageName)
        assertEquals(ExternalDownloaderMode.INTERNAL, repo.load().externalMode)
        assertThrows(IllegalArgumentException::class.java) { repo.setExternalTarget(context.packageName, null) }
    }

    @Test fun autoLaunchTriesShareAfterViewDenialAndClosesOnLifecycleFailure() {
        val context = RuntimeEnvironment.getApplication()
        val config = ExternalDownloadConfig(mode = ExternalDownloaderMode.SPECIFIC_APP, packageName = "org.example.receiver")
        val params = ExternalDownloadParams("https://files.example/a.zip")
        val launcher = ExternalDownloadCoordinator(context, {}, { fail(it) })
        val actions = mutableListOf<String?>()
        assertTrue(launcher.tryLaunch(params, config) { intent ->
            actions += intent.action
            if (intent.action == Intent.ACTION_VIEW) throw SecurityException()
        })
        assertEquals(listOf(Intent.ACTION_VIEW, Intent.ACTION_SEND), actions)
        assertFalse(launcher.tryLaunch(params, config) { throw IllegalStateException() })
        assertFalse(launcher.tryLaunch(params, config) { throw android.os.TransactionTooLargeException() })
        assertFalse(launcher.tryLaunch(params, config.copy(packageName = context.packageName)) { fail("Self handoff") })
        assertFalse(launcher.tryLaunch(params, ExternalDownloadConfig()) { fail("Internal mode cannot dispatch") })
    }

    @Test fun specificAppWithoutTargetNeverAutoLaunchesAndPackageValidationMatchesCodec() {
        val cfg = ExternalDownloadConfig(mode = ExternalDownloaderMode.SPECIFIC_APP, packageName = "", skipConfirmDialog = true)
        val params = ExternalDownloadParams("https://example.com/a.zip")
        assertEquals(
            ExternalFallbackReason.MISSING_TARGET,
            ExternalDownloaderIntentBuilder.automaticFallbackReason(params, cfg),
        )
        val repo = DownloadSettingsRepository(RuntimeEnvironment.getApplication())
        assertThrows(IllegalArgumentException::class.java) {
            repo.importSettings(4, false, true, externalPackageName = "com.测试")
        }
        assertThrows(SettingsBackupException::class.java) {
            val json = org.json.JSONObject(SettingsBackupCodec.encode(
                SettingsBackup(
                    format = SettingsBackup.FORMAT_ID, schemaVersion = SettingsBackup.SCHEMA_VERSION,
                    appVersion = "1.2.0", exportedAt = "2026-12-28T00:00:00Z",
                    settings = BackupSettings(downloads = BackupDownloads(externalPackageName = "com.测试")),
                ),
            )).toString()
            SettingsBackupCodec.decode { json.byteInputStream() }
        }
        // Importing SPECIFIC_APP for a package not installed on this device degrades safely to INTERNAL
        // and clears the stale package/activity/label so re-selecting SPECIFIC_APP opens the picker.
        repo.importSettings(
            4, false, true,
            externalMode = ExternalDownloaderMode.SPECIFIC_APP.name,
            externalPackageName = "com.not.installed.downloader",
            externalActivityName = "com.not.installed.Activity",
            externalAppLabel = "Missing DL",
        )
        val degraded = repo.load()
        assertEquals(ExternalDownloaderMode.INTERNAL, degraded.externalMode)
        assertEquals("", degraded.externalPackageName)
        assertEquals("", degraded.externalActivityName)
        assertEquals("", degraded.externalAppLabel)

        // Simplified externalConfig() always uses AUTO protocol, passHeaders=true, and skips confirm for external modes.
        // A backup without a valid recipient can never authorize sharing cookies.
        repo.importSettings(
            4, false, true,
            externalMode = ExternalDownloaderMode.SPECIFIC_APP.name,
            externalPackageName = "",
            externalPassHeaders = false,
            externalPassCookies = true,
        )
        val sanitizedImport = repo.load()
        assertEquals(ExternalDownloaderMode.INTERNAL, sanitizedImport.externalMode)
        assertFalse(sanitizedImport.externalPassCookies)
        assertEquals(ExternalLaunchProtocol.AUTO, sanitizedImport.externalConfig().protocol)
        assertTrue(sanitizedImport.externalConfig().passHeaders)
        assertFalse(sanitizedImport.externalConfig().passCookies)
        assertFalse(sanitizedImport.externalConfig().skipConfirmDialog)
        assertTrue(repo.setExternalMode(ExternalDownloaderMode.CHOOSER).externalConfig().skipConfirmDialog)

        // CHOOSER mode excludes PureBrowser's own MainActivity to prevent self-reentry loops.
        val captured = mutableListOf<Intent>()
        val launcher = ExternalDownloadCoordinator(
            RuntimeEnvironment.getApplication(),
            startActivity = { captured += it },
            message = {},
        )
        assertTrue(
            launcher.tryLaunch(
                ExternalDownloadParams("https://example.com/archive.zip"),
                ExternalDownloadConfig(mode = ExternalDownloaderMode.CHOOSER),
            ),
        )
        val excluded = androidx.core.content.IntentCompat.getParcelableArrayExtra(
            captured.single(),
            Intent.EXTRA_EXCLUDE_COMPONENTS,
            android.content.ComponentName::class.java,
        )
        assertNotNull(excluded)
        assertTrue(excluded!!.any { (it as? android.content.ComponentName)?.className == com.purebrowser.MainActivity::class.java.name })
    }

    private fun decodeText(text: String) = SettingsBackupCodec.decode { text.byteInputStream() }

    private class TrackingInputStream(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var closed = false
        override fun close() { closed = true; super.close() }
    }
}
