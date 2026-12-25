package com.purebrowser.download

import android.content.SharedPreferences
import androidx.core.content.edit
import com.purebrowser.data.commitConfirmed
import com.purebrowser.data.putValues
import com.purebrowser.download.DownloadValidation.MAX_URL_LENGTH
import com.purebrowser.download.DownloadValidation.MAX_USER_AGENT_LENGTH
import com.purebrowser.download.DownloadValidation.MAX_CONTENT_DISPOSITION_LENGTH
import com.purebrowser.download.DownloadValidation.MAX_DESTINATION_LABEL_LENGTH
import com.purebrowser.download.DownloadValidation.MAX_DESTINATION_URI_LENGTH
import com.purebrowser.download.DownloadValidation.PAGE_FILE_PREFIX
import com.purebrowser.download.DownloadValidation.validDownloadUrl
import com.purebrowser.download.DownloadValidation.validHttpUrl
import com.purebrowser.download.DownloadValidation.sanitizeFilename
import com.purebrowser.download.DownloadValidation.sanitizeHeader
import com.purebrowser.download.DownloadValidation.sanitizeMime
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** A startup snapshot; only ordinary interrupted transfers may resume after a restart. */
internal data class RestoredDownloads(
    val entries: List<DownloadMetadata>,
    val interruptedIds: Set<Long>,
)

/**
 * Owns download record migration, privacy-safe serialization and restart recovery.
 * Neither the live snapshot nor a restored backup is bounded: only the user removes an accepted
 * record, so a snapshot this build wrote — or exported — has to come back whole.
 * Full snapshots run on one writer in submission order. UI actions submit only the affected rows
 * to the same preferences file, so apply() has accepted them before returning even if the writer
 * is still encoding an earlier snapshot. A later full write absorbs those edits atomically.
 */
internal class DownloadMetadataStore(private val prefs: SharedPreferences) {
    private val changedKeys = mutableMapOf<String, Long>()
    private var revision = 0L

