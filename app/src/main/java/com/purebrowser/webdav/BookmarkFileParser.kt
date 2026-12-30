package com.purebrowser.webdav

import android.util.Xml
import com.purebrowser.data.BookmarkFolders
import com.purebrowser.data.BookmarkHtml
import com.purebrowser.data.BookmarkImport
import com.purebrowser.data.ImportedBookmark
import com.purebrowser.data.isImportableBookmarkUrl
import org.xmlpull.v1.XmlPullParser

enum class BookmarkSyncFormat { AUTO, XBEL, HTML }

class BookmarkParseException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/**
 * Floccus bookmark file decoding: optional E2EE decryption, format detection, XBEL tree parsing,
 * and Netscape HTML import via [BookmarkHtml].
 */
object BookmarkFileParser {
    internal const val MAX_XML_DEPTH = 48
    private const val MAX_TITLE_LENGTH = 512
    private const val DOCDECL_FEATURE = "http://xmlpull.org/v1/doc/features.html#process-docdecl"
    private val XBEL_ROOT_REGEX = Regex("<xbel(?=[\\s/>])", RegexOption.IGNORE_CASE)

    private class XbelNode(
        val kind: String,
        val href: String = "",
        val children: MutableList<XbelNode> = ArrayList(),
        var title: String? = null,
    )

    fun parse(
        text: String,
        format: BookmarkSyncFormat = BookmarkSyncFormat.AUTO,
        passphrase: String? = null,
        fileName: String = "bookmarks.xbel",
        legacySalt: String? = null,
        allowPlaintextMigration: Boolean = true,
    ): BookmarkImport {
        val clean = decode(text, passphrase, legacySalt ?: fileSalt(fileName), allowPlaintextMigration)
        return parseDecoded(clean, format)
    }

    internal fun decode(text: String, passphrase: String?, path: String, allowPlaintextMigration: Boolean): String {
        val raw = text.removePrefix("\uFEFF")
        val trimmed = raw.trimStart()
        val encryptedLike = FloccusCrypto.isEnvelope(raw) || !trimmed.startsWith("<")
        val resolved = if (!passphrase.isNullOrBlank()) {
            if (allowPlaintextMigration && (isPlainXml(trimmed) || isPlainHtml(trimmed))) {
                // Floccus plaintext migration: a readable bookmark file is accepted before E2EE is written.
                raw
            } else {
                try {
                    FloccusCrypto.decryptBookmarkPayload(raw, passphrase, path)
                } catch (e: FloccusDecryptionException) {
                    throw BookmarkParseException("Failed to decrypt Floccus bookmark file", e)
                }
            }
        } else {
            if (encryptedLike) {
                throw BookmarkParseException("Bookmark file appears to be encrypted or non-XML; a passphrase is required")
            }
            raw
        }

        val clean = resolved.removePrefix("\uFEFF")
        if (!clean.trimStart().startsWith("<")) {
            throw BookmarkParseException("Bookmark payload is not XBEL or HTML bookmark data")
        }
        if (clean.length > BookmarkHtml.MAX_BYTES || clean.toByteArray(Charsets.UTF_8).size > BookmarkHtml.MAX_BYTES) {
            throw BookmarkParseException("Bookmark plaintext exceeds maximum size of ${BookmarkHtml.MAX_BYTES} bytes")
        }
        return clean
    }

    internal fun parseDecoded(clean: String, format: BookmarkSyncFormat): BookmarkImport {
        val effective = when (format) {
            BookmarkSyncFormat.AUTO -> detectFormat(clean)
            else -> format
        }
        return when (effective) {
            BookmarkSyncFormat.XBEL -> parseXbel(clean)
            BookmarkSyncFormat.HTML -> try {
                val netscape = clean.trimStart().startsWith("<!DOCTYPE NETSCAPE-Bookmark-file-1>", ignoreCase = true)
                val tree = Regex("""(?is)<dl\b[^>]*>\s*(?:<p>\s*)?<dt\b[^>]*>\s*<(?:a|h3)\b""").containsMatchIn(clean)
                if (!netscape && !tree) throw BookmarkParseException("Not an HTML bookmark export")
                BookmarkHtml.parse(clean)
            } catch (e: Exception) {
                throw BookmarkParseException("Invalid bookmark HTML: ${e.message}", e)
            }
            BookmarkSyncFormat.AUTO -> throw BookmarkParseException("Unresolved bookmark format")
        }
    }

