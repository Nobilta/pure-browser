package com.purebrowser.filter

import android.app.Application
import android.content.Context
import com.purebrowser.core.TextDownloader
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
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
class FilterSubscriptionsTest {
    @Test fun utf8BudgetMatchesEncodingIncludingUnpairedSurrogates() {
        val samples = listOf("", "abc", "中文", "é", "😀", "\uD800", "\uDC00", "a\uD800b", "😀\uD800中文")
        for (value in samples) {
            assertEquals(value.toByteArray(Charsets.UTF_8).size.toLong(), FilterController.utf8Bytes(value))
        }
        val rules = samples.filter { it.isNotEmpty() }
        assertEquals(rules.joinToString("\n").toByteArray().size.toLong(),
            rules.sumOf { FilterController.utf8Bytes(it) } + rules.size - 1)
    }

    @Test fun unreadableManifestAndSnapshotsSurviveRestartAndScheduledUpdates() = runBlocking {
        val prefs = context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE)
        val directory = File(context.filesDir, "filter_subscriptions").apply { mkdirs() }
        val rules = "||fixture.example^"
        val snapshot = File(directory, "custom-list-" + TextDownloader.sha256(rules) + ".txt")
        snapshot.writeText(rules)
        prefs.edit().putString("subscriptions_manifest", "{unreadable").commit()

