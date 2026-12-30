package com.purebrowser.backup

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import com.purebrowser.App
import com.purebrowser.data.*
import com.purebrowser.download.*
import com.purebrowser.home.HomeRepository
import com.purebrowser.reader.ReaderStyle
import com.purebrowser.tabs.TabManager
import com.purebrowser.translate.*
import com.purebrowser.password.SavedPassword
import com.purebrowser.userscript.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
@LooperMode(LooperMode.Mode.PAUSED)
class BrowserMigrationTest {
    private val app get() = RuntimeEnvironment.getApplication() as App

    @org.junit.Before fun vault() = runBlocking {
        app.passwords.initialize()
        app.passwords.protect("test-master".toCharArray())
    }

    @After fun close() {
        app.downloadHandler.closeAndAwait()
        app.filterController.close()
        app.bookmarks.close()
        app.history.close()
    }

    @Test fun scheduledBackupDistinguishesUnselectedMissingAndEmptySessions() = runBlocking {
        val home = HomeRepository(app)
        val prefs = app.getSharedPreferences("normal_tabs", Context.MODE_PRIVATE)
        home.importSettings(null, null, false)
        val partial = app.settingsTransfer.collectScheduledBackup("test").backup
        assertEquals(listOf("tabs"), partial.missingGroups)
        val tabs = TabManager()
        try {
            tabs.createTab("https://keep.test/", title = "Keep")
            val target = tabs.snapshotMetadata().getString("tabs")
            prefs.edit().putString("tabs", target).putInt("current", 1).commit()
            val prepared = app.passwords.prepareImport(requireNotNull(partial.passwords))
            assertTrue(app.settingsTransfer.apply(partial, prepared).failed.isEmpty())
            assertEquals(target, prefs.getString("tabs", null))
        } finally { tabs.cleanup() }
        home.importSettings(null, null, true)
        prefs.edit().clear().commit()
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { app.settingsTransfer.collectScheduledBackup("test") }
        }
        prefs.edit().putString("tabs", "[]").putInt("current", -1).commit()
        val complete = app.settingsTransfer.collectScheduledBackup("test").backup
        assertTrue(complete.missingGroups.isEmpty())
        assertEquals("[]", complete.migration!!.tabSnapshot().getString("tabs"))
    }

    @Test fun nonFiniteSpeechRateUsesReaderDefaultOnExport() = runBlocking {
        app.getSharedPreferences("reader_speech", Context.MODE_PRIVATE).edit().putFloat("rate", Float.NaN).commit()
        val result = app.settingsTransfer.collectMigration(
            "test", TabManager().snapshotMetadata(), partial = true, selectedGroups = setOf("preferences"),
        )
        assertEquals(1f, result.backup.migration!!.speechRate)
    }

    @Test fun completeBackupRefusesUnreadableGroupsByName() {
        app.getSharedPreferences("search_engines", Context.MODE_PRIVATE).edit()
            .putString("custom_engines", "{not json").commit()
        val error = assertThrows(SettingsBackupException::class.java) {
            runBlocking { app.settingsTransfer.collectMigration("test", TabManager().snapshotMetadata()) }
        }
        assertEquals(listOf("webSearch"), error.groups)
    }

    @Test fun partialMigrationOmitsIncompleteSearchHalfAndKeepsTargetDataOnRestore() = runBlocking {
        val prefs = app.getSharedPreferences("search_engines", Context.MODE_PRIVATE)
        val webCustom = com.purebrowser.search.SearchEngineManager(app).addCustomEngine("KeepMe", "https://keep.example/?q={query}")
        // Valid engine mixed with an invalid URL: daily list tolerates it, backup must not export a truncated list.
        prefs.edit().putString("custom_engines",
            """[{"id":"${webCustom.id}","name":"KeepMe","url":"https://keep.example/?q={query}"},{"id":"custom_bad","name":"Bad","url":"not-a-url"}]""").commit()
        val images = com.purebrowser.search.SearchEngineManager(app, com.purebrowser.search.SearchEngineKind.IMAGE)
        val imageCustom = images.addCustomEngine("SourceImg", "https://srcimg.example/?url={imageUrl}")
        images.setCurrentEngine(imageCustom)

        val dailyWeb = com.purebrowser.search.SearchEngineManager(app).getAvailableEngines().filter { it.isCustom }
        assertEquals(listOf(webCustom), dailyWeb)

        val export = app.settingsTransfer.collectMigration(
            "test", TabManager().snapshotMetadata(), partial = true, selectedGroups = setOf("webSearch", "imageSearch"),
        )
        assertEquals(listOf("webSearch"), export.failedGroups)
        assertTrue("webSearch" in export.backup.missingGroups)
        assertTrue("imageSearch" !in export.backup.missingGroups)
        assertNull(export.backup.settings.search?.customEngines)
        assertNull(export.backup.settings.search?.currentEngineId)
        assertEquals(imageCustom.id, export.backup.settings.search?.currentImageEngineId)

        // Restore onto a target with its own webSearch data: missing webSearch must not overwrite it,
        // nor be reported as a failed restore group.
        val decoded = SettingsBackupCodec.decode(SettingsBackupCodec.encode(export.backup))
        val targetWeb = com.purebrowser.search.SearchEngineManager(app)
        targetWeb.removeCustomEngine(webCustom.id)
        val destWeb = targetWeb.addCustomEngine("DestWeb", "https://destweb.example/?q={query}")
        targetWeb.setCurrentEngine(destWeb)
        val targetPrefsBefore = prefs.getString("custom_engines", null)

        val result = app.settingsTransfer.apply(decoded)
        assertTrue(result.failed.isEmpty())
        assertTrue(result.displayFailed.isEmpty())
        assertEquals(listOf("imageSearch"), result.displayApplied)
        assertEquals(destWeb.id, targetWeb.getCurrentEngine().id)
        assertEquals(targetPrefsBefore, prefs.getString("custom_engines", null))
        assertEquals(listOf(destWeb), targetWeb.getAvailableEngines().filter { it.isCustom })
        assertEquals(listOf(imageCustom), images.getAvailableEngines().filter { it.isCustom })
    }

    @Test fun incompleteCustomSearchStoresFailBackupWhileRealEmptyListsExport() = runBlocking {
        val prefs = app.getSharedPreferences("search_engines", Context.MODE_PRIVATE)
        val tabs = TabManager().snapshotMetadata()
        val valid = """{"id":"custom_ok","name":"Ok","url":"https://ok.example/?q={query}"}"""
        val overLimit = (0 until 13).joinToString(",") { """{"id":"custom_n$it","name":"Engine $it","url":"https://n$it.example/?q={query}"}""" }
        val cases = listOf(
            "mixed invalid" to "[$valid,{\"id\":\"custom_broken\",\"name\":\"Broken\",\"url\":\"ftp://x\"}]",
            "all invalid" to """[{"id":"custom_bad","name":"","url":"https://x.example/?q={query}"}]""",
            "builtin name collision" to "[$valid,{\"id\":\"custom_bing2\",\"name\":\"Bing\",\"url\":\"https://b.example/?q={query}\"}]",
            "duplicate custom names" to "[$valid,{\"id\":\"custom_ok2\",\"name\":\"ok\",\"url\":\"https://c.example/?q={query}\"}]",
            "over limit" to "[$overLimit]",
            "blank string" to "",
        )
        for ((label, raw) in cases) {
            prefs.edit().putString("custom_engines", raw).commit()
            val partial = app.settingsTransfer.collectMigration("test", tabs, partial = true)
            assertEquals("partial failed groups for $label", listOf("webSearch"), partial.failedGroups)
            assertTrue("webSearch in missingGroups for $label", "webSearch" in partial.backup.missingGroups)
            assertTrue("imageSearch still written for $label", "imageSearch" in partial.writtenGroups)

            // Automatic migration keeps its completeness requirement and refuses the backup.
            try {
                app.settingsTransfer.collectMigration("test", tabs)
                throw AssertionError("automatic migration accepted incomplete webSearch ($label)")
            } catch (error: SettingsBackupException) {
                assertEquals("auto migration groups for $label", listOf("webSearch"), error.groups)
            }
        }

        // Symmetric image half failure leaves a healthy web half writable.
        val validImage = """{"id":"custom_i","name":"Img","url":"https://img.example/?url={imageUrl}"}"""
        prefs.edit().remove("custom_engines")
            .putString("custom_image_engines", "[$validImage,{\"id\":\"custom_i2\",\"name\":\"BadImg\",\"url\":\"javascript:1\"}]")
            .commit()
        val imagePartial = app.settingsTransfer.collectMigration("test", tabs, partial = true)
        assertEquals(listOf("imageSearch"), imagePartial.failedGroups)
        assertTrue("webSearch" in imagePartial.writtenGroups)
        assertTrue("imageSearch" !in imagePartial.writtenGroups)

        // Genuine empty arrays and absent keys still export as valid empty custom lists.
        for (raw in listOf<String?>("[]", null)) {
            val edit = prefs.edit().remove("custom_engines").remove("custom_image_engines")
            if (raw != null) edit.putString("custom_engines", raw)
            edit.commit()
            val complete = app.settingsTransfer.collectMigration("test", tabs)
            assertTrue(complete.failedGroups.isEmpty())
            assertEquals(emptyList<BackupCustomEngine>(), complete.backup.settings.search?.customEngines)
        }
    }

    @Test fun manyTabsSurviveBackupValidation() = runBlocking {
        val tabs = TabManager()
        try {
            val tabCount = 64
            repeat(tabCount - 1) { tabs.createTab() }
            tabs.tabs.forEachIndexed { index, tab ->
                tab.url = "https://example.test/" + "a".repeat(8_000) + index
                tab.title = "t".repeat(TabManager.MAX_TAB_TITLE_LENGTH)
            }
            val snapshot = tabs.snapshotMetadata()
            val data = BrowserMigrationCodec.collect(app, app.userScripts, app.downloadHandler, snapshot, com.purebrowser.filter.FilterSnapshots(emptyMap()))
            val imported = BrowserMigrationCodec.decode(BrowserMigrationCodec.encode(data))
            assertEquals(snapshot.getString("tabs"), imported.tabSnapshot().getString("tabs"))
        } finally { tabs.cleanup() }
    }

    @Test fun completeFileRestoresBrowserDataAndKeepsPrivateValuesOut() = runBlocking {
        val bookmarks = app.bookmarks
        bookmarks.importBookmarks(listOf(
            ImportedBookmark("Second", "https://example.test/2", listOf("Work", "Nested")),
            ImportedBookmark("First", "https://example.test/1", listOf("Work", "Nested")),
        ), listOf(listOf("Empty")))
        app.history.importHistory(listOf(ImportedHistory("Visited", "https://example.test/visit", 12345, 7)))
        val libraryBefore = LibraryBackup.collect(app).toString()
        val home = HomeRepository(app)
        val icon = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        home.upsertShortcut("Shortcut", "https://example.test/home#section", icon)
        val shortcutsBefore = home.exportShortcuts().toString()
        icon.recycle()
        val preferences = BrowserPreferencesRepository(app)
        preferences.save(preferences.load().copy(theme = ThemeMode.DARK, bottomAddressBar = false))
        val reader = ReaderStyle(24, 2f, ReaderStyle.Paper.WARM)
        ReaderStyle.save(app, reader)
        app.getSharedPreferences("reader_speech", 0).edit().putFloat("rate", 1.5f).putString("engine", "device.only.engine").commit()
        val translation = TranslationSettings(TranslationProvider.AZURE, "ja", "en", TranslationPageMode.COMPARE,
            azureKey = "test-key", azureRegion = "region")
        TranslationSettingsRepository(app).save(translation)
        val source = """
            // ==UserScript==
            // @name Portable script
            // @namespace tests
            // @match https://example.test/*
            // @grant GM_setValue
            // @require https://example.test/dependency.js
            // @resource greeting https://example.test/greeting.txt
            // ==/UserScript==
            window.portable = true;
        """.trimIndent() + "\n/*" + "汉😀".repeat(180_000) + "*/"
        val script = InstalledUserScript(UserScriptMetadata.parse(source), source, "https://example.test/script.user.js",
            listOf("window.dependency = true;"), values = "{\"normal\":42}",
            resources = mapOf("greeting" to ScriptResource("text/plain", "aGVsbG8=")))
        app.userScripts.importScripts(listOf(script))
        app.userScripts.beginPrivateSession()
        assertTrue(app.userScripts.changeValue(script.metadata.id, "set", "privateOnly", "secret-private-value", app.userScripts.privateSession))
        val tabs = TabManager()
        tabs.createTab("https://example.test/page#anchor", title = "Page")
        tabs.currentTab!!.group = "Work"
        val tabsBefore = tabs.snapshotMetadata()
        val records = DownloadMetadataStore(app.getSharedPreferences("downloads", Context.MODE_PRIVATE))
        records.save(listOf(
            DownloadMetadata(-700, DownloadBackend.LOCAL, "https://example.test/file", "ua", "secret-cookie", null,
                "application/octet-stream", "saved.bin", "https://example.test/ref", 100, DownloadStatus.COMPLETED,
                bytesDownloaded = 64, totalBytes = 64, destinationUri = "content://old-device/file"),
            DownloadMetadata(-701, DownloadBackend.LOCAL, "https://private.test/secret", "ua", "private-cookie", null,
                "application/octet-stream", "private.bin", "https://private.test/ref", 101, DownloadStatus.COMPLETED,
                identity = DownloadIdentity.PrivateSession("old")),
            DownloadMetadata(-702, DownloadBackend.LOCAL, DownloadValidation.PAGE_FILE_PREFIX, "ua", null, null,
                "application/octet-stream", "page.bin", null, 102, DownloadStatus.COMPLETED),
        ), confirmed = true)
        app.filterSubscriptions.initialize()
        assertTrue(app.filterSubscriptions.importConfiguration(emptyMap(), listOf(Triple("Saved rules", "https://example.test/rules", true)),
            payloads = mapOf("https://example.test/rules" to "||ads.example.test^"), autoUpdate = false).ok)
        val exported = app.settingsTransfer.collectMigration("test", tabsBefore)
        val text = SettingsBackupCodec.encode(exported.backup)
        assertFalse(text.contains("device.only.engine"))
        assertFalse(text.contains("secret-private-value"))
        assertFalse(text.contains("secret-cookie"))
        assertFalse(text.contains("private.test"))
        assertFalse(text.contains("content://old-device"))
        val encrypted = EncryptedBackup.encode(exported, "portable-password".toCharArray())
        assertFalse(encrypted.contains("test-key"))
        val decoded = EncryptedBackup.decode(encrypted, "portable-password".toCharArray())
        val legacy = JSONObject(text).put("schemaVersion", 2).apply { remove("passwords") }
        assertNull(SettingsBackupCodec.decode(legacy.toString()).passwords)
        assertEquals(SettingsBackup.PASSWORD_VERSION, decoded.schemaVersion)
        assertEquals("test-key", decoded.migration!!.translation.azureKey)
        val oldMigration = BrowserMigrationCodec.encode(decoded.migration!!)
        assertFalse(oldMigration.getJSONObject("translation").has("automaticSites"))
        oldMigration.getJSONObject("translation").put("automaticSites", JSONArray().put("https://example.test"))
        assertEquals(translation, BrowserMigrationCodec.decode(oldMigration).translation)

        // Replace the destination's unrelated data; this is not the legacy merge path.
        bookmarks.addBookmark("Other device", "https://other.test/")
        app.history.addHistory("Other device", "https://other.test/")
        home.upsertShortcut("Other device", "https://other.test/", null)
        app.userScripts.importScripts(emptyList())
        ReaderStyle.save(app, ReaderStyle())
        app.getSharedPreferences("reader_speech", 0).edit().putFloat("rate", 1f).commit()
        TranslationSettingsRepository(app).save(TranslationSettings())
        preferences.save(preferences.load().copy(theme = ThemeMode.LIGHT))
        val groups = app.settingsTransfer.preview(decoded).groups
        groups.forEach { assertNotNull(it, com.purebrowser.ui.settings.settingsGroupTitle(it)) }
        val result = app.settingsTransfer.apply(decoded, app.passwords.prepareImport(requireNotNull(decoded.passwords)))
        assertEquals(emptyList<String>(), result.failed)
        assertEquals(groups.toSet(), result.applied.toSet())
        assertEquals(libraryBefore, LibraryBackup.collect(app).toString())
        assertEquals(shortcutsBefore, home.exportShortcuts().toString())
        assertEquals(ThemeMode.DARK, preferences.load().theme)
        assertEquals(reader, ReaderStyle.load(app))
        assertEquals(1.5f, app.getSharedPreferences("reader_speech", 0).getFloat("rate", 0f))
        val oldSpeech = BrowserMigrationCodec.encode(decoded.migration!!).apply { remove("speechRate") }
        assertNull(BrowserMigrationCodec.decode(oldSpeech).speechRate)
        oldSpeech.put("speechRate", 100)
        assertThrows(IllegalArgumentException::class.java) { BrowserMigrationCodec.decode(oldSpeech) }
        assertEquals(translation, TranslationSettingsRepository(app).load())
        val coldScripts = UserScriptStore(app).apply { initialize() }
        assertEquals(listOf(script), coldScripts.exportScripts())
        val restoredTabs = TabManager()
        assertTrue(restoredTabs.restoreMetadata(app, "normal_tabs"))
        assertEquals(tabsBefore.getString("tabs"), restoredTabs.snapshotMetadata().getString("tabs"))
        assertEquals(tabsBefore.getInt("current"), restoredTabs.currentIndex)
        assertEquals("||ads.example.test^", app.filterSubscriptions.exportPayloads()["https://example.test/rules"])
        val downloads = app.downloadHandler.downloads.value
        assertEquals(3, downloads.size)
        assertTrue(downloads.all { it.recordOnly && !it.canResume && !it.canPause })
        assertNull(downloads.single { it.filename == "page.bin" }.sourceUrl)
        assertNull(app.downloadHandler.retry(downloads.first().id))
        assertNull(app.downloadHandler.existingTaskFor("https://example.test/file", false))
        val coldRecords = records.load()
        assertTrue(coldRecords.entries.all { it.recordOnly && it.destinationUri == null && it.cookie == null })
        assertTrue(coldRecords.interruptedIds.isEmpty())
    }

    @Test fun aBackupWithMoreDownloadRecordsThanTheOldCapStillImports() = runBlocking<Unit> {
        val backup = app.settingsTransfer.collectMigration("test", TabManager().snapshotMetadata()).backup
        fun row(filename: String, url: String, isPrivate: Boolean) = JSONObject().put("filename", filename)
            .put("url", url).put("private", isPrivate)
            .put("status", "COMPLETED").put("bytes", 0).put("total", 0).put("timestamp", 1)
            .put("mime", "application/octet-stream").put("directory", "Downloads")
        // The exporter writes every accepted record, so decoding has to accept that same set back
        // whatever the count and the encoded size.
        val rows = JSONArray()
        repeat(300) { index -> rows.put(row("file-$index", "https://example.test/" + "x".repeat(8_000), false)) }
        val root = JSONObject(SettingsBackupCodec.encode(backup))
        root.getJSONObject("migration").put("downloads", rows)
        val decoded = SettingsBackupCodec.decode(root.toString())
        assertEquals(300, decoded.migration!!.downloads.length())
        // Row validation is unchanged: a private record still may not carry an address.
        val leaking = JSONObject(SettingsBackupCodec.encode(backup))
        leaking.getJSONObject("migration").put("downloads",
            JSONArray().put(row("private.bin", "https://private.test/secret", true)))
        assertThrows(SettingsBackupException::class.java) { SettingsBackupCodec.decode(leaking.toString()) }
    }

    @Test fun malformedMigrationIsRejectedBeforeAnyLibraryChanges() = runBlocking {
        app.bookmarks.addBookmark("Keep", "https://keep.test/")
        val backup = app.settingsTransfer.collectMigration("test", TabManager().snapshotMetadata()).backup
        val root = JSONObject(SettingsBackupCodec.encode(backup))
        root.getJSONObject("migration").getJSONObject("tabs").put("tabs", JSONArray().put(
            JSONObject().put("id", "unsafe").put("url", "javascript:alert(1)").put("title", "Bad").put("group", "")))
            .put("current", 0)
        assertThrows(SettingsBackupException::class.java) { SettingsBackupCodec.decode(root.toString()) }
        assertEquals(1, app.bookmarks.countBookmarks())
        val invalidScript = JSONObject(SettingsBackupCodec.encode(backup))
        invalidScript.getJSONObject("migration").put("scripts", JSONArray().put(JSONObject().put("source", "alert(1)")))
        assertThrows(SettingsBackupException::class.java) { SettingsBackupCodec.decode(invalidScript.toString()) }
        assertEquals(1, app.bookmarks.countBookmarks())
    }

    @Test fun untitledPagesWithLongUrlsSurviveMigration() = runBlocking {
        // Both repositories use the full URL as a title when the page has no title.
        val url = "https://example.test/" + "a".repeat(800)
        app.bookmarks.addBookmark("", url)
        app.history.addHistory("", url)
        val original = LibraryBackup.collect(app).toString()
        val backup = app.settingsTransfer.collectMigration("test", TabManager().snapshotMetadata()).backup
        val decoded = SettingsBackupCodec.decode(SettingsBackupCodec.encode(backup))
        app.bookmarks.addBookmark("Changed", url)
        app.history.addHistory("Changed", url)
        assertEquals(emptyList<String>(), app.settingsTransfer.apply(decoded, app.passwords.prepareImport(requireNotNull(decoded.passwords))).failed)
        assertEquals(original, LibraryBackup.collect(app).toString())
    }

    @Test fun blankFolderNamesAreRejectedBeforeRestore() = runBlocking {
        val folder = app.bookmarks.addFolder("Keep folder")
        app.bookmarks.addBookmark("Keep bookmark", "https://keep.test/")
        val original = LibraryBackup.collect(app).toString()
        val backup = app.settingsTransfer.collectMigration("test", TabManager().snapshotMetadata()).backup
        for (title in listOf("", " \t ")) {
            val root = JSONObject(SettingsBackupCodec.encode(backup))
            root.getJSONObject("migration").getJSONObject("library").getJSONArray("bookmark_folders")
                .getJSONArray(0).put(2, title)
            assertThrows(SettingsBackupException::class.java) { SettingsBackupCodec.decode(root.toString()) }
            assertEquals(original, LibraryBackup.collect(app).toString())
            assertEquals(folder, app.bookmarks.getFolders().single().id)
        }
    }

    @Test fun incompleteTranslationEndpointDoesNotBlockBackup() = runBlocking {
        val repository = TranslationSettingsRepository(app)
        val draft = repository.load().copy(libreEndpoint = "https://")
        repository.save(draft)
        val backup = app.settingsTransfer.collectMigration("test", TabManager().snapshotMetadata()).backup
        val decoded = SettingsBackupCodec.decode(SettingsBackupCodec.encode(backup))
        repository.save(TranslationSettings())
        assertEquals(emptyList<String>(), app.settingsTransfer.apply(decoded, app.passwords.prepareImport(requireNotNull(decoded.passwords))).failed)
        assertEquals(draft, repository.load())
    }

    @Test fun completeBackupReportsFifteenGroupsAndMissingPasswordsReportsFourteen() = runBlocking {
        val export = app.settingsTransfer.collectMigration("test", TabManager().snapshotMetadata())
        val decoded = SettingsBackupCodec.decode(SettingsBackupCodec.encode(export.backup))
        assertEquals(SettingsBackup.ALL_GROUPS.size, 15)
        val prepared = app.passwords.prepareImport(requireNotNull(decoded.passwords))
        val full = app.settingsTransfer.apply(decoded, prepared)
        assertTrue(full.failed.toString(), full.failed.isEmpty())
        assertEquals(15, full.displayApplied.size)
        assertEquals(SettingsBackup.ALL_GROUPS.toSet(), full.displayApplied.toSet())
        assertTrue(full.displayApplied.containsAll(listOf("webSearch", "imageSearch")))
        // Missing password group: the file carries the other 14 units.
        val noPasswords = export.backup.copy(
            passwords = null,
            schemaVersion = SettingsBackup.PARTIAL_VERSION,
            missingGroups = listOf("passwords"),
        )
        val partial = SettingsBackupCodec.decode(SettingsBackupCodec.encode(noPasswords))
        val result = app.settingsTransfer.apply(partial)
        assertTrue(result.failed.toString(), result.failed.isEmpty())
        assertEquals(14, result.displayApplied.size)
        assertEquals(SettingsBackup.ALL_GROUPS.toSet() - "passwords", result.displayApplied.toSet())
    }

    @Test fun partialManualBackupRestoresPresentGroupsAndKeepsLocalPasswords() = runBlocking {
        app.passwords.update { it.copy(entries = listOf(SavedPassword("keep-password", "https://login.example.test", "user", "secret"))) }
        app.getSharedPreferences("search_engines", Context.MODE_PRIVATE).edit()
            .putString("custom_engines", "{not json").commit()
        val tabs = TabManager()
        val export = app.settingsTransfer.collectMigration("test", tabs.snapshotMetadata(), partial = true)
        assertEquals(listOf("webSearch"), export.backup.missingGroups)
        assertEquals(SettingsBackup.PARTIAL_VERSION, export.backup.schemaVersion)
        val withPasswordsMissing = export.backup.copy(
            passwords = null,
            missingGroups = SettingsBackup.ALL_GROUPS.filter { it == "webSearch" || it == "passwords" },
        )
        val decoded = SettingsBackupCodec.decode(SettingsBackupCodec.encode(withPasswordsMissing))
        assertNull(decoded.passwords)
        assertEquals(listOf("passwords", "webSearch"), decoded.missingGroups)
        val preview = app.settingsTransfer.preview(decoded)
        assertTrue("search" in preview.groups)
        val passwordsBefore = app.passwords.snapshot()
        val result = app.settingsTransfer.apply(decoded)
        assertTrue(result.failed.toString(), result.failed.isEmpty())
        assertFalse("passwords" in result.failed)
        assertFalse("passwords" in result.unmigrated)
        assertFalse("webSearch" in result.failed)
        assertEquals(passwordsBefore, app.passwords.snapshot())
        tabs.cleanup()
    }

    @Test fun anExplicitlyEmptyScriptsGroupClearsLocalScriptsWhileMissingPasswordsStay() = runBlocking {
        val source = "// ==UserScript==\n// @name Temp\n// @namespace t\n// @match https://example.test/*\n// ==/UserScript==\n1"
        app.userScripts.importScripts(listOf(InstalledUserScript(
            UserScriptMetadata.parse(source), source, null, emptyList(), true, "{}", emptyMap())))
        val export = app.settingsTransfer.collectMigration("test", TabManager().snapshotMetadata())
        val backup = export.backup
        val explicitEmpty = backup.copy(
            passwords = null, missingGroups = listOf("passwords"),
            schemaVersion = SettingsBackup.PARTIAL_VERSION,
            migration = backup.migration!!.copy(scripts = emptyList()),
        )
        val decoded = SettingsBackupCodec.decode(SettingsBackupCodec.encode(explicitEmpty))
        assertEquals(listOf("passwords"), decoded.missingGroups)
        assertTrue(decoded.migration!!.scripts.isEmpty())
        val result = app.settingsTransfer.apply(decoded)
        assertTrue(result.failed.toString(), result.failed.isEmpty())
        assertTrue(app.userScripts.scripts.value.isEmpty())
    }
    @Test fun partialBackupExcludesAGroupThatFailsExportValidationInsteadOfAbortingAll() = runBlocking {
        app.history.countHistory()
        val db = android.database.sqlite.SQLiteDatabase.openDatabase(
            app.getDatabasePath("browser.db").path, null,
            android.database.sqlite.SQLiteDatabase.OPEN_READWRITE)
        try {
            db.execSQL("INSERT INTO history (title,url,visit_time,visit_count,host) VALUES ('bad','',1,1,'')")
        } finally { db.close() }
        val export = app.settingsTransfer.collectMigration("test", TabManager().snapshotMetadata(), partial = true)
        assertTrue("library" in export.backup.missingGroups)
        assertTrue("passwords" !in export.backup.missingGroups)
        assertTrue(export.backup.missingGroups.size < SettingsBackup.ALL_GROUPS.size)
        val preview = app.settingsTransfer.preview(export.backup)
        assertTrue(preview.groups.isNotEmpty())
    }

    @Test fun passwordOnlyPartialBackupAppliesThePasswordGroupWithoutMigrationContainer() = runBlocking {
        val export = app.settingsTransfer.collectMigration("test", TabManager().snapshotMetadata())
        val backup = export.backup
        val only = backup.copy(
            schemaVersion = SettingsBackup.PARTIAL_VERSION,
            missingGroups = SettingsBackup.ALL_GROUPS.filter { it != "passwords" },
            settings = BackupSettings(),
            migration = null,
        )
        val prepared = app.passwords.prepareImport(requireNotNull(only.passwords))
        val result = app.settingsTransfer.apply(only, prepared)
        assertTrue(result.applied.contains("passwords"))
        assertTrue(result.unmigrated.none { it == "passwords" })
        assertTrue(result.failed.isEmpty())
    }

    @Test fun partialBackupExcludesTwoInvalidMigrationGroupsAndKeepsGoing() = runBlocking {
        app.history.countHistory()
        val db = android.database.sqlite.SQLiteDatabase.openDatabase(
            app.getDatabasePath("browser.db").path, null,
            android.database.sqlite.SQLiteDatabase.OPEN_READWRITE)
        try {
            db.execSQL("INSERT INTO history (title,url,visit_time,visit_count,host) VALUES ('bad','',1,1,'')")
        } finally { db.close() }
        val badTabs = android.os.Bundle().apply {
            putString("tabs", org.json.JSONArray().put(org.json.JSONObject().put("id", "bad-tab")
                .put("url", "ftp://invalid.example/").put("title", "bad").put("group", "")).toString())
            putInt("current", 0)
        }
        val export = app.settingsTransfer.collectMigration("test", badTabs, partial = true)
        assertTrue("library" in export.backup.missingGroups)
        assertTrue("tabs" in export.backup.missingGroups)
        assertTrue("passwords" !in export.backup.missingGroups)
    }

    @Test fun partialBackupDropsOnlyTheSearchHalfWhoseStoredEngineFailsValidation() = runBlocking {
        // Store contents the reader accepts (non-empty id, valid template) but the strict
        // export validation rejects: a custom engine id that is not in the custom_ format.
        app.getSharedPreferences("search_engines", Context.MODE_PRIVATE).edit()
            .putString("custom_image_engines",
                """[{"id":"bad-id","name":"Bad","url":"https://example.com/?image={imageUrl}"}]""").commit()
        val image = com.purebrowser.search.SearchEngineManager(app, com.purebrowser.search.SearchEngineKind.IMAGE)
        assertTrue("fixture must reach the collected backup", image.getAvailableEngines().any { it.id == "bad-id" })
        assertFalse(image.loadFailed)
        val export = app.settingsTransfer.collectMigration("test", TabManager().snapshotMetadata(), partial = true)
        assertEquals(listOf("imageSearch"), export.backup.missingGroups)
        val search = requireNotNull(export.backup.settings.search)
        assertNotNull("the valid web half must stay in the file", search.currentEngineId)
        assertNotNull(search.customEngines)
        assertNull(search.currentImageEngineId)
        assertNull(search.customImageEngines)
        assertEquals(SettingsBackup.PARTIAL_VERSION, export.backup.schemaVersion)
        val decoded = SettingsBackupCodec.decode(SettingsBackupCodec.encode(export.backup))
        assertTrue("search" in app.settingsTransfer.preview(decoded).groups)
    }

    @Test fun partialBackupKeepsTheValidSearchHalfWhenTheOtherHalfIsMissingAndAnotherGroupFailsValidation() = runBlocking {
        app.history.countHistory()
        app.getSharedPreferences("search_engines", Context.MODE_PRIVATE).edit()
            .putString("custom_engines", "{not json").commit()
        val db = android.database.sqlite.SQLiteDatabase.openDatabase(
            app.getDatabasePath("browser.db").path, null,
            android.database.sqlite.SQLiteDatabase.OPEN_READWRITE)
        try {
            db.execSQL("INSERT INTO history (title,url,visit_time,visit_count,host) VALUES ('bad','',1,1,'')")
        } finally { db.close() }
        val export = app.settingsTransfer.collectMigration("test", TabManager().snapshotMetadata(), partial = true)
        assertTrue("webSearch" in export.backup.missingGroups)
        assertTrue("library" in export.backup.missingGroups)
        assertTrue("imageSearch" !in export.backup.missingGroups)
        assertNotNull(export.backup.settings.search?.currentImageEngineId)
        val preview = app.settingsTransfer.preview(export.backup)
        assertTrue("search" in preview.groups)
    }

    @Test fun selectiveExportSkipsUnselectedDamagedStoresAndRestoresEachGroupIndependently() = runBlocking {
        // Seed distinct data in webSearch vs imageSearch, downloads vs downloadRecords, library, browser, home.
        val webSearch = com.purebrowser.search.SearchEngineManager(app, com.purebrowser.search.SearchEngineKind.WEB)
        val imageSearch = com.purebrowser.search.SearchEngineManager(app, com.purebrowser.search.SearchEngineKind.IMAGE)
        val customWeb = webSearch.addCustomEngine("WebSrc", "https://websrc.test/?q={query}")
        webSearch.setCurrentEngine(customWeb)
        val customImg = imageSearch.addCustomEngine("ImgSrc", "https://imgsrc.test/?img={imageUrl}")
        imageSearch.setCurrentEngine(customImg)

        val dlSettings = DownloadSettingsRepository(app)
        dlSettings.importSettings(8, null, false, 5, null)
        val records = DownloadMetadataStore(app.getSharedPreferences("downloads", Context.MODE_PRIVATE))
        records.save(listOf(
            DownloadMetadata(-810, DownloadBackend.LOCAL, "https://example.test/src.bin", "ua", null, null,
                "application/octet-stream", "src.bin", null, 500, DownloadStatus.COMPLETED,
                bytesDownloaded = 10, totalBytes = 10),
        ), confirmed = true)
        app.bookmarks.importBookmarks(
            listOf(
                ImportedBookmark("B2", "https://example.test/b2", listOf("FolderA")),
                ImportedBookmark("B1", "https://example.test/b1", listOf("FolderA")),
            ),
            listOf(listOf("FolderA"), listOf("EmptyFolder")),
        )
        app.history.importHistory(listOf(ImportedHistory("Hist1", "https://example.test/h1", 9999, 3)))
        val expectedLibrary = LibraryBackup.collect(app).toString()

        // Export ONLY webSearch, downloads, and library — even with locked/corrupt passwords vault!
        app.passwords.lock()
        val tabs = TabManager().snapshotMetadata()
        val exportWebOnly = app.settingsTransfer.collectMigration("test", tabs, partial = true, selectedGroups = setOf("webSearch"))
        assertEquals(listOf("webSearch"), exportWebOnly.writtenGroups)
        assertTrue(exportWebOnly.failedGroups.isEmpty())
        assertEquals(SettingsBackup.PARTIAL_VERSION, exportWebOnly.backup.schemaVersion)
        assertNull(exportWebOnly.backup.passwords)
        assertNotNull(exportWebOnly.backup.settings.search?.currentEngineId)
        assertNull(exportWebOnly.backup.settings.search?.currentImageEngineId)

        val exportDownloadsOnly = app.settingsTransfer.collectMigration("test", tabs, partial = true, selectedGroups = setOf("downloads"))
        assertEquals(listOf("downloads"), exportDownloadsOnly.writtenGroups)
        assertTrue("downloadRecords" in exportDownloadsOnly.backup.missingGroups)

        val exportLibraryOnly = app.settingsTransfer.collectMigration("test", tabs, partial = true, selectedGroups = setOf("library"))
        assertEquals(listOf("library"), exportLibraryOnly.writtenGroups)

        // Mutate destination values to prove unselected groups stay at destination values!
        webSearch.removeCustomEngine(customWeb.id)
        webSearch.setCurrentEngine(com.purebrowser.search.SearchEngine.BING)
        val destImg = imageSearch.addCustomEngine("ImgDest", "https://imgdest.test/?img={imageUrl}")
        imageSearch.setCurrentEngine(destImg)
        dlSettings.importSettings(2, null, false, 2, null)
        app.bookmarks.addBookmark("DestOnly", "https://dest.test/")
        app.history.addHistory("DestHist", "https://dest.test/h")

        // Apply webSearch-only backup: webSearch restores WebSrc, while imageSearch keeps ImgDest!
        val webDecoded = EncryptedBackup.decode(
            EncryptedBackup.encode(exportWebOnly, "pw".toCharArray()), "pw".toCharArray(),
        )
        val webApplied = app.settingsTransfer.apply(webDecoded)
        assertTrue(webApplied.failed.isEmpty())
        assertEquals(customWeb.id, com.purebrowser.search.SearchEngineManager(app, com.purebrowser.search.SearchEngineKind.WEB).getCurrentEngine().id)
        assertEquals(destImg.id, com.purebrowser.search.SearchEngineManager(app, com.purebrowser.search.SearchEngineKind.IMAGE).getCurrentEngine().id)

        // Apply downloads-only backup: threadCount=8 restored, downloadRecords untouched!
        val dlDecoded = EncryptedBackup.decode(
            EncryptedBackup.encode(exportDownloadsOnly, "pw".toCharArray()), "pw".toCharArray(),
        )
        assertTrue(app.settingsTransfer.apply(dlDecoded).failed.isEmpty())
        assertEquals(8, dlSettings.load().threadCount)
        assertEquals("src.bin", records.load().entries.single().filename)

        // Apply library-only backup: folders, order, and history match source exactly!
        val libDecoded = EncryptedBackup.decode(
            EncryptedBackup.encode(exportLibraryOnly, "pw".toCharArray()), "pw".toCharArray(),
        )
        assertTrue(app.settingsTransfer.apply(libDecoded).failed.isEmpty())
        assertEquals(expectedLibrary, LibraryBackup.collect(app).toString())

        // Verify every single group in ALL_GROUPS can be collected individually!
        app.passwords.unlock("test-master".toCharArray())
        for (group in SettingsBackup.ALL_GROUPS) {
            val single = app.settingsTransfer.collectMigration("test", tabs, partial = true, selectedGroups = setOf(group))
            assertEquals("single group $group", listOf(group), single.writtenGroups)
            assertTrue("no failures for $group", single.failedGroups.isEmpty())
            assertEquals("schema 4 for $group", SettingsBackup.PARTIAL_VERSION, single.backup.schemaVersion)
            val rt = EncryptedBackup.decode(EncryptedBackup.encode(single, "p".toCharArray()), "p".toCharArray())
            assertEquals(SettingsBackup.ALL_GROUPS.filter { it != group }, rt.missingGroups)
        }
    }

    @Test fun unselectedGroupsAreNotReadAndUnavailableSelectedTabsFailsOnlyTabsOnManualPath() = runBlocking {
        // Corrupt browser clear_scope, passwords vault, and webSearch; select only "home".
        app.getSharedPreferences("browser_preferences", Context.MODE_PRIVATE).edit()
            .putString("clear_scope", "{corrupt").commit()
        java.io.File(app.noBackupFilesDir, "passwords.json").writeText("{corrupt")
        app.getSharedPreferences("search_engines", Context.MODE_PRIVATE).edit()
            .putString("custom_engines", "{corrupt").commit()

        val homeOnly = app.settingsTransfer.collectMigration(
            "test", android.os.Bundle(), partial = true, selectedGroups = setOf("home"), tabsUnavailable = true,
        )
        assertEquals(listOf("home"), homeOnly.writtenGroups)
        assertTrue(homeOnly.failedGroups.isEmpty())

        // Selecting home + tabs with tabsUnavailable=true marks ONLY tabs as failed on manual path.
        val withTabs = app.settingsTransfer.collectMigration(
            "test", android.os.Bundle(), partial = true, selectedGroups = setOf("home", "tabs"), tabsUnavailable = true,
        )
        assertEquals(listOf("home"), withTabs.writtenGroups)
        assertEquals(listOf("tabs"), withTabs.failedGroups)

        // Selecting browser when clear_scope is damaged marks browser failed on manual path,
        // and blocks automatic migration.
        val withBrowser = app.settingsTransfer.collectMigration(
            "test", android.os.Bundle(), partial = true, selectedGroups = setOf("home", "browser"),
        )
        assertEquals(listOf("home"), withBrowser.writtenGroups)
        assertEquals(listOf("browser"), withBrowser.failedGroups)
    }

    @Test fun pinnedTabsSurviveBackupAndInvalidPinnedTypeIsRejected(): Unit = runBlocking {
        val tabs = TabManager()
        try {
            tabs.currentTab!!.url = "https://one.example"
            val pinnedId = tabs.createTab("https://pinned.example")
            assertTrue(tabs.setPinned(1, true))
            val export = app.settingsTransfer.collectMigration(
                "test", tabs.snapshotMetadata(), partial = true, selectedGroups = setOf("tabs"),
            )
            val decoded = SettingsBackupCodec.decode(SettingsBackupCodec.encode(export.backup))
            val restored = TabManager()
            try {
                assertTrue(restored.restoreMetadata(decoded.migration!!.tabSnapshot()))
                assertEquals(pinnedId, restored.tabs.first().id)
                assertTrue(restored.tabs.first().pinned)
                assertFalse(restored.tabs.last().pinned)
            } finally { restored.cleanup() }

            // Non-boolean pinned field in a backup payload must fail validation.
            val corrupted = JSONObject(SettingsBackupCodec.encode(export.backup))
            corrupted.getJSONObject("migration").getJSONObject("tabs")
                .getJSONArray("tabs").getJSONObject(0).put("pinned", "yes")
            assertThrows(SettingsBackupException::class.java) {
                SettingsBackupCodec.decode(corrupted.toString())
            }
        } finally { tabs.cleanup() }
    }

}