    fun parseXbel(text: String): BookmarkImport {
        var skipped = 0
        val root = readXbelTree(text) { skipped++ }
        val folders = ArrayList<List<String>>()
        val entries = ArrayList<ImportedBookmark>()

        fun addBookmark(node: XbelNode, folderPath: List<String>, folderNumber: Int) {
            val url = node.href
            val title = node.title.orEmpty().ifBlank { url }
            entries.add(ImportedBookmark(title, url, folderPath, folderNumber))
        }

        fun visitFolder(node: XbelNode, parentPath: List<String>) {
            val title = node.title.orEmpty().ifBlank { "Folder" }
            val path = parentPath + title
            // Pre-order declaration: importBookmarks maps 1-based folderNumber to folders[folderNumber - 1].
            folders.add(path)
            val folderNumber = folders.size
            for (child in node.children) {
                when (child.kind) {
                    "bookmark" -> addBookmark(child, path, folderNumber)
                    "folder" -> visitFolder(child, path)
                }
            }
        }

        for (child in root.children) {
            when (child.kind) {
                "bookmark" -> addBookmark(child, emptyList(), 0)
                "folder" -> visitFolder(child, emptyList())
            }
        }
        return BookmarkImport(entries, skipped, folders)
    }

    private val XBEL_PUBLIC_DOCTYPE = Regex(
        """<!DOCTYPE\s+xbel\s+PUBLIC\s+(?:"[^"<>\[\]]{1,200}"|'[^'<>\[\]]{1,200}')\s+(?:"[^"<>\[\]]{1,200}"|'[^'<>\[\]]{1,200}')\s*>""",
        RegexOption.IGNORE_CASE,
    )

    /** Strips only a plain PUBLIC XBEL doctype (Floccus always writes one); internal subsets/SYSTEM doctypes stay rejected. */
    internal fun stripAllowedXbelDoctype(text: String): String {
        val cleaned = text.replace(XBEL_PUBLIC_DOCTYPE, "")
        if (cleaned.contains("<!DOCTYPE", ignoreCase = true) || cleaned.contains("<!ENTITY", ignoreCase = true)) {
            throw BookmarkParseException("Unsafe DOCTYPE or ENTITY declaration in XBEL")
        }
        return cleaned
    }

