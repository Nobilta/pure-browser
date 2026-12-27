package com.purebrowser.tabs

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import com.purebrowser.core.UrlUtils
import com.purebrowser.data.commitConfirmed
import com.purebrowser.text.LocalHtmlDocument
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns one tab stack and the lightweight state associated with each tab.
 *
 * MainActivity keeps separate instances for normal and incognito mode. Keeping this class
 * single-stack avoids the old double-normal/incognito state machine, which could leave a
 * tab in the wrong list when the Activity switched managers. The list is a Compose
 * SnapshotStateList and [revision] changes whenever mutable tab fields change, so tab
 * sheets update immediately after a title, favicon, or close operation.
 */
class TabManager {

    private val _tabs = mutableStateListOf<TabState>()
    private val activationOrder = mutableListOf<String>()

    private fun rememberSelection() {
        currentTab?.id?.let { activationOrder.remove(it); activationOrder.add(it) }
    }

    var currentIndex by mutableIntStateOf(-1)
        private set

    /** Observable revision for mutations to fields inside [TabState]. */
    var revision by mutableIntStateOf(0)
        private set

    val tabs: List<TabState> get() = _tabs
    val currentTab: TabState? get() = _tabs.getOrNull(currentIndex)
    val isCurrentTabPinned: Boolean
        get() {
            revision // Observe in-place pin changes even when no card moves.
            return currentTab?.pinned == true
        }
    val isCurrentTabHomeSuppressed: Boolean
        get() {
            revision // Observe in-place popup transition flags even when no tab switches.
            return currentTab?.suppressHomeDashboard == true
        }
    val count: Int get() = _tabs.size
    private val saveHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var pendingSave: Runnable? = null
    private var metadataGeneration = 0L

    fun scheduleSaveMetadata(context: Context, preferenceName: String) {
        pendingSave?.let(saveHandler::removeCallbacks)
        pendingSave = Runnable { saveMetadata(context.applicationContext, preferenceName) }.also { saveHandler.postDelayed(it, 350) }
    }

    init {
        createTab()
    }

    /** Background tabs remain metadata until selected. */
    fun createTab(url: String = "", select: Boolean = true, title: String = "", openerTabId: String? = null,
                  mediaNavigation: MediaNavigation? = null, insertAfterTabId: String? = null): String {
        val opener = _tabs.firstOrNull { it.id == openerTabId }
        val tab = TabState(id = UUID.randomUUID().toString(), url = safeTabUrl(url, Int.MAX_VALUE),
            title = LocalHtmlDocument.displayTitle(url, title).take(MAX_TAB_TITLE_LENGTH),
            openerTabId = opener?.id,
            localHtml = opener?.localHtml?.takeIf { url.isBlank() || LocalHtmlDocument.isLocalUrl(url) },
            mediaNavigation = mediaNavigation?.takeIf { it.matches(url) })
        val anchorIdx = insertAfterTabId?.let { id -> _tabs.indexOfFirst { it.id == id } }?.takeIf { it >= 0 }
        val insertIndex = if (anchorIdx != null) {
            val firstUnpinned = _tabs.indexOfFirst { !it.pinned }.let { if (it < 0) _tabs.size else it }
            maxOf(anchorIdx + 1, firstUnpinned).coerceAtMost(_tabs.size)
        } else {
            _tabs.size
        }
        _tabs.add(insertIndex, tab)
        if (select || currentIndex < 0) {
            currentIndex = insertIndex
            rememberSelection()
        } else if (insertIndex <= currentIndex) {
            currentIndex++
        }
        changed()
        return tab.id
    }

    fun switchToIndex(index: Int): TabState? {
        if (index !in _tabs.indices) return null
        currentIndex = index
        rememberSelection()
        changed()
        return _tabs[index]
    }

