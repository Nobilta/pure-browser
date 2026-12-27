package com.purebrowser.tabs

import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.purebrowser.core.UrlUtils

/**
 * State of a single browser tab.
 *
 * A tab is a lightweight record: URL, title, scroll position, and the WebView's saved
 * state bundle. A resident page keeps its own WebView owned by the Activity's
 * BrowserPageHost (WebViewPool creates fresh instances and discards/destroys them);
 * WebViews are not shared or swapped between tabs. A tab without a resident page is
 * represented by this metadata and [savedState] until a new WebView is acquired.
 */
data class TabState(
    val id: String,
    var url: String = "",
    var localHtml: com.purebrowser.text.LocalHtmlDocument? = null,
    /** Only while a pinned local file awaits reopening or reselection in the normal session. */
    var localDocumentUri: Uri? = null,
    /** Relative path inside the granted resource folder when a pinned local tab was on a subpage. */
    var localSubpagePath: String? = null,
    /** A resource-folder change needs a reload when a suspended page returns to the foreground. */
    var reloadOnSelect: Boolean = false,
    var title: String = "",
    var favicon: Bitmap? = null,
    var savedState: Bundle? = null,
    var group: String = "",
    var pinned: Boolean = false,
    /** Session-only navigation relationship; never crosses normal/private stacks. */
    var openerTabId: String? = null,
    /** Suppresses the navigation home dashboard on a popup tab's initial about:blank before it navigates. */
    var suppressHomeDashboard: Boolean = false,
    /** Retained in this tab stack only; excluded from saved session metadata. */
    var mediaNavigation: MediaNavigation? = null,
) {
    // PixelCopy can deliver after a lazy grid item has already composed.
    var thumbnail: Bitmap? by mutableStateOf(null)

    /** A fragment jump keeps the document. A different page cannot reuse its history or image. */
    internal fun discardSnapshotsForNavigation(target: String) {
        if (savedState == null && thumbnail == null) return
        if (UrlUtils.sameNavigationUrl(url.substringBefore('#'), target.substringBefore('#'))) return
        savedState = null
        thumbnail = null
    }
}
