package com.purebrowser.data

import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// BookmarkHtml loads the URL JNI library; use the same sandbox as its parser tests.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BookmarkHtmlTest {
    @Test fun longUnicodeUrlsSurviveExportAndNativeImport() {
        val prefix = "https://example.test/"
        val urls = listOf(
            prefix + "中".repeat(3_000),
            prefix + "😀".repeat(3_000),
            prefix + "中".repeat(8_192 - prefix.length),
            prefix + "😀".repeat((8_192 - prefix.length) / 2),
        )
        val rows = urls.mapIndexed { index, url ->
            Bookmark(title = "Bookmark $index", url = url, position = index.toLong())
        }
        val parsed = BookmarkHtml.parse(BookmarkHtml.encode(rows).toString(Charsets.UTF_8))
        assertEquals(urls, parsed.entries.map { it.url })
        assertEquals(0, parsed.skipped)
    }

    @Test fun nativeImportStillSkipsUrlsAboveTheUtf16Limit() {
        val prefix = "https://example.test/"
        val urls = listOf(
            prefix + "a".repeat(8_193 - prefix.length),
            prefix + "中".repeat(8_193 - prefix.length),
            prefix + "😀".repeat((8_192 - prefix.length) / 2 + 1),
        )
        val parsed = BookmarkHtml.parse(urls.joinToString("") { "<A HREF='$it'>Long</A>" })
        assertTrue(parsed.entries.isEmpty())
        assertEquals(urls.size, parsed.skipped)
    }

    @Test fun supplementaryFolderCharactersSurviveTheNativeImportBoundary() {
        val title = "😀".repeat(65)
        val parsed = BookmarkHtml.parse("<DL><H3>$title</H3><DL><A HREF='https://example.test'>Saved</A></DL></DL>")
        val expected = listOf("😀".repeat(64))
        assertEquals(listOf(expected), parsed.folders)
        assertEquals(expected, parsed.entries.single().folderPath)
    }

    @Test
    fun `capped export drops rows instead of failing`() {
        val url = "https://example.test/" + "a".repeat(8_000)
        val rows = List(1_100) { index ->
            Bookmark(
                id = index.toLong(),
                title = "bookmark $index",
                url = url,
                faviconUrl = null,
                createdAt = 0L,
                folderId = 0L,
                position = index.toLong(),
            )
        }
        val result = BookmarkHtml.encodeCapped(rows)
        assertTrue("must report the omitted rows", result.included < rows.size)
        assertTrue(
            "encoded file must stay inside the importer limit",
            result.bytes.size <= BookmarkHtml.MAX_BYTES,
        )
    }

    @Test fun userinfoBackslashUrlIsSkippedWithoutAbortingSiblingBookmarks() {
        val html = """
            <DL>
              <DT><A HREF="https://user\bad@example.test/page">Invalid</A>
              <DT><A HREF="https://valid.example.test/ok">Valid</A>
            </DL>
        """.trimIndent()
        val parsed = BookmarkHtml.parse(html)
        assertEquals(1, parsed.skipped)
        assertEquals(listOf("https://valid.example.test/ok"), parsed.entries.map { it.url })
    }

    @Test fun nulCharactersAreStrippedOnNormalWritesWhileStrictBackupValidationRemains() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val history = HistoryManager(context)
        val bookmarks = BookmarkManager(context)
        try {
            history.clearAll()
            bookmarks.clearAll()
            assertTrue(history.addHistory("News\u0000Title", "https://nul.example/h") > 0)
            assertTrue(bookmarks.addBookmark("Saved\u0000Mark", "https://nul.example/b") > 0)
            assertTrue(bookmarks.addFolder("Work\u0000Dir") > 0)
            assertEquals("NewsTitle", history.getAllHistory().single().title)
            assertEquals("SavedMark", bookmarks.getAllBookmarks().single().title)
            assertEquals("WorkDir", bookmarks.getFolders().single().title)
            // Normal writes pass strict LibraryBackup validation.
            val snapshot = com.purebrowser.backup.LibraryBackup.collectSnapshot(context)
            com.purebrowser.backup.LibraryBackup.validate(snapshot)

            // Format 1/2 import also strips NUL on write so subsequent re-export passes validation.
            history.importHistory(listOf(ImportedHistory("Old\u0000Visit", "https://nul.example/old", 1_700_000_000_000L, 1)))
            assertEquals("OldVisit", history.getAllHistory().first { it.url == "https://nul.example/old" }.title)
            com.purebrowser.backup.LibraryBackup.validate(com.purebrowser.backup.LibraryBackup.collectSnapshot(context))

            // Strict validation still rejects a legacy DB row containing raw NUL without mutating it.
            val db = BrowserDatabase.acquire(context)
            try {
                db.writableDatabase.execSQL(
                    "UPDATE history SET title = ? WHERE url = ?",
                    arrayOf("Raw\u0000Legacy", "https://nul.example/h"),
                )
            } finally {
                BrowserDatabase.release(db)
            }
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                com.purebrowser.backup.LibraryBackup.validate(com.purebrowser.backup.LibraryBackup.collectSnapshot(context))
            }
            assertEquals("Raw\u0000Legacy", history.getAllHistory().first { it.url == "https://nul.example/h" }.title)
        } finally {
            history.close()
            bookmarks.close()
        }
    }
}