    fun setPinned(index: Int, pinned: Boolean): Boolean {
        if (index !in _tabs.indices) return false
        val tab = _tabs[index]
        if (tab.pinned == pinned) return false
        val selectedId = currentTab?.id
        tab.pinned = pinned
        if (!pinned && tab.localDocumentUri != null) {
            tab.localDocumentUri = null
            tab.localSubpagePath = null
            tab.title = ""
        }
        val pinnedCount = _tabs.count { it.pinned }
        val target = if (pinned) pinnedCount - 1 else pinnedCount
        if (target != index) {
            _tabs.removeAt(index)
            _tabs.add(target, tab)
            currentIndex = _tabs.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
        }
        changed()
        return true
    }

    fun closeTab(index: Int): TabState? {
        if (index !in _tabs.indices || _tabs[index].pinned) return currentTab
        val selectedId = currentTab?.id
        val removed = _tabs.removeAt(index)
        releaseBitmaps(removed)
        activationOrder.remove(removed.id)
        _tabs.forEach { if (it.openerTabId == removed.id) it.openerTabId = null }
        if (_tabs.isEmpty()) {
            currentIndex = -1
            createTab()
        } else {
            val nextId = if (removed.id != selectedId) selectedId else {
                removed.openerTabId?.takeIf { id -> _tabs.any { it.id == id } }
                    ?: activationOrder.lastOrNull { id -> _tabs.any { it.id == id } }
                    ?: _tabs[index.coerceAtMost(_tabs.lastIndex)].id
            }
            currentIndex = _tabs.indexOfFirst { it.id == nextId }.coerceAtLeast(0)
            rememberSelection()
        }
        changed()
        return currentTab
    }

    /**
     * Closes every unpinned tab (or only those in [onlyIds] when non-null), preserving pinned
     * ones; creates a fresh tab if every tab was removed.
     */
    fun clearUnpinnedTabs(onlyIds: Set<String>? = null): List<String> {
        val removed = _tabs.filter { !it.pinned && (onlyIds == null || it.id in onlyIds) }
        if (removed.isEmpty()) return emptyList()
        val removedIds = removed.mapTo(linkedSetOf()) { it.id }
        if (removed.size == _tabs.size) {
            clearAllTabs()
            return removedIds.toList()
        }
        val selectedId = currentTab?.id
        removed.forEach(::releaseBitmaps)
        _tabs.removeAll { it.id in removedIds }
        activationOrder.removeAll(removedIds)
        _tabs.forEach { if (it.openerTabId in removedIds) it.openerTabId = null }
        val nextId = selectedId?.takeIf { id -> _tabs.any { it.id == id } }
            ?: activationOrder.lastOrNull { id -> _tabs.any { it.id == id } }
            ?: _tabs.first().id
        currentIndex = _tabs.indexOfFirst { it.id == nextId }.coerceAtLeast(0)
        rememberSelection()
        changed()
        return removedIds.toList()
    }

    /** Clears this stack and creates one fresh tab for close-all or private-mode exit. */
    fun clearAllTabs() {
        _tabs.forEach(::releaseBitmaps)
        _tabs.clear()
        activationOrder.clear()
        currentIndex = -1
        createTab()
        changed()
    }

    fun saveCurrentState(webView: WebView) {
        currentTab?.let { saveState(it, webView) }
    }

    internal fun saveState(tab: TabState, webView: WebView) {
        // The parked WebView still describes the previous resource directory.
        if (tab.reloadOnSelect) return
        runCatching {
            tab.savedState = Bundle().takeIf { webView.saveState(it) != null }
        }.onFailure {
            // Losing this bundle only costs a document restore later; silence would make the
            // regression invisible in a bug report.
            android.util.Log.w("TabManager", "Could not save the page state for " + tab.id, it)
        }
        refreshMetadata(tab, webView)
    }

    internal fun refreshMetadata(tab: TabState, webView: WebView) {
        if (tab.reloadOnSelect) return
        webView.url?.takeIf { it.isNotBlank() }?.let { tab.url = it }
        webView.title?.takeIf { it.isNotBlank() }?.let { tab.title = LocalHtmlDocument.displayTitle(tab.url, it) }
        changed()
    }

