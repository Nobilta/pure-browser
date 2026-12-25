package com.purebrowser.download

import android.app.Application
import android.content.Context
import androidx.core.content.edit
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
class DownloadMetadataStoreTest {
    private val prefs get() = RuntimeEnvironment.getApplication()
        .getSharedPreferences("metadata-store-test", Context.MODE_PRIVATE)

    private fun record(id: Long) = DownloadMetadata(
        id = -id, backend = DownloadBackend.LOCAL, url = "https://example.com/$id",
        userAgent = "agent", cookie = "session-secret", contentDisposition = null,
        mimeType = "application/octet-stream", filename = "$id.bin", referer = null,
        timestamp = id, status = DownloadStatus.COMPLETED,
    )

    @Test fun pendingPauseCancelAndNewPrivateRecordSurviveAnOlderSnapshot() {
        val store = DownloadMetadataStore(prefs)
        val running = record(1).copy(status = DownloadStatus.DOWNLOADING)
        val cancelled = record(2).copy(status = DownloadStatus.QUEUED)
        val paused = running.copy(status = DownloadStatus.PAUSED, bytesDownloaded = 1536)
        val privateRow = record(3).copy(status = DownloadStatus.QUEUED, referer = "https://origin.test/",
            identity = DownloadIdentity.PrivateSession("private-test"))
        val earlier = store.saveLater(listOf(running, cancelled))
        store.saveChanges(listOf(running.id, cancelled.id, privateRow.id)) { id ->
            when (id) {
                running.id -> paused
                privateRow.id -> privateRow
                else -> null
            }
        }
        earlier.get()
        assertFalse(prefs.all.values.any { value ->
            listOf("session-secret", privateRow.url, "https://origin.test/").any { value.toString().contains(it) }
        })
        val restored = DownloadMetadataStore(prefs).load()
        assertTrue(restored.interruptedIds.isEmpty())
        assertEquals(setOf(paused.id, privateRow.id), restored.entries.map { it.id }.toSet())
        assertEquals(1536L, restored.entries.single { it.id == paused.id }.bytesDownloaded)
        assertEquals("", restored.entries.single { it.id == privateRow.id }.url)
        assertEquals(setOf("entries"), prefs.all.keys)
    }

    @Test fun confirmedImportSupersedesAnUncompactedTask() {
        val store = DownloadMetadataStore(prefs)
        store.saveChanges(listOf(-1L)) { record(1) }
        store.save(listOf(record(2)), confirmed = true)
        assertEquals(listOf(-2L), DownloadMetadataStore(prefs).load().entries.map { it.id })
        assertEquals(setOf("entries"), prefs.all.keys)
    }

    @Test fun snapshotsKeepEveryAcceptedRecordAndNeverSerializeCookies() {
        val store = DownloadMetadataStore(prefs)
        store.save((1L..300L).map(::record))
        val raw = requireNotNull(prefs.getString("entries", null))
        assertFalse(raw.contains("session-secret"))
        val restored = store.load()
        assertEquals(300, restored.entries.size)
        assertEquals(-300L, restored.entries.first().id)
        assertEquals(-1L, restored.entries.last().id)
        assertTrue(restored.interruptedIds.isEmpty())
        assertTrue(restored.entries.all { it.cookie == null })
    }

    @Test fun activeTransfersSortFirstAndSurviveASnapshotLargerThanTheOldBudget() {
        val store = DownloadMetadataStore(prefs)
        val active = record(1).copy(status = DownloadStatus.DOWNLOADING, bytesDownloaded = 123)
        for (large in listOf(false, true)) {
            val history = (2L..300L).map {
                record(it).let { row -> if (large) row.copy(url = "https://example.com/" + "x".repeat(8_000)) else row }
            }
            store.save(history + active)
            val raw = requireNotNull(prefs.getString("entries", null))
            val restored = store.load()
            assertTrue(restored.interruptedIds.contains(active.id))
            assertEquals(123L, restored.entries.single { it.id == active.id }.bytesDownloaded)
            // Every row survives whatever the encoded size: 299 finished ones plus the active one.
            assertEquals(300, JSONArray(raw).length())
            assertEquals(300, restored.entries.size)
            assertEquals(active.id, restored.entries.first().id)
        }
    }

