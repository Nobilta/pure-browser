package com.purebrowser.backup

import android.util.JsonReader
import com.purebrowser.data.SqlLike
import com.purebrowser.filter.FilterSnapshots
import com.purebrowser.reader.ReaderStyle
import com.purebrowser.translate.TranslationSettings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The library snapshot must accept and reject exactly what the JSONObject validator did. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class LibrarySnapshotTest {
    private val validLibrary = """{"bookmark_folders":[[1,0,"Work",0],[2,1,"Nested",0]],""" +
        """"bookmarks":[[1,"Bookmark","https://example.test/a",null,100,2,0]],""" +
        """"history":[[1,"Visit","https://example.test/v",12345,1]]}"""

    private fun snapshot(text: String): LibrarySnapshot =
        JsonReader(BackupJson.source(text.byteInputStream())).use { LibraryBackup.read(it) }

    private fun decode(text: String): SettingsBackup = SettingsBackupCodec.decode { text.byteInputStream() }

    private fun partial(
        migration: String,
        missing: List<String> = SettingsBackup.ALL_GROUPS.filter { it != "library" },
    ): String = """{"format":"${SettingsBackup.FORMAT_ID}","migration":$migration,""" +
        """"schemaVersion":${SettingsBackup.PARTIAL_VERSION},"settings":{},"missingGroups":${JSONArray(missing)}}"""

    private fun parity(text: String, valid: Boolean) {
        val tree = runCatching { LibraryBackup.validate(JSONObject(text)) }.exceptionOrNull()
        val stream = runCatching { LibraryBackup.validate(snapshot(text)) }.exceptionOrNull()
        if (valid) {
            assertNull("tree rejected: $tree", tree)
            assertNull("snapshot rejected: $stream", stream)
        } else {
            assertTrue("tree accepted", tree is IllegalArgumentException)
            assertTrue("snapshot accepted: $stream", stream is IllegalArgumentException)
        }
    }

    private fun mutated(block: (JSONObject) -> Unit): String = JSONObject(validLibrary).apply(block).toString()

    @Test fun snapshotAndTreeValidationAgree() {
        parity(validLibrary, true)
        parity("""{"bookmark_folders":[],"bookmarks":[],"history":[]}""", true)
        // A non-integral token is the classic JSONObject Double rejection.
        for (text in listOf(
            validLibrary.replace("[1,0,\"Work\"", "[1.0,0,\"Work\""),
            validLibrary.replace("12345,1", "12345.0,1"),
            validLibrary.replace("12345,1", "12345,1.0"),
            validLibrary.replace("100,2,0", "100.5,2,0"),
        )) {
            parity(text, false)
        }
        parity(
            mutated { it.getJSONArray("bookmarks").put(JSONArray(listOf(
                2, "Bookmark", "https://example.test/other", JSONObject.NULL, 100L, 2L, 0L))) },
            true,
        )
        parity(mutated { it.getJSONArray("bookmarks").put(JSONArray(listOf(
            2, "Root copy", "https://example.test/a", JSONObject.NULL, 100, 0, 0))) }, true)
        val invalid = listOf(
            mutated { it.getJSONArray("bookmark_folders").getJSONArray(0).put(2, " ") },
            mutated { it.getJSONArray("bookmark_folders").getJSONArray(0).put(1, 99) },
            mutated { it.getJSONArray("bookmark_folders").getJSONArray(0).put(0, 2) },
            mutated { it.getJSONArray("bookmark_folders").put(JSONArray(listOf(1, 0, "Other", 0))) },
            mutated { it.getJSONArray("bookmark_folders").getJSONArray(0).put(0, 0) },
            mutated { it.getJSONArray("bookmark_folders").put(JSONArray(listOf(1, 1, "Loop", 0))) },
            mutated { it.getJSONArray("bookmark_folders").getJSONArray(0).put(1, 2) },
            mutated { it.getJSONArray("bookmark_folders").put(JSONArray(listOf(1, 0, "x".repeat(513), 0))) },
            mutated { it.getJSONArray("bookmark_folders").put(JSONArray(listOf(1, 0, JSONObject.NULL, 0))) },
            mutated { it.getJSONArray("bookmark_folders").put(JSONArray(listOf(1, 0, "Too", "short"))) },
            mutated { it.getJSONArray("bookmarks").getJSONArray(0).put(2, "file:///x") },
            mutated { it.getJSONArray("bookmarks").getJSONArray(0).put(1, JSONObject.NULL) },
            mutated { it.getJSONArray("bookmarks").getJSONArray(0).put(1, "x".repeat(SqlLike.MAX_URL_LENGTH + 1)) },
            mutated { it.getJSONArray("bookmarks").getJSONArray(0).put(5, 99) },
            mutated { it.getJSONArray("bookmarks").getJSONArray(0).put(0, 0) },
            mutated { it.getJSONArray("bookmarks").put(JSONArray(listOf(2, "Dup", "https://example.test/a", JSONObject.NULL, 100, 2, 0))) },
            mutated { it.getJSONArray("bookmarks").getJSONArray(0).put(6, "position") },
            mutated { it.getJSONArray("history").getJSONArray(0).put(2, "javascript:void(0)") },
            mutated { it.getJSONArray("history").getJSONArray(0).put(3, -1) },
            mutated { it.getJSONArray("history").getJSONArray(0).put(4, 0) },
            mutated { it.getJSONArray("history").getJSONArray(0).put(4, Int.MAX_VALUE.toLong() + 1) },
            mutated { it.remove("history") },
            mutated { it.put("bookmarks", JSONObject()) },
            mutated { it.getJSONArray("history").put(JSONArray(listOf(2, "Visit", "https://example.test/v", 1L))) },
            """{"bookmark_folders":[],"bookmarks":[1],"history":[]}""",
            """{"bookmark_folders":[],"bookmarks":[],"history":[[1,"Visit","https://example.test/v",1.0,1]]}""",
            """{"bookmark_folders":[],"bookmarks":[],"history":[[1,"Visit","https://example.test/v",1e2,1]]}""",
            """{"bookmark_folders":[],"bookmark_folders":[["bad"]],"bookmarks":[],"history":[]}""",
        )
        invalid.forEachIndexed { index, text ->
            val tree = runCatching { LibraryBackup.validate(JSONObject(text)) }.exceptionOrNull()
            val stream = runCatching { LibraryBackup.validate(snapshot(text)) }.exceptionOrNull()
            assertTrue("case $index tree accepted", tree != null)
            assertTrue("case $index snapshot accepted: $stream", stream != null)
        }
    }

    @Test fun duplicateNamesUseTheLastValueLikeJsonObject() {
        parity(
            """{"bookmark_folders":[["bad"]],"bookmark_folders":[[1,0,"Work",0]],"bookmarks":[],"history":[]}""",
            true,
        )
        val migration = """{"library":{"bookmark_folders":[["bad"]],"bookmarks":[],"history":[]},"library":$validLibrary}"""
        val decoded = decode(partial(migration))
        assertEquals(SettingsBackup.PARTIAL_VERSION, decoded.schemaVersion)
        assertEquals(JSONObject(validLibrary).toString(), decoded.migration!!.library.toJsonObject().toString())
        val tables = """{"bookmark_folders":[["bad"]],"bookmark_folders":[[1,0,"Work",0]],"bookmarks":[],"history":[]}"""
        val tableDecoded = decode(partial("""{"library":$tables}"""))
        assertEquals(
            JSONObject("""{"bookmark_folders":[[1,0,"Work",0]],"bookmarks":[],"history":[]}""").toString(),
            tableDecoded.migration!!.library.toJsonObject().toString(),
        )
    }

    @Test fun migrationBeforeSchemaVersionStillDecodesTheLibrary() {
        val decoded = decode(partial("""{"library":$validLibrary}"""))
        assertEquals(JSONObject(validLibrary).toString(), decoded.migration!!.library.toJsonObject().toString())
        val error = assertThrows(SettingsBackupException::class.java) {
            decode(partial("""{"library":{"bookmark_folders":[],"bookmarks":[],"history":[[1,"V","https://e.test/",1.0,1]]}}"""))
        }
        assertTrue(error.message.orEmpty().startsWith("Invalid migration data"))
    }

    @Test fun quietSnapshotSourceRejectsBadRowsThroughTheWholeDecoder() {
        val missingTable = """{"bookmark_folders":[],"bookmarks":[]}"""
        assertThrows(SettingsBackupException::class.java) { decode(partial("""{"library":$missingTable}""")) }
        val nestedRow = """{"bookmark_folders":[[{"x":[]},0,"Work",0]],"bookmarks":[],"history":[]}"""
        assertThrows(SettingsBackupException::class.java) { decode(partial("""{"library":$nestedRow}""")) }
    }

    @Test fun exportStreamsTheSameLibraryThroughTheEncryptedEnvelope() {
        val library = snapshot(validLibrary)
        val hints = linkedMapOf(
            "welcome_seen" to false, "translation_seen" to false,
            "video_seen" to false, "password_manager_seen" to false,
        )
        val migration = BrowserMigration(
            library = library,
            shortcuts = JSONArray(),
            scripts = emptyList(),
            reader = ReaderStyle(),
            translation = TranslationSettings(),
            tabs = JSONObject().put("tabs", JSONArray()).put("current", -1),
            downloads = JSONArray(),
            hints = hints,
            language = "",
            filterPayloads = FilterSnapshots(emptyMap()),
        )
        val backup = SettingsBackup(
            format = SettingsBackup.FORMAT_ID,
            schemaVersion = SettingsBackup.MIGRATION_VERSION,
            appVersion = "test",
            exportedAt = "",
            settings = BackupSettings(
                browser = BackupBrowser(), home = BackupHome(),
                search = BackupSearch(
                    currentEngineId = "google", customEngines = emptyList(),
                    currentImageEngineId = "bing", customImageEngines = emptyList(),
                ),
                downloads = BackupDownloads(), filtering = BackupFiltering(), sites = emptyList(),
            ),
            migration = migration,
        )
        val password = "snapshot-test".toCharArray()
        val decoded = EncryptedBackup.decode(EncryptedBackup.encode(backup, password), password)
        assertEquals(backup.settings, decoded.settings)
        assertEquals(backup.missingGroups, decoded.missingGroups)
        assertEquals(backup.migration!!.library, decoded.migration!!.library)
        assertEquals(validLibrary, decoded.migration!!.library.toString())
        assertEquals(backup.migration!!.tabs.toString(), decoded.migration!!.tabs.toString())
        assertEquals(backup.migration!!.reader, decoded.migration!!.reader)
        assertEquals(backup.migration!!.translation, decoded.migration!!.translation)
        assertEquals(backup.migration!!.hints, decoded.migration!!.hints)
        // The tree encoder (used by text-producing callers/tests) still produces a complete
        // migration with the same library document.
        val tree = JSONObject(SettingsBackupCodec.encode(backup))
        assertEquals(
            JSONObject(validLibrary).toString(),
            tree.getJSONObject("migration").getJSONObject("library").toString(),
        )
    }
}
