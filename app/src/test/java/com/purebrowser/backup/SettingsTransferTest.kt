package com.purebrowser.backup

import android.app.Application
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.lang.reflect.Proxy
import android.content.Context
import com.purebrowser.core.TextDownloader
import com.purebrowser.core.VideoFit
import com.purebrowser.data.BookmarkManager
import com.purebrowser.data.BrowserPreferencesRepository
import com.purebrowser.data.HistoryManager
import com.purebrowser.data.ImportedBookmark
import com.purebrowser.data.ImportedHistory
import com.purebrowser.data.ThemeMode
import com.purebrowser.download.DownloadSettingsRepository
import com.purebrowser.filter.FilterController
import com.purebrowser.filter.FilterSubscriptions
import com.purebrowser.home.HomeRepository
import com.purebrowser.home.HomepageMode
import com.purebrowser.search.SearchEngineManager
import com.purebrowser.site.SiteCapability
import com.purebrowser.site.SitePermission
import com.purebrowser.site.SiteSettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsTransferTest {
    @Test fun secureDnsRoutingExportsRestoresAndSurvivesLegacyImport() = runBlocking {
        val repository = BrowserPreferencesRepository(context)
        val settings = com.purebrowser.network.SecureDnsSettings(enabled = true,
            scope = com.purebrowser.network.SecureDnsScope.EXCLUDE, domains = "example.com\nservice.lan")
        repository.save(repository.load().copy(secureDns = settings))
        val filter = FilterController(context, 0)
        try {
            val transfer = transfer(filter, FilterSubscriptions(context), SiteSettingsRepository(context))
            val exported = transfer.collect("0.26.2").backup.settings.browser!!
            repository.save(repository.load().copy(secureDns = com.purebrowser.network.SecureDnsSettings()))
            val backup = SettingsBackupCodec.decode("""{"format":"pure-browser-settings","schemaVersion":1,"settings":{"browser":{}}}""")
            val result = transfer.apply(backup.copy(settings = backup.settings.copy(browser = exported)))
            assertTrue(result.failed.isEmpty())
            assertEquals(settings, repository.load().secureDns)
            transfer.apply(backup)
            assertEquals(settings, repository.load().secureDns)
        } finally { filter.close() }
    }

    @Test fun exportWaitsForSavedSubscriptionConfigurationWithoutExplicitInitialization() = runBlocking {
        val warm = FilterSubscriptions(context)
        assertTrue(warm.importConfiguration(mapOf("easylist" to false),
            listOf(Triple("Saved", "https://example.test/list", true))).ok)
        val cold = FilterSubscriptions(context)
        val filter = FilterController(context, 0)
        try {
            val result = transfer(filter, cold, SiteSettingsRepository(context)).collect("0.11")
            val settings = result.backup.settings
            assertEquals("Saved", settings.filtering!!.customSubscriptions!!.single().name)
            assertFalse(settings.filtering!!.builtIns!!.single { it.id == "easylist" }.enabled)
        } finally { filter.close() }
    }

    @Test fun competingImportReportsPreparedPasswordsAmongItsFailedGroups() = runBlocking {
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val filter = FilterController(context, 0).also { it.setEnabled(true) }
        try {
            val transfer = transfer(filter, FilterSubscriptions(context, filter, builtIns = emptyList()), SiteSettingsRepository(context)) {
                started.countDown()
                release.await()
            }
            val backup = SettingsBackupCodec.decode("""{"format":"pure-browser-settings","schemaVersion":1,"settings":{
                "filtering":{"customSubscriptions":[{"name":"Imported","url":"https://example.test/list","enabled":true}]}
            }}""")
            val first = async(Dispatchers.IO) { transfer.apply(backup) }
            try {
                assertTrue("First import never reached filter scheduling",
                    started.await(60, java.util.concurrent.TimeUnit.SECONDS))
                val prepared = com.purebrowser.password.PasswordStore.PreparedImport("unused", "")
                val rejected = transfer.apply(backup, prepared)
                assertTrue(rejected.rejectedBeforeWrite)
                assertEquals(listOf("filtering", "passwords"), rejected.failed)
                assertEquals(rejected.failed, rejected.unmigrated)
            } finally { release.countDown() }
            assertTrue(first.await().failed.isEmpty())
        } finally { filter.close() }
    }

    @Test fun successfulImportRequestsFirstDownloadsAndReportsTheirCount() = runBlocking {
        val filter = FilterController(context, 0).also { it.setEnabled(true) }
        val subscriptions = FilterSubscriptions(context, filter, builtIns = emptyList())
        var scheduled = 0
        try {
            val settingsTransfer = transfer(filter, subscriptions, SiteSettingsRepository(context)) { scheduled++ }
            val backup = SettingsBackupCodec.decode("""{"format":"pure-browser-settings","schemaVersion":1,"settings":{
                "filtering":{"customSubscriptions":[{"name":"Imported","url":"https://example.test/list","enabled":true}]}
            }}""")
            val result = settingsTransfer.apply(backup)
            assertEquals(listOf("filtering"), result.applied)
            assertTrue(result.failed.isEmpty())
            assertEquals(1, result.pendingFilterUpdates)
            assertEquals(1, scheduled)
        } finally { filter.close() }
    }

    private lateinit var context: Context

    private var library: BookmarkManager? = null
    private var visits: HistoryManager? = null

    /** A transfer wired to real stores for this test's context, including the library. */
    private fun transfer(
        filter: FilterController,
        subscriptions: FilterSubscriptions,
        sites: SiteSettingsRepository,
        onPendingFilterUpdates: () -> Unit = {},
    ): SettingsTransfer {
        val bookmarks = library ?: BookmarkManager(context).also { library = it }
        val history = visits ?: HistoryManager(context).also { visits = it }
        return SettingsTransfer(context, filter, subscriptions, sites, bookmarks, history, onPendingFilterUpdates)
    }

    @After fun releaseLibraryManagers() {
        // BrowserDatabase is process-wide: a reference left open would hand the next test
        // class this test's database instead of letting it open a fresh one.
        library?.close()
        library = null
        visits?.close()
        visits = null
    }

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        for (name in listOf(
            "browser_preferences", "browser_settings", "search_engines", "download_settings",
            "filter_settings", "custom_filters", "site_settings",
        )) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        File(context.filesDir, "filter_subscriptions").deleteRecursively()
        File(context.cacheDir, "filter_lists").deleteRecursively()
        clearLibrary()
    }

    @Test fun imageEnginesRoundTripAndOldBackupsKeepTheirSelection() = runBlocking {
        val filter = FilterController(context, 0)
        try {
            val images = SearchEngineManager(context, com.purebrowser.search.SearchEngineKind.IMAGE)
            val custom = images.addCustomEngine("Photo lookup", "https://example.com/?image={imageUrl}")
            images.setCurrentEngine(custom)
            val transfer = transfer(filter, FilterSubscriptions(context), SiteSettingsRepository(context))
            val exported = transfer.collect("0.22.2").backup
            val backup = SettingsBackupCodec.decode(SettingsBackupCodec.encode(exported))
            assertEquals(custom.id, backup.settings.search!!.currentImageEngineId)
            assertEquals(custom.searchUrlTemplate, backup.settings.search!!.customImageEngines!!.single().template)
            val invalid = backup.copy(settings = BackupSettings(search = BackupSearch(customImageEngines = listOf(
                backup.settings.search!!.customImageEngines!!.single().copy(template = "https://example.com/no-placeholder"),
            ))))
            org.junit.Assert.assertThrows(SettingsBackupException::class.java) {
                SettingsBackupCodec.decode(SettingsBackupCodec.encode(invalid))
            }
            val error = org.junit.Assert.assertThrows(SettingsBackupException::class.java) { runBlocking { transfer.preview(invalid) } }
            assertEquals(listOf("search"), error.groups)
            images.removeCustomEngine(custom.id)
            val result = transfer.apply(backup.copy(settings = BackupSettings(search = backup.settings.search)))
            assertTrue(result.failed.isEmpty())
            assertEquals(custom, images.getCurrentEngine())
            val old = SettingsBackupCodec.decode("""{"format":"pure-browser-settings","schemaVersion":1,
                "settings":{"search":{"currentEngineId":"google","customEngines":[]}}}""")
            assertTrue(transfer.apply(old).failed.isEmpty())
            assertEquals(custom, images.getCurrentEngine())
        } finally { filter.close() }
    }

    @Test fun roundTripRestoresEveryGroupOnAFreshDevice() = runBlocking {
        val filter = FilterController(context, 0)
        val subscriptions = FilterSubscriptions(context, filter) { _, _, _ ->
            TextDownloader.Response("! fixture\n||ads.example.com^\n", "\"v1\"", "yesterday")
        }
        val sites = SiteSettingsRepository(context)
        val preferences = BrowserPreferencesRepository(context)
        val encoded: String
        try {
            // --- Source device -------------------------------------------------
            preferences.save(preferences.load().copy(
                theme = ThemeMode.DARK,
                searchSuggestionsEnabled = false,
                privateSearchSuggestionsEnabled = true,
                incognitoEnabled = true,
                browserFullscreenEnabled = true,
                pullToRefresh = true,
                video = preferences.load().video.copy(preferredSpeed = 1.5f),
            ))
            val home = HomeRepository(context)
            home.saveMode(HomepageMode.FIXED_URL)
            home.saveFixedUrl("https://home.example.com/")
            home.saveRestoreLastSession(true)
            val engines = SearchEngineManager(context)
            val custom = engines.addCustomEngine(
                "Mine", "https://search.example.com/?q={query}", "https://suggest.example.com/complete?q={query}")
            engines.setCurrentEngineById(custom.id)
            DownloadSettingsRepository(context).apply {
                setThreadCount(3)
                setUnmeteredOnly(true)
            }
            filter.setEnabled(false)
            subscriptions.initialize()
            subscriptions.setAutoUpdate(false)
            subscriptions.setEnabled("easylist", false)
            assertTrue(subscriptions.add("Fixture", "https://filters.example.com/list.txt"))
            sites.update("https://site.example.com/", { it.copy(filtering = false, desktop = true, textZoom = 140) })
            sites.update("https://other.example.com/", {
                it.withPermission(SiteCapability.CAMERA, SitePermission.ALLOW)
            })

            encoded = SettingsBackupCodec.encode(transfer(filter, subscriptions, sites).collect("9.9.9").backup)

            // --- Target device: the same app with empty storage ----------------
            wipeStorage()
        } finally {
            filter.close()
        }
        val targetFilter = FilterController(context, 0)
        val targetSubscriptions = FilterSubscriptions(context, targetFilter) { _, _, _ ->
            throw IOException("The import path must not fetch anything")
        }
        val targetSites = SiteSettingsRepository(context)
        val result = transfer(targetFilter, targetSubscriptions, targetSites)
            .apply(SettingsBackupCodec.decode(encoded))
        try {
            assertEquals(
                listOf("browser", "home", "search", "downloads", "filtering", "sites"),
                result.applied,
            )
            assertTrue(result.failed.isEmpty())
            // The settings export never carries the library: it travels in a migration export.
            assertEquals(0, result.importedBookmarks)
            assertEquals(0, result.importedHistory)

            val restored = BrowserPreferencesRepository(context).load()
            assertEquals(ThemeMode.DARK, restored.theme)
            assertFalse(restored.searchSuggestionsEnabled)
            assertTrue(restored.privateSearchSuggestionsEnabled)
            assertEquals(1.5f, restored.video.preferredSpeed, 0f)
            assertTrue(restored.browserFullscreenEnabled)
            assertTrue(restored.pullToRefresh)

            val home = HomeRepository(context).loadSettings()
            assertEquals(HomepageMode.FIXED_URL, home.mode)
            assertEquals("https://home.example.com/", home.fixedUrl)
            assertTrue(home.restoreLastSession)

            val engines = SearchEngineManager(context)
            val engine = engines.getAvailableEngines().single { it.name == "Mine" }
            assertEquals("https://suggest.example.com/complete?q={query}", engine.suggestUrl)
            assertEquals(engine.id, engines.getCurrentEngine().id)

            val downloads = DownloadSettingsRepository(context).load()
            assertEquals(3, downloads.threadCount)
            assertTrue(downloads.unmeteredOnly)

            assertFalse(targetFilter.enabled.value)
            assertFalse(targetSubscriptions.autoUpdate.value)
            assertFalse(targetSubscriptions.subscriptions.value.single { it.id == "easylist" }.enabled)
            val importedList = targetSubscriptions.subscriptions.value.single { !it.builtIn }
            assertEquals("Fixture", importedList.name)
            assertEquals("https://filters.example.com/list.txt", importedList.url)
            assertTrue(importedList.enabled)

            // Permissions never leave the device; only migratable preferences return.
            val site = targetSites.entries.value.getValue("https://site.example.com")
            assertFalse(site.filtering)
            assertTrue(site.desktop)
            assertEquals(140, site.textZoom)
            assertEquals(SitePermission.ASK, site.camera)
            assertFalse(targetSites.entries.value.containsKey("https://other.example.com"))
        } finally {
            targetFilter.close()
        }
    }

    @Test fun absentGroupsKeepCurrentSettings() = runBlocking {
        val preferences = BrowserPreferencesRepository(context)
        preferences.save(preferences.load().copy(theme = ThemeMode.DARK, bottomAddressBar = true))
        HomeRepository(context).saveFixedUrl("https://current.example.com/")
        val engines = SearchEngineManager(context)
        val existing = engines.addCustomEngine("Existing", "https://existing.example.com/?q={query}")
        engines.setCurrentEngineById(existing.id)
        val filter = FilterController(context, 0)
        try {
            val backup = SettingsBackup(
                format = SettingsBackup.FORMAT_ID,
                schemaVersion = SettingsBackup.SCHEMA_VERSION,
                appVersion = "9.9.9",
                exportedAt = "2026-09-20T00:00:00Z",
                settings = BackupSettings(browser = BackupBrowser(theme = "LIGHT")),
            )
            val result = transfer(filter, FilterSubscriptions(context, filter), SiteSettingsRepository(context))
                .apply(backup)
            assertEquals(listOf("browser"), result.applied)
            assertTrue(result.failed.isEmpty())

            val restored = BrowserPreferencesRepository(context).load()
            assertEquals(ThemeMode.LIGHT, restored.theme)
            assertTrue(restored.bottomAddressBar)
            assertEquals("https://current.example.com/", HomeRepository(context).loadSettings().fixedUrl)
            val currentEngines = SearchEngineManager(context)
            assertEquals(existing.id, currentEngines.getCurrentEngine().id)
            assertEquals(1, currentEngines.getAvailableEngines().count { it.isCustom })
        } finally {
            filter.close()
        }
    }

    @Test fun importingAnOldFileThatTurnedRememberSpeedOffRestoresNormalSpeed() = runBlocking {
        val preferences = BrowserPreferencesRepository(context)
        preferences.save(preferences.load().copy(video = preferences.load().video.copy(preferredSpeed = 1.5f)))
        val filter = FilterController(context, 0)
        try {
            val transfer = transfer(filter, FilterSubscriptions(context, filter), SiteSettingsRepository(context))
            val legacy = SettingsBackupCodec.decode("""{"format":"pure-browser-settings","schemaVersion":1,
                "settings":{"browser":{"video":{"rememberSpeed":false,"preferredSpeed":1.5}}}}""")
            val result = transfer.apply(legacy)
            assertEquals(listOf("browser"), result.applied)
            assertTrue(result.failed.isEmpty())
            assertEquals(1f, BrowserPreferencesRepository(context).load().video.preferredSpeed, 0f)
        } finally { filter.close() }
    }

    @Test fun anImportedDefaultSpeedReplacesTheSpeedSavedOnTheDevice() = runBlocking {
        val preferences = BrowserPreferencesRepository(context)
        preferences.save(preferences.load().copy(video = preferences.load().video.copy(preferredSpeed = 1.5f)))
        val filter = FilterController(context, 0)
        try {
            val transfer = transfer(filter, FilterSubscriptions(context, filter), SiteSettingsRepository(context))
            val backup = SettingsBackupCodec.decode("""{"format":"pure-browser-settings","schemaVersion":1,
                "settings":{"browser":{"video":{"preferredSpeed":1.0}}}}""")
            assertTrue(transfer.apply(backup).failed.isEmpty())
            assertEquals(1f, BrowserPreferencesRepository(context).load().video.preferredSpeed, 0f)
        } finally { filter.close() }
    }

    @Test fun aCurrentExportKeepsTheSavedSpeedThroughAFullRoundTrip() = runBlocking {
        val preferences = BrowserPreferencesRepository(context)
        preferences.save(preferences.load().copy(video = preferences.load().video.copy(preferredSpeed = 1.5f)))
        val filter = FilterController(context, 0)
        val encoded: String
        try {
            val backup = transfer(filter, FilterSubscriptions(context, filter), SiteSettingsRepository(context))
                .collect("1.0.0").backup
            assertEquals(1.5f, backup.settings.browser!!.video!!.preferredSpeed!!, 0f)
            encoded = SettingsBackupCodec.encode(backup)
        } finally { filter.close() }
        wipeStorage()
        val targetFilter = FilterController(context, 0)
        try {
            val result = transfer(targetFilter, FilterSubscriptions(context, targetFilter),
                SiteSettingsRepository(context)).apply(SettingsBackupCodec.decode(encoded))
            assertTrue(result.failed.isEmpty())
            assertEquals(1.5f, BrowserPreferencesRepository(context).load().video.preferredSpeed, 0f)
        } finally { targetFilter.close() }
    }

    @Test fun pullToRefreshImportKeepsTheDeviceValueWhenAbsentAndAppliesExplicitFalse() = runBlocking {
        val preferences = BrowserPreferencesRepository(context)
        preferences.save(preferences.load().copy(pullToRefresh = true))
        val filter = FilterController(context, 0)
        try {
            val transfer = transfer(filter, FilterSubscriptions(context, filter), SiteSettingsRepository(context))
            fun backup(browser: BackupBrowser) = SettingsBackup(
                format = SettingsBackup.FORMAT_ID,
                schemaVersion = SettingsBackup.SCHEMA_VERSION,
                appVersion = "9.9.9",
                exportedAt = "2026-09-20T00:00:00Z",
                settings = BackupSettings(browser = browser),
            )
            val legacy = transfer.apply(backup(BackupBrowser(theme = "DARK")))
            assertEquals(listOf("browser"), legacy.applied)
            assertTrue("A file without the key keeps the device preference",
                BrowserPreferencesRepository(context).load().pullToRefresh)
            val off = transfer.apply(backup(BackupBrowser(pullToRefresh = false)))
            assertEquals(listOf("browser"), off.applied)
            assertFalse("An explicit false must turn the device preference off",
                BrowserPreferencesRepository(context).load().pullToRefresh)
            transfer.apply(backup(BackupBrowser(pullToRefresh = true)))
            assertTrue(BrowserPreferencesRepository(context).load().pullToRefresh)
        } finally { filter.close() }
    }

    @Test fun sitesImportResetsUnlistedOriginsAndKeepsPermissions() = runBlocking {
        val sites = SiteSettingsRepository(context)
        sites.update("https://a.example.com/", {
            it.copy(filtering = false, userAgent = "DeviceUA/1.0")
                .withPermission(SiteCapability.CAMERA, SitePermission.ALLOW)
        })
        sites.update("https://b.example.com/", {
            it.copy(desktop = true, javaScript = false, userAgent = "UnlistedUA/1.0")
        })
        sites.update("https://c.example.com/", { it.copy(userAgent = "DeviceC/1.0") })
        val backup = SettingsBackup(
            format = SettingsBackup.FORMAT_ID,
            schemaVersion = SettingsBackup.SCHEMA_VERSION,
            appVersion = "9.9.9",
            exportedAt = "2026-09-20T00:00:00Z",
            settings = BackupSettings(sites = listOf(
                BackupSite("https://a.example.com", BackupSitePreferences(
                    filtering = true, userAgent = BackupOptional.Present("BackupUA/1.0"))),
                BackupSite("https://c.example.com", BackupSitePreferences(
                    javaScript = false, userAgent = BackupOptional.Present(null))),
            )),
        )
        val filter = FilterController(context, 0)
        try {
            val result = transfer(filter, FilterSubscriptions(context, filter), sites).apply(backup)
            assertEquals(listOf("sites"), result.applied)
            assertTrue(result.failed.isEmpty())

            val a = sites.entries.value.getValue("https://a.example.com")
            assertTrue(a.filtering)
            assertEquals(SitePermission.ALLOW, a.camera)
            // A UA in the file replaces the device's; a null in the file clears the override.
            assertEquals("BackupUA/1.0", a.userAgent)
            // b is unlisted: migratable choices reset, the entry becomes all-default and drops.
            assertFalse(sites.entries.value.containsKey("https://b.example.com"))
            val c = sites.entries.value.getValue("https://c.example.com")
            assertFalse(c.javaScript)
            assertEquals(SitePermission.ASK, c.camera)
            assertNull(c.userAgent)
        } finally {
            filter.close()
        }
    }

    /**
     * The player's picture shape is one of the migratable site display preferences, so it follows
     * the same three rules an import applies to the others: absence keeps what the device has,
     * an unlisted origin returns to the default, and an explicit null is a choice that clears it.
     */
    @Test fun thePictureShapeFollowsTheSameImportRulesAsTheOtherSitePreferences() = runBlocking {
        val sites = SiteSettingsRepository(context)
        sites.update("https://a.example.com/", { it.copy(videoMirror = false, videoFit = VideoFit.RATIO_16_9) })
        sites.update("https://b.example.com/", { it.copy(videoMirror = true, videoFit = VideoFit.FILL) })
        val backup = SettingsBackup(
            format = SettingsBackup.FORMAT_ID, schemaVersion = SettingsBackup.SCHEMA_VERSION,
            appVersion = "9.9.9", exportedAt = "2026-09-20T00:00:00Z",
            settings = BackupSettings(sites = listOf(
                BackupSite("https://a.example.com", BackupSitePreferences(filtering = true)),
            )),
        )
        val filter = FilterController(context, 0)
        try {
            assertEquals(listOf("sites"), transfer(filter, FilterSubscriptions(context, filter), sites).apply(backup).applied)
            assertEquals(VideoFit.RATIO_16_9, sites.get("https://a.example.com").useVideoFit())
            // Unlisted, so every migratable choice resets and the entry becomes all-default.
            assertEquals(VideoFit.NATURAL, sites.get("https://b.example.com").useVideoFit())
            assertFalse(sites.get("https://b.example.com").useVideoMirror())
        } finally { filter.close() }

        val clearing = SettingsBackup(
            format = SettingsBackup.FORMAT_ID, schemaVersion = SettingsBackup.SCHEMA_VERSION,
            appVersion = "9.9.9", exportedAt = "2026-09-20T00:00:00Z",
            settings = BackupSettings(sites = listOf(
                BackupSite("https://a.example.com", BackupSitePreferences(
                    videoMirror = BackupOptional.Present(null), videoFit = BackupOptional.Present(null),
                )),
            )),
        )
        val second = FilterController(context, 0)
        try {
            assertEquals(listOf("sites"), transfer(second, FilterSubscriptions(context, second), sites).apply(clearing).applied)
            assertEquals(VideoFit.NATURAL, sites.get("https://a.example.com").useVideoFit())
            assertFalse(sites.get("https://a.example.com").useVideoMirror())
        } finally { second.close() }
    }

    @Test fun unreadableSiteStoreBlocksOnlyTheSitesGroup() = runBlocking {
        val sites = SiteSettingsRepository(context)
        sites.update("https://a.example.com/", { it.copy(filtering = false) })
        val corrupt = "{not json"
        assertTrue(context.getSharedPreferences("site_settings", Context.MODE_PRIVATE)
            .edit().putString("sites", corrupt).commit())

        val brokenSites = SiteSettingsRepository(context)
        assertTrue(brokenSites.needsRepair.value)
        val backup = SettingsBackup(
            format = SettingsBackup.FORMAT_ID,
            schemaVersion = SettingsBackup.SCHEMA_VERSION,
            appVersion = "9.9.9",
            exportedAt = "2026-09-20T00:00:00Z",
            settings = BackupSettings(
                browser = BackupBrowser(theme = "LIGHT"),
                sites = listOf(BackupSite("https://a.example.com", BackupSitePreferences(filtering = true))),
            ),
        )
        val filter = FilterController(context, 0)
        try {
            val result = transfer(filter, FilterSubscriptions(context, filter), brokenSites).apply(backup)
            assertEquals(listOf("browser"), result.applied)
            assertEquals(listOf("sites"), result.failed)
            assertTrue(brokenSites.needsRepair.value)
            // The corrupted bytes stay untouched for the user's explicit repair decision.
            assertEquals(corrupt, context.getSharedPreferences("site_settings", Context.MODE_PRIVATE)
                .getString("sites", null))
            assertEquals(ThemeMode.LIGHT, BrowserPreferencesRepository(context).load().theme)
            // An export from the same unreadable store must omit the group rather than write an
            // empty authoritative list that a later import would apply as "clear everything".
            val exported = transfer(filter, FilterSubscriptions(context, filter), brokenSites).collect("9.9.9")
            assertEquals(null, exported.backup.settings.sites)
            assertEquals(listOf("sites"), exported.skippedGroups)
        } finally {
            filter.close()
        }
    }

    @Test fun malformedUserRulesAreLeftOutOfAnExportInsteadOfBecomingAnEmptyList() = runBlocking {
        context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE).edit()
            .putString("user_rules", "{broken}").commit()
        val filter = FilterController(context, 0)
        try {
            val exported = transfer(filter, FilterSubscriptions(context, filter), SiteSettingsRepository(context))
                .collect("9.9.9")
            assertEquals(null, exported.backup.settings.filtering)
            assertTrue(exported.skippedGroups.contains("filtering"))
        } finally {
            filter.close()
        }
    }

    @Test fun oversizedUserRulesAreLeftOutOfAnExportInsteadOfClearingThem() = runBlocking {
        context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE).edit()
            .putString("user_rules", "x".repeat(1_000_000)).commit()
        val filter = FilterController(context, 0)
        try {
            val exported = transfer(filter, FilterSubscriptions(context, filter), SiteSettingsRepository(context))
                .collect("9.9.9")
            assertEquals(null, exported.backup.settings.filtering)
            assertTrue(exported.skippedGroups.contains("filtering"))
        } finally {
            filter.close()
        }
    }

    @Test fun unreadableFilterManifestIsLeftOutOfAnExportInsteadOfClearingSubscriptions() = runBlocking {
        context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE).edit()
            .putString("subscriptions_manifest", "{not json").commit()
        val filter = FilterController(context, 0)
        try {
            val exported = transfer(filter, FilterSubscriptions(context, filter), SiteSettingsRepository(context))
                .collect("9.9.9")
            assertEquals(null, exported.backup.settings.filtering)
            assertTrue(exported.skippedGroups.contains("filtering"))
        } finally {
            filter.close()
        }
    }

    @Test fun unreadableCustomEnginesAreLeftOutOfAnExportInsteadOfBecomingAnEmptyList() = runBlocking {
        context.getSharedPreferences("search_engines", Context.MODE_PRIVATE).edit()
            .putString("custom_engines", "{not json").commit()
        val filter = FilterController(context, 0)
        try {
            val exported = transfer(filter, FilterSubscriptions(context, filter), SiteSettingsRepository(context))
                .collect("9.9.9")
            val search = requireNotNull(exported.backup.settings.search)
            assertEquals(null, search.customEngines)
            assertEquals(null, search.currentEngineId)
            assertTrue(search.customImageEngines!!.isEmpty())
            assertEquals("bing", search.currentImageEngineId)
            assertTrue(exported.skippedGroups.contains("webSearch"))
        } finally {
            filter.close()
        }
    }

    @Test fun danglingCurrentEngineFailsTheSearchGroupWithoutWriting() = runBlocking {
        val engines = SearchEngineManager(context)
        val existing = engines.addCustomEngine("Existing", "https://existing.example.com/?q={query}")
        engines.setCurrentEngineById(existing.id)
        val backup = SettingsBackup(
            format = SettingsBackup.FORMAT_ID,
            schemaVersion = SettingsBackup.SCHEMA_VERSION,
            appVersion = "9.9.9",
            exportedAt = "2026-09-20T00:00:00Z",
            settings = BackupSettings(search = BackupSearch(
                currentEngineId = "custom_ghost",
                customEngines = listOf(
                    BackupCustomEngine("custom_1_1", "Other", "https://other.example.com/?q={query}"),
                ),
            )),
        )
        val filter = FilterController(context, 0)
        try {
            val result = transfer(filter, FilterSubscriptions(context, filter), SiteSettingsRepository(context))
                .apply(backup)
            assertTrue(result.applied.isEmpty())
            assertEquals(listOf("search"), result.failed)

            val current = SearchEngineManager(context)
            assertEquals(existing.id, current.getCurrentEngine().id)
            assertEquals(listOf(existing), current.getAvailableEngines().filter { it.isCustom })
        } finally {
            filter.close()
        }
    }

    @Test fun previewReportsWhatTheImportWouldChange() = runBlocking {
        val sites = SiteSettingsRepository(context)
        sites.update("https://a.example.com/", { it.copy(filtering = false) })
        val filter = FilterController(context, 0)
        val subscriptions = FilterSubscriptions(context, filter)
        try {
            subscriptions.initialize()
            val backup = SettingsBackup(
                format = SettingsBackup.FORMAT_ID,
                schemaVersion = SettingsBackup.SCHEMA_VERSION,
                appVersion = "9.9.9",
                exportedAt = "2026-09-20T00:00:00Z",
                settings = BackupSettings(
                    browser = BackupBrowser(incognitoEnabled = true),
                    search = BackupSearch(customEngines = listOf(
                        BackupCustomEngine("custom_1_1", "Mine", "https://search.example.com/?q={query}"),
                    )),
                    filtering = BackupFiltering(
                        builtIns = listOf(
                            BackupBuiltInSubscription("easylist", false),
                            BackupBuiltInSubscription("ghost-list", true),
                        ),
                        customSubscriptions = listOf(
                            BackupCustomSubscription("Fixture", "https://filters.example.com/list.txt", true),
                        ),
                    ),
                    sites = listOf(BackupSite("https://a.example.com", BackupSitePreferences(filtering = true))),
                ),
            )
            val preview = transfer(filter, subscriptions, sites).preview(backup)
            assertEquals("9.9.9", preview.appVersion)
            assertEquals(listOf("browser", "search", "filtering", "sites"), preview.groups)
            assertEquals(true, preview.incognitoSwitch)
            assertEquals(1 to 0, preview.engineReplaces)
            assertEquals(1 to 0, preview.subscriptionReplaces)
            assertEquals(1 to 1, preview.siteReplaces)
            assertEquals(listOf("ghost-list"), preview.unknownBuiltInIds)
            assertFalse(preview.directoryHintCustom)
            assertFalse(preview.siteStoreUnreadable)
        } finally {
            filter.close()
        }
    }

    @Test fun handWrittenRulesTravelWithAFileAndSurviveOneThatNeverHadThem() = runBlocking {
        val filter = FilterController(context, 0)
        val subscriptions = FilterSubscriptions(context, filter) { _, _, _ ->
            TextDownloader.Response("! fixture\n||ads.example.com^\n", "\"v1\"", "yesterday")
        }
        try {
            subscriptions.initialize()
            assertTrue(subscriptions.addUserRule("127.0.0.1##.ad-slot") == FilterSubscriptions.RuleChange.ADDED)

            // An export carries them: they are the one thing in the filtering group nobody can
            // rebuild from a subscription list.
            val exported = transfer(filter, subscriptions, SiteSettingsRepository(context)).collect("0.13.8")
            assertEquals(listOf("127.0.0.1##.ad-slot"), exported.backup.settings.filtering!!.userRules)

            // A file written before they existed must not clear the ones on this device.
            val older = SettingsBackup(
                format = SettingsBackup.FORMAT_ID,
                schemaVersion = SettingsBackup.SCHEMA_VERSION,
                appVersion = "0.13.0",
                exportedAt = "2026-09-01T00:00:00Z",
                settings = BackupSettings(filtering = BackupFiltering(
                    builtIns = listOf(BackupBuiltInSubscription("easylist", false)),
                )),
            )
            var result = transfer(filter, subscriptions, SiteSettingsRepository(context)).apply(older)
            assertEquals(listOf("filtering"), result.applied)
            assertEquals(listOf("127.0.0.1##.ad-slot"), subscriptions.userRules.value)

            // An explicit list replaces them, including with nothing.
            val replacing = older.copy(settings = older.settings.copy(filtering = BackupFiltering(
                userRules = listOf("example.com##.promo", "||ads.example.com^"),
            )))
            result = transfer(filter, subscriptions, SiteSettingsRepository(context)).apply(replacing)
            assertEquals(listOf("filtering"), result.applied)
            assertEquals(listOf("example.com##.promo", "||ads.example.com^"), subscriptions.userRules.value)

            val clearing = older.copy(settings = older.settings.copy(filtering = BackupFiltering(userRules = emptyList())))
            result = transfer(filter, subscriptions, SiteSettingsRepository(context)).apply(clearing)
            assertEquals(listOf("filtering"), result.applied)
            assertTrue(subscriptions.userRules.value.isEmpty())

            // A rule whose selector would hide the whole page is the user's own choice rather than
            // a line this build cannot read: the group applies, the rule is stored, and the engine
            // is given it like any other. The ordinary rule beside it is what shows the payload was
            // built, and the file turns filtering on so the engine's answer can be read back.
            val pageHiding = older.copy(settings = older.settings.copy(filtering = BackupFiltering(
                enabled = true,
                userRules = listOf("example.com##body", "##div.ad"),
            )))
            result = transfer(filter, subscriptions, SiteSettingsRepository(context)).apply(pageHiding)
            assertEquals(listOf("filtering"), result.applied)
            assertTrue(result.failed.isEmpty())
            assertEquals(listOf("example.com##body", "##div.ad"), subscriptions.userRules.value)
            val css = filter.cosmeticCss("https://example.com/page")
            assertTrue("the ordinary rule must still reach the engine", css.contains("div.ad"))
            assertTrue("an imported rule that hides the document must reach the engine", css.contains("body"))
        } finally {
            filter.close()
        }
    }

    @Test fun subscriptionImportKeepsCustomsWhenAbsentAndClearsWhenEmptyList() = runBlocking {
        val filter = FilterController(context, 0)
        val subscriptions = FilterSubscriptions(context, filter) { _, _, _ ->
            TextDownloader.Response("! fixture\n||ads.example.com^\n", "\"v1\"", "yesterday")
        }
        try {
            subscriptions.initialize()
            assertTrue(subscriptions.add("Kept", "https://kept.example.com/list.txt"))

            // Absent customSubscriptions: the file only flips built-in switches; the
            // user's own lists survive.
            val keepBackup = SettingsBackup(
                format = SettingsBackup.FORMAT_ID,
                schemaVersion = SettingsBackup.SCHEMA_VERSION,
                appVersion = "9.9.9",
                exportedAt = "2026-09-20T00:00:00Z",
                settings = BackupSettings(filtering = BackupFiltering(
                    builtIns = listOf(BackupBuiltInSubscription("easylist", false)),
                )),
            )
            var result = transfer(filter, subscriptions, SiteSettingsRepository(context)).apply(keepBackup)
            assertEquals(listOf("filtering"), result.applied)
            assertTrue(result.failed.isEmpty())
            val kept = subscriptions.subscriptions.value.single { !it.builtIn }
            assertEquals("Kept", kept.name)
            assertFalse(subscriptions.subscriptions.value.single { it.id == "easylist" }.enabled)

            // An explicit empty list clears every custom list — that is a deliberate
            // choice in the file, not an omission.
            val clearBackup = keepBackup.copy(settings = keepBackup.settings.copy(
                filtering = keepBackup.settings.filtering?.copy(customSubscriptions = emptyList()),
            ))
            result = transfer(filter, subscriptions, SiteSettingsRepository(context)).apply(clearBackup)
            assertEquals(listOf("filtering"), result.applied)
            assertTrue(result.failed.isEmpty())
            assertTrue(subscriptions.subscriptions.value.none { !it.builtIn })
        } finally {
            filter.close()
        }
    }

    @Test fun siteEnhancedPlaybackTriStateRestoresNullExplicitAndKeepsAbsent() = runBlocking {
        val sites = SiteSettingsRepository(context)
        sites.update("https://null.example.com/", { it.copy(enhancedPlayback = false) })
        sites.update("https://kept.example.com/", { it.copy(enhancedPlayback = true) })
        val backup = SettingsBackup(
            format = SettingsBackup.FORMAT_ID,
            schemaVersion = SettingsBackup.SCHEMA_VERSION,
            appVersion = "9.9.9",
            exportedAt = "2026-09-20T00:00:00Z",
            settings = BackupSettings(sites = listOf(
                // Explicit null in the file resets the override to follow the global
                // switch; desktop keeps the entry itself alive after the reset.
                BackupSite("https://null.example.com", BackupSitePreferences(
                    desktop = true, enhancedPlayback = BackupOptional.Present(null),
                )),
                // Absent keeps whatever the device already chose.
                BackupSite("https://kept.example.com", BackupSitePreferences()),
                // Explicit false applies normally.
                BackupSite("https://off.example.com", BackupSitePreferences(enhancedPlayback = BackupOptional.Present(false))),
            )),
        )
        val filter = FilterController(context, 0)
        try {
            val result = transfer(filter, FilterSubscriptions(context, filter), sites).apply(backup)
            assertEquals(listOf("sites"), result.applied)
            assertTrue(result.failed.isEmpty())
            val entries = sites.entries.value
            assertEquals(null, entries.getValue("https://null.example.com").enhancedPlayback)
            assertEquals(true, entries.getValue("https://kept.example.com").enhancedPlayback)
            assertEquals(false, entries.getValue("https://off.example.com").enhancedPlayback)
        } finally {
            filter.close()
        }
    }

    /** Simulates Android's in-memory update even when a disk commit reports failure. */
    private class ObservedContext(base: Context, private val failStore: String? = null) : ContextWrapper(base) {
        val commits = mutableMapOf<String, MutableList<Set<String>>>()
        private val stores = mutableMapOf<String, SharedPreferences>()
        private var failed = false
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = stores.getOrPut(name) {
            val actual = super.getSharedPreferences(name, mode)
            object : SharedPreferences by actual {
                override fun edit(): SharedPreferences.Editor {
                    val delegate = actual.edit()
                    val keys = mutableSetOf<String>()
                    return Proxy.newProxyInstance(
                        SharedPreferences.Editor::class.java.classLoader,
                        arrayOf(SharedPreferences.Editor::class.java),
                    ) { proxy, method, args ->
                        if (method.name.startsWith("put") || method.name == "remove") keys += args!![0] as String
                        if (method.name == "commit") {
                            commits.getOrPut(name) { mutableListOf() }.add(keys.toSet())
                            if (name == failStore && !failed) {
                                failed = true
                                delegate.apply()
                                return@newProxyInstance false
                            }
                        }
                        val result = method.invoke(delegate, *(args ?: emptyArray()))
                        if (result is SharedPreferences.Editor) proxy else result
                    } as SharedPreferences.Editor
                }
            }
        }
    }

    private fun allGroupsBackup() = SettingsBackup(
        SettingsBackup.FORMAT_ID, SettingsBackup.SCHEMA_VERSION, "test", "2026-09-20T00:00:00Z",
        BackupSettings(
            browser = BackupBrowser(theme = "DARK", incognitoEnabled = true, browserFullscreenEnabled = true),
            home = BackupHome(HomepageMode.FIXED_URL.name, "https://home.test/", true),
            search = BackupSearch("custom_fixture", listOf(BackupCustomEngine("custom_fixture", "Fixture", "https://search.test/?q={query}"))),
            downloads = BackupDownloads(threadCount = 8, unmeteredOnly = true, directoryModeHint = "SYSTEM_DOWNLOADS"),
            filtering = BackupFiltering(enabled = false, autoUpdate = false,
                customSubscriptions = listOf(BackupCustomSubscription("Fixture", "https://filter.test/list", true))),
            sites = listOf(BackupSite("https://site.test", BackupSitePreferences(javaScript = false))),
        ),
    )

    @Test fun everyGroupCommitsOnceIncludingFilterListAndBothSwitches() = runBlocking {
        val observed = ObservedContext(context)
        val filter = FilterController(observed, 0)
        val subscriptions = FilterSubscriptions(observed, filter, builtIns = emptyList())
        val observedLibrary = BookmarkManager(observed)
        val observedVisits = HistoryManager(observed)
        try {
            val result = SettingsTransfer(observed, filter, subscriptions, SiteSettingsRepository(observed), observedLibrary, observedVisits).apply(allGroupsBackup())
            assertEquals(listOf("browser", "home", "search", "downloads", "filtering", "sites"), result.applied)
            assertTrue(result.failed.isEmpty())
            assertEquals(6, observed.commits.size)
            assertTrue(observed.commits.values.all { it.size == 1 })
            assertEquals(setOf("subscriptions_manifest", "enabled", "auto_update"), observed.commits.getValue("filter_settings").single())
            assertEquals(setOf("current_engine_id", "custom_engines"), observed.commits.getValue("search_engines").single())
            assertFalse(filter.enabled.value)
            assertFalse(subscriptions.autoUpdate.value)
            val reopened = FilterSubscriptions(context, builtIns = emptyList())
            reopened.initialize()
            assertEquals("Fixture", reopened.subscriptions.value.single().name)
            assertFalse(reopened.autoUpdate.value)
        } finally {
            observedLibrary.close()
            observedVisits.close()
            filter.close()
        }
    }

    @Test fun firstGroupCommitFailureDoesNotAllowRetryEvenWithNoAppliedGroups() = runBlocking {
        val observed = ObservedContext(context, "browser_preferences")
        val filter = FilterController(observed, 0)
        val library = BookmarkManager(observed)
        val visits = HistoryManager(observed)
        try {
            val transfer = SettingsTransfer(observed, filter, FilterSubscriptions(observed, filter),
                SiteSettingsRepository(observed), library, visits)
            val result = transfer.apply(allGroupsBackup().copy(settings = BackupSettings(browser = BackupBrowser(theme = "DARK"))))
            assertTrue(result.applied.isEmpty())
            assertFalse(result.rejectedBeforeWrite)
            assertEquals(listOf("browser"), result.unmigrated)
            assertEquals(2, observed.commits.getValue("browser_preferences").size)
        } finally {
            library.close()
            visits.close()
            filter.close()
        }
    }

    @Test fun failedCommitsRestoreTheWholeGroupAndAreNeverReportedAsApplied() = runBlocking {
        for ((group, store) in mapOf(
            "browser" to "browser_preferences", "home" to "browser_settings", "search" to "search_engines",
            "downloads" to "download_settings", "filtering" to "filter_settings", "sites" to "site_settings",
        )) {
            wipeStorage()
            context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE).edit().putBoolean("enabled", true).commit()
            val observed = ObservedContext(context, store)
            val filter = FilterController(observed, 0)
            val subscriptions = FilterSubscriptions(observed, filter, builtIns = emptyList())
            val sites = SiteSettingsRepository(observed)
            val observedLibrary = BookmarkManager(observed)
            val observedVisits = HistoryManager(observed)
            try {
                subscriptions.initialize()
                val before = context.getSharedPreferences(store, Context.MODE_PRIVATE).all.toMap()
                val result = SettingsTransfer(observed, filter, subscriptions, sites, observedLibrary, observedVisits).apply(allGroupsBackup())
                assertEquals("failure group $group", listOf(group), result.failed)
                assertFalse(result.applied.contains(group))
                assertFalse(result.rejectedBeforeWrite)
                assertEquals(listOf(group), result.unmigrated)
                assertEquals(5, result.applied.size)
                assertEquals("storage restored for $group", before, context.getSharedPreferences(store, Context.MODE_PRIVATE).all)
                assertEquals(2, observed.commits.getValue(store).size) // attempted commit, then rollback
                if (group == "filtering") {
                    assertTrue(filter.enabled.value)
                    assertTrue(subscriptions.autoUpdate.value)
                    assertTrue(subscriptions.subscriptions.value.isEmpty())
                }
                if (group == "sites") assertTrue(sites.entries.value.isEmpty())
            } finally {
                observedLibrary.close()
                observedVisits.close()
                filter.close()
            }
        }
    }

    @Test fun invalidSubscriptionsRejectTheWholeFileBeforeAnyGroupChanges() = runBlocking {
        // A URL that has since become bundled is no longer invalid: the import merges it into that
        // built-in's switch (FilterSubscriptionsTest covers it).
        val urls = listOf(
            "https://example.com/list#fragment", "https://user:pass@example.com/list",
            "https://example.com/" + "a".repeat(2048),
        )
        val filter = FilterController(context, 0)
        try {
            for (url in urls) {
                val backup = allGroupsBackup().copy(settings = BackupSettings(
                    browser = BackupBrowser(theme = "DARK"),
                    filtering = BackupFiltering(customSubscriptions = listOf(BackupCustomSubscription("Invalid", url, true))),
                ))
                org.junit.Assert.assertThrows(SettingsBackupException::class.java) {
                    SettingsBackupCodec.decode(SettingsBackupCodec.encode(backup))
                }
                val result = transfer(filter, FilterSubscriptions(context, filter), SiteSettingsRepository(context)).apply(backup)
                assertTrue(result.applied.isEmpty())
                assertEquals(listOf("filtering"), result.failed)
                assertTrue(result.rejectedBeforeWrite)
                assertEquals(listOf("browser", "filtering"), result.unmigrated)
                assertEquals(ThemeMode.SYSTEM, BrowserPreferencesRepository(context).load().theme)
            }
        } finally { filter.close() }
    }

    @Test fun oversizedSerializedEngineListIsRejectedBeforeOtherGroupsAreApplied() = runBlocking {
        val template = "https://example.com/?q={query}&x=" + "\"".repeat(1990)
        val engines = (1..12).map { BackupCustomEngine("custom_$it", "Engine $it", template, template) }
        val backup = allGroupsBackup().copy(settings = BackupSettings(
            browser = BackupBrowser(theme = "DARK"), search = BackupSearch("custom_1", engines),
        ))
        val filter = FilterController(context, 0)
        try {
            org.junit.Assert.assertThrows(SettingsBackupException::class.java) {
                SettingsBackupCodec.decode(SettingsBackupCodec.encode(backup))
            }
            val result = transfer(filter, FilterSubscriptions(context, filter), SiteSettingsRepository(context)).apply(backup)
            assertTrue(result.applied.isEmpty())
            assertEquals(listOf("search"), result.failed)
            assertEquals(ThemeMode.SYSTEM, BrowserPreferencesRepository(context).load().theme)
            assertFalse(context.getSharedPreferences("search_engines", Context.MODE_PRIVATE).contains("custom_engines"))
        } finally { filter.close() }
    }

    @Test fun nestedWrongContainerTypesAreRejectedInsteadOfTreatedAsAbsent() {
        for (settings in listOf(
            """{"browser":{"video":3}}""", """{"search":{"customEngines":{}}}""",
            """{"filtering":{"builtIns":{}}}""", """{"filtering":{"customSubscriptions":{}}}""",
        )) {
            org.junit.Assert.assertThrows(SettingsBackupException::class.java) {
                SettingsBackupCodec.decode("""{"format":"pure-browser-settings","schemaVersion":1,"settings":$settings}""")
            }
        }
    }

    /**
     * A closed repository answers a bulk import with zero rows and no error, and a caller cannot
     * tell that from a merge that added nothing — so the group was reported as applied while
     * nothing was written. Closing the repositories with the window is what put a running import
     * in that state; this pins the reporting that hid it.
     */
    @Test fun aGroupThatCannotBeWrittenIsReportedAsFailedRatherThanApplied() = runBlocking {
        val filter = FilterController(context, 0)
        val subscriptions = FilterSubscriptions(context, filter)
        val incoming = SettingsBackup(
            SettingsBackup.FORMAT_ID, SettingsBackup.SCHEMA_VERSION, "test", "2026-09-20T00:00:00Z",
            BackupSettings(
                bookmarks = BackupBookmarks(
                    entries = listOf(BackupBookmark("New", "https://new.example.com/")),
                ),
                history = listOf(
                    BackupHistoryEntry("Fresh", "https://fresh.example.com/", 1_600_000_000_000, 3),
                ),
            ),
        )
        try {
            visits = HistoryManager(context).also { it.close() }
            val result = transfer(filter, subscriptions, SiteSettingsRepository(context)).apply(incoming)
            assertTrue("history must be reported as failed", result.failed.contains("history"))
            assertFalse(result.applied.contains("history"))
            assertEquals(0, result.importedHistory)
            // The group that could be written still applied, so this is a reported partial import.
            assertTrue(result.applied.contains("bookmarks"))
        } finally {
            filter.close()
        }
    }

    @Test fun libraryImportMergesWithoutDeletingAndStaysIdempotent() = runBlocking {
        val filter = FilterController(context, 0)
        val subscriptions = FilterSubscriptions(context, filter)
        val existing = "https://keep.example.com/"
        val incoming = SettingsBackup(
            SettingsBackup.FORMAT_ID, SettingsBackup.SCHEMA_VERSION, "test", "2026-09-20T00:00:00Z",
            BackupSettings(
                bookmarks = BackupBookmarks(
                    folders = listOf(listOf("Empty folder"), listOf("Empty folder")),
                    entries = listOf(
                        BackupBookmark("Remote title", existing),
                        BackupBookmark("New", "https://new.example.com/", listOf("Reading")),
                    ),
                ),
                history = listOf(
                    BackupHistoryEntry("Remote", existing, 1_500_000_000_000, 7),
                    BackupHistoryEntry("Fresh", "https://fresh.example.com/", 1_600_000_000_000, 3),
                ),
            ),
        )
        try {
            BookmarkManager(context).also { library ->
                library.addBookmark("Local title", existing)
                library.close()
            }
            HistoryManager(context).also { visits ->
                visits.addHistory("Local", existing)
                visits.close()
            }

            val first = transfer(filter, subscriptions, SiteSettingsRepository(context)).apply(incoming)
            assertTrue(first.failed.isEmpty())
            assertEquals(listOf("bookmarks", "history"), first.applied)
            // Only the URL this device did not have is inserted.
            assertEquals(1, first.importedBookmarks)
            assertEquals(1, first.importedHistory)

            val library = BookmarkManager(context)
            try {
                // The existing bookmark keeps its identity and its local title.
                assertEquals("Local title", library.getAllBookmarks().single { it.url == existing }.title)
                assertEquals(2, library.countBookmarks())
                assertEquals(2, library.getFolders().size)
                assertEquals(
                    setOf("Reading", "Empty folder"),
                    library.getFolders().map { it.title }.toSet(),
                )
            } finally { library.close() }
            HistoryManager(context).also { visits ->
                val merged = visits.getAllHistory().single { it.url == existing }
                // The local visit is the later one; the imported count is the larger one.
                assertTrue(merged.visitTime > 1_500_000_000_000)
                assertEquals(7, merged.visitCount)
                assertEquals(2, visits.countHistory())
                visits.close()
            }

            // Re-importing the same file must not duplicate rows or inflate counters.
            val second = transfer(filter, subscriptions, SiteSettingsRepository(context)).apply(incoming)
            assertEquals(0, second.importedBookmarks)
            assertEquals(0, second.importedHistory)
            BookmarkManager(context).also { bookmarks ->
                assertEquals(2, bookmarks.countBookmarks())
                bookmarks.close()
            }
            HistoryManager(context).also { visits ->
                assertEquals(2, visits.countHistory())
                assertEquals(7, visits.getAllHistory().single { it.url == existing }.visitCount)
                visits.close()
            }
        } finally { filter.close() }
        Unit
    }

    @Test fun libraryReadersCapRowsAndReportTheTrueTotal() {
        BookmarkManager(context).also { library ->
            assertEquals(3, library.importBookmarks(listOf(
                ImportedBookmark("A", "https://a.example.com/"),
                ImportedBookmark("B", "https://b.example.com/"),
                ImportedBookmark("C", "https://c.example.com/"),
            )))
            assertEquals(2, library.backupBookmarks(2).size)
            assertEquals(3, library.countBookmarks())
            library.close()
        }
        HistoryManager(context).also { visits ->
            assertEquals(3, visits.importHistory(listOf(
                ImportedHistory("A", "https://a.example.com/", 1_600_000_000_000, 2),
                ImportedHistory("B", "https://b.example.com/", 1_600_000_000_001, 1),
                ImportedHistory("C", "https://c.example.com/", 1_600_000_000_002, 1),
            )))
            assertEquals(3, visits.countHistory())
            // Capped reads keep the newest rows, and the count still reports everything.
            assertEquals("https://c.example.com/", visits.backupHistory(1).single().url)
            visits.close()
        }
    }

    @Test fun cancellingTheApplyScopeDoesNotLeaveAHalfAppliedImport() = runBlocking {
        // apply() runs its writes non-cancellably once validation passed: a cancelled caller gets
        // no result, but every group it started still finishes and nothing is left half-written.
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val filter = FilterController(context, 0).also { it.setEnabled(true) }
        val sites = SiteSettingsRepository(context)
        try {
            val subscriptions = FilterSubscriptions(context, filter, builtIns = emptyList())
            val transfer = SettingsTransfer(context, filter, subscriptions, sites,
                BookmarkManager(context).also { library = it }, HistoryManager(context).also { visits = it }) {
                started.countDown()
                release.await()
            }
            val backup = SettingsBackup(
                SettingsBackup.FORMAT_ID, SettingsBackup.SCHEMA_VERSION, "test", "2026-09-20T00:00:00Z",
                BackupSettings(
                    browser = BackupBrowser(theme = "DARK"),
                    filtering = BackupFiltering(enabled = true, autoUpdate = false,
                        customSubscriptions = listOf(BackupCustomSubscription("Fixture", "https://filter.test/list", true))),
                    sites = listOf(BackupSite("https://site.test", BackupSitePreferences(javaScript = false))),
                ),
            )
            val job = launch(Dispatchers.IO) { transfer.apply(backup) }
            assertTrue("import did not reach the filtering update hook", started.await(30, java.util.concurrent.TimeUnit.SECONDS))
            job.cancel()
            release.countDown()
            job.join()
            // Groups before and after the cancelled suspension point are both on disk.
            assertEquals(ThemeMode.DARK, BrowserPreferencesRepository(context).load().theme)
            assertEquals("Fixture", FilterSubscriptions(context, builtIns = emptyList()).also { it.initialize() }.subscriptions.value
                .single { !it.builtIn }.name)
            assertEquals(1, sites.entries.value.size)
        } finally {
            release.countDown()
            filter.close()
        }
    }

    @Test fun searchDisplayNamesExpandTheHalvesTheFileCarries() = runBlocking {
        val filter = FilterController(context, 0)
        try {
            val transfer = transfer(filter, FilterSubscriptions(context, filter), SiteSettingsRepository(context))
            fun backup(search: BackupSearch?) = SettingsBackup(
                SettingsBackup.FORMAT_ID, SettingsBackup.SCHEMA_VERSION, "test", "2026-09-20T00:00:00Z",
                BackupSettings(search = search),
            )
            val webOnly = transfer.apply(backup(BackupSearch("google", emptyList())))
            assertEquals(listOf("search"), webOnly.applied)
            assertEquals(listOf("webSearch"), webOnly.displayApplied)
            assertTrue(webOnly.failed.isEmpty())
            assertTrue(webOnly.displayFailed.isEmpty())
            val imageOnly = transfer.apply(backup(BackupSearch(currentImageEngineId = "bing", customImageEngines = emptyList())))
            assertEquals(listOf("search"), imageOnly.applied)
            assertEquals(listOf("imageSearch"), imageOnly.displayApplied)
            val both = transfer.apply(backup(BackupSearch("google", emptyList(), "bing", emptyList())))
            assertEquals(listOf("search"), both.applied)
            assertEquals(listOf("webSearch", "imageSearch"), both.displayApplied)
            // Explicit empty lists are written (they clear the custom engines) and still count.
            val cleared = transfer.apply(backup(BackupSearch("google", emptyList(), "bing", emptyList())))
            assertEquals(listOf("webSearch", "imageSearch"), cleared.displayApplied)
            // A search object that carries neither half has nothing to display, even though the
            // combined write unit is reported as applied for migration receipts.
            val neither = transfer.apply(backup(BackupSearch()))
            assertEquals(listOf("search"), neither.applied)
            assertTrue(neither.displayApplied.isEmpty())
        } finally { filter.close() }
    }

    @Test fun legacyV1SearchMergeExpandsForDisplayAndKeepsTheCombinedWriteUnit() = runBlocking {
        val filter = FilterController(context, 0)
        try {
            val legacy = SettingsBackupCodec.decode("""{"format":"pure-browser-settings","schemaVersion":1,"settings":{
                "browser":{"theme":"DARK"},"search":{"currentEngineId":"google","customEngines":[]}
            }}""")
            val result = transfer(filter, FilterSubscriptions(context, filter), SiteSettingsRepository(context)).apply(legacy)
            assertEquals(listOf("browser", "search"), result.applied)
            assertTrue(result.failed.isEmpty())
            assertEquals(listOf("browser", "webSearch"), result.displayApplied)
            assertEquals(ThemeMode.DARK, BrowserPreferencesRepository(context).load().theme)
        } finally { filter.close() }
    }

    @Test fun searchWriteFailureReportsOnlyTheCarriedHalvesWhileAppliedKeepsSearch() = runBlocking {
        val observed = ObservedContext(context, "search_engines")
        val filter = FilterController(observed, 0)
        val subscriptions = FilterSubscriptions(observed, filter, builtIns = emptyList())
        val library = BookmarkManager(observed)
        val visits = HistoryManager(observed)
        try {
            subscriptions.initialize()
            val backup = SettingsBackup(
                SettingsBackup.FORMAT_ID, SettingsBackup.SCHEMA_VERSION, "test", "2026-09-20T00:00:00Z",
                BackupSettings(
                    browser = BackupBrowser(theme = "DARK"),
                    search = BackupSearch("google", emptyList(), "bing", emptyList()),
                ),
            )
            val result = SettingsTransfer(observed, filter, subscriptions, SiteSettingsRepository(observed), library, visits)
                .apply(backup)
            assertEquals(listOf("browser"), result.applied)
            assertEquals(listOf("search"), result.failed)
            assertEquals(listOf("browser"), result.displayApplied)
            assertEquals(listOf("webSearch", "imageSearch"), result.displayFailed)
            assertEquals(listOf("search"), result.unmigrated)
        } finally {
            library.close()
            visits.close()
            filter.close()
        }
    }

    @Test fun rejectedSearchPrecheckNamesItsHalvesAndOtherInvalidGroups() = runBlocking {
        val backup = SettingsBackup(
            SettingsBackup.FORMAT_ID, SettingsBackup.SCHEMA_VERSION, "test", "2026-09-20T00:00:00Z",
            BackupSettings(
                browser = BackupBrowser(theme = "DARK"),
                search = BackupSearch("custom_ghost", listOf(BackupCustomEngine("custom_1_1", "Other", "https://other.example.com/?q={query}")),
                    currentImageEngineId = "bing", customImageEngines = emptyList()),
                filtering = BackupFiltering(customSubscriptions = listOf(BackupCustomSubscription("Invalid", "https://example.com/list#fragment", true))),
            ),
        )
        val filter = FilterController(context, 0)
        try {
            val result = transfer(filter, FilterSubscriptions(context, filter), SiteSettingsRepository(context)).apply(backup)
            assertTrue(result.rejectedBeforeWrite)
            assertTrue(result.applied.isEmpty())
            assertEquals(listOf("search", "filtering"), result.failed)
            assertEquals(listOf("webSearch", "imageSearch", "filtering"), result.displayFailed)
            assertTrue(result.displayApplied.isEmpty())
            assertEquals(ThemeMode.SYSTEM, BrowserPreferencesRepository(context).load().theme)
        } finally { filter.close() }
    }

    @Test fun groupsExcludedByAPartialManifestDoNotAppearInTheDisplayedResult() = runBlocking {
        val backup = SettingsBackup(
            SettingsBackup.FORMAT_ID, SettingsBackup.PARTIAL_VERSION, "test", "2026-09-20T00:00:00Z",
            BackupSettings(browser = BackupBrowser(theme = "LIGHT")),
            missingGroups = SettingsBackup.ALL_GROUPS.filter { it != "browser" },
        )
        val filter = FilterController(context, 0)
        try {
            val result = transfer(filter, FilterSubscriptions(context, filter), SiteSettingsRepository(context)).apply(backup)
            assertEquals(listOf("browser"), result.applied)
            assertEquals(listOf("browser"), result.displayApplied)
            assertTrue(result.displayFailed.isEmpty())
            assertEquals(ThemeMode.LIGHT, BrowserPreferencesRepository(context).load().theme)
        } finally { filter.close() }
    }

    private fun wipeStorage() {
        for (name in listOf(
            "browser_preferences", "browser_settings", "search_engines", "download_settings",
            "filter_settings", "custom_filters", "site_settings",
        )) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        File(context.filesDir, "filter_subscriptions").deleteRecursively()
        File(context.cacheDir, "filter_lists").deleteRecursively()
        clearLibrary()
    }

    /** Balanced open/close: the shared SQLite helper must drop back to zero references. */
    private fun clearLibrary() {
        BookmarkManager(context).also { it.clearAll(); it.close() }
        HistoryManager(context).also { it.clearAll(); it.close() }
    }
}
