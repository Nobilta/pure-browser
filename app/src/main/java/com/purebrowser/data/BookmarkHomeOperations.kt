package com.purebrowser.data

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.purebrowser.core.UrlUtils
import com.purebrowser.home.HomeRepository
import com.purebrowser.home.HomeShortcut
import com.purebrowser.home.ShortcutIconChange
import com.purebrowser.home.ShortcutSaveResult
import com.purebrowser.search.SearchEngine
import com.purebrowser.search.UrlOrSearch
import com.purebrowser.text.LocalHtmlDocument
import kotlinx.coroutines.CancellationException

/** Complete bookmark/home writes. The caller owns UI publication, the copied icon and Undo. */
internal class BookmarkHomeOperations(context: Context, private val bookmarks: BookmarkManager,
    private val home: HomeRepository) {
    private val app = context.applicationContext
    data class Input(val title: String, val url: String, val addToHome: Boolean)
    data class Saved(val id: Long, val shortcuts: List<HomeShortcut>?)

    fun prepare(title: String, url: String, addToHome: Boolean, engine: SearchEngine): Input? {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return null
        val normalized = resolveBookmarkInput(url, engine) ?: return null
        return Input(cleanTitle, normalized, addToHome && UrlUtils.isHttpUrl(normalized))
    }

    fun save(id: Long?, input: Input, icon: Bitmap?): Saved {
        val row = attempt(-1L) {
            if (id == null) bookmarks.addBookmark(input.title, input.url)
            else if (bookmarks.updateBookmark(id, input.title, input.url)) id else -1L
        }
        if (row < 0) return Saved(row, null)
        if (icon != null) SiteIcons.write(app, input.url, icon)
        return Saved(row, if (input.addToHome) addHome(input.title, input.url, icon) else null)
    }

    fun addHome(title: String, url: String, icon: Bitmap?): List<HomeShortcut>? =
        attempt(null) { home.upsertShortcut(title, url, icon, keepExisting = true) }

    fun editHome(id: String, title: String, url: String, icon: ShortcutIconChange): Pair<ShortcutSaveResult, List<HomeShortcut>?> =
        attempt(ShortcutSaveResult.FAILED to null) {
            val result = home.updateShortcut(id, title, url, icon)
            result to if (result == ShortcutSaveResult.SAVED) home.loadShortcuts() else null
        }

    fun removeHome(id: String): List<HomeShortcut>? = attempt(null) { home.removeShortcut(id) }

    private inline fun <T> attempt(fallback: T, action: () -> T): T = try { action() }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (error: Exception) { Log.w("BookmarkHome", "Saved content operation failed", error); fallback }
}

/** Resolves bookmark editor input with the same normalization and bookmark rules as saving. */
internal fun resolveBookmarkInput(url: String, engine: SearchEngine): String? {
    val raw = url.trim()
    if (!UrlUtils.isNavigableInput(raw)) return null
    val normalized = UrlOrSearch.resolve(raw, engine)
    return normalized.takeIf(::isBookmarkUrl)
}

/** Home shortcuts accept only web bookmarks, judged after normalizing schemeless hosts and ports. */
internal fun isBookmarkHomeUrl(url: String, engine: SearchEngine): Boolean =
    resolveBookmarkInput(url, engine)?.let(UrlUtils::isHttpUrl) == true

/** Full migrations must preserve the same web, app and about links the bookmark editor accepts. */
internal fun isBookmarkUrl(url: String): Boolean =
    !LocalHtmlDocument.isLocalUrl(url) && (UrlUtils.isHttpUrl(url) || UrlUtils.isTypedHandoff(url) ||
        (UrlUtils.schemeOf(url) == "about" && url != "about:blank" && UrlUtils.isNavigableInput(url)))
