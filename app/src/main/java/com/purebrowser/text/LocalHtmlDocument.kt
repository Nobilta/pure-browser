package com.purebrowser.text

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.WebResourceResponse
import android.webkit.MimeTypeMap
import androidx.webkit.WebViewAssetLoader
import androidx.core.net.toUri
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.UUID

/** One granted HTML file, retained by its tab for this browser session only. */
class LocalHtmlDocument private constructor(
    val uri: Uri,
    val name: String,
    internal val host: String,
    initialMount: Mount,
    private val hasProviderName: Boolean,
) {
    enum class DirectoryFailure { NOT_FOUND, TOO_SHALLOW, UNAVAILABLE }
    class DirectoryException(val failure: DirectoryFailure, message: String) : IOException(message)

    private data class Mount(val tree: Uri?, val dir: String?, val url: String)

    @Volatile private var mount: Mount = initialMount
    val url: String get() = mount.url
    internal val resourceTree: Uri? get() = mount.tree
    internal val relativeDir: String? get() = mount.dir
    internal val needsDirectory = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    internal val neededUpLevels = kotlinx.coroutines.flow.MutableStateFlow(0)
    internal var directoryPrompted = false

    private fun documentPath(dir: String?): String = when {
        dir == null -> "${PROBE_SEGMENTS.joinToString("/")}/$name"
        dir.isEmpty() -> name
        else -> "$dir/$name"
    }

    private fun mapProbePath(rawPath: String, targetDir: String): String? {
        val segments = rawPath.split('/')
        var matched = 0
        while (matched < PROBE_SEGMENTS.size && matched < segments.size && segments[matched] == PROBE_SEGMENTS[matched]) {
            matched++
        }
        if (matched == 0) return null
        val upLevels = PROBE_SEGMENTS.size - matched
        val base = if (targetDir.isEmpty()) emptyList() else targetDir.split('/')
        if (upLevels > base.size) return null
        return (base.dropLast(upLevels) + segments.drop(matched)).joinToString("/")
    }

    internal fun remapUrl(candidate: String, newDir: String): String? {
        if (!sameOrigin(candidate)) return null
        val current = mount
        val suffix = candidate.indexOfAny(charArrayOf('?', '#')).let { if (it >= 0) candidate.substring(it) else "" }
        val path = candidate.toUri().path?.trimStart('/').orEmpty()
        val mapped = if (current.dir == null) {
            mapProbePath(path, newDir) ?: return null
        } else {
            val oldSegs = if (current.dir.isEmpty()) emptyList() else current.dir.split('/')
            val newSegs = if (newDir.isEmpty()) emptyList() else newDir.split('/')
            val pathSegs = if (path.isEmpty()) emptyList() else path.split('/')
            when {
                newSegs.size >= oldSegs.size && newSegs.takeLast(oldSegs.size) == oldSegs ->
                    (newSegs.dropLast(oldSegs.size) + pathSegs).joinToString("/")
                oldSegs.size > newSegs.size && oldSegs.takeLast(newSegs.size) == newSegs -> {
                    val stripped = oldSegs.dropLast(newSegs.size)
                    if (pathSegs.size < stripped.size || pathSegs.take(stripped.size) != stripped) return null
                    pathSegs.drop(stripped.size).joinToString("/")
                }
                else -> return null
            }
        }
        return "https://$host/${encodePath(mapped)}$suffix"
    }

    private fun requestDirectory(rawPath: String) {
        val segments = rawPath.split('/')
        var matched = 0
        while (matched < PROBE_SEGMENTS.size && matched < segments.size && segments[matched] == PROBE_SEGMENTS[matched]) {
            matched++
        }
        val upLevels = if (matched > 0) PROBE_SEGMENTS.size - matched else 0
        val effectivePath = if (matched > 0) segments.drop(matched).joinToString("/") else rawPath
        if ((upLevels > 0 || effectivePath != name) && !effectivePath.equals("favicon.ico", ignoreCase = true) && LocalHtmlResources.validPath(effectivePath)) {
            while (true) {
                val current = neededUpLevels.value
                if (upLevels <= current || neededUpLevels.compareAndSet(current, upLevels)) break
            }
            needsDirectory.compareAndSet(null, effectivePath)
        }
    }

    internal fun rememberDirectory(context: Context, tree: Uri): String {
        val located = LocalHtmlResources.locateFile(context, tree, uri, name, matchAnyHtmlName = !hasProviderName)
            ?: throw DirectoryException(DirectoryFailure.NOT_FOUND, "Document not found in selected folder")
        val depth = if (located.isEmpty()) 0 else located.split('/').size
        if (depth < neededUpLevels.value) {
            throw DirectoryException(DirectoryFailure.TOO_SHALLOW, "Selected folder is too shallow for parent references")
        }
        LocalHtmlResources.remember(context, uri, tree, located)
        return located
    }

    internal fun applyDirectory(tree: Uri, dir: String) {
        mount = Mount(tree, dir, encodedUrl(host, dir, name))
        needsDirectory.value = null
    }

    fun matches(candidate: String): Boolean {
        val normalized = candidate.substringBefore('#').substringBefore('?')
        if (normalized == url) return true
        // A restored tab may still carry the pre-grant probe URL. Once a directory is mounted,
        // accept that URL only when it maps exactly to this document inside the current tree.
        val current = mount
        if (current.tree == null || current.dir == null || !sameOrigin(normalized)) return false
        val path = normalized.toUri().path?.trimStart('/').orEmpty()
        return mapProbePath(path, current.dir) == documentPath(current.dir)
    }

    fun sameOrigin(candidate: String): Boolean = candidate.toUri().host.equals(host, ignoreCase = true)

    /**
     * Relative path inside the granted folder tree when [candidate] is a same-origin subpage
     * distinct from this entry document. Returns null for the entry document itself or when no
     * folder tree is mounted.
     */
    internal fun subpagePath(candidate: String): String? {
        val current = mount
        if (current.tree == null || current.dir == null || !sameOrigin(candidate)) return null
        val normalized = candidate.substringBefore('#').substringBefore('?')
        val path = normalized.toUri().path?.trimStart('/').orEmpty()
        val effective = mapProbePath(path, current.dir) ?: path
        if (effective == documentPath(current.dir)) return null
        return effective.takeIf(LocalHtmlResources::validPath)
    }

    internal fun subpageUrl(relativePath: String): String? {
        if (mount.tree == null || !LocalHtmlResources.validPath(relativePath)) return null
        return "https://$host/${encodePath(relativePath)}"
    }

    internal fun canOpenSubpage(context: Context, relativePath: String): Boolean {
        val tree = mount.tree ?: return false
        if (!LocalHtmlResources.validPath(relativePath)) return false
        return LocalHtmlResources.resolve(context, tree, relativePath) != null
    }

    fun loader(context: Context): WebViewAssetLoader = WebViewAssetLoader.Builder()
        .setDomain(host)
        .addPathHandler("/", WebViewAssetLoader.PathHandler { path ->
            try {
                val current = mount
                val docPath = documentPath(current.dir)
                val effectivePath = if (current.tree != null && current.dir != null) {
                    mapProbePath(path, current.dir) ?: path
                } else path
                val resource = if (effectivePath == docPath) uri else {
                    val tree = current.tree
                    if (tree == null) {
                        requestDirectory(path)
                        return@PathHandler missing()
                    }
                    LocalHtmlResources.resolve(context, tree, effectivePath) ?: return@PathHandler missing()
                }
                val type = if (effectivePath == docPath) "text/html" else
                    MimeTypeMap.getSingleton().getMimeTypeFromExtension(effectivePath.substringAfterLast('/').substringAfterLast('.', "").lowercase())
                        ?: context.contentResolver.getType(resource) ?: "application/octet-stream"
                val input = context.contentResolver.openInputStream(resource) ?: return@PathHandler missing()
                // Let Chromium read the original BOM/meta charset. Never escape HTML as plain text.
                WebResourceResponse(type, null, input).apply {
                    responseHeaders = mapOf(
                        "Cache-Control" to "no-store",
                        "Referrer-Policy" to "same-origin",
                    )
                }
            } catch (_: IOException) {
                missing()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: IllegalStateException) {
                missing()
            } catch (_: NullPointerException) {
                missing()
            } catch (_: android.database.sqlite.SQLiteException) {
                missing()
            } catch (_: IllegalArgumentException) {
                missing()
            } catch (_: UnsupportedOperationException) {
                missing()
            } catch (_: SecurityException) {
                requestDirectory(path)
                missing()
            }
        }).build()

    companion object {
        private const val HOST_SUFFIX = ".local.pure-browser.invalid"
        // Keep one recognizable segment even after the deepest supported parent traversal.
        private val PROBE_SEGMENTS = (0..LocalHtmlResources.MAX_SEARCH_DEPTH).map { "__p${it}__" }

        private fun encodePath(path: String): String =
            if (path.isEmpty()) "" else path.split('/').joinToString("/") { Uri.encode(it) }

        private fun encodedUrl(host: String, dir: String?, name: String): String = when {
            dir == null -> "https://$host/${PROBE_SEGMENTS.joinToString("/")}/${Uri.encode(name)}"
            dir.isEmpty() -> "https://$host/${Uri.encode(name)}"
            else -> "https://$host/${encodePath(dir)}/${Uri.encode(name)}"
        }

        fun isLocalUrl(url: String?): Boolean = url != null &&
            url.toUri().host?.endsWith(HOST_SUFFIX, ignoreCase = true) == true

        fun displayName(url: String): String = url.toUri().lastPathSegment.orEmpty()

        fun displayTitle(url: String, title: String?): String =
            if (isLocalUrl(url) && (title.isNullOrBlank() || title.contains(HOST_SUFFIX, ignoreCase = true)))
                displayName(url)
            else title ?: url

        fun accepts(type: String?): Boolean = type?.substringBefore(';')?.trim()
            ?.equals("text/html", ignoreCase = true) == true

        /** Runs on IO after the Activity has validated the incoming URI's sender. */
        fun open(context: Context, uri: Uri): LocalHtmlDocument {
            val canonicalUri = uri.normalizeScheme()
            require(canonicalUri.scheme == "content")
            context.contentResolver.openInputStream(canonicalUri)?.use { } ?: throw IOException("No stream")
            // Some file managers grant the stream without exposing metadata queries.
            val displayName = try {
                context.contentResolver.query(canonicalUri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
            } catch (_: SecurityException) { null }
            catch (_: UnsupportedOperationException) { null }
            catch (_: IllegalArgumentException) { null }
            val resolvedName = displayName?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            val hasProviderName = resolvedName != null
            val name = resolvedName ?: "index.html"
            val host = "${UUID.randomUUID()}$HOST_SUFFIX"
            val saved = LocalHtmlResources.findDirectory(context, canonicalUri)
            val initialMount = Mount(saved?.tree, saved?.relativeDir, encodedUrl(host, saved?.relativeDir, name))
            return LocalHtmlDocument(canonicalUri, name, host, initialMount, hasProviderName)
        }

        fun missing() = WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
            mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0)))
    }
}
