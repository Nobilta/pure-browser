package com.purebrowser.core

import android.app.Activity
import android.graphics.Rect
import android.view.ActionMode
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.widget.PopupMenu
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BrowserWebViewSelectionTest {
    @Test fun browserActionFollowsEveryChromiumRebuildAndPreservesSelectionPosition() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val view = View(activity)
            val popup = PopupMenu(activity, view)
            val mode = object : ActionMode() {
                override fun setTitle(title: CharSequence?) = Unit
                override fun setTitle(resId: Int) = Unit
                override fun setSubtitle(subtitle: CharSequence?) = Unit
                override fun setSubtitle(resId: Int) = Unit
                override fun setCustomView(view: View?) = Unit
                override fun invalidate() = Unit
                override fun finish() = Unit
                override fun getMenu() = popup.menu
                override fun getTitle() = ""
                override fun getSubtitle() = ""
                override fun getCustomView(): View? = null
                override fun getMenuInflater() = MenuInflater(activity)
            }
            val chromium = object : ActionMode.Callback2() {
                override fun onCreateActionMode(mode: ActionMode, menu: Menu) = true
                override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                    menu.clear()
                    menu.add("Copy")
                    return false
                }
                override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) = outRect.set(1, 2, 3, 4)
                override fun onActionItemClicked(mode: ActionMode, item: MenuItem) = true
                override fun onDestroyActionMode(mode: ActionMode) = Unit
            }
            val callback = SelectionCallback(chromium) { it.menu.add("Translate selection") }
            repeat(2) {
                assertTrue(callback.onPrepareActionMode(mode, popup.menu))
                assertEquals(2, popup.menu.size())
                assertEquals("Copy", popup.menu.getItem(0).title)
                assertEquals("Translate selection", popup.menu.getItem(1).title)
            }
            val bounds = Rect()
            callback.onGetContentRect(mode, view, bounds)
            assertEquals(Rect(1, 2, 3, 4), bounds)
        }
    }
}
