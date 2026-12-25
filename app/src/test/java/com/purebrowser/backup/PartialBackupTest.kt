package com.purebrowser.backup

import com.purebrowser.userscript.InstalledUserScript
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PartialBackupTest {
    private val complete = """
        {
          "format":"pure-browser-settings","schemaVersion":3,"appVersion":"1.0","exportedAt":"2026-09-20T00:00:00Z",
          "settings":{
            "browser":{"theme":"DARK"},
            "home":{"mode":"NAVIGATION"},
            "search":{"currentEngineId":"google","customEngines":[],
                      "currentImageEngineId":"bing","customImageEngines":[]},
            "downloads":{"threadCount":3},
            "filtering":{"enabled":false,"autoUpdate":false},
            "sites":[]
          },
          "migration":{
            "library":{"bookmark_folders":[],"bookmarks":[],"history":[]},
            "shortcuts":[],"scripts":[],
            "reader":{"size":18,"lineHeight":1.75,"paper":"SYSTEM"},
            "translation":{"provider":"MYMEMORY","target":"en","source":"auto","pageMode":"REPLACE",
                "azureKey":"","azureRegion":"","deeplKey":"","libreEndpoint":"","libreKey":""},
            "tabs":{"tabs":[],"current":-1},
            "downloads":[],
            "hints":{"welcome_seen":false,"translation_seen":false,"video_seen":false},
            "language":"",
            "filterPayloads":{}
          },
          "passwords":{"enabled":true,"excluded":[],"entries":[]}
        }
    """.trimIndent()

    private fun partial(vararg missing: String): JSONObject {
        val root = JSONObject(complete)
        root.put("schemaVersion", SettingsBackup.PARTIAL_VERSION)
        root.put("missingGroups", JSONArray(missing.toList()))
        for (group in missing) when (group) {
            "passwords" -> root.remove("passwords")
            "browser" -> root.getJSONObject("settings").remove("browser")
            "home" -> root.getJSONObject("settings").remove("home")
            "downloads" -> root.getJSONObject("settings").remove("downloads")
            "filtering" -> {
                root.getJSONObject("settings").remove("filtering")
                root.getJSONObject("migration").remove("filterPayloads")
            }
            "sites" -> root.getJSONObject("settings").remove("sites")
            "webSearch" -> root.getJSONObject("settings").getJSONObject("search").apply {
                remove("currentEngineId"); remove("customEngines")
            }
            "imageSearch" -> root.getJSONObject("settings").getJSONObject("search").apply {
                remove("currentImageEngineId"); remove("customImageEngines")
            }
            "library" -> root.getJSONObject("migration").remove("library")
            "shortcuts" -> root.getJSONObject("migration").remove("shortcuts")
            "scripts" -> root.getJSONObject("migration").remove("scripts")
            "preferences" -> root.getJSONObject("migration").apply {
                remove("reader"); remove("translation"); remove("hints")
            }
            "tabs" -> root.getJSONObject("migration").remove("tabs")
            "downloadRecords" -> root.getJSONObject("migration").remove("downloads")
            "language" -> root.getJSONObject("migration").remove("language")
            else -> error("test fixture has no handler for " + group)
        }
        return root
    }

    @Test fun aPartialFileRoundTripsWithNamedMissingGroups() {
        val root = partial("passwords", "scripts", "webSearch")
        val decoded = SettingsBackupCodec.decode(root.toString())
        assertEquals(SettingsBackup.PARTIAL_VERSION, decoded.schemaVersion)
        assertEquals(listOf("passwords", "scripts", "webSearch"), decoded.missingGroups)
        assertNull(decoded.passwords)
        assertNull(decoded.settings.search!!.customEngines)
        assertTrue(decoded.migration!!.scripts.isEmpty())
        val written = SettingsBackupCodec.encode(decoded)
        // JSONObject has identity equality, so compare the canonical re-encoded document.
        assertEquals(written, SettingsBackupCodec.encode(SettingsBackupCodec.decode(written)))
        assertTrue(written.contains("\"missingGroups\""))
    }

    @Test fun aSubpartMissingFromSearchKeepsTheOtherHalf() {
        val decoded = SettingsBackupCodec.decode(partial("webSearch").toString())
        val search = decoded.settings.search!!
        assertNull(search.currentEngineId)
        assertNull(search.customEngines)
        assertEquals("bing", search.currentImageEngineId)
        assertEquals(emptyList<BackupCustomEngine>(), search.customImageEngines)
    }

    @Test fun aGroupCanBeBothWrittenAndMissing() {
        val root = partial("browser")
        root.getJSONObject("settings").put("browser", JSONObject().put("theme", "LIGHT"))
        assertThrows(SettingsBackupException::class.java) { SettingsBackupCodec.decode(root.toString()) }
    }

    @Test fun deletingAGroupWithoutDeclaringItIsRejected() {
        val root = JSONObject(complete).apply {
            put("schemaVersion", SettingsBackup.PARTIAL_VERSION)
            put("missingGroups", JSONArray(listOf("scripts")))
            getJSONObject("migration").remove("scripts")
            remove("passwords")
        }
        assertThrows(SettingsBackupException::class.java) { SettingsBackupCodec.decode(root.toString()) }
    }

    @Test fun missingGroupsMustBeValidAndUnique() {
        for (ids in listOf(listOf("scripts", "scripts"), listOf("nonsense"), listOf("search"))) {
            val root = partial("scripts")
            root.put("missingGroups", JSONArray(ids))
            assertThrows(ids.toString(), SettingsBackupException::class.java) {
                SettingsBackupCodec.decode(root.toString())
            }
        }
        val empty = partial().apply { put("missingGroups", JSONArray()) }
        assertThrows(SettingsBackupException::class.java) { SettingsBackupCodec.decode(empty.toString()) }
    }

    @Test fun aCompleteOrLegacyFileCannotUseMissingGroups() {
        for (version in listOf(SettingsBackup.SCHEMA_VERSION, SettingsBackup.MIGRATION_VERSION, SettingsBackup.PASSWORD_VERSION)) {
            val root = JSONObject(complete).apply {
                put("schemaVersion", version)
                put("missingGroups", JSONArray(listOf("scripts")))
                getJSONObject("migration").remove("scripts")
            }
            assertThrows("v$version", SettingsBackupException::class.java) {
                SettingsBackupCodec.decode(root.toString())
            }
        }
    }

    @Test fun anOldCompleteFileStillDecodes() {
        val decoded = SettingsBackupCodec.decode(complete)
        assertEquals(SettingsBackup.PASSWORD_VERSION, decoded.schemaVersion)
        assertTrue(decoded.missingGroups.isEmpty())
        assertTrue(decoded.migration != null && decoded.passwords != null)
    }

    @Test fun anExplicitlyEmptyGroupIsWrittenRatherThanMissing() {
        val parsed = partial("passwords")
        val decoded = SettingsBackupCodec.decode(parsed.toString())
        assertEquals(listOf("passwords"), decoded.missingGroups)
        assertEquals(emptyList<InstalledUserScript>(), decoded.migration!!.scripts)
        assertTrue("scripts" !in decoded.missingGroups)
        // Re-encoding keeps scripts present (as an explicit empty list) while passwords stays absent.
        val encoded = JSONObject(SettingsBackupCodec.encode(decoded))
        assertTrue(encoded.getJSONObject("migration").has("scripts"))
        assertTrue(encoded.getJSONObject("migration").getJSONArray("scripts").length() == 0)
        assertTrue(!encoded.has("passwords"))
    }

    @Test fun incompletePreferenceOrFilteringGroupIsAConflict() {
        val prefs = partial("preferences")
        prefs.getJSONObject("migration").put("reader", JSONObject().put("size", 18).put("lineHeight", 1.75).put("paper", "SYSTEM"))
        assertThrows(SettingsBackupException::class.java) { SettingsBackupCodec.decode(prefs.toString()) }

        val filtering = partial("filtering")
        filtering.getJSONObject("settings").put("filtering", JSONObject().put("enabled", false))
        assertThrows(SettingsBackupException::class.java) { SettingsBackupCodec.decode(filtering.toString()) }
    }

    @Test fun allGroupsMissingProducesAFileWithNoWrittenData() {
        val root = partial(*SettingsBackup.ALL_GROUPS.toTypedArray())
            .apply { remove("settings"); put("settings", JSONObject()) }
        root.getJSONObject("migration").apply {
            for (key in listOf("library", "shortcuts", "scripts", "reader", "translation", "tabs", "downloads", "hints", "language", "filterPayloads")) remove(key)
        }
        val decoded = SettingsBackupCodec.decode(root.toString())
        assertEquals(SettingsBackup.ALL_GROUPS.toSet(), decoded.missingGroups.toSet())
        assertNull(decoded.passwords)
    }
    @Test fun speechRateBelongsToPreferencesInPartialManifests() {
        // Old files without a speech rate still decode when preferences are present.
        assertNull(SettingsBackupCodec.decode(partial("passwords").toString()).migration!!.speechRate)
        // Preferences present with a rate round-trip.
        val present = partial("passwords").apply { getJSONObject("migration").put("speechRate", 1.5) }
        assertEquals(1.5f, SettingsBackupCodec.decode(present.toString()).migration!!.speechRate)
        // Preferences named missing without a rate is a complete partial file.
        val missingOnly = SettingsBackupCodec.decode(partial("preferences").toString())
        assertNull(missingOnly.migration!!.speechRate)
        assertTrue("preferences" in missingOnly.missingGroups)
        // Carrying speechRate while naming preferences missing is a manifest conflict.
        val conflict = partial("preferences").apply { getJSONObject("migration").put("speechRate", 1.5) }
        assertThrows(SettingsBackupException::class.java) { SettingsBackupCodec.decode(conflict.toString()) }
        // A password-only partial file has no migration and no rate.
        val root = partial(*SettingsBackup.ALL_GROUPS.filter { it != "passwords" }.toTypedArray())
        root.remove("settings"); root.put("settings", JSONObject()); root.remove("migration")
        val only = SettingsBackupCodec.decode(root.toString())
        assertNull(only.migration)
        assertNotNull(only.passwords)
        assertFalse("passwords" in only.missingGroups)
        assertEquals(SettingsBackup.ALL_GROUPS.toSet() - "passwords", only.missingGroups.toSet())
    }

    @Test fun repeatedTopLevelMigrationAndPasswordsAndMissingGroupsAreRejected() {
        val full = JSONObject(complete)
        val migration = full.getJSONObject("migration").toString()
        val passwords = full.getJSONObject("passwords").toString()
        val settings = full.getJSONObject("settings").toString()
        val dupMigration = """{"format":"pure-browser-settings","schemaVersion":3,"settings":$settings,"migration":$migration,"migration":$migration,"passwords":$passwords}"""
        assertThrows(SettingsBackupException::class.java) { SettingsBackupCodec.decode(dupMigration) }
        val dupPasswords = """{"format":"pure-browser-settings","schemaVersion":3,"settings":$settings,"migration":$migration,"passwords":$passwords,"passwords":$passwords}"""
        assertThrows(SettingsBackupException::class.java) { SettingsBackupCodec.decode(dupPasswords) }
        val dupMissing = partial("scripts").toString().replace("\"settings\"", "\"missingGroups\":[\"scripts\"],\"settings\"")
        assertThrows(SettingsBackupException::class.java) { SettingsBackupCodec.decode(dupMissing) }
    }

    @Test fun searchValidationFailureIsAttributedToTheHalfThatFailed() {
        val backup = SettingsBackupCodec.decode(complete)
        fun withSearch(search: BackupSearch) = backup.copy(settings = backup.settings.copy(search = search))
        val both = backup.settings.search!!
        // Only the image half has a duplicate custom engine name; the web half is valid.
        val badImage = withSearch(both.copy(
            currentImageEngineId = "bing",
            customImageEngines = listOf(
                BackupCustomEngine("custom_1", "Same", "https://example.com/?image={imageUrl}"),
                BackupCustomEngine("custom_2", "same", "https://example.com/?image={imageUrl}"),
            ),
        ))
        val imageError = assertThrows(SettingsBackupException::class.java) { SettingsBackupCodec.prepareExport(badImage) }
        assertEquals(listOf("imageSearch"), imageError.groups)
        // Only the web half is invalid.
        val badWeb = withSearch(both.copy(
            currentEngineId = "google",
            customEngines = listOf(
                BackupCustomEngine("custom_1", "Same", "https://example.com/?q={query}"),
                BackupCustomEngine("custom_2", "same", "https://example.com/?q={query}"),
            ),
        ))
        val webError = assertThrows(SettingsBackupException::class.java) { SettingsBackupCodec.prepareExport(badWeb) }
        assertEquals(listOf("webSearch"), webError.groups)
        // Both invalid names both; a valid search still exports.
        val bothBad = withSearch(both.copy(
            currentEngineId = "google",
            customEngines = badWeb.settings.search!!.customEngines,
            currentImageEngineId = "bing",
            customImageEngines = badImage.settings.search!!.customImageEngines,
        ))
        assertEquals(listOf("webSearch", "imageSearch"),
            assertThrows(SettingsBackupException::class.java) { SettingsBackupCodec.prepareExport(bothBad) }.groups)
        SettingsBackupCodec.prepareExport(withSearch(both))
    }

    @Test fun unknownLibraryTablesAreSkippedWithoutHoldingThemInTheSnapshot() {
        val big = "x".repeat(512 * 1024)
        val text = """{"format":"${SettingsBackup.FORMAT_ID}","schemaVersion":${SettingsBackup.PARTIAL_VERSION},
            "missingGroups":${JSONArray(SettingsBackup.ALL_GROUPS.filter { it != "library" })},
            "settings":{},
            "migration":{"library":{"future_table":"$big","bookmark_folders":[],"bookmarks":[],"history":[]}}}"""
        val decoded = SettingsBackupCodec.decode(text)
        val library = decoded.migration!!.library
        assertEquals("""{"bookmark_folders":[],"bookmarks":[],"history":[]}""", library.toString())
        assertTrue(library.byteSize < 1000)
    }

    @Test fun fieldOrderAndLegacyDocumentsStillDecode() {
        // schemaVersion after the migration, and after settings, keeps the same meaning.
        val afterMigration = """{"format":"${SettingsBackup.FORMAT_ID}","migration":{"library":{"bookmark_folders":[],"bookmarks":[],"history":[]}},"schemaVersion":${SettingsBackup.PARTIAL_VERSION},"missingGroups":${JSONArray(SettingsBackup.ALL_GROUPS.filter { it != "library" })},"settings":{}}"""
        val decodedAfter = SettingsBackupCodec.decode(afterMigration)
        assertEquals(SettingsBackup.PARTIAL_VERSION, decodedAfter.schemaVersion)
        assertEquals("""{"bookmark_folders":[],"bookmarks":[],"history":[]}""", decodedAfter.migration!!.library.toString())
        val afterSettings = """{"format":"${SettingsBackup.FORMAT_ID}","settings":{"browser":{"theme":"LIGHT"}},"schemaVersion":${SettingsBackup.SCHEMA_VERSION}}"""
        assertEquals("LIGHT", SettingsBackupCodec.decode(afterSettings).settings.browser?.theme)
        // Old v1 file with neither migration nor passwords is still accepted.
        val legacy = SettingsBackupCodec.decode("""{"format":"${SettingsBackup.FORMAT_ID}","schemaVersion":1,"settings":{"home":{"fixedUrl":"https://example.test/"}}}""")
        assertNull(legacy.migration)
        assertNull(legacy.passwords)
        assertNull(legacy.settings.home?.mode)
        assertEquals("https://example.test/", legacy.settings.home?.fixedUrl)
        applyLegacyHomeAndVerifyModes(legacy)
        // A v1 file that also carries migration/passwords ignores them instead of failing.
        val legacyWithExtras = """{"format":"${SettingsBackup.FORMAT_ID}","migration":{"library":{"bookmark_folders":[],"bookmarks":[],"history":[]}},"passwords":{"enabled":true,"excluded":[],"entries":[]},"schemaVersion":1,"settings":{"browser":{"theme":"DARK"}}}"""
        assertEquals("DARK", SettingsBackupCodec.decode(legacyWithExtras).settings.browser?.theme)
    }

    @Test fun unknownExtensionFieldsStayCompatible() {
        val text = """{"format":"${SettingsBackup.FORMAT_ID}","schemaVersion":1,"futureTop":{"deep":[1,2,{"x":"y"}]},
            "settings":{"browser":{"theme":"DARK","futureToggle":true,"futureObject":{"a":1}},"futureGroup":{"a":1}},
            "migration":{"library":{"bookmark_folders":[],"bookmarks":[],"history":[],"futureTable":[[1,2,3]]},"futureField":42}}"""
        val decoded = SettingsBackupCodec.decode(text)
        assertEquals("DARK", decoded.settings.browser?.theme)
        assertNull(decoded.migration)
    }

    @Test fun invalidBrowserSettingCarriesTheGroupNameForPartialFallback() {
        val backup = SettingsBackupCodec.decode(complete)
        val invalid = backup.copy(settings = backup.settings.copy(
            browser = backup.settings.browser!!.copy(theme = "NOT_A_THEME")))
        val error = assertThrows(SettingsBackupException::class.java) {
            SettingsBackupCodec.prepareExport(invalid)
        }
        assertEquals(listOf("browser"), error.groups)
    }

    @Test fun everySingleGroupIndividuallyRoundTripsThroughPrepareExportAndDecode() {
        for (onlyGroup in SettingsBackup.ALL_GROUPS) {
            val missing = SettingsBackup.ALL_GROUPS.filter { it != onlyGroup }
            val root = partial(*missing.toTypedArray())
            // Remove empty search container when neither search half is selected.
            if (onlyGroup != "webSearch" && onlyGroup != "imageSearch") {
                root.getJSONObject("settings").remove("search")
            }
            val decoded = SettingsBackupCodec.decode(root.toString())
            assertEquals("schema for $onlyGroup", SettingsBackup.PARTIAL_VERSION, decoded.schemaVersion)
            assertEquals("missingGroups for $onlyGroup", missing, decoded.missingGroups)
            val prepared = SettingsBackupCodec.prepareExport(decoded)
            val reencoded = SettingsBackupCodec.encode(prepared.backup)
            val redecoded = SettingsBackupCodec.decode(reencoded)
            assertEquals("round-trip missingGroups for $onlyGroup", missing, redecoded.missingGroups)
            assertEquals("canonical JSON for $onlyGroup", reencoded, SettingsBackupCodec.encode(redecoded))
            val json = JSONObject(reencoded)
            if (onlyGroup == "passwords") {
                assertTrue(json.has("passwords"))
                assertEquals(0, json.getJSONObject("settings").length())
            } else {
                assertFalse("passwords absent for $onlyGroup", json.has("passwords"))
            }
            if (onlyGroup != "webSearch" && onlyGroup != "imageSearch") {
                assertFalse("search omitted for $onlyGroup", json.getJSONObject("settings").has("search"))
            }
        }
    }

    /** Applies a real decoded format-1 home payload through SettingsTransfer and re-reads HomeRepository. */
    private fun applyLegacyHomeAndVerifyModes(urlOnlyBackup: SettingsBackup) = kotlinx.coroutines.runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication() as android.app.Application
        val prefs = context.getSharedPreferences("browser_settings", android.content.Context.MODE_PRIVATE)
        val filter = com.purebrowser.filter.FilterController(context, 0)
        val bookmarks = com.purebrowser.data.BookmarkManager(context)
        val history = com.purebrowser.data.HistoryManager(context)
        val transfer = SettingsTransfer(
            context, filter, com.purebrowser.filter.FilterSubscriptions(context, filter),
            com.purebrowser.site.SiteSettingsRepository(context), bookmarks, history,
        )
        fun reloaded() = com.purebrowser.home.HomeRepository(context).loadSettings()
        try {
            // 1. Fresh install: effective mode is NAVIGATION and stays NAVIGATION after URL-only import.
            prefs.edit().clear().commit()
            assertEquals(com.purebrowser.home.HomepageMode.NAVIGATION, reloaded().mode)
            val freshResult = transfer.apply(urlOnlyBackup)
            assertTrue(freshResult.failed.isEmpty())
            assertEquals(com.purebrowser.home.HomepageMode.NAVIGATION, reloaded().mode)
            assertEquals("https://example.test/", reloaded().fixedUrl)

            // 2. Explicitly chosen NAVIGATION with an existing fixed URL stays NAVIGATION.
            prefs.edit().clear().commit()
            com.purebrowser.home.HomeRepository(context).saveMode(com.purebrowser.home.HomepageMode.NAVIGATION)
            com.purebrowser.home.HomeRepository(context).saveFixedUrl("https://old.example/")
            assertTrue(transfer.apply(urlOnlyBackup).failed.isEmpty())
            assertEquals(com.purebrowser.home.HomepageMode.NAVIGATION, reloaded().mode)
            assertEquals("https://example.test/", reloaded().fixedUrl)

            // 3. Legacy device with only an old URL (no homepage_mode) keeps FIXED_URL via its saved fallback,
            //    and historical URL-only fallback still works when the import carries no URL.
            prefs.edit().clear().putString("homepage", "https://legacy.example/start").commit()
            assertEquals(com.purebrowser.home.HomepageMode.FIXED_URL, reloaded().mode)
            assertTrue(transfer.apply(urlOnlyBackup).failed.isEmpty())
            assertEquals(com.purebrowser.home.HomepageMode.FIXED_URL, reloaded().mode)
            assertEquals("https://example.test/", reloaded().fixedUrl)
            prefs.edit().remove("homepage_mode").putString("homepage", "https://legacy2.example/start").commit()
            com.purebrowser.home.HomeRepository(context).importSettings(null, null, true)
            assertEquals(com.purebrowser.home.HomepageMode.FIXED_URL, reloaded().mode)
            assertEquals("https://legacy2.example/start", reloaded().fixedUrl)

            // 4. Explicit mode in the file wins on both fresh and legacy devices.
            val explicitFixed = SettingsBackupCodec.decode(
                """{"format":"${SettingsBackup.FORMAT_ID}","schemaVersion":1,"settings":{"home":{"mode":"FIXED_URL","fixedUrl":"https://fixed.example/"}}}""")
            prefs.edit().clear().commit()
            assertTrue(transfer.apply(explicitFixed).failed.isEmpty())
            assertEquals(com.purebrowser.home.HomepageMode.FIXED_URL, reloaded().mode)
            assertEquals("https://fixed.example/", reloaded().fixedUrl)

            val explicitNav = SettingsBackupCodec.decode(
                """{"format":"${SettingsBackup.FORMAT_ID}","schemaVersion":1,"settings":{"home":{"mode":"NAVIGATION","fixedUrl":"https://nav.example/"}}}""")
            prefs.edit().clear().putString("homepage", "https://legacy.example/").commit()
            assertTrue(transfer.apply(explicitNav).failed.isEmpty())
            assertEquals(com.purebrowser.home.HomepageMode.NAVIGATION, reloaded().mode)
            assertEquals("https://nav.example/", reloaded().fixedUrl)
        } finally {
            prefs.edit().clear().commit()
            bookmarks.close()
            history.close()
            filter.close()
        }
    }

}
