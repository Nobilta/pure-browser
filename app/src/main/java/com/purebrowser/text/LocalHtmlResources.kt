package com.purebrowser.text

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import com.purebrowser.data.commitConfirmed
import java.io.IOException
import java.security.MessageDigest

/** Explicit folder choices are saved preferences, shared by ordinary and private browsing. */
internal object LocalHtmlResources {
    internal const val MAX_SEARCH_DEPTH = 5
    private const val MAX_SEARCH_DIRS = 64
    private const val MAX_SEARCH_CANDIDATES = 64
    private const val MAX_FINGERPRINT_BYTES = 16L * 1024 * 1024

    internal data class SavedDirectory(val tree: Uri, val relativeDir: String)
    private data class Fingerprint(val size: Long, val sha256: ByteArray) {
        fun matches(other: Fingerprint): Boolean = size == other.size && sha256.contentEquals(other.sha256)
    }

    private fun preferences(context: Context) = context.getSharedPreferences("local_html_resources", Context.MODE_PRIVATE)

    fun retainedTrees(context: Context): Set<String> = preferences(context).all
        .filterKeys { it.startsWith("tree:") }.values.filterIsInstance<String>().toSet()

    fun remember(context: Context, file: Uri, tree: Uri, relativeDir: String = "") {
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        context.contentResolver.query(root, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
            ?.use { if (!it.moveToFirst()) throw IOException("Directory unavailable") }
            ?: throw IOException("Directory unavailable")
        // Keep provider queries outside the download cleanup lock. Only taking and saving
        // the grant must be atomic with cleanup.
        synchronized(this) {
            context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val stringTree = tree.toString()
            preferences(context).commitConfirmed(mapOf(
                "file:$file" to stringTree,
                "tree:$tree" to stringTree,
                "dir:$file" to relativeDir.takeIf { it.isNotEmpty() },
            ))
            // A replaced folder keeps no other file binding, so its grant must not stay retained.
            forgetUnused(context)
        }
    }

    /**
     * Drops saved trees whose persisted grant is gone and file bindings whose tree is no longer
     * kept. Only provider-independent grant state is consulted, so a temporarily unavailable
     * provider never deletes a saved authorization. Returns whether the store changed.
     */
    fun forgetUnused(context: Context): Boolean {
        val prefs = preferences(context)
        val all = prefs.all
        val grants = context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }.map { it.uri.toString() }.toSet()
        val fileTrees = all.mapNotNull { (key, value) ->
            (value as? String)?.takeIf { key.startsWith("file:") }
        }.toSet()
        val validTrees = all.mapNotNull { (key, value) ->
            (value as? String)?.takeIf { key.startsWith("tree:") && it in grants && it in fileTrees }
        }.toSet()
        val validFiles = all.mapNotNull { (key, value) ->
            key.takeIf { it.startsWith("file:") && (value as? String) in validTrees }
        }.toSet()
        val updates = HashMap<String, Any?>()
        all.forEach { (key, value) ->
            val string = value as? String ?: return@forEach
            if (key.startsWith("tree:") && string !in validTrees) updates[key] = null
            if (key.startsWith("file:") && string !in validTrees) updates[key] = null
            if (key.startsWith("dir:") && "file:${key.removePrefix("dir:")}" !in validFiles) updates[key] = null
        }
        if (updates.isEmpty()) return false
        prefs.commitConfirmed(updates)
        return true
    }

    /** Reuse an explicit file binding, or an authorized folder containing this document. IO only. */
    fun find(context: Context, file: Uri): Uri? = findDirectory(context, file)?.tree