    private fun readXbelTree(rawText: String, skipped: () -> Unit): XbelNode {
        val text = stripAllowedXbelDoctype(rawText)
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        runCatching { parser.setFeature(DOCDECL_FEATURE, false) }
        val root = XbelNode("xbel")
        val stack = ArrayList<XbelNode>()
        var rootSeen = false
        var folders = 0
        var bookmarks = 0
        try {
            parser.setInput(text.reader())
            while (true) {
                when (parser.next()) {
                    XmlPullParser.END_DOCUMENT -> break
                    XmlPullParser.START_TAG -> {
                        val name = localName(parser)
                        val parent = stack.lastOrNull()
                        if (parent == null) {
                            if (rootSeen || name != "xbel") throw BookmarkParseException("XBEL root element must be <xbel>")
                            rootSeen = true
                            stack.add(root)
                        } else {
                            when {
                                name == "title" && parent !== root && parent.title == null -> {
                                    val limit = if (parent.kind == "folder") BookmarkFolders.MAX_NAME else MAX_TITLE_LENGTH
                                    parent.title = readTitle(parser, limit)
                                }
                                parent.kind != "bookmark" && name == "folder" -> {
                                    if (++folders > BookmarkFolders.MAX_FOLDERS || stack.size > BookmarkFolders.MAX_DEPTH)
                                        throw BookmarkParseException("Folder count or nesting exceeds limit")
                                    val node = XbelNode(name)
                                    parent.children.add(node)
                                    stack.add(node)
                                }
                                parent.kind != "bookmark" && name == "bookmark" -> {
                                    val url = readHref(parser)
                                    if (!isImportableBookmarkUrl(url)) {
                                        skipped()
                                        skipElement(parser)
                                    } else {
                                        if (++bookmarks > BookmarkHtml.MAX_BOOKMARKS) throw BookmarkParseException("Bookmark count exceeds limit")
                                        val node = XbelNode(name, url)
                                        parent.children.add(node)
                                        stack.add(node)
                                    }
                                }
                                else -> skipElement(parser)
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (stack.isEmpty()) throw BookmarkParseException("Unbalanced XML end tag")
                        stack.removeAt(stack.lastIndex)
                    }
                }
            }
        } catch (e: BookmarkParseException) {
            throw e
        } catch (e: Exception) {
            throw BookmarkParseException("Malformed XBEL XML: ${e.message}", e)
        }
        if (!rootSeen || stack.isNotEmpty()) throw BookmarkParseException("Incomplete XBEL document")
        return root
    }

    private fun skipElement(parser: XmlPullParser) {
        var depth = 1
        while (depth > 0) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> {
                    if (parser.depth > MAX_XML_DEPTH) throw BookmarkParseException("XML nesting exceeds limit")
                    depth++
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> throw BookmarkParseException("Unexpected end of XML")
            }
        }
    }

    private fun localName(parser: XmlPullParser): String {
        val name = parser.name.orEmpty()
        return name.substringAfter(':', name)
    }

    private fun readHref(parser: XmlPullParser): String {
        for (i in 0 until parser.attributeCount) {
            val attr = parser.getAttributeName(i)
            if (attr.substringAfter(':', attr) == "href") return parser.getAttributeValue(i).orEmpty()
        }
        return ""
    }

    private fun readTitle(parser: XmlPullParser, limit: Int): String {
        val text = StringBuilder()
        while (true) {
            when (parser.next()) {
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> {
                    val part = parser.text
                    val start = if (text.isEmpty()) part.indexOfFirst { !it.isWhitespace() } else 0
                    if (start >= 0 && text.length < limit) {
                        text.append(part, start, minOf(part.length, start + limit - text.length))
                    }
                }
                XmlPullParser.START_TAG -> skipElement(parser)
                XmlPullParser.END_TAG -> return text.toString().trimEnd { it.isWhitespace() || it.isHighSurrogate() }
                XmlPullParser.END_DOCUMENT -> throw BookmarkParseException("Unexpected end of title")
            }
        }
    }

    private fun isPlainXml(trimmed: String): Boolean =
        trimmed.startsWith("<?xml") ||
            trimmed.startsWith("<xbel", ignoreCase = true) ||
            trimmed.startsWith("<!DOCTYPE xbel", ignoreCase = true) ||
            trimmed.startsWith("<!--")

    internal fun isPlainHtml(trimmed: String): Boolean {
        val head = trimmed.take(256)
        return head.startsWith("<!DOCTYPE NETSCAPE", ignoreCase = true) ||
            head.startsWith("<!DOCTYPE html", ignoreCase = true) ||
            head.startsWith("<html", ignoreCase = true) ||
            head.startsWith("<DL", ignoreCase = true)
    }

    private fun fileSalt(fileName: String): String =
        fileName.substringAfterLast('/').ifBlank { fileName }

    private fun detectFormat(text: String): BookmarkSyncFormat {
        val t = text.removePrefix("\uFEFF").trimStart()
        val head = t.take(512)
        return when {
            XBEL_ROOT_REGEX.containsMatchIn(head) || head.contains("<!DOCTYPE xbel", ignoreCase = true) -> BookmarkSyncFormat.XBEL
            head.contains("<!DOCTYPE NETSCAPE", ignoreCase = true) ||
                head.contains("<!DOCTYPE html", ignoreCase = true) ||
                head.contains("<html", ignoreCase = true) ||
                head.contains("<DL", ignoreCase = true) -> BookmarkSyncFormat.HTML
            t.startsWith("<?xml", ignoreCase = true) || t.startsWith("<!--") -> BookmarkSyncFormat.XBEL
            else -> throw BookmarkParseException("Cannot auto-detect bookmark format; expected XBEL or Netscape HTML")
        }
    }
}