    fun load(): RestoredDownloads {
        val metadata = linkedMapOf<Long, DownloadMetadata>()
        val interrupted = mutableSetOf<Long>()
        // No length gate: an accepted record is only ever removed by the user, so a snapshot this
        // build wrote has to come back whole. Unreadable content is still dropped by the parse below.
        val saved = prefs.all
        val edits = saved.filterKeys { it.startsWith(ENTRY_PREFIX) }
        val raw = saved[KEY_ENTRIES] as? String ?: "[]"
        var changed = edits.isNotEmpty()
        val array = try {
            JSONArray(raw)
        } catch (_: org.json.JSONException) {
            prefs.edit { remove(KEY_ENTRIES) }
            JSONArray()
        }
        // Discard superseded rows before computing interruptedIds. In particular a saved pause
        // must not pick up automatic resume from a previous DOWNLOADING snapshot.
        val baseSize = array.length()
        for ((key, value) in edits) {
            changedKeys[key] = revision
            if (value !is String || value.isEmpty()) continue
            val row = try { JSONObject(value) } catch (_: org.json.JSONException) { continue }
            if (ENTRY_PREFIX + row.optLong("id") == key) array.put(row)
        }
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            if (i < baseSize && edits.isNotEmpty() && (ENTRY_PREFIX + obj.optLong("id")) in edits) continue
            // A record from a newer build may use field meanings this one would misread.
            // Skipping it loses a row; reinterpreting it would turn it into a different
            // download, so the unknown version is dropped instead.
            val version = obj.optInt("version", 0)
            if (version > PERSIST_VERSION) {
                changed = true
                continue
            }
            // A record without the version field predates it, and rewriting the snapshot in
            // the current format is also what applies the current URL and referer rules to
            // it — otherwise a private URL recorded by an older build would sit in
            // preferences until something else happened to write. Terminal records reach no
            // other write, which is why the rewrite is forced here rather than left to chance.
            if (version != PERSIST_VERSION) changed = true
            // A record that predates the identity field carries the legacy pair instead, and is
            // rewritten once in the new format with that pair dropped — which is also what
            // applies the current URL and referer rules to a private URL an older build
            // recorded in full. A field that is present but unreadable is a different case and
            // is skipped below rather than migrated: falling back to the legacy pair would read
            // a private record as ordinary, and then resume it against the cookie jar.
            val identity = if (obj.has("identity")) {
                DownloadIdentity.decode(obj.optString("identity")) ?: run {
                    changed = true
                    continue
                }
            } else {
                changed = true
                legacyIdentity(obj)
            }
            // An unrecognised enum is equally unreadable. Defaulting `backend` to
            // LEGACY_SYSTEM made the record's status retryable as if the server had
            // failed and then dropped it during reconciliation, taking its
            // `destinationUri` with it; defaulting `status` to FAILED had the same shape.
            val backend = runCatching {
                DownloadBackend.valueOf(obj.optString("backend"))
            }.getOrNull() ?: run {
                changed = true
                continue
            }
            val id = obj.optLong("id", 0L)
            if (id == 0L || (backend == DownloadBackend.LEGACY_SYSTEM && id < 0L)) continue
            // A page-file record is stored under its placeholder address on purpose: the URL
            // is the only surviving way to tell it apart from an ordinary task after a restart,
            // and it is what keeps that record from ever being fetched. The prefix is validated
            // rather than accepted blindly so a corrupted snapshot cannot smuggle in an address
            // the rest of the app would treat as http(s).
            val recordOnly = obj.optBoolean("recordOnly", false)
            val rawUrl = obj.optString("url")
            val url = when {
                rawUrl.startsWith(PAGE_FILE_PREFIX) -> {
                    if (!identity.isPrivate) {
                        if (rawUrl.length <= MAX_URL_LENGTH + PAGE_FILE_PREFIX.length) rawUrl else continue
                    } else {
                        // Records written before this rule carry the blob's origin after the
                        // marker; rewrite them with the marker alone.
                        if (rawUrl != PAGE_FILE_PREFIX) changed = true
                        PAGE_FILE_PREFIX
                    }
                }
                identity.isPrivate -> {
                    // An older build stored the address (without query) for private records.
                    // Rewrite the snapshot so the address does not sit in preferences.
                    if (rawUrl.isNotEmpty() || obj.optString("referer").isNotEmpty()) changed = true
                    ""
                }
                recordOnly && rawUrl.isEmpty() -> ""
                else -> validDownloadUrl(rawUrl) ?: continue
            }
            val filename = sanitizeFilename(obj.optString("filename"))
            val userAgent = sanitizeHeader(
                obj.optString("userAgent"),
                MAX_USER_AGENT_LENGTH,
            ).orEmpty()
            val disposition = sanitizeHeader(
                obj.optString("contentDisposition"),
                MAX_CONTENT_DISPOSITION_LENGTH,
            )
            val mime = sanitizeMime(obj.optString("mimeType", "application/octet-stream"))
                .ifEmpty { "application/octet-stream" }
            val referer = obj.optString("referer").let(::validHttpUrl)
                .takeIf { identity.persistSourceUrl }
            val timestamp = obj.optLong("timestamp", 0L).takeIf { it > 0L }
                ?: System.currentTimeMillis()
            val restoredStatus = runCatching {
                DownloadStatus.valueOf(obj.optString("status"))
            }.getOrNull() ?: run {
                changed = true
                continue
            }
            val status = if (
                backend == DownloadBackend.LOCAL && restoredStatus.active
            ) {
                changed = true
                // A consumed response cannot be recovered after process death. Re-request
                // only after the user sees the one-time-link warning and chooses Retry.
                if (!recordOnly && identity.resumesAfterRestart && !obj.optBoolean("responseBacked", false)) interrupted.add(id)
                DownloadStatus.PAUSED
            } else {
                restoredStatus
            }
            val destinationMode = runCatching {
                DownloadDestinationMode.valueOf(obj.optString("destinationMode"))
            }.getOrDefault(DownloadDestinationMode.SYSTEM_DOWNLOADS)
            metadata[id] = DownloadMetadata(
                id = id,
                recordOnly = recordOnly,
                backend = backend,
                url = url,
                userAgent = userAgent,
                // Session cookies are deliberately memory-only. A retry re-reads the
                // WebView cookie jar instead of copying credentials into preferences.
                cookie = null,
                contentDisposition = disposition,
                mimeType = mime,
                outputMimeType = obj.optString("outputMimeType").takeIf { it.isNotEmpty() },
                filename = filename,
                referer = referer,
                timestamp = timestamp,
                status = status,
                unmeteredOnly = obj.optBoolean("unmeteredOnly", false),
                responseBacked = obj.optBoolean("responseBacked", false),
                identity = identity,
                bytesDownloaded = obj.optLong("bytesDownloaded", 0L).coerceAtLeast(0L),
                totalBytes = obj.optLong("totalBytes", 0L).coerceAtLeast(0L),
                configuredThreadCount = DownloadSettingsRepository.normalizeThreadCount(
                    obj.optInt("configuredThreadCount", 1),
                ),
                actualThreadCount = DownloadSettingsRepository.normalizeThreadCount(
                    obj.optInt("actualThreadCount", 1),
                ),
                destinationMode = destinationMode,
                customTreeUri = obj.optString("customTreeUri").takeIf { it.isNotBlank() },
                destinationLabel = obj.optString("destinationLabel")
                    .take(MAX_DESTINATION_LABEL_LENGTH)
                    .ifBlank { SYSTEM_DIRECTORY_LABEL },
                destinationUri = obj.optString("destinationUri")
                    .take(MAX_DESTINATION_URI_LENGTH)
                    .takeIf { it.isNotBlank() },
                failure = DownloadFailure.entries.firstOrNull { it.name == obj.optString("failure") },
            )
        }
        if (changed) save(metadata.values)
        return RestoredDownloads(metadata.values.toList(), interrupted)
    }

    /** Missing legacy private scopes map to an identity that no live session can resume. */
    private fun legacyIdentity(obj: JSONObject): DownloadIdentity =
        if (obj.optBoolean("autoResumeAllowed", true)) {
            DownloadIdentity.Normal
        } else {
            DownloadIdentity.PrivateSession(
                obj.optString("privateScope")
                    .takeIf { it.isNotBlank() && it.length <= DownloadIdentity.MAX_SCOPE_LENGTH }
                    ?: DownloadIdentity.UNRECORDED_SCOPE,
            )
        }

    fun save(entries: Collection<DownloadMetadata>, confirmed: Boolean = false) {
        saveLater(entries, confirmed).get()
    }

    /** An empty value removes a row even when the older full snapshot still contains it. */
    @Synchronized
    fun saveChanges(ids: List<Long>, current: (Long) -> DownloadMetadata?) {
        revision++
        prefs.edit {
            ids.forEach { id ->
                val key = ENTRY_PREFIX + id
                putString(key, current(id)?.let(::encodeEntry).orEmpty())
                changedKeys[key] = revision
            }
        }
    }

    fun saveLater(entries: Collection<DownloadMetadata>, confirmed: Boolean = false): Future<Unit> {
        val snapshot = entries.toList()
        val included = synchronized(this) { revision }
        return writer.submit(Callable {
            val json = encode(snapshot)
            synchronized(this) {
                val values = mutableMapOf<String, Any?>(KEY_ENTRIES to json)
                changedKeys.forEach { (key, version) -> if (version <= included) values[key] = null }
                if (confirmed) prefs.commitConfirmed(values)
                else prefs.edit { putValues(values) }
                changedKeys.keys.removeAll(values.keys)
            }
            Unit
        })
    }

    companion object {
        /** One writer for every store: writes reach preferences in the order they were submitted. */
        private val writer: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "download-metadata").apply { isDaemon = true }
        }
        /**
         * Private records retain the file and its management fields, but never the address they came
         * from. A page-file record keeps its placeholder: that prefix is how it stays recognisable
         * after a restart, and it is not a fetchable address.
         */
        private fun persistedUrl(url: String, identity: DownloadIdentity): String = when {
            identity.persistSourceUrl -> url
            // The page-file marker is what survives; the blob address behind it names the origin.
            url.startsWith(PAGE_FILE_PREFIX) -> PAGE_FILE_PREFIX
            else -> ""
        }

        private fun persistedReferer(entry: DownloadMetadata): String =
            if (entry.identity.persistSourceUrl) entry.referer.orEmpty() else ""
        internal fun encode(entries: Collection<DownloadMetadata>): String {
            val ordered = entries.sortedWith(compareByDescending<DownloadMetadata> { it.status.active }
                    .thenByDescending { it.timestamp })
            // Every record is written, whatever the count or the encoded size: a writer that quietly
            // dropped the records which did not fit lost accepted downloads across the next restart,
            // and a backup that exported every record has to import back whole.
            return ordered.joinToString(separator = ",", prefix = "[", postfix = "]", transform = ::encodeEntry)
        }

        private fun encodeEntry(entry: DownloadMetadata): String =
                JSONObject()
                    .put("version", PERSIST_VERSION)
                    .put("id", entry.id)
                    .put("backend", entry.backend.name)
                    .put("url", persistedUrl(entry.url, entry.identity))
                    .put("userAgent", entry.userAgent)
                    .put("contentDisposition", entry.contentDisposition)
                    .put("mimeType", entry.mimeType)
                    .put("outputMimeType", entry.outputMimeType)
                    .put("filename", entry.filename)
                    .put("referer", persistedReferer(entry))
                    .put("timestamp", entry.timestamp)
                    .put("status", entry.status.name)
                    .put("identity", DownloadIdentity.encode(entry.identity))
                    .put("unmeteredOnly", entry.unmeteredOnly)
                    .put("responseBacked", entry.responseBacked)
                    .put("bytesDownloaded", entry.bytesDownloaded)
                    .put("totalBytes", entry.totalBytes)
                    .put("configuredThreadCount", entry.configuredThreadCount)
                    .put("actualThreadCount", entry.actualThreadCount)
                    .put("destinationMode", entry.destinationMode.name)
                    .put("customTreeUri", entry.customTreeUri)
                    .put("destinationLabel", entry.destinationLabel)
                    .put("failure", entry.failure?.name)
                    .put("recordOnly", entry.recordOnly)
                    .put("destinationUri", entry.destinationUri?.take(MAX_DESTINATION_URI_LENGTH)).toString()

        fun importedRecords(rows: org.json.JSONArray, nextId: () -> Long): List<DownloadMetadata> = (0 until rows.length()).map { i ->
            val row = rows.getJSONObject(i)
            val status = DownloadStatus.valueOf(row.getString("status"))
            val isPrivate = row.getBoolean("private")
            // Imported records are shown straight from this list, then written by encodeEntry and
            // read back through load(), which sanitizes these fields. Apply the same rules here
            // so the record shown right after an import equals the one shown after a restart.
            val rawFilename = row.getString("filename")
            DownloadMetadata(nextId(), DownloadBackend.LOCAL,
                if (isPrivate) "" else validDownloadUrl(row.getString("url")).orEmpty(), "", null, null,
                sanitizeMime(row.getString("mime")).ifEmpty { "application/octet-stream" },
                // load() sanitizes the persisted name once more; a second pass here reaches the
                // same fixed point so the immediate record matches the one after a restart.
                sanitizeFilename(sanitizeFilename(rawFilename)), null, row.getLong("timestamp"),
                if (status.active) DownloadStatus.PAUSED else status,
                identity = if (isPrivate) DownloadIdentity.UNRECORDED else DownloadIdentity.Normal,
                bytesDownloaded = row.getLong("bytes"), totalBytes = row.getLong("total"),
                destinationLabel = row.getString("directory")
                    .take(MAX_DESTINATION_LABEL_LENGTH)
                    .ifBlank { SYSTEM_DIRECTORY_LABEL },
                recordOnly = true)
        }

        fun validateImportedRecords(rows: org.json.JSONArray) {
            encode(importedRecords(rows) { Long.MIN_VALUE })
        }
        const val PREFS_NAME = "downloads"
        private const val KEY_ENTRIES = "entries"
        private const val ENTRY_PREFIX = "entry."
        /** Bump when a field's meaning changes, not when adding one. */
        private const val PERSIST_VERSION = 1
    }
}
