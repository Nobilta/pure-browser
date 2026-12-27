package com.purebrowser.backup

import android.app.Application
import com.purebrowser.data.BrowserDatabase
import com.purebrowser.download.DownloadMetadataStore
import com.purebrowser.password.PasswordCrypto
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackupBoundaryTest {
    @Test @Config(sdk = [29, 34]) fun encryptedBackupsReadExactBase64ChunksInBothFieldOrders() {
        val password = "boundary-test".toCharArray()
        // Derive one real 600k-iteration key once per SDK run; this test verifies streaming
        // Base64 chunking and field ordering across 12 sizes rather than PBKDF2 iteration cost.
        val derivedKey = PasswordCrypto.derive(password, PasswordCrypto.salt())
        val cachedKey = { _: CharArray, _: ByteArray -> derivedKey }
        val prefix = "https://example.test/"
        fun export(url: String): String {
            val json = """{"format":"${SettingsBackup.FORMAT_ID}","schemaVersion":1,"settings":{"home":{"fixedUrl":"$url"}}}"""
            return EncryptedBackup.encodeForTest(SettingsBackupCodec.decode(json), password, cachedKey)
        }
        fun restoredUrl(text: String) = EncryptedBackup.decodeForTest(text, password, cachedKey).settings.home?.fixedUrl

        // The baseline includes the GCM tag. Each extra ASCII character adds one encrypted byte.
        val baseBytes = PasswordCrypto.decode(JSONObject(export("${prefix}end")).getString("data")).size
        val chunks = listOf(8192, 16384).flatMap { chars -> (0..2).map { chars / 4 * 3 - it } }
        val padded = listOf(16385, 40961).flatMap { bytes -> (bytes - 1)..(bytes + 1) }
        for (encryptedBytes in chunks + padded) {
            val url = prefix + "x".repeat(encryptedBytes - baseBytes) + "end"
            val emitted = export(url)
            val file = JSONObject(emitted)
            val data = file.getString("data")
            assertEquals((encryptedBytes + 2) / 3 * 4, data.length)
            assertEquals(encryptedBytes, PasswordCrypto.decode(data).size)
            assertEquals(url, restoredUrl(emitted))

            val legacy = JSONObject().put("iv", file.getString("iv")).put("data", data)
                .put("format", file.getString("format")).put("version", file.getInt("version"))
                .put("salt", file.getString("salt"))
            assertEquals(url, restoredUrl(legacy.toString()))
        }
    }

    @Test fun authenticationPrecedesJsonAndSecondReadMustMatchTheFirst() {
        val password = "test-password".toCharArray()
        val json = """{"format":"${SettingsBackup.FORMAT_ID}","schemaVersion":1,"settings":{}}"""
        val text = EncryptedBackup.encode(SettingsBackupCodec.decode(json), password)
        val file = JSONObject(text)
        val data = PasswordCrypto.decode(file.getString("data"))
        data[0] = (data[0].toInt() xor 1).toByte()
        val corrupt = file.put("data", PasswordCrypto.encode(data)).toString()
        assertThrows(javax.crypto.AEADBadTagException::class.java) { EncryptedBackup.decode(corrupt, password) }
        var opens = 0
        assertThrows(javax.crypto.AEADBadTagException::class.java) {
            EncryptedBackup.decode({ (if (++opens == 1) text else corrupt).byteInputStream() }, password)
        }
        assertEquals(2, opens)
    }

    @Test fun encryptedBackupRejectsWrongPasswordTruncationAndHeaderTampering() {
        val password = "right-password".toCharArray()
        val json = """{"format":"${SettingsBackup.FORMAT_ID}","schemaVersion":1,"settings":{"home":{"fixedUrl":"https://example.test/"}}}"""
        val text = EncryptedBackup.encode(SettingsBackupCodec.decode(json), password)
        assertEquals("https://example.test/", EncryptedBackup.decode(text, password).settings.home?.fixedUrl)
        assertThrows(javax.crypto.AEADBadTagException::class.java) {
            EncryptedBackup.decode(text, "wrong-password".toCharArray())
        }
        val file = JSONObject(text)
        val data = file.getString("data")
        for (cut in listOf(1, 4, 8)) {
            val truncated = JSONObject(text).put("data", data.dropLast(cut)).toString()
            assertThrows(Exception::class.java) { EncryptedBackup.decode(truncated, password) }
        }
        assertThrows(Exception::class.java) { EncryptedBackup.decode(text.dropLast(1), password) }
        assertThrows(Exception::class.java) { EncryptedBackup.decode(text.substring(0, text.length / 2), password) }
        assertThrows(Exception::class.java) {
            EncryptedBackup.decode(JSONObject(text).put("format", "pure-browser-encrypted-backup-x").toString(), password)
        }
        val salt = file.getString("salt")
        val badSalt = (if (salt[0] == 'A') 'B' else 'A') + salt.substring(1)
        assertThrows(Exception::class.java) { EncryptedBackup.decode(JSONObject(text).put("salt", badSalt).toString(), password) }
        val iv = file.getString("iv")
        val badIv = (if (iv[0] == 'A') 'B' else 'A') + iv.substring(1)
        assertThrows(Exception::class.java) { EncryptedBackup.decode(JSONObject(text).put("iv", badIv).toString(), password) }
    }

    @Test fun encryptedEnvelopeWithRepeatedTopLevelFieldsIsRejected() {
        val password = "repeat-test".toCharArray()
        fun envelope(plaintext: String): String {
            val salt = PasswordCrypto.salt()
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, PasswordCrypto.derive(password, salt))
            cipher.updateAAD("${EncryptedBackup.FORMAT}-1".toByteArray(Charsets.UTF_8))
            val data = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            return JSONObject().put("format", EncryptedBackup.FORMAT).put("version", 1)
                .put("salt", PasswordCrypto.encode(salt)).put("iv", PasswordCrypto.encode(cipher.iv))
                .put("data", PasswordCrypto.encode(data)).toString()
        }
        val duplicate = """{"format":"${SettingsBackup.FORMAT_ID}","schemaVersion":1,"schemaVersion":1,"settings":{}}"""
        assertThrows(SettingsBackupException::class.java) { EncryptedBackup.decode(envelope(duplicate), password) }
        val duplicateSettings = """{"format":"${SettingsBackup.FORMAT_ID}","schemaVersion":1,"settings":{"browser":{"theme":"DARK"}},"settings":{}}"""
        assertThrows(SettingsBackupException::class.java) { EncryptedBackup.decode(envelope(duplicateSettings), password) }
        val clean = """{"format":"${SettingsBackup.FORMAT_ID}","schemaVersion":1,"settings":{"browser":{"theme":"DARK"}}}"""
        assertEquals("DARK", EncryptedBackup.decode(envelope(clean), password).settings.browser?.theme)
    }

    @Test fun unsupportedSchemaVersionsAreRejectedBeforeMaterialisingGroups() {
        val json = """{"format":"${SettingsBackup.FORMAT_ID}","schemaVersion":1,"settings":{}}"""
        assertThrows(SettingsBackupException::class.java) {
            SettingsBackupCodec.decode(json.replace(":1,\"settings\"", ":5,\"settings\""))
        }
        assertThrows(SettingsBackupException::class.java) {
            SettingsBackupCodec.decode("""{"format":"${SettingsBackup.FORMAT_ID}","schemaVersion":4,"settings":{}}""")
        }
    }

    @Test @Config(sdk = [29, 34]) fun bomIsSkippedByTheReaderButCountedOnBothPasses() {
        val json = """{"format":"${SettingsBackup.FORMAT_ID}","schemaVersion":1,"appVersion":"中文😀","settings":{}}"""
        val bytes = "\uFEFF$json".toByteArray()
        val reads = mutableListOf<BackupJson.Counted>()
        val decoded = SettingsBackupCodec.decode {
            BackupJson.Counted(bytes.inputStream()).also { reads += it }
        }
        assertEquals("中文😀", decoded.appVersion)
        assertEquals(List(2) { bytes.size.toLong() }, reads.map { it.bytes })
        assertEquals(SettingsBackupCodec.decode(json), decoded)
    }

    @Test fun fullLibraryRejectsHistoryThatCannotBeClearedByAnAllTimeRequest() {
        fun library(time: Long) = JSONObject().put("bookmark_folders", JSONArray())
            .put("bookmarks", JSONArray()).put("history", JSONArray().put(
                JSONArray(listOf(1L, "Title", "https://example.test", time, 1L))))
        LibraryBackup.validate(library(0))
        assertThrows(IllegalArgumentException::class.java) { LibraryBackup.validate(library(-1)) }
    }

    @Test fun streamedJsonRetainsTypesAndRejectsInvalidInput() {
        fun document(settings: String) =
            """{"format":"${SettingsBackup.FORMAT_ID}","schemaVersion":1,"settings":$settings}"""
        val reader = android.util.JsonReader(BackupJson.source("""{"id":9007199254740993}""".byteInputStream()))
        val group = BackupJson.value(reader, 1) as JSONObject
        assertEquals(9007199254740993L, group.getLong("id"))
        assertThrows(java.nio.charset.MalformedInputException::class.java) {
            SettingsBackupCodec.decode { byteArrayOf(0x7b, 0xc3.toByte(), 0x28, 0x7d).inputStream() }
        }
        val valid = document("{}")
        assertThrows(android.util.MalformedJsonException::class.java) { SettingsBackupCodec.decode("$valid {}") }
        assertThrows(IllegalArgumentException::class.java) {
            SettingsBackupCodec.decode(document("{\"x\":".repeat(200) + "0" + "}".repeat(200)))
        }
        assertThrows(SettingsBackupException::class.java) {
            SettingsBackupCodec.decode(valid.replace(":1,", ":1.0,"))
        }
    }

    @Test fun libraryValidatesWebVisitsWithoutLosingSavedAppLinks() {
        fun library(bookmark: String, visit: String) = JSONObject().put("bookmark_folders", JSONArray())
            .put("bookmarks", JSONArray().put(JSONArray(listOf(1, "Link", bookmark, JSONObject.NULL, 100L, 0L, 0L))))
            .put("history", JSONArray().put(JSONArray(listOf(1, "Visit", visit, 100L, 1))))
        val web = "https://example.test/"
        LibraryBackup.validate(library("mailto:user@example.test", web))
        LibraryBackup.validate(library("about:version", web))
        for (value in listOf("", "file:///page", "javascript:void(0)", "https://")) {
            assertThrows(IllegalArgumentException::class.java) { LibraryBackup.validate(library(value, web)) }
            assertThrows(IllegalArgumentException::class.java) { LibraryBackup.validate(library(web, value)) }
        }
    }

    @Test fun importedLibraryCannotExhaustAutoincrementAndReplacementResetsSequence() {
        val context = RuntimeEnvironment.getApplication()
        fun library(id: Long) = JSONObject().put("bookmark_folders", JSONArray())
            .put("bookmarks", JSONArray().put(JSONArray(listOf(id, "Title", "https://example.test", JSONObject.NULL, 100L, 0L, 0L))))
            .put("history", JSONArray())
        assertThrows(IllegalArgumentException::class.java) { LibraryBackup.validate(library(Long.MAX_VALUE)) }
        val helper = BrowserDatabase.acquire(context)
        try {
            helper.writableDatabase.execSQL("INSERT INTO bookmarks (id,title,url,created_at) VALUES (9223372036854775807,'Old','https://old.test',100)")
            LibraryBackup.restore(context, library(1))
            helper.writableDatabase.execSQL("INSERT INTO bookmarks (title,url,created_at) VALUES ('New','https://new.test',200)")
            helper.readableDatabase.rawQuery("SELECT id FROM bookmarks WHERE url='https://new.test'", null).use {
                assertTrue(it.moveToFirst()); assertEquals(2, it.getLong(0))
            }
        } finally { BrowserDatabase.release(helper) }
    }

    @Test fun languageTagsFromAndroidSettingsNormalizeToSupportedChoices() {
        for ((tag, expected) in mapOf("en-US" to "en", "zh-Hans-CN" to "zh-Hans", "zh-Hant-TW" to "zh-Hant", "zh-HK" to "zh-Hant")) {
            assertEquals(expected, BrowserMigrationCodec.languageTag(java.util.Locale.forLanguageTag(tag)))
        }
    }

    @Test fun oversizedDownloadMetadataKeepsEveryRecordOnImport() {
        val rows = JSONArray()
        repeat(300) { index -> rows.put(JSONObject().put("filename", "file-$index")
            .put("url", "https://example.test/" + "x".repeat(8000)).put("private", false)
            .put("status", "COMPLETED").put("bytes", 0).put("total", 0).put("timestamp", 1)
            .put("mime", "application/octet-stream").put("directory", "Downloads")) }
        // The exporter writes every accepted record, so neither the record count nor the encoded
        // size may reject that same set on the way back in, and nothing may be cut short.
        DownloadMetadataStore.validateImportedRecords(rows)
        val records = DownloadMetadataStore.importedRecords(rows) { Long.MIN_VALUE }
        assertEquals(300, records.size)
        val encoded = DownloadMetadataStore.encode(records)
        assertTrue(encoded.length > 512 * 1024)
        assertEquals(300, JSONArray(encoded).length())
        // Row validation is unchanged: an unreadable status is still refused before any restore.
        val unknownStatus = JSONArray().put(JSONObject().put("filename", "file")
            .put("url", "").put("private", false).put("status", "NOT_A_STATUS")
            .put("bytes", 0).put("total", 0).put("timestamp", 1)
            .put("mime", "application/octet-stream").put("directory", "Downloads"))
        assertThrows(IllegalArgumentException::class.java) { DownloadMetadataStore.validateImportedRecords(unknownStatus) }
    }
}