    @Test fun largeSnapshotsKeepEveryRecordAndCanBeReplacedByEmptyOnes() {
        val store = DownloadMetadataStore(prefs)
        store.save((1L..256L).map { record(it).copy(url = "https://example.com/" + "x".repeat(8_000)) })
        val raw = requireNotNull(prefs.getString("entries", null))
        // The old writer dropped every row that did not fit into 512 KiB, and the old loader threw
        // a larger snapshot away; a record is now written and read back whatever its size.
        assertTrue(raw.length > 512 * 1024)
        assertEquals(256, JSONArray(raw).length())
        assertEquals(256, store.load().entries.size)
        store.save(emptyList())
        assertEquals("[]", prefs.getString("entries", null))
        assertTrue(store.load().entries.isEmpty())
    }

    @Test fun confirmedSnapshotsKeepEveryRecordBeyondTheOldBudget() {
        val store = DownloadMetadataStore(prefs)
        // The confirmed writer is the one a restored backup goes through: it must accept the same
        // snapshot the ordinary writer does, and it must not cut one short.
        store.save((1L..300L).map { record(it).copy(url = "https://example.com/" + "x".repeat(8_000)) },
            confirmed = true)
        val raw = requireNotNull(prefs.getString("entries", null))
        assertTrue(raw.length > 512 * 1024)
        assertEquals(300, JSONArray(raw).length())
        assertEquals(300, store.load().entries.size)
    }

    @Test fun privateRecordsKeepTheirFileButNeverTheirAddress() {
        val store = DownloadMetadataStore(prefs)
        val url = "https://example.test/a%20b.bin?token=secret#fragment"
        val entry = record(1).copy(url = url, referer = "https://page.test/private",
            identity = DownloadIdentity.PrivateSession("private-test"))
        store.save(listOf(entry))
        var saved = JSONArray(prefs.getString("entries", null)).getJSONObject(0)
        assertEquals("", saved.getString("url"))
        assertEquals("", saved.getString("referer"))
        assertEquals(url, entry.url)
        // Simulate a terminal record written by the previous version; load must rewrite it now.
        saved.put("url", url).put("referer", entry.referer)
        prefs.edit { putString("entries", JSONArray().put(saved).toString()) }
        val restored = store.load().entries.single()
        assertEquals("", restored.url)
        assertNull(restored.referer)
        saved = JSONArray(prefs.getString("entries", null)).getJSONObject(0)
        assertEquals("", saved.getString("url"))
        assertEquals("", saved.getString("referer"))
        store.save(listOf(entry.copy(identity = DownloadIdentity.Normal)))
        assertEquals(url, store.load().entries.single().url)
    }

    @Test fun aPrivatePageFileKeepsOnlyItsMarkerNeverTheBlobOrigin() {
        val store = DownloadMetadataStore(prefs)
        val blob = "blob:https://private-origin.example/1234"
        val entry = record(1).copy(url = DownloadValidation.PAGE_FILE_PREFIX + blob,
            identity = DownloadIdentity.PrivateSession("private-test"))
        store.save(listOf(entry))
        var saved = JSONArray(prefs.getString("entries", null)).getJSONObject(0)
        assertEquals(DownloadValidation.PAGE_FILE_PREFIX, saved.getString("url"))
        assertEquals(DownloadValidation.PAGE_FILE_PREFIX, store.load().entries.single().url)

        // A record written before this rule still carries the blob address; load rewrites it.
        saved.put("url", DownloadValidation.PAGE_FILE_PREFIX + blob)
        prefs.edit { putString("entries", JSONArray().put(saved).toString()) }
        assertEquals(DownloadValidation.PAGE_FILE_PREFIX, store.load().entries.single().url)
        saved = JSONArray(prefs.getString("entries", null)).getJSONObject(0)
        assertEquals(DownloadValidation.PAGE_FILE_PREFIX, saved.getString("url"))
    }

    @Test fun corruptPreferencesAreDiscardedBeforeTheNextSave() {
        val store = DownloadMetadataStore(prefs)
        // Size is no longer a reason to throw a snapshot away, so the oversized value here is
        // discarded because it is unreadable, exactly like the short one.
        for (invalid in listOf("not-json", " ".repeat(512 * 1024 + 1))) {
            prefs.edit { putString("entries", invalid) }
            assertTrue(store.load().entries.isEmpty())
            assertFalse(prefs.contains("entries"))
            store.save(listOf(record(1)))
            assertEquals(-1L, store.load().entries.single().id)
        }
    }

