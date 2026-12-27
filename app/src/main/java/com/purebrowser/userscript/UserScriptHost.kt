package com.purebrowser.userscript

import android.webkit.WebView

/** Optional browser host hooks for tab, download, and notification GM APIs. */
interface UserScriptHost {
    /** Opens [url] in a new tab and returns the created tab id, or null if refused. */
    fun openTab(opener: WebView, url: String, active: Boolean, insert: Boolean): String? = null

    /** Closes a tab by [tabId] if it exists and is not pinned. */
    fun closeTabById(tabId: String): Boolean = false

    /** Closes the tab owning [view] if it exists and is not pinned. */
    fun closeTabForView(view: WebView): Boolean = false

    /** Focuses the tab owning [view]. */
    fun focusTabForView(view: WebView): Boolean = false

    /** Hands a validated script download to the browser's download confirmation flow. */
    fun requestDownload(
        view: WebView,
        url: String,
        filename: String?,
        referer: String?,
        sourcePageUrl: String = referer.orEmpty(),
        expectedPrivate: Boolean = false,
    ): Boolean = false

    /** Displays an in-app notification with optional click and completion callbacks. */
    fun showNotification(
        view: WebView,
        scriptName: String,
        title: String,
        text: String,
        hasOnClick: Boolean,
        onClick: () -> Unit,
        onDone: (clicked: Boolean) -> Unit,
    ): Boolean = false

    companion object {
        val NONE: UserScriptHost = object : UserScriptHost {}
    }
}
