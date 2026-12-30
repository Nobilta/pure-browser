package com.purebrowser.ui.shell

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.view.KeyEvent
import android.webkit.WebChromeClient
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.WindowRecomposerPolicy
import androidx.compose.ui.platform.createLifecycleAwareWindowRecomposer
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.Dispatchers
import com.purebrowser.App
import com.purebrowser.MainActivity
import com.purebrowser.R
import com.purebrowser.backup.ApplyResult
import com.purebrowser.backup.ImportOutcome
import com.purebrowser.backup.SettingsDocuments
import com.purebrowser.blockPickedElement
import com.purebrowser.core.BrowserPageHost
import com.purebrowser.data.BrowserPreferencesRepository
import com.purebrowser.download.DownloadRequestCoordinator
import com.purebrowser.download.PageFileDownload
import com.purebrowser.download.PageFileQuestion
import com.purebrowser.download.PendingQuestions
import com.purebrowser.download.closeAndAwait
import com.purebrowser.home.HomeRepository
import com.purebrowser.privacy.PrivacyCleanupBarrier
import com.purebrowser.tabs.BrowserSessionState
import com.purebrowser.tabs.BrowserSessionStateTest
import com.purebrowser.tabs.TabManager
import com.purebrowser.tabs.TabState
import com.purebrowser.tabs.resetApplicationFactory
import com.purebrowser.text.LocalHtmlResourcesTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class, shadows = [
    BrowserSessionStateTest.NoProfiles::class, LocalHtmlResourcesTest.GeolocationPermissionsShadow::class,
])
@LooperMode(LooperMode.Mode.PAUSED)
class IncognitoSwitchTest {
    private val app get() = RuntimeEnvironment.getApplication() as App
    private val main get() = shadowOf(Looper.getMainLooper())
    private val prefs get() = app.getSharedPreferences("browser_preferences", 0)
    private var window: ActivityController<MainActivity>? = null
    private val activity get() = requireNotNull(window).get()
    private val session get() = ViewModelProvider(activity)[BrowserSessionState::class.java]
    private val messages get() = ReflectionHelpers.getField<SnackbarHostState>(activity, "snackbarHostState")
    private val currentMessage get() = messages.currentSnackbarData?.visuals?.message
    private val selectedTabs get() = ReflectionHelpers.getField<TabManager>(activity, "tabManager")

    @Before fun prepare() {
        resetApplicationFactory()
        FirstUsePreferences(app).markSeen("welcome_seen")
        prefs.edit().putBoolean("auto_check_updates", false).commit()
        app.getSharedPreferences("package_migration", 0).edit().putBoolean("used", true).commit()
    }

    @After fun finish() {
        window?.pause()?.stop()?.destroy()
        app.downloadHandler.closeAndAwait()
        resetApplicationFactory()
    }

    private fun await(label: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (!condition() && System.nanoTime() < deadline) {
            main.idleFor(Duration.ofMillis(20))
            Thread.sleep(5)
        }
        assertTrue(label, condition())
    }

    private fun open() {
        window = Robolectric.buildActivity(MainActivity::class.java).setup()
        await("Restoring tabs") { session.initialized && !app.privacyMode.isTransitioning }
    }

    private fun assertMode(enabled: Boolean) {
        assertEquals(enabled, BrowserPreferencesRepository(app).load().incognitoEnabled)
        assertEquals(enabled, app.privacyMode.isIncognito)
        assertSame(if (enabled) session.privateTabs else session.normalTabs, selectedTabs)
        assertEquals(enabled, session.privateSites != null)
        if (enabled) assertNotSame(app.siteSettings, session.privateSites)
    }

    private fun switchMode(enabled: Boolean) {
        activity.toggleIncognito()
        await("Completing mode switch") { session.privacy.isIncognito == enabled && !session.privacy.isTransitioning }
        assertMode(enabled)
    }

    private fun reopen(enabled: Boolean) {
        requireNotNull(window).pause().stop().destroy()
        window = null
        await("Finishing previous session") { !app.privacyMode.isTransitioning }
        open()
        assertMode(enabled)
        assertNull(currentMessage)
    }