    @Test fun importedRecordsLookTheSameRightAfterImportAndAfterRestart() {
        // Compatibility sample: names, MIME types and directory labels that older backups may
        // carry with characters this build never writes itself, plus a private record.
        val rows = JSONArray()
            .put(JSONObject().put("filename", " report:final?.pdf")
                .put("url", "https://example.test/report.pdf").put("private", false)
                .put("status", "COMPLETED").put("bytes", 5).put("total", 10).put("timestamp", 100)
                .put("mime", "application/pdf; charset=binary").put("directory", "   "))
            .put(JSONObject().put("filename", "plain.bin")
                .put("url", "https://example.test/plain.bin").put("private", false)
                .put("status", "DOWNLOADING").put("bytes", 1).put("total", 0).put("timestamp", 101)
                .put("mime", "not a mime").put("directory", "Downloads"))
            .put(JSONObject().put("filename", "private.bin")
                .put("url", "https://private.test/secret").put("private", true)
                .put("status", "FAILED").put("bytes", 0).put("total", 0).put("timestamp", 102)
                .put("mime", "application/octet-stream").put("directory", "Downloads"))
            .put(JSONObject().put("filename", "long.bin")
                .put("url", "https://example.test/long.bin").put("private", false)
                .put("status", "PAUSED").put("bytes", 0).put("total", 0).put("timestamp", 103)
                .put("mime", "application/octet-stream").put("directory", "d".repeat(200)))
        var nextId = -10L
        val imported = DownloadMetadataStore.importedRecords(rows) { nextId-- }
        assertEquals(4, imported.size)
        assertEquals(listOf(-10L, -11L, -12L, -13L), imported.map { it.id })
        assertTrue(imported.all { it.recordOnly })
        assertEquals("report_final_.pdf", imported[0].filename)
        // MIME parameters are not stored; anything that is not a bare type/subtype falls back.
        assertEquals("application/octet-stream", imported[0].mimeType)
        assertEquals("@system-downloads", imported[0].destinationLabel)
        assertEquals(DownloadStatus.PAUSED, imported[1].status)
        assertEquals("application/octet-stream", imported[1].mimeType)
        assertEquals("Downloads", imported[1].destinationLabel)
        assertEquals("", imported[2].url)
        assertEquals(DownloadIdentity.UNRECORDED, imported[2].identity)
        assertEquals("private.bin", imported[2].filename)
        assertEquals("Downloads", imported[2].destinationLabel)
        assertEquals(120, imported[3].destinationLabel.length)
        // Persisted and reloaded, the same rows come back: what the list shows after an import
        // equals what it shows after a restart.
        prefs.edit().clear().commit()
        DownloadMetadataStore(prefs).save(imported, confirmed = true)
        val restored = DownloadMetadataStore(prefs).load()
        // The snapshot is stored newest-first, so compare by record id.
        assertEquals(imported.sortedBy { it.id }, restored.entries.sortedBy { it.id })
        assertTrue(restored.interruptedIds.isEmpty())
        val persisted = JSONArray(prefs.getString("entries", null))
        assertFalse(persisted.toString().contains("private.test"))
        assertTrue(persisted.toString().contains("\"recordOnly\":true"))
    }

    @Test fun importedRecordsDoNotStartTransfers() {
        // Imported rows are records only: no active status, and no URL the engine could fetch
        // is carried for a private record.
        val rows = JSONArray()
            .put(JSONObject().put("filename", "a.bin").put("url", "https://example.test/a.bin")
                .put("private", false).put("status", "QUEUED").put("bytes", 0).put("total", 0)
                .put("timestamp", 1).put("mime", "application/octet-stream").put("directory", "Downloads"))
            .put(JSONObject().put("filename", "b.bin").put("url", "https://example.test/b.bin")
                .put("private", false).put("status", "WAITING_NETWORK").put("bytes", 0).put("total", 0)
                .put("timestamp", 2).put("mime", "application/octet-stream").put("directory", "Downloads"))
        val imported = DownloadMetadataStore.importedRecords(rows) { Long.MIN_VALUE }
        assertTrue(imported.none { it.status.active })
        assertTrue(imported.all { it.recordOnly && it.destinationUri == null && it.cookie == null })
        assertEquals(listOf(DownloadStatus.PAUSED, DownloadStatus.PAUSED), imported.map { it.status })
    }

}
