package com.purebrowser.webdav

import android.app.Application
import com.purebrowser.backup.LibraryBackup
import com.purebrowser.cloud.SyncXbel
import com.purebrowser.data.BookmarkFolders
import com.purebrowser.data.BookmarkManager
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FloccusAndXbelTest {
    @Test
    fun modernEnvelopeDecryptsAndParsesXbelHierarchy() {
        assertTrue(FloccusCrypto.isEnvelope(XBEL_ENVELOPE))
        assertFalse(FloccusCrypto.isEnvelope(XBEL_PLAIN))
        assertEquals(XBEL_PLAIN, FloccusCrypto.decryptEnvelope(PASSPHRASE, XBEL_ENVELOPE))

        val parsed = BookmarkFileParser.parse(
            XBEL_ENVELOPE, format = BookmarkSyncFormat.AUTO, passphrase = PASSPHRASE, fileName = "bookmarks.xbel",
        )
        assertEquals(0, parsed.skipped)
        assertEquals(
            listOf("Example & 测试", "Kotlin", "Floccus"),
            parsed.entries.map { it.title },
        )
        assertEquals(
            listOf("https://example.com/a?x=1&y=2", "https://kotlinlang.org/", "https://floccus.org/"),
            parsed.entries.map { it.url },
        )
        val devPath = listOf("Dev & Tools")
        val moonPath = listOf("Dev & Tools", "子文件夹 🌙")
        assertEquals(listOf(devPath, moonPath), parsed.folders)
        assertEquals(1, parsed.entries[0].folderNumber)
        assertEquals(devPath, parsed.entries[0].folderPath)
        assertEquals(2, parsed.entries[1].folderNumber)
        assertEquals(moonPath, parsed.entries[1].folderPath)
        assertEquals(0, parsed.entries[2].folderNumber)
        assertEquals(emptyList<String>(), parsed.entries[2].folderPath)

        // Confirm folderNumber indexes match BookmarkManager.importBookmarks folder declaration order.
        val manager = BookmarkManager(RuntimeEnvironment.getApplication())
        try {
            assertEquals(3, manager.importBookmarks(parsed.entries, parsed.folders))
            val folders = manager.getFolders()
            assertEquals(2, folders.size)
            val parent = folders.single { it.parentId == 0L }
            val child = folders.single { it.parentId != 0L }
            assertEquals("Dev & Tools", parent.title)
            assertEquals("子文件夹 🌙", child.title)
            assertEquals(parent.id, child.parentId)
            val all = manager.getAllBookmarks()
            assertEquals(0L, all.single { it.title == "Floccus" }.folderId)
            assertEquals(parent.id, all.single { it.title == "Example & 测试" }.folderId)
            assertEquals(child.id, all.single { it.title == "Kotlin" }.folderId)
        } finally {
            manager.close()
        }
    }

    @Test
    fun modernHtmlEnvelopeDecryptsAndParses() {
        val htmlPlain = FloccusCrypto.decryptEnvelope(PASSPHRASE, HTML_ENVELOPE)
        assertTrue(htmlPlain.startsWith("<!DOCTYPE NETSCAPE"))
        val parsed = BookmarkFileParser.parse(
            HTML_ENVELOPE, format = BookmarkSyncFormat.AUTO, passphrase = PASSPHRASE, fileName = "bookmarks.html",
        )
        assertEquals(
            listOf("https://example.com/a?x=1&y=2", "https://kotlinlang.org/", "https://floccus.org/"),
            parsed.entries.map { it.url },
        )
        assertEquals(listOf("Example & 测试", "Kotlin", "Floccus"), parsed.entries.map { it.title })
        assertTrue(parsed.folders.contains(listOf("Dev & Tools")))
        assertTrue(parsed.folders.contains(listOf("Dev & Tools", "子文件夹")))
        assertTrue(parsed.entries[0].folderNumber > 0)
        assertEquals(0, parsed.entries[2].folderNumber)
    }

    @Test
    fun legacyBareBase64DecryptsWithFileSalt() {
        assertEquals(XBEL_PLAIN, FloccusCrypto.decryptLegacy(PASSPHRASE, LEGACY_B64, "bookmarks.xbel"))
        assertEquals(XBEL_PLAIN, FloccusCrypto.decryptBookmarkPayload(LEGACY_B64, PASSPHRASE, "bookmarks.xbel"))
        val parsed = BookmarkFileParser.parse(
            LEGACY_B64, format = BookmarkSyncFormat.XBEL, passphrase = PASSPHRASE, fileName = "/dav/bookmarks.xbel",
        )
        assertEquals(3, parsed.entries.size)
        assertEquals("Floccus", parsed.entries.last().title)

        // Plaintext migration: passing a passphrase on a plaintext file still reads it as plaintext.
        val plaintextMigration = BookmarkFileParser.parse(XBEL_PLAIN, passphrase = PASSPHRASE)
        assertEquals(3, plaintextMigration.entries.size)
    }

    @Test
    fun wrongPassphraseTamperingAndMissingPassphraseFail() {
        assertThrows(FloccusDecryptionException::class.java) {
            FloccusCrypto.decryptEnvelope("wrong-passphrase", XBEL_ENVELOPE)
        }
        assertThrows(FloccusDecryptionException::class.java) {
            FloccusCrypto.decryptLegacy("wrong-passphrase", LEGACY_B64, "bookmarks.xbel")
        }

        val json = JSONObject(XBEL_ENVELOPE)
        val ct = json.getString("ciphertext")
        // Index 4 lies inside the payload bytes (never trailing base64 padding bits).
        val lastDataChar = 4
        val flipped = if (ct[lastDataChar] == 'A') 'B' else 'A'
        val tamperedCt = ct.substring(0, lastDataChar) + flipped + ct.substring(lastDataChar + 1)
        val tampered = JSONObject().put("ciphertext", tamperedCt).put("salt", json.getString("salt")).toString()
        assertThrows(FloccusDecryptionException::class.java) {
            FloccusCrypto.decryptEnvelope(PASSPHRASE, tampered)
        }

        val parseError = assertThrows(BookmarkParseException::class.java) {
            BookmarkFileParser.parse(XBEL_ENVELOPE, passphrase = "wrong-passphrase")
        }
        assertNotNull(parseError.message)
        assertThrows(BookmarkParseException::class.java) {
            BookmarkFileParser.parse(XBEL_ENVELOPE, passphrase = null)
        }
    }

    @Test
    fun xxeAndEntityExpansionAreRejected() {
        val external = """<?xml version="1.0"?>
            <!DOCTYPE xbel [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
            <xbel><bookmark href="https://example.com/"><title>&xxe;</title></bookmark></xbel>"""
        assertThrows(BookmarkParseException::class.java) { BookmarkFileParser.parseXbel(external) }
        assertThrows(BookmarkParseException::class.java) {
            BookmarkFileParser.parse(external, format = BookmarkSyncFormat.XBEL)
        }
        val internal = """<?xml version="1.0"?>
            <!DOCTYPE xbel [<!ENTITY a "1234567890"><!ENTITY b "&a;&a;&a;&a;&a;&a;&a;&a;">]>
            <xbel><bookmark href="https://example.com/"><title>&b;</title></bookmark></xbel>"""
        assertThrows(BookmarkParseException::class.java) { BookmarkFileParser.parseXbel(internal) }
    }

    @Test
    fun temporaryHtmlHostsStayOutOfImportsAndSurviveDesktopEdits() {
        val temporary = "https://temp.LOCAL.pure-browser.invalid:443/file.html"
        val web = "https://site.test/temp.local.pure-browser.invalid"
        val xml = """<xbel><folder id="1"><title>Folder</title>
            <bookmark id="2" href="$temporary"><title>Local page</title></bookmark>
            <bookmark id="3" href="$web"><title>Web</title></bookmark>
            </folder></xbel>"""
        val html = """<DL><DT><H3>Folder</H3><DL>
            <DT><A HREF="$temporary">Local page</A>
            <DT><A HREF="$web">Web</A></DL></DL>"""
        val context = RuntimeEnvironment.getApplication()
        val manager = BookmarkManager(context)
        try {
            for (file in listOf(xml, html)) {
                val parsed = BookmarkFileParser.parse(file)
                assertEquals(1, parsed.skipped)
                assertEquals(listOf(web), parsed.entries.map { it.url })
                assertEquals(1, manager.replaceAllBookmarks(parsed.entries, parsed.folders))
                LibraryBackup.validate(LibraryBackup.collectSnapshot(context))
            }
        } finally { manager.close() }

        val desktop = SyncXbel(xml, emptySet())
        assertEquals(setOf("1"), desktop.protectedParents)
        assertEquals(setOf("2"), desktop.desktopOnlyIds)
        assertEquals(listOf(web), desktop.items.mapNotNull { it.url })
        val edited = desktop.items.map { if (it.id == "3") it.copy(title = "Edited") else it }
        val updated = desktop.write(edited)
        assertTrue(updated.contains(temporary))
        assertTrue(updated.contains("Local page"))
        assertEquals(edited, SyncXbel(updated, emptySet()).items)
    }

    @Test
    fun unknownSubtreesNonHttpUrlsAndLimitsAreHandled() {
        val xml = """<xbel>
            <info><metadata><bookmark href="https://evil.example/"><title>Meta</title></bookmark></metadata></info>
            <desc><bookmark href="https://evil2.example/"><title>Desc</title></bookmark></desc>
            <metadata><folder><title>Fake</title><bookmark href="https://evil3.example/"/></folder></metadata>
            <separator/>
            <folder><title> Real </title>
              <metadata><bookmark href="https://evil4.example/"/></metadata>
              <bookmark href="https://ok.example/"/>
              <bookmark href="https://ok2.example/"><title></title></bookmark>
            </folder>
            <bookmark href="javascript:alert(1)"><title>Bad scheme</title></bookmark>
            <bookmark href="https://root.example/"><title>Root</title></bookmark>
        </xbel>"""
        val parsed = BookmarkFileParser.parse(xml, format = BookmarkSyncFormat.AUTO)
        assertEquals(listOf("https://ok.example/", "https://ok2.example/", "https://root.example/"), parsed.entries.map { it.url })
        assertEquals(listOf("https://ok.example/", "https://ok2.example/"), parsed.entries.take(2).map { it.title })
        assertEquals(1, parsed.skipped)
        assertEquals(listOf(listOf("Real")), parsed.folders)
        assertEquals(1, parsed.entries[0].folderNumber)
        assertEquals(0, parsed.entries[2].folderNumber)

        val longTitle = "长".repeat(BookmarkFolders.MAX_NAME + 20)
        val longTitleParsed = BookmarkFileParser.parseXbel("<xbel><folder><title>$longTitle</title></folder></xbel>")
        assertEquals(BookmarkFolders.MAX_NAME, longTitleParsed.folders[0][0].length)

        val deep = "<xbel>" + "<folder><title>d</title>".repeat(BookmarkFolders.MAX_DEPTH + 1) +
            "</folder>".repeat(BookmarkFolders.MAX_DEPTH + 1) + "</xbel>"
        assertThrows(BookmarkParseException::class.java) { BookmarkFileParser.parseXbel(deep) }

        val manyFolders = buildString {
            append("<xbel>")
            repeat(BookmarkFolders.MAX_FOLDERS + 1) { append("<folder><title>f$it</title></folder>") }
            append("</xbel>")
        }
        assertThrows(BookmarkParseException::class.java) { BookmarkFileParser.parseXbel(manyFolders) }

        val manyBookmarks = buildString {
            append("<xbel>")
            repeat(5_001) { append("<bookmark href=\"https://example.com/$it\"/>") }
            append("</xbel>")
        }
        assertThrows(BookmarkParseException::class.java) { BookmarkFileParser.parseXbel(manyBookmarks) }
    }

    @Test
    fun autoFormatDetectsCommentPrefixedNetscapeHtml() {
        val html = """
            <!-- Exported by browser -->
            <!DOCTYPE NETSCAPE-Bookmark-file-1>
            <META HTTP-EQUIV="Content-Type" CONTENT="text/html; charset=UTF-8">
            <DL><p>
              <DT><A HREF="https://html.example/1">Html One</A>
            </DL><p>
        """.trimIndent()
        val parsed = BookmarkFileParser.parse(html, format = BookmarkSyncFormat.AUTO)
        assertEquals(listOf("https://html.example/1"), parsed.entries.map { it.url })
        assertEquals(listOf("Html One"), parsed.entries.map { it.title })

        // Plaintext migration with passphrase configured also detects comment-prefixed HTML.
        val parsedWithPass = BookmarkFileParser.parse(html, format = BookmarkSyncFormat.AUTO, passphrase = PASSPHRASE)
        assertEquals(listOf("https://html.example/1"), parsedWithPass.entries.map { it.url })
    }

    private companion object {
        const val PASSPHRASE = "pure-browser-floccus-pass"
        val XBEL_PLAIN = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<xbel version=\"1.0\">\n  <folder id=\"1\"><title>Dev &amp; Tools</title>\n    <bookmark id=\"2\" href=\"https://example.com/a?x=1&amp;y=2\"><title>Example &amp; \u6d4b\u8bd5</title></bookmark>\n    <separator/>\n    <folder id=\"3\"><title>\u5b50\u6587\u4ef6\u5939 \ud83c\udf19</title>\n      <bookmark id=\"4\" href=\"https://kotlinlang.org/\"><title>Kotlin</title></bookmark>\n    </folder>\n  </folder>\n  <bookmark id=\"5\" href=\"https://floccus.org/\"><title>Floccus</title></bookmark>\n</xbel>\n"
        val XBEL_ENVELOPE = "{\"ciphertext\":\"GWQ98OMmEQ1JdEygUrcwHrvU35j4wcOXRWxcVQvfOucfAC43nWbqz2EBouesWS89SEfgRpWaDrklD71qwxn2dzy0w/4xkCUR4mq17r+iPGglVzoyg+/LpfDwy+g9vPt9mjKzlV3+ouJVVuWBmktCJeXZlqJ4XeLGe/PJYcB8u/5PIn10Xhmcy0uJdEJGbydQorq8vl3wSXHOqj+8p09faDQEd1QTMm77VqifbXDu2byGOsl+p7mxZPLBForsP/aMgZDc4vVOgb13JgJJEnxW0tBekfEvRYtsaRjZFmTcxXMAzylx7AlrRh3WRIsQjrE0ZuyCN/oOVHQBRqmPDuvVEG89pqZNPuyVXwSJMRGwC0n4Q/Q8JNwdOhZt4cbBjENCiIGM6o3AGoFAYySZqlrSX1XnTIEvUQT7pGuwsFyK68zjNU9L8JJFAp8NSace3tZD42p9eDUdqpz0G3pE8/6q6xAgViO/lVcaSerSyDYnvD45BLJMMur868vZ6qg/sREk06vAw0T60sM6hnUZidod4YcRFodAr/bYIZNvppvJhfraEYNznnP1xS7r4GhnAa6jHeObNstoT5Qywis4E+/4YvdPrwjIazpw0q+JTRpM0WPsp5KlrafMXQfV42e++nwehtCvmibO/+TAuJ+d/JrxR04iWyRek1gqJ7q80/jWONO1cD+IjL48eA==\",\"salt\":\"5c0d91b3fe171293da18f7d85ac8dfeef2e6eded1c797dd7269889a0d844f267268d79f0d03526da6fa2f1699a4c9453fe160bacacd10698557257b2c71a7e4a\"}"
        val HTML_ENVELOPE = "{\"ciphertext\":\"MqbDvVLQMgjuO2dwemZfiNw4fhMkh+tVc8ZctWoQu4amgPKl0FkRhnI5aYLQJZTFnfWHloYvNMWYy3eXslJ+oyF/W9GU3jwpb34SzaamhYBCdYngjMU8F80iKGutnpGv5X2G6DV7LA9A66PEJTCMwzcO0I7mG67IJBwHy3f+DBnsZ2BzQ/4B4yV8WI6Xz9JZ56qmpKvoUu7BMQBdCeom/lNx7KAuBOzV+y1BvFkf5GVvHdMQ3bl9kJd6SrtNbpGiaNnVozerHfpbOeBUqDB/Kw2xDOEXlvaK4Bu8oVo8Z/ddrG7yVr0ojBOmBMwW8X8VvlExy/iX0rKxjir8KgfHPUnRsKn9/A7GUuCo5dTKjEjNh6Gdj0sLBSzePqN/Pw2hj1VnKQkCs6RdoYu5yTtJH9KzRzWDyUJEhljz4R5RlLYej9yLrUbSY3BI7OOFItY8Zhkg6ZxE8xTPKyqo09PE5rQVbFPM+JGKGhp9ddHQVEp5yty4tMZF/MMkz/dw7jUBjh+PajAOY/mSTQu5hcIHNdz3QaboFUfRDY/Dbbkc4+8m+SQsZdLOBg03Q3pa79nrfrZxnsmF5mgUeRoD5S47glHLfXm0sy8rKRmKSmeVeBMRNn/SKqF+fwH/HGS6k8mtBLBHOI4=\",\"salt\":\"dab0525073265599098e4ce99ae7cfbada8792b229d0bf024540bf43cf7598e1d0bd95b603a40c5640c610a739d5e61ab9fa2afdbbb274dc327382b44f9a1740\"}"
        val LEGACY_B64 = "JFWjLPtnnaJFFLit6Eb2ChToMoAPa8ufls96uWX95l/svMEWAZ5WpanK1oZQ+6xoXuqgFcGOVn3h1F/JbTw2o0yo6GRlh3Vs57jqygSUIjOtF0c10DkRuWFkG8FxFFB20G/GqTajXF+uLi0f+G6cHS5i7XFm15ELIRG8HqydngB+6pVouGEEUcRM+vapFCkMaIGwpje/hSAbq5Yan8IQH83V0ITB7x1gZiKIg6cibJQxs20v7UYGwJ1ePvX5xFeSBxR7AI1QM/3NsvCyz2bRxg7vDVXvTiA9+/As1vyJsl7wd73LCsicESIq7zkFjZ/krcDGgrI156y3IVEavVZKL8a3792CVnEaIA10v5F6sm4QZD/rpSNx+Bh8tZJ6wMumvz6WolnY5MuOoFg9DyFMPziUkUOxZFHvTGVcYtagBFG4tnNbQAWI6d7AbP6Vt+EUcb9fm0xgR1hlDQ7gmGNNqBsaz6jGY5/WUudk3i0GVKfBA77SzuuZePOZcNav5fY4XiMDzWG1NysFd/NVKDiG1ylkiMoKYA2cq3DseuQI4BCz3ZTLdQ84GEn+piQJ49Vrp66m5RCRcA6CWT0SQaPfywEF5Vf7sIMubousshYNI6ZyixM/D3mHqTkmKO9j8uxWRi8kk/CiHr1tJNUQKbRQ7j+zhtLPqq0UkzwV5AkQDXsVvL+sQj+p8A=="
    }
}