    private fun togglePin(index: Int) {
        MainActivity::class.java.getDeclaredMethod("togglePinTab", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(activity, index)
    }

    private fun shortcut(key: Int) {
        assertTrue(activity.dispatchKeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, key, 0, KeyEvent.META_CTRL_ON)))
    }

    private fun clearUnpinned() {
        MainActivity::class.java.getDeclaredMethod("closeAllTabs").apply { isAccessible = true }.invoke(activity)
    }

    private fun seedLocalPin(beforeOpen: () -> Unit): Uri {
        val authority = "html.resources.test"
        val provider = LocalHtmlResourcesTest.ResourcesProvider(beforeOpen = beforeOpen)
        provider.attachInfo(app, android.content.pm.ProviderInfo().apply { this.authority = authority })
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(authority, provider)
        val uri = android.provider.DocumentsContract.buildDocumentUri(authority, "main")
        HomeRepository(app).importSettings(com.purebrowser.home.HomepageMode.FIXED_URL, "https://home.example/", true)
        app.getSharedPreferences("normal_tabs", 0).edit()
            .putString("tabs", """[{"id":"pin","url":""}]""")
            .putString("pinned_local_html", """[{"id":"pin","uri":"$uri","title":"index.html"}]""")
            .commit()
        return uri
    }

    @Test fun sameDocumentReselectionBeforeColdRestoreRenewsAccessForTheNextStart() {
        val uri = seedLocalPin {}
        synchronized(app.getSharedPreferences("normal_tabs", 0)) {
            window = Robolectric.buildActivity(MainActivity::class.java).setup()
            assertFalse(session.initialized)
            assertFalse(session.normalTabs.tabs.any { it.id == "pin" })
            session.openLocalHtml(uri, "pin")
        }
        await("Loading reselected file") { selectedTabs.currentTab?.localHtml?.uri == uri }
        assertTrue(app.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission })
    }

    @Test fun automaticFailureIsQuietManualFailureIsReportedAndUnpinLoadsTheConfiguredHome() {
        val uri = seedLocalPin { throw SecurityException() }
        open()
        val state = ReflectionHelpers.getField<BrowserState>(activity, "state")
        await("Unavailable local file") { state.pageTitle == "index.html" && session.openingLocalHtmlTabs.isEmpty() }
        assertNull(currentMessage)
        session.openLocalHtml(uri, "pin")
        await("Manual error") { currentMessage == activity.getString(R.string.local_html_open_failed) }
        togglePin(0)
        await("Fixed homepage") { state.currentUrl == "https://home.example/" }
        assertNull(state.pageTitle)
        assertNull(selectedTabs.currentTab?.localDocumentUri)
    }

    @Test fun privatePinsSurviveRecreationButNeverEnterNormalStorageOrExport() {
        HomeRepository(app).saveRestoreLastSession(true)
        open()
        val selected = selectedTabs.currentTab!!.id
        val normalUrl = "https://normal.example/saved"
        val normal = selectedTabs.createTab(normalUrl, select = false)
        togglePin(1)
        fun assertNormal(tabs: List<TabState>, current: Int) {
            assertEquals(listOf(normal, selected), tabs.map { it.id })
            assertEquals(listOf(true, false), tabs.map { it.pinned })
            assertEquals(normalUrl, tabs.first().url)
            assertEquals(selected, tabs[current].id)
            assertTrue(tabs.none { it.url.contains("private.example") })
        }
        fun checkDisk() {
            // readMetadata runs on the same serial dispatcher as the Activity's queued writes.
            val saved = runBlocking { session.normalTabs.readMetadata(app, "normal_tabs") }
            assertNormal(saved.tabs, saved.current)
        }
        checkDisk()
        switchMode(true)
        val privateUrl = "https://private.example/temporary"
        val privateId = selectedTabs.createTab(privateUrl, select = false)
        togglePin(1)
        checkDisk()

        requireNotNull(window).recreate()
        assertMode(true)
        val pinned = selectedTabs.tabs.single { it.pinned }
        assertEquals(privateId, pinned.id)
        assertEquals(privateUrl, pinned.url)
        checkDisk()

        // Exercise the export callback installed by the replacement Activity while private tabs are active.
        val documents = ReflectionHelpers.getField<SettingsDocuments>(activity, "settingsDocuments")
        val snapshot = ReflectionHelpers.getField<suspend () -> Bundle>(documents, "snapshotTabs")
        val export = runBlocking {
            app.settingsTransfer.collectMigration("test", snapshot(), partial = true, selectedGroups = setOf("tabs"))
        }
        assertTrue(export.failedGroups.isEmpty())
        val backup = TabManager.storedTabs(export.backup.migration!!.tabSnapshot(), generation = 0L)
        assertNormal(backup.tabs, backup.current)

        switchMode(false)
        assertFalse(session.privateTabs.tabs.single().pinned)
        assertNotEquals(privateId, session.privateTabs.currentTab!!.id)
        assertNormal(selectedTabs.tabs, selectedTabs.currentIndex)
        reopen(false)
        assertNormal(selectedTabs.tabs, selectedTabs.currentIndex)
    }

    @Test fun closeFromDepartingWindowCannotCloseTheNewSelectionBeforeItAttaches() {
        open()
        val pages = activity.pages
        val first = selectedTabs.currentTab!!.id
        await("Attaching the first page") { pages.ownerTabId == first }
        val departing = requireNotNull(pages.current)
        val next = selectedTabs.createTab("https://other.example/")

        departing.webChromeClient!!.onCloseWindow(departing)

        assertEquals(next, selectedTabs.currentTab?.id)
        assertEquals(listOf(first, next), selectedTabs.tabs.map { it.id })
    }

    @Test fun downloadBlockPromptEndsWithItsPageOrPrivateSession() {
        open()
        switchMode(true)
        val origin = "https://private.example"
        activity.blockPromptOrigin = origin
        shortcut(KeyEvent.KEYCODE_T)
        assertNull(activity.blockPromptOrigin)
        activity.blockPromptOrigin = origin
        switchMode(false)
        assertNull(activity.blockPromptOrigin)
    }

    @Test fun elementRuleUsesThePickedDocumentAndNavigationClosesItsPicker() {
        open()
        await("Attaching the selected page") { activity.selectedWebView != null }
        val view = activity.webView
        view.loadUrl("https://source.example/")
        activity.state.currentUrl = "https://next.example/"
        val selection = ElementPickerState.Chosen("#banner", 1, false, false)
        activity.pickerOwner = view
        activity.elementPicker = selection
        activity.blockPickedElement(allSites = false)
        await("Saving the picked rule") { activity.customFilter.userRules.value.isNotEmpty() }
        assertTrue("source.example###banner" in activity.customFilter.userRules.value)
        assertFalse("next.example###banner" in activity.customFilter.userRules.value)
        activity.pickerOwner = view
        activity.elementPicker = selection
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "prepareForNavigation")
        assertNull(activity.elementPicker)
        assertNull(activity.pickerOwner)
    }

    @Test fun rendererCallbacksFromAnEndedPrivateSessionAndRecreatedWindowStayWithTheirOldViews() {
        open()
        switchMode(true)
        val privatePage = activity.webView
        switchMode(false)
        val oldWindow = activity
        val normalPage = oldWindow.webView
        val selected = selectedTabs.currentTab!!.id
        oldWindow.onRenderProcessGone(privatePage, true)
        assertSame(normalPage, oldWindow.pages.selectedView(selected))
        assertNull(oldWindow.state.pageFailure)

        requireNotNull(window).recreate()
        await("Restoring the same tab in the recreated window") { activity.pages.selectedView(selected) != null }
        val restored = activity.webView
        oldWindow.onRenderProcessGone(normalPage, false)
        assertNotSame(normalPage, restored)
        assertSame(restored, activity.pages.selectedView(selected))
        assertNull(activity.state.pageFailure)
    }

    @Test fun fileChooserDropsItsResultWhenAnotherTabIsSelectedBeforeItAttaches() {
        open()
        await("Attaching the selected page") { activity.selectedWebView != null }
        val view = activity.webView
        val params = object : WebChromeClient.FileChooserParams() {
            override fun getMode() = MODE_OPEN
            override fun getAcceptTypes() = arrayOf("text/plain")
            override fun isCaptureEnabled() = false
            override fun getTitle(): CharSequence? = null
            override fun getFilenameHint(): String? = null
            override fun createIntent() = Intent(Intent.ACTION_OPEN_DOCUMENT)
        }
        val results = mutableListOf<Array<Uri>?>()
        assertTrue(view.webChromeClient!!.onShowFileChooser(view, { results += it }, params))
        val picker = shadowOf(activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, picker.intent.action)
        selectedTabs.createTab("https://other.example/")
        assertSame(view, activity.pages.current)
        assertNull(activity.selectedWebView)
        val file = Uri.parse("content://test/document/item")
        assertTrue(activity.activityResultRegistry.dispatchResult(picker.requestCode, Activity.RESULT_OK, Intent().setData(file)))
        assertNull(results.single())
    }

    @Test fun aLateBlobOfferFromTheAttachedPageCannotOpenAConfirmationAfterTabSelection() {
        open()
        var downloadsReady = false
        app.downloadHandler.afterMetadataLoaded { downloadsReady = true }
        await("Preparing the first page and its downloads") { activity.selectedWebView != null && downloadsReady }
        val view = activity.webView
        val files = requireNotNull(activity.pages.filesFor(view))
        val questions = ReflectionHelpers.getField<PendingQuestions>(files, "questions")
        val answer = PageFileDownload::class.java.getDeclaredMethod("acceptControl", String::class.java)
            .apply { isAccessible = true }
        fun answerInspect(probe: Long) {
            questions.add(PageFileQuestion("blob:https://site.test/a", "https://site.test/", "text/plain", probe))
            answer.invoke(files, """{"type":"info","probe":$probe,"size":4}""")
        }
        answerInspect(1)
        val offer = requireNotNull(session.downloadRequests.pending.value?.request?.pageFile)
        assertTrue(files.owns(offer))
        session.downloadRequests.rejectPending()
        selectedTabs.createTab("https://other.example/")
        assertSame(view, activity.pages.current)
        answerInspect(2)
        assertNull(session.downloadRequests.pending.value)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "loadCurrentTab")
        await("Attaching the other page") { activity.selectedWebView != null && activity.selectedWebView !== view }
        val otherFiles = requireNotNull(activity.pages.filesFor(activity.webView))
        assertFalse(otherFiles.owns(offer))
        files.onDocumentChanged()
        assertFalse(files.owns(offer))
    }

    @Test fun finishingWindowReleasesItsRendererWithoutOpeningAnotherPage() {
        open()
        val pages = activity.pages
        await("Attaching the selected page") { pages.selectedView(selectedTabs.currentTab?.id) != null }
        val departing = activity.webView
        activity.finish()
        assertTrue(activity.isFinishing)
        activity.onRenderProcessGone(departing, false)
        assertNull(pages.current)
        assertTrue(shadowOf(departing).wasDestroyCalled())
    }

    @Test fun pinnedPageResistsCloseActionsAndKeepsItsViewWhenClearingOtherTabs() {
        open()
        val pages = ReflectionHelpers.getField<BrowserPageHost>(activity, "pages")
        val current = selectedTabs.currentTab!!.id
        await("Attaching the selected page") { pages.ownerTabId == current && pages.current != null }
        val view = requireNotNull(pages.current)
        val other = selectedTabs.createTab("https://other.example/", select = false)
        togglePin(0)
        activity.onCloseWindow(view)
        shortcut(KeyEvent.KEYCODE_W)
        activity.onBackPressedDispatcher.onBackPressed()
        assertEquals(listOf(current, other), selectedTabs.tabs.map { it.id })
        assertTrue(selectedTabs.isCurrentTabPinned)

        clearUnpinned()
        assertEquals(current, selectedTabs.tabs.single().id)
        assertEquals(current, pages.ownerTabId)
        assertSame(view, pages.current)
        togglePin(0)
        shortcut(KeyEvent.KEYCODE_W)
        assertNotEquals(current, selectedTabs.tabs.single().id)
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test fun clearingTheForegroundTabReattachesThePinnedPageAndItsPendingDownloadInOneFrame() {
        // Use the window's own frame clock. A shared Robolectric Choreographer may still
        // point at an earlier test's looper after the simulated Application is replaced.
        val clock = BroadcastFrameClock()
        WindowRecomposerPolicy.withFactory({ view ->
            view.createLifecycleAwareWindowRecomposer(Dispatchers.Main.immediate + clock)
        }) { open() }
        val pages = ReflectionHelpers.getField<BrowserPageHost>(activity, "pages")
        val pinnedId = selectedTabs.currentTab!!.id
        await("Attaching the first WebView") { pages.ownerTabId == pinnedId && pages.current?.parent != null }
        val initialAttachmentRevision = pages.attachmentRevision
        val holder = pages.current!!.parent as android.view.ViewGroup
        val view = requireNotNull(pages.current)
        assertNotNull(view.parent)
        val url = "https://pinned.example/"
        view.loadUrl(url)
        activity.onPageStarted(activity.webView, url)
        activity.onPageFinished(activity.webView, url, false, false)
        activity.onPageCommitVisible(activity.webView, url)
        assertEquals(pinnedId, pages.readyTabId)
        togglePin(0)

        val downloads = session.downloadRequests
        fun offer(name: String): DownloadRequestCoordinator.Request {
            val request = DownloadRequestCoordinator.Request(
                "https://files.example/$name", name, null, null, null, null, false, null, null,
            )
            assertTrue(downloads.submit(request) is DownloadRequestCoordinator.SubmitResult.Confirm)
            return request
        }
        val first = offer("keep.bin")
        // Do not advance the main looper between leaving the pinned page and returning to it.
        shortcut(KeyEvent.KEYCODE_T)
        val otherId = selectedTabs.currentTab!!.id
        assertEquals(otherId, pages.ownerTabId)
        assertSame(view, pages.parked.peek(pinnedId)?.view)
        assertNull(view.parent)
        assertNull(downloads.pending.value)
        offer("discard.bin")
        clearUnpinned()
        assertEquals(pinnedId, selectedTabs.tabs.single().id)
        assertEquals(pinnedId, pages.ownerTabId)
        assertSame(view, pages.current)
        assertSame(first, downloads.pending.value?.request)
        downloads.selectTab(otherId)
        assertNull("The removed page's pending request must be discarded", downloads.pending.value)
        downloads.selectTab(pinnedId)
        assertTrue(pages.attachmentRevision > initialAttachmentRevision)
        Snapshot.sendApplyNotifications()
        main.idle()
        clock.sendFrame(16_000_000L)
        main.idle()
        assertSame(holder, view.parent)
    }

    /** Hold the provider after Android has published memory, before it confirms disk. */
    private fun switchDuringRecreation(initial: Boolean, succeed: Boolean, blockSwitch: Boolean = false) {
        prefs.edit().putBoolean("incognito_enabled", initial).commit()
        open()
        val retained = session
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val actual = prefs
        val slow = object : SharedPreferences by actual {
            override fun edit(): SharedPreferences.Editor {
                val editor = actual.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun commit(): Boolean {
                        if (entered.count == 0L) return editor.commit() // rollback
                        editor.apply()
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        return succeed
                    }
                }
            }
        }
        val repository = ReflectionHelpers.getField<BrowserPreferencesRepository>(activity, "preferencesRepository")
        ReflectionHelpers.setField(repository, "prefs", slow)
        val barrier = CompletableDeferred<Unit>()
        try {
            MainActivity::class.java.getDeclaredMethod("toggleIncognito").apply { isAccessible = true }.invoke(activity)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            requireNotNull(window).recreate()
            assertSame(retained, session)
            assertMode(initial)
            if (blockSwitch) holdCleanup(barrier)
            release.countDown()
            if (blockSwitch) {
                await("Restoring the original preference") {
                    prefs.getBoolean("incognito_enabled", !initial) == initial &&
                        BrowserPreferencesRepository(app).load().incognitoEnabled == initial &&
                        session.incognitoResults.value == null
                }
                barrier.complete(Unit)
                await("Rollback completed") { !session.privacy.isTransitioning }
                assertNull(currentMessage)
            } else {
                val feedback = when {
                    !succeed -> R.string.incognito_preference_save_failed
                    initial -> R.string.incognito_off
                    else -> R.string.incognito_fallback
                }
                await("Showing the switch result in the replacement window") { currentMessage == app.getString(feedback) }
                messages.currentSnackbarData!!.dismiss()
                main.idleFor(Duration.ofMillis(100))
                assertNull("No duplicate switch feedback", currentMessage)
            }
            val expected = if (succeed && !blockSwitch) !initial else initial
            assertMode(expected)
            assertNull(session.incognitoResults.value)
            reopen(expected)
        } finally {
            release.countDown()
            barrier.complete(Unit)
        }
    }

    @Test fun enteringWhileRecreatingSwitchesTheReplacementWindowOnce() =
        switchDuringRecreation(initial = false, succeed = true)

    @Test fun exitingWhileRecreatingFinishesThePrivateSessionOnce() =
        switchDuringRecreation(initial = true, succeed = true)

    @Test fun rejectedSaveWhileRecreatingLeavesBothModeAndPreferenceUntouched() =
        switchDuringRecreation(initial = false, succeed = false)

    @Test fun cleanupStartingDuringSaveRollsBackThePreviousWishAfterRecreation() =
        switchDuringRecreation(initial = false, succeed = true, blockSwitch = true)

    private fun holdCleanup(gate: CompletableDeferred<Unit>) {
        ReflectionHelpers.getField<PrivacyCleanupBarrier>(app.privacyMode, "cleanup").enqueue { gate.await() }
        assertTrue(app.privacyMode.isTransitioning)
    }

    private fun reportBrowserImport(target: Boolean, previous: Boolean) {
        assertTrue(BrowserPreferencesRepository(app).saveIncognitoEnabled(target))
        val outcome = ImportOutcome(ApplyResult(listOf("browser"), emptyList()), false, previous)
        MainActivity::class.java.getDeclaredMethod(
            "reportImportedSettings", ImportOutcome::class.java, TabManager.StoredTabs::class.java,
        ).apply { isAccessible = true }.invoke(activity, outcome, null)
    }

    private fun importDuringPrivateStartup(target: Boolean, cleanupFinished: Boolean) {
        prefs.edit().putBoolean("incognito_enabled", true).commit()
        val gate = CompletableDeferred<Unit>()
        holdCleanup(gate)
        val url = "https://pending.example/path"
        try {
            // Hold the actual metadata reader so cleanup can finish before startup's waiter
            // gets a chance to consume the intent. The other case imports while already waiting.
            synchronized(app.getSharedPreferences("normal_tabs", 0)) {
                window = Robolectric.buildActivity(MainActivity::class.java).setup()
                requireNotNull(window).newIntent(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                assertTrue(session.pendingPrivateStart)
                assertEquals(url, session.pendingExternalNavigation?.text)
                if (cleanupFinished) {
                    gate.complete(Unit)
                    await("Cleanup completed before metadata restoration") { !app.privacyMode.isTransitioning }
                    assertFalse(session.initialized)
                    reportBrowserImport(target, previous = true)
                }
            }
            if (!cleanupFinished) {
                await("Waiting for cleanup") { session.initialized }
                reportBrowserImport(target, previous = true)
            }
            assertEquals(target, session.pendingPrivateStart)
            assertEquals(url, session.pendingExternalNavigation?.text)
            gate.complete(Unit)
            await("Delivering the queued URL") {
                !session.pendingPrivateStart && session.pendingExternalNavigation == null && selectedTabs.currentTab?.url == url
            }
            assertMode(target)
            assertEquals(1, (session.normalTabs.tabs + session.privateTabs.tabs).count { it.url == url })
            assertEquals(activity.resources.getQuantityString(R.plurals.settings_imported, 1, 1), currentMessage)
            messages.currentSnackbarData!!.dismiss()
            main.idleFor(Duration.ofMillis(100))
            assertNull("Cold startup must not add a manual switching message", currentMessage)
            reopen(target)
        } finally { gate.complete(Unit) }
    }

    @Test fun enabledImportKeepsDeferredStartupAndItsLink() =
        importDuringPrivateStartup(target = true, cleanupFinished = false)

    @Test fun disabledImportCancelsDeferredStartupAndOpensLinkNormally() =
        importDuringPrivateStartup(target = false, cleanupFinished = false)

    @Test fun enabledImportJustAfterCleanupStillUsesSilentStartup() =
        importDuringPrivateStartup(target = true, cleanupFinished = true)

    @Test fun disabledImportJustAfterCleanupKeepsLinkInNormalMode() =
        importDuringPrivateStartup(target = false, cleanupFinished = true)
}
