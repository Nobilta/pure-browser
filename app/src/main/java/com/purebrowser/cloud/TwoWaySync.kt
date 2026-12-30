package com.purebrowser.cloud

import android.content.Context
import com.purebrowser.R
import com.purebrowser.backup.SettingsTransfer
import com.purebrowser.cloud.CloudSyncCoordinator.PullResult
import com.purebrowser.data.BookmarkManager
import com.purebrowser.webdav.BookmarkFileParser
import com.purebrowser.webdav.FloccusCrypto
import com.purebrowser.webdav.WebDavClient
import com.purebrowser.webdav.WebDavHttpException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Confirmation applies to just these rows and this revision. Never reuse it after another edit. */
internal data class RemovalReview(
    val local: LocalTree, val plan: MergePlan, val path: String, val revision: String?, val generation: Long,
)

internal class TwoWaySync(
    private val context: Context,
    private val cfg: CloudSyncConfig,
    private val path: String,
    private val client: WebDavClient,
    private val passphrase: String?,
    private val repo: CloudSyncSettingsRepository,
    library: BookmarkManager,
    private val generation: Long,
    private val lock: BookmarkSyncLock,
    private val current: () -> Boolean,
) {
    private val store = BookmarkSyncStore(library, cfg)
    private fun fail(id: Int) = PullResult.Failure(context.getString(id))

    suspend fun run(auto: Boolean, approval: RemovalReview?): PullResult {
        if (cfg.bookmarkFormat == CloudBookmarkFormat.HTML || path.endsWith(".html", true) || path.endsWith(".htm", true)) {
            return fail(R.string.bookmark_sync_unsupported)
        }
        if (cfg.bookmarkEncryption == CloudBookmarkEncryption.FLOCCUS && passphrase.isNullOrBlank()) {
            return fail(R.string.bookmark_sync_invalid)
        }
        repeat(2) {
            try {
                return attempt(auto, approval)
            } catch (e: WebDavHttpException) {
                if (e.code != 412) throw e
            }
        }
        return fail(R.string.bookmark_sync_changed)
    }

    // Keep the input DOM out of scope before parsing the serialized result for the round-trip check.
    private fun prepare(local: LocalTree, remoteText: String?): Pair<MergePlan, String?>? {
        val xml = remoteText?.let {
            BookmarkFileParser.decode(it, passphrase, path, !local.linked || local.plaintextLinked)
        } ?: SyncXbel.EMPTY
        val file = SyncXbel(xml, local.baseline.keys)
        if (file.mayHaveLostIds) return null
        val plan = mergeBookmarks(local, file.items, context.getString(R.string.bookmark_conflicts),
            file.protectedParents, file.desktopOnlyIds, file::nextId)
        val rewrite = remoteText == null || file.assignedIds ||
            plan.items.associateBy { it.id } != file.items.associateBy { it.id } ||
            (passphrase != null && !FloccusCrypto.isEnvelope(remoteText))
        return plan to if (rewrite) file.write(plan.items) else null
    }

    private suspend fun attempt(auto: Boolean, approval: RemovalReview?): PullResult {
        val local = store.snapshot()
        val remote = try {
            client.getText(path, CloudSyncCoordinator.BOOKMARK_DOWNLOAD_MAX_BYTES)
        } catch (e: WebDavHttpException) {
            if (e.code != 404) throw e
            null
        }
        if (remote == null && local.linked) {
            return PullResult.Failure(context.getString(R.string.bookmark_file_missing, path))
        }
        // Null means mayHaveLostIds; retrying unchanged bytes cannot clear that, so do not ask for a blind retry.
        val (plan, updated) = prepare(local, remote?.first) ?: return fail(R.string.bookmark_sync_missing_ids)
        val etag = remote?.second?.etag
        if (plan.needsReview) {
            val review = RemovalReview(local, plan, path, etag, generation)
            if (auto) return fail(R.string.bookmark_sync_pause)
            if (approval != review) return PullResult.NeedRemovalConfirm(review)
        }
        val rewrite = updated != null
        if (rewrite && remote != null && !strongEtag(etag)) return fail(R.string.bookmark_sync_server)
        val payload = updated?.let {
            require(SyncXbel(it, emptySet()).items.associateBy { row -> row.id } == plan.items.associateBy { row -> row.id })
            if (passphrase != null) FloccusCrypto.encryptEnvelope(passphrase, it) else it
        }
        currentCoroutineContext().ensureActive()
        if (!current()) return fail(R.string.bookmark_sync_changed)
        // A slow WebDAV server must not hold up an import or a scheduled library snapshot.
        // Recheck the local tree before sending, then commit against the same library generation.
        suspend fun commit(revision: String?): PullResult = SettingsTransfer.withCloudLibrary(afterUpload = rewrite) {
            CloudSyncCoordinator.saveMutex.withLock {
                if (rewrite) {
                    // A completed PUT must retain its mappings even if automatic sync was switched off.
                    val now = repo.load()
                    if (now.serverUrl != cfg.serverUrl || now.username != cfg.username ||
                        now.bookmarkPath != cfg.bookmarkPath || now.folderId != cfg.folderId ||
                        now.bookmarkStrategy != cfg.bookmarkStrategy || now.libraryRevision != cfg.libraryRevision
                    ) return@withLock fail(R.string.bookmark_sync_changed)
                } else if (!current()) return@withLock fail(R.string.bookmark_sync_changed)
                if (!store.apply(local, plan, uploaded = rewrite)) return@withLock fail(R.string.bookmark_sync_changed)
                val note = context.getString(R.string.bookmark_sync_checked, plan.items.count { !it.folder })
                repo.recordSyncStatus(System.currentTimeMillis(), true, note, revision.orEmpty(),
                    if (rewrite) "" else remote?.second?.lastModified.orEmpty())
                PullResult.Applied(note)
            }
        }
        if (payload == null) return commit(etag)
        if (remote == null && '/' in path) client.ensureCollection(path.substringBeforeLast('/'))
        if (client.stat(lock.path) != null) return PullResult.Locked
        if (!lock.supportsLock()) return fail(R.string.bookmark_sync_server)
        if (!current()) return fail(R.string.bookmark_sync_changed)
        val token = lock.prepare()
        try {
            try {
                client.putRevision(lock.path, token.toByteArray(), null, "text/plain")
            } catch (e: WebDavHttpException) {
                if (e.code in listOf(409, 412, 423)) return PullResult.Locked
                throw e
            }
            val (owner, info) = client.getText(lock.path, 4096)
            if (owner != token) return PullResult.Locked
            if (!strongEtag(info.etag)) return fail(R.string.bookmark_sync_server)
            if (!current() || store.snapshot() != local || !current()) return fail(R.string.bookmark_sync_changed)
            currentCoroutineContext().ensureActive()
            return withContext(NonCancellable) {
                val revision = client.putRevision(path, payload.toByteArray(), etag,
                    if (passphrase != null) "application/json" else "application/xml")
                commit(revision)
            }
        } finally {
            withContext(NonCancellable) { runCatching { lock.release(token) } }
        }
    }
}