    fun loadCurrentState(webView: WebView): Boolean {
        // A restored Chromium history entry need not retain loadUrl's extra headers.
        // Reload media explicitly through PageNavigator when a parked renderer is unavailable.
        currentTab?.takeIf { it.mediaNavigation?.matches(it.url) == true }?.let {
            it.savedState = null
            return false
        }
        val state = currentTab?.savedState ?: return false
        val restored = runCatching { webView.restoreState(state) != null }.getOrDefault(false)
        if (!restored) {
            currentTab?.savedState = null
            changed()
        }
        return restored
    }

    /** Copy live fields before queueing. The writer outlives its window, including during exit. */
    fun saveMetadata(context: Context, preferenceName: String): Job =
        writeMetadata(context, preferenceName, captureMetadata())

    fun clearMetadata(context: Context, preferenceName: String): Job =
        writeMetadata(context, preferenceName, null)

    private fun writeMetadata(
        context: Context,
        preferenceName: String,
        snapshot: MetadataSnapshot?,
    ): Job {
        pendingSave?.let(saveHandler::removeCallbacks)
        pendingSave = null
        val app = context.applicationContext
        val generation = metadataGeneration
        return metadataWriter.launch {
            val prefs = app.getSharedPreferences(preferenceName, Context.MODE_PRIVATE)
            val encoded = snapshot?.let { encodeTabs(it.rows) }
            val localPins = snapshot?.localHtmlPins.orEmpty()
            val encodedLocalPins = localPins.takeIf { it.isNotEmpty() }?.let(::encodeLocalHtmlPins)
            synchronized(prefs) {
                if (prefs.getLong(KEY_GENERATION, 0L) == generation) {
                    val oldPins = decodeLocalHtmlPins(prefs.getString(KEY_LOCAL_HTML_PINS, null))
                    try {
                        // Failed commits can update the in-memory map. Roll it back so the next
                        // save still sees pending grant additions and removals.
                        prefs.commitConfirmed(mapOf(
                            KEY_LOCAL_HTML_PINS to encodedLocalPins,
                            KEY_TABS to encoded,
                            KEY_CURRENT to snapshot?.current,
                        ))
                    } catch (error: java.io.IOException) {
                        android.util.Log.w("TabManager", "Tab metadata commit failed", error)
                        return@launch
                    }
                    if (localPins != oldPins) {
                        val previous = oldPins.mapTo(HashSet()) { it.uri }
                        val retained = localPins.mapTo(HashSet()) { it.uri }
                        (retained - previous).forEach { retainLocalHtmlGrant(app, it) }
                        releaseLocalHtmlGrants(app, previous - retained)
                    }
                }
            }
        }
    }

    internal data class PersistedTab(
        val id: String,
        val url: String,
        val title: String,
        val group: String,
        val pinned: Boolean = false,
    )
    internal data class PersistedLocalHtmlPin(
        val id: String,
        val uri: Uri,
        val title: String,
        val subpagePath: String? = null,
    )
    internal data class MetadataSnapshot(
        val rows: List<PersistedTab>,
        val current: Int,
        val localHtmlPins: List<PersistedLocalHtmlPin>,
    )

