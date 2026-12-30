package com.purebrowser.cloud

import android.content.Context
import androidx.core.content.edit
import com.purebrowser.data.commitConfirmed
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class CloudBookmarkFormat { AUTO, XBEL, HTML }
enum class CloudBookmarkEncryption { NONE, FLOCCUS }
enum class CloudBookmarkStrategy { MERGE, MIRROR, TWO_WAY }

/**
 * Non-secret WebDAV and sync preferences. Secrets (WebDAV password, Floccus passphrase) live only in
 * [CloudSecretStore], and none of these preferences enter browser settings backups.
 */
data class CloudSyncConfig(
    val serverUrl: String = "",
    val username: String = "",
    val allowCleartextHttp: Boolean = false,
    val backupSubdir: String = "PureBrowser",
    val keepSnapshots: Int = DEFAULT_KEEP_SNAPSHOTS,
    val bookmarkPath: String = "",
    val bookmarkFormat: CloudBookmarkFormat = CloudBookmarkFormat.AUTO,
    val bookmarkEncryption: CloudBookmarkEncryption = CloudBookmarkEncryption.NONE,
    val respectLockFile: Boolean = true,
    val bookmarkStrategy: CloudBookmarkStrategy = CloudBookmarkStrategy.MERGE,
    val autoSyncOnStart: Boolean = false,
    val folderId: Long = 0,
    val backupDays: Int = 0,
    val lastBackup: Long = 0,
    val lastBackupFailed: Boolean = false,
    val lastBookmarkEtag: String = "",
    val lastBookmarkModified: String = "",
    val lastSyncAt: Long = 0L,
    val lastSyncOk: Boolean = false,
    val lastSyncNote: String = "",
    val keyStorageError: Boolean = false,
    val libraryRevision: Long = 0L,
) {
    companion object {
        const val DEFAULT_KEEP_SNAPSHOTS = 5
        const val MISSING_FOLDER = -1L
    }
}

object CloudSnapshotPolicy {
    const val SNAPSHOT_PREFIX = "PureBrowser-"
    const val SNAPSHOT_SUFFIX = ".pb"

    fun snapshotFileName(nowMillis: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(Date(nowMillis))
        return "$SNAPSHOT_PREFIX$stamp$SNAPSHOT_SUFFIX"
    }

    /** Oldest-first list of snapshot file names that exceed [keep] after a new upload succeeds. */
    fun pruneCandidates(names: List<String>, keep: Int, uploaded: String? = null): List<String> {
        val safeKeep = keep.coerceAtLeast(1)
        val snapshots = names.filter { isSnapshotName(it) }.distinct().sortedWith(compareBy<String> { it == uploaded }.thenBy { it })
        return if (snapshots.size <= safeKeep) emptyList() else snapshots.dropLast(safeKeep)
    }

    private val stampPattern = Regex("[0-9]{8}-[0-9]{6}-[0-9]{3}")
    private val stampFormat = java.time.format.DateTimeFormatter.ofPattern("uuuuMMdd-HHmmss-SSS", Locale.US)
        .withResolverStyle(java.time.format.ResolverStyle.STRICT)

    fun isSnapshotName(name: String): Boolean {
        if (!name.startsWith(SNAPSHOT_PREFIX) || !name.endsWith(SNAPSHOT_SUFFIX)) return false
        val core = name.removePrefix(SNAPSHOT_PREFIX).removeSuffix(SNAPSHOT_SUFFIX)
        if (!stampPattern.matches(core)) return false
        return runCatching { java.time.LocalDateTime.parse(core, stampFormat) }.isSuccess
    }

    /** Human-readable relative or absolute remote directory normalized to non-empty safe segments. */
    fun normalizeSubdir(raw: String): String {
        val segments = raw.trim().split('/').filter { it.isNotBlank() && it != "." }
        require(segments.isNotEmpty()) { "Backup folder cannot be empty" }
        require(segments.none { it == ".." || it.contains('\\') || it.contains('\u0000') }) { "Invalid folder segment" }
        return segments.joinToString("/")
    }

