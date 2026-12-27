package com.purebrowser

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.security.keystore.KeyPermanentlyInvalidatedException
import com.purebrowser.data.SiteIcons
import com.purebrowser.download.DownloadMetadataStore
import com.purebrowser.tabs.TabManager
import com.purebrowser.translate.TranslationKeyProvider
import com.purebrowser.translate.TranslationProvider
import com.purebrowser.translate.TranslationSettings
import com.purebrowser.translate.TranslationSettingsRepository
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class P1ImprovementsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun siteIconsMemoryCacheServesReadsWithoutReReadingDisk() {
        SiteIcons.clearCache()
        val url = "https://cache-hit.example/"
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        assertTrue(SiteIcons.write(context, url, bitmap))

        val first = SiteIcons.read(context, url)
        assertNotNull(first)
        // Delete on-disk files; LRU cache must still serve the icon without touching disk.
        File(context.filesDir, "site-icons").listFiles()?.forEach { it.delete() }
        val cached = SiteIcons.read(context, url)
        assertSame(first, cached)

        // Evicting cache falls back to disk (which is now empty).
        SiteIcons.clearCache()
        assertNull(SiteIcons.read(context, url))
    }

    @Test
    fun translationSettingsEncryptsAtRestMigratesLegacyPlaintextAndReportsInvalidatedKey() {
        val prefs = context.getSharedPreferences("translation_settings", Context.MODE_PRIVATE)
        prefs.edit().clear()
            .putString("provider", TranslationProvider.AZURE.name)
            .putString("azure_key", "legacy-azure-secret")
            .putString("deepl_key", "legacy-deepl-secret")
            .putString("libre_key", "legacy-libre-secret")
            .commit()

        var activeKey: SecretKey = SecretKeySpec(ByteArray(32) { (it + 11).toByte() }, "AES")
        val provider = object : TranslationKeyProvider {
            override fun getKey(create: Boolean): SecretKey = activeKey
        }

        // First load migrates legacy plaintext keys to encrypted entries and drops plaintext keys.
        val repo = TranslationSettingsRepository(context, provider)
        val migrated = repo.load()
        assertFalse(repo.lastLoadKeyError)
        assertEquals("legacy-azure-secret", migrated.azureKey)
        assertEquals("legacy-deepl-secret", migrated.deeplKey)
        assertEquals("legacy-libre-secret", migrated.libreKey)
        assertFalse(prefs.contains("azure_key"))
        assertFalse(prefs.contains("deepl_key"))
        assertFalse(prefs.contains("libre_key"))
        val rawEncAzure = prefs.getString(TranslationSettingsRepository.ENC_AZURE_KEY, "").orEmpty()
        assertTrue(rawEncAzure.isNotEmpty())
        assertFalse(rawEncAzure.contains("legacy-azure-secret"))

        // Reload with same key succeeds cleanly.
        val reloaded = TranslationSettingsRepository(context, provider).load()
        assertEquals("legacy-azure-secret", reloaded.azureKey)

        // Keystore key rotation/invalidation cannot decrypt old ciphertext: returns empty keys & flags error.
        activeKey = SecretKeySpec(ByteArray(32) { (it + 99).toByte() }, "AES")
        val brokenRepo = TranslationSettingsRepository(context, provider)
        val broken = brokenRepo.load()
        assertTrue(brokenRepo.lastLoadKeyError)
        assertEquals("", broken.azureKey)
        assertEquals("", broken.deeplKey)
        assertEquals("", broken.libreKey)

        // Saving an unrelated setting (targetLanguage) must NOT wipe the unreadable encrypted keys.
        brokenRepo.save(broken.copy(targetLanguage = "ja"))
        assertTrue(brokenRepo.lastLoadKeyError)
        assertEquals(rawEncAzure, prefs.getString(TranslationSettingsRepository.ENC_AZURE_KEY, ""))

        // The settings page has an explicit recovery action for unreadable ciphertext.
        brokenRepo.clearUnreadableKeys()
        assertFalse(brokenRepo.lastLoadKeyError)
        assertFalse(prefs.contains(TranslationSettingsRepository.ENC_AZURE_KEY))
        assertFalse(prefs.contains(TranslationSettingsRepository.ENC_DEEPL_KEY))
        assertFalse(prefs.contains(TranslationSettingsRepository.ENC_LIBRE_KEY))

        // Saving new keys re-encrypts with the active key and clears the error flag.
        brokenRepo.save(broken.copy(azureKey = "fresh-azure-key"), confirmed = true)
        assertFalse(brokenRepo.lastLoadKeyError)
        val recovered = TranslationSettingsRepository(context, provider)
        assertEquals("fresh-azure-key", recovered.load().azureKey)
        assertFalse(recovered.lastLoadKeyError)
    }

    @Test
    fun translationSettingsSaveUsesOneKeyForTheWholeBatchAndDoesNotResetForOtherCryptoErrors() {
        context.getSharedPreferences("translation_settings", Context.MODE_PRIVATE).edit().clear().commit()
        val key = SecretKeySpec(ByteArray(32) { (it * 3 + 17).toByte() }, "AES")
        var reads = 0
        var resets = 0
        val provider = object : TranslationKeyProvider {
            override fun getKey(create: Boolean): SecretKey { reads++; return key }
            override fun resetKey() { resets++ }
        }
        val repository = TranslationSettingsRepository(context, provider)
        repository.save(TranslationSettings(
            provider = TranslationProvider.AZURE,
            azureKey = "azure-secret",
            deeplKey = "deepl-secret",
            libreKey = "libre-secret",
        ))
        assertEquals("A save should obtain one key for every secret field", 1, reads)
        assertEquals(0, resets)
        val loaded = TranslationSettingsRepository(context, provider).load()
        assertEquals("azure-secret", loaded.azureKey)
        assertEquals("deepl-secret", loaded.deeplKey)
        assertEquals("libre-secret", loaded.libreKey)

        val prefs = context.getSharedPreferences("translation_settings", Context.MODE_PRIVATE)
        prefs.edit().clear()
            .putString("azure_key", "legacy-azure")
            .putString("deepl_key", "legacy-deepl")
            .putString("libre_key", "legacy-libre")
            .commit()
        reads = 0
        val migrated = TranslationSettingsRepository(context, provider).load()
        assertEquals("legacy-azure", migrated.azureKey)
        assertEquals("legacy-deepl", migrated.deeplKey)
        assertEquals("legacy-libre", migrated.libreKey)
        assertEquals("Migration should encrypt every legacy field with one key", 1, reads)
        assertFalse(prefs.contains("azure_key"))
        assertFalse(prefs.contains("deepl_key"))
        assertFalse(prefs.contains("libre_key"))

        val invalidProvider = object : TranslationKeyProvider {
            override fun getKey(create: Boolean): SecretKey = throw java.security.GeneralSecurityException("simulated crypto failure")
            override fun resetKey() { resets++ }
        }
        val failed = runCatching {
            TranslationSettingsRepository(context, invalidProvider).save(
                TranslationSettings(azureKey = "new-secret"),
            )
        }
        assertTrue("A non-invalidation crypto error must fail the save", failed.isFailure)
        assertEquals("A generic crypto error must not delete the shared key", 0, resets)
    }

    @Test
    fun clearingUnreadableTranslationKeyPreservesOtherEncryptedKeys() {
        val prefs = context.getSharedPreferences("translation_settings", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val key = SecretKeySpec(ByteArray(32) { (it * 5 + 23).toByte() }, "AES")
        val provider = object : TranslationKeyProvider {
            override fun getKey(create: Boolean): SecretKey = key
        }
        TranslationSettingsRepository(context, provider).save(
            TranslationSettings(azureKey = "azure-secret", deeplKey = "deepl-secret"),
        )
        val healthyDeepl = prefs.getString(TranslationSettingsRepository.ENC_DEEPL_KEY, "")
        prefs.edit().putString(TranslationSettingsRepository.ENC_AZURE_KEY, "not valid JSON").commit()

        val broken = TranslationSettingsRepository(context, provider)
        val loaded = broken.load()
        assertTrue(broken.lastLoadKeyError)
        assertEquals("", loaded.azureKey)
        assertEquals("deepl-secret", loaded.deeplKey)
        broken.clearUnreadableKeys()

        assertFalse(prefs.contains(TranslationSettingsRepository.ENC_AZURE_KEY))
        assertEquals(healthyDeepl, prefs.getString(TranslationSettingsRepository.ENC_DEEPL_KEY, ""))
        val recovered = TranslationSettingsRepository(context, provider)
        assertEquals("", recovered.load().azureKey)
        assertEquals("deepl-secret", recovered.load().deeplKey)
        assertFalse(recovered.lastLoadKeyError)
    }

    @Test
    fun translationSettingsRetriesWholeBatchOnlyForPermanentlyInvalidatedKey() {
        context.getSharedPreferences("translation_settings", Context.MODE_PRIVATE).edit().clear().commit()
        val replacementKey = SecretKeySpec(ByteArray(32) { (it * 9 + 1).toByte() }, "AES")
        var requests = 0
        var resets = 0
        val provider = object : TranslationKeyProvider {
            override fun getKey(create: Boolean): SecretKey {
                requests++
                if (requests == 1) throw KeyPermanentlyInvalidatedException("invalidated")
                return replacementKey
            }
            override fun resetKey() { resets++ }
        }
        TranslationSettingsRepository(context, provider).save(
            TranslationSettings(azureKey = "azure-new", deeplKey = "deepl-new", libreKey = "libre-new"),
        )
        assertEquals(2, requests)
        assertEquals(1, resets)
        val reloaded = TranslationSettingsRepository(context, provider).load()
        assertEquals("azure-new", reloaded.azureKey)
        assertEquals("deepl-new", reloaded.deeplKey)
        assertEquals("libre-new", reloaded.libreKey)

        // Wrapped KeyPermanentlyInvalidatedException inside UnrecoverableKeyException also resets cleanly.
        var wrappedCalls = 0
        var wrappedResets = 0
        val wrappedProvider = object : TranslationKeyProvider {
            override fun getKey(create: Boolean): SecretKey {
                wrappedCalls++
                if (wrappedCalls == 1) {
                    throw java.security.UnrecoverableKeyException("invalidated").apply {
                        initCause(KeyPermanentlyInvalidatedException("biometric/keystore invalidated"))
                    }
                }
                return replacementKey
            }
            override fun resetKey() { wrappedResets++ }
        }
        TranslationSettingsRepository(context, wrappedProvider).save(
            TranslationSettings(azureKey = "azure-wrapped"),
        )
        assertEquals(2, wrappedCalls)
        assertEquals(1, wrappedResets)

        // Plain UnrecoverableKeyException without permanent/corrupted cause must NOT delete the shared key.
        var transientResets = 0
        val transientProvider = object : TranslationKeyProvider {
            override fun getKey(create: Boolean): SecretKey = throw java.security.UnrecoverableKeyException("transient daemon error")
            override fun resetKey() { transientResets++ }
        }
        assertTrue(runCatching {
            TranslationSettingsRepository(context, transientProvider).save(TranslationSettings(azureKey = "x"))
        }.isFailure)
        assertEquals(0, transientResets)
    }

    @Test
    fun clearUnpinnedTabsWithOnlyIdsClearsSubsetAndPreservesPinnedAndUnmatched() {
        val manager = TabManager()
        try {
            val pinnedMatch = manager.currentTab!!.id
            manager.currentTab!!.url = "https://docs.example/pinned"
            val unpinnedMatch = manager.createTab("https://docs.example/temp")
            val otherUnpinned = manager.createTab("https://news.example/home")
            assertTrue(manager.setPinned(0, true))

            val removed = manager.clearUnpinnedTabs(setOf(pinnedMatch, unpinnedMatch))
            assertEquals(listOf(unpinnedMatch), removed)
            assertEquals(listOf(pinnedMatch, otherUnpinned), manager.tabs.map { it.id })

            // Clearing all remaining unpinned tabs when none are pinned creates a fresh blank tab.
            assertTrue(manager.setPinned(0, false))
            val removedAll = manager.clearUnpinnedTabs(setOf(pinnedMatch, otherUnpinned))
            assertEquals(listOf(pinnedMatch, otherUnpinned), removedAll)
            assertEquals(1, manager.count)
            assertEquals("", manager.currentTab!!.url)
        } finally {
            manager.cleanup()
        }
    }

    @Test
    @Config(sdk = [29])
    fun restoreLanguageReturnsFalseOnApi29() {
        val migration = com.purebrowser.backup.BrowserMigration(
            library = com.purebrowser.backup.LibrarySnapshot(emptyList(), 0L),
            shortcuts = JSONArray(),
            scripts = emptyList(),
            reader = com.purebrowser.reader.ReaderStyle(),
            translation = TranslationSettings(),
            tabs = JSONObject().put("tabs", JSONArray()).put("current", 0),
            downloads = JSONArray(),
            hints = emptyMap(),
            language = "zh-CN",
            filterPayloads = com.purebrowser.filter.FilterSnapshots(emptyMap()),
        )
        assertFalse(com.purebrowser.backup.BrowserMigrationCodec.restoreLanguage(context, migration))
    }

    @Test
    fun benchmarkDownloadMetadataStoreColdLoad() {
        for (count in listOf(1_000, 10_000)) {
            val prefs = context.getSharedPreferences("dl_bench_$count", Context.MODE_PRIVATE)
            val entries = JSONArray()
            for (i in 1..count) {
                entries.put(
                    JSONObject()
                        .put("version", 1)
                        .put("id", -i.toLong())
                        .put("backend", "LOCAL")
                        .put("url", "https://cdn.example/files/archive-$i.zip")
                        .put("filename", "archive-$i.zip")
                        .put("mimeType", "application/zip")
                        .put("status", "COMPLETED")
                        .put("identity", "normal")
                        .put("timestamp", 1_700_000_000_000L + i)
                        .put("totalBytes", 1_048_576L)
                        .put("downloadedBytes", 1_048_576L)
                        .put("destinationLabel", "Download"),
                )
            }
            prefs.edit().putString("entries", entries.toString()).commit()
            val store = DownloadMetadataStore(prefs)
            val startNs = System.nanoTime()
            val restored = store.load()
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
            println("BENCHMARK DownloadMetadataStore.load($count): ${"%.2f".format(elapsedMs)} ms (entries=${restored.entries.size})")
            assertEquals(count, restored.entries.size)
        }
    }
}
