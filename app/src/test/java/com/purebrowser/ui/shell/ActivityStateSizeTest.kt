package com.purebrowser.ui.shell

import android.app.Application
import android.os.Bundle
import android.os.Parcel
import androidx.activity.ComponentActivity
import androidx.savedstate.SavedStateRegistryController
import com.purebrowser.MainActivity
import com.purebrowser.core.BrowserPageHost
import com.purebrowser.privacy.PrivacyMode
import com.purebrowser.tabs.TabManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ActivityStateSizeTest {
    @Test fun savedActivityStateDoesNotTransportTheCompleteTabLibrary() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val registry = ComponentActivity::class.java.getDeclaredField("savedStateRegistryController")
            .apply { isAccessible = true }.get(activity) as SavedStateRegistryController
        registry.performRestore(null)
        val tabs = TabManager()
        val tabCount = 64
        repeat(tabCount - 1) { tabs.createTab() }
        val url = "https://example.com/".padEnd(TabManager.MAX_TAB_URL_LENGTH, '/')
        tabs.tabs.forEach {
            it.url = url
            it.title = "\"".repeat(TabManager.MAX_TAB_TITLE_LENGTH)
            it.group = "\\".repeat(TabManager.MAX_TAB_GROUP_LENGTH)
        }
        fun install(field: String, value: Any) {
            MainActivity::class.java.getDeclaredField(field).apply { isAccessible = true }.set(activity, value)
        }
        // Exercise the real Bundle writer with an empty page host, before any WebView exists.
        install("normalTabManager", tabs)
        install("privacy", PrivacyMode(activity.applicationContext))
        BrowserPageHost(activity) {}.use { pages ->
            install("pages", pages)
            try {
                assertTrue(tabs.snapshotMetadata().getString("tabs")!!.length > 256 * 1024)
                val state = Bundle()
                MainActivity::class.java.getDeclaredMethod("onSaveInstanceState", Bundle::class.java)
                    .apply { isAccessible = true }.invoke(activity, state)
                assertFalse(state.containsKey("normal_tab_snapshot"))
                val parcel = Parcel.obtain()
                try {
                    parcel.writeBundle(state)
                    assertTrue("Activity state must remain small", parcel.dataSize() < 16 * 1024)
                } finally { parcel.recycle() }
                assertEquals(tabCount, tabs.count)
            } finally { tabs.cleanup() }
        }
    }
}