    internal fun captureMetadata(): MetadataSnapshot {
        val pins = mutableListOf<PersistedLocalHtmlPin>()
        val rows = _tabs.map { tab ->
            val activeDoc = tab.localHtml
            val matchedDoc = activeDoc?.takeIf { it.matches(tab.url) }
            val subpage = if (matchedDoc == null) activeDoc?.subpagePath(tab.url) else null
            val resolvedDoc = matchedDoc ?: activeDoc?.takeIf { subpage != null }
            val local = resolvedDoc?.uri ?: tab.localDocumentUri
            val persistedSubpage = if (resolvedDoc != null) subpage else tab.localSubpagePath
            if (tab.pinned && local != null) {
                val persistedTitle = when {
                    subpage != null -> tab.title.ifBlank { LocalHtmlDocument.displayName(tab.url) }
                    matchedDoc != null -> matchedDoc.name
                    else -> tab.title
                }
                safeLocalHtmlUri(local)?.let {
                    pins += PersistedLocalHtmlPin(tab.id, it, persistedTitle, persistedSubpage)
                }
            }
            // An unopened or unavailable file has a blank URL but still carries a private filename.
            if (local != null || LocalHtmlDocument.isLocalUrl(tab.url)) PersistedTab(tab.id, "", "", tab.group)
            else PersistedTab(tab.id, tab.url, tab.title, tab.group, tab.pinned)
        }
        return MetadataSnapshot(rows, currentIndex, pins)
    }

    internal fun snapshotMetadata(snapshot: MetadataSnapshot = captureMetadata()) = Bundle().apply {
        putString(KEY_TABS, encodeTabs(snapshot.rows))
        putInt(KEY_CURRENT, snapshot.current)
    }

    private fun encodeTabs(rows: List<PersistedTab>): String {
        val array = JSONArray()
        rows.forEach { row ->
            array.put(
                JSONObject()
                    .put("id", row.id.take(MAX_TAB_ID_LENGTH))
                    .put("url", safeTabUrl(row.url))
                    .put("title", sanitizePersistedText(row.title, MAX_TAB_TITLE_LENGTH))
                    .put("group", sanitizePersistedText(row.group, MAX_TAB_GROUP_LENGTH))
                    .apply { if (row.pinned) put("pinned", true) },
            )
        }
        return array.toString()
    }

    /** Read behind all prior writes. Only the owning thread publishes the new generation and tabs. */
    internal suspend fun readMetadata(context: Context, preferenceName: String, restore: Boolean = true): StoredTabs =
        withContext(metadataDispatcher) {
            val prefs = context.getSharedPreferences(preferenceName, Context.MODE_PRIVATE)
            val generation: Long
            val raw: String?
            val current: Int
            val localPins: List<PersistedLocalHtmlPin>
            val discardedPins: List<PersistedLocalHtmlPin>
            synchronized(prefs) {
                generation = prefs.getLong(KEY_GENERATION, 0L)
                discardedPins = if (restore) emptyList() else decodeLocalHtmlPins(prefs.getString(KEY_LOCAL_HTML_PINS, null))
                if (!restore) prefs.edit { remove(KEY_TABS); remove(KEY_CURRENT); remove(KEY_LOCAL_HTML_PINS) }
                raw = prefs.getString(KEY_TABS, null)
                current = prefs.getInt(KEY_CURRENT, 0)
                localPins = if (restore) decodeLocalHtmlPins(prefs.getString(KEY_LOCAL_HTML_PINS, null)) else emptyList()
            }
            releaseLocalHtmlGrants(context.applicationContext, discardedPins.map { it.uri })
            StoredTabs(generation, raw?.let(::decodeTabs).orEmpty(), current, localPins)
        }

    internal data class StoredTabs(
        val generation: Long,
        val tabs: List<TabState>,
        val current: Int,
        val localHtmlPins: List<PersistedLocalHtmlPin> = emptyList(),
    )

    internal fun restoreMetadata(stored: StoredTabs): Boolean {
        pendingSave?.let(saveHandler::removeCallbacks)
        pendingSave = null
        metadataGeneration = stored.generation
        return applyRestored(stored.tabs, stored.current, stored.localHtmlPins)
    }

    suspend fun restoreMetadata(context: Context, preferenceName: String, restore: Boolean = true): Boolean =
        restoreMetadata(readMetadata(context, preferenceName, restore))

    fun restoreMetadata(snapshot: Bundle): Boolean {
        val raw = snapshot.getString(KEY_TABS) ?: return false
        return applyRestored(decodeTabs(raw), snapshot.getInt(KEY_CURRENT, 0))
    }