    fun requireSafeRelativeFilePath(raw: String): String {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "Bookmark file path is required" }
        require(!trimmed.contains('\\') && !trimmed.contains('\u0000')) { "Invalid bookmark path" }
        val segments = trimmed.split('/').filter { it.isNotEmpty() }
        require(segments.isNotEmpty() && segments.none { it == ".." || it == "." }) { "Bookmark path cannot traverse directories" }
        return trimmed
    }
}

class CloudSyncSettingsRepository(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    internal val libraryRevision get() = prefs.getLong(KEY_LIBRARY_REVISION, 0L)

    fun load(keyStorageError: Boolean = false): CloudSyncConfig = CloudSyncConfig(
        serverUrl = prefs.getString(KEY_SERVER_URL, "").orEmpty().take(2048),
        username = prefs.getString(KEY_USERNAME, "").orEmpty().take(512),
        allowCleartextHttp = prefs.getBoolean(KEY_ALLOW_HTTP, false),
        backupSubdir = prefs.getString(KEY_BACKUP_SUBDIR, "PureBrowser").orEmpty().ifBlank { "PureBrowser" },
        keepSnapshots = prefs.getInt(KEY_KEEP_SNAPSHOTS, CloudSyncConfig.DEFAULT_KEEP_SNAPSHOTS).coerceIn(1, 50),
        bookmarkPath = prefs.getString(KEY_BOOKMARK_PATH, "").orEmpty().take(2048),
        bookmarkFormat = runCatching { CloudBookmarkFormat.valueOf(prefs.getString(KEY_BOOKMARK_FORMAT, null).orEmpty()) }
            .getOrDefault(CloudBookmarkFormat.AUTO),
        bookmarkEncryption = runCatching { CloudBookmarkEncryption.valueOf(prefs.getString(KEY_BOOKMARK_ENC, null).orEmpty()) }
            .getOrDefault(CloudBookmarkEncryption.NONE),
        respectLockFile = prefs.getBoolean(KEY_RESPECT_LOCK, true),
        bookmarkStrategy = runCatching { CloudBookmarkStrategy.valueOf(prefs.getString(KEY_BOOKMARK_STRATEGY, null).orEmpty()) }
            .getOrDefault(CloudBookmarkStrategy.MERGE),
        autoSyncOnStart = prefs.getBoolean(KEY_AUTO_SYNC_START, false),
        folderId = prefs.getLong(KEY_FOLDER_ID, 0),
        backupDays = prefs.getInt("backup_days", 0).takeIf { it == 1 || it == 7 } ?: 0,
        lastBackup = prefs.getLong("last_backup", 0),
        lastBackupFailed = prefs.getBoolean("backup_failed", false),
        lastBookmarkEtag = prefs.getString(KEY_LAST_ETAG, "").orEmpty(),
        lastBookmarkModified = prefs.getString(KEY_LAST_MODIFIED, "").orEmpty(),
        lastSyncAt = prefs.getLong(KEY_LAST_SYNC_AT, 0L),
        lastSyncOk = prefs.getBoolean(KEY_LAST_SYNC_OK, false),
        lastSyncNote = prefs.getString(KEY_LAST_SYNC_NOTE, "").orEmpty().take(300),
        keyStorageError = keyStorageError,
        libraryRevision = libraryRevision,
    )

    fun recordBackup(at: Long) = prefs.commitConfirmed(mapOf("last_backup" to at, "backup_failed" to false))

    fun recordBackupFailure() = prefs.edit { putBoolean("backup_failed", true) }

    fun save(config: CloudSyncConfig) {
        val previous = load()
        val invalidate = previous.serverUrl != config.serverUrl || previous.username != config.username ||
            previous.bookmarkPath != config.bookmarkPath || previous.folderId != config.folderId ||
            previous.bookmarkStrategy != config.bookmarkStrategy || previous.bookmarkFormat != config.bookmarkFormat ||
            previous.bookmarkEncryption != config.bookmarkEncryption
        val reset = if (invalidate) clearedSyncStatus else emptyMap()
        prefs.commitConfirmed(reset + mapOf(
            KEY_FOLDER_ID to config.folderId,
            "backup_days" to config.backupDays,
            "last_backup" to config.lastBackup,
            "backup_failed" to (config.backupDays != 0 && config.lastBackupFailed),
            KEY_SERVER_URL to config.serverUrl.trim(),
            KEY_USERNAME to config.username.trim(),
            KEY_ALLOW_HTTP to config.allowCleartextHttp,
            KEY_BACKUP_SUBDIR to config.backupSubdir.trim().ifBlank { "PureBrowser" },
            KEY_KEEP_SNAPSHOTS to config.keepSnapshots.coerceIn(1, 50),
            KEY_BOOKMARK_PATH to config.bookmarkPath.trim(),
            KEY_BOOKMARK_FORMAT to config.bookmarkFormat.name,
            KEY_BOOKMARK_ENC to config.bookmarkEncryption.name,
            KEY_RESPECT_LOCK to config.respectLockFile,
            KEY_BOOKMARK_STRATEGY to config.bookmarkStrategy.name,
            KEY_AUTO_SYNC_START to config.autoSyncOnStart,
        ))
    }

    fun recordSyncStatus(atMillis: Long, ok: Boolean, note: String, etag: String? = null, lastModified: String? = null) {
        prefs.edit {
            putLong(KEY_LAST_SYNC_AT, atMillis)
            putBoolean(KEY_LAST_SYNC_OK, ok)
            putString(KEY_LAST_SYNC_NOTE, note.take(300))
            if (etag != null) putString(KEY_LAST_ETAG, etag)
            if (lastModified != null) putString(KEY_LAST_MODIFIED, lastModified)
        }
    }

    fun clearRemoteCacheMarker() {
        prefs.edit { remove(KEY_LAST_ETAG); remove(KEY_LAST_MODIFIED) }
    }

    // Never broaden a folder selection to the whole library when IDs are reassigned.
    internal fun invalidateBookmarkSyncAfterLibraryRestore() {
        val root = prefs.getLong(KEY_FOLDER_ID, 0L)
        prefs.commitConfirmed(clearedSyncStatus + mapOf(
            KEY_LIBRARY_REVISION to libraryRevision + 1,
            KEY_FOLDER_ID to if (root == 0L) 0L else CloudSyncConfig.MISSING_FOLDER,
            KEY_AUTO_SYNC_START to false,
        ))
    }

    companion object {
        private const val PREFS_NAME = "cloud_sync_settings"
        private const val KEY_LIBRARY_REVISION = "library_revision"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_USERNAME = "username"
        private const val KEY_ALLOW_HTTP = "allow_http"
        private const val KEY_BACKUP_SUBDIR = "backup_subdir"
        private const val KEY_KEEP_SNAPSHOTS = "keep_snapshots"
        private const val KEY_BOOKMARK_PATH = "bookmark_path"
        private const val KEY_BOOKMARK_FORMAT = "bookmark_format"
        private const val KEY_BOOKMARK_ENC = "bookmark_encryption"
        private const val KEY_RESPECT_LOCK = "respect_lock"
        private const val KEY_BOOKMARK_STRATEGY = "bookmark_strategy"
        private const val KEY_AUTO_SYNC_START = "auto_sync_start"
        private const val KEY_FOLDER_ID = "folder_id"
        private const val KEY_LAST_ETAG = "last_etag"
        private const val KEY_LAST_MODIFIED = "last_modified"
        private const val KEY_LAST_SYNC_AT = "last_sync_at"
        private const val KEY_LAST_SYNC_OK = "last_sync_ok"
        private const val KEY_LAST_SYNC_NOTE = "last_sync_note"
        private val clearedSyncStatus = mapOf(KEY_LAST_ETAG to null, KEY_LAST_MODIFIED to null,
            KEY_LAST_SYNC_AT to null, KEY_LAST_SYNC_NOTE to null, KEY_LAST_SYNC_OK to null)
    }
}
