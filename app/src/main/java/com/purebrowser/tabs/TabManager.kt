package com.purebrowser.tabs

import android.content.Context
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
                  mediaNavigation: MediaNavigation? = null): String {
        val opener = _tabs.firstOrNull { it.id == openerTabId }
        val tab = TabState(id = UUID.randomUUID().toString(), url = safeTabUrl(url, Int.MAX_VALUE),
            title = LocalHtmlDocument.displayTitle(url, title).take(MAX_TAB_TITLE_LENGTH),
            openerTabId = opener?.id,
            localHtml = opener?.localHtml?.takeIf { url.isBlank() || LocalHtmlDocument.isLocalUrl(url) },
            mediaNavigation = mediaNavigation?.takeIf { it.matches(url) })
        _tabs += tab
        if (select || currentIndex < 0) { currentIndex = _tabs.lastIndex; rememberSelection() }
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

    fun closeTab(index: Int): TabState? {
        if (index !in _tabs.indices) return currentTab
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

    @android.annotation.SuppressLint("UseKtx") // KTX discards the commit result checked here.
    private fun writeMetadata(context: Context, preferenceName: String, snapshot: MetadataSnapshot?): Job {
        pendingSave?.let(saveHandler::removeCallbacks)
        pendingSave = null
        val app = context.applicationContext
        val generation = metadataGeneration
        return metadataWriter.launch {
            val prefs = app.getSharedPreferences(preferenceName, Context.MODE_PRIVATE)
            val encoded = snapshot?.let { encodeTabs(it.rows) }
            synchronized(prefs) {
                if (prefs.getLong(KEY_GENERATION, 0L) == generation) {
                    val editor = prefs.edit()
                    if (snapshot == null) {
                        editor.remove(KEY_TABS)
                        editor.remove(KEY_CURRENT)
                    } else {
                        editor.putString(KEY_TABS, encoded)
                        editor.putInt(KEY_CURRENT, snapshot.current)
                    }
                    if (!editor.commit()) {
                        // The next ordinary save submits a complete fresh snapshot and retries.
                        android.util.Log.w("TabManager", "Tab metadata commit failed")
                    }
                }
            }
        }
    }

    internal data class PersistedTab(val id: String, val url: String, val title: String, val group: String)
    internal data class MetadataSnapshot(val rows: List<PersistedTab>, val current: Int)

    internal fun captureMetadata() = MetadataSnapshot(
        _tabs.map { tab -> PersistedTab(tab.id, tab.url, tab.title, tab.group) },
        currentIndex,
    )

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
                    .put("url", if (com.purebrowser.text.LocalHtmlDocument.isLocalUrl(row.url)) "" else safeTabUrl(row.url))
                    .put("title", if (com.purebrowser.text.LocalHtmlDocument.isLocalUrl(row.url)) "" else sanitizePersistedText(row.title, MAX_TAB_TITLE_LENGTH)).put("group", sanitizePersistedText(row.group, MAX_TAB_GROUP_LENGTH)),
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
            synchronized(prefs) {
                generation = prefs.getLong(KEY_GENERATION, 0L)
                if (!restore) prefs.edit { remove(KEY_TABS); remove(KEY_CURRENT) }
                raw = prefs.getString(KEY_TABS, null)
                current = prefs.getInt(KEY_CURRENT, 0)
            }
            StoredTabs(generation, raw?.let(::decodeTabs).orEmpty(), current)
        }

    internal data class StoredTabs(val generation: Long, val tabs: List<TabState>, val current: Int)

    internal fun restoreMetadata(stored: StoredTabs): Boolean {
        pendingSave?.let(saveHandler::removeCallbacks)
        pendingSave = null
        metadataGeneration = stored.generation
        return applyRestored(stored.tabs, stored.current)
    }

    suspend fun restoreMetadata(context: Context, preferenceName: String, restore: Boolean = true): Boolean =
        restoreMetadata(readMetadata(context, preferenceName, restore))

    fun restoreMetadata(snapshot: Bundle): Boolean {
        val raw = snapshot.getString(KEY_TABS) ?: return false
        return applyRestored(decodeTabs(raw), snapshot.getInt(KEY_CURRENT, 0))
    }

    private fun applyRestored(restored: List<TabState>, current: Int): Boolean {
        if (restored.isEmpty()) return false

        _tabs.forEach(::releaseBitmaps)
        _tabs.clear()
        _tabs += restored
        currentIndex = current.coerceIn(_tabs.indices)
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
                prefs.commitConfirmed(mapOf(
                    KEY_TABS to snapshot.getString(KEY_TABS),
                    KEY_CURRENT to snapshot.getInt(KEY_CURRENT),
                    KEY_GENERATION to generation,
                ))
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

        const val MAX_TAB_ID_LENGTH = 64
        const val MAX_TAB_URL_LENGTH = 8_192
        const val MAX_TAB_TITLE_LENGTH = 512
        const val MAX_TAB_GROUP_LENGTH = 40
        val TAB_ID_PATTERN = Regex("[A-Za-z0-9_-]{1,64}")
        const val ABOUT_BLANK = "about:blank"
        const val KEY_TABS = "tabs"
        const val KEY_CURRENT = "current"
    }
}
