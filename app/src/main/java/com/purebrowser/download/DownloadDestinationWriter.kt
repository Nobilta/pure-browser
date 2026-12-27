package com.purebrowser.download

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.Log
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

internal data class PublishedDownload(
    val uri: Uri,
    val displayName: String,
    /** True for a SAF temporary document that must be renamed after its bytes are complete. */
    val temporary: Boolean = false,
    /** Parent/children URIs used to recover from a same-name rename race. */
    val parentUri: Uri? = null,
    val childrenUri: Uri? = null,
)

/** Publishes verified temporary parts to public Downloads or a persisted SAF tree. */
internal class DownloadDestinationWriter(context: Context) {

    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver

    suspend fun publish(
        settings: DownloadSettings,
        preferredName: String,
        mimeType: String,
        parts: List<File>,
        onProgress: (Int) -> Unit = {},
    ): PublishedDownload = withContext(Dispatchers.IO) {
        require(parts.isNotEmpty()) { "A completed download must contain at least one part" }
        val total = parts.sumOf { it.length() }
        if (settings.destinationMode == DownloadDestinationMode.SYSTEM_DOWNLOADS) {
            val dir = Environment.getExternalStorageDirectory()
            val available = allocatableBytes(appContext, dir)
            if (available > 0 && total > available) throw IOException("Not enough space to save the completed download")
        }
        val published = when (settings.destinationMode) {
            DownloadDestinationMode.SYSTEM_DOWNLOADS -> createInSystemDownloads(
                preferredName,
                mimeType,
            )
            DownloadDestinationMode.CUSTOM_DIRECTORY -> createInCustomDirectory(
                settings,
                preferredName,
                mimeType,
            )
        }

        try {
            val output = resolver.openOutputStream(published.uri, "w")
                ?: throw IOException("Selected destination cannot be opened for writing")
            output.buffered().use { stream ->
                val buffer = ByteArray(COPY_BUFFER_SIZE)
                var copied = 0L
                var lastProgress = -1
                parts.forEach { part ->
                    part.inputStream().buffered().use { input ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count == 0) continue
                            stream.write(buffer, 0, count)
                            copied += count
                            val percent = if (total > 0) (copied.toDouble() / total * 100).toInt().coerceIn(0, 100) else 0
                            if (percent != lastProgress) { lastProgress = percent; onProgress(percent) }
                        }
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            when (settings.destinationMode) {
                DownloadDestinationMode.SYSTEM_DOWNLOADS -> finalizeSystemDownloads(published)
                DownloadDestinationMode.CUSTOM_DIRECTORY -> if (published.temporary) finalizeCustomDirectory(published) else published
            }
        } catch (error: Exception) {
            delete(published.uri.toString())
            throw error
        }
    }

    fun delete(uriString: String?): Boolean {
        val uri = uriString?.toUri() ?: return true
        return try {
            val deleted = if (DocumentsContract.isDocumentUri(appContext, uri)) {
                DocumentsContract.deleteDocument(resolver, uri)
            } else {
                resolver.delete(uri, null, null) > 0
            }
            deleted || isConfirmedMissing(uri)
        } catch (_: java.io.FileNotFoundException) {
            true
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    /** Only returns true when the provider affirmatively confirms the target no longer exists. */
    private fun isConfirmedMissing(uri: Uri): Boolean = try {
        val projection = if (DocumentsContract.isDocumentUri(appContext, uri)) {
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        } else {
            arrayOf(android.provider.BaseColumns._ID)
        }
        val cursor = resolver.query(uri, projection, null, null, null) ?: return false
        cursor.use { !it.moveToFirst() }
    } catch (_: java.io.FileNotFoundException) {
        true
    } catch (_: Exception) {
        false
    }

    private fun createInSystemDownloads(
        preferredName: String,
        mimeType: String,
    ): PublishedDownload {
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/"
        val displayName = uniqueName(preferredName) { candidate ->
            runCatching {
                resolver.query(
                    collection,
                    arrayOf(MediaStore.Downloads._ID),
                    "${MediaStore.Downloads.DISPLAY_NAME} = ? AND " +
                        "${MediaStore.Downloads.RELATIVE_PATH} = ?",
                    arrayOf(candidate, relativePath),
                    null,
                )?.use { it.moveToFirst() } == true
            }.getOrDefault(false)
        }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values)
            ?: throw IOException("Unable to create a file in system Downloads")
        return PublishedDownload(uri, displayName)
    }

    private fun createInCustomDirectory(
        settings: DownloadSettings,
        preferredName: String,
        mimeType: String,
    ): PublishedDownload {
        val treeUri = settings.customTreeUri
            ?.toUri()
            ?: throw IOException("Custom download directory is no longer available")
        val hasWritePermission = resolver.persistedUriPermissions.any {
            it.uri == treeUri && it.isWritePermission
        }
        if (!hasWritePermission) throw IOException("Custom download directory permission expired")

        val treeDocumentId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }
            .getOrElse { throw IOException("Invalid custom download directory", it) }
        val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocumentId)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocumentId)
        val existingNames = HashSet<String>()
        runCatching {
            resolver.query(
                children,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) cursor.getString(0)?.let(existingNames::add)
            }
        }
        val displayName = uniqueName(preferredName, existingNames::contains)
        // Write to a temporary document and rename it only after every byte is copied. A process
        // kill during the copy then leaves a clearly named temp file, never a truncated file under
        // the name the user will open. Providers that do not support rename keep the old direct
        // write path.
        val temporaryName = ".purepart-" + UUID.randomUUID().toString().take(16) + ".part"
        val temporaryUri = DocumentsContract.createDocument(resolver, parent, mimeType, temporaryName)
            ?: throw IOException("Unable to create a file in the selected directory")
        if (supportsRename(temporaryUri)) {
            return PublishedDownload(
                uri = temporaryUri,
                displayName = displayName,
                temporary = true,
                parentUri = parent,
                childrenUri = children,
            )
        }
        Log.w(TAG, "SAF provider cannot rename; writing the final document directly")
        runCatching { DocumentsContract.deleteDocument(resolver, temporaryUri) }
        var candidate = displayName
        val rejected = mutableSetOf<String>()
        repeat(MAX_RENAME_ATTEMPTS) {
            val uri = try { DocumentsContract.createDocument(resolver, parent, mimeType, candidate) }
                catch (_: java.io.FileNotFoundException) { null }
            if (uri != null) return PublishedDownload(uri, displayNameOf(uri) ?: candidate)
            // A provider may reject a case-only collision or race with another writer. Refresh
            // the actual directory after rejection; the first attempt preserves case-sensitive behavior.
            rejected += candidate
            val names = displayNames(children)
            if (names.none { it.equals(candidate, ignoreCase = true) })
                throw IOException("Unable to create a file in the selected directory")
            candidate = uniqueName(displayName) { name ->
                name in rejected || names.any { it.equals(name, ignoreCase = true) }
            }
        }
        throw IOException("Unable to create a unique file in the selected directory")
    }

    private fun supportsRename(uri: Uri): Boolean = runCatching {
        resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_FLAGS), null, null, null)
            ?.use { cursor ->
                cursor.moveToFirst() &&
                    cursor.getInt(0) and DocumentsContract.Document.FLAG_SUPPORTS_RENAME != 0
            } ?: false
    }.getOrDefault(false)

    private fun finalizeCustomDirectory(published: PublishedDownload): PublishedDownload {
        var candidate = published.displayName
        val rejected = mutableSetOf<String>()
        repeat(MAX_RENAME_ATTEMPTS) {
            val renamed = runCatching {
                DocumentsContract.renameDocument(resolver, published.uri, candidate)
            }.getOrNull()
            if (renamed != null) {
                return published.copy(
                    uri = renamed,
                    // Providers may append an extension or de-duplicate after rename. The
                    // download list must show what the provider actually stored.
                    displayName = displayNameOf(renamed) ?: candidate,
                    temporary = false,
                    parentUri = null,
                    childrenUri = null,
                )
            }
            // Another task may have published the same display name while this one was
            // copying. Pick the next free name and retry instead of deleting the completed
            // temporary bytes.
            rejected += candidate
            val names = displayNames(published.childrenUri)
            candidate = uniqueName(published.displayName) { name ->
                name in rejected || names.any { it.equals(name, ignoreCase = true) }
            }
        }
        throw IOException("Selected destination cannot rename the completed file")
    }

    private fun displayNames(childrenUri: Uri?): Set<String> {
        if (childrenUri == null) return emptySet()
        val names = HashSet<String>()
        runCatching {
            resolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) cursor.getString(0)?.let(names::add)
            }
        }
        return names
    }

    private fun displayNameOf(uri: Uri): String? = runCatching {
        resolver.query(
            uri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun finalizeSystemDownloads(published: PublishedDownload): PublishedDownload {
        val updated = resolver.update(
            published.uri,
            ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
            null,
            null,
        )
        if (updated <= 0) throw IOException("Unable to publish completed download")
        // MediaStore may resolve a collision that was invisible to the initial collection query.
        return published.copy(displayName = displayNameOf(published.uri) ?: published.displayName)
    }

    private fun uniqueName(preferredName: String, exists: (String) -> Boolean): String =
        FilenameParser.uniqueName(preferredName, maxAttempts = MAX_DUPLICATE_ATTEMPTS, exists = exists)
            ?: throw IOException("Too many files share this download name")

    private fun allocatableBytes(context: Context, dir: File): Long {
        val manager = context.getSystemService(android.os.storage.StorageManager::class.java)
        val allocatable = runCatching {
            manager?.getAllocatableBytes(manager.getUuidForPath(dir))
        }.getOrNull()
        return if (allocatable != null && allocatable > 0L) allocatable else dir.usableSpace
    }

    private companion object {
        const val TAG = "DownloadDestinationWriter"
        const val COPY_BUFFER_SIZE = 64 * 1024
        const val MAX_DUPLICATE_ATTEMPTS = 10_000
        const val MAX_RENAME_ATTEMPTS = 3
    }
}
