package com.purebrowser.cloud

import android.content.Context
import com.purebrowser.data.commitConfirmed
import com.purebrowser.webdav.WebDavClient
import com.purebrowser.webdav.WebDavHttpException
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray

/** Access is serialized by the process-wide bookmark sync mutex. */
internal class BookmarkSyncLock(
    context: Context, cfg: CloudSyncConfig, private val client: WebDavClient, bookmarkPath: String,
) {
    val path = "$bookmarkPath.lock"
    private val prefs = context.getSharedPreferences("bookmark_sync_locks", Context.MODE_PRIVATE)
    private val key = JSONArray(listOf(cfg.serverUrl, cfg.username, bookmarkPath)).toString()

    fun prepare(): String {
        val token = "PureBrowser-" + UUID.randomUUID()
        // PUT may reach the server even when we never receive its response.
        prefs.commitConfirmed(mapOf(key to token))
        return token
    }

    // Check the server on a private sibling before publishing a lock shared with desktop clients.
    // A server without strong validators must never be left with an undeletable shared lock.
    suspend fun supportsLock(): Boolean {
        val probeKey = "probe:$key"
        val token = prefs.getString(probeKey, null) ?: UUID.randomUUID().toString().also {
            prefs.commitConfirmed(mapOf(probeKey to it))
        }
        val probe = "$path.$token.lock"
        return try {
            val createdTag = try {
                client.putRevision(probe, token.toByteArray(), null, "text/plain")
            } catch (e: WebDavHttpException) {
                if (e.code != 412) throw e
                null // A previous probe can still exist after a failed DELETE or process exit.
            }
            val check = runCatching {
                val (owner, info) = client.getText(probe, 4096)
                if (owner != token) {
                    // Leave the foreign file untouched. A later sync can probe a new private path.
                    prefs.commitConfirmed(mapOf(probeKey to null))
                    return false
                }
                info.etag
            }
            // A successful conditional PUT can supply a validator even if the subsequent GET fails.
            // With neither validator, leave this one private file for a later attempt.
            val validator = check.getOrNull()?.takeIf(::strongEtag) ?: createdTag?.takeIf(::strongEtag)
            if (validator == null) {
                check.getOrThrow()
                return false
            }
            withContext(NonCancellable) {
                try {
                    client.delete(probe, validator)
                } catch (cleanup: Exception) {
                    val readError = check.exceptionOrNull() ?: throw cleanup
                    readError.addSuppressed(cleanup)
                }
            }
            strongEtag(check.getOrThrow())
        } catch (e: WebDavHttpException) {
            if (e.code != 412 && e.code != 404) throw e
            false
        }
    }

    suspend fun available(): Boolean {
        if (client.stat(path) == null) return true
        val token = prefs.getString(key, null) ?: return false
        return release(token)
    }

    suspend fun release(token: String): Boolean {
        try {
            val (owner, info) = client.getText(path, 4096)
            if (owner != token || !strongEtag(info.etag)) return false
            client.delete(path, requireNotNull(info.etag))
        } catch (e: WebDavHttpException) {
            if (e.code == 412) return false
            if (e.code != 404) throw e
        }
        prefs.commitConfirmed(mapOf(key to null))
        return true
    }
}

internal fun strongEtag(etag: String?): Boolean = etag != null && etag.length >= 2 &&
    etag.startsWith('"') && etag.endsWith('"') && etag.substring(1, etag.lastIndex).all { it.code == 0x21 || it.code in 0x23..0x7e }