    fun findDirectory(context: Context, file: Uri): SavedDirectory? {
        val prefs = preferences(context)
        val grants = context.contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri }.toSet()
        prefs.getString("file:$file", null)?.let { saved ->
            saved.toUri().takeIf { it in grants }?.let {
                return SavedDirectory(it, prefs.getString("dir:$file", "").orEmpty())
            }
        }
        if (!DocumentsContract.isDocumentUri(context, file)) return null
        val id = DocumentsContract.getDocumentId(file)
        for (tree in retainedTrees(context).map(String::toUri)) {
            if (tree !in grants || tree.authority != file.authority) continue
            try {
                locateByDocumentId(context, tree, id)?.let { return SavedDirectory(tree, it) }
            } catch (_: IOException) {
                // An unavailable provider must not prevent opening the separately granted HTML.
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: IllegalStateException) {
                // Provider failed while reading the directory.
            } catch (_: NullPointerException) {
                // Provider returned an invalid result.
            } catch (_: android.database.sqlite.SQLiteException) {
                // Provider storage is unavailable.
            } catch (_: IllegalArgumentException) {
                // A provider may reject a stale document/tree identifier.
            } catch (_: UnsupportedOperationException) {
                // Not every provider supports listing this document.
            } catch (_: SecurityException) {
                // The folder may have been revoked since the permission snapshot.
            }
        }
        return null
    }

    /** Locate a document inside [tree] with a bounded BFS and return its relative directory path. */
    fun locateFile(
        context: Context,
        tree: Uri,
        fileUri: Uri,
        fileName: String,
        matchAnyHtmlName: Boolean = false,
    ): String? {
        if (DocumentsContract.isDocumentUri(context, fileUri) && tree.authority == fileUri.authority) {
            return locateByDocumentId(context, tree, DocumentsContract.getDocumentId(fileUri))
        }
        val target = fingerprint(context, fileUri).value ?: return null
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val seenDirs = HashSet<String>().apply { add(rootId) }
        val queue = ArrayDeque<Triple<String, String, Int>>()
        queue.addLast(Triple(rootId, "", 0))
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        var visited = 0
        var openedCandidates = 0
        var fingerprintedBytes = 0L
        var fallbackMatch: String? = null
        while (queue.isNotEmpty() && visited < MAX_SEARCH_DIRS) {
            val (dirId, relDir, depth) = queue.removeFirst()
            visited++
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, dirId)
            val candidates = ArrayList<Pair<String, Boolean>>()
            context.contentResolver.query(children, projection, null, null, null)?.use { cursor ->
                val sizeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                while (cursor.moveToNext()) {
                    val childId = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    val mime = cursor.getString(2)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (depth < MAX_SEARCH_DEPTH && seenDirs.add(childId)) {
                            val nextRel = if (relDir.isEmpty()) name else "$relDir/$name"
                            queue.addLast(Triple(childId, nextRel, depth + 1))
                        }
                        continue
                    }
                    val exact = name == fileName
                    val nameMatches = exact || name.equals(fileName, ignoreCase = true) ||
                        (matchAnyHtmlName && name.substringAfterLast('.', "").lowercase() in setOf("htm", "html"))
                    if (!nameMatches) continue
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                        val size = cursor.getLong(sizeIndex)
                        if (size > 0L && size != target.size) continue
                    }
                    candidates.add(childId to exact)
                }
            }
            // Prefer exact filename matches within the directory before checking fallback matches.
            for ((childId, exact) in candidates.sortedByDescending { it.second }) {
                if (openedCandidates >= MAX_SEARCH_CANDIDATES || fingerprintedBytes >= MAX_FINGERPRINT_BYTES) {
                    return fallbackMatch
                }
                openedCandidates++
                val candidateUri = DocumentsContract.buildDocumentUriUsingTree(tree, childId)
                val remaining = (MAX_FINGERPRINT_BYTES - fingerprintedBytes).coerceAtLeast(0L)
                val candidateRead = fingerprint(context, candidateUri, maxBytes = remaining)
                // A provider that exceeds the shared budget must end the search. Treating that
                // result as an ordinary read failure would leave the budget unchanged and allow
                // every remaining candidate to consume another full prefix.
                if (candidateRead.limitExceeded) return fallbackMatch
                val candidateFp = candidateRead.value ?: continue
                fingerprintedBytes += candidateFp.size
                if (candidateFp.matches(target)) {
                    if (exact) return relDir
                    if (fallbackMatch == null) fallbackMatch = relDir
                }
            }
        }
        return fallbackMatch
    }

    private fun locateByDocumentId(context: Context, tree: Uri, targetId: String): String? {
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val seenDirs = HashSet<String>().apply { add(rootId) }
        val queue = ArrayDeque<Triple<String, String, Int>>()
        queue.addLast(Triple(rootId, "", 0))
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_SEARCH_DIRS) {
            val (dirId, relDir, depth) = queue.removeFirst()
            visited++
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, dirId)
            context.contentResolver.query(children, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val childId = cursor.getString(0) ?: continue
                    if (childId == targetId) return relDir
                    if (depth < MAX_SEARCH_DEPTH && cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR &&
                        seenDirs.add(childId)) {
                        val name = cursor.getString(1) ?: continue
                        val nextRel = if (relDir.isEmpty()) name else "$relDir/$name"
                        queue.addLast(Triple(childId, nextRel, depth + 1))
                    }
                }
            }
        }
        return null
    }

    private data class FingerprintRead(val value: Fingerprint?, val limitExceeded: Boolean = false)

    private fun fingerprint(context: Context, uri: Uri, maxBytes: Long = Long.MAX_VALUE): FingerprintRead =
        try {
            val value = context.contentResolver.openInputStream(uri)?.use { input ->
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) return@use null to true
                    digest.update(buffer, 0, read)
                }
                Fingerprint(total, digest.digest()) to false
            } ?: return FingerprintRead(null)
            FingerprintRead(value.first, value.second)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            FingerprintRead(null)
        }

    /** Resolve display names through the provider; document IDs are opaque, never filesystem paths. */
    fun validPath(path: String) = path.split('/').none {
        it.isEmpty() || it == "." || it == ".." || '\\' in it || '\u0000' in it
    }

    fun resolve(context: Context, tree: Uri, path: String): Uri? {
        if (!validPath(path)) return null
        val segments = path.split('/')
        var id = DocumentsContract.getTreeDocumentId(tree)
        for ((index, segment) in segments.withIndex()) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
            id = context.contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { cursor ->
                var found: String? = null
                var caseInsensitive: String? = null
                while (cursor.moveToNext()) {
                    val displayName = cursor.getString(1) ?: continue
                    val isValidKind = index == segments.lastIndex || cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
                    if (displayName == segment) {
                        if (!isValidKind) return null
                        found = cursor.getString(0)
                        break
                    } else if (caseInsensitive == null && displayName.equals(segment, ignoreCase = true) && isValidKind) {
                        caseInsensitive = cursor.getString(0)
                    }
                }
                found ?: caseInsensitive
            } ?: return null
        }
        return DocumentsContract.buildDocumentUriUsingTree(tree, id)
    }
}
