package com.purebrowser.data

import com.purebrowser.core.UrlUtils
import com.purebrowser.text.LocalHtmlDocument
import org.json.JSONObject
import java.io.ByteArrayOutputStream

data class ImportedBookmark(
    val title: String, val url: String, val folderPath: List<String> = emptyList(),
    /** HTML folder number in document order. The root and legacy path-only imports use zero. */
    val folderNumber: Int = 0,
)
data class BookmarkImport(val entries: List<ImportedBookmark>, val skipped: Int, val folders: List<List<String>> = emptyList())

/** Bookmark files carry web links. A local HTML document's temporary host cannot be restored. */
internal fun isImportableBookmarkUrl(url: String): Boolean =
    UrlUtils.isHttpUrl(url, maxLength = SqlLike.MAX_URL_LENGTH) && !LocalHtmlDocument.isLocalUrl(url)

/** Bulk HTML parsing uses the existing URL JNI library; Android owns files and SQLite. */
object BookmarkHtml {
    const val MAX_BOOKMARKS = 5_000
    const val MAX_BYTES = 8 * 1024 * 1024
    private val available = runCatching { System.loadLibrary("browser_native") }.isSuccess

    fun parse(text: String): BookmarkImport {
        check(available) { "Bookmark parser unavailable" }
        val result = JSONObject(requireNotNull(nativeParse(text)))
        val array = result.getJSONArray("entries")
        require(array.length() <= MAX_BOOKMARKS)
        fun path(array: org.json.JSONArray): List<String> {
            require(array.length() <= BookmarkFolders.MAX_DEPTH)
            return List(array.length()) { array.getString(it).also { name ->
                require(name.isNotBlank() && name.length <= BookmarkFolders.MAX_NAME)
            } }
        }
        val rows = result.getJSONArray("folders")
        require(rows.length() <= BookmarkFolders.MAX_FOLDERS)
        val folders = List(rows.length()) { path(rows.getJSONArray(it)) }
        return BookmarkImport(List(array.length()) { index ->
            val entry = array.getJSONArray(index)
            val folder = entry.getInt(2)
            val url = entry.getString(1)
            require(isImportableBookmarkUrl(url))
            ImportedBookmark(entry.getString(0).take(512), url, if (folder == 0) emptyList() else folders[folder - 1], folder)
        }, result.optInt("skipped"), folders)
    }

    /** Validate the entire export before opening the destination stream for writing. */
    fun encode(bookmarks: List<Bookmark>, folders: List<BookmarkFolder> = emptyList()): ByteArray {
        require(bookmarks.size <= MAX_BOOKMARKS)
        BookmarkFolders.validate(folders)
        val folderIds = folders.mapTo(HashSet()) { it.id }
        // A row can be orphaned by data written before undo learned to validate its folder.
        // Export it at the root instead of refusing the whole file: losing the folder is
        // recoverable, losing the export is not.
        val normalized = bookmarks.map { bookmark ->
            if (bookmark.folderId == 0L || bookmark.folderId in folderIds) bookmark
            else bookmark.copy(folderId = 0, position = 0)
        }
        val output = ByteArrayOutputStream()
        fun append(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            require(output.size() + bytes.size <= MAX_BYTES) { "Bookmark export is too large" }
            output.write(bytes)
        }
        append("<!DOCTYPE NETSCAPE-Bookmark-file-1>\n<META HTTP-EQUIV=\"Content-Type\" CONTENT=\"text/html; charset=UTF-8\">\n<TITLE>Bookmarks</TITLE>\n<H1>Bookmarks</H1>\n<DL><p>\n")
        val childFolders = folders.groupBy { it.parentId }
        val childBookmarks = normalized.groupBy { it.folderId }
        fun appendFolder(id: Long) {
        childFolders[id].orEmpty().sortedWith(compareBy<BookmarkFolder> { it.position }.thenBy { it.id }).forEach { folder ->
            append("<DT><H3>${escape(folder.title)}</H3>\n<DL><p>\n")
            appendFolder(folder.id)
            append("</DL><p>\n")
        }
        childBookmarks[id].orEmpty().sortedWith(compareBy<Bookmark> { it.position }.thenBy { it.id }).forEach { bookmark ->
            if (UrlUtils.isHttpUrl(bookmark.url)) {
                require(bookmark.url.length <= 8192)
                append("<DT><A HREF=\"${escape(bookmark.url)}\" ADD_DATE=\"${bookmark.createdAt / 1000}\">${escape(bookmark.title.take(512))}</A>\n")
            }
        }
        }
        appendFolder(0)
        append("</DL><p>\n")
        return output.toByteArray()
    }

    /**
     * Encode as many rows as fit in [MAX_BYTES], retaining folder order.
     *
     * Reduce oversized exports before opening the destination stream. Dropping a quarter at a
     * time keeps the number of encode passes logarithmic.
     */
    fun encodeCapped(bookmarks: List<Bookmark>, folders: List<BookmarkFolder> = emptyList()): CappedExport {
        var candidates = if (bookmarks.size > MAX_BOOKMARKS) bookmarks.take(MAX_BOOKMARKS) else bookmarks
        while (true) {
            try {
                return CappedExport(encode(candidates, folders), candidates.size)
            } catch (error: IllegalArgumentException) {
                if (error.message != "Bookmark export is too large" || candidates.isEmpty()) throw error
                candidates = candidates.subList(0, candidates.size - maxOf(1, candidates.size / 4))
            }
        }
    }

    data class CappedExport(val bytes: ByteArray, val included: Int)

    private fun escape(value: String): String = value.replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

    @JvmStatic private external fun nativeParse(text: String): String?
}
