package com.purebrowser.cloud

import com.purebrowser.data.BookmarkFolders
import com.purebrowser.data.BookmarkHtml

/** The empty parent is the selected root. Positions are per kind, as in the local library. */
internal data class SyncItem(
    val id: String,
    val parent: String,
    val title: String,
    val url: String?,
    val position: Int,
) {
    val folder get() = url == null
    fun key() = Triple(parent, folder, url ?: title)
    fun localKey(id: Long) = (if (folder) "f" else "b") + id
}

internal data class LocalTree(
    val items: List<SyncItem>,
    val baseline: Map<String, SyncItem>,
    val localIds: Map<String, String>,
    val outsideFolders: Int,
    val rootDepth: Int,
    /** Local-only bookmark IDs by parent and absolute sibling index, never serialized. */
    val privateSlots: Map<String, Map<Int, Long>>,
    val linked: Boolean,
    val plaintextLinked: Boolean = false,
)

internal data class MergePlan(
    val items: List<SyncItem>,
    val localIds: Map<String, String>,
    val removals: Int,
    val urlReplacements: Int,
    val needsReview: Boolean,
)

/** Map new local entries once. After pairing, moves and edits use identity, never a URL lookup. */
internal fun mergeBookmarks(
    local: LocalTree,
    remote: List<SyncItem>,
    recoveredTitle: String,
    protectedRemoteParents: Set<String> = emptySet(),
    desktopOnlyIds: Set<String> = emptySet(),
    nextId: () -> String,
): MergePlan {
    val base = local.baseline
    val cloud = remote.associateBy { it.id }
    val newRemote = remote.filter { it.id !in base }.groupBy { it.key() }.mapValues { ArrayDeque(it.value) }
    val byLocal = local.localIds.entries.associate { (id, key) -> key to id }
    val paired = mutableMapOf("" to "")
    val here = linkedMapOf<String, SyncItem>()
    for (item in local.items) {
        val parent = paired.getValue(item.parent)
        val id = byLocal[item.id] ?: newRemote[item.copy(parent = parent).key()]?.removeFirstOrNull()?.id ?: nextId()
        paired[item.id] = id
        here[id] = item.copy(parent = parent, id = id)
    }
    val merged = linkedMapOf<String, SyncItem>()
    val copies = mutableListOf<SyncItem>()
    fun changed(before: SyncItem, now: SyncItem) = before.copy(position = now.position) != now
    for (id in cloud.keys + here.keys) {
        val old = base[id]
        val a = here[id]
        val b = cloud[id]
        require(listOfNotNull(old, a, b).map { it.folder }.distinct().size == 1)
        if (a == null || b == null) {
            val single = a ?: requireNotNull(b)
            // A delete only wins if the other side did not edit the item.
            if (old == null || changed(old, single)) merged[id] = single
            continue
        }
        var conflict = false
        fun <T> field(left: T, right: T, before: T?): T = when {
            left == right || right == before -> left
            left == before -> right
            else -> { conflict = true; left }
        }
        val combined = a.copy(
            parent = when {
                a.parent == b.parent || b.parent == old?.parent -> a.parent
                a.parent == old?.parent -> b.parent
                else -> a.parent
            },
            title = field(a.title, b.title, old?.title),
            url = field(a.url, b.url, old?.url),
            position = b.position,
        )
        if (conflict && !b.folder) {
            // Both titles may have changed while only one side changed the URL.
            // Preserve each original title/URL pair instead of copying a hybrid.
            merged[id] = a
            copies += b.copy(id = nextId())
        } else merged[id] = combined
    }

    // A new or edited child must not disappear along with a deleted ancestor.
    fun restoreParents(id: String) {
        var parent = id
        while (parent.isNotEmpty() && parent !in merged) {
            val folder = here[parent] ?: cloud[parent] ?: base.getValue(parent)
            require(folder.folder)
            merged[parent] = folder
            parent = folder.parent
        }
    }
    protectedRemoteParents.forEach(::restoreParents)
    local.privateSlots.keys.forEach { restoreParents(paired.getValue(it)) }
    merged.values.toList().forEach { restoreParents(it.parent) }
    val unique = hashSetOf<Pair<String, String>>()
    for (item in merged.values.toList()) {
        if (item.url != null && !unique.add(item.parent to item.url)) {
            merged.remove(item.id)
            copies += item
        }
    }
    // Even simultaneous edits of the same URL in the same folder keep both versions.
    val recovered = mutableListOf<String>()
    for (copy in copies) {
        val url = requireNotNull(copy.url)
        val folder = recovered.firstOrNull { it to url !in unique } ?: nextId().also {
            merged[it] = SyncItem(it, "", recoveredTitle, null, Int.MAX_VALUE)
            recovered += it
        }
        unique += folder to url
        merged[copy.id] = copy.copy(parent = folder)
    }
    require(merged.values.count { it.folder } + local.outsideFolders <= BookmarkFolders.MAX_FOLDERS)
    require(merged.values.count { !it.folder } <= BookmarkHtml.MAX_BOOKMARKS)
    // Concurrent moves can form a cycle although each input is a tree. Move one member of the cycle to the root.
    for (item in merged.values.toList()) {
        if (!item.folder) continue
        val visited = mutableSetOf(item.id)
        var parent = item.parent
        while (parent.isNotEmpty()) {
            if (!visited.add(parent)) {
                merged[parent] = merged.getValue(parent).copy(parent = "")
                break
            }
            parent = merged.getValue(parent).parent
        }
    }
    // The desktop may have reused this identity for a non-web bookmark while the phone edited it.
    val renamed = merged.keys.intersect(desktopOnlyIds).associateWith { nextId() }
    fun outputId(id: String) = renamed[id] ?: id
    val children = merged.values.groupBy { it.parent }
    val result = mutableListOf<SyncItem>()
    fun visit(parent: String, depth: Int) {
        require(depth <= BookmarkFolders.MAX_DEPTH)
        val siblings = children[parent].orEmpty().groupBy { it.folder }.values.flatMap {
            mergeOrder(it, base, here, cloud)
        }
        var folders = 0
        var bookmarks = 0
        for (item in siblings) {
            result += item.copy(id = outputId(item.id), parent = outputId(parent),
                position = if (item.folder) folders++ else bookmarks++)
            if (item.folder) visit(item.id, depth + 1)
        }
    }
    visit("", local.rootDepth)
    require(result.size == merged.size)
    val removed = (here.keys + cloud.keys) - merged.keys
    val urlReplacements = base.values.count { old ->
        !old.folder && here[old.id]?.url == old.url &&
            cloud[old.id]?.let { !it.folder && it.url != old.url } == true
    }
    val affected = removed.size + urlReplacements
    val many = (removed.isNotEmpty() && result.none { !it.folder }) ||
        affected >= 10 || (affected > 0 && affected * 2 >= base.size)
    return MergePlan(result, paired.entries.associate { (localId, id) -> outputId(id) to localId },
        removed.size, urlReplacements, many)
}