    private fun applyRestored(
        restored: List<TabState>,
        current: Int,
        localHtmlPins: List<PersistedLocalHtmlPin> = emptyList(),
    ): Boolean {
        if (restored.isEmpty()) return false

        val pinsById = localHtmlPins.associateBy { it.id }
        restored.forEach { tab -> pinsById[tab.id]?.let { pin ->
            tab.localDocumentUri = pin.uri
            tab.localSubpagePath = pin.subpagePath
            tab.title = pin.title
            tab.pinned = true
        } }
        val selectedId = restored[current.coerceIn(restored.indices)].id
        val ordered = restored.filter { it.pinned } + restored.filterNot { it.pinned }
        _tabs.forEach(::releaseBitmaps)
        _tabs.clear()
        _tabs += ordered
        currentIndex = _tabs.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
        activationOrder.clear()
        rememberSelection()
        changed()
        return true
    }

    fun cleanup() {
        pendingSave?.run()
        _tabs.forEach(::releaseBitmaps)
        _tabs.clear()
        activationOrder.clear()
        currentIndex = -1
    }

    /** Marks a mutation to a TabState's mutable fields so Compose refreshes tab chrome. */
    fun notifyChanged() {
        changed()
    }

    private fun releaseBitmaps(tab: TabState) {
        // Compose/RenderThread may still be drawing the previous snapshot. Let bitmap
        // references expire naturally instead of recycling memory under a pending frame.
        tab.favicon = null
        tab.thumbnail = null
    }

    private fun changed() {
        revision++
    }

