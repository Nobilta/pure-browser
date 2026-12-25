package com.purebrowser.core

import android.content.Context
import android.graphics.Rect
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.webkit.WebView

/** Chromium pauses video on window hiding; only an opted-in playing page may stay active. */
class BrowserWebView(context: Context) : WebView(context) {
    internal var onSelection: ((WebView, ActionMode) -> Unit)? = null

    override fun startActionMode(callback: ActionMode.Callback, type: Int): ActionMode? {
        val selection = onSelection ?: return super.startActionMode(callback, type)
        return super.startActionMode(SelectionCallback(callback) { selection(this, it) }, type)
    }

    private var actualVisibility = VISIBLE
    var keepMediaOnWindowHidden = false
        set(value) {
            if (field == value) return
            field = value
            super.onWindowVisibilityChanged(if (value) VISIBLE else actualVisibility)
        }
    override fun onWindowVisibilityChanged(visibility: Int) {
        actualVisibility = visibility
        super.onWindowVisibilityChanged(if (keepMediaOnWindowHidden) VISIBLE else visibility)
    }
}

/** Chromium can rebuild the selection menu after the Activity sees the action mode. */
internal class SelectionCallback(
    private val delegate: ActionMode.Callback,
    private val prepare: (ActionMode) -> Unit,
) : ActionMode.Callback2() {
    override fun onCreateActionMode(mode: ActionMode, menu: Menu) = delegate.onCreateActionMode(mode, menu)
    override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
        delegate.onPrepareActionMode(mode, menu)
        prepare(mode)
        return true
    }
    override fun onActionItemClicked(mode: ActionMode, item: MenuItem) = delegate.onActionItemClicked(mode, item)
    override fun onDestroyActionMode(mode: ActionMode) = delegate.onDestroyActionMode(mode)
    override fun onGetContentRect(mode: ActionMode, view: View, rect: Rect) {
        if (delegate is ActionMode.Callback2) delegate.onGetContentRect(mode, view, rect)
        else super.onGetContentRect(mode, view, rect)
    }
}
