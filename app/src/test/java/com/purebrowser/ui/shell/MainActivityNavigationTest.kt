package com.purebrowser.ui.shell

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import android.webkit.WebView
import androidx.lifecycle.ViewModelProvider
import com.purebrowser.App
import com.purebrowser.MainActivity
import com.purebrowser.core.BrowserPageHost
import com.purebrowser.core.BrowserWebViewClient
import com.purebrowser.core.NavigationReadiness
import com.purebrowser.data.BookmarkManager
import com.purebrowser.data.BrowserDatabase
import com.purebrowser.download.DownloadTransferService
import com.purebrowser.download.closeAndAwait
import com.purebrowser.home.HomeRepository
import com.purebrowser.search.SearchEngine
import com.purebrowser.tabs.BrowserSessionState
import com.purebrowser.tabs.BrowserSessionCleanupTest
import com.purebrowser.privacy.ClearDataRequest
import com.purebrowser.privacy.ClearDataType
import com.purebrowser.privacy.HistoryPeriod
import com.purebrowser.tabs.BrowserSessionStateTest
import com.purebrowser.tabs.TabManager
import com.purebrowser.tabs.resetApplicationFactory
import com.purebrowser.ui.settings.ScriptEditorExit
import com.purebrowser.ui.settings.ScriptEditorExit.Target as ScriptTarget
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MainActivityNavigationTest {
    @org.junit.Before @org.junit.After
    fun useCurrentApplication() = resetApplicationFactory()

    // Keep the startup WebView's endless loading animation out of setup()'s idle drain.
    // Recreate needs an automatic first frame for windowFocusChanged, so pause only
    // those windows which never recreate, after the initial decor has attached.
    private fun openWindow(app: App, recreate: Boolean) =
        synchronized(app.getSharedPreferences("normal_tabs", 0)) {
            Robolectric.buildActivity(MainActivity::class.java).setup().windowFocusChanged(true).also {
                if (!recreate) ShadowChoreographer.setPaused(true)
            }
        }

    @Test
    @Config(application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
    @LooperMode(LooperMode.Mode.PAUSED)
    fun newerLinkDuringRestoreReplacesLaunchUrl() {
        val latest = "https://newer.example/"
        checkDeferredIntents(Intent(Intent.ACTION_VIEW, Uri.parse(latest)), expectedUrl = latest)
    }

    @Test
    @Config(application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
    @LooperMode(LooperMode.Mode.PAUSED)
    fun downloadNotificationDuringRestoreReplacesThePendingLink() {
        checkDeferredIntents(
            Intent(Intent.ACTION_VIEW, Uri.parse("https://superseded.example/")),
            Intent(DownloadTransferService.ACTION_SHOW_DOWNLOAD),
            Intent(Intent.ACTION_MAIN),
            expectedUrl = null,
            recreate = true,
        )
    }

    @Test
    @Config(application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
    @LooperMode(LooperMode.Mode.PAUSED)
    fun unansweredEditorTargetsNeverEnterStartupQueuesAndAreReleasedWithTheirSession() {
        val app = RuntimeEnvironment.getApplication() as App
        FirstUsePreferences(app).markSeen("welcome_seen")
        app.getSharedPreferences("browser_preferences", 0).edit().putBoolean("auto_check_updates", false).apply()
        val controller = openWindow(app, recreate = true)
        fun session() = ViewModelProvider(controller.get())[BrowserSessionState::class.java]
        val state = session()
        val editor = state.scriptEditor
        val link = "https://incoming.example/"
        val script = "https://example.org/preview.user.js"
        val uri = Uri.parse("content://reader.test/wait.html")
        try {
            val main = shadowOf(Looper.getMainLooper())
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!state.initialized && System.nanoTime() < deadline) {
                main.idleFor(Duration.ofMillis(20))
                Thread.sleep(10)
            }
            assertTrue(state.initialized)
            val source = ScriptEditorExit.Source().apply { text = "// unsaved" }
            editor.source = source
            fun pendingAfterRecreation(): ScriptTarget {
                val first = checkNotNull(editor.pending)
                controller.newIntent(Intent(Intent.ACTION_VIEW, Uri.parse("https://ignored.example/")))
                assertNull(state.pendingLaunch)
                assertNull(state.pendingExternalNavigation)
                controller.recreate()
                assertSame(state, session())
                assertSame(source, editor.source)
                assertSame(first, editor.pending)
                assertNull(state.pendingLaunch)
                assertNull(state.pendingExternalNavigation)
                assertNull(state.downloadFocusId)
                assertTrue(state.normalTabs.tabs.none { it.url == link || it.localHtml != null })
                editor.answer(first, leave = false) { error("Keep editing must cancel the target") }
                return first
            }
            controller.newIntent(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
            assertEquals(link, (pendingAfterRecreation() as ScriptTarget.Link).text)
            controller.newIntent(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "text/html")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            assertEquals(uri, (pendingAfterRecreation() as ScriptTarget.Html).launch.fileUri)
            controller.newIntent(Intent(DownloadTransferService.ACTION_SHOW_DOWNLOAD)
                .putExtra(DownloadTransferService.EXTRA_DOWNLOAD_ID, 71L))
            assertEquals(71L, (pendingAfterRecreation() as ScriptTarget.Download).id)
            assertTrue(controller.get().onUserScriptUrl(script))
            assertEquals(script, (pendingAfterRecreation() as ScriptTarget.Import).url)
            controller.newIntent(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
            assertNotNull(editor.pending)
            state.beginPrivateSession()
            assertNull(editor.pending)
            assertNull(editor.source)
            editor.source = ScriptEditorExit.Source().apply { text = "// private" }
            controller.newIntent(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
            assertNotNull(editor.pending)
        } finally {
            controller.pause().stop().destroy()
            app.downloadHandler.closeAndAwait()
        }
        assertNull(editor.pending)
        assertNull(editor.source)
    }

    @Test
    @Config(application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
    @LooperMode(LooperMode.Mode.PAUSED)
    fun privateStartupLinkWaitsForAnAttachedPageThenOpensExactlyOnce() {
        val app = RuntimeEnvironment.getApplication() as App
        FirstUsePreferences(app).markSeen("welcome_seen")
        app.getSharedPreferences("browser_preferences", 0).edit()
            .putBoolean("auto_check_updates", false).putBoolean("incognito_enabled", true).apply()
        HomeRepository(app).saveRestoreLastSession(true)
        val url = "https://pending.example/"
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        try {
            // Hold the metadata read so attachment failure precedes the launch dispatch.
            val session = synchronized(app.getSharedPreferences("normal_tabs", 0)) {
                controller.setup()
                ShadowChoreographer.setPaused(true)
                val activity = controller.get()
                val pages = MainActivity::class.java.getDeclaredField("pages")
                    .apply { isAccessible = true }.get(activity) as BrowserPageHost
                pages.current?.let(pages::discard)
                @Suppress("UNCHECKED_CAST")
                val failed = MainActivity::class.java.getDeclaredField("profileUnavailable\$delegate")
                    .apply { isAccessible = true }.get(activity) as androidx.compose.runtime.MutableState<Boolean>
                failed.value = true
                ViewModelProvider(activity)[BrowserSessionState::class.java]
            }
            val main = shadowOf(Looper.getMainLooper())
            fun await(condition: () -> Boolean) {
                val deadline = System.nanoTime() + 5_000_000_000L
                while (!condition() && System.nanoTime() < deadline) {
                    // The frame clock is paused, so deliver snapshotFlow notifications explicitly.
                    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                    main.idleFor(Duration.ofMillis(20))
                    Thread.sleep(10)
                }
                assertTrue(condition())
            }
            await { session.initialized && session.pendingExternalNavigation?.text == url }
            assertTrue(session.privacy.isIncognito)
            assertTrue(session.privateTabs.tabs.none { it.url == url })
            MainActivity::class.java.getDeclaredMethod("retryPrivateProfile").apply { isAccessible = true }
                .invoke(controller.get())
            await { session.pendingExternalNavigation == null && session.privateTabs.currentTab?.url == url }
            assertEquals(1, session.privateTabs.tabs.count { it.url == url })
            assertTrue(session.normalTabs.tabs.none { it.url == url })
        } finally {
            controller.pause().stop().destroy()
            ShadowChoreographer.setPaused(false)
            app.downloadHandler.closeAndAwait()
        }
    }

    @Test
    @Config(application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
    @LooperMode(LooperMode.Mode.PAUSED)
    fun deferredPrivateStartKeepsItsLinkButManualModeSwitchDiscardsIt() {
        val app = RuntimeEnvironment.getApplication() as App
        FirstUsePreferences(app).markSeen("welcome_seen")
        app.getSharedPreferences("browser_preferences", 0).edit().putBoolean("auto_check_updates", false).apply()
        val controller = openWindow(app, recreate = false)
        try {
            val activity = controller.get()
            val session = ViewModelProvider(activity)[BrowserSessionState::class.java]
            val link = session.retainExternalNavigation("https://pending.example/")
            val switch = MainActivity::class.java.getDeclaredMethod("performIncognitoSwitch",
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            assertEquals(true, switch.invoke(activity, true, true))
            assertEquals(link, session.pendingExternalNavigation)
            assertEquals(true, switch.invoke(activity, false, false))
            assertNull(session.pendingExternalNavigation)
        } finally {
            controller.pause().stop().destroy()
            app.downloadHandler.closeAndAwait()
        }
    }

    @Test
    @Config(application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
    @LooperMode(LooperMode.Mode.PAUSED)
    fun outsideDismissalOfNestedSiteSettingsClearsItsActivityOwnedOrigin() {
        val app = RuntimeEnvironment.getApplication() as App
        FirstUsePreferences(app).markSeen("welcome_seen")
        app.getSharedPreferences("browser_preferences", 0).edit().putBoolean("auto_check_updates", false).apply()
        val controller = openWindow(app, recreate = false)
        try {
            val activity = controller.get()
            val session = ViewModelProvider(activity)[BrowserSessionState::class.java]
            val sheets = MainActivity::class.java.getDeclaredField("sheetNavigation")
                .apply { isAccessible = true }.get(activity) as BrowserSheetNavigation
            sheets.open(BrowserSheetNavigation.Destination.MENU)
            assertTrue(sheets.push(sheets.current!!, BrowserSheetNavigation.Destination.SITE_SETTINGS))
            session.siteSettingsOrigin = "https://example.test"

            MainActivity::class.java.getDeclaredMethod("dismissSheetStack").apply { isAccessible = true }
                .invoke(activity)

            assertNull("closing the full surface must not leave an independent site panel queued",
                session.siteSettingsOrigin)
            assertNull(sheets.current)
        } finally {
            controller.pause().stop().destroy()
            app.downloadHandler.closeAndAwait()
        }
    }

    @Test
    @Config(application = App::class, shadows = [BrowserSessionCleanupTest.Features::class,
        BrowserSessionCleanupTest.Storage::class])
    @LooperMode(LooperMode.Mode.PAUSED)
    fun localHtmlWaitsForCleanupAcrossWindowRecreation() {
        val app = RuntimeEnvironment.getApplication() as App
        FirstUsePreferences(app).markSeen("welcome_seen")
        app.getSharedPreferences("browser_preferences", 0).edit().putBoolean("auto_check_updates", false).apply()
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val uri = Uri.parse("content://reader.test/example.html")
        shadowOf(app.contentResolver).registerInputStream(uri, "<p>test</p>".byteInputStream())
        val main = shadowOf(Looper.getMainLooper())
        fun await(condition: () -> Boolean) {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!condition() && System.nanoTime() < deadline) {
                main.idleFor(Duration.ofMillis(20))
                Thread.sleep(10)
            }
            assertTrue(condition())
        }
        try {
            // As in checkDeferredIntents, hold the metadata read until the window is
            // attached. Start cleanup before the first load so the shadow WebView cannot
            // start an endless progress animation while setup() drains the main queue.
            val session = synchronized(app.getSharedPreferences("normal_tabs", 0)) {
                controller.setup().windowFocusChanged(true)
                ViewModelProvider(controller.get())[BrowserSessionState::class.java].also {
                    it.clearBrowsingData(ClearDataRequest(setOf(ClearDataType.WEBSITE_DATA), HistoryPeriod.ALL))
                }
            }
            await { session.initialized && BrowserSessionCleanupTest.Storage.complete != null }
            controller.newIntent(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "text/html")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            assertEquals(uri, session.pendingLaunch?.fileUri)
            controller.recreate()
            assertEquals(uri, session.pendingLaunch?.fileUri)
            // Drive the loading indicator with await() while the shadow WebView loads.
            ShadowChoreographer.setPaused(true)
            BrowserSessionCleanupTest.Storage.complete!!.run()
            await { session.normalTabs.currentTab?.localHtml?.uri == uri }
            assertNull(session.pendingLaunch)
            assertEquals(1, session.normalTabs.tabs.count { it.localHtml?.uri == uri })
        } finally {
            controller.pause().stop().destroy()
            BrowserSessionCleanupTest.Storage.complete = null
            app.downloadHandler.closeAndAwait()
        }
    }

    private fun checkDeferredIntents(vararg followups: Intent, expectedUrl: String?, recreate: Boolean = false) {
        val app = RuntimeEnvironment.getApplication() as App
        FirstUsePreferences(app).markSeen("welcome_seen")
        app.getSharedPreferences("browser_preferences", 0).edit().putBoolean("auto_check_updates", false).apply()
        HomeRepository(app).saveRestoreLastSession(true)
        val restored = "https://existing.example/"
        val prefs = app.getSharedPreferences("normal_tabs", 0)
        prefs.edit().putString(TabManager.KEY_TABS, """[{"url":"$restored"}]""").apply()
        val initial = Intent(Intent.ACTION_VIEW, Uri.parse("https://initial.example/"))
        val controller = Robolectric.buildActivity(MainActivity::class.java, initial)
        try {
            // Hold the same monitor readMetadata uses so all intents precede publication.
            val state = synchronized(prefs) {
                controller.setup()
                val session = ViewModelProvider(controller.get())[BrowserSessionState::class.java]
                assertSame(app, session.getApplication<App>())
                followups.forEach { controller.newIntent(it) }
                assertFalse(session.initialized)
                if (recreate) {
                    controller.recreate()
                    assertSame(session, ViewModelProvider(controller.get())[BrowserSessionState::class.java])
                }
                ShadowChoreographer.setPaused(true)
                session
            }
            val deadline = System.nanoTime() + 5_000_000_000L
            val main = shadowOf(Looper.getMainLooper())
            val sheets = MainActivity::class.java.getDeclaredField("sheetNavigation")
                .apply { isAccessible = true }.get(controller.get()) as BrowserSheetNavigation
            // Tab metadata is ready before the Activity dispatches the pending navigation.
            fun dispatched() = state.initialized && if (expectedUrl == null) {
                sheets.current?.destination == BrowserSheetNavigation.Destination.DOWNLOADS
            } else state.pendingExternalNavigation == null && state.normalTabs.currentTab?.url == expectedUrl
            while (!dispatched() && System.nanoTime() < deadline) {
                main.idleFor(Duration.ofMillis(20))
                Thread.sleep(10)
            }
            assertTrue(state.initialized)
            assertNull(state.pendingLaunch)
            assertNull(state.pendingExternalNavigation)
            assertEquals(listOfNotNull(restored, expectedUrl), state.normalTabs.tabs.map { it.url })
            assertEquals(if (expectedUrl == null) BrowserSheetNavigation.Destination.DOWNLOADS else null,
                sheets.current?.destination)
        } finally {
            controller.pause().stop().destroy()
            app.downloadHandler.closeAndAwait()
        }
    }

    @Test
    @Config(application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
    @LooperMode(LooperMode.Mode.PAUSED)
    fun faviconDatabaseReadFailureSkipsTheUpdateAndRecyclesItsCopy() = runBlocking {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val context = RuntimeEnvironment.getApplication()
        val bookmarks = BookmarkManager(context)
        val helper = BrowserDatabase.acquire(context)
        val database = helper.writableDatabase
        val copy = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        var renamed = false
        try {
            MainActivity::class.java.getDeclaredField("bookmarkManager")
                .apply { isAccessible = true }.set(activity, bookmarks)
            MainActivity::class.java.getDeclaredField("homeRepository")
                .apply { isAccessible = true }.set(activity, HomeRepository(context))
            // A correlated query against a missing table reproduces a recoverable read failure.
            // Restoring the original table keeps the process-shared helper clean for later tests.
            database.execSQL("ALTER TABLE bookmarks RENAME TO bookmarks_favicon_backup")
            renamed = true
            database.execSQL("CREATE VIEW bookmarks AS SELECT * FROM missing_bookmarks_favicon_source")

            activity.persistSiteIcon("https://example.test/", copy)
            assertTrue(copy.isRecycled)
        } finally {
            if (renamed) {
                database.execSQL("DROP VIEW IF EXISTS bookmarks")
                database.execSQL("ALTER TABLE bookmarks_favicon_backup RENAME TO bookmarks")
            }
            if (!copy.isRecycled) copy.recycle()
            bookmarks.close()
            BrowserDatabase.release(helper)
        }
    }

    @Test fun callbacksCannotAdoptASelectedTabBeforeItsPageIsAttached() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val tabs = TabManager()
        val view = WebView(activity)
        BrowserPageHost(activity) {}.use { pages ->
            try {
                MainActivity::class.java.getDeclaredField("pages").apply { isAccessible = true }.set(activity, pages)
                MainActivity::class.java.getDeclaredField("tabManager").apply { isAccessible = true }.set(activity, tabs)
                pages.setForeground(view, tabs.currentTab!!.id)
                assertTrue(activity.isCurrentWebView(view))
                tabs.createTab("https://next.example/")
                assertFalse(activity.isCurrentWebView(view))
                BrowserWebViewClient(activity).doUpdateVisitedHistory(view, "https://previous.example/", false)
                assertEquals("https://next.example/", tabs.currentTab!!.url)
                pages.setForeground(view, tabs.currentTab!!.id)
                assertTrue(activity.isCurrentWebView(view))
            } finally { view.destroy(); tabs.cleanup() }
        }
    }

    @Test fun aCanonicalErrorBeforePageStartShowsRecoveryAndRejectsOtherDocuments() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val state = MainActivity::class.java.getDeclaredField("state")
            .apply { isAccessible = true }.get(activity) as BrowserState
        val tabs = TabManager()
        MainActivity::class.java.getDeclaredField("tabManager")
            .apply { isAccessible = true }.set(activity, tabs)
        BrowserPageHost(activity) {}.use { pages ->
            val source = pages.acquire({}, { false })
            pages.setForeground(source, tabs.currentTab!!.id)
            try {
                MainActivity::class.java.getDeclaredField("pages")
                    .apply { isAccessible = true }.set(activity, pages)
                state.onNavigationRequested("https://dead.invalid")
                activity.onPageError(source, "https://previous.example/", -2, "Previous failure")
                assertNull(state.pageFailure)
                assertTrue(state.isLoading)
                activity.onPageError(source, "https://dead.invalid/", -2, "DNS failure")
                assertEquals("https://dead.invalid/", state.pageFailure?.url)
                assertFalse(state.isLoading)
                state.onPageFinished("https://dead.invalid/", false, false)
                state.onPageCommitVisible("https://dead.invalid/")
                assertNotNull(state.pageFailure)
            } finally { tabs.cleanup() }
        }
    }

    @Test fun callbacksFromTheDepartingDocumentCannotReplaceAPendingRequest() {
        for (previous in listOf("about:blank", "https://previous.example/page")) {
            val activity = Robolectric.buildActivity(MainActivity::class.java).get()
            val view = object : WebView(activity) {
                var requested: String? = null
                // Real Chromium retains getUrl() until response headers arrive. Its Robolectric
                // shadow changes it immediately in loadUrl(), hiding this callback window.
                override fun getUrl() = previous
                override fun loadUrl(url: String) { requested = url }
            }
            val tabs = TabManager()
            val state = MainActivity::class.java.getDeclaredField("state")
                .apply { isAccessible = true }.get(activity) as BrowserState
            fun install(field: String, value: Any) {
                MainActivity::class.java.getDeclaredField(field).apply { isAccessible = true }.set(activity, value)
            }
            BrowserPageHost(activity) {}.use { pages ->
                try {
                    pages.setForeground(view, tabs.currentTab!!.id)
                    install("pages", pages)
                    install("tabManager", tabs)
                    state.onPageStarted(previous)
                    state.onPageFinished(previous, false, false)
                    tabs.currentTab!!.url = previous
                    val navigator = PageNavigator(
                        state, { view }, { tabs }, { SearchEngine.BAIDU }, { "about:blank" }, { 0L },
                        NavigationReadiness(TestScope(), { true }, { true }, { true }, {}, {}),
                        prepareNavigation = {}, importUserScript = { false }, openExternal = {},
                        startDownload = {}, openNewTab = {}, clearHistoryAfterNavigation = {},
                    )
                    val target = "https://target.example/slow"
                    navigator.navigate(target)
                    assertEquals(target, view.requested)
                    assertEquals(previous, view.url)
                    val pendingAddress = state.omnibarValue

                    // Exercise the actual WebView-client -> Activity boundary before any native
                    // callback may change tab metadata, readiness, or document-owned features.
                    val client = BrowserWebViewClient(activity)
                    client.onPageStarted(view, previous, null)
                    client.doUpdateVisitedHistory(view, previous, false)
                    client.onPageCommitVisible(view, previous)
                    client.onPageFinished(view, previous)
                    val pendingTitle = tabs.currentTab!!.title
                    activity.onTitleChanged("Late title from the previous page")
                    assertNull(state.pageTitle)
                    assertEquals(pendingTitle, tabs.currentTab!!.title)
                    assertEquals(target, state.currentUrl)
                    assertEquals(pendingAddress, state.omnibarValue)
                    assertEquals(target, tabs.currentTab!!.url)
                    assertNull(pages.readyTabId)
                    assertTrue(state.isLoading)
                } finally {
                    view.destroy()
                    tabs.cleanup()
                }
            }
        }
    }

    @Test
    @Config(application = App::class, shadows = [BrowserSessionStateTest.NoProfiles::class])
    @LooperMode(LooperMode.Mode.PAUSED)
    fun popupCreationDetachesOldTranslationSessionBeforeChangingOwner() {
        val app = RuntimeEnvironment.getApplication() as App
        FirstUsePreferences(app).markSeen("welcome_seen")
        app.getSharedPreferences("browser_preferences", 0).edit().putBoolean("auto_check_updates", false).apply()
        val controller = openWindow(app, recreate = false)
        try {
            val activity = controller.get()
            val translation = (MainActivity::class.java.getDeclaredField("translation\$delegate")
                .apply { isAccessible = true }.get(activity) as Lazy<*>).value as com.purebrowser.translate.TranslationController
            val tabs = MainActivity::class.java.getDeclaredField("tabManager")
                .apply { isAccessible = true }.get(activity) as TabManager
            val pages = MainActivity::class.java.getDeclaredField("pages")
                .apply { isAccessible = true }.get(activity) as BrowserPageHost
            val oldTabId = tabs.currentTab!!.id
            pages.setForeground(pages.current, oldTabId)
            fun setState(name: String, value: Boolean) {
                val field = com.purebrowser.translate.TranslationController::class.java.declaredFields
                    .first { it.name.startsWith(name) && androidx.compose.runtime.MutableState::class.java.isAssignableFrom(it.type) }
                    .apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                val state = field.get(translation) as androidx.compose.runtime.MutableState<Boolean>
                state.value = value
            }
            setState("sessionActive", true)
            setState("complete", false)
            setState("busy", true)
            assertTrue(translation.busy && translation.sessionActive)

            val popup = MainActivity::class.java.getDeclaredMethod("createPopupTab", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(activity, true) as? WebView

            assertNotNull(popup)
            val newTabId = tabs.currentTab!!.id
            assertNotEquals(oldTabId, newTabId)
            assertEquals(newTabId, pages.ownerTabId)
            assertTrue("Popup tab must suppress home dashboard before target URL starts", tabs.isCurrentTabHomeSuppressed)
            assertFalse(translation.busy)
            assertFalse(translation.sessionActive)

            // Initial empty about:blank finish on the fresh popup WebView must not flash Home.
            activity.onPageFinished(activity.webView, "about:blank", false, false)
            assertTrue(tabs.isCurrentTabHomeSuppressed)

            // Once the real target URL begins loading, suppression clears cleanly.
            activity.onPageStarted(activity.webView, "https://popup-target.example/page")
            assertFalse(tabs.isCurrentTabHomeSuppressed)
        } finally {
            controller.pause().stop().destroy()
            ShadowChoreographer.setPaused(false)
        }
    }

    @Test fun webViewErrorsOnRedirectsPopupsAndLateErrorPageStartNeverExposeNativeErrorPage() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val state = MainActivity::class.java.getDeclaredField("state")
            .apply { isAccessible = true }.get(activity) as BrowserState
        val tabs = TabManager()
        MainActivity::class.java.getDeclaredField("tabManager")
            .apply { isAccessible = true }.set(activity, tabs)
        BrowserPageHost(activity) {}.use { pages ->
            val source = pages.acquire({}, { false })
            pages.setForeground(source, tabs.currentTab!!.id)
            try {
                MainActivity::class.java.getDeclaredField("pages")
                    .apply { isAccessible = true }.set(activity, pages)

                // 1. Loaded page clicks a link that fails before onPageStarted (clears readyTabId).
                state.onPageStarted("https://origin.example/")
                state.onPageFinished("https://origin.example/", false, false)
                pages.readyTabId = tabs.currentTab!!.id
                MainActivity::class.java.getDeclaredField("lastMainFrameNavigationUrl")
                    .apply { isAccessible = true }.set(activity, "https://broken-link.invalid/")
                activity.onPageError(source, "https://broken-link.invalid/", android.webkit.WebViewClient.ERROR_HOST_LOOKUP, "net::ERR_NAME_NOT_RESOLVED")
                assertEquals("https://broken-link.invalid/", state.pageFailure?.url)
                assertEquals("https://broken-link.invalid/", state.currentUrl)
                assertNull("Failed navigation must clear stale readyTabId", pages.readyTabId)

                // 2. Chromium fires late onPageStarted + onPageCommitVisible for its built-in error document.
                assertTrue(state.isErrorDocumentCallback("https://broken-link.invalid/"))
                activity.onPageStarted(source, "https://broken-link.invalid/")
                state.onPageCommitVisible("https://broken-link.invalid/")
                assertNotNull("Late error-document start/commit must not clear PageRecovery", state.pageFailure)

                // 2b. Navigating away (e.g. Back/omnibar) rejects a late error from the departing view.url.
                val departingView = object : WebView(activity) {
                    override fun getUrl() = "https://broken-link.invalid/"
                }
                try {
                    pages.setForeground(departingView, tabs.currentTab!!.id)
                    state.onNavigationRequested("https://next-dest.example/")
                    activity.onPageError(departingView, "https://broken-link.invalid/", android.webkit.WebViewClient.ERROR_CONNECT, "net::ERR_CONNECTION_REFUSED")
                    assertEquals("https://next-dest.example/", state.currentUrl)
                    assertTrue(state.isLoading)
                } finally {
                    pages.setForeground(source, tabs.currentTab!!.id)
                    departingView.destroy()
                }

                // 3. Explicit retry clears isErrorDocumentCallback and dismisses PageRecovery on commit.
                state.onNavigationRequested("https://broken-link.invalid/")
                assertFalse(state.isErrorDocumentCallback("https://broken-link.invalid/"))
                state.onPageStarted("https://broken-link.invalid/")
                state.onPageCommitVisible("https://broken-link.invalid/")
                assertNull(state.pageFailure)

                // 4. Popup tab awaiting its initial URL fails before onPageStarted.
                tabs.currentTab!!.suppressHomeDashboard = true
                tabs.notifyChanged()
                state.onPageStarted("about:blank")
                activity.onPageError(source, "https://popup-dead.invalid/", android.webkit.WebViewClient.ERROR_CONNECT, "net::ERR_CONNECTION_REFUSED")
                assertEquals("https://popup-dead.invalid/", state.pageFailure?.url)
                assertFalse(tabs.isCurrentTabHomeSuppressed)

                // 5. Empty description remains a cancelled navigation (no error overlay).
                state.pageFailure = null
                state.onPageStarted("https://live.example/")
                state.onPageFinished("https://live.example/", false, false)
                activity.onPageError(source, "https://cancelled.example/", android.webkit.WebViewClient.ERROR_UNKNOWN, "")
                assertNull(state.pageFailure)
                assertEquals("https://live.example/", state.currentUrl)

                state.onPageStarted("https://new.example/")
                activity.onPageError(source, "https://live.example/", android.webkit.WebViewClient.ERROR_CONNECT, "late error")
                assertTrue(state.isLoading)
                assertEquals("https://new.example/", state.currentUrl)
                assertNull(state.pageFailure)

                // 6. Internal HSTS/HTTPS upgrade failure during explicit pending navigation is accepted.
                state.onNavigationRequested("http://hsts.invalid/path?q=1")
                activity.onPageError(source, "https://hsts.invalid/path?q=1", android.webkit.WebViewClient.ERROR_CONNECT, "net::ERR_CONNECTION_REFUSED")
                assertEquals("https://hsts.invalid/path?q=1", state.pageFailure?.url)
                assertEquals("https://hsts.invalid/path?q=1", state.currentUrl)

                // 7. Main-frame POST failure without shouldOverrideUrlLoading is accepted even after
                //    Chromium emits onProgressChanged(10) (isLoading=true, awaitingDocumentFinish=false),
                //    but rejected if a new document navigation is already in flight.
                state.pageFailure = null
                state.onPageStarted("https://form.example/")
                state.onPageFinished("https://form.example/", false, false)
                state.onProgressChanged(10)
                activity.onPageError(source, "https://submit.invalid/post", android.webkit.WebViewClient.ERROR_CONNECT, "net::ERR_CONNECTION_REFUSED", isPost = true)
                assertEquals("https://submit.invalid/post", state.pageFailure?.url)
                assertEquals("https://submit.invalid/post", state.currentUrl)

                state.pageFailure = null
                state.onPageStarted("https://other.example/")
                activity.onPageError(source, "https://stale-post.invalid/post", android.webkit.WebViewClient.ERROR_CONNECT, "net::ERR_CONNECTION_REFUSED", isPost = true)
                assertNull(state.pageFailure)
                assertEquals("https://other.example/", state.currentUrl)
            } finally {
                tabs.cleanup()
            }
        }
    }
}