        repeat(2) {
            val lists = FilterSubscriptions(context, builtIns = FilterSubscriptions.BUILT_INS.take(1)) { _, _, _ ->
                throw AssertionError("Unexpected subscription update")
            }
            lists.initialize()
            assertTrue(lists.loadFailed)
            assertFalse(lists.update())
            assertFalse(lists.importConfiguration(mapOf("easylist" to false), null).ok)
            assertEquals("{unreadable", prefs.getString("subscriptions_manifest", null))
            assertEquals(rules, snapshot.readText())
        }
        val recovered = controller()
        assertTrue(recovered.importConfiguration(emptyMap(), emptyList()).ok)
        assertFalse(recovered.loadFailed)
        assertFalse(snapshot.exists())
    }

    @Test fun failedPayloadImportRemovesItsNewFilesAndKeepsExistingSnapshots() = runBlocking {
        val prefs = context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE)
        val directory = File(context.filesDir, "filter_subscriptions")
        val url = "https://filters.test/first"
        val otherUrl = "https://filters.test/second"
        val initial = "||old.example^"
        val existing = listOf(Triple("First", url, true))
        val incoming = existing + Triple("Second", otherUrl, true)
        val payloads = mapOf(url to "||new.example^", otherUrl to "<html>Unavailable</html>")
        val lists = controller()
        assertTrue(lists.importConfiguration(emptyMap(), existing, payloads = mapOf(url to initial)).ok)
        val snapshot = directory.listFiles().orEmpty().single()

        assertFalse(lists.importConfiguration(emptyMap(), incoming, payloads = payloads).ok)
        assertEquals(listOf(snapshot), directory.listFiles().orEmpty().toList())
        assertEquals(initial, snapshot.readText())
        assertEquals(listOf(url), lists.subscriptions.value.map { it.url })

        prefs.edit().putString("subscriptions_manifest", "{unreadable").commit()
        val reopened = controller()
        assertFalse(reopened.importConfiguration(emptyMap(), incoming, payloads = payloads).ok)
        assertTrue(reopened.loadFailed)
        assertEquals("{unreadable", prefs.getString("subscriptions_manifest", null))
        assertEquals(listOf(snapshot), directory.listFiles().orEmpty().toList())
        assertEquals(initial, snapshot.readText())
    }

    @Test fun importedEnabledListsFetchFirstRulesAndFailedDownloadsRemainRetryable() = runBlocking {
        val fetched = mutableListOf<String>()
        var failDownload = true
        val filter = FilterController(context)
        try {
            val lists = FilterSubscriptions(context, filter, builtIns = emptyList()) { url, _, _ ->
                fetched += url
                if (failDownload) throw IOException("offline")
                TextDownloader.Response("! imported\nfixture.test###imported-rule\n")
            }
            val outcome = lists.importConfiguration(emptyMap(), listOf(
                Triple("Enabled", "https://example.test/enabled", true),
                Triple("Disabled", "https://example.test/disabled", false),
            ))
            assertEquals(1, outcome.pendingUpdates)
            assertFalse(lists.updateMissing())
            assertNull(lists.subscriptions.value.first().file)
            assertNotNull(lists.subscriptions.value.first().error)
            failDownload = false
            assertTrue(lists.updateMissing())
            assertTrue(filter.cosmeticCss("https://fixture.test/page").contains("#imported-rule"))
            assertTrue(lists.updateMissing())
            assertEquals(listOf("https://example.test/enabled", "https://example.test/enabled"), fetched)
            assertNull(lists.subscriptions.value.single { !it.enabled }.file)
        } finally { filter.close() }
    }
    @Test fun completedSubscriptionChangesAreAlreadyActiveInTheEngine() = runBlocking {
        val filter = FilterController(context)
        try {
            val subscriptions = FilterSubscriptions(context, filter, builtIns = emptyList()) { _, _, _ ->
                TextDownloader.Response("! fixture\n||ads.example.com^\nfixture.test###fixture-ad\n")
            }
            subscriptions.initialize()
            assertTrue(filter.isReady)
            assertTrue(subscriptions.add("Fixture", "https://fixture.test/rules"))
            assertFalse(subscriptions.busy.value)
            assertTrue(filter.cosmeticCss("https://fixture.test/page").contains("#fixture-ad"))
            assertTrue(subscriptions.setEnabled(subscriptions.subscriptions.value.single().id, false))
            assertEquals("", filter.cosmeticCss("https://fixture.test/page"))
        } finally {
            filter.close()
        }
    }

    @Test fun aSnapshotWithAnInvalidLegacyIdIsRemovedOnce() = runBlocking {
        val source = FilterSubscriptions.BUILT_INS.first()
        val text = "! legacy\n||stale.example^\n"
        val staleId = "custom-stale"
        val staleName = staleId + "-" + TextDownloader.sha256(text) + ".txt"
        val directory = File(context.filesDir, "filter_subscriptions").apply { mkdirs() }
        File(directory, staleName).writeText(text)
        val manifest = JSONArray().put(
            JSONObject().put("id", staleId).put("name", "Legacy").put("url", source.url)
                .put("enabled", true).put("file", staleName),
        )
        context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE).edit()
            .putString("subscriptions_manifest", manifest.toString()).commit()

        val lists = FilterSubscriptions(context)
        lists.initialize()

        // Invalid legacy ids cannot own snapshots. Drop this reference and keep the
        // preset pending a download; a valid custom id is rekeyed without losing its rules.
        val builtIn = lists.subscriptions.value.single { it.id == source.id }
        assertNull(builtIn.file)
        assertFalse(File(directory, staleName).exists())
        val stored = JSONArray(
            context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE)
                .getString("subscriptions_manifest", "[]"),
        )
        val ids = (0 until stored.length()).map { stored.getJSONObject(it).getString("id") }
        assertTrue(source.id in ids)
        assertFalse(staleId in ids)
    }

    @Test fun theFirstLaunchHasNoRulesAndDoesNotDownload() = runBlocking {
        context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE).edit().clear().commit()
        val filter = FilterController(context)
        try {
            val lists = FilterSubscriptions(context, filter) { _, _, _ -> error("Filtering is off") }
            lists.initialize()
            assertFalse(filter.enabled.value)
            assertTrue(filter.isReady)
            assertTrue(lists.updateMissing())
            assertTrue(lists.subscriptions.value.all { it.file == null && it.ruleCount == 0 })
            assertFalse(context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE).contains("rule_counts"))
        } finally { filter.close() }
    }

    @Test fun savedRulesAreBuiltOnFirstEnableWithoutAnotherDownload() = runBlocking {
        val first = FilterSubscriptions(context, builtIns = emptyList()) { _, _, _ ->
            TextDownloader.Response("fixture.test###offline")
        }
        assertTrue(first.add("Offline", "https://example.org/offline"))
        val filter = FilterController(context, 0).also { it.setEnabled(false) }
        try {
            val lists = FilterSubscriptions(context, filter, builtIns = emptyList()) { _, _, _ ->
                error("Valid local copy must be reused")
            }
            assertTrue(filter.isReady)
            lists.initialize()
            filter.setEnabled(true)
            assertFalse(filter.isReady)
            assertTrue(lists.updateMissing())
            assertTrue(filter.isReady)
            assertTrue(filter.cosmeticCss("https://fixture.test/").contains("#offline"))
        } finally { filter.close() }
    }

    @Test fun disabledDownloadedCountsSurviveRestart() = runBlocking {
        val source = FilterSubscriptions.BUILT_INS.first().copy(enabledByDefault = false)
        val first = FilterSubscriptions(context, builtIns = listOf(source)) { _, _, _ ->
            TextDownloader.Response("||fixture.example^")
        }
        assertTrue(first.update(source.id))
        val before = first.subscriptions.value.single()
        assertEquals(1, before.ruleCount)
        assertFalse(before.enabled)
        val restored = FilterSubscriptions(context, builtIns = listOf(source)) { _, _, _ -> error("Already saved") }
        restored.initialize()
        assertEquals(before, restored.subscriptions.value.single())
    }

    @Test fun updatePathKeepsTheCountItValidated() = runBlocking {
        val lists = controller()
        assertTrue(lists.add("Fixture", "https://fixture.test/rules"))

        val stored = JSONObject(
            context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE)
                .getString("rule_counts", null),
        )
        // The staged snapshot's count is in the cache, so the next cold start reads it from here
        // instead of parsing the file a second time to count it.
        assertTrue(stored.keys().asSequence().any { it.startsWith("snapshot:") })
    }

    @Test fun aCorruptCountCacheIsIgnoredInsteadOfBreakingStartup() = runBlocking {
        val original = controller()
        assertTrue(original.add("Fixture", "https://fixture.test/rules"))
        context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE).edit()
            .putString("rule_counts", "not json").commit()

        val restored = controller().also { it.initialize() }.subscriptions.value.single()

        assertNull(restored.error)
        assertEquals(1, restored.ruleCount)
        assertEquals(original.subscriptions.value.single().file, restored.file)
    }

    private lateinit var context: Context
    private var response = TextDownloader.Response("! test\n||ads.example.com^\n", "\"version1\"", "yesterday")
    private var failure = false
    private val requests = mutableListOf<Pair<String?, String?>>()
    private fun controller() = FilterSubscriptions(context, builtIns = emptyList()) { _, etag, modified ->
        requests += etag to modified
        if (failure) throw IOException("offline")
        response
    }

    private fun withFixtureDownloads(filter: FilterController? = null) = FilterSubscriptions(context, filter) { url, _, _ ->
        val id = FilterSubscriptions.BUILT_INS.single { (it.url == url || it.mirrorUrl == url) }.id
        TextDownloader.Response(File("../validation/fixtures/filter-lists/$id.txt").readText())
    }

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "filter_subscriptions").deleteRecursively()
        File(context.cacheDir, "filter_lists").deleteRecursively()
        context.getSharedPreferences("custom_filters", Context.MODE_PRIVATE).edit().clear().commit()
        // Download/engine cases explicitly opt in; fresh-install cases clear this choice.
        context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE).edit().clear().putBoolean("enabled", true).commit()
        requests.clear()
        failure = false
    }

    @Test fun presetSelectionsStartWithoutRulePayloads() = runBlocking {
        val controller = FilterSubscriptions(context)
        controller.initialize()
        val lists = controller.subscriptions.value
        assertEquals(listOf("easylist", "easyprivacy", "easylist-china", "cjx-annoyance", "adguard-mobile-ads"),
            lists.filter { it.enabled }.map { it.id })
        assertEquals(listOf("adguard-mobile-app-banners", "easylist-cookie"), lists.filterNot { it.enabled }.map { it.id })
        assertTrue(lists.all { it.builtIn && it.error == null })
        assertTrue(lists.all { it.ruleCount == 0 && it.file == null })
    }

    @Test fun bundledSwitchesSurviveRestartAndOlderBackupImports() = runBlocking {
        val controller = withFixtureDownloads()
        controller.initialize()
        assertTrue(controller.setEnabled("cjx-annoyance", false))
        assertTrue(controller.setEnabled("easylist-cookie", true))
        val reopened = FilterSubscriptions(context).also { it.initialize() }
        assertTrue(reopened.importConfiguration(mapOf("easylist" to false), null).ok)
        val lists = reopened.subscriptions.value.associateBy { it.id }
        assertFalse(lists.getValue("easylist").enabled)
        assertFalse(lists.getValue("cjx-annoyance").enabled)
        assertTrue(lists.getValue("easylist-cookie").enabled)
        assertFalse(lists.getValue("adguard-mobile-app-banners").enabled)
    }

    @Test fun aMissingNewDefaultUsesItsDefaultWithoutChangingExistingChoices() = runBlocking {
        val prefs = context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE)
        val prior = JSONArray()
            .put(JSONObject().put("id", "easylist").put("enabled", false))
            .put(JSONObject().put("id", "cjx-annoyance").put("enabled", false))
            .toString()
        prefs.edit().putString("subscriptions_manifest", prior).commit()
        val lists = FilterSubscriptions(context).also { it.initialize() }.subscriptions.value.associateBy { it.id }
        assertFalse(lists.getValue("easylist").enabled)
        assertFalse(lists.getValue("cjx-annoyance").enabled)
        assertTrue(lists.getValue("adguard-mobile-ads").enabled)
        assertFalse(lists.getValue("adguard-mobile-app-banners").enabled)
        assertFalse(lists.getValue("easylist-cookie").enabled)
    }

    @Test fun anOldCustomListMatchingANewBuiltInMovesToThatBuiltInIdentity() = runBlocking {
        val source = FilterSubscriptions.BUILT_INS.first { it.id == "adguard-mobile-ads" }
        val customId = "1234567890abcdef"
        val payload = "||fixture-ad.example^\n"
        val file = File(context.filesDir, "filter_subscriptions")
        file.mkdirs()
        file.resolve("$customId-${com.purebrowser.core.TextDownloader.sha256(payload)}.txt").writeText(payload)
        val manifest = JSONArray().put(JSONObject()
            .put("id", customId).put("name", "My AdGuard Mobile")
            .put("url", source.url).put("enabled", false)
            .put("file", "$customId-${com.purebrowser.core.TextDownloader.sha256(payload)}.txt"))
        context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE).edit()
            .putString("subscriptions_manifest", manifest.toString()).commit()
        val upgraded = FilterSubscriptions(context).also { it.initialize() }.subscriptions.value
        assertEquals(FilterSubscriptions.BUILT_INS.size, upgraded.size)
        val migrated = upgraded.single { it.id == source.id }
        assertFalse(migrated.enabled)
        assertNotNull(migrated.file)
        assertEquals(payload, File(context.filesDir, "filter_subscriptions/${migrated.file}").readText())
        assertEquals(1, migrated.ruleCount)
        assertNull(migrated.error)
    }

    @Test fun newBundledListsPreserveExistingSubscriptionChoices() = runBlocking {
        val old = FilterSubscriptions(context, builtIns = FilterSubscriptions.BUILT_INS.take(3))
        old.initialize()
        assertTrue(old.setEnabled("easyprivacy", false))
        val upgraded = FilterSubscriptions(context).also { it.initialize() }
        val lists = upgraded.subscriptions.value.associateBy { it.id }
        assertFalse(lists.getValue("easyprivacy").enabled)
        assertTrue(lists.getValue("cjx-annoyance").enabled)
        assertTrue(lists.getValue("adguard-mobile-ads").enabled)
        assertFalse(lists.getValue("easylist-cookie").enabled)
    }

    @Test fun previouslyCustomBundledSourceKeepsItsSwitchWithoutDuplication() = runBlocking {
        val source = FilterSubscriptions.BUILT_INS.first { it.id == "cjx-annoyance" }
        val old = controller()
        assertTrue(old.add("My CJX", source.url))
        assertTrue(old.setEnabled(old.subscriptions.value.single().id, false))
        val upgraded = FilterSubscriptions(context).also { it.initialize() }
        assertEquals(7, upgraded.subscriptions.value.size)
        val list = upgraded.subscriptions.value.single { it.url == source.url }
        assertTrue(list.builtIn)
        assertFalse(list.enabled)
        assertEquals(1, list.ruleCount)
        assertNotNull(list.file)
        assertNull(list.error)
        assertTrue(upgraded.setEnabled(list.id, true))
        val reopened = FilterSubscriptions(context).also { it.initialize() }
        assertEquals(7, reopened.subscriptions.value.size)
        assertTrue(reopened.subscriptions.value.single { it.id == source.id }.enabled)
    }

    @Test fun optionalRulesDownloadOnceThenWorkOfflineAndSurviveBackup() = runBlocking {
        val source = FilterSubscriptions.BUILT_INS.first { it.id == "adguard-mobile-app-banners" }
        val filter = FilterController(context)
        var downloads = 0
        try {
            val lists = FilterSubscriptions(context, filter, builtIns = listOf(source)) { _, _, _ ->
                downloads++
                check(downloads == 1) { "Existing rules must work offline" }
                TextDownloader.Response(File("../validation/fixtures/filter-lists/${source.id}.txt").readText())
            }
            lists.initialize()
            assertEquals(0, downloads)
            assertFalse(filter.cosmeticCss("https://example.org/page").contains("amp-app-banner"))
            assertTrue(lists.setEnabled(source.id, true))
            assertEquals(1, downloads)
            assertTrue(filter.cosmeticCss("https://example.org/page").contains("amp-app-banner"))
            assertTrue(lists.setEnabled(source.id, false))
            assertFalse(filter.cosmeticCss("https://example.org/page").contains("amp-app-banner"))
            assertTrue(lists.setEnabled(source.id, true))
            val payloads = lists.exportPayloads()
            val reopened = FilterSubscriptions(context, filter, builtIns = listOf(source)) { _, _, _ -> error("Unexpected download") }
            assertTrue(reopened.updateMissing())
            assertTrue(filter.cosmeticCss("https://example.org/page").contains("amp-app-banner"))
            setup()
            val restored = FilterSubscriptions(context, filter, builtIns = listOf(source)) { _, _, _ -> error("Backup has the rules") }
            val outcome = restored.importConfiguration(mapOf(source.id to true), emptyList(), payloads = payloads)
            assertTrue(outcome.ok)
            assertEquals(0, outcome.pendingUpdates)
            assertTrue(restored.updateMissing())
            assertTrue(filter.cosmeticCss("https://example.org/page").contains("amp-app-banner"))
        } finally { filter.close() }
    }

    @Test fun failedFirstDownloadDoesNotEnableAnEmptyListAndCanBeRetried() = runBlocking {
        val source = FilterSubscriptions.BUILT_INS.first { !it.enabledByDefault }
        var offline = true
        val lists = FilterSubscriptions(context, builtIns = listOf(source)) { _, _, _ ->
            if (offline) throw IOException("offline")
            TextDownloader.Response("##amp-app-banner")
        }
        assertFalse(lists.setEnabled(source.id, true))
        assertFalse(lists.subscriptions.value.single().enabled)
        assertNotNull(lists.lastError.value)
        offline = false
        assertTrue(lists.setEnabled(source.id, true))
        assertTrue(lists.subscriptions.value.single().enabled)
        assertNotNull(lists.subscriptions.value.single().file)
    }

    @Test fun enabledOptionalListWithoutSnapshotDownloadsAfterUpgradeOrImport() = runBlocking {
        val source = FilterSubscriptions.BUILT_INS.first { !it.enabledByDefault }
        val prefs = context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE)
        prefs.edit().putString("subscriptions_manifest", JSONArray().put(JSONObject()
            .put("id", source.id).put("enabled", true).put("ruleCount", 1234).put("countBuild", 1)).toString()).commit()
        var downloads = 0
        val lists = FilterSubscriptions(context, builtIns = listOf(source)) { url, _, _ ->
            assertEquals(source.mirrorUrl, url)
            downloads++
            TextDownloader.Response("##amp-app-banner")
        }
        lists.initialize()
        assertTrue(lists.subscriptions.value.single { it.id == source.id }.enabled)
        assertTrue(lists.updateMissing())
        assertEquals(1, downloads)
        assertTrue(lists.updateMissing())
        assertEquals(1, downloads)
        setup()
        val imported = FilterSubscriptions(context, builtIns = listOf(source)) { _, _, _ -> TextDownloader.Response("##amp-app-banner") }
        val outcome = imported.importConfiguration(mapOf(source.id to true), emptyList())
        assertTrue(outcome.ok)
        assertEquals(1, outcome.pendingUpdates)
        assertTrue(imported.updateMissing())
        assertNotNull(imported.subscriptions.value.single().file)
    }

    @Test fun allPresetFixturesFitTheRealNativeEngineTogether() = runBlocking {
        val filter = FilterController(context)
        try {
            val lists = withFixtureDownloads(filter)
            lists.initialize()
            assertTrue(lists.updateMissing())
            assertTrue(lists.setEnabled("adguard-mobile-app-banners", true))
            assertTrue(lists.setEnabled("easylist-cookie", true))
            assertEquals(0, filter.refusedCount.value)
            val css = filter.cosmeticCss("https://example.org/page")
            for (selector in listOf("#sign-ad", ".happy-header-mobile", "amp-app-banner", "#a-cookie")) {
                assertTrue("Missing bundled selector: $selector", css.contains(selector))
            }
        } finally { filter.close() }
    }

    @Test fun customRulesPersistOutsideCache() = runBlocking {
        val controller = controller()
        assertTrue(controller.add("Example", "https://example.com/list.txt"))
        val list = controller.subscriptions.value.single()
        assertTrue(File(context.filesDir, "filter_subscriptions/" + list.file).isFile)
        File(context.cacheDir, "filter_lists").deleteRecursively()
        val reopened = controller().also { it.initialize() }.subscriptions.value.single()
        assertEquals(list.file, reopened.file)
        assertEquals(1, reopened.ruleCount)
    }

    @Test fun failedAndInvalidUpdatesPreserveContentAndTimestamps() = runBlocking {
        val controller = controller()
        controller.add("Example", "https://example.com/list.txt")
        val before = controller.subscriptions.value.single()
        failure = true
        assertFalse(controller.update())
        assertNotNull(controller.subscriptions.value.single().error)
        failure = false
        for (bad in listOf("", "! only comments", "<html>an error</html>", "[Adblock Plus 2.0]\n<html>error</html>")) {
            response = TextDownloader.Response(bad)
            assertFalse(controller.update())
            val after = controller.subscriptions.value.single()
            assertEquals(before.file, after.file)
            assertEquals(before.updatedAt, after.updatedAt)
            assertEquals(before.checkedAt, after.checkedAt)
        }
    }

    @Test fun conditionalUpdatesReuseValidatedSnapshots() = runBlocking {
        val controller = controller()
        controller.add("Example", "https://example.com/list.txt")
        val file = controller.subscriptions.value.single().file
        failure = true
        controller.update()
        failure = false
        response = TextDownloader.Response(null, "\"version1\"", "yesterday")
        assertTrue(controller.update())
        assertEquals("\"version1\"" to "yesterday", requests.last())
        assertEquals(file, controller.subscriptions.value.single().file)
        assertNull(controller.subscriptions.value.single().error)
    }

    @Test fun unsupportedSnapshotWithMatchingDigestDoesNotInterruptStartup() = runBlocking {
        val lists = controller()
        lists.add("Example", "https://example.com/list.txt")
        val id = lists.subscriptions.value.single().id
        val text = "! no valid rules"
        val name = "$id-${TextDownloader.sha256(text)}.txt"
        File(context.filesDir, "filter_subscriptions/$name").writeText(text)
        val prefs = context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE)
        val manifest = JSONArray(prefs.getString("subscriptions_manifest", "[]"))
        manifest.getJSONObject(0).put("file", name)
        prefs.edit().putString("subscriptions_manifest", manifest.toString()).commit()
        val restored = controller().also { it.initialize() }.subscriptions.value.single()
        assertNull(restored.file)
        assertEquals(0, restored.ruleCount)
    }

    @Test fun corruptSnapshotsClearValidatorsAndReject304() = runBlocking {
        val controller = controller()
        controller.add("Example", "https://example.com/list.txt")
        val list = controller.subscriptions.value.single()
        File(context.filesDir, "filter_subscriptions/" + list.file).writeText("damaged")
        val reopened = controller().also { it.initialize() }
        response = TextDownloader.Response(null)
        assertFalse(reopened.update())
        assertEquals(null to null, requests.last())
        assertEquals(0, reopened.subscriptions.value.single().ruleCount)
    }

    @Test fun downloadRepairsACorruptSnapshotWithTheSameName() = repairCorruptSnapshot(import = false)

    @Test fun importRepairsACorruptSnapshotWithTheSameName() = repairCorruptSnapshot(import = true)

    private fun repairCorruptSnapshot(import: Boolean) = runBlocking {
        val rules = "fixture.test###restored-rule"
        val url = "https://fixture.test/rules"
        val filter = FilterController(context)
        try {
            val lists = FilterSubscriptions(context, filter, builtIns = emptyList()) { _, etag, modified ->
                assertNull(etag)
                assertNull(modified)
                TextDownloader.Response(rules)
            }
            assertTrue(lists.add("Fixture", url))
            val snapshot = File(context.filesDir, "filter_subscriptions/${lists.subscriptions.value.single().file}")
            snapshot.writeText("damaged")
            if (import) {
                assertTrue(lists.importConfiguration(emptyMap(), listOf(Triple("Fixture", url, true)),
                    payloads = mapOf(url to rules)).ok)
            } else assertTrue(lists.update())

            assertEquals(rules, snapshot.readText())
            assertTrue(filter.cosmeticCss("https://fixture.test/page").contains("#restored-rule"))
            assertEquals(rules, lists.exportPayloads()[url])
        } finally { filter.close() }
    }

    @Test fun disabledSourcesPersistAndUpdateAllSkipsThem() = runBlocking {
        val controller = controller()
        controller.add("Example", "https://example.com/list.txt")
        val id = controller.subscriptions.value.single().id
        controller.setEnabled(id, false)
        val reopened = controller().also { it.initialize() }
        assertFalse(reopened.subscriptions.value.single().enabled)
        requests.clear()
        assertTrue(reopened.update())
        assertTrue(requests.isEmpty())
        assertTrue(reopened.update(id))
        assertEquals(1, requests.size)
    }

    @Test fun duplicateAndInvalidUrlsDoNotFetchOrReplaceData() = runBlocking {
        val controller = controller()
        controller.add("Example", "https://example.com/list.txt")
        requests.clear()
        assertFalse(controller.add("Again", "https://example.com/list.txt"))
        assertFalse(controller.add("File", "file:///tmp/list.txt"))
        assertTrue(requests.isEmpty())
        assertEquals(1, controller.subscriptions.value.size)
    }

    @Test fun legacyRulesMigrateOutOfCache() = runBlocking {
        val id = "1234567890abcdef"
        val old = File(context.cacheDir, "filter_lists/" + id + ".txt")
        old.parentFile!!.mkdirs()
        old.writeText("||legacy.example.com^")
        val array = JSONArray().put(JSONObject().put("id", id).put("name", "Legacy").put("url", "https://legacy.example/list.txt"))
        context.getSharedPreferences("custom_filters", Context.MODE_PRIVATE).edit().putString("lists", array.toString()).commit()
        val controller = controller()
        controller.initialize()
        old.delete()
        val reopened = controller().also { it.initialize() }
        assertEquals(id, reopened.subscriptions.value.single().id)
        assertEquals(1, reopened.subscriptions.value.single().ruleCount)
    }

    @Test fun removingCustomListDeletesSnapshot() = runBlocking {
        val controller = controller()
        controller.add("Example", "https://example.com/list.txt")
        val list = controller.subscriptions.value.single()
        assertTrue(controller.remove(list.id))
        assertFalse(File(context.filesDir, "filter_subscriptions/" + list.file).exists())
        assertTrue(controller().also { it.initialize() }.subscriptions.value.isEmpty())
        val counts = JSONObject(context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE)
            .getString("rule_counts", "{}"))
        assertFalse(counts.keys().asSequence().any { it.startsWith("snapshot:${list.file}:") })
    }

    @Test fun globalFilteringPreferencePersists() {
        val first = FilterController(context)
        first.setEnabled(false)
        val second = FilterController(context)
        assertFalse(second.enabled.value)
        first.close()
        second.close()
    }

    @Test fun disabledFilteringSavesChoicesWithoutDownloadingAndFillsThemWhenEnabled() = runBlocking {
        val filter = FilterController(context).also { it.setEnabled(false) }
        val fetched = mutableListOf<String>()
        try {
            val lists = FilterSubscriptions(context, filter, builtIns = emptyList()) { url, _, _ ->
                fetched += url
                TextDownloader.Response("||fixture.example^")
            }
            assertTrue(lists.add("Saved", "https://fixture.test/saved"))
            assertTrue(lists.update())
            assertTrue(lists.updateMissing())
            assertEquals(0, lists.importConfiguration(emptyMap(), null).pendingUpdates)
            assertTrue(fetched.isEmpty())
            filter.setEnabled(true)
            assertTrue(lists.updateMissing())
            assertEquals(listOf("https://fixture.test/saved"), fetched)
            assertNotNull(lists.subscriptions.value.single().file)
        } finally { filter.close() }
    }

    @Test fun mirrorFailureUsesOriginalAndValidatorsNeverCrossSources() = runBlocking {
        val source = FilterSubscriptions.BUILT_INS.first()
        val calls = mutableListOf<Triple<String, String?, String?>>()
        var mirrorWorks = false
        val lists = FilterSubscriptions(context, builtIns = listOf(source)) { url, etag, modified ->
            calls += Triple(url, etag, modified)
            when {
                url == source.mirrorUrl && !mirrorWorks -> TextDownloader.Response("<html>unavailable</html>")
                url == source.url && etag == "origin" -> TextDownloader.Response(null)
                url == source.url -> TextDownloader.Response("||original.example^", "origin", "yesterday")
                else -> TextDownloader.Response("||mirror.example^", "mirror", "today")
            }
        }
        assertTrue(lists.updateMissing())
        assertEquals(listOf(Triple(source.mirrorUrl, null, null), Triple(source.url, null, null)), calls)
        calls.clear()
        assertTrue(lists.update())
        assertEquals(listOf(Triple(source.mirrorUrl, null, null), Triple(source.url, "origin", "yesterday")), calls)
        mirrorWorks = true
        calls.clear()
        assertTrue(lists.update())
        assertEquals(listOf(Triple(source.mirrorUrl, null, null)), calls)
        calls.clear()
        assertTrue(lists.update())
        assertEquals(listOf(Triple(source.mirrorUrl, "mirror", "today")), calls)
        val before = lists.subscriptions.value.single()
        val offline = FilterSubscriptions(context, builtIns = listOf(source)) { _, _, _ -> throw IOException("offline") }
        assertFalse(offline.update())
        assertEquals(before.file, offline.subscriptions.value.single().file)
        assertEquals(before.updatedAt, offline.subscriptions.value.single().updatedAt)
    }

    @Test fun turningFilteringOffDuringMirrorRequestDoesNotTryTheOriginal() = runBlocking {
        val filter = FilterController(context)
        var requests = 0
        try {
            val lists = FilterSubscriptions(context, filter, builtIns = FilterSubscriptions.BUILT_INS.take(1)) { _, _, _ ->
                requests++
                filter.setEnabled(false)
                throw IOException("mirror failed")
            }
            lists.updateMissing()
            assertEquals(1, requests)
            assertNull(lists.subscriptions.value.single().file)
            assertNull(lists.subscriptions.value.single().error)
        } finally { filter.close() }
    }

    @Test fun firstDownloadedRulesReachTheEngineBeforeTheNextRequest() = runBlocking {
        val filter = FilterController(context)
        val sources = FilterSubscriptions.BUILT_INS.take(2)
        var requests = 0
        try {
            val lists = FilterSubscriptions(context, filter, builtIns = sources) { _, _, _ ->
                if (requests++ > 0) assertTrue(filter.cosmeticCss("https://fixture.test/").contains("#first"))
                TextDownloader.Response("fixture.test###first")
            }
            assertTrue(lists.updateMissing())
            assertEquals(2, requests)
        } finally { filter.close() }
    }
    @Test fun legacyManifestMigratesOnTheFirstSuccessfulWriteKeepingSnapshotsAndValidators() = runBlocking {
        val first = controller()
        assertTrue(first.add("Migrated", "https://example.com/list.txt"))
        val before = first.subscriptions.value.single()
        val prefs = context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE)
        val saved = prefs.getString("subscriptions_manifest", null)!!
        val legacy = File(context.filesDir, "filter_subscriptions/subscriptions.json")
        legacy.writeText(saved)
        prefs.edit().remove("subscriptions_manifest").putBoolean("auto_update", false).commit()
        val migrated = controller()
        migrated.initialize()
        assertEquals(before.file, migrated.subscriptions.value.single().file)
        assertFalse(migrated.autoUpdate.value)
        assertTrue(migrated.setEnabled(before.id, false))
        assertFalse(legacy.exists())
        val reopened = controller()
        reopened.initialize()
        val after = reopened.subscriptions.value.single()
        assertEquals(before.file, after.file)
        assertEquals(before.etag, after.etag)
        assertEquals(before.modified, after.modified)
        assertEquals(before.updatedAt, after.updatedAt)
        assertFalse(after.enabled)
        assertFalse(reopened.autoUpdate.value)
        assertTrue(File(context.filesDir, "filter_subscriptions/" + before.file).isFile)
    }

    @Test fun customImportCannotDuplicateNormalizedUrls() = runBlocking {
        val controller = FilterSubscriptions(context)
        controller.initialize()
        val before = controller.subscriptions.value
        val lists = listOf(
            Triple("A", "https://example.com/list", true),
            Triple("B", " https://example.com/list ", false),
        )

        assertFalse(controller.importConfiguration(emptyMap(), lists, enabled = false, autoUpdate = false).ok)
        assertEquals(before, controller.subscriptions.value)
        assertTrue(controller.autoUpdate.value)
    }

    /**
     * A file exported before a list was bundled carries that URL as a custom subscription. The
     * switch moves onto the built-in it became instead of the import being refused or a second
     * copy of the same rules being added.
     */
    @Test fun aCustomListThatIsNowBundledBecomesItsBuiltInSwitch() = runBlocking {
        val controller = FilterSubscriptions(context)
        controller.initialize()
        val bundled = FilterSubscriptions.BUILT_INS.first { !it.enabledByDefault }
        assertFalse(controller.subscriptions.value.single { it.id == bundled.id }.enabled)

        val outcome = controller.importConfiguration(emptyMap(), listOf(Triple("Old name", bundled.url, true)))

        assertTrue(outcome.ok)
        val lists = controller.subscriptions.value
        assertEquals(1, lists.count { it.url == bundled.url })
        assertTrue(lists.single { it.id == bundled.id }.enabled)
    }

    /**
     * A stored rule that hides the document is the user's own rule: dropping it on load is what
     * used to turn it into an unreadable store — which then took the whole filtering group out of an
     * export and failed a migration — and holding it back from the engine would leave a rule in the
     * list that blocks nothing. It is kept, it is exportable, and it is applied like any other.
     */
    @Test fun aStoredRuleThatHidesTheDocumentIsKeptAndApplied() = runBlocking {
        context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE).edit()
            .putString("user_rules", "example.com##body\n##div.ad").commit()
        val filter = FilterController(context, 0)
        try {
            val lists = FilterSubscriptions(context, filter, builtIns = emptyList())
            lists.initialize()

            assertEquals(listOf("example.com##body", "##div.ad"), lists.userRules.value)
            assertFalse("a stored rule must not make the export omit the group", lists.userRulesLoadFailed)
            assertNotNull(lists.exportPayloads())
            val css = filter.cosmeticCss("https://example.com/page")
            assertTrue("the ordinary rule must still reach the engine", css.contains("div.ad"))
            assertTrue("a stored rule that hides the document must reach the engine", css.contains("body"))
        } finally { filter.close() }
    }

    @Test fun partialRulesCannotOverwriteTheOriginalStore() = runBlocking {
        val prefs = context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE)
        val original = "example.com##body\n!invalid"
        prefs.edit().putString("user_rules", original).commit()
        val filter = FilterController(context, 0)
        try {
            val lists = FilterSubscriptions(context, filter, builtIns = emptyList())
            assertEquals(FilterSubscriptions.RuleChange.SAVE_FAILED, lists.addUserRule("##div.ad"))
            assertFalse(lists.removeUserRule("example.com##body"))
            assertEquals(original, prefs.getString("user_rules", null))
        } finally { filter.close() }
    }

    /** The same rule arriving in a backup: stored, and applied like any other rule. */
    @Test fun anImportedRuleThatHidesTheDocumentIsStoredAndApplied() = runBlocking {
        val filter = FilterController(context, 0)
        try {
            val lists = FilterSubscriptions(context, filter, builtIns = emptyList())
            val outcome = lists.importConfiguration(emptyMap(), emptyList(),
                userRules = listOf("example.com##body", "##div.ad"))

            assertTrue(outcome.ok)
            assertEquals(listOf("example.com##body", "##div.ad"), lists.userRules.value)
            val css = filter.cosmeticCss("https://example.com/page")
            assertTrue(css.contains("div.ad"))
            assertTrue("an imported rule that hides the document must reach the engine", css.contains("body"))
        } finally { filter.close() }
    }

    /** And the same rule typed by hand: stored as it stands, and handed to the engine. */
    @Test fun aHandWrittenRuleThatHidesTheDocumentIsStoredAndApplied() = runBlocking {
        val filter = FilterController(context, 0)
        try {
            val lists = FilterSubscriptions(context, filter, builtIns = emptyList())
            lists.initialize()

            assertEquals(FilterSubscriptions.RuleChange.ADDED, lists.addUserRule("example.com##body"))
            assertEquals(listOf("example.com##body"), lists.userRules.value)
            assertTrue(
                "a hand-written rule that hides the document must reach the engine",
                filter.cosmeticCss("https://example.com/page").contains("body"),
            )
        } finally { filter.close() }
    }

    /**
     * And the same rule written by the picker: what the user picks is stored as it stands and
     * handed to the engine, so a pick that hides the whole page blanks the site like a typed rule.
     */
    @Test fun aPickedRuleThatHidesTheDocumentIsStoredAndApplied() = runBlocking {
        val selectors = listOf(
            "* > div", ":root div", ":scope div", ":not(body)", ".ad, body", ":is(.ad, body)",
            ":has(body)", ":nth-child(2n of body)",
        )
        val filter = FilterController(context, 0)
        try {
            val lists = FilterSubscriptions(context, filter, builtIns = emptyList())
            lists.initialize()

            for (selector in selectors) {
                val rule = BlockRules.elementRule("example.com", selector, allSites = false)
                assertEquals("example.com##$selector", rule)
                assertEquals(selector, FilterSubscriptions.RuleChange.ADDED, lists.addUserRule(rule!!))
            }
            val css = filter.cosmeticCss("https://example.com/page")
            for (selector in selectors) {
                assertTrue("a picked rule that hides the document must reach the engine", css.contains(selector))
            }
        } finally { filter.close() }
    }

    @Test fun cosmeticSelectorWithLeadingWhitespaceIsRefusedWithoutOverwritingStoredRules() = runBlocking {
        val prefs = context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE)
        val filter = FilterController(context, 0)
        try {
            val lists = FilterSubscriptions(context, filter, builtIns = emptyList())
            lists.initialize()
            val accepted = "example.com##div.keep"
            assertEquals(FilterSubscriptions.RuleChange.ADDED, lists.addUserRule(accepted))
            assertEquals(accepted, prefs.getString("user_rules", null))

            for (invalid in listOf("## ^div", "example.com## ^div", "## ^ div")) {
                assertEquals(invalid, FilterSubscriptions.RuleChange.INVALID, lists.addUserRule(invalid))
                assertEquals(listOf(accepted), lists.userRules.value)
                assertEquals(accepted, prefs.getString("user_rules", null))
            }

            val outcome = lists.importConfiguration(
                emptyMap(), null, userRules = listOf("##div.other", "## ^div"),
            )
            assertFalse(outcome.ok)
            assertEquals(listOf(accepted), lists.userRules.value)
            assertEquals(accepted, prefs.getString("user_rules", null))

            val reopened = FilterSubscriptions(context, filter, builtIns = emptyList()).also { it.initialize() }
            assertEquals(listOf(accepted), reopened.userRules.value)
            assertFalse(reopened.userRulesLoadFailed)
        } finally { filter.close() }
    }

    @Test fun multiByteRulePastNativeByteCapIsRefusedWithoutOverwritingStoredRules() = runBlocking {
        val prefs = context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE)
        assertTrue(NativeFilter.isAvailable)
        val filter = FilterController(context, 0)
        try {
            val lists = FilterSubscriptions(context, filter, builtIns = emptyList())
            lists.initialize()
            val accepted = "||example.com/aa" + "中".repeat(4_999) // 15,013 UTF-8 bytes
            val rejected = "||example.com/" + "aa" + "中".repeat(5_499) // 16,513 UTF-8 bytes
            assertEquals(15_013, accepted.toByteArray().size)
            assertEquals(16_513, rejected.toByteArray().size)
            assertEquals(FilterSubscriptions.RuleChange.ADDED, lists.addUserRule(accepted))
            assertEquals(accepted, prefs.getString("user_rules", null))
            assertTrue(
                filter.explain(
                    "https://" + accepted.removePrefix("||"),
                    "https://site.test/",
                    com.purebrowser.core.ResourceType.SCRIPT,
                ).blocking != null,
            )

            assertEquals(FilterSubscriptions.RuleChange.INVALID, lists.addUserRule(rejected))
            assertEquals(listOf(accepted), lists.userRules.value)
            assertEquals(accepted, prefs.getString("user_rules", null))

            val outcome = lists.importConfiguration(
                emptyMap(), null, userRules = listOf("||other.example^", rejected),
            )
            assertFalse(outcome.ok)
            assertEquals(listOf(accepted), lists.userRules.value)
            assertEquals(accepted, prefs.getString("user_rules", null))

            val reopened = FilterSubscriptions(context, filter, builtIns = emptyList()).also { it.initialize() }
            assertEquals(listOf(accepted), reopened.userRules.value)
        } finally { filter.close() }
    }

    @Test fun firstEngineBuildFailureReleasesNavigationAndRetriesOnNextInitialize() = runBlocking {
        org.junit.Assume.assumeTrue("host JNI library required", NativeFilter.isAvailable)
        var factoryCalls = 0
        val filter = FilterController(context, rebuildDebounceMs = 0, engineFactory = {
            factoryCalls++
            if (factoryCalls == 1) null else NativeFilter.createOrNull()
        })
        try {
            filter.setEnabled(true)
            val lists = FilterSubscriptions(context, filter, builtIns = emptyList()) { _, _, _ ->
                TextDownloader.Response("fixture.test###first-build\n")
            }
            assertTrue(lists.add("Fixture", "https://fixture.test/rules"))
            assertEquals(1, factoryCalls)
            assertTrue("failed first build must still release navigation", filter.isReady)
            kotlinx.coroutines.withTimeout(1_000) { filter.awaitReady() }
            assertEquals("", filter.cosmeticCss("https://fixture.test/page"))

            // Next explicit initialize retries once and lands the deferred snapshot.
            lists.initialize()
            assertEquals(2, factoryCalls)
            assertTrue(filter.cosmeticCss("https://fixture.test/page").contains("#first-build"))

            // Once active, identical snapshots never rebuild on later initializes.
            lists.initialize()
            assertEquals(2, factoryCalls)
        } finally { filter.close() }
    }

    @Test fun failedEngineRebuildKeepsOldRulesAndRetriesOncePerExplicitAction() = runBlocking {
        org.junit.Assume.assumeTrue("host JNI library required", NativeFilter.isAvailable)
        var failBuild = false
        var attempts = 0
        var factoryCalls = 0
        val filter = FilterController(context, rebuildDebounceMs = 0, engineFactory = {
            attempts++
            if (failBuild) throw IllegalStateException("simulated engine build failure")
            factoryCalls++
            NativeFilter.createOrNull()
        })
        try {
            filter.setEnabled(true)
            val lists = FilterSubscriptions(context, filter, builtIns = emptyList())
            lists.initialize()
            assertEquals(FilterSubscriptions.RuleChange.ADDED, lists.addUserRule("##.old-ad"))
            assertTrue(filter.cosmeticCss("https://fixture.test/").contains(".old-ad"))
            val attemptsBeforeFailure = attempts

            failBuild = true
            assertEquals(FilterSubscriptions.RuleChange.ADDED, lists.addUserRule("##.new-ad"))
            val afterFailedAdd = filter.cosmeticCss("https://fixture.test/")
            assertTrue("previous engine keeps serving old rules", afterFailedAdd.contains(".old-ad"))
            assertFalse("unbuilt rule must not appear active", afterFailedAdd.contains(".new-ad"))
            assertEquals("single failed attempt, no loop", attemptsBeforeFailure + 1, attempts)

            // Explicit initialize retries once per call even while the factory keeps failing.
            val attemptsBeforeRetries = attempts
            lists.initialize()
            assertEquals(attemptsBeforeRetries + 1, attempts)
            lists.initialize()
            assertEquals(attemptsBeforeRetries + 2, attempts)

            failBuild = false
            lists.initialize()
            val css = filter.cosmeticCss("https://fixture.test/")
            assertTrue(css.contains(".old-ad"))
            assertTrue(css.contains(".new-ad"))
            val afterRecovery = factoryCalls
            lists.initialize()
            assertEquals("no rebuild once target snapshot is active", afterRecovery, factoryCalls)
        } finally { filter.close() }
    }

    @Test fun overLimitRecordedCacheCanBeDisabledAndRemovedStepByStepWhileGrowthIsChecked() = runBlocking {
        val directory = File(context.filesDir, "filter_subscriptions").apply { mkdirs() }
        val manifest = JSONArray()
        val files = mutableListOf<File>()
        val twelveMiB = 12 * 1024 * 1024
        for (index in 1..4) {
            val id = "%016x".format(index)
            val text = "||list$index.example^\n"
            val name = "$id-${TextDownloader.sha256(text)}.txt"
            val file = File(directory, name)
            // A snapshot over the read limit produces the same IOException on every host.
            java.io.RandomAccessFile(file, "rw").use { it.setLength(FilterListFormat.MAX_BYTES + 1L) }
            files += file
            manifest.put(JSONObject().put("id", id).put("name", "List $index")
                .put("url", "https://filters.test/$index").put("enabled", true)
                .put("file", name).put("bytes", twelveMiB).put("ruleCount", 1))
        }
        context.getSharedPreferences("filter_settings", Context.MODE_PRIVATE).edit()
            .putString("subscriptions_manifest", manifest.toString()).commit()
        val fetcher: suspend (String, String?, String?) -> TextDownloader.Response = { _, _, _ ->
            TextDownloader.Response("||new.example^\n")
        }
        try {
            val lists = FilterSubscriptions(context, filter = null, builtIns = emptyList(), fetch = fetcher)
            lists.initialize()
            assertEquals(4, lists.subscriptions.value.count { it.enabled })
            assertEquals(4 * twelveMiB.toLong(), lists.subscriptions.value.sumOf { it.bytes.toLong() })

            // Cache budget counts disabled records too, not only enabled payloads.
            org.junit.Assert.assertThrows(IOException::class.java) {
                lists.checkSize(lists.subscriptions.value)
            }

            // Pure disabling succeeds step by step even while the recorded sum is still 48 MiB.
            assertTrue(lists.setEnabled("0000000000000001", false))
            assertTrue(lists.setEnabled("0000000000000002", false))
            assertEquals(listOf(false, false, true, true), lists.subscriptions.value.map { it.enabled })
            assertTrue(lists.setEnabled("0000000000000003", false))
            assertTrue(lists.setEnabled("0000000000000004", false))

            // Re-enabling, adding and importing are still checked against the cache budget.
            assertFalse(lists.setEnabled("0000000000000001", true))
            assertFalse(lists.subscriptions.value.first().enabled)
            assertFalse(lists.add("New", "https://filters.test/new"))
            assertEquals(4, lists.subscriptions.value.size)
            assertFalse(lists.importConfiguration(emptyMap(), null, userRules = listOf("##extra")).ok)
            assertEquals(emptyList<String>(), lists.userRules.value)
            assertFalse(lists.importConfiguration(emptyMap(), null).ok)

            // Removal remains available on an over-budget store.
            assertTrue(lists.remove("0000000000000001"))
            assertTrue(lists.remove("0000000000000002"))
            assertEquals(2, lists.subscriptions.value.size)
        } finally {
            files.forEach { it.delete() }
        }
    }

    @Test fun disabledReadableSnapshotsStayWithinCacheBudgetSemanticsAndBackupRoundTrips() = runBlocking {
        val source = FilterSubscriptions(context, builtIns = emptyList()) { _, _, _ ->
            TextDownloader.Response("||enabled.example^\n")
        }
        assertTrue(source.add("Enabled", "https://filters.test/enabled"))
        assertTrue(source.add("Disabled", "https://filters.test/disabled"))
        val disabled = source.subscriptions.value.single { it.url == "https://filters.test/disabled" }
        assertTrue(source.setEnabled(disabled.id, false))
        source.checkSize(source.subscriptions.value)

        val snapshots = source.exportPayloads()
        assertEquals(2, snapshots.size)
        assertTrue(snapshots.bytes <= FilterListFormat.MAX_TOTAL_BYTES)

        val target = FilterSubscriptions(context, builtIns = emptyList())
        val outcome = target.importConfiguration(
            emptyMap(),
            listOf(Triple("Enabled", "https://filters.test/enabled", true),
                Triple("Disabled", "https://filters.test/disabled", false)),
            userRules = listOf("##manual-rule"),
            payloads = snapshots,
        )
        assertTrue(outcome.ok)
        assertEquals(listOf("##manual-rule"), target.userRules.value)
        assertEquals(snapshots, target.exportPayloads())
        target.checkSize(target.subscriptions.value)
    }

}
