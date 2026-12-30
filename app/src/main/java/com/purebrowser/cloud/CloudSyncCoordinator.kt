package com.purebrowser.cloud

import android.content.Context
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.purebrowser.App
import com.purebrowser.R
import com.purebrowser.backup.EncryptedBackup
import com.purebrowser.backup.SettingsDocuments
import com.purebrowser.backup.SettingsTransfer
import com.purebrowser.data.BookmarkHtml
import com.purebrowser.data.BookmarkImport
import com.purebrowser.password.PasswordAccess
import com.purebrowser.webdav.BookmarkFileParser
import com.purebrowser.webdav.BookmarkSyncFormat
import com.purebrowser.webdav.WebDavClient
import com.purebrowser.webdav.WebDavConfig
import com.purebrowser.webdav.WebDavException
import com.purebrowser.webdav.WebDavHttpException
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class CloudSnapshot(
    val remotePath: String,
    val fileName: String,
    val size: Long,
    val timeLabel: String,
)

/**
 * The activity owns manual operations. Scheduled jobs use a coordinator with application-only
 * dependencies. This lets a new Activity observe completion after a configuration change.
 */
internal class CloudSyncCoordinator internal constructor(
    private val appContext: Context,
    private val app: App?,
    private val scope: CoroutineScope,
    private val bookmarksOverride: com.purebrowser.data.BookmarkManager? = null,
    private val settingsDocuments: SettingsDocuments? = null,
    private val snapshotTabs: suspend () -> Bundle = { Bundle() },
    private val passwords: PasswordAccess? = null,
    private val configRepo: CloudSyncSettingsRepository,
    private val secretStore: CloudSecretStore,
    private val message: (String) -> Unit,
    private val onBookmarksChanged: () -> Unit,
    private val isForeground: () -> Boolean = { true },
    private val isImportRunning: () -> Boolean = { app?.importInProgress?.value == true },
) {
    private val pullBookmarks: com.purebrowser.data.BookmarkManager
        get() = bookmarksOverride ?: app?.bookmarks ?: error("Bookmark manager unavailable")
    constructor(
        context: Context,
        scope: CoroutineScope,
        settingsDocuments: SettingsDocuments?,
        snapshotTabs: suspend () -> Bundle,
        passwords: PasswordAccess?,
        message: (String) -> Unit,
        onBookmarksChanged: () -> Unit,
        isForeground: () -> Boolean = { true },
    ) : this(
        context.applicationContext, context.applicationContext as App, scope, null, settingsDocuments,
        snapshotTabs, passwords, CloudSyncSettingsRepository(context), CloudSecretStore(context),
        message, onBookmarksChanged, isForeground,
    )

    private var pendingRemoval: RemovalReview? = null
    var removalCount by mutableStateOf<Int?>(null)
        private set

    val vaultLocked: Boolean get() = app?.passwords?.state?.value?.let { it.protected && it.data == null } == true

    suspend fun folders() = withContext(Dispatchers.IO) { pullBookmarks.getFolders() }

    fun refreshStatus() { config = configRepo.load(secretStore.lastLoadKeyError) }

    fun libraryRestored() {
        cancelPendingMirror()
        cancelRemoval()
        refreshStatus()
        reconcileJobs()
    }

    var config by mutableStateOf(configRepo.load())
        private set
    var snapshots by mutableStateOf<List<CloudSnapshot>>(emptyList())
        private set
    var busy by mutableStateOf(false)
        private set

    private var pendingMirror: PullResult.NeedMirrorConfirm? = null
    var pendingMirrorPrompt by mutableStateOf<String?>(null)
        private set

    private var bookmarkPullJob: Job? = null
    var hasSavedDavPasswordState by mutableStateOf(false)
        private set
    var hasSavedFloccusPassphrase by mutableStateOf(false)
        private set

    fun refreshSecretPresenceAsync(onLoaded: ((Boolean) -> Unit)? = null) {
        scope.launch {
            val secrets = withContext(Dispatchers.IO) { saveMutex.withLock { secretStore.load() } }
            hasSavedDavPasswordState = secrets.webdavPassword.isNotEmpty()
            hasSavedFloccusPassphrase = secrets.floccusPassphrase.isNotEmpty()
            config = configRepo.load(secretStore.lastLoadKeyError)
            onLoaded?.invoke(hasSavedDavPasswordState && !secretStore.lastLoadKeyError)
        }
    }

    private sealed interface SaveOutcome {
        data class Success(val clearSnapshots: Boolean, val clearPendingMirror: Boolean) : SaveOutcome
        data object Busy : SaveOutcome
        data object InvalidConfig : SaveOutcome
        data object InvalidPassphrase : SaveOutcome
        data object KeystoreError : SaveOutcome
        data object DiskError : SaveOutcome
    }

    fun saveConnectionAndConfig(
        serverUrl: String,
        username: String,
        allowHttp: Boolean,
        backupSubdir: String,
        keepSnapshots: Int,
        bookmarkPath: String,
        bookmarkFormat: CloudBookmarkFormat,
        bookmarkEncryption: CloudBookmarkEncryption?,
        respectLock: Boolean,
        strategy: CloudBookmarkStrategy,
        autoSync: Boolean,
        newDavPassword: String?,
        newFloccusPassphrase: String?,
        announceSaved: Boolean = true,
        folderId: Long = config.folderId,
        libraryRevision: Long = config.libraryRevision,
        onDone: (Boolean) -> Unit = {},
    ) {
        val generation = SettingsTransfer.importGeneration
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                saveMutex.withLock {
                    if (SettingsTransfer.importing || generation != SettingsTransfer.importGeneration) return@withLock SaveOutcome.Busy
                    val previous = configRepo.load()
                    if (previous.libraryRevision != libraryRevision) return@withLock SaveOutcome.Busy
                    if (!newFloccusPassphrase.isNullOrEmpty() && newFloccusPassphrase.isBlank()) {
                        return@withLock SaveOutcome.InvalidPassphrase
                    }
                    val updated = try {
                        val cleanSubdir = CloudSnapshotPolicy.normalizeSubdir(backupSubdir)
                        val cleanBookmark = if (bookmarkPath.isBlank()) "" else
                            CloudSnapshotPolicy.requireSafeRelativeFilePath(bookmarkPath)
                        require(serverUrl.trim().length <= 2048 && username.trim().length <= 512 && cleanBookmark.length <= 2048)
                        val candidate = previous.copy(
                            folderId = folderId,
                            serverUrl = serverUrl.trim(), username = username.trim(),
                            allowCleartextHttp = allowHttp, backupSubdir = cleanSubdir,
                            keepSnapshots = keepSnapshots.coerceIn(1, 50), bookmarkPath = cleanBookmark,
                            bookmarkFormat = bookmarkFormat, bookmarkEncryption = bookmarkEncryption ?: previous.bookmarkEncryption,
                            respectLockFile = respectLock, bookmarkStrategy = strategy, autoSyncOnStart = autoSync && strategy != CloudBookmarkStrategy.MIRROR,
                        )
                        validateBookmarkOptions(candidate)
                        // Validate scheme/HTTP policy before persisting anything.
                        if (candidate.serverUrl.isNotBlank()) WebDavConfig(
                            candidate.serverUrl, candidate.username, "validate", candidate.allowCleartextHttp,
                        )
                        candidate
                    } catch (_: Exception) {
                        return@withLock SaveOutcome.InvalidConfig
                    }
                    val accountChanged = previous.username != updated.username ||
                        webDavOrigin(previous.serverUrl) != webDavOrigin(updated.serverUrl)
                    val snapshotChanged = previous.serverUrl != updated.serverUrl ||
                        previous.username != updated.username || previous.backupSubdir != updated.backupSubdir
                    val saved = if (snapshotChanged) updated.copy(
                        backupDays = if (accountChanged) 0 else updated.backupDays,
                        lastBackup = 0,
                        lastBackupFailed = false,
                        bookmarkEncryption = if (accountChanged && newFloccusPassphrase.isNullOrEmpty()) CloudBookmarkEncryption.NONE
                            else updated.bookmarkEncryption,
                    ) else updated
                    try {
                        val davPassword = newDavPassword ?: if (accountChanged) "" else null
                        if (saved.autoSyncOnStart && (davPassword ?: secretStore.load().webdavPassword).isEmpty()) {
                            return@withLock SaveOutcome.InvalidConfig
                        }
                        secretStore.updatingSecrets(
                            davPassword,
                            newFloccusPassphrase ?: if (accountChanged) "" else null,
                            if (accountChanged) "" else null,
                            account = saved.takeIf { accountChanged },
                        ) { configRepo.save(saved) }
                    } catch (_: java.io.IOException) {
                        return@withLock SaveOutcome.DiskError
                    } catch (_: Exception) {
                        return@withLock SaveOutcome.KeystoreError
                    }
                    if (newFloccusPassphrase != null) configRepo.clearRemoteCacheMarker()
                    if (previous != saved || newDavPassword != null || newFloccusPassphrase != null) revision++
                    SaveOutcome.Success(snapshotChanged, previous != saved || newFloccusPassphrase != null)
                }
            }
            when (outcome) {
                is SaveOutcome.Success -> {
                    if (outcome.clearSnapshots) snapshots = emptyList()
                    if (outcome.clearPendingMirror) {
                        cancelPendingMirror()
                        cancelRemoval()
                    }
                    refreshStatus()
                    reconcileJobs()
                    refreshSecretPresenceAsync()
                    if (announceSaved) message(appContext.getString(R.string.webdav_status_saved))
                }
                SaveOutcome.Busy -> message(appContext.getString(R.string.ui_in_progress))
                SaveOutcome.DiskError -> message(appContext.getString(R.string.cloud_save_failed))
                SaveOutcome.InvalidPassphrase -> message(appContext.getString(R.string.bookmark_sync_invalid))
                SaveOutcome.InvalidConfig -> {
                    message(appContext.getString(R.string.webdav_status_invalid_config))
                }
                SaveOutcome.KeystoreError -> {
                    refreshSecretPresenceAsync()
                    message(appContext.getString(R.string.cloud_password_keystore_error))
                }
            }
            onDone(outcome is SaveOutcome.Success)
        }
    }

    private fun reconcileJobs() {
        app?.let { CloudJob.schedule(it, configRepo.load()) }
    }

    private fun saveOptions(onDone: () -> Unit, change: (CloudSyncConfig) -> Unit) {
        val generation = SettingsTransfer.importGeneration
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    saveMutex.withLock {
                        if (SettingsTransfer.importing || generation != SettingsTransfer.importGeneration) throw SettingsTransfer.ImportInProgress()
                        change(configRepo.load())
                        revision++
                    }
                }
                cancelPendingMirror()
                cancelRemoval()
                refreshStatus()
                reconcileJobs()
                onDone()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: SettingsTransfer.ImportInProgress) { message(appContext.getString(R.string.ui_in_progress)) }
            catch (_: Exception) {
                refreshStatus()
                message(appContext.getString(R.string.cloud_save_failed))
            }
        }
    }

    private fun validateBookmarkOptions(cfg: CloudSyncConfig) {
        require(!cfg.autoSyncOnStart || (cfg.serverUrl.isNotBlank() && cfg.username.isNotBlank() && cfg.bookmarkPath.isNotEmpty()))
        require(cfg.folderId >= 0 || (cfg.folderId == CloudSyncConfig.MISSING_FOLDER && !cfg.autoSyncOnStart))
        require(cfg.bookmarkStrategy != CloudBookmarkStrategy.MIRROR || cfg.folderId == 0L)
    }

    fun savePreferencesOnly(
        keepSnapshots: Int,
        bookmarkFormat: CloudBookmarkFormat,
        bookmarkEncryption: CloudBookmarkEncryption,
        respectLock: Boolean,
        strategy: CloudBookmarkStrategy,
        autoSync: Boolean,
        folderId: Long = config.folderId,
        libraryRevision: Long = config.libraryRevision,
        onDone: () -> Unit = {},
    ) = saveOptions(onDone) { previous ->
        if (previous.libraryRevision != libraryRevision) throw SettingsTransfer.ImportInProgress()
        val updated = previous.copy(
            keepSnapshots = keepSnapshots.coerceIn(1, 50),
            bookmarkFormat = bookmarkFormat, bookmarkEncryption = bookmarkEncryption, respectLockFile = respectLock,
            bookmarkStrategy = strategy, autoSyncOnStart = autoSync && strategy != CloudBookmarkStrategy.MIRROR, folderId = folderId,
        )
        validateBookmarkOptions(updated)
        require(!updated.autoSyncOnStart || secretStore.load().webdavPassword.isNotEmpty())
        configRepo.save(updated)
    }

    fun clearFloccusPassphrase(onDone: () -> Unit = {}) = saveOptions({
        refreshSecretPresenceAsync()
        message(appContext.getString(R.string.webdav_status_saved))
        onDone()
    }) { previous ->
        secretStore.updatingSecrets(floccus = "") {
            configRepo.save(previous.copy(bookmarkEncryption = CloudBookmarkEncryption.NONE))
        }
        configRepo.clearRemoteCacheMarker()
    }

    fun clearCorruptedSecrets(onDone: () -> Unit = {}) = saveOptions({
        refreshSecretPresenceAsync()
        message(appContext.getString(R.string.webdav_status_saved))
        onDone()
    }) { previous ->
        secretStore.load()
        secretStore.clearUnreadableSecrets()
        val remaining = secretStore.load()
        val missingDav = remaining.webdavPassword.isEmpty()
        val disableAutoSync = previous.autoSyncOnStart && (missingDav ||
            (previous.bookmarkEncryption == CloudBookmarkEncryption.FLOCCUS && remaining.floccusPassphrase.isBlank()))
        val disableBackup = previous.backupDays > 0 && (missingDav || remaining.backupPassword.isBlank())
        val updated = previous.copy(
            autoSyncOnStart = if (disableAutoSync) false else previous.autoSyncOnStart,
            backupDays = if (disableBackup) 0 else previous.backupDays,
        )
        if (disableBackup && remaining.backupPassword.isNotEmpty()) {
            secretStore.updatingSecrets(backup = "") { configRepo.save(updated) }
        } else if (updated != previous) {
            configRepo.save(updated)
        }
    }

    fun setAutomaticBackup(days: Int, password: CharArray? = null) {
        val value = password?.concatToString()
        saveOptions({}) { previous ->
            require(days == 0 || days == 1 || days == 7)
            val secrets = secretStore.load()
            if (days != 0) {
                require(previous.serverUrl.isNotBlank() && previous.username.isNotBlank() && secrets.webdavPassword.isNotEmpty())
                require(!(value ?: secrets.backupPassword).isBlank())
            }
            secretStore.updatingSecrets(backup = if (days == 0) "" else value) {
                configRepo.save(previous.copy(backupDays = days))
            }
        }
    }

    /** A failed test must not repoint existing automatic jobs to the draft server. */
    fun testConnection(url: String, username: String, password: String, allowHttp: Boolean) {
        if (busy) return
        scope.launch {
            busy = true
            try {
                val (cfg, secrets) = credentials()
                val draft = cfg.copy(serverUrl = url.trim(), username = username.trim(), allowCleartextHttp = allowHttp)
                val token = password.ifEmpty {
                    if (sameWebDavOrigin(cfg.serverUrl, draft.serverUrl) && cfg.username == draft.username)
                        secrets.webdavPassword else ""
                }
                if (token.isEmpty() || draft.username.isBlank()) {
                    message(appContext.getString(R.string.webdav_status_missing_password))
                    return@launch
                }
                makeClient(draft, token).propfind("", depth = 0)
                message(appContext.getString(R.string.webdav_status_connected))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) { message(failureReason(e)) }
            finally { busy = false }
        }
    }

    fun uploadEncryptedBackup(encryptionPassword: CharArray) {
        // SecretDialog wipes its own CharArray as soon as onSubmit returns; copy synchronously first.
        val ownedPassword = encryptionPassword.copyOf()
        if (busy || isImportRunning()) {
            ownedPassword.fill('\u0000')
            if (isImportRunning()) message(appContext.getString(R.string.ui_in_progress))
            return
        }
        val pw = passwords
        if (pw == null) {
            ownedPassword.fill('\u0000')
            return
        }
        busy = true
        // PasswordAccess owns pending-unlock lifetime and calls onCancel on dismiss/clear/stop.
        pw.run(onCancel = {
            ownedPassword.fill('\u0000')
            busy = false
        }) {
            try {
                val (pruned, items) = upload(ownedPassword, snapshotTabs()) ?: return@run
                snapshots = items
                refreshStatus()
                message(appContext.getString(R.string.cloud_upload_done, pruned))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) { message(failureReason(e, backup = true)) }
            finally {
                ownedPassword.fill('\u0000')
                busy = false
            }
        }
    }

    internal suspend fun backupIfDue() {
        upload(null, null)
    }

    private suspend fun upload(
        manualPassword: CharArray?, tabs: Bundle?,
    ): Pair<Int, List<CloudSnapshot>>? = withContext(Dispatchers.IO) {
        val scheduled = manualPassword == null
        uploadMutex.withLock {
            val (cfg, secrets) = credentials()
            fun stillAuthorized(): Boolean {
                val current = configRepo.load()
                val savedSecrets = secretStore.load()
                return cfg.serverUrl == current.serverUrl && cfg.username == current.username &&
                    cfg.backupSubdir == current.backupSubdir && (!scheduled || current.backupDue()) &&
                    secrets.webdavPassword == savedSecrets.webdavPassword &&
                    (!scheduled || secrets.backupPassword == savedSecrets.backupPassword)
            }
            if (scheduled && (!cfg.backupDue() || !automaticAllowed())) return@withLock null
            checkKeystore()
            if (secrets.webdavPassword.isEmpty()) {
                throw UserNotice(appContext.getString(R.string.webdav_status_missing_password))
            }
            val client = makeClient(cfg, secrets.webdavPassword)
            val subdir = CloudSnapshotPolicy.normalizeSubdir(cfg.backupSubdir)
            val version = appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName.orEmpty()
            val target = File(requireNotNull(app).cloudTasks.snapshotCache, "webdav-upload-${UUID.randomUUID()}.pb")
            val password = manualPassword ?: secrets.backupPassword.toCharArray()
            try {
                require(password.isNotEmpty())
                val export = SettingsTransfer.withCloudLibrary {
                    if (isImportRunning()) throw SettingsTransfer.ImportInProgress()
                    val transfer = requireNotNull(app).settingsTransfer
                    if (scheduled) transfer.collectScheduledBackup(version)
                    else transfer.collectMigration(version, requireNotNull(tabs))
                }
                target.outputStream().buffered().use { EncryptedBackup.encode(export, password, it) }
                currentCoroutineContext().ensureActive()
                if (!saveMutex.withLock { stillAuthorized() && (!scheduled || automaticAllowed()) }) return@withLock null
                val now = System.currentTimeMillis()
                val name = CloudSnapshotPolicy.snapshotFileName(now)
                client.ensureCollection(subdir)
                if (!saveMutex.withLock { stillAuthorized() && (!scheduled || automaticAllowed()) }) return@withLock null
                client.put("$subdir/$name", target, createOnly = true)
                val keep = saveMutex.withLock {
                    if (!stillAuthorized()) return@withContext null
                    configRepo.recordBackup(now)
                    configRepo.load().keepSnapshots
                }
                // Only prune a successful upload. A failed refresh must not hide a completed backup.
                if (scheduled && !automaticAllowed()) return@withContext 0 to emptyList()
                var deleted = 0
                var items = emptyList<CloudSnapshot>()
                try {
                    val listed = client.list(subdir)
                    items = cloudSnapshotItems(listed)
                    if (items.any { it.fileName == name }) {
                        val old = CloudSnapshotPolicy.pruneCandidates(items.map { it.fileName }, keep, name)
                        val byName = listed.associateBy { it.path.substringAfterLast('/') }
                        for (file in old) {
                            if (configRepo.load().let { it.keepSnapshots != keep || it.serverUrl != cfg.serverUrl || it.username != cfg.username }) break
                            val entry = byName.getValue(file)
                            val strongTag = entry.etag?.takeIf(::strongEtag)
                            // A weak tag cannot guard DELETE. Keep the listed revision if there is no date to check.
                            if (strongTag == null && entry.lastModified == null) continue
                            if (client.delete(entry.path, strongTag, entry.lastModified)) {
                                deleted++
                                items = items.filterNot { it.remotePath == entry.path }
                            }
                        }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* Next upload retries listing and retention. */ }
                deleted to items
            } finally {
                password.fill('\u0000')
                target.delete()
            }
        }
    }

    fun refreshSnapshots(silent: Boolean = false) {
        if (busy) return
        scope.launch {
            busy = true
            try {
                withClient { client ->
                    val subdir = CloudSnapshotPolicy.normalizeSubdir(configRepo.load().backupSubdir)
                    snapshots = try {
                        loadSnapshotItems(client, subdir)
                    } catch (e: WebDavHttpException) {
                        // A read-only refresh must never create directories via MKCOL; 404 simply means no backups yet.
                        if (e.code == 404) emptyList() else throw e
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) { if (!silent) message(failureReason(e)) }
            finally { busy = false }
        }
    }

    fun deleteSnapshot(item: CloudSnapshot) {
        if (busy) return
        scope.launch {
            busy = true
            try {
                withClient { client ->
                    client.delete(item.remotePath)
                    snapshots = snapshots.filterNot { it.remotePath == item.remotePath }
                    message(appContext.getString(R.string.cloud_snapshot_deleted))
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) { message(failureReason(e)) }
            finally { busy = false }
        }
    }

    /** Streams the chosen snapshot into the private cache, then hands it to the local import preview flow. */
    fun restoreSnapshot(item: CloudSnapshot) {
        if (busy) return
        if (isImportRunning() || settingsDocuments?.canImportCloudSnapshot() == false) {
            message(appContext.getString(R.string.ui_in_progress))
            return
        }
        scope.launch {
            busy = true
            var dest: File? = null
            try {
                val (cfg, secrets) = credentials()
                checkKeystore()
                if (secrets.webdavPassword.isEmpty()) throw UserNotice(appContext.getString(R.string.webdav_status_missing_password))
                val client = makeClient(cfg, secrets.webdavPassword)
                val target = File(app?.cloudTasks?.snapshotCache ?: appContext.cacheDir, "webdav-restore-${UUID.randomUUID()}.pb")
                dest = target
                client.getToFile(item.remotePath, target, maxBytes = WebDavClient.DEFAULT_MAX_DOWNLOAD_BYTES)
                if (!isForeground()) {
                    message(appContext.getString(R.string.cloud_restore_cancelled_background))
                    return@launch
                }
                val sd = settingsDocuments ?: return@launch
                if (sd.importFromCloudSnapshot(target)) {
                    dest = null // ownership moved to SettingsDocuments (deleted after decode/cancel/onDestroy)
                } else {
                    message(appContext.getString(R.string.ui_in_progress))
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) { message(failureReason(e)) }
            finally {
                dest?.let { f -> withContext(NonCancellable + Dispatchers.IO) { f.delete() } }
                busy = false
            }
        }
    }

    fun syncBookmarksNow() = launchBookmarkPull(null)

    fun cancelRemoval() {
        pendingRemoval = null
        removalCount = null
    }

    fun confirmRemoval() {
        val review = pendingRemoval ?: return
        launchBookmarkPull(review)
    }

    private fun launchBookmarkPull(approval: RemovalReview?) {
        if (busy) {
            message(appContext.getString(R.string.ui_in_progress))
            return
        }
        if (approval != null) cancelRemoval()
        bookmarkPullJob?.cancel()
        bookmarkPullJob = scope.launch {
            busy = true
            try {
                handleBookmarkPullResult(performBookmarkPull(false, approval))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) { config = configRepo.load(); message(failureReason(e)) }
            finally { busy = false }
        }
    }

    private fun automaticAllowed(): Boolean = app?.privacyMode?.let { !it.isIncognito && !it.isTransitioning } ?: true

    internal suspend fun runAutomaticSync(): Boolean {
        try {
            return performBookmarkPull(true, requireEnabled = true) !is PullResult.Locked
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            return false
        } finally {
            app?.cloudTasks?.refresh()
        }
    }

    internal suspend fun performBookmarkPull(
        fromAutoStart: Boolean, approval: RemovalReview? = null, requireEnabled: Boolean = false,
    ): PullResult = withContext(Dispatchers.IO) {
        bookmarkSyncMutex.withLock {
            val version = revision
            val generation = SettingsTransfer.importGeneration
            val libraryRevision = configRepo.libraryRevision
            try {
                val result = performBookmarkPullLocked(fromAutoStart, approval, requireEnabled, version, generation)
                val note = when (result) {
                    PullResult.Locked -> appContext.getString(R.string.bookmark_sync_lock_held)
                    is PullResult.Failure -> result.reason
                    else -> null
                }
                if (note != null) recordBookmarkStatus(version, generation, false, note, libraryRevision)
                result
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) {
                recordBookmarkStatus(version, generation, false, failureReason(e), libraryRevision)
                throw e
            }
        }
    }

    private suspend fun recordBookmarkStatus(version: Long, generation: Long, ok: Boolean, note: String, libraryRevision: Long) {
        saveMutex.withLock {
            if (version == revision && generation == SettingsTransfer.importGeneration &&
                libraryRevision == configRepo.libraryRevision && !isImportRunning()) {
                configRepo.recordSyncStatus(System.currentTimeMillis(), ok, note)
            }
        }
    }

    private suspend fun performBookmarkPullLocked(
        fromAutoStart: Boolean, approval: RemovalReview?, requireEnabled: Boolean, version: Long, generation: Long,
    ): PullResult {
        if (isImportRunning()) return PullResult.Failure(appContext.getString(R.string.ui_in_progress))
        val (cfg, secrets) = credentials()
        if (requireEnabled && (!cfg.autoSyncOnStart || !automaticAllowed())) return PullResult.Unchanged
        if (fromAutoStart && cfg.bookmarkStrategy == CloudBookmarkStrategy.MIRROR) {
            val note = appContext.getString(R.string.bookmark_auto_mirror_skipped)
            recordBookmarkStatus(version, generation, true, note, cfg.libraryRevision)
            return PullResult.Unchanged
        }
        if (cfg.bookmarkPath.isBlank()) return PullResult.Failure(appContext.getString(R.string.bookmark_sync_no_path))
        if (secretStore.lastLoadKeyError) return PullResult.Failure(appContext.getString(R.string.cloud_password_keystore_error))
        if (secrets.webdavPassword.isEmpty()) return PullResult.Failure(appContext.getString(R.string.webdav_status_missing_password))
        if (cfg.folderId != 0L && (cfg.bookmarkStrategy == CloudBookmarkStrategy.MIRROR ||
                pullBookmarks.getFolders().none { it.id == cfg.folderId })) {
            return PullResult.Failure(appContext.getString(R.string.bookmark_scope_missing))
        }
        fun current() = !isImportRunning() && revision == version && generation == SettingsTransfer.importGeneration &&
            cfg.libraryRevision == configRepo.libraryRevision &&
            (!requireEnabled || (automaticAllowed() && configRepo.load().autoSyncOnStart))
        if (!current()) return PullResult.Failure(appContext.getString(R.string.bookmark_sync_changed))
        val relPath = CloudSnapshotPolicy.requireSafeRelativeFilePath(cfg.bookmarkPath).trim('/')
        val passphrase = if (cfg.bookmarkEncryption == CloudBookmarkEncryption.FLOCCUS) {
            secrets.floccusPassphrase.takeIf { it.isNotBlank() } ?: return PullResult.Failure(appContext.getString(R.string.bookmark_sync_invalid))
        } else null
        val client = makeClient(cfg, secrets.webdavPassword)
        val lock = BookmarkSyncLock(appContext, cfg, client, relPath)
        if (!lock.available()) return PullResult.Locked
        if (cfg.bookmarkStrategy == CloudBookmarkStrategy.TWO_WAY) {
            return TwoWaySync(appContext, cfg, relPath, client, passphrase,
                configRepo, pullBookmarks, generation, lock, ::current).run(fromAutoStart, approval)
        }
        suspend fun recordIfCurrent(note: String, etag: String? = null, modified: String? = null) {
            saveMutex.withLock {
                if (current()) configRepo.recordSyncStatus(System.currentTimeMillis(), true, note, etag, modified)
            }
        }
        val statMeta = client.stat(relPath) ?: return PullResult.Failure(appContext.getString(R.string.bookmark_file_missing, relPath))
        val remoteUnchanged = fromAutoStart && when {
            statMeta.etag != null -> cfg.lastBookmarkEtag.isNotBlank() &&
                statMeta.etag == cfg.lastBookmarkEtag &&
                (statMeta.lastModified == null || cfg.lastBookmarkModified.isBlank() ||
                    statMeta.lastModified == cfg.lastBookmarkModified)
            statMeta.lastModified != null -> cfg.lastBookmarkModified.isNotBlank() &&
                statMeta.lastModified == cfg.lastBookmarkModified
            else -> false
        }
        if (!current()) return PullResult.Failure(appContext.getString(R.string.bookmark_sync_changed))
        if (remoteUnchanged) {
            recordIfCurrent(appContext.getString(R.string.bookmark_sync_unchanged))
            return PullResult.Unchanged
        }
        val (body, getMeta) = client.getText(relPath, maxBytes = BOOKMARK_DOWNLOAD_MAX_BYTES)
        val parsed = BookmarkFileParser.parse(
            text = body,
            format = BookmarkSyncFormat.valueOf(cfg.bookmarkFormat.name),
            passphrase = passphrase,
            allowPlaintextMigration = false,
            fileName = relPath.substringAfterLast('/'),
            legacySalt = relPath,
        )
        if (parsed.entries.isEmpty() && parsed.folders.isEmpty()) {
            return PullResult.Failure(appContext.getString(R.string.bookmark_sync_empty_file))
        }
        val etag = getMeta.etag ?: statMeta.etag
        val modified = getMeta.lastModified ?: statMeta.lastModified
        if (cfg.bookmarkStrategy == CloudBookmarkStrategy.MIRROR) {
            return PullResult.NeedMirrorConfirm(parsed, etag, modified, version, generation, cfg.libraryRevision)
        }
        return SettingsTransfer.withCloudLibrary {
            currentCoroutineContext().ensureActive()
            if (!current()) return@withCloudLibrary PullResult.Failure(appContext.getString(R.string.bookmark_sync_changed))
            val inserted = pullBookmarks.importBookmarks(parsed.entries, parsed.folders, root = cfg.folderId, fromSync = true)
            val skipped = parsed.skipped + parsed.entries.size - inserted
            val note = appContext.getString(R.string.bookmark_sync_merged, inserted, skipped)
            recordIfCurrent(note, etag.orEmpty(), modified.orEmpty())
            PullResult.Applied(note)
        }
    }

    private fun handleBookmarkPullResult(result: PullResult) {
        when (result) {
            PullResult.Unchanged -> config = configRepo.load()
            PullResult.Locked -> {
                val note = appContext.getString(R.string.bookmark_sync_lock_held)
                config = configRepo.load()
                message(note)
            }
            is PullResult.Applied -> {
                config = configRepo.load()
                onBookmarksChanged()
                message(result.note)
            }
            is PullResult.NeedRemovalConfirm -> {
                pendingRemoval = result.review
                removalCount = result.review.plan.removals + result.review.plan.urlReplacements
            }
            is PullResult.NeedMirrorConfirm -> {
                pendingMirror = result
                val prompt = appContext.getString(R.string.bookmark_mirror_confirm_msg, result.parsed.entries.size, result.parsed.skipped)
                pendingMirrorPrompt = prompt
            }
            is PullResult.Failure -> {
                config = configRepo.load()
                message(result.reason)
            }
        }
    }

    private enum class MirrorResult { APPLIED, BUSY, STALE }

    fun confirmPendingMirror() {
        if (busy || isImportRunning()) {
            if (isImportRunning()) message(appContext.getString(R.string.ui_in_progress))
            return
        }
        val pending = pendingMirror ?: return
        val prompt = pendingMirrorPrompt
        pendingMirror = null
        pendingMirrorPrompt = null
        scope.launch {
            busy = true
            try {
                var note = ""
                val applied = withContext(NonCancellable + Dispatchers.IO) {
                    bookmarkSyncMutex.withLock {
                        if (isImportRunning()) return@withLock MirrorResult.BUSY
                        SettingsTransfer.tryWithCloudLibrary {
                            saveMutex.withLock save@{
                                if (pending.version != revision || pending.generation != SettingsTransfer.importGeneration ||
                                    pending.libraryRevision != configRepo.libraryRevision)
                                    return@save MirrorResult.STALE
                                if (isImportRunning()) return@save MirrorResult.BUSY
                                val count = pullBookmarks.replaceAllBookmarks(pending.parsed.entries, pending.parsed.folders)
                                note = appContext.getString(R.string.bookmark_sync_mirrored, count,
                                    pending.parsed.skipped + pending.parsed.entries.size - count)
                                configRepo.recordSyncStatus(System.currentTimeMillis(), true, note, pending.etag, pending.lastModified)
                                MirrorResult.APPLIED
                            }
                        } ?: MirrorResult.BUSY
                    }
                }
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (applied == MirrorResult.APPLIED) {
                        config = configRepo.load()
                        onBookmarksChanged()
                        message(note)
                    } else if (applied == MirrorResult.STALE || pending.version != revision ||
                        pending.generation != SettingsTransfer.importGeneration) {
                        message(appContext.getString(R.string.bookmark_sync_changed))
                    } else {
                        if (pendingMirror == null) {
                            pendingMirror = pending
                            pendingMirrorPrompt = prompt
                        }
                        message(appContext.getString(R.string.ui_in_progress))
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) {
                val note = failureReason(e)
                withContext(Dispatchers.IO) {
                    recordBookmarkStatus(pending.version, pending.generation, false, note, pending.libraryRevision)
                }
                config = configRepo.load()
                message(note)
            }
            finally { busy = false }
        }
    }

    fun cancelPendingMirror() {
        pendingMirror = null
        pendingMirrorPrompt = null
    }

    internal sealed interface PullResult {
        data object Unchanged : PullResult
        data object Locked : PullResult
        data class Applied(val note: String) : PullResult
        data class NeedMirrorConfirm(val parsed: BookmarkImport, val etag: String?, val lastModified: String?,
            val version: Long, val generation: Long, val libraryRevision: Long) : PullResult
        data class NeedRemovalConfirm(val review: RemovalReview) : PullResult
        data class Failure(val reason: String) : PullResult
    }

    private class UserNotice(val text: String) : Exception()

    private fun failureReason(error: Exception, backup: Boolean = false): String = when (error) {
        is WebDavHttpException -> if (error.code == 401 || error.code == 403) appContext.getString(R.string.webdav_error_auth)
            else appContext.getString(R.string.webdav_error_generic, "HTTP ${error.code}")
        is SettingsTransfer.ImportInProgress -> appContext.getString(R.string.ui_in_progress)
        is UserNotice -> error.text
        is WebDavException, is java.io.IOException -> appContext.getString(R.string.webdav_cannot_connect)
        else -> appContext.getString(if (backup) R.string.settings_backup_failed else R.string.bookmark_sync_invalid)
    }

    private suspend fun credentials(): Pair<CloudSyncConfig, CloudSecrets> =
        withContext(Dispatchers.IO) { saveMutex.withLock { configRepo.load() to secretStore.load() } }

    private suspend fun withClient(block: suspend (WebDavClient) -> Unit) {
        val (cfg, secrets) = credentials()
        if (cfg.serverUrl.isBlank() || cfg.username.isBlank()) {
            throw UserNotice(appContext.getString(R.string.webdav_status_missing_fields))
        }
        checkKeystore()
        if (secrets.webdavPassword.isEmpty()) {
            throw UserNotice(appContext.getString(R.string.webdav_status_missing_password))
        }
        block(makeClient(cfg, secrets.webdavPassword))
    }

    private fun checkKeystore() {
        if (secretStore.lastLoadKeyError) throw UserNotice(appContext.getString(R.string.cloud_password_keystore_error))
    }

    private fun makeClient(cfg: CloudSyncConfig, password: String): WebDavClient = WebDavClient(
        WebDavConfig(
            baseUrl = cfg.serverUrl.trim(),
            username = cfg.username.trim(),
            password = password,
            allowCleartextHttp = cfg.allowCleartextHttp,
        ),
    )

    private suspend fun loadSnapshotItems(client: WebDavClient, subdir: String): List<CloudSnapshot> =
        cloudSnapshotItems(client.list(subdir))

    companion object {
        internal val saveMutex = kotlinx.coroutines.sync.Mutex()
        @Volatile private var revision = 0L
        private val uploadMutex = kotlinx.coroutines.sync.Mutex()
        private val bookmarkSyncMutex = kotlinx.coroutines.sync.Mutex()
        internal const val BOOKMARK_DOWNLOAD_MAX_BYTES = BookmarkHtml.MAX_BYTES * 4L / 3L + 1024L * 1024L
    }
}

internal fun webDavOrigin(url: String): String? {
    val parsed = url.trim().toHttpUrlOrNull() ?: return null
    return "${parsed.scheme}://${parsed.host}:${parsed.port}"
}

internal fun webDavHttpOrigin(url: String): String? {
    val parsed = url.trim().toHttpUrlOrNull() ?: return null
    return if (parsed.scheme == "http") "${parsed.scheme}://${parsed.host}:${parsed.port}" else null
}

internal fun sameWebDavOrigin(a: String, b: String): Boolean {
    val oa = webDavOrigin(a)
    val ob = webDavOrigin(b)
    return oa != null && oa == ob
}

/** Maps directory entries to snapshots using URL basenames; DAV displayname is only a label and never an identity. */
internal fun cloudSnapshotItems(entries: List<com.purebrowser.webdav.WebDavEntry>): List<CloudSnapshot> =
    entries.mapNotNull { entry ->
        val name = entry.path.substringAfterLast('/')
        if (entry.isCollection || !CloudSnapshotPolicy.isSnapshotName(name)) null
        else {
            val core = name.removePrefix(CloudSnapshotPolicy.SNAPSHOT_PREFIX).removeSuffix(CloudSnapshotPolicy.SNAPSHOT_SUFFIX)
            val label = runCatching {
                SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                }.parse(core)?.let { parsed ->
                    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(parsed)
                }
            }.getOrNull() ?: entry.lastModified.orEmpty()
            CloudSnapshot(entry.path, name, entry.contentLength, label)
        }
    }.sortedByDescending { it.fileName }
