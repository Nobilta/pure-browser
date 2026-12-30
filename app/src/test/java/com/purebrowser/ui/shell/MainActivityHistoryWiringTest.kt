package com.purebrowser.ui.shell

import android.os.Looper
import androidx.lifecycle.lifecycleScope
import com.purebrowser.App
import com.purebrowser.MainActivity
import com.purebrowser.data.HistoryEntry
import com.purebrowser.privacy.PrivacyMode
import com.purebrowser.tabs.BrowserSessionState
import com.purebrowser.tabs.BrowserSessionStateTest
import com.purebrowser.ui.library.LibraryPager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
class MainActivityHistoryWiringTest {
    private class Fixture(private: Boolean) {
        val app = RuntimeEnvironment.getApplication() as App
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val session = BrowserSessionState(app)
        val pagerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val reloads = AtomicInteger()
        val mainThreadReads = AtomicInteger()
        val pager = LibraryPager<HistoryEntry>(pagerScope, HistoryEntry::id,
            ioDispatcher = Dispatchers.Unconfined) { _, _, _ ->
            reloads.incrementAndGet()
            if (Looper.myLooper() == Looper.getMainLooper()) mainThreadReads.incrementAndGet()
            emptyList()
        }

        init {
            set("sessionState", session)
            set("privacy", PrivacyMode(app).apply { if (private) enter() })
            set("historyManager", app.history)
            set("historyLibrary", pager)
        }

        fun add(url: String) {
            MainActivity::class.java.getDeclaredMethod("addToHistory", String::class.java, String::class.java)
                .apply { isAccessible = true }.invoke(activity, url, "Visited")
            val lifecycleJob = activity.lifecycleScope.coroutineContext[Job]!!
            val deadline = System.nanoTime() + 5_000_000_000L
            while (lifecycleJob.children.any() && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("history writer did not finish", lifecycleJob.children.none())
        }

        private fun set(name: String, value: Any) {
            MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
        }

        fun close() {
            pagerScope.cancel()
            session.normalTabs.cleanup()
            session.privateTabs.cleanup()
        }
    }

    @Test fun acceptedNormalWritesReloadOnMainButRejectedRowsDoNot() {
        val fixture = Fixture(private = false)
        try {
            fixture.add("https://normal.example/")
            assertEquals(1, fixture.reloads.get())
            assertEquals(1, fixture.mainThreadReads.get())
            assertTrue(fixture.app.history.getAllHistory().any { it.url == "https://normal.example/" })

            fixture.add("https://normal.example/?q=" + "x".repeat(8_192))
            assertEquals(1, fixture.reloads.get())
        } finally { fixture.close() }
    }

    @Test fun acceptedPrivateWritesReloadWithoutWritingNormalHistory() {
        val fixture = Fixture(private = true)
        try {
            fixture.add("https://private.example/")
            assertEquals(1, fixture.reloads.get())
            assertEquals(1, fixture.mainThreadReads.get())
            assertTrue(fixture.session.privateHistory.getAllHistory().any { it.url == "https://private.example/" })
            assertFalse(fixture.app.history.getAllHistory().any { it.url == "https://private.example/" })

            fixture.add("https://private.example/?q=" + "x".repeat(8_192))
            assertEquals(1, fixture.reloads.get())
        } finally { fixture.close() }
    }
}
