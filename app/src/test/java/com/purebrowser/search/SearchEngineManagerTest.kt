package com.purebrowser.search

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Bounds and persistence tests for user-supplied search engine templates. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SearchEngineManagerTest {
    @Test fun importRejectsNamesThatCollideAfterTrimming() {
        val custom = SearchEngine.BING.copy(id = "custom_bing", name = " Bing ", isCustom = true)
        assertFalse(SearchEngineManager.isValidCustomEngineList(SearchEngineKind.WEB, listOf(custom)))
        assertFalse(SearchEngineManager.isValidCustomEngineList(SearchEngineKind.WEB,
            listOf(custom.copy(name = " Site "), custom.copy(id = "custom_site", name = "Site"))))
    }


    private lateinit var manager: SearchEngineManager

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("search_engines", 0).edit().clear().commit()
        manager = SearchEngineManager(context)
    }

    @Test
    fun `valid custom engine is persisted and can be selected`() {
        val added = manager.addCustomEngine("  Site  ", "https://search.example/?q=%s")

        assertEquals("Site", added.name)
        assertTrue(added.isCustom)
        assertEquals(added, manager.getEngineById(added.id))

        manager.setCurrentEngine(added)
        assertEquals(added.id, manager.getCurrentEngine().id)
    }

    @Test
    fun `invalid templates are rejected before persistence`() {
        val invalid = listOf(
            "",
            "search.example/?q=%s",
            "javascript:alert(1)?q=%s",
            "https://search.example/?q=%s&x={query}",
            "https://search.example/?q=%%s",
            "https://search.example/?q={{query}}",
            "https://search.example/?q={query}}",
            "https://search.example/?q=%s%s",
            "https://search.example/?q=query",
            "https://search.example/?q=%s and-more",
        )
        invalid.forEach { template ->
            try {
                manager.addCustomEngine("engine-${template.hashCode()}", template)
                throw AssertionError("accepted invalid template: $template")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
        assertEquals(SearchEngine.BUILTIN_ENGINES.size, manager.getAvailableEngines().size)
    }

    @Test
    fun `duplicate names and excessive engines are bounded`() {
        manager.addCustomEngine("One", "https://search.example/1?q=%s")
        try {
            manager.addCustomEngine(" one ", "https://search.example/2?q=%s")
            throw AssertionError("duplicate name accepted")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        repeat(11) { index ->
            manager.addCustomEngine("Engine $index", "https://search.example/$index?q=%s")
        }
        assertEquals(SearchEngine.BUILTIN_ENGINES.size + 12, manager.getAvailableEngines().size)
        try {
            manager.addCustomEngine("Overflow", "https://search.example/overflow?q=%s")
            throw AssertionError("engine cap not enforced")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun welcomeDefaultsToBingAndPreservesSelections() {
        manager.initializeWelcomeEngine()
        assertEquals(SearchEngine.BING, manager.getCurrentEngine())
        manager.setCurrentEngine(SearchEngine.BAIDU)
        manager.initializeWelcomeEngine()
        assertEquals(SearchEngine.BAIDU, manager.getCurrentEngine())
    }

    @Test
    fun `legacy prefs without current_engine_id fall back to an available engine`() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("search_engines", 0)
        prefs.edit().clear().putString("custom_engines", "[]").commit()
        val legacyManager = SearchEngineManager(context)
        val current = legacyManager.getCurrentEngine()
        assertTrue(current.id.isNotBlank())
        assertEquals(current, legacyManager.getEngineById(current.id))
        assertFalse("Reading the fallback must not invent a persisted selection", prefs.contains("current_engine_id"))
    }

    @Test
    fun `unknown selected id is removed and falls back to builtin`() {
        manager.setCurrentEngineById("not-a-real-engine")
        assertEquals(SearchEngine.BAIDU.id, manager.getCurrentEngine().id)

        val prefs = RuntimeEnvironment.getApplication()
            .getSharedPreferences("search_engines", 0)
        assertFalse(prefs.contains("current_engine_id"))
    }

    @Test
    fun `optional suggest template round-trips and invalid ones are rejected`() {
        val withSuggest = manager.addCustomEngine(
            "Suggested", "https://search.example/?q=%s",
            "https://search.example/suggest?q={query}",
        )
        assertEquals("https://search.example/suggest?q={query}", withSuggest.suggestUrl)

        // A new manager instance re-reads the persisted JSON, including the suggest URL.
        val reloaded = SearchEngineManager(RuntimeEnvironment.getApplication())
            .getEngineById(withSuggest.id)
        assertEquals(withSuggest, reloaded)

        // Blank means "no suggestions", which is always allowed.
        val withoutSuggest = manager.addCustomEngine("Plain", "https://search.example/p?q=%s", "  ")
        assertEquals(null, withoutSuggest.suggestUrl)

        val invalidSuggests = listOf(
            "http://search.example/suggest?q={query}",       // not HTTPS
            "https://search.example/suggest",                // no placeholder
            "https://search.example/s?q={query}&r={query}",  // two placeholders
            "https:///suggest?q={query}",                    // no host
        )
        invalidSuggests.forEach { suggest ->
            try {
                manager.addCustomEngine("engine-${suggest.hashCode()}", "https://search.example/x?q=%s", suggest)
                throw AssertionError("accepted invalid suggest template: $suggest")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }
    @Test
    fun `stored custom list distinguishes real empty from skipped duplicates and over-limit entries`() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("search_engines", Context.MODE_PRIVATE)
        fun customIds() = manager.getAvailableEngines().filter { it.isCustom }.map { it.id }

        // Absent preference and a real empty JSON array are genuine empty lists.
        assertTrue(customIds().isEmpty())
        assertFalse(manager.loadFailed)
        prefs.edit().putString("custom_engines", "[]").commit()
        assertTrue(customIds().isEmpty())
        assertFalse(manager.loadFailed)

        val validOne = """{"id":"custom_a","name":"Alpha","url":"https://a.example/?q={query}"}"""
        val validTwo = """{"id":"custom_b","name":"Beta","url":"https://b.example/?q={query}"}"""
        prefs.edit().putString("custom_engines", "[$validOne,$validTwo]").commit()
        assertEquals(listOf("custom_a", "custom_b"), customIds())
        assertFalse(manager.loadFailed)

        // Mixed valid and invalid: daily display keeps the valid entry, backup read flags the loss.
        val badUrl = """{"id":"custom_bad","name":"BadUrl","url":"javascript:alert(1)?q={query}"}"""
        prefs.edit().putString("custom_engines", "[$validOne,$badUrl]").commit()
        assertEquals(listOf("custom_a"), customIds())
        assertTrue("mixed valid and invalid entries must not look complete", manager.loadFailed)

        // Non-object and missing-field entries mixed in are also skipped, not a clean list.
        prefs.edit().putString("custom_engines", """[$validOne,42,{"name":"NoId","url":"https://c.example/?q={query}"}]""").commit()
        assertEquals(listOf("custom_a"), customIds())
        assertTrue(manager.loadFailed)

        // All invalid must not look like a real empty array.
        prefs.edit().putString("custom_engines", """[{"id":"custom_x","name":"","url":""},"broken"]""").commit()
        assertTrue(customIds().isEmpty())
        assertTrue("all-invalid list must be distinguished from an empty array", manager.loadFailed)

        // Blank string is not a valid JSON array.
        prefs.edit().putString("custom_engines", "").commit()
        assertTrue(customIds().isEmpty())
        assertTrue(manager.loadFailed)

        // Collision with a built-in name (case-insensitive).
        val builtinClash = """{"id":"custom_clash","name":" bing ","url":"https://clash.example/?q={query}"}"""
        prefs.edit().putString("custom_engines", "[$validOne,$builtinClash]").commit()
        assertEquals(listOf("custom_a"), customIds())
        assertTrue(manager.loadFailed)

        // Duplicate custom names with different casing.
        val dupName = """{"id":"custom_dup","name":"ALPHA","url":"https://dup.example/?q={query}"}"""
        prefs.edit().putString("custom_engines", "[$validOne,$dupName]").commit()
        assertEquals(listOf("custom_a"), customIds())
        assertTrue(manager.loadFailed)

        // Over-limit: 12 valid entries fit, a 13th entry is dropped and must be flagged.
        val twelve = (0 until 12).joinToString(",") { """{"id":"custom_e$it","name":"Engine $it","url":"https://e$it.example/?q={query}"}""" }
        prefs.edit().putString("custom_engines", "[$twelve]").commit()
        assertEquals(12, customIds().size)
        assertFalse(manager.loadFailed)
        val extra = """{"id":"custom_extra","name":"Extra","url":"https://extra.example/?q={query}"}"""
        prefs.edit().putString("custom_engines", "[$twelve,$extra]").commit()
        assertEquals(12, customIds().size)
        assertTrue("over-limit list dropping extra entries must not look complete", manager.loadFailed)

        // Image kind tracks its own custom_image_engines store independently.
        prefs.edit().putString("custom_image_engines", "[]").commit()
        val images = SearchEngineManager(RuntimeEnvironment.getApplication(), SearchEngineKind.IMAGE)
        assertTrue(images.getAvailableEngines().filter { it.isCustom }.isEmpty())
        assertFalse(images.loadFailed)
        prefs.edit().putString("custom_image_engines", """[{"id":"custom_img","name":"Img","url":"https://img.example/?url={imageUrl}"},null]""").commit()
        assertEquals(listOf("custom_img"), images.getAvailableEngines().filter { it.isCustom }.map { it.id })
        assertTrue(images.loadFailed)
    }

    @Test fun addingEnginesCannotWriteAnUnreadableAggregate() {
        val manager = SearchEngineManager(org.robolectric.RuntimeEnvironment.getApplication())
        val template = "https://example.com/?q={query}&x=" + "\"".repeat(1990)
        var accepted = 0
        repeat(12) { index ->
            val before = manager.getAvailableEngines()
            try {
                manager.addCustomEngine("Size $index", template, template)
                accepted++
            } catch (_: IllegalArgumentException) {
                assertEquals(before, manager.getAvailableEngines())
            }
        }
        assertTrue(accepted in 1..11)
        assertEquals(accepted, manager.getAvailableEngines().count { it.isCustom })
    }


    @Test
    fun `metaso is a built-in engine with an encoded query template`() {
        val metaso = SearchEngine.BUILTIN_ENGINES.single { it.id == "metaso" }
        assertEquals("https://metaso.cn/?q=%E4%B8%AD%E6%96%87", metaso.buildSearchUrl("中文"))
    }
    @Test
    fun `image selection and custom templates persist independently of web search`() {
        val context = RuntimeEnvironment.getApplication()
        val images = SearchEngineManager(context, SearchEngineKind.IMAGE)
        assertEquals(SearchEngine.IMAGE_BING, images.getCurrentEngine())
        manager.setCurrentEngine(SearchEngine.GOOGLE)
        val custom = images.addCustomEngine("Images", "https://images.example/search?url={imageUrl}")
        images.setCurrentEngine(custom)
        val reloaded = SearchEngineManager(context, SearchEngineKind.IMAGE)
        assertEquals(custom, reloaded.getCurrentEngine())
        assertEquals(SearchEngine.GOOGLE, manager.getCurrentEngine())
        assertEquals(SearchEngine.BUILTIN_ENGINES, manager.getAvailableEngines())
        val imageUrl = "https://cdn.example/猫.png?token=a+b&size=2#crop"
        assertEquals(imageUrl, android.net.Uri.parse(custom.buildSearchUrl(imageUrl)).getQueryParameter("url"))
        images.removeCustomEngine(custom.id)
        assertEquals(SearchEngine.IMAGE_BING, images.getCurrentEngine())
        assertEquals(SearchEngine.GOOGLE, manager.getCurrentEngine())
    }

    @Test
    fun `wrong placeholder and image suggestion URLs are rejected`() {
        val images = SearchEngineManager(RuntimeEnvironment.getApplication(), SearchEngineKind.IMAGE)
        for (template in listOf("https://example.com/?url={query}",
            "https://example.com/?url={imageUrl}&again=%s", "javascript:{imageUrl}")) {
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                images.addCustomEngine("Images", template)
            }
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            images.addCustomEngine("Images", "https://example.com/?url={imageUrl}",
                "https://example.com/suggest?q=%s")
        }
    }

    @Test
    fun `invalid image import does not partially change web settings`() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            manager.importSettings(emptyList(), SearchEngine.GOOGLE.id, emptyList(), "missing")
        }
        assertEquals(SearchEngine.BAIDU, manager.getCurrentEngine())
    }

    @Test
    fun `import and edits across both search kinds preserve lists and selected engines`() {
        val context = RuntimeEnvironment.getApplication()
        val images = SearchEngineManager(context, SearchEngineKind.IMAGE)
        val original = manager.addCustomEngine("Original", "https://original.example/?q=%s")
        val originalImage = images.addCustomEngine("Original image", "https://original.example/?image=%s")
        manager.setCurrentEngine(original)
        images.setCurrentEngine(originalImage)
        val imported = original.copy(id = "custom_imported", name = "Imported")
        val importedImage = originalImage.copy(id = "custom_imported_image", name = "Imported image")
        val atImportCommit = CountDownLatch(1)
        val releaseImport = CountDownLatch(1)
        val editStarted = CountDownLatch(1)
        val importer = SearchEngineManager(pausedWriteContext(context, beforeCommit = {
            atImportCommit.countDown()
            check(releaseImport.await(5, TimeUnit.SECONDS))
        }))
        val workers = Executors.newFixedThreadPool(2)
        try {
            val importing = workers.submit {
                importer.importSettings(listOf(original, imported), original.id,
                    listOf(originalImage, importedImage), originalImage.id)
            }
            assertTrue(atImportCommit.await(5, TimeUnit.SECONDS))
            val editing = workers.submit<SearchEngine> {
                editStarted.countDown()
                images.removeCustomEngine(originalImage.id)
                manager.addCustomEngine("Added", "https://added.example/?q=%s").also(manager::setCurrentEngine)
            }
            assertTrue(editStarted.await(5, TimeUnit.SECONDS))
            // An unprotected edit finishes against the old lists and is then overwritten.
            try { editing.get(1, TimeUnit.SECONDS) } catch (_: TimeoutException) { }
            releaseImport.countDown()
            importing.get(5, TimeUnit.SECONDS)
            val added = editing.get(5, TimeUnit.SECONDS)

            assertEquals(listOf(original, imported, added), manager.getAvailableEngines().filter { it.isCustom })
            assertEquals(listOf(importedImage), images.getAvailableEngines().filter { it.isCustom })
            assertEquals(added, manager.getCurrentEngine())
            assertEquals(SearchEngine.IMAGE_BING, images.getCurrentEngine())
            val prefs = context.getSharedPreferences("search_engines", Context.MODE_PRIVATE)
            assertEquals(added.id, prefs.getString("current_engine_id", null))
            assertEquals(SearchEngine.IMAGE_BING.id, prefs.getString("current_image_engine_id", null))
        } finally {
            releaseImport.countDown()
            workers.shutdownNow()
            workers.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `import cannot leave a concurrently selected removed engine id dangling`() {
        val context = RuntimeEnvironment.getApplication()
        val images = SearchEngineManager(context, SearchEngineKind.IMAGE)
        val original = images.addCustomEngine("Original image", "https://original.example/?image=%s")
        val atSelectionApply = CountDownLatch(1)
        val releaseSelection = CountDownLatch(1)
        val importStarted = CountDownLatch(1)
        val selector = SearchEngineManager(pausedWriteContext(context, beforeApply = {
            atSelectionApply.countDown()
            check(releaseSelection.await(5, TimeUnit.SECONDS))
        }), SearchEngineKind.IMAGE)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val selecting = workers.submit { selector.setCurrentEngine(original) }
            assertTrue(atSelectionApply.await(5, TimeUnit.SECONDS))
            val importing = workers.submit {
                importStarted.countDown()
                manager.importSettings(null, null, emptyList(), SearchEngine.IMAGE_BING.id)
            }
            assertTrue(importStarted.await(5, TimeUnit.SECONDS))
            try { importing.get(1, TimeUnit.SECONDS) } catch (_: TimeoutException) { }
            releaseSelection.countDown()
            selecting.get(5, TimeUnit.SECONDS)
            importing.get(5, TimeUnit.SECONDS)

            assertTrue(images.getAvailableEngines().none { it.isCustom })
            assertEquals(SearchEngine.IMAGE_BING, images.getCurrentEngine())
            assertEquals(SearchEngine.IMAGE_BING.id,
                context.getSharedPreferences("search_engines", Context.MODE_PRIVATE)
                    .getString("current_image_engine_id", null))
        } finally {
            releaseSelection.countDown()
            workers.shutdownNow()
            workers.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    private fun pausedWriteContext(
        context: Context,
        beforeCommit: () -> Unit = {},
        beforeApply: () -> Unit = {},
    ): Context {
        val actual = context.getSharedPreferences("search_engines", Context.MODE_PRIVATE)
        val paused = object : SharedPreferences by actual {
            override fun edit(): SharedPreferences.Editor {
                val editor = actual.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun commit(): Boolean {
                        beforeCommit()
                        return editor.commit()
                    }

                    override fun apply() {
                        beforeApply()
                        editor.apply()
                    }
                }
            }
        }
        return object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = paused
        }
    }
}