    companion object {
        private const val KEY_GENERATION = "generation"

        private fun decodeTabs(raw: String): List<TabState> = runCatching {
            val array = JSONArray(raw)
            val ids = mutableSetOf<String>()
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val url = safeTabUrl(obj.optString("url"))
                    val title = sanitizePersistedText(obj.optString("title"), MAX_TAB_TITLE_LENGTH)
                    val id = obj.optString("id")
                        .takeIf { TAB_ID_PATTERN.matches(it) && ids.add(it) }
                        ?: UUID.randomUUID().toString()
                    add(
                        TabState(
                            id = id.take(MAX_TAB_ID_LENGTH),
                            url = url,
                            title = title,
                            group = sanitizePersistedText(obj.optString("group"), MAX_TAB_GROUP_LENGTH),
                            pinned = obj.opt("pinned") == true,
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())

        private fun sanitizePersistedText(value: String, maxLength: Int): String = value
            .filterNot { it.isISOControl() }
            .trim()
            .take(maxLength)

        /** A preference blob must never turn into javascript:/file: navigation on restore. */
        private fun safeTabUrl(value: String, limit: Int = MAX_TAB_URL_LENGTH): String {
            val clean = value.filterNot { it.isISOControl() }.trim()
            // A truncated URL can identify a different page. Only bound persisted metadata.
            if (clean.length > limit) return ""
            return when {
                clean.isEmpty() || clean == ABOUT_BLANK -> clean
                UrlUtils.isHttpUrl(clean) -> clean
                else -> ""
            }
        }

        /**
         * One writer for every tab stack: encodes, generation checks and preference writes run
         * there in submission order, so an older snapshot can never land after a newer one.
         */
        private val metadataDispatcher = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "tab-metadata").apply { isDaemon = true }
        }.asCoroutineDispatcher()
        private val metadataWriter = CoroutineScope(SupervisorJob() + metadataDispatcher)

        /** Commit the replacement and invalidate every older live writer in the same edit. */
        internal fun replaceMetadata(context: Context, preferenceName: String, snapshot: Bundle): Long {
            val prefs = context.getSharedPreferences(preferenceName, Context.MODE_PRIVATE)
            return synchronized(prefs) {
                val generation = prefs.getLong(KEY_GENERATION, 0L) + 1
                val previousLocalPins = decodeLocalHtmlPins(prefs.getString(KEY_LOCAL_HTML_PINS, null))
                prefs.commitConfirmed(mapOf(
                    KEY_TABS to snapshot.getString(KEY_TABS),
                    KEY_CURRENT to snapshot.getInt(KEY_CURRENT),
                    KEY_GENERATION to generation,
                    KEY_LOCAL_HTML_PINS to null,
                ))
                releaseLocalHtmlGrants(context.applicationContext, previousLocalPins.map { it.uri })
                generation
            }
        }

        /** Decodes the exact immutable rows committed by [replaceMetadata]. */
        internal fun storedTabs(snapshot: Bundle, generation: Long): StoredTabs =
            StoredTabs(
                generation,
                snapshot.getString(KEY_TABS)?.let(::decodeTabs).orEmpty(),
                snapshot.getInt(KEY_CURRENT, 0),
            )

        private fun safeLocalHtmlUri(uri: Uri): Uri? = uri.normalizeScheme().takeIf {
            it.scheme == "content" && !it.authority.isNullOrBlank() && it.toString().length <= MAX_TAB_URL_LENGTH
        }

        private fun decodeLocalHtmlPins(raw: String?): List<PersistedLocalHtmlPin> = runCatching {
            if (raw.isNullOrBlank()) return@runCatching emptyList()
            val array = JSONArray(raw)
            val ids = HashSet<String>()
            buildList {
                for (index in 0 until array.length()) {
                    val row = array.optJSONObject(index) ?: continue
                    val id = row.optString("id").takeIf { TAB_ID_PATTERN.matches(it) && ids.add(it) } ?: continue
                    val uri = safeLocalHtmlUri(Uri.parse(row.optString("uri"))) ?: continue
                    val title = sanitizePersistedText(row.optString("title"), MAX_TAB_TITLE_LENGTH)
                    val subpage = row.optString("subpage").takeIf {
                        it.isNotEmpty() && it.length <= MAX_TAB_URL_LENGTH &&
                            com.purebrowser.text.LocalHtmlResources.validPath(it)
                    }
                    add(PersistedLocalHtmlPin(id, uri, title, subpage))
                }
            }
        }.getOrDefault(emptyList())

        private fun encodeLocalHtmlPins(rows: List<PersistedLocalHtmlPin>): String = JSONArray().apply {
            rows.forEach { row ->
                put(JSONObject().put("id", row.id.take(MAX_TAB_ID_LENGTH))
                    .put("uri", row.uri.toString())
                    .put("title", sanitizePersistedText(row.title, MAX_TAB_TITLE_LENGTH))
                    .apply { row.subpagePath?.let { put("subpage", it) } })
            }
        }.toString()

        internal fun retainLocalHtmlGrant(context: Context, uri: Uri) {
            try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) {
                // Some file managers only grant temporary access. The tab can ask for a new selection.
            }
        }

        private fun releaseLocalHtmlGrants(context: Context, candidates: Collection<Uri>) {
            if (candidates.isEmpty()) return
            val resolver = context.contentResolver
            val persisted = resolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri }.toSet()
            candidates.distinct().filter { it in persisted }.forEach { uri ->
                try {
                    resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: SecurityException) {
                    // The provider may already have revoked this grant.
                }
            }
        }

        const val MAX_TAB_ID_LENGTH = 64
        const val MAX_TAB_URL_LENGTH = 8_192
        const val MAX_TAB_TITLE_LENGTH = 512
        const val MAX_TAB_GROUP_LENGTH = 40
        val TAB_ID_PATTERN = Regex("[A-Za-z0-9_-]{1,64}")
        const val ABOUT_BLANK = "about:blank"
        const val KEY_TABS = "tabs"
        const val KEY_CURRENT = "current"
        private const val KEY_LOCAL_HTML_PINS = "pinned_local_html"
    }
}
