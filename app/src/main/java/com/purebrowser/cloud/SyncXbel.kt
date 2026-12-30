package com.purebrowser.cloud

import com.purebrowser.data.BookmarkFolders
import com.purebrowser.data.BookmarkHtml
import com.purebrowser.data.SqlLike
import com.purebrowser.data.isImportableBookmarkUrl
import com.purebrowser.webdav.BookmarkFileParser
import java.io.StringReader
import java.io.StringWriter
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource

/**
 * Read only directly nested XBEL items. Reuse their elements so desktop-only tags, timestamps,
 * separators and unsupported bookmarks survive edits. Never resolve an external DTD or entity.
 */
internal class SyncXbel(xml: String, reservedIds: Set<String>) {
    private val document = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isExpandEntityReferences = false
    }.newDocumentBuilder().apply {
        setEntityResolver { _, _ -> throw IllegalArgumentException("External entity") }
    }.parse(InputSource(StringReader(BookmarkFileParser.stripAllowedXbelDoctype(xml))))
    private val root = document.documentElement
    private val nodes = linkedMapOf<String, Element>()
    /** IDs belonging to elements which remain in the desktop document as-is. */
    val desktopOnlyIds: Set<String>
    val mayHaveLostIds: Boolean
    private var highest = reservedIds.mapNotNull { numericId(it) }.maxOrNull() ?: 0L
    private val counter = Regex("""highestId\s*:\s*(\d+)""")
    val items = mutableListOf<SyncItem>()
    val protectedParents = hashSetOf<String>()
    var assignedIds = false
        private set

    init {
        require(root.tagName == "xbel")
        // Inspect metadata as well. Bound depth and node count before serializing an unfamiliar tree.
        val occupied = hashSetOf<String>()
        var count = 0
        fun scan(node: Node, depth: Int) {
            require(depth <= BookmarkFileParser.MAX_XML_DEPTH && ++count <= 150_000)
            if (node is Element && node.tagName in setOf("folder", "bookmark")) {
                val id = node.getAttribute("id")
                if (!id.isNullOrBlank()) {
                    require(occupied.add(id))
                    numericId(id)?.let { highest = maxOf(highest, it) }
                }
            }
            if (node.nodeType == Node.COMMENT_NODE) {
                val value = counter.find(node.nodeValue.orEmpty())?.groupValues?.get(1)
                value?.let(::numericId)?.let { highest = maxOf(highest, it) }
            }
            var child = node.firstChild
            while (child != null) {
                scan(child, depth + 1)
                child = child.nextSibling
            }
        }
        scan(root, 0)
        read(root, "", 0)
        desktopOnlyIds = occupied - nodes.keys
        mayHaveLostIds = assignedIds && !occupied.containsAll(reservedIds)
        require(items.count { it.folder } <= BookmarkFolders.MAX_FOLDERS)
    }

    fun nextId(): String {
        require(highest < MAX_ID)
        return (++highest).toString()
    }

    private fun Element.children() = generateSequence(firstChild) { it.nextSibling }.filterIsInstance<Element>()
    private fun Element.title() = children().firstOrNull { it.tagName == "title" }

    private fun read(parent: Element, parentId: String, depth: Int) {
        require(depth <= BookmarkFolders.MAX_DEPTH)
        var folders = 0
        var bookmarks = 0
        for (node in parent.children()) {
            val folder = node.tagName == "folder"
            if (!folder && node.tagName != "bookmark") continue
            val url = if (folder) null else node.getAttribute("href").orEmpty()
            if (url != null && !isImportableBookmarkUrl(url)) {
                protectedParents += parentId
                continue
            }
            val id = node.getAttribute("id").orEmpty().ifBlank {
                assignedIds = true
                nextId()
            }
            val title = syncTitle(node.title()?.textContent.orEmpty(), url)
            nodes[id] = node
            items += SyncItem(id, parentId, title, url, if (folder) folders++ else bookmarks++)
            require(items.size <= BookmarkHtml.MAX_BOOKMARKS + BookmarkFolders.MAX_FOLDERS)
            if (folder) read(node, id, depth + 1)
        }
    }

    // Keep the longest subsequence still in order. Only the moved items may cross a
    // desktop separator (or another desktop-only node) when siblings are reordered.
    private fun stationary(siblings: List<SyncItem>): List<SyncItem> {
        val tails = mutableListOf<Int>()
        val previous = IntArray(siblings.size) { -1 }
        for ((i, item) in siblings.withIndex()) {
            val slot = tails.binarySearchBy(item.position) { siblings[it].position }.inv()
            if (slot > 0) previous[i] = tails[slot - 1]
            if (slot == tails.size) tails.add(i) else tails[slot] = i
        }
        return generateSequence(tails.lastOrNull()) { previous[it].takeIf { index -> index >= 0 } }
            .map { siblings[it] }.toList().asReversed()
    }

    fun write(result: List<SyncItem>): String {
        val before = items.associateBy { it.id }
        val parents = result.filter { it.folder }.mapTo(mutableSetOf("")) { it.id }
        require(parents.containsAll(protectedParents))
        // BookmarkManager.removeFolder appends the contents to the parent. Lift desktop
        // separators with those children before reconciling their order in the new parent.
        for (item in items.asReversed()) {
            if (!item.folder || item.id in parents) continue
            val folder = nodes.getValue(item.id)
            for (child in folder.children().toList()) {
                if (child.tagName in setOf("bookmark", "folder", "separator")) folder.parentNode.appendChild(child)
            }
        }
        val after = result.associateBy { it.id }
        val ids = nodes.entries.associate { it.value to it.key }
        val anchors = mutableSetOf<String>()
        val slots = mutableMapOf<Pair<String, Boolean>, ArrayDeque<Node>>()
        for (parent in parents) {
            val target = if (parent.isEmpty()) root else nodes[parent] ?: continue
            val siblings = target.children().mapNotNull { after[ids[it]] }.filter { it.parent == parent }
            for ((folder, group) in siblings.groupBy { it.folder }) {
                val fixed = stationary(group)
                slots[parent to folder] = ArrayDeque(fixed.map { nodes.getValue(it.id) })
                fixed.mapTo(anchors) { it.id }
            }
        }
        for ((id, node) in nodes) {
            if (id !in anchors) node.parentNode.removeChild(node)
        }
        for (item in result) {
            val element = nodes.getOrPut(item.id) {
                document.createElement(if (item.folder) "folder" else "bookmark")
            }
            element.setAttribute("id", item.id)
            if (item.url != null) element.setAttribute("href", item.url)
            if (syncTitle(element.title()?.textContent.orEmpty(), item.url) != item.title ||
                (before[item.id] == null && element.title() == null)) {
                val title = element.title() ?: document.createElement("title").also { element.insertBefore(it, element.firstChild) }
                title.textContent = item.title
            }
            val target = if (item.parent.isEmpty()) root else nodes.getValue(item.parent)
            val siblings = slots[item.parent to item.folder]
            if (item.id in anchors) requireNotNull(siblings).removeFirst()
            else target.insertBefore(element, siblings?.firstOrNull())
        }
        generateSequence(root.firstChild) { it.nextSibling }.filter {
            it.nodeType == Node.COMMENT_NODE && counter.containsMatchIn(it.nodeValue.orEmpty())
        }.toList().forEach { root.removeChild(it) }
        if (root.firstChild?.nodeValue?.startsWith("\n") != true) root.insertBefore(document.createTextNode("\n"), root.firstChild)
        root.insertBefore(document.createComment("- highestId :$highest: for Floccus bookmark sync browser extension "), root.firstChild)
        root.insertBefore(document.createTextNode("\n"), root.firstChild)
        val output = StringWriter()
        TransformerFactory.newInstance().newTransformer().apply {
            setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes")
            transform(DOMSource(root), StreamResult(output))
        }
        val xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + output
        require(xml.toByteArray().size <= BookmarkHtml.MAX_BYTES)
        return xml
    }

    companion object {
        private fun numericId(id: String) = id.toLongOrNull()?.takeIf { it in 0..MAX_ID }

        fun syncTitle(value: String, url: String?): String {
            // Compare the same XML 1.0 text on both sides, including restored legacy titles.
            val text = value.replace("\r\n", "\n").replace('\r', '\n').replace(invalidXmlChars, "").trim()
            if (url != null && (text.isEmpty() || text == url)) return url
            val limit = if (url == null) BookmarkFolders.MAX_NAME else SqlLike.MAX_TITLE_LENGTH
            return text.take(limit).trimEnd { it.isHighSurrogate() || it.isWhitespace() }.ifEmpty { url ?: "Folder" }
        }

        private val invalidXmlChars = Regex("""[^\x09\x0A\x0D\x20-\uD7FF\uE000-\uFFFD\x{10000}-\x{10FFFF}]""")
        const val EMPTY = "<xbel version=\"1.0\"/>"
        private const val MAX_ID = 9_007_199_254_740_991L
    }
}
