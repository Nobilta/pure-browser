package com.purebrowser.backup

import com.purebrowser.privacy.ClearDataRequest
import com.purebrowser.privacy.ClearDataType
import com.purebrowser.privacy.HistoryPeriod
import android.app.Application
import com.purebrowser.core.PlaybackSpeed
import com.purebrowser.download.DownloadDestinationMode
import com.purebrowser.download.MAX_DOWNLOAD_THREADS
import com.purebrowser.site.SiteSettingsRepository
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercise the same two passes as a document opened through the picker. */
internal fun SettingsBackupCodec.decode(text: String): SettingsBackup =
    decode { text.byteInputStream() }

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsBackupCodecTest {

    private lateinit var encoded: String

    @Before fun setup() {
        encoded = SettingsBackupCodec.encode(fullBackup())
    }

    @Test fun roundTripPreservesEveryGroupAndField() {
        val decoded = SettingsBackupCodec.decode(encoded)
        assertEquals(fullBackup(), decoded)
    }

    @Test fun fixedHomepageHasTheSameUrlRangeAsHomeRepository() {
        val url = "https://example.org/?" + "x".repeat(SettingsBackupCodec.MAX_LIBRARY_URL_CHARS)
        val original = fullBackup()
        val backup = original.copy(settings = original.settings.copy(home =
            original.settings.home!!.copy(mode = "FIXED_URL", fixedUrl = url)))
        assertEquals(backup, SettingsBackupCodec.decode(SettingsBackupCodec.encode(backup)))
    }

    @Test fun privacyOptionsRoundTripAndOlderBackupsLeaveThemUnchanged() {
        val original = fullBackup()
        val backup = original.copy(settings = original.settings.copy(browser =
            original.settings.browser!!.copy(clearOnExit = true, blockThirdPartyCookies = true,
                clearScope = ClearDataRequest(setOf(ClearDataType.COOKIES, ClearDataType.HISTORY), HistoryPeriod.HOUR))))
        assertEquals(backup, SettingsBackupCodec.decode(SettingsBackupCodec.encode(backup)))
        val legacy = JSONObject(encoded).apply {
            getJSONObject("settings").getJSONObject("browser").apply {
                remove("clearOnExit"); remove("blockThirdPartyCookies")
            }
        }
        val browser = SettingsBackupCodec.decode(legacy.toString()).settings.browser!!
        assertNull(browser.clearScope)
        assertNull(browser.clearOnExit)
        assertNull(browser.blockThirdPartyCookies)
    }

    @Test fun invalidCleanupScopeIsRejectedBeforeImport() {
        val document = JSONObject(encoded)
        val scope = ClearDataRequest().toJson()
        document.getJSONObject("settings").getJSONObject("browser").put("clearScope", scope)
        scope.put("types", JSONArray(listOf("COOKIES", "WEBSITE_DATA")))
        org.junit.Assert.assertThrows(SettingsBackupException::class.java) { SettingsBackupCodec.decode(document.toString()) }
        scope.put("types", JSONArray(listOf("UNKNOWN")))
        org.junit.Assert.assertThrows(SettingsBackupException::class.java) { SettingsBackupCodec.decode(document.toString()) }
    }

    @Test fun secureDnsRoundTripsAndOldBackupsLeaveItUnset() {
        val original = fullBackup()
        val backup = original.copy(settings = original.settings.copy(browser = original.settings.browser!!.copy(
            dohEnabled = true, dohProvider = "CUSTOM", dohCustomUrl = "https://resolver.example/dns-query",
            dohCustomBootstrap = "192.0.2.1", dohScope = "INCLUDE", dohDomains = "example.com\nservice.lan")))
        assertEquals(backup, SettingsBackupCodec.decode(SettingsBackupCodec.encode(backup)))
        assertNull(SettingsBackupCodec.decode(encoded).settings.browser!!.dohEnabled)
        assertNull(SettingsBackupCodec.decode(encoded).settings.browser!!.dohScope)
        assertNull(SettingsBackupCodec.decode(encoded).settings.browser!!.dohDomains)
        for (invalid in listOf(backup.settings.browser!!.copy(dohScope = "UNKNOWN"),
            backup.settings.browser!!.copy(dohDomains = "*.example.com"))) {
            org.junit.Assert.assertThrows(SettingsBackupException::class.java) {
                SettingsBackupCodec.decode(SettingsBackupCodec.encode(backup.copy(settings = backup.settings.copy(browser = invalid))))
            }
        }
        org.junit.Assert.assertThrows(SettingsBackupException::class.java) {
            SettingsBackupCodec.decode(SettingsBackupCodec.encode(backup.copy(settings = backup.settings.copy(
                browser = backup.settings.browser!!.copy(dohCustomUrl = "http://resolver.example/dns-query")))))
        }
    }

    @Test fun pullToRefreshBackupKeyIsOptionalAndExplicitFalseIsKept() {
        val original = fullBackup()
        val browser = original.settings.browser!!
        val on = original.copy(settings = original.settings.copy(browser = browser.copy(pullToRefresh = true)))
        assertEquals(true, SettingsBackupCodec.decode(SettingsBackupCodec.encode(on)).settings.browser?.pullToRefresh)
        val off = original.copy(settings = original.settings.copy(browser = browser.copy(pullToRefresh = false)))
        assertEquals(false, SettingsBackupCodec.decode(SettingsBackupCodec.encode(off)).settings.browser?.pullToRefresh)
        val legacy = JSONObject(encoded).apply { getJSONObject("settings").getJSONObject("browser").remove("pullToRefresh") }
        assertNull(SettingsBackupCodec.decode(legacy.toString()).settings.browser?.pullToRefresh)
    }

    @Test fun legacyAutoPipDoesNotEnableBackgroundPlayback() {
        val old = edit { root ->
            root.getJSONObject("settings").getJSONObject("browser").getJSONObject("video")
                .put("automaticPip", true).put("backgroundPlayback", false)
        }
        assertEquals(false, SettingsBackupCodec.decode(old).settings.browser?.video?.backgroundPlayback)
    }

    /** A version-1 file as the old release wrote it; [settingsFirst] swaps the field order. */
    private fun legacySpeedFile(video: String, settingsFirst: Boolean = false): String {
        val settings = """{"browser":{"video":$video}}"""
        return if (settingsFirst) {
            """{"format":"${SettingsBackup.FORMAT_ID}","settings":$settings,"schemaVersion":${SettingsBackup.SCHEMA_VERSION}}"""
        } else {
            """{"format":"${SettingsBackup.FORMAT_ID}","schemaVersion":${SettingsBackup.SCHEMA_VERSION},"settings":$settings}"""
        }
    }

    private fun decodedSpeed(text: String): Float? =
        SettingsBackupCodec.decode(text).settings.browser?.video?.preferredSpeed

    @Test fun aVersionOneFileThatTurnedRememberSpeedOffImportsNormalSpeed() {
        // The old release kept the chosen speed after the switch went off and never applied it, so
        // importing that speed would make every new video play faster or slower than the user saw.
        for (saved in listOf("1.5", "0.8", "2.0")) {
            assertEquals("saved speed $saved", PlaybackSpeed.DEFAULT,
                decodedSpeed(legacySpeedFile("""{"rememberSpeed":false,"preferredSpeed":$saved}""")))
        }
    }

    @Test fun aVersionOneFileKeepsTheSavedSpeedUnlessTheSwitchIsExplicitlyOff() {
        assertEquals(1.5f, decodedSpeed(legacySpeedFile("""{"rememberSpeed":true,"preferredSpeed":1.5}""")))
        // A file that never carried the switch says nothing about it.
        assertEquals(1.5f, decodedSpeed(legacySpeedFile("""{"preferredSpeed":1.5}""")))
        // Only an explicit boolean counts; a mistyped switch is not an off switch.
        assertEquals(1.5f, decodedSpeed(legacySpeedFile("""{"rememberSpeed":"false","preferredSpeed":1.5}""")))
        // No saved speed keeps the missing-field rule: the device keeps its own value.
        assertNull(decodedSpeed(legacySpeedFile("""{"rememberSpeed":false}""")))
    }

    @Test fun theRetiredSwitchStillAppliesWhenSettingsPrecedeTheSchemaVersion() {
        assertEquals(PlaybackSpeed.DEFAULT,
            decodedSpeed(legacySpeedFile("""{"rememberSpeed":false,"preferredSpeed":1.5}""", settingsFirst = true)))
        assertEquals(1.5f,
            decodedSpeed(legacySpeedFile("""{"rememberSpeed":true,"preferredSpeed":1.5}""", settingsFirst = true)))
    }

    @Test fun aStreamedDocumentWhoseVersionComesLastStillMapsTheRetiredSwitch() {
        // EncryptedBackup decodes in one pass, so the version is still unknown while settings stream.
        fun streamed(text: String) = SettingsBackupCodec.decode(android.util.JsonReader(BackupJson.source(text.byteInputStream())))
        assertEquals(PlaybackSpeed.DEFAULT, streamed(
            legacySpeedFile("""{"rememberSpeed":false,"preferredSpeed":1.5}""", settingsFirst = true))
            .settings.browser?.video?.preferredSpeed)
        assertEquals(1.5f, streamed(
            legacySpeedFile("""{"rememberSpeed":true,"preferredSpeed":1.5}""", settingsFirst = true))
            .settings.browser?.video?.preferredSpeed)
    }

    @Test fun currentFormatFilesKeepTheirSavedSpeedAndNeverCarryTheRetiredSwitch() {
        val partial = """{"format":"${SettingsBackup.FORMAT_ID}","schemaVersion":${SettingsBackup.PARTIAL_VERSION},
            "missingGroups":${JSONArray(SettingsBackup.ALL_GROUPS.filter { it != "browser" })},
            "settings":{"browser":{"video":{"rememberSpeed":false,"preferredSpeed":1.5}}}}"""
        assertEquals(1.5f, decodedSpeed(partial))
        // What a legacy import writes back out carries the mapped speed and no retired key.
        val written = JSONObject(SettingsBackupCodec.encode(SettingsBackupCodec.decode(
            legacySpeedFile("""{"rememberSpeed":false,"preferredSpeed":1.5}"""))))
        val video = written.getJSONObject("settings").getJSONObject("browser").getJSONObject("video")
        assertEquals(1.0, video.getDouble("preferredSpeed"), 0.0)
        assertFalse(video.has("rememberSpeed"))
    }

    @Test fun aRetiredSwitchDoesNotRescueAnUnsupportedSpeed() {
        reject(legacySpeedFile("""{"rememberSpeed":false,"preferredSpeed":1.25}"""))
        reject(legacySpeedFile("""{"rememberSpeed":false,"preferredSpeed":99}"""))
    }

    @Test fun downloadTransferLimitsValidateAndOlderBackupsLeaveThemUnset() {
        val old = edit { root -> root.getJSONObject("settings").getJSONObject("downloads").apply {
            remove("maxConcurrentDownloads"); remove("speedLimitKib")
        } }
        assertNull(SettingsBackupCodec.decode(old).settings.downloads?.maxConcurrentDownloads)
        assertNull(SettingsBackupCodec.decode(old).settings.downloads?.speedLimitKib)
        reject(edit { it.getJSONObject("settings").getJSONObject("downloads").put("maxConcurrentDownloads", 0) })
        reject(edit { it.getJSONObject("settings").getJSONObject("downloads").put("speedLimitKib", -1) })
    }

    @Test fun nullGroupsAndFieldsMeanKeepCurrent() {
        val text = JSONObject()
            .put("format", SettingsBackup.FORMAT_ID)
            .put("schemaVersion", 1)
            .put("appVersion", "1.0")
            .put("exportedAt", "2026-09-20T00:00:00Z")
            .put("settings", JSONObject().put("browser", JSONObject().put("theme", "LIGHT")))
            .toString()
        val decoded = SettingsBackupCodec.decode(text)
        assertEquals("LIGHT", decoded.settings.browser?.theme)
        assertNull(decoded.settings.browser?.bottomAddressBar)
        assertNull(decoded.settings.browser?.video)
        assertNull(decoded.settings.home)
        assertNull(decoded.settings.search)
        assertNull(decoded.settings.downloads)
        assertNull(decoded.settings.filtering)
        assertNull(decoded.settings.sites)
    }

    @Test fun nullOptionalEnumFieldsMeanKeepCurrent() {
        val text = edit { root ->
            val settings = root.getJSONObject("settings")
            settings.getJSONObject("browser").put("theme", JSONObject.NULL)
            settings.getJSONObject("home").put("mode", JSONObject.NULL)
            settings.getJSONObject("downloads").put("directoryModeHint", JSONObject.NULL)
        }
        val decoded = SettingsBackupCodec.decode(text)
        assertNull(decoded.settings.browser?.theme)
        assertNull(decoded.settings.home?.mode)
        assertNull(decoded.settings.downloads?.directoryModeHint)
    }

    @Test fun playbackRatesMustBeOfferedValues() {
        reject(edit { it.getJSONObject("settings").getJSONObject("browser")
            .getJSONObject("video").put("preferredSpeed", 1.25) })
        reject(edit { it.getJSONObject("settings").getJSONObject("browser")
            .getJSONObject("video").put("boostRate", 2.5) })
    }

    @Test fun libraryUrlsAreTrimmedBeforeValidationAndStorage() {
        val text = edit { root ->
            root.getJSONObject("settings").getJSONObject("bookmarks").getJSONArray("entries")
                .getJSONObject(0).put("url", "  https://example.com/trimmed  ")
        }
        val decoded = SettingsBackupCodec.decode(text)
        assertEquals("https://example.com/trimmed",
            decoded.settings.bookmarks?.entries?.first()?.url)
    }

    @Test fun explicitDefaultsAreValuesNotMissingFields() {
        // false, 1 and empty lists are deliberate choices and must survive decoding.
        val text = JSONObject()
            .put("format", SettingsBackup.FORMAT_ID)
            .put("schemaVersion", 1)
            .put("appVersion", "1.0")
            .put("exportedAt", "2026-09-20T00:00:00Z")
            .put("settings", JSONObject()
                .put("browser", JSONObject().put("swipeTabs", false))
                .put("downloads", JSONObject().put("threadCount", 1).put("unmeteredOnly", false))
                .put("search", JSONObject().put("customEngines", JSONArray()))
                .put("filtering", JSONObject()
                    .put("builtIns", JSONArray())
                    .put("customSubscriptions", JSONArray()))
                .put("sites", JSONArray()))
            .toString()
        val decoded = SettingsBackupCodec.decode(text)
        assertEquals(false, decoded.settings.browser?.swipeTabs)
        assertEquals(1, decoded.settings.downloads?.threadCount)
        assertEquals(false, decoded.settings.downloads?.unmeteredOnly)
        assertEquals(emptyList<BackupCustomEngine>(), decoded.settings.search?.customEngines)
        assertEquals(emptyList<BackupBuiltInSubscription>(), decoded.settings.filtering?.builtIns)
        assertEquals(emptyList<BackupCustomSubscription>(), decoded.settings.filtering?.customSubscriptions)
        assertEquals(emptyList<BackupSite>(), decoded.settings.sites)
    }

    @Test fun unknownFieldsAreIgnored() {
        val root = JSONObject(encoded)
        root.put("futureField", "value")
        root.getJSONObject("settings").getJSONObject("browser").put("futureToggle", true)
        root.getJSONObject("settings").getJSONObject("browser")
            .getJSONObject("video").put("futureRate", 3.0)
        val decoded = SettingsBackupCodec.decode(root.toString())
        assertEquals(fullBackup(), decoded)
    }

    @Test fun rejectsNonJsonAndWrongEnvelope() {
        org.junit.Assert.assertThrows(android.util.MalformedJsonException::class.java) {
            SettingsBackupCodec.decode("not json at all")
        }
        reject(JSONObject().put("format", "other-app").put("schemaVersion", 1).toString())
        reject(JSONObject()
            .put("format", SettingsBackup.FORMAT_ID)
            .put("schemaVersion", 2)
            .put("settings", JSONObject())
            .toString())
        reject(JSONObject()
            .put("format", SettingsBackup.FORMAT_ID)
            .put("schemaVersion", 1)
            .toString())
    }

    @Test fun rejectsWrongTypesInsideGroups() {
        reject(edit { it.getJSONObject("settings").getJSONObject("browser").put("incognitoEnabled", "yes") })
        reject(edit { it.getJSONObject("settings").getJSONObject("browser").put("theme", false) })
        reject(edit { it.getJSONObject("settings").getJSONObject("downloads").put("threadCount", "eight") })
        reject(edit { it.getJSONObject("settings").getJSONObject("downloads").put("threadCount", 1.5) })
        reject(edit { it.getJSONObject("settings").getJSONArray("sites").put(0, "https://example.com") })
    }

    @Test fun rejectsInvalidEnumValues() {
        reject(edit { it.getJSONObject("settings").getJSONObject("browser").put("theme", "BLUE") })
        reject(edit { it.getJSONObject("settings").getJSONObject("home").put("mode", "WIDGET") })
        reject(edit { it.getJSONObject("settings").getJSONObject("downloads").put("directoryModeHint", "SD_CARD") })
    }

    @Test fun rejectsOutOfRangeValues() {
        reject(edit { it.getJSONObject("settings").getJSONObject("home").put("fixedUrl", "ftp://example.com/") })
        reject(edit { it.getJSONObject("settings").getJSONObject("downloads").put("threadCount", MAX_DOWNLOAD_THREADS + 1) })
        reject(edit {
            it.getJSONObject("settings").getJSONObject("browser").getJSONObject("video").put("boostRate", 99.0)
        })
        reject(edit {
            it.getJSONObject("settings").getJSONArray("sites").getJSONObject(0)
                .getJSONObject("preferences").put("textZoom", 300)
        })
        reject(edit {
            it.getJSONObject("settings").getJSONArray("sites").getJSONObject(0)
                .getJSONObject("preferences").put("desktopWidth", 800)
        })
    }

    @Test fun rejectsInvalidSearchEngines() {
        reject(edit {
            it.getJSONObject("settings").getJSONObject("search")
                .getJSONArray("customEngines").getJSONObject(0).put("id", "Not Valid!")
        })
        reject(edit {
            it.getJSONObject("settings").getJSONObject("search")
                .getJSONArray("customEngines").getJSONObject(0).put("name", "")
        })
        reject(edit {
            it.getJSONObject("settings").getJSONObject("search")
                .getJSONArray("customEngines").getJSONObject(0)
                .put("suggestUrlTemplate", "javascript:alert(1)")
        })
        val dupId = JSONObject(encoded)
        val search = dupId.getJSONObject("settings").getJSONObject("search")
        val engines = search.getJSONArray("customEngines")
        engines.put(engines.getJSONObject(0)) // exact duplicate id and name
        reject(dupId.toString())
    }

    @Test fun rejectsInvalidFilterSubscriptions() {
        reject(edit {
            it.getJSONObject("settings").getJSONObject("filtering")
                .getJSONArray("customSubscriptions").getJSONObject(0).put("url", "ftp://filters.example.com/list")
        })
        val dupUrl = JSONObject(encoded)
        val filtering = dupUrl.getJSONObject("settings").getJSONObject("filtering")
        val subs = filtering.getJSONArray("customSubscriptions")
        subs.put(subs.getJSONObject(0))
        reject(dupUrl.toString())
    }

    @Test fun rejectsHandWrittenRulesTheEngineWouldDrop() {
        // A rule the engine cannot read is not a harmless line in a file: it would be imported as
        // though it had been applied, and then silently block nothing.
        reject(edit { root ->
            val rules = JSONArray()
            rules.put("example.com##+js(alert)")
            root.getJSONObject("settings").getJSONObject("filtering").put("userRules", rules)
        })
        reject(edit { root ->
            val rules = JSONArray()
            rules.put(JSONObject().put("rule", "||ads.example.com^"))
            root.getJSONObject("settings").getJSONObject("filtering").put("userRules", rules)
        })
        reject(edit { root ->
            val rules = JSONArray()
            repeat(com.purebrowser.filter.FilterSubscriptions.MAX_USER_RULES + 1) { rules.put("##.ad-$it") }
            root.getJSONObject("settings").getJSONObject("filtering").put("userRules", rules)
        })
        // A rule whose selector would hide the whole page is the user's own choice rather than a
        // line this build cannot read: it decodes, and the predicate FilterSubscriptions.engineRules
        // filters with hands it to the engine like any other rule.
        val pageHiding = edit { root ->
            val rules = JSONArray()
            rules.put("example.com##body")
            root.getJSONObject("settings").getJSONObject("filtering").put("userRules", rules)
        }
        assertEquals(listOf("example.com##body"),
            SettingsBackupCodec.decode(pageHiding).settings.filtering?.userRules)
        assertTrue("an imported rule that hides the document must reach the engine",
            com.purebrowser.filter.BlockRules.isValidUserRule("example.com##body"))
        // Absent and empty are different: one keeps what is here, the other clears it.
        assertNull(SettingsBackupCodec.decode(edit { root ->
            root.getJSONObject("settings").getJSONObject("filtering").remove("userRules")
        }).settings.filtering?.userRules)
        assertEquals(emptyList<String>(), SettingsBackupCodec.decode(edit { root ->
            root.getJSONObject("settings").getJSONObject("filtering").put("userRules", JSONArray())
        }).settings.filtering?.userRules)
    }

    @Test fun rejectsInvalidSites() {
        reject(edit {
            it.getJSONObject("settings").getJSONArray("sites").getJSONObject(0).put("origin", "https://EXAMPLE.com")
        })
        reject(edit {
            it.getJSONObject("settings").getJSONArray("sites").getJSONObject(0).put("origin", "not a url")
        })
        val dupOrigin = JSONObject(encoded)
        val sites = dupOrigin.getJSONObject("settings").getJSONArray("sites")
        sites.put(sites.getJSONObject(0))
        reject(dupOrigin.toString())
    }

    @Test fun rejectsOverLimitLists() {
        val tooManyEngines = JSONObject(encoded)
        val engines = tooManyEngines.getJSONObject("settings").getJSONObject("search").getJSONArray("customEngines")
        while (engines.length() <= 12) engines.put(engines.getJSONObject(0))
        reject(tooManyEngines.toString())

        val tooManySites = JSONObject(encoded)
        val sites = tooManySites.getJSONObject("settings").getJSONArray("sites")
        while (sites.length() <= SiteSettingsRepository.MAX_SITES) {
            sites.put(JSONObject(sites.getJSONObject(0).toString()).put("origin", "https://site${sites.length()}.example.com"))
        }
        reject(tooManySites.toString())
    }

    @Test fun rejectsWrongGroupTypesInsteadOfSkippingThem() {
        // A group that is not an object — or sites that is not an array — is a type
        // error, not an absent group: silently skipping it would report the import as
        // applied while the user's file asked for changes.
        reject(edit { it.getJSONObject("settings").put("browser", "LIGHT") })
        reject(edit { it.getJSONObject("settings").put("home", 3) })
        reject(edit { it.getJSONObject("settings").put("filtering", JSONArray()) })
        reject(edit { it.getJSONObject("settings").put("sites", JSONObject()) })
        reject(edit { it.put("settings", JSONArray()) })
        reject(JSONObject()
            .put("format", SettingsBackup.FORMAT_ID)
            .put("appVersion", "1.0")
            .put("exportedAt", "2026-09-20T00:00:00Z")
            .put("settings", JSONObject())
            .toString())
    }

    @Test fun enhancedPlaybackTriStateRoundTripsThroughJson() {
        val base = fullBackup()
        val backup = base.copy(settings = base.settings.copy(
            sites = listOf(
                BackupSite("https://null.example.com", BackupSitePreferences(
                    desktop = true, enhancedPlayback = BackupOptional.Present(null),
                )),
                BackupSite("https://unset.example.com", BackupSitePreferences()),
                BackupSite("https://off.example.com", BackupSitePreferences(
                    enhancedPlayback = BackupOptional.Present(false),
                )),
            ),
        ))
        val decoded = SettingsBackupCodec.decode(SettingsBackupCodec.encode(backup))
        val sites = decoded.settings.sites!!
        assertEquals(BackupOptional.Present(null), sites[0].preferences.enhancedPlayback)
        assertEquals(BackupOptional.Absent, sites[1].preferences.enhancedPlayback)
        assertEquals(BackupOptional.Present(false), sites[2].preferences.enhancedPlayback)
    }

    @Test fun videoShapeTriStateRoundTripsThroughJson() {
        val base = fullBackup()
        val backup = base.copy(settings = base.settings.copy(
            sites = listOf(
                BackupSite("https://null.example.com", BackupSitePreferences(
                    videoMirror = BackupOptional.Present(null), videoFit = BackupOptional.Present(null),
                )),
                BackupSite("https://unset.example.com", BackupSitePreferences()),
                BackupSite("https://set.example.com", BackupSitePreferences(
                    videoMirror = BackupOptional.Present(true), videoFit = BackupOptional.Present("FILL"),
                )),
            ),
        ))
        val decoded = SettingsBackupCodec.decode(SettingsBackupCodec.encode(backup))
        val sites = decoded.settings.sites!!
        assertEquals(BackupOptional.Present(null), sites[0].preferences.videoMirror)
        assertEquals(BackupOptional.Present(null), sites[0].preferences.videoFit)
        assertEquals(BackupOptional.Absent, sites[1].preferences.videoFit)
        assertEquals(BackupOptional.Present(true), sites[2].preferences.videoMirror)
        assertEquals(BackupOptional.Present("FILL"), sites[2].preferences.videoFit)
    }

    @Test fun rejectsAPictureShapeThisBuildDoesNotOffer() {
        // A file may name a preset this build cannot honour. Accepting it would either crop the
        // picture wrongly or drop the choice silently, so the file is refused instead.
        reject(edit {
            it.getJSONObject("settings").getJSONArray("sites").getJSONObject(0)
                .getJSONObject("preferences").put("videoFit", "RATIO_9_16")
        })
        reject(edit {
            it.getJSONObject("settings").getJSONArray("sites").getJSONObject(0)
                .getJSONObject("preferences").put("videoMirror", "yes")
        })
    }

    private fun reject(text: String) {
        try {
            SettingsBackupCodec.decode(text)
            throw AssertionError("decode must reject this file")
        } catch (_: SettingsBackupException) {
        }
    }

    @Test fun rejectsOversizedAndWronglyTypedPreviewMetadata() {
        listOf("appVersion" to SettingsBackupCodec.MAX_APP_VERSION_CHARS,
            "exportedAt" to SettingsBackupCodec.MAX_EXPORTED_AT_CHARS).forEach { (key, limit) ->
            reject(edit { it.put(key, "x".repeat(limit + 1)) })
            reject(edit { it.put(key, 123) })
            reject(edit { it.put(key, JSONObject()) })
        }
        val crafted = edit { it.put("appVersion", "v".repeat(1_500_000)) }
        reject(crafted)
    }

    @Test fun acceptsMetadataBoundariesAndMissingOptionalMetadata() {
        val boundary = SettingsBackupCodec.decode(edit {
            it.put("appVersion", "v".repeat(SettingsBackupCodec.MAX_APP_VERSION_CHARS))
            it.put("exportedAt", "t".repeat(SettingsBackupCodec.MAX_EXPORTED_AT_CHARS))
        })
        assertEquals(SettingsBackupCodec.MAX_APP_VERSION_CHARS, boundary.appVersion.length)
        assertEquals(SettingsBackupCodec.MAX_EXPORTED_AT_CHARS, boundary.exportedAt.length)
        val absent = SettingsBackupCodec.decode(edit { it.remove("appVersion"); it.put("exportedAt", JSONObject.NULL) })
        assertEquals("", absent.appVersion)
        assertEquals("", absent.exportedAt)
    }

    @Test fun boundsBuiltinIdsAndCountWhileKeepingUnknownIdsCompatible() {
        fun withIds(ids: List<String>) = edit { root ->
            val array = JSONArray()
            ids.forEach { array.put(JSONObject().put("id", it).put("enabled", true)) }
            root.getJSONObject("settings").getJSONObject("filtering").put("builtIns", array)
        }
        reject(withIds(listOf("x".repeat(SettingsBackupCodec.MAX_BUILT_IN_ID_CHARS + 1))))
        reject(withIds(listOf(" ")))
        reject(withIds(List(SettingsBackupCodec.MAX_BUILT_IN_ENTRIES + 1) { "future_$it" }))
        val allowed = List(SettingsBackupCodec.MAX_BUILT_IN_ENTRIES) { "$it".padEnd(SettingsBackupCodec.MAX_BUILT_IN_ID_CHARS, 'x') }
        assertEquals(allowed, SettingsBackupCodec.decode(withIds(allowed)).settings.filtering!!.builtIns!!.map { it.id })
    }

    /** Re-encodes the full sample with one edit applied, so rejections target a real field. */
    private fun edit(block: (JSONObject) -> Unit): String {
        val root = JSONObject(encoded)
        block(root)
        return root.toString()
    }

    private fun fullBackup() = SettingsBackup(
        format = SettingsBackup.FORMAT_ID,
        schemaVersion = SettingsBackup.SCHEMA_VERSION,
        appVersion = "1.2.3",
        exportedAt = "2026-09-20T00:00:00Z",
        settings = BackupSettings(
            browser = BackupBrowser(
                theme = "DARK",
                bottomAddressBar = true,
                fixedTopBar = true,
                swipeTabs = false,
                autoCheckUpdates = true,
                incognitoEnabled = true,
                searchSuggestionsEnabled = false,
                privateSearchSuggestionsEnabled = true,
                browserFullscreenEnabled = true,
                video = BackupVideo(
                    backgroundPlayback = false,
                    enhancedControls = true,
                    verticalGestures = true,
                    horizontalSeek = false,
                    holdToBoost = true,
                    boostRate = 2f,
                    preferredSpeed = 1.5f,
                ),
            ),
            home = BackupHome(
                mode = "FIXED_URL",
                fixedUrl = "https://home.example.com/",
                restoreLastSession = true,
            ),
            search = BackupSearch(
                currentEngineId = "custom_1690000000000_1234",
                customEngines = listOf(
                    BackupCustomEngine(
                        id = "custom_1690000000000_1234",
                        name = "Mine",
                        template = "https://search.example.com/?q={query}",
                        suggestUrlTemplate = "https://suggest.example.com/complete?q={query}",
                    ),
                ),
            ),
            downloads = BackupDownloads(
                threadCount = 3,
                unmeteredOnly = true,
                directoryModeHint = DownloadDestinationMode.CUSTOM_DIRECTORY.name,
                maxConcurrentDownloads = 2,
                speedLimitKib = 512,
            ),
            filtering = BackupFiltering(
                enabled = false,
                autoUpdate = true,
                builtIns = listOf(BackupBuiltInSubscription("easylist", true)),
                customSubscriptions = listOf(
                    BackupCustomSubscription("Fixture", "https://filters.example.com/list.txt", false),
                ),
                userRules = listOf("example.com##.promo", "||ads.example.com^"),
            ),
            sites = listOf(
                BackupSite(
                    origin = "https://example.com",
                    preferences = BackupSitePreferences(
                        filtering = false,
                        javaScript = false,
                        images = true,
                        thirdPartyCookies = false,
                        desktop = true,
                        textZoom = 130,
                        webDarkening = false,
                        desktopWidth = 1280,
                        enhancedPlayback = BackupOptional.Present(false),
                        videoMirror = BackupOptional.Present(true),
                        videoFit = BackupOptional.Present("RATIO_16_9"),
                    ),
                ),
            ),
            bookmarks = BackupBookmarks(
                // An empty folder is part of the library and must survive the round trip.
                folders = listOf(listOf("Empty"), listOf("Reading"), listOf("Reading", "Later")),
                entries = listOf(
                    BackupBookmark("Docs", "https://docs.example.com/"),
                    BackupBookmark("Article", "https://article.example.com/", listOf("Reading", "Later")),
                ),
            ),
            history = listOf(
                BackupHistoryEntry("Visited", "https://visited.example.com/", 1_700_000_000_000, 4),
                BackupHistoryEntry("Bare", "https://bare.example.com/", 1_700_000_000_001, 1),
            ),
        ),
    )

    @Test fun rejectsInvalidLibraryRows() {
        // Addresses land in stores that only accept HTTP(S).
        reject(edit {
            bookmarksOf(it).getJSONArray("entries")
                .put(JSONObject().put("title", "Bad").put("url", "javascript:alert(1)"))
        })
        reject(edit {
            historyOf(it).put(JSONObject().put("url", "file:///etc/hosts").put("visitTime", 1_700_000_000_000))
        })
        // A folder path deeper than the bookmark store allows would fail mid-write.
        val deep = JSONObject(encoded)
        val deepPath = JSONArray()
        for (depth in 1..SettingsBackupCodec.MAX_FOLDER_PATH_DEPTH + 1) deepPath.put("f$depth")
        bookmarksOf(deep).getJSONArray("entries").getJSONObject(0).put("folderPath", deepPath)
        reject(deep.toString())
        // A blank or oversized folder name is rejected too.
        val blank = JSONObject(encoded)
        val blankPath = JSONArray()
        blankPath.put("   ")
        bookmarksOf(blank).getJSONArray("entries").getJSONObject(0).put("folderPath", blankPath)
        reject(blank.toString())
        // Visit times and counters must be plausible.
        reject(edit {
            historyOf(it).put(JSONObject().put("url", "https://zero.example.com/").put("visitTime", 0))
        })
        reject(edit {
            historyOf(it).put(
                JSONObject().put("url", "https://future.example.com/")
                    .put("visitTime", SettingsBackupCodec.MAX_VISIT_TIME_MILLIS + 1),
            )
        })
        reject(edit {
            historyOf(it).put(
                JSONObject().put("url", "https://counted.example.com/")
                    .put("visitTime", 1_700_000_000_000).put("visitCount", 0),
            )
        })
        // Wrong group shape stays a hard error, exactly like the settings groups.
        reject(edit { it.getJSONObject("settings").put("bookmarks", JSONArray()) })
        reject(edit { it.getJSONObject("settings").put("history", JSONObject()) })
    }

    private fun bookmarksOf(root: JSONObject) = root.getJSONObject("settings").getJSONObject("bookmarks")

    private fun historyOf(root: JSONObject) = root.getJSONObject("settings").getJSONArray("history")
    @Test fun repeatedTopLevelKnownFieldsAreRejectedRegardlessOfOrderOrValue() {
        val base = """{"format":"pure-browser-settings","schemaVersion":1,"appVersion":"1.0","exportedAt":"t","settings":{"browser":{"theme":"DARK"}}}"""
        val withSettings = """{"browser":{"theme":"DARK"}}"""
        val duplicates = listOf(
            // Same and different values, before and after the rest of the document.
            """{"format":"pure-browser-settings","schemaVersion":1,"schemaVersion":1,"settings":{}}""",
            """{"format":"pure-browser-settings","schemaVersion":1,"settings":{},"schemaVersion":1}""",
            """{"format":"pure-browser-settings","schemaVersion":1,"schemaVersion":2,"settings":{}}""",
            """{"format":"pure-browser-settings","format":"pure-browser-settings","schemaVersion":1,"settings":{}}""",
            base.replace(withSettings, """"settings":$withSettings,"settings":$withSettings"""),
            base.replace(withSettings, """"settings":$withSettings,"settings":{"browser":{"theme":"LIGHT"}}"""),
            base.replace(""""appVersion":"1.0"""", """"appVersion":"1.0","appVersion":"1.0""""),
            base.replace(""""appVersion":"1.0"""", """"appVersion":"1.0","appVersion":"2.0""""),
            base.replace(""""exportedAt":"t"""", """"exportedAt":"t","exportedAt":"u""""),
        )
        duplicates.forEachIndexed { index, text ->
            org.junit.Assert.assertThrows("duplicate $index: $text", SettingsBackupException::class.java) {
                SettingsBackupCodec.decode(text)
            }
        }
        // Unknown extension fields still repeat and are ignored as before.
        val unknownRepeated = """{"format":"pure-browser-settings","schemaVersion":1,"futureField":"a","futureField":"b","settings":${withSettings}}"""
        assertEquals("DARK", SettingsBackupCodec.decode(unknownRepeated).settings.browser?.theme)
    }

    @Test fun decodeRejectsASecondPassSchemaThatDiffersFromThePrecheck() {
        val text = encoded
        val error = org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            SettingsBackupCodec.decode(android.util.JsonReader(BackupJson.source(text.byteInputStream())), knownSchema = 4)
        }
        assertTrue(error.message!!.contains("changed while it was read"))
    }

    @Test fun plaintextTwoPassDecodeRejectsAnEqualLengthContentChange() {
        val first = encoded
        val second = first.replace("\"appVersion\":\"1.2.3\"", "\"appVersion\":\"9.9.9\"")
        assertEquals(first.length, second.length)
        assertTrue(first != second)
        var opens = 0
        val error = org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            SettingsBackupCodec.decode { (if (++opens == 1) first else second).byteInputStream() }
        }
        assertTrue(error.message!!.contains("changed while it was read"))
    }

}
