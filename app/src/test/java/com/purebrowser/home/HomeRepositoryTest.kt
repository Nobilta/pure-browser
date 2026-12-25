package com.purebrowser.home

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HomeRepositoryTest {

    private lateinit var context: Context
    private lateinit var repository: HomeRepository

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("browser_settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        File(context.filesDir, "homepage_icons").deleteRecursively()
        File(context.filesDir, "site-icons").deleteRecursively()
        repository = HomeRepository(context)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `automatic homepage and bookmark icons share updates but custom choices are preserved`() {
        val url = "https://one.example/"
        val firstIcon = Bitmap.createBitmap(32, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val visitedIcon = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        try {
            val tile = repository.upsertShortcut("One", url, firstIcon).single()
            assertTrue(repository.usesSiteIcon(url))
            assertFalse(tile.customIcon)
            assertTrue(File(context.filesDir, "homepage_icons").listFiles().orEmpty().isEmpty())
            com.purebrowser.data.SiteIcons.write(context, url, visitedIcon)
            repository.loadSiteIcon(url)!!.let { loaded ->
                try { assertEquals(Color.RED, loaded.getPixel(0, 0)) } finally { loaded.recycle() }
            }
            val updated = repository.loadShortcuts().single()
            assertEquals(Color.RED, updated.icon!!.getPixel(0, 0))
            assertEquals(2, updated.icon.width / updated.icon.height)
            context.cacheDir.deleteRecursively()
            assertEquals(Color.RED, HomeRepository(context).loadShortcuts().single().icon!!.getPixel(0, 0))

            repository.updateShortcut(tile.id, tile.title, url, ShortcutIconChange.Replace(firstIcon))
            com.purebrowser.data.SiteIcons.write(context, url, visitedIcon)
            assertFalse(repository.usesSiteIcon(url))
            assertNull(repository.loadSiteIcon(url))
            assertTrue(repository.loadShortcuts().single().customIcon)
            assertEquals(Color.BLUE, repository.loadShortcuts().single().icon!!.getPixel(0, 0))
            repository.updateShortcut(tile.id, tile.title, url, ShortcutIconChange.UseText)
            assertNull(repository.loadShortcuts().single().icon)
            assertTrue(repository.loadShortcuts().single().customIcon)
            assertNull(repository.loadSiteIcon(url))
            repository.removeShortcut(tile.id)
            assertNull(repository.loadSiteIcon(url))
        } finally { firstIcon.recycle(); visitedIcon.recycle() }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `legacy automatic tile migrates without replacing a newer visited icon`() {
        val url = "https://one.example/"
        val icon = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        try {
            val tile = repository.upsertShortcut("One", url, null).single()
            repository.updateShortcut(tile.id, tile.title, url, ShortcutIconChange.Replace(icon))
            val prefs = context.getSharedPreferences("browser_settings", Context.MODE_PRIVATE)
            val records = org.json.JSONArray(prefs.getString("homepage_shortcuts", null))
            records.getJSONObject(0).put("customIcon", false)
            prefs.edit().putString("homepage_shortcuts", records.toString()).commit()
            icon.eraseColor(Color.RED)
            com.purebrowser.data.SiteIcons.write(context, url, icon)
            assertEquals(Color.RED, repository.loadShortcuts().single().icon!!.getPixel(0, 0))
            assertTrue(File(context.filesDir, "homepage_icons").listFiles().orEmpty().isEmpty())
            assertTrue(repository.exportShortcuts().getJSONObject(0).has("image"))
        } finally { icon.recycle() }
    }

    @Test
    fun `fresh install uses navigation homepage`() {
        val settings = repository.loadSettings()

        assertEquals(HomepageMode.NAVIGATION, settings.mode)
        assertEquals("https://www.bing.com", settings.fixedUrl)
        assertFalse(settings.restoreLastSession)
    }

    @Test
    fun `URL-only import keeps effective mode while legacy fallback still applies`() {
        val prefs = context.getSharedPreferences("browser_settings", Context.MODE_PRIVATE)
        // Fresh install defaults to NAVIGATION even when importing a fixed URL without mode.
        repository.importSettings(null, "https://example.test/", null)
        assertEquals(HomepageMode.NAVIGATION, HomeRepository(context).loadSettings().mode)
        assertEquals("https://example.test/", HomeRepository(context).loadSettings().fixedUrl)

        // Legacy preference without saved mode keeps FIXED_URL and its read-time fallback.
        prefs.edit().clear().putString("homepage", "https://legacy.example/").commit()
        repository.importSettings(null, "https://new.example/", null)
        assertEquals(HomepageMode.FIXED_URL, HomeRepository(context).loadSettings().mode)
        prefs.edit().remove("homepage_mode").commit()
        repository.saveFixedUrl("https://direct-save.example/")
        assertEquals(HomepageMode.FIXED_URL, HomeRepository(context).loadSettings().mode)

        // Explicit mode import overrides and non-URL import leaves mode alone.
        repository.importSettings(HomepageMode.NAVIGATION, "https://nav.example/", null)
        assertEquals(HomepageMode.NAVIGATION, HomeRepository(context).loadSettings().mode)
        repository.importSettings(HomepageMode.FIXED_URL, null, null)
        assertEquals(HomepageMode.FIXED_URL, HomeRepository(context).loadSettings().mode)
        assertEquals("https://nav.example/", HomeRepository(context).loadSettings().fixedUrl)
    }

    @Test
    fun `session restore is explicit persistent and independent of homepage`() {
        repository.saveMode(HomepageMode.FIXED_URL)
        repository.saveFixedUrl("https://example.com/home")
        assertFalse(repository.loadSettings().restoreLastSession)
        repository.saveRestoreLastSession(true)
        assertTrue(HomeRepository(context).loadSettings().restoreLastSession)
        repository.saveRestoreLastSession(false)
        val settings = HomeRepository(context).loadSettings()
        assertFalse(settings.restoreLastSession)
        assertEquals(HomepageMode.FIXED_URL, settings.mode)
        assertEquals("https://example.com/home", settings.fixedUrl)
    }

    @Test
    fun `legacy homepage preference migrates to fixed url mode`() {
        context.getSharedPreferences("browser_settings", Context.MODE_PRIVATE)
            .edit()
            .putString("homepage", "https://legacy.example/start")
            .commit()

        val settings = repository.loadSettings()

        assertEquals(HomepageMode.FIXED_URL, settings.mode)
        assertEquals("https://legacy.example/start", settings.fixedUrl)
    }

    @Test
    fun `shortcut upsert deduplicates by url and preserves position`() {
        val first = repository.upsertShortcut(
            title = "旧标题",
            url = "https://example.com/page",
            favicon = null,
        ).single()
        val second = repository.upsertShortcut(
            title = "新标题",
            url = "https://example.com/page",
            favicon = null,
        ).single()

        assertEquals(first.id, second.id)
        assertEquals(first.createdAt, second.createdAt)
        assertEquals("新标题", second.title)
    }

    @Test
    fun `adding an existing bookmark to the homepage preserves the user's shortcut`() {
        val url = "https://example.com/article"
        val first = repository.upsertShortcut("My shortcut", url, null).single()

        val kept = repository.upsertShortcut("Bookmark title", url, null, keepExisting = true).single()

        assertEquals(first.id, kept.id)
        assertEquals("My shortcut", repository.loadShortcuts().single().title)
    }

    @Test
    fun `remove shortcut does not affect the remaining entries`() {
        val first = repository.upsertShortcut("一", "https://one.example", null).single()
        repository.upsertShortcut("二", "https://two.example", null)

        val remaining = repository.removeShortcut(first.id)

        assertEquals(listOf("https://two.example"), remaining.map { it.url })
    }

    @Test
    fun `non web shortcut is rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            repository.upsertShortcut("电话", "tel:1234", null)
        }
        assertTrue(repository.loadShortcuts().isEmpty())
    }

    @Test
    fun `full dashboard rejects another tile without leaving an icon file`() {
        repeat(24) { index ->
            repository.upsertShortcut(
                title = "站点 $index",
                url = "https://site$index.example",
                favicon = null,
            )
        }
        val iconDirectory = File(context.filesDir, "homepage_icons")
        val beforeFiles = iconDirectory.listFiles().orEmpty().map { it.name }.sorted()
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLUE)
        }

        val result = try {
            repository.upsertShortcut("溢出", "https://overflow.example", bitmap)
        } finally {
            bitmap.recycle()
        }

        assertEquals(24, result.size)
        assertTrue(result.none { it.url == "https://overflow.example" })
        assertEquals(beforeFiles, iconDirectory.listFiles().orEmpty().map { it.name }.sorted())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `legacy icon field with customIcon decodes the stored image`() {
        val prefs = context.getSharedPreferences(HomeRepository.PREFS_NAME, Context.MODE_PRIVATE)
        val iconDirectory = File(context.filesDir, HomeRepository.ICON_DIRECTORY)
        val iconFile = File(iconDirectory, "audit-icon.png")
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        try {
            assertTrue(iconDirectory.isDirectory || iconDirectory.mkdirs())
            bitmap.eraseColor(Color.BLUE)
            iconFile.outputStream().use { output ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            }
            assertTrue(prefs.edit().putString(
                HomeRepository.KEY_SHORTCUTS,
                """[{"id":"s1","title":"Example","url":"https://example.com","icon":"${iconFile.name}","customIcon":true}]""",
            ).commit())

            val loaded = HomeRepository(context).loadShortcuts()
            assertEquals(1, loaded.size)
            assertEquals("https://example.com", loaded.single().url)
            assertTrue(loaded.single().customIcon)
            val decoded = loaded.single().icon
            try {
                assertNotNull("The production icon field must resolve to a decoded image", decoded)
                assertEquals(2, decoded!!.width)
                assertEquals(2, decoded.height)
                assertEquals(Color.BLUE, decoded.getPixel(0, 0))
            } finally {
                decoded?.recycle()
            }
        } finally {
            bitmap.recycle()
            iconFile.delete()
        }
    }

    @Test
    fun `editing URL keeps identity timestamp position and does not create a second tile`() {
        val first = repository.upsertShortcut("First", "https://one.example", null).single()
        repository.upsertShortcut("Second", "https://two.example", null)

        assertEquals(ShortcutSaveResult.SAVED,
            repository.updateShortcut(first.id, " Renamed ", "changed.example/page", ShortcutIconChange.Keep))

        val loaded = HomeRepository(context).loadShortcuts()
        assertEquals(2, loaded.size)
        assertEquals(first.id, loaded.first().id)
        assertEquals(first.createdAt, loaded.first().createdAt)
        assertEquals("Renamed", loaded.first().title)
        assertEquals("https://changed.example/page", loaded.first().url)
        assertEquals("Second", loaded.last().title)
    }

    @Test
    fun `duplicate URL and invalid address leave existing records intact`() {
        val first = repository.upsertShortcut("First", "https://one.example", null).single()
        val before = repository.upsertShortcut("Second", "https://two.example", null)

        assertEquals(ShortcutSaveResult.DUPLICATE_URL,
            repository.updateShortcut(first.id, "Changed", "two.example", ShortcutIconChange.UseText))
        for (url in listOf("hello world", "javascript:alert(1)", "content://local/image", "https://", "tel:1234")) {
            assertEquals(ShortcutSaveResult.INVALID_URL,
                repository.updateShortcut(first.id, "Changed", url, ShortcutIconChange.UseText))
        }
        assertEquals(before, repository.loadShortcuts())
    }

    @Test
    fun `editing a removed tile cannot recreate it`() {
        val first = repository.upsertShortcut("First", "https://one.example", null).single()
        repository.removeShortcut(first.id)
        assertEquals(ShortcutSaveResult.NOT_FOUND,
            repository.updateShortcut(first.id, "Changed", first.url, ShortcutIconChange.Keep))
        assertTrue(repository.loadShortcuts().isEmpty())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `custom image is bounded persistent and protected from later favicon updates`() {
        val first = repository.upsertShortcut("First", "https://one.example", null).single()
        val custom = Bitmap.createBitmap(1200, 600, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        assertEquals(ShortcutSaveResult.SAVED,
            repository.updateShortcut(first.id, first.title, first.url, ShortcutIconChange.Replace(custom)))
        custom.recycle()
        val icon = HomeRepository(context).loadShortcuts().single().icon
        assertNotNull(icon)
        assertEquals(96, icon!!.width)
        assertEquals(48, icon.height)
        assertEquals(Color.RED, icon.getPixel(0, 0))

        val siteIcon = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val updated = repository.upsertShortcut("First", first.url, siteIcon).single()
        assertEquals(Color.RED, updated.icon!!.getPixel(0, 0))
        siteIcon.recycle()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `text icon removes saved image and survives bookmarking again`() {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val first = repository.upsertShortcut("First", "https://one.example", bitmap).single()
        assertNotNull(first.icon)
        assertEquals(ShortcutSaveResult.SAVED,
            repository.updateShortcut(first.id, "Updated", first.url, ShortcutIconChange.UseText))
        assertNull(HomeRepository(context).loadShortcuts().single().icon)
        assertTrue(File(context.filesDir, "homepage_icons").listFiles().orEmpty().isEmpty())
        assertNull(repository.upsertShortcut("Updated", first.url, bitmap).single().icon)
        bitmap.recycle()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `unwritable replacement preserves the old image and metadata`() {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val first = repository.upsertShortcut("First", "https://one.example", bitmap).single()
        assertEquals(ShortcutSaveResult.SAVED,
            repository.updateShortcut(first.id, first.title, first.url, ShortcutIconChange.Replace(bitmap)))
        val temporary = File(context.filesDir, "homepage_icons/${first.id}.tmp")
        assertTrue(temporary.mkdir())
        assertEquals(ShortcutSaveResult.ICON_ERROR,
            repository.updateShortcut(first.id, "Changed", "https://changed.example", ShortcutIconChange.Replace(bitmap)))
        val loaded = HomeRepository(context).loadShortcuts().single()
        assertEquals(first.title, loaded.title)
        assertEquals(first.url, loaded.url)
        assertEquals(Color.BLUE, loaded.icon!!.getPixel(0, 0))
        bitmap.recycle()
    }

    @Test
    fun `failed image validation prevents partial title and URL updates`() {
        val first = repository.upsertShortcut("First", "https://one.example", null).single()
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { recycle() }
        assertEquals(ShortcutSaveResult.ICON_ERROR,
            repository.updateShortcut(first.id, "Changed", "https://changed.example", ShortcutIconChange.Replace(bitmap)))
        assertEquals(first, repository.loadShortcuts().single())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `failed metadata commit keeps the original values and image for every icon choice`() {
        val original = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val replacement = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val first = repository.upsertShortcut("First", "https://one.example", original).single()
        val prefs = context.getSharedPreferences("browser_settings", Context.MODE_PRIVATE)
        val before = prefs.getString("homepage_shortcuts", null)
        val directory = File(context.filesDir, "homepage_icons")
        val beforeFiles = directory.listFiles().orEmpty().map { it.name }.sorted()

        for (change in listOf(ShortcutIconChange.Keep, ShortcutIconChange.Replace(replacement), ShortcutIconChange.UseText)) {
            assertEquals(ShortcutSaveResult.FAILED,
                failingCommitRepository().updateShortcut(first.id, "Changed", "https://changed.example", change))
            assertEquals(before, prefs.getString("homepage_shortcuts", null))
            assertEquals(beforeFiles, directory.listFiles().orEmpty().map { it.name }.sorted())
            val loaded = HomeRepository(context).loadShortcuts().single()
            assertEquals(first.title, loaded.title)
            assertEquals(first.url, loaded.url)
            assertEquals(Color.BLUE, loaded.icon!!.getPixel(0, 0))
        }
        assertEquals(ShortcutSaveResult.SAVED,
            repository.updateShortcut(first.id, "Changed", first.url, ShortcutIconChange.Replace(replacement)))
        assertEquals(Color.RED, HomeRepository(context).loadShortcuts().single().icon!!.getPixel(0, 0))
        assertEquals(1, directory.listFiles().orEmpty().size)
        original.recycle()
        replacement.recycle()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `failed removal retains both the record and its image`() {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val first = repository.upsertShortcut("First", "https://one.example", bitmap).single()

        assertThrows(IOException::class.java) { failingCommitRepository().removeShortcut(first.id) }

        val loaded = HomeRepository(context).loadShortcuts().single()
        assertEquals(first.id, loaded.id)
        assertEquals(Color.BLUE, loaded.icon!!.getPixel(0, 0))
        assertTrue(File(context.filesDir, "homepage_icons").listFiles().orEmpty().isEmpty())
        assertEquals(1, File(context.filesDir, "site-icons").listFiles().orEmpty().size)
        bitmap.recycle()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `failed bookmark upsert cleans the new image and leaves existing shortcuts intact`() {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val first = repository.upsertShortcut("First", "https://one.example", bitmap).single()
        val prefs = context.getSharedPreferences("browser_settings", Context.MODE_PRIVATE)
        val before = prefs.getString("homepage_shortcuts", null)
        val directory = File(context.filesDir, "homepage_icons")
        val beforeFiles = directory.listFiles().orEmpty().map { it.name }.sorted()

        for (url in listOf(first.url, "https://new.example")) {
            assertThrows(IOException::class.java) { failingCommitRepository().upsertShortcut("Changed", url, bitmap) }
            assertEquals(before, prefs.getString("homepage_shortcuts", null))
            assertEquals(beforeFiles, directory.listFiles().orEmpty().map { it.name }.sorted())
            assertEquals(Color.BLUE, HomeRepository(context).loadShortcuts().single().icon!!.getPixel(0, 0))
        }
        bitmap.recycle()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `successful image replacement removes superseded files`() {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val first = repository.upsertShortcut("First", "https://one.example", bitmap).single()
        val directory = File(context.filesDir, "homepage_icons")
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        assertEquals(ShortcutSaveResult.SAVED,
            repository.updateShortcut(first.id, first.title, first.url, ShortcutIconChange.Replace(bitmap)))
        val initialFile = directory.listFiles()!!.single()
        repository.updateShortcut(first.id, first.title, first.url, ShortcutIconChange.Replace(bitmap))
        assertFalse(initialFile.exists())
        val previousFile = directory.listFiles()!!.single()

        assertEquals(ShortcutSaveResult.SAVED,
            repository.updateShortcut(first.id, first.title, first.url, ShortcutIconChange.Replace(bitmap)))
        assertFalse(previousFile.exists())
        assertEquals(1, directory.listFiles().orEmpty().size)

        repository.removeShortcut(first.id)
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        bitmap.recycle()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `import and edit through separate repositories preserve imported shortcuts and icons`() {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val first = repository.upsertShortcut("Original", "https://one.example", bitmap).single()
        assertEquals(ShortcutSaveResult.SAVED,
            repository.updateShortcut(first.id, first.title, first.url, ShortcutIconChange.Replace(bitmap)))
        val oldIcon = File(context.filesDir, "homepage_icons").listFiles()!!.single()
        val imported = repository.exportShortcuts().apply {
            getJSONObject(0).put("title", "Imported")
            put(JSONObject().put("id", "imported-shortcut").put("title", "Second")
                .put("url", "https://two.example").put("createdAt", 1L).put("customIcon", false))
        }
        val atImportCommit = CountDownLatch(1)
        val releaseImport = CountDownLatch(1)
        val editStarted = CountDownLatch(1)
        val actual = context.getSharedPreferences("browser_settings", Context.MODE_PRIVATE)
        val paused = object : SharedPreferences by actual {
            override fun edit(): SharedPreferences.Editor {
                val editor = actual.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        editor.putString(key, value)
                        return this
                    }

                    override fun commit(): Boolean {
                        atImportCommit.countDown()
                        check(releaseImport.await(5, TimeUnit.SECONDS))
                        return editor.commit()
                    }
                }
            }
        }
        val importer = HomeRepository(object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = paused
        })
        val workers = Executors.newFixedThreadPool(2)
        try {
            val importing = workers.submit { importer.importShortcuts(imported) }
            assertTrue(atImportCommit.await(5, TimeUnit.SECONDS))
            val editing = workers.submit<ShortcutSaveResult> {
                editStarted.countDown()
                repository.updateShortcut(first.id, "Edited", first.url, ShortcutIconChange.Keep)
            }
            assertTrue(editStarted.await(5, TimeUnit.SECONDS))
            // Without serialization this edit finishes against the old list while the import
            // is paused. Otherwise it waits and edits the newly imported list after release.
            try { editing.get(1, TimeUnit.SECONDS) } catch (_: TimeoutException) { }
            releaseImport.countDown()
            importing.get(5, TimeUnit.SECONDS)
            assertEquals(ShortcutSaveResult.SAVED, editing.get(5, TimeUnit.SECONDS))

            val loaded = HomeRepository(context).loadShortcuts()
            assertEquals(listOf("Edited", "Second"), loaded.map { it.title })
            assertEquals(listOf(first.url, "https://two.example"), loaded.map { it.url })
            assertEquals(Color.BLUE, loaded.first().icon!!.getPixel(0, 0))
            assertFalse(oldIcon.exists())
            assertEquals(1, File(context.filesDir, "homepage_icons").listFiles().orEmpty().size)
        } finally {
            releaseImport.countDown()
            workers.shutdownNow()
            workers.awaitTermination(5, TimeUnit.SECONDS)
            bitmap.recycle()
        }
    }

    @Test
    fun `shortcut edits reject oversized metadata without replacing readable shortcuts`() {
        val shortcuts = (0 until HomeRepository.MAX_SHORTCUTS).map { index ->
            repository.upsertShortcut("Page $index", "https://example.com/$index", null).last()
        }
        val prefs = context.getSharedPreferences("browser_settings", Context.MODE_PRIVATE)
        val urls = shortcuts.map { it.url }.toMutableList()
        var rejected = false
        shortcuts.forEachIndexed { index, shortcut ->
            // Every address fits the editor's 8192-character input limit. Android JSON
            // escapes path separators, so the stored list is larger than the input sum.
            val url = "https://example.com/" + "a/".repeat(4080) + "?page=$index"
            assertTrue(url.length <= 8192)
            val previous = prefs.getString("homepage_shortcuts", null)
            when (val result = repository.updateShortcut(shortcut.id, shortcut.title, url, ShortcutIconChange.Keep)) {
                ShortcutSaveResult.SAVED -> urls[index] = url
                else -> {
                    assertEquals(ShortcutSaveResult.FAILED, result)
                    rejected = true
                    assertEquals(previous, prefs.getString("homepage_shortcuts", null))
                }
            }
            assertEquals(urls, HomeRepository(context).loadShortcuts().map { it.url })
        }
        assertTrue("The accepted URLs must reach the stored JSON budget", rejected)
    }

    @Test
    fun `adding a shortcut beyond the JSON budget preserves the saved list`() {
        val prefs = context.getSharedPreferences("browser_settings", Context.MODE_PRIVATE)
        val urls = mutableListOf<String>()
        var rejected = false
        for (index in 0 until HomeRepository.MAX_SHORTCUTS) {
            val url = "https://example.com/" + "a/".repeat(4080) + "?page=$index"
            assertTrue(url.length <= 8192)
            val previous = prefs.getString("homepage_shortcuts", null)
            try {
                repository.upsertShortcut("Page $index", url, null)
                urls += url
            } catch (_: IOException) {
                rejected = true
                assertEquals(previous, prefs.getString("homepage_shortcuts", null))
            }
            assertEquals(urls, HomeRepository(context).loadShortcuts().map { it.url })
        }
        assertTrue("The accepted URLs must reach the stored JSON budget", rejected)
    }

    @Test
    fun `shortcut url limit matches backup validation without truncating legacy stored urls`() {
        val prefix = "https://limit.example/"
        val exact = prefix + "a".repeat(HomeRepository.MAX_URL_LENGTH - prefix.length)
        val tooLong = exact + "b"
        assertEquals(8_192, exact.length)
        assertEquals(8_193, tooLong.length)

        val saved = repository.upsertShortcut("Exact", exact, null)
        assertEquals(listOf(exact), saved.map { it.url })
        assertThrows(IllegalArgumentException::class.java) {
            repository.upsertShortcut("TooLong", tooLong, null)
        }
        assertEquals(
            ShortcutSaveResult.INVALID_URL,
            repository.updateShortcut(saved.single().id, "TooLong", tooLong, ShortcutIconChange.Keep),
        )

        // Legacy stored >8192 URL is read back intact without silent truncation.
        val legacy = org.json.JSONArray().put(
            org.json.JSONObject()
                .put("id", "legacy-long")
                .put("title", "Legacy")
                .put("url", tooLong)
                .put("icon", org.json.JSONObject.NULL)
                .put("createdAt", 1000L)
                .put("customIcon", false),
        )
        context.getSharedPreferences(HomeRepository.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(HomeRepository.KEY_SHORTCUTS, legacy.toString()).commit()
        assertEquals(tooLong, repository.loadShortcuts().single().url)
    }

    /** A real commit updates the map before reporting failure, just like Android on a disk error. */
    private fun failingCommitRepository(): HomeRepository {
        val actual = context.getSharedPreferences("browser_settings", Context.MODE_PRIVATE)
        val failing = object : SharedPreferences by actual {
            var failNextCommit = true

            override fun edit(): SharedPreferences.Editor {
                val editor = actual.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        editor.putString(key, value)
                        return this
                    }

                    override fun commit(): Boolean {
                        val committed = editor.commit()
                        if (!failNextCommit) return committed
                        failNextCommit = false
                        return false
                    }
                }
            }
        }
        return HomeRepository(object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = failing
        })
    }
}