/** Compare only surviving siblings. Inserting a row before them is not a reorder. */
private fun mergeOrder(
    siblings: List<SyncItem>, base: Map<String, SyncItem>,
    local: Map<String, SyncItem>, remote: Map<String, SyncItem>,
): List<SyncItem> {
    if (siblings.size < 2) return siblings
    val parent = siblings.first().parent
    fun order(side: Map<String, SyncItem>) = siblings.filter { side[it.id]?.parent == parent }
        .sortedBy { side.getValue(it.id).position }
    val shared = siblings.filter { base[it.id]?.parent == parent && local[it.id]?.parent == parent &&
        remote[it.id]?.parent == parent }.mapTo(hashSetOf()) { it.id }
    if (shared.isEmpty()) return siblings.sortedBy { it.position }
    val phone = order(local)
    val desktop = order(remote)
    val common = desktop.filter { it.id in shared }
    // Keep the desktop order if both reordered. Otherwise use the phone order.
    val reordered = common.zipWithNext().any { (a, b) -> base.getValue(a.id).position > base.getValue(b.id).position }
    val sequence = if (reordered) common else phone.filter { it.id in shared }
    // Insert new and moved-in items at the gap they occupied on their originating device.
    val gaps = mutableMapOf<Int, MutableList<SyncItem>>()
    fun insert(items: List<SyncItem>, localOnly: Boolean) {
        var index = 0
        for (item in items) {
            if (item.id in shared) index++
            else if (!localOnly || remote[item.id]?.parent != parent) gaps.getOrPut(index) { mutableListOf() } += item
        }
    }
    insert(desktop, false)
    insert(phone, true)
    return buildList(siblings.size) {
        for ((i, item) in sequence.withIndex()) {
            addAll(gaps[i].orEmpty())
            add(item)
        }
        addAll(gaps[sequence.size].orEmpty())
        addAll(siblings.filter { local[it.id]?.parent != parent && remote[it.id]?.parent != parent })
    }
}
